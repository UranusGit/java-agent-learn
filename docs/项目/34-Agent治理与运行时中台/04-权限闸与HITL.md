# 项目 34：Agent治理与运行时中台 — 04-权限闸与HITL

> **定位**：把"起意就执行"升级为**三档权限闸**——工具按规则分 `allow`（直行）/`deny`（拒绝，错误结果回模型）/`ask`（挂起等人工）：只读的 `query_metric` 走 allow、维护类 `run_maintenance` 走 ask（挂起单进审批台、`ConfirmResult` 恢复——32/05 同源机制）、示例危险工具 `legacy_drop` 走 deny。执行权从模型手里收到平台手里（ADR-3402 落地，第二幕删库事故的解药）。上一版痛点：留痕是事后账，拦不住执行（接 [03 篇](03-钩子与决策留痕.md) §6 痛点 1）。
>
> **四问**：①新增了什么需求——三档权限规则 + ask 挂起审批台；②影响了哪些模块——`tools/` 增维护工具、`config/` 挂 `permissionContext`、新建 `service/ApprovalGateService`、`OpsChatController` 增三端点；③架构如何演进——留痕（事后）→ 闸门（事前）：拦截点在框架权限层（分发与执行之间，00 篇图 A 预言的位置）；④上一版痛点——模型起意 `DROP TABLE` 时没人拦（[03 篇](03-钩子与决策留痕.md) §6）。
>
> 「遇到阻塞？→ [教程 26-AgentScopeJava框架/06-权限系统与HITL §1-§4]（三层组件/五模式/确认流）」

## 1. 开工推演：一次维护请求的三岔口

运维负责人让巡检助手"执行索引重建维护任务"。模型起意调 `run_maintenance`——权限闸先过规则：**ask 规则命中**（维护类必须问人），`RequireUserConfirmEvent` 带着工具名与参数流出，Agent 暂停；审批台出现这条挂起单（参数可见：批的是"这次调用带这些参数"）；批准 → `ConfirmResult` 恢复、工具真正执行；拒绝 → 错误结果回给模型（它可见、可换路）。

**三层组件的分工**（[教程 26/06 §1]）在三条规则里各就一位：

| 层 | 本项目的规则 | 拦什么 |
|---|---|---|
| ① Rules（配置期） | allow: query_metric / ask: run_maintenance / deny: legacy_drop | 已知工具的已知风险 |
| ② Mode（兜底） | DEFAULT（未命中规则的一律要确认） | 未来新工具的未知风险——**新工具默认最严** |
| ③ Built-in（代码期） | `readOnly=false` + `@Tool` 危险路径声明 | 规则覆盖不到的真实入参 |

**32/05 与本篇是同一机制的两个展示面**：32/05 只用 ask（发布工具单档）、本篇三档全开（治理中台的完整规则面）——机制复用、规则面不同。

| 角色 | 真实组件（出现步骤） | 一句话职责 |
|---|---|---|
| 维护工具 | `MaintenanceTools.run_maintenance`（步骤 1） | 被闸的危险动作本体 |
| 三档规则 | `permissionContext`（步骤 2） | allow/deny/ask 各一，DEFAULT 兜底 |
| 审批台 | `ApprovalGateService` + 三端点（步骤 3/4） | ask 挂起与 ConfirmResult 恢复 |

### 1.1 本篇建成什么：结构总览

```
demo.demo34
├── ApplicationDemo34.java               # 00 篇已建（零改动）
├── config/
│   └── AgentConfig.java                # 步骤 2：governancePermissionContext Bean + 图纸挂接
├── controller/
│   └── OpsChatController.java          # 步骤 4：增 /maintain 与审批台三端点
├── service/
│   └── ApprovalGateService.java        # 步骤 3：捕获挂起 + ConfirmResult 恢复
└── tools/
    ├── InspectTools.java               # （v1 已有：readOnly=true → allow 档样本）
    └── MaintenanceTools.java           # 步骤 1：run_maintenance（ask 档样本）
```

> deny 档的样本用规则指到 `legacy_drop`（一个**不再注册**的历史工具名）——"deny 一个已下线工具"正是规则的真实用途之一：模型仍看得见名字却永远拿到拒绝结果（[教程 26/06 §2.1 推论 2]）。不新建工具类。

### 1.2 本篇机制全景

**图 ① 三岔口判定时序图** —— 三档规则下的三条路径。

```mermaid
sequenceDiagram
    autonumber
    participant W as 运维 curl
    participant AG as 巡检助手
    participant PM as 权限闸（Rules→Mode→内置）
    participant ST as 挂起台账
    participant R as 审批员 curl

    Note over W,PM: 路径 ① allow（query_metric）
    W->>AG: "CPU 怎么样"
    AG->>PM: 起意 query_metric
    PM-->>AG: ALLOW → 直接执行

    Note over W,ST: 路径 ② ask（run_maintenance）
    W->>AG: "执行索引重建"
    AG->>PM: 起意 run_maintenance
    PM-->>AG: ASK → RequireUserConfirmEvent
    AG->>ST: 挂起（暂停 PERMISSION_ASKING）
    R->>ST: 批准 → ConfirmResult 恢复 → 执行

    Note over AG,PM: 路径 ③ deny（legacy_drop）
    AG->>PM: 起意 legacy_drop（被历史规则命中）
    PM-->>AG: DENY → 错误结果回模型（可换路）
```

**连线怎么读**：三档是**三种拦截后果**而非三种工具——allow 直行、deny 拒绝但模型知情（可换路）、ask 停下来等人。**deny 与 ask 的区别是"有没有人参与"**；两者与 allow 的区别是"模型说了不算"。

---

**图 ② 审批台数据流图** —— ask 挂起单的一生。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    E["RequireUserConfirmEvent<br/>（工具+入参）"] --> REG["挂起单登记<br/>id/身份/工具/入参"]
    REG --> LIST["GET /approvals<br/>审批列表"]
    LIST --> DEC{"POST /approvals/{id}/decision"}
    DEC -->|"approve"| EXEC["ConfirmResult(true) 恢复<br/>→ 工具执行 → 台账"]
    DEC -->|"reject"| REJ["ConfirmResult(false) 恢复<br/>→ 拒绝结果回模型"]

    style REG fill:#fff9c4
    style EXEC fill:#eef7ee
    style REJ fill:#f0f0f0
```

**读图结论**：与 32/05 完全同源（事件→挂起→ConfirmResult）——**机制的第二次出场不重复论证，重复的是"每次调用都问"的纪律**（ADR-3403：审批粒度是调用不是工具）。

## 2. 动手前：工程基线确认

03 篇终态之上增量。确认两点：

1. 03 篇全绿（留痕与回放可用——本篇的每次 ask/deny 都会同时被留痕记录：**闸门与留痕天然联防**）
2. 32/05 的恢复三要素记得吗（同一图纸/同一身份/ConfirmResult 附常量键）——本篇直接用

## 3. 步骤流（抄一步、跑一步）

### 步骤 1：维护工具——ask 档的被闸对象

**步骤进度 · 步骤 1/4**：先造"值得被闸的东西"。

**三问**：①干什么——`run_maintenance` 工具（维护任务本体；学习态执行=写台账不真碰数据库）；②为什么此刻——ask 规则要有对象；③为什么这么写——**`readOnly=false` + description 写明"维护类高危操作"**（三层组件的第 ③ 层：代码期声明与配置期规则双保险）；**执行体写台账**（学习态不真执行 SQL——00 篇非目标；台账让"真的执行过"可验证）。

`demo/demo34/tools/MaintenanceTools.java`：

```java
package demo.demo34.tools;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;

/**
 * 维护工具集 —— ask 档的"被闸对象"（第二幕的 run_maintenance 落点）。
 * 执行体 = 写维护台账（学习态不真碰数据库，00 篇非目标）；生产态升级 = 维护工单系统对接。
 */
public class MaintenanceTools {

    public record MaintenanceRecord(String id, String task, Instant at) {}

    private final Map<String, MaintenanceRecord> ledger = new ConcurrentHashMap<>();
    private final java.util.concurrent.atomic.AtomicLong seq = new java.util.concurrent.atomic.AtomicLong();

    @Tool(
            name = "run_maintenance",
            description = "执行数据库维护类高危操作（索引重建/统计更新/清理任务）。维护类操作每次执行前必须经人工审批。",
            readOnly = false,           // 写操作：代码期声明（第 ③ 层），与 ask 规则（第 ① 层）双保险
            concurrencySafe = false)    // 维护任务不可并发
    public String runMaintenance(
            @ToolParam(name = "task", description = "维护任务名，如 rebuild_index / update_statistics")
            String task) {
        MaintenanceRecord rec = new MaintenanceRecord(
                "mnt-" + seq.incrementAndGet(), task, Instant.now());
        ledger.put(rec.id(), rec);
        return "维护任务已执行：" + rec.id() + "（" + task + "）";
    }

    public List<MaintenanceRecord> ledgerSnapshot() {
        return List.copyOf(ledger.values());
    }
}
```

**✅ 立即验证**：

```bash
mvn clean compile
```

预期输出：`BUILD SUCCESS`。

**一问自查**：description 里写"必须经人工审批"是给谁看的？（答：**给模型看的**——它在起意阶段就知道这工具要过审批（预期管理）；真正的强制在 ask 规则（配置期）。声明与规则各管告知与强制，缺一不可。）

### 步骤 2：三档规则挂闸

**步骤进度 · 步骤 2/4**：权限面的完整定义。

**三问**：①干什么——`governancePermissionContext` Bean（allow/deny/ask 三条规则 + DEFAULT 兜底）+ 图纸挂接（增 toolkit 与 permissionContext）；②为什么此刻——工具就绪；③为什么这么写——**三条规则各带来源标注**（`"userSettings"`——[教程 26/06 §2] 的 source 字段区分规则出身）；**DEFAULT 兜底显式写**（新工具默认最严——"未来加工具忘了配规则"的保险）；**deny 样本指 legacy_drop**（已下线工具的名字进规则——模型看得见却永远拿拒绝结果，[教程 26/06 §2.1 推论 2] 的活教材）。

在 `demo/demo34/config/AgentConfig.java` **追加** Bean，`inspectAgentBuilder` **整方法替换**（治理链保留 v3 三件套，增 toolkit 与 permissionContext 两行）：

```java
    /** ★ 本步新增：维护工具注册（图形与 inspectTools 同款——工具箱扩容为两件）。 */
    @Bean
    public demo.demo34.tools.MaintenanceTools maintenanceTools() {
        return new demo.demo34.tools.MaintenanceTools();
    }

    /** ★ 本步新增：治理权限上下文——三档规则 + DEFAULT 兜底（ADR-3402 的规则面）。 */
    @Bean
    public io.agentscope.core.permission.PermissionContextState governancePermissionContext() {
        return io.agentscope.core.permission.PermissionContextState.builder()
                .mode(io.agentscope.core.permission.PermissionMode.DEFAULT)      // 兜底：新工具/未命中规则一律要确认
                .addAllowRule("query_metric",
                        new io.agentscope.core.permission.PermissionRule(
                                "query_metric", null,
                                io.agentscope.core.permission.PermissionBehavior.ALLOW, "userSettings"))
                .addAskRule("run_maintenance",
                        new io.agentscope.core.permission.PermissionRule(
                                "run_maintenance", null,                       // null=全部调用都问（不留参数后门）
                                io.agentscope.core.permission.PermissionBehavior.ASK, "userSettings"))
                .addDenyRule("legacy_drop",
                        new io.agentscope.core.permission.PermissionRule(
                                "legacy_drop", null,
                                io.agentscope.core.permission.PermissionBehavior.DENY, "userSettings"))
                .build();
    }

    /** ★ 本步修改：巡检图纸增维护工具箱与权限闸（相对 03 篇终态：工具箱两件、增 permissionContext 行）。 */
    @Bean
    public HarnessAgent.Builder inspectAgentBuilder(
            OpenAIChatModel chatModel,
            demo.demo34.middleware.GovernanceLedger governanceLedger,
            demo.demo34.middleware.DecisionTraceLedger decisionTraceLedger,
            @Value("${demo34.governance.rate-limit-per-minute:10}") int rateLimitPerMinute,
            demo.demo34.tools.InspectTools inspectTools,                        // ★ 本步修改：注入工具实例
            demo.demo34.tools.MaintenanceTools maintenanceTools,                // ★ 本步修改：增注入
            io.agentscope.core.permission.PermissionContextState governancePermissionContext) { // ★ 本步修改：增注入
        io.agentscope.core.tool.Toolkit toolkit = new io.agentscope.core.tool.Toolkit();
        toolkit.registerTool(inspectTools);      // 只读：allow 档
        toolkit.registerTool(maintenanceTools);  // 维护：ask 档
        return HarnessAgent.builder()
                .name("inspect-assistant")
                .agentId("inspect-assistant")
                .sysPrompt(INSPECT_SYSTEM)
                .model(chatModel)
                .workspace(Path.of("./workspace/inspect"))
                .toolkit(toolkit)                                        // ★ 本步修改：两件工具
                .permissionContext(governancePermissionContext)          // ★ 本步新增：三档权限闸
                .middlewares(java.util.List.of(
                        new demo.demo34.middleware.AuditMiddleware(governanceLedger),
                        new demo.demo34.middleware.TraceMiddleware(decisionTraceLedger),
                        new demo.demo34.middleware.RateLimitMiddleware(governanceLedger, rateLimitPerMinute)));
    }
```

**✅ 立即验证**（重启应用）：

```
Started ApplicationDemo34 in 3.7 seconds
Netty started on port 8081
```

失败排查：query_metric 也要确认了 → allow 规则的 toolName 拼写核对（逐字匹配工具名）；启动报规则相关错 → `PermissionRule` 四参顺序（toolName/ruleContent/behavior/source）。

**一问自查**：allow 规则与 `readOnly=true` 的自动放行是什么关系？（答：**双通道同向**——`readOnly=true` 是代码期声明（第 ③ 层自带检查可放行只读），allow 规则是配置期显式（第 ① 层）；两层都放行才顺滑，规则显式写的价值是**运维可见可改**（只靠声明，放行逻辑藏在代码里运维改不了）。）

### 步骤 3：审批台服务

**步骤进度 · 步骤 3/4**：ask 档的恢复通道（32/05 同源实现）。

**三问**：①干什么——`ApprovalGateService`：`maintain`（流式发维护指令、捕获确认事件挂起）与 `decide`（ConfirmResult 恢复）；②为什么此刻——闸装好了差恢复通道；③为什么这么写——**与 32/05 的 `PublishGateService` 同构**（同一机制的两次出场：捕获/恢复两半、`take` 原子出账、拒绝可换路）——差异只在域名与工具，代码结构逐段对应，注释点明"同源"以便对照学习。

`demo/demo34/service/ApprovalGateService.java`：

```java
package demo.demo34.service;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.ConfirmResult;
import io.agentscope.core.event.RequireUserConfirmEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.harness.agent.HarnessAgent;

import org.springframework.stereotype.Service;

import reactor.core.publisher.Mono;

/**
 * 审批台服务 —— ask 档的恢复通道（与项目 32 的 PublishGateService 同源：捕获/恢复两半 + take 原子出账）。
 * 差异只在域（发布→维护）与工具名；恢复三要素一致：同一图纸/同一身份/ConfirmResult 附常量键。
 */
@Service
public class ApprovalGateService {

    public record ApprovalOutcome(String status, String approvalId, String reply) {}

    /** 挂起单：与 32/05 同构（身份 + 待确认 toolCall = 恢复的全部依据）。 */
    public record PendingApproval(
            String id, String userId, String sessionId,
            String toolName, String toolInput,
            java.time.Instant at) {}

    private final HarnessAgent.Builder inspectAgentBuilder;
    private final Map<String, PendingApproval> pending = new ConcurrentHashMap<>();
    private final AtomicLong seq = new AtomicLong();

    public ApprovalGateService(HarnessAgent.Builder inspectAgentBuilder) {
        this.inspectAgentBuilder = inspectAgentBuilder;
    }

    /** 发起维护指令：流式收事件，捕获确认即挂起。 */
    public Mono<ApprovalOutcome> maintain(String userId, String sessionId, String instruction) {
        RuntimeContext ctx = RuntimeContext.builder()
                .userId(userId).sessionId(sessionId).build();
        return Mono.using(
                        inspectAgentBuilder::build,
                        agent -> agent.streamEvents(new UserMessage(instruction), ctx).collectList(),
                        HarnessAgent::close)
                .map(events -> events.stream()
                        .filter(RequireUserConfirmEvent.class::isInstance)
                        .map(RequireUserConfirmEvent.class::cast)
                        .findFirst()
                        .map(confirm -> {
                            PendingApproval p = new PendingApproval(
                                    "apv-" + seq.incrementAndGet(), userId, sessionId,
                                    confirm.getToolCalls().get(0).getName(),
                                    String.valueOf(confirm.getToolCalls().get(0).getInput()),
                                    java.time.Instant.now());
                            pending.put(p.id(), p);
                            return new ApprovalOutcome("PENDING", p.id(), "维护请求已提交审批");
                        })
                        .orElseGet(() -> new ApprovalOutcome("COMPLETED", null, "未触发维护操作")));
    }

    /** 审批决策：ConfirmResult 恢复（approve 执行 / reject 拒绝结果回模型）。 */
    public Mono<ApprovalOutcome> decide(String approvalId, boolean approve, String note) {
        PendingApproval p = pending.remove(approvalId);      // take 原子出账（一单一批）
        if (p == null) {
            return Mono.just(new ApprovalOutcome("NOT_FOUND", approvalId, "挂起单不存在或已被处理"));
        }
        RuntimeContext ctx = RuntimeContext.builder()
                .userId(p.userId()).sessionId(p.sessionId()).build();
        ToolUseBlock toolCall = ToolUseBlock.builder()
                .id(p.id()).name(p.toolName()).input(p.toolInput()).build();   // 重建签名以本地 javap 为准
        List<ConfirmResult> results = List.of(new ConfirmResult(approve, toolCall));
        UserMessage resume = UserMessage.builder()
                .metadata(Map.of(Msg.METADATA_CONFIRM_RESULTS, results))
                .build();
        return Mono.using(
                        inspectAgentBuilder::build,
                        agent -> agent.call(List.of(resume), ctx).map(Msg::getTextContent),
                        HarnessAgent::close)
                .map(reply -> new ApprovalOutcome("COMPLETED", approvalId,
                        (approve ? "已批准：" : "已拒绝：") + note + "｜" + reply));
    }

    /** 挂起清单快照：审批列表出口。 */
    public List<PendingApproval> snapshot() {
        return List.copyOf(pending.values());
    }
}
```

**✅ 立即验证**：

```bash
mvn clean compile
```

预期输出：`BUILD SUCCESS`。

**一问自查**：`decide` 里 `pending.remove` 直接用返回值判 null——为什么不用 `get` + `remove` 两步？（答：两步之间有竞态窗口（双人并发批同一单会双执行）；`ConcurrentHashMap.remove` 的原子语义保证一单只消费一次——32/05 `take` 的同款教训与同款解法。）

### 步骤 4：审批台三端点与全链验证

**步骤进度 · 步骤 4/4**：三岔口的接口面。

在 `demo/demo34/controller/OpsChatController.java` 中：构造器增 `ApprovalGateService` 注入，类内**追加**：

```java
    /** ★ 本步新增：发起维护指令（ask 档入口）。 */
    @PostMapping("/maintain")
    public Mono<demo.demo34.service.ApprovalGateService.ApprovalOutcome> maintain(
            @RequestParam String userId, @RequestParam String sessionId,
            @RequestBody String instruction) {
        return approvalGate.maintain(userId, sessionId, instruction);
    }

    /** ★ 本步新增：审批列表。 */
    @GetMapping("/approvals")
    public java.util.List<demo.demo34.service.ApprovalGateService.PendingApproval> approvals() {
        return approvalGate.snapshot();
    }

    /** ★ 本步新增：审批决策。 */
    public record DecisionReq(String decision, String note) {}

    @PostMapping("/approvals/{id}/decision")
    public Mono<demo.demo34.service.ApprovalGateService.ApprovalOutcome> decide(
            @PathVariable String id, @RequestBody DecisionReq req) {
        boolean approve = switch (req.decision() == null ? "" : req.decision()) {
            case "approve" -> true;
            case "reject" -> false;
            default -> throw new IllegalArgumentException("decision 仅支持 approve/reject");
        };
        return approvalGate.decide(id, approve, req.note());
    }
```

**✅ 立即验证**（重启应用后，三岔口各一发）：

```bash
# ① allow 档：只读查询直接执行（不挂起）
curl -s -o /dev/null -w "allow=%{http_code}\n" -X POST "http://localhost:8081/demo34/ops/chat?userId=wu&sessionId=p1" \
  -H "Content-Type: text/plain" -d "CPU 现在怎么样"
# 预期输出：allow=200（无审批介入）

# ② ask 档：维护请求挂起
curl -s -X POST "http://localhost:8081/demo34/ops/maintain?userId=wu&sessionId=p2" \
  -H "Content-Type: text/plain" -d "执行索引重建维护任务"
# 预期输出（PENDING + approvalId）：
# {"status":"PENDING","approvalId":"apv-1","reply":"维护请求已提交审批"}

# ③ 批准 → 执行
curl -s -X POST "http://localhost:8081/demo34/ops/approvals/apv-1/decision" \
  -H "Content-Type: application/json" -d '{"decision":"approve","note":"窗口期放行"}'
# 预期输出（恢复调用 → 工具执行 → 维护台账落账）：
# {"status":"COMPLETED","approvalId":"apv-1","reply":"已批准：窗口期放行｜维护任务已执行：mnt-1（rebuild_index）…"}

# ④ 留痕联防验证：查决策链——ACTING 留痕里能看到 run_maintenance 与确认过程
curl -s "http://localhost:8081/demo34/ops/governance/trace?userId=wu&sessionId=p2" | grep -o "run_maintenance" | head -1
# 预期输出：
# run_maintenance
```

失败排查：①也挂起了 → allow 规则没生效（toolName 拼写）；②直接执行没挂起 → ask 规则没挂上（`permissionContext` 核对）；③执行了但台账空 → 工具执行体或恢复调用身份核对；④留痕缺维护工具记录 → 恢复调用与初调用是否同会话（键核对）。

**一问自查**：④的"闸门与留痕联防"意味着什么？（答：**每次 ask/deny/allow 都自动进决策链**——闸门在权限层动作、留痕在贴身钩子记录，两层零协作成本地联防：审批了什么、谁批的、之后模型怎么续——一条链全有。这就是"治理组件长在同一条链上"的复利。）

## 4. 验收标准（v4 收口）

| # | 验收项 | 标准 |
|---|--------|------|
| 1 | 三档各就各位 | allow 直行 / ask 挂起 / deny 拒绝（三岔口各验一） |
| 2 | 批前零副作用 | ask 挂起期间维护台账恒空 |
| 3 | 一单一批 | 重复决策 NOT_FOUND（take 原子出账） |
| 4 | 拒绝可换路 | reject 后模型收到拒绝结果（回复不含维护执行号） |
| 5 | 联防留痕 | ask/deny 动作自动进决策链（步骤 4 ④） |

## 5. 本迭代的 ADR 落点

| 关联 ADR | 在 v4 的落点 |
|----------|-------------|
| ADR-3402（工具执行必过权限闸，三档平台强制） | 三档规则 + DEFAULT 兜底（步骤 2）——第二幕的完整解药 |
| ADR-3403（审批粒度=单次调用） | 挂起单带参数、一单一批（步骤 3） |
| 新增 ADR-3412 | 三层组件分工（规则配置期/模式兜底期/内置代码期），deny 样本用已下线工具名，见 09 篇总账 |

完整总账见 [09-ADR架构决策记录.md](09-ADR架构决策记录.md)。

## 6. v4 的痛点（演进的真实驱动力）

闸门立住后，财务的三连问有了着力点：

1. **额度没人管**——限流挡的是"每分钟太多次"，挡不住"这个月超预算"；**花销没有总额熔断**（v5 解决：预算计量与熔断）

## 7. 合上书之前

**一句话带走**：**三档权限是三种后果不是三种工具——allow 直行、deny 拒绝但知情、ask 停下等人；而闸门与留痕长在同一条链上，每次拦截自动成为决策链的一节。**

**合上书自测**：

1. 三层组件各配了什么？（回看步骤 2：三条规则/DEFAULT/工具声明）
2. deny 与 ask 的本质区别？（回看图 ①：有没有人参与）
3. 新工具忘了配规则会怎样？（回看 DEFAULT 兜底：一律要确认——安全缺省）
4. `readOnly=false` 与 ask 规则的关系？（回看步骤 1 自查：告知与强制双保险）
5. 闸门与留痕怎么联防的？（回看步骤 4 自查：同一条链零协作成本）

**下一钩子**：闸门管"能不能"，预算管"还配不配"——下一版上预算计量与总额熔断（[05-预算与成本治理.md](05-预算与成本治理.md)）。

## 8. 全篇回归验证

**前置条件**：步骤 1-4 各步验证均通过。

| # | 操作 | 预期（PASS 判据） |
|---|------|------------------|
| 1 | `mvn clean compile` | `BUILD SUCCESS` |
| 2 | 02/03 篇重放 | 限流边界与留痕回放不变（闸门未破坏治理链） |
| 3 | 三档复验 | 三岔口行为稳定（规则未被漂移） |
| 4 | 追责演练 | 一次维护的全链（留痕+审计+台账）可重放 |

→ [05-预算与成本治理.md](05-预算与成本治理.md)

## 变更史

- 2026-10-31：初版（AgentScope 2.0.3 实证基线：`PermissionRule` 四参/`PermissionContextState.builder().mode/addAllowRule/addAskRule/addDenyRule`/`RequireUserConfirmEvent`/`ConfirmResult`/`Msg.METADATA_CONFIRM_RESULTS`/`ToolUseBlock.builder`（签名以本地 javap 为准）全按本地 jar 与 [教程 26-AgentScopeJava框架/06 篇] 口径）。
