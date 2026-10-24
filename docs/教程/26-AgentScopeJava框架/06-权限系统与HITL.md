# 权限系统与 HITL

> **定位**：本篇讲 AgentScope 的安全闸门——工具调用三态决策（allow/approve/deny）、五种权限模式、规则配置、以及人在环（HITL）确认流的完整闭环，约 30 分钟。读者画像：**初学者按序读**——§1 的一张图 + 一套门禁类比把三层决策讲透，§2 的五模式表按场景对号入座（§2.1 区分"白名单"与"权限规则"两道门），§3.1 是 2.0.3 源码实证边界（生产前必读），§4 的确认流是 HITL 的核心（§4.1 触发点、§4.2 恢复校验、§4.3 与 11/09 正本分工；跟着时序图走一遍就懂），§5-6 是工作流与运维话题。前置阅读：[教程 26-AgentScopeJava框架/05-中间件五阶段]（`onActing` 是权限检查的挂点）、04 篇 §3（`ToolBase.checkPermissions`）。签名以本地 2.0.3 jar javap 实证为准。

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

### 2.1 工具白名单与权限规则：两道不同的门

初学者最容易把 `tools.json` 的 `allow/deny` 和权限系统的 `allow/deny` 当成同一件事。它们其实是**两道门**：第一道决定"模型看不看得见这个工具"，第二道决定"看得见的工具能不能执行"。

| 机制 | 在哪配 | 作用对象 | 生效时机 | 被拦下的表现 |
|---|---|---|---|---|
| **工具白名单**（`tools.json` `allow` / `deny`） | 工作区文件（Harness 层） | `Toolkit` 里的工具注册表 | `build()` 后、模型调用前 | 工具**从清单里消失**，模型根本看不到，也就不会调用 |
| **权限规则**（`PermissionRule`） | `PermissionContextState`（core 层） | 已注册、模型可见的工具调用 | 每次工具执行前 | 工具仍在清单里，调用被 `DENY`（错误结果回给模型）或 `ASK`（暂停等人） |
| **工具自检**（`ToolBase.checkPermissions`） | 工具代码 | 单次调用的真实入参 | 规则未直接命中时 | 返回 `ALLOW` / `DENY` / `ASK` / `PASSTHROUGH`，`DENY`/`ASK` 不可被模式绕过 |
| **外部执行**（`externalTool=true`） | 工具注册时 | 该工具的全部调用 | 执行前 | 不执行本地逻辑，挂起等外部结果（§5） |

三条推论：

1. **白名单不是"权限系统"的替代品**：它减少能力面（模型看不到就不会调），但不处理"模型看到了、参数是否危险、要不要问人"——那要靠权限规则与工具自检；
2. **权限规则不是"隐藏工具"**：被 `DENY` 的工具模型仍然看得见，只是每次调用都拿到拒绝结果；如果不想让模型反复尝试，应该在白名单层移除它，而不是只配 deny 规则；
3. **两层都要考虑提示注入**：白名单挡住"没暴露的能力"，权限挡住"暴露了但不该执行的动作"——两者叠加才是纵深（17 篇展开）。

> **💡 提示**：`tools.json` 的 `allow` 只过滤**目录型工具**（`read_file` / `write_file` / `web_search` 这类产品能力），Harness 平台编排工具（`agent_spawn` / `team` / `plan_*` / `task_*` 等）会自动豁免 `allow`；但 `deny` 谁都能删。2.0.3 源码 `HarnessPlatformTools` 维护这份豁免名单——08 篇 §4.1 有完整口径。

## 3. 工具自带的运行时检查与危险路径

每个工具可实现 `checkPermissions(toolInput, context)`，基于**真实入参**做判断，返回 `PermissionDecision` 的四个静态构造之一：`allow(message)` / `deny(message)` / `ask(message)` / `passthrough(message)`（最后者 = 我不表态，交给规则与模式）。这套检查**在 BYPASS 下照跑**。

框架对文件与 shell 类工具内置危险路径保护（`ToolDangerousPathConstants` 维护）：`.bashrc`/`.zshrc`、`.ssh/config` 与私钥、`.env`/`.aws/credentials`、`.git/`/`.kube/` 等——命中即强制 ASK，自定义工具可用 `@Tool(dangerousFiles=..., dangerousDirectories=...)` 追加。

### 3.1 2.0.3 实证边界：文档口径与源码行为的六处差异

权限系统是全夹"文档写得比代码宽"最集中的地方。下面六条都以 2.0.3 sources jar 逐行核对为准——**不是要推翻文档，而是告诉你哪些能力在 2.0.3 需要自己接线、哪些默认值不要想当然**：

| 能力 | 官方文档/直觉口径 | 2.0.3 源码实况 | 你该怎么做 |
|---|---|---|---|
| **`DONT_ASK`** | 所有 ASK 自动降级为 DENY | 只有**兜底 ASK**（规则/模式都未命中时的默认 ASK）被降级；**显式 ask 规则与工具自检返回的 ASK 都不降级** | 无人值守场景别配显式 ask 规则、也别让工具返回 ASK；要拦就配 deny 规则（`PermissionEngine.checkAskRules` 直接返回 ASK，不经过 `DONT_ASK` 转换） |
| **`BYPASS`** | 放行一切（deny 规则仍生效） | 求值顺序是 deny 规则 → ask 规则 → 工具自检 → allow 规则 → **最后才是 BYPASS**；显式 ask 规则与工具自检的 ASK 在 BYPASS 下仍会暂停 | 把 BYPASS 当"兜底放行"而不是"无条件全放行"；要真全放行，还得清掉 ask 规则并确认工具自检不会 ASK |
| **默认上下文** | `DEFAULT` 模式下，一切未命中规则的调用都要确认 | 若 `PermissionContextState` 是"trivial"（`mode=DEFAULT` 且没有任何规则/工作目录），`ReActAgent` **不启用权限引擎**（`useEngine=false`），只看工具自检；普通工具返回 `PASSTHROUGH` 即直接放行 | 想让普通工具默认都要确认，至少配一条规则/工作目录，或显式使用非 `DEFAULT` 模式——"什么都不配"不等于"默认全问" |
| **`ACCEPT_EDITS`** | 工作目录内的文件编辑自动放行 | `PermissionEngine` 只实现了"只读工具自动放行"；`workingDirectories` 被存进上下文但**引擎未读取**，写工具仍走 allow 规则/默认 ASK | 别依赖它自动批准写操作；要放行编辑就配 allow 规则或改用更明确的策略 |
| **危险路径保护** | 命中 `.env`/`.ssh` 等即强制 ASK | `ToolDangerousPathConstants` 与 `ToolBase.isDangerousPath()` 都在，但 2.0.3 内置工具**没有调用点**；`@Tool(dangerousFiles=...)` 只把名单写进 `ToolBase` 字段，也不会自动触发 ASK | 自己写 `ToolBase` 子类，在 `checkPermissions` 里调用 `isDangerousPath(...)`；或直接在工具代码里拒绝敏感路径 |
| **建议规则持久化** | 接受建议规则后"以后都放行" | 规则只加入**当前 `PermissionEngine` 实例**，没有回写 `AgentState.permissionContext`；配了 `stateStore` 时每次 `call` 都会从状态重建引擎 | 别把建议规则当永久策略：配了 store 时它连下一次 `call` 都撑不到；要长期放行，把规则写进 `PermissionContextState` 初始化或状态里 |

> **⚠️ 注意**：这不是说这些能力"不能用"，而是说**默认不会替你做**。安全相关的默认值永远要按源码核实一遍——"文档说会 ASK"和"代码里真的调了 ASK"之间，可能差一次接线。本表是本篇最重要的生产提醒。

❓ 一问自查：你在 CI 里配了 `DONT_ASK`，又给"发邮件"工具配了一条 ask 规则，凌晨任务会怎样？（答案：仍会暂停等确认——`DONT_ASK` 只降级兜底 ASK，显式 ask 规则直接返回 ASK；正确做法是配 deny 规则，或干脆不注册这个工具。）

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

### 4.1 HITL 的触发点：三个规范入口 + 一个自定义

"人在回路"在 AgentScope 里不是单一路径。凡是"Agent 自己不能决定、需要把决定权交给外部"的时刻，都走暂停-恢复协议，但触发源与恢复载荷不同：

| 触发点 | 触发条件 | 流出的事件 | 暂停时的 `GenerateReason` | 恢复载荷 |
|---|---|---|---|---|
| **权限确认** | 权限引擎判 `ASK`（规则/模式/工具自检任一） | `RequireUserConfirmEvent`（携带待确认 `ToolUseBlock` 列表） | `PERMISSION_ASKING` | `List<ConfirmResult>` 放进 `Msg.METADATA_CONFIRM_RESULTS` |
| **外部执行** | 工具标 `externalTool=true` | `RequireExternalExecutionEvent` | `TOOL_SUSPENDED` | `List<ToolResultBlock>`（真实执行结果） |
| **计划批准** | Plan Mode 的 `PlanExitTool` 自检恒返回 ASK（12 篇） | 同"权限确认"（走同一条 `RequireUserConfirmEvent`） | `PERMISSION_ASKING` | 同权限确认：`ConfirmResult` |
| **自定义暂停** | 中间件发 `RequestStopEvent` | 由中间件自己决定事件形态 | `MIDDLEWARE_STOP_REQUESTED` 等 | 直接再发一次无参 `call()`（若暂停时留有未完成工具，框架从行动阶段续跑） |

四个触发点共享同一个设计原则：**暂停不是抛异常，而是把"当前状态 + 待决定事项"作为一等数据交出去**。所以恢复时不需要"重放整段对话"，只需要交回"决定结果"。

### 4.2 恢复协议的校验语义：不是随便塞一个列表就能续跑

权限确认的恢复载荷不是"信任调用方"的——2.0.3 在 `doCallInner` 入口会先校验当前会话是否存在 `ASKING` 工具调用，再逐条核对 `ConfirmResult`：

| 校验/处理 | 规则 | 违反时 |
|---|---|---|
| 载荷存在性 | 有 `ASKING` 调用但本次 `call` 没带确认结果 | 抛 `IllegalStateException`，异常消息会列出待确认工具并给出构造 `UserMessage` 的示例 |
| 非空 | `ConfirmResult` 与其 `toolCall` 都不能为 `null` | 抛 `IllegalStateException` |
| ID 非空 | `toolCall.id` 不能为空 | 抛 `IllegalStateException` |
| 不重复 | 同一 `toolCall.id` 不能出现两次 | 抛 `IllegalStateException` |
| 归属正确 | 只能确认**当前处于 `ASKING`** 的调用 | 引用过期/无关 ID 时抛 `IllegalStateException` |
| 子集允许 | 可以只确认一部分 | 未覆盖的调用保持 `ASKING`，恢复轮次会重新走权限判定 |
| 确认 = 放行 | `confirmed=true`：把调用提升为 `ALLOWED`（**可携带用户改过的 `ToolUseBlock`**，即支持"改参数后批准"） | — |
| 确认 = 拒绝 | `confirmed=false`：写入一条 `DENIED` 的工具结果，模型看得见 | — |
| 附带规则 | `ConfirmResult` 上的 `PermissionRule` 会加入当前会话的权限引擎 | 仅当前引擎实例内生效；配了 store 时下一次 `call` 重建引擎即丢（§3.1 末行） |

两个由此推出的工程结论：

1. **恢复必须是"新 call"，不是"在旧流上回消息"**：暂停时原 `Flux` 已经结束；恢复是拿新 `UserMessage` 再调一次 `call`，框架识别出"当前有 ASKING 调用"后先处理确认结果、再从行动阶段续跑（不会重新推理一遍）；
2. **"改参数后批准"是官方能力**：用户在确认时可以修改 `ToolUseBlock` 的入参（例如把删除路径从 `/data` 改成 `/tmp/test`），确认后框架用修改过的调用执行——这比"只能同意/拒绝"更适合高危操作。

> **⚠️ 注意**：如果你在恢复时收到的异常消息是"Agent is paused for human-in-the-loop confirmation..."，先别怀疑框架——它通常在提示你"上次会话在同一个 `(agentId, sessionId)` 下暂停过，而这次调用没带确认结果"。要么补确认，要么换新会话/清状态。

### 4.3 与教程 11/09 HITL 正本的分工：制度设计与协议落地

本体系里"人在回路"有两篇正主，分工一句话：**设计审批制度看 [教程 11-企业级架构主干/09-Human-in-the-Loop与审批流]，实现 AgentScope 的暂停/恢复看本篇**。

| 关注点 | 11/09 HITL 正本 | 26/06 本篇 |
|---|---|---|
| 审批角色与流程 | 谁审、几级审、会签/或签、升级路径 | 不设计组织流程，只提供三态决策与暂停协议 |
| 超时与兜底 | 超时催办、自动升级、无人值守策略 | 提供 `DONT_ASK`（ASK→DENY）等机制，具体 SLA 由业务层定 |
| 审计与合规 | 审批记录、留痕、可追溯、权限分离 | 提供事件与状态快照（02/07 篇），审计存储由你的系统决定 |
| 协议与恢复 | 不涉及具体框架 API | `ConfirmResult` / `ToolResultBlock` / metadata 键的精确形态 |

所以两篇不重复：11/09 回答"审批这件事在企业里应该怎么组织"，26/06 回答"AgentScope 用哪个类、哪个事件、哪个 metadata 键把它落下来"。做平台时先读 11/09 定制度，再回本篇选机制。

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

**本篇之后的路**：07 篇讲权限决策与 HITL 暂停态如何随 `AgentState` 落盘、重启后怎么续跑；11 篇讲沙箱（把"批准后的执行"关进隔离环境）；12 篇讲 Plan Mode（计划批准复用本篇的 ASK 协议）。生产上线前，§3.1 的六条实证边界建议逐条对照你的配置。

---

**变更史**：2026-10-14 初版（PermissionMode 五值/PermissionContextState builder/ConfirmResult 常量键/setPermissionMode 重载 javap 实证；决策流程与建议规则语义来自官方文档 2026-10 快照）。2026-10-15 初学者适配（定位降门槛 + 门禁三态/金库两把钥匙/前台记忆访客类比 + record 白话 + 四处一问自查；技术层零回退）。2026-10-24 知识深化（新增 §2.1 工具白名单 vs 权限规则两道门 + 四机制对照；§3.1 2.0.3 源码实证六处差异（DONT_ASK 只降兜底 ASK / BYPASS 不绕 ask 规则 / 默认 trivial 上下文不启用引擎 / ACCEPT_EDITS 未读工作目录 / 危险路径无内置调用点 / 建议规则不回写状态）；§4.1 三类规范触发点 + 自定义暂停；§4.2 恢复载荷七项校验语义与"改参数后批准"能力；§4.3 与 11/09 HITL 正本分工表；全部依据 2.0.3 `PermissionEngine` / `PermissionContextState` / `ReActAgent.CallExecution` sources 逐行核对，既有技术层零改动）。
