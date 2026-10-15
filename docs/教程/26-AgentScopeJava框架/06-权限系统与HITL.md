# 权限系统与 HITL

> **定位**：本篇讲 AgentScope 的安全闸门——工具调用三态决策（allow/approve/deny）、五种权限模式、规则配置、以及人在环（HITL）确认流的完整闭环，约 30 分钟。读者画像：**初学者按序读**——§1 的一张图 + 一套门禁类比把三层决策讲透，§2 的五模式表按场景对号入座，§4 的确认流是 HITL 的核心（跟着时序图走一遍就懂），§5-6 是工作流与运维话题。前置阅读：[教程 26-AgentScopeJava框架/05-中间件五阶段]（`onActing` 是权限检查的挂点）、04 篇 §3（`ToolBase.checkPermissions`）。签名以本地 2.0.3 jar javap 实证为准。

## 1. 三态决策与三层组件

权限系统（`io.agentscope.core.permission`）拦截**每一次工具调用**，给出三态之一：**ALLOW**（执行）、**DENY**（拒绝，错误结果回给模型）、**ASK**（暂停等人）。类比写字楼的门禁：**ALLOW = 刷卡直接进；DENY = 门禁直接拦（且前台会通知你"这扇门不让进"）；ASK = 前台给业主打电话确认"有人找您，让进吗"**。决策由三层组件按序产生（类比：黑名单/访客登记规定/员工卡等级，三层各管一段）：

| 层 | 角色 | 可绕过性 |
|---|---|---|
| ① Rules | 按工具名 + 匹配模式配置的显式 allow/deny/ask 规则 | 静态预配置或用户接受建议规则后生效 |
| ② Mode | 全局策略，兜底所有未命中规则的调用 | 五种模式（§2） |
| ③ Built-in Checks | 工具自带的运行时输入检查（`ToolBase.checkPermissions`） | **不可绕过**——不受 Rules/Mode 覆盖 |

读图引导：一条工具调用从左到右过闸——规则优先、工具自带检查其次、模式兜底，任何一个环节出结果即停止。

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}", "flowchart": {"curve": "basis", "wrappingWidth": 280, "nodeSpacing": 14, "rankSpacing": 20}}}%%
flowchart LR
    IN["工具调用"] --> D{"deny 规则命中?"}
    D -->|是| DENY["DENY"]
    D -->|否| A{"ask 规则命中?"}
    A -->|是| ASK["ASK"]
    A -->|否| B{"工具自带检查<br/>checkPermissions"}
    B -->|"allow/deny/ask"| OUT2["按其结果"]
    B -->|passthrough| C{"allow 规则命中?"}
    C -->|是| ALLOW["ALLOW"]
    C -->|否| E{"mode 兜底判定"}
    E --> ALLOW
    E --> DENY
    E --> ASK
```

这个分层的取舍值得说一句（S28）：规则与模式是**配置期**知识（运维可管），工具自带检查是**代码期**知识（开发者写的"操作 prod- 前缀资源必须问人"）——两者分开，运维改策略不会意外关掉开发者的安全底线，这正是"内置检查不可绕过"的设计动机。类比：大楼规定（配置）改得再宽松，银行金库的门（代码级锁）还是要两把钥匙——制度管不到的地方，硬件兜底。

❓ 一问自查：三层组件哪一层即使在 `BYPASS` 模式下也照样生效？（答案：③ 工具自带的 `checkPermissions`——它是代码期的底线，任何模式都绕不过；deny 规则与危险路径保护同样在 BYPASS 下仍生效。）

## 2. 五种 PermissionMode

`PermissionMode` 枚举（javap 实证 5 值）：

| Mode | 行为 | 典型场景 |
|---|---|---|
| `DEFAULT` | 一切未命中规则的调用都要确认 | 最安全，默认值 |
| `ACCEPT_EDITS` | 自动放行工作目录内的文件操作 | 用户在场的活跃开发 |
| `EXPLORE` | 放行读、拒绝所有写与命令 | 只读探索、规划（12 篇 Plan Mode 的底层支撑） |
| `BYPASS` | 放行一切（deny 规则与危险路径**仍生效**） | 完全可信的沙箱环境 |
| `DONT_ASK` | 所有 ASK 自动降级为 DENY | 无人值守 CI / 定时任务 |

配置入口是 builder 的 `permissionContext(...)`（javap 实证 `PermissionContextState.builder()` 提供 `mode(...)` / `addAllowRule(...)` / `addAskRule(...)` / `addDenyRule(...)` / `addWorkingDirectory(...)`）：

```java
// AgentScope Java 2.0.3
import io.agentscope.core.permission.PermissionBehavior;
import io.agentscope.core.permission.PermissionContextState;
import io.agentscope.core.permission.PermissionMode;
import io.agentscope.core.permission.PermissionRule;

PermissionContextState permCtx = PermissionContextState.builder()
        .mode(PermissionMode.DEFAULT)
        .addAllowRule("safe_read",
                new PermissionRule("safe_read", null, PermissionBehavior.ALLOW, "userSettings"))
        .addAskRule("dangerous_delete",
                new PermissionRule("dangerous_delete", null, PermissionBehavior.ASK, "userSettings"))
        .addDenyRule("drop_table",
                new PermissionRule("drop_table", null, PermissionBehavior.DENY, "userSettings"))
        .build();
```

`PermissionRule` 四字段（record——Java 的不可变数据类，javap + 文档双证）：`toolName`（规则作用工具）、`ruleContent`（匹配模式，`null` = 该工具全部调用；语义由工具的 `matchRule()` 解释）、`behavior`（ALLOW/DENY/ASK/PASSTHROUGH）、`source`（来源标记：`userSettings`/`projectSettings`/`session`/`suggested`——用于区分"这条规则是用户配的还是系统建议的"）。

## 3. 工具自带的运行时检查与危险路径

每个工具可实现 `checkPermissions(toolInput, context)`，基于**真实入参**做判断，返回 `PermissionDecision` 的四个静态构造之一：`allow(message)` / `deny(message)` / `ask(message)` / `passthrough(message)`（最后者 = 我不表态，交给规则与模式）。这套检查**在 BYPASS 下照跑**。

框架对文件与 shell 类工具内置危险路径保护（`ToolDangerousPathConstants` 维护）：`.bashrc`/`.zshrc`、`.ssh/config` 与私钥、`.env`/`.aws/credentials`、`.git/`/`.kube/` 等——命中即强制 ASK，自定义工具可用 `@Tool(dangerousFiles=..., dangerousDirectories=...)` 追加。

## 4. HITL 确认流：暂停与恢复的完整闭环

权限判 ASK 时 Agent 暂停等人工。两种调用模式的交互面不同、恢复方式相同：

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}"}}%%
sequenceDiagram
    autonumber
    participant U as 用户/前端
    participant A as Agent
    participant T as 工具

    A->>A: 推理产出工具调用
    A->>U: RequireUserConfirmEvent（toolCalls 待确认列表）
    note over A: 暂停：generateReason=PERMISSION_ASKING
    U->>U: 展示工具名与入参，收集决策
    U->>A: 新 call 携带 metadata[METADATA_CONFIRM_RESULTS]=[ConfirmResult]
    alt 确认
        A->>T: 执行工具
        T-->>A: 结果 → 继续推理
    else 拒绝
        A->>A: 错误结果回给模型（LLM 可见，可换路重试）
    end
```

**流式模式**（前端实时界面）从事件流直接拿待确认列表：

```java
// AgentScope Java 2.0.3 —— 接收 + 恢复
import io.agentscope.core.event.ConfirmResult;
import io.agentscope.core.event.RequireUserConfirmEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.UserMessage;

AtomicReference<List<io.agentscope.core.message.ToolUseBlock>> pending = new AtomicReference<>();

agent.streamEvents(new UserMessage("删除 /tmp/important.txt"), ctx)
        .doOnNext(event -> {
            if (event instanceof RequireUserConfirmEvent confirm) {
                pending.set(confirm.getToolCalls());     // 待确认的 ToolUseBlock 列表
                confirm.getToolCalls().forEach(tc ->
                        System.out.println("待确认: " + tc.getName() + " " + tc.getInput()));
            }
        }).blockLast();

// 收集用户决策后，构建确认结果附在 metadata 恢复
List<ConfirmResult> results = pending.get().stream()
        .map(tc -> new ConfirmResult(/* confirmed= */ true, /* toolCall= */ tc))
        .toList();

UserMessage resume = UserMessage.builder()
        .metadata(Map.of(Msg.METADATA_CONFIRM_RESULTS, results))   // 约定常量键（javap 实证）
        .build();
Msg finalReply = agent.call(List.of(resume), ctx).block();
```

两种模式对照：

| | 阻塞 `call()` | 流式 `streamEvents()` |
|---|---|---|
| 拿待确认列表 | 返回 `Msg` 中筛 `ToolUseBlock`（state=`ASKING`），`generateReason=PERMISSION_ASKING` | `RequireUserConfirmEvent.getToolCalls()` 直取 |
| 恢复方式 | 相同：`ConfirmResult` 附 metadata 发起新 `call` | 相同 |
| 适用 | REST API / 简单同步服务 | SSE / WebSocket / 实时 UI |

**建议规则**机制（ASK 时框架自动生成）：确认时接受建议规则，未来相同调用自动放行不再打扰——这是权限系统"越用越顺手"的关键，也呼应 Claude Code 的权限记忆体验。类比：前台第一次给陌生访客打电话确认，你顺手说"以后他来都直接放行"——下次他就刷员工卡了。

❓ 一问自查：用户拒绝了工具调用，模型会拿到什么？（答案：一条 DENIED 状态的错误结果——模型看得见"被拒了"，于是会换一条路重试（比如改用不需要确认的工具），而不是一头撞在墙上一动不动。）

## 5. 外部执行工具：把执行权交出进程

`externalTool = true` 的工具（04 篇规格表）根本不在 Agent 进程内执行——Agent 调它时发 `RequireExternalExecutionEvent` 并暂停，**由人工或外部系统**完成操作后，把 `ToolResultBlock` 结果回传恢复。这是"下单要人工复核""审批要走 OA"类工作流的底座：

```java
// AgentScope Java 2.0.3 —— 外部执行结果回传
List<io.agentscope.core.message.ToolResultBlock> results = new ArrayList<>();
for (var tc : externalEvent.getToolCalls()) {          // 从事件拿待执行调用
    String output = runExternalOperation(tc.getName(), tc.getInput()); // 真实外部操作
    results.add(io.agentscope.core.message.ToolResultBlock.builder()
            .id(tc.getId()).name(tc.getName())
            .output(List.of(io.agentscope.core.message.TextBlock.builder().text(output).build()))
            .state(io.agentscope.core.message.ToolResultState.SUCCESS)
            .build());
}
// 回传：作为下一次 call 的输入消息（校验通过后注入上下文，回复 ID 对齐）
```

恢复后 Agent 先发 `ExternalExecutionResultEvent`（与原请求同 `replyId`），再从中断处继续推理。

## 6. 无人值守与运行期切换

CI/定时任务配 `DONT_ASK`（ASK→DENY 自动拒，绝不阻塞等输入）+ 精确的 allow 白名单。运行期还有"危险开关"式的动态切换（javap 实证 `setPermissionMode` / `getPermissionMode` 在 ReActAgent 与 HarnessAgent 上都有，`(RuntimeContext, mode)` 与 `(userId, sessionId, mode)` 两套重载）：

```java
// AgentScope Java 2.0.3 —— 按 session 临时提权（建议配合沙箱）
agent.setPermissionMode(ctx, PermissionMode.BYPASS);   // 全放开（deny 规则仍生效）
// ... 执行需要完整权限的步骤 ...
agent.setPermissionMode(ctx, PermissionMode.DEFAULT);  // 恢复管控
```

> **❗ 警告**：`BYPASS` 应是显式按 session 的主动操作且配合沙箱（11 篇）；无人值守但保留管控用 `DONT_ASK` 而不是 `BYPASS`——前者把"问人"变成"拒绝"，后者把"问人"变成"放行"，风险方向完全相反。一句话记忆：**DONT_ASK 是"没人可问就别做"，BYPASS 是"不用问都能做"**。

❓ 一问自查：定时巡检 Agent 凌晨三点跑到一个需要 ASK 的操作，`DONT_ASK` 模式下会发生什么？（答案：自动降级为 DENY——工具拿到拒绝结果，Agent 换路或报告"该操作需人工"，绝不会挂在那里等人到天亮。）

## 7. 适用与不适用

**适用**：任何执行写操作/资金操作/生产资源操作的 Agent 都应有权限层；多租户下按租户差异化策略（`PermissionContextState` 是 `AgentState` 的一部分，随会话持久化，07 篇）；审批类工作流（外部执行工具）。

**不适用**：deny 规则与危险路径不是性能优化选项——不要为了测试方便全量 `BYPASS` 跑生产；权限系统不管模型输出的内容合规（那是护栏与内容安全的领域，本体系 [教程 12-Agent安全深度] 承接）。

## 8. 小结

金句：**规则管例外，模式管基调，工具自带检查管输入——"模型提议，代码执行，人裁决"，这三句话就是 HITL 的全部。**

合上书自测：

1. 三层组件的求值顺序？哪层在 `BYPASS` 下仍生效？
2. `DONT_ASK` 与 `BYPASS` 对 ASK 决策的处理有何本质不同？各适合什么场景？
3. 阻塞模式与流式模式下，分别从哪里拿到待确认的工具调用？恢复方式相同吗？
4. `externalTool = true` 的工具，`callAsync` 需要实现吗？结果怎么回到 Agent？

下一钩子：确认结果、会话历史、权限规则这些东西"存在哪"才能让 Agent 重启后一切如初？下一篇进入状态持久化——无状态引擎、`AgentState` 快照与跨进程恢复。

---

**变更史**：2026-10-14 初版（PermissionMode 五值/PermissionContextState builder/ConfirmResult 常量键/setPermissionMode 重载 javap 实证；决策流程与建议规则语义来自官方文档 2026-10 快照）。2026-10-15 初学者适配（定位降门槛 + 门禁三态/金库两把钥匙/前台记忆访客类比 + record 白话 + 四处一问自查；技术层零回退）。
