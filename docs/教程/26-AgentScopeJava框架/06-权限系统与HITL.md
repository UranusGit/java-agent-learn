# 权限系统与 HITL

> **定位**：本篇讲 AgentScope 的安全闸门——工具调用三态决策（allow/approve/deny）、五种权限模式、规则配置、以及人在环（HITL）确认流的完整闭环，约 30 分钟。读者画像：**初学者按序读**——§1 的一张图 + 一套门禁类比把三层决策讲透，§2 的五模式表按场景对号入座（§2.1 区分"白名单"与"权限规则"两道门），§3.1 是 2.0.3 源码实证边界（生产前必读），§4 的确认流是 HITL 的核心（§4.1 触发点、§4.2 恢复校验、§4.3 与 11/09 正本分工；跟着时序图走一遍就懂），§5-6 是工作流与运维话题，§7 是企业级应用场景（速查表按行业查 + 6 个可跑 demo，场景一~四零 Key 直跑）。前置阅读：[教程 26-AgentScopeJava框架/05-中间件五阶段]（`onActing` 是权限检查的挂点）、04 篇 §3（`ToolBase.checkPermissions`）。签名以本地 2.0.3 jar javap 实证为准。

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
| **工具自检**（`ToolBase.checkPermissions`） | 工具代码 | 单次调用的真实入参 | 规则未直接命中时 | 返回 `ALLOW` / `DENY` / `ASK` / `PASSTHROUGH`，`DENY`/`ASK` 不可被模式绕过（2.0.3 细化：工具 ASK 分软硬——§3.1 有专行） |
| **外部执行**（`externalTool=true`） | 工具注册时 | 该工具的全部调用 | 执行前 | 不执行本地逻辑，挂起等外部结果（§5） |

三条推论：

1. **白名单不是"权限系统"的替代品**：它减少能力面（模型看不到就不会调），但不处理"模型看到了、参数是否危险、要不要问人"——那要靠权限规则与工具自检；
2. **权限规则不是"隐藏工具"**：被 `DENY` 的工具模型仍然看得见，只是每次调用都拿到拒绝结果；如果不想让模型反复尝试，应该在白名单层移除它，而不是只配 deny 规则；
3. **两层都要考虑提示注入**：白名单挡住"没暴露的能力"，权限挡住"暴露了但不该执行的动作"——两者叠加才是纵深（17 篇展开）。

> **💡 提示**：`tools.json` 的 `allow` 只过滤**目录型工具**（`read_file` / `write_file` / `web_search` 这类产品能力），Harness 平台编排工具（`agent_spawn` / `team` / `plan_*` / `task_*` 等）会自动豁免 `allow`；但 `deny` 谁都能删。2.0.3 源码 `HarnessPlatformTools` 维护这份豁免名单——08 篇 §4.1 有完整口径。

## 3. 工具自带的运行时检查与危险路径

每个工具可实现 `checkPermissions(toolInput, context)`，基于**真实入参**做判断，返回 `PermissionDecision` 的四个静态构造之一：`allow(message)` / `deny(message)` / `ask(message)` / `passthrough(message)`（最后者 = 我不表态，交给规则与模式）。这套检查**在 BYPASS 下照跑**。

框架对文件与 shell 类工具内置危险路径保护（`ToolDangerousPathConstants` 维护）：`.bashrc`/`.zshrc`、`.ssh/config` 与私钥、`.env`/`.aws/credentials`、`.git/`/`.kube/` 等——命中即强制 ASK，自定义工具可用 `@Tool(dangerousFiles=..., dangerousDirectories=...)` 追加。

### 3.1 2.0.3 实证边界：文档口径与源码行为的七处差异

权限系统是全夹"文档写得比代码宽"最集中的地方。下面七条都以 2.0.3 sources jar 逐行核对为准——**不是要推翻文档，而是告诉你哪些能力在 2.0.3 需要自己接线、哪些默认值不要想当然**：

| 能力 | 官方文档/直觉口径 | 2.0.3 源码实况 | 你该怎么做 |
|---|---|---|---|
| **`DONT_ASK`** | 所有 ASK 自动降级为 DENY | 只有**兜底 ASK**（规则/模式都未命中时的默认 ASK）被降级；**显式 ask 规则与工具自检返回的 ASK 都不降级** | 无人值守场景别配显式 ask 规则、也别让工具返回 ASK；要拦就配 deny 规则（`PermissionEngine.checkAskRules` 直接返回 ASK，不经过 `DONT_ASK` 转换） |
| **`BYPASS`** | 放行一切（deny 规则仍生效） | 求值顺序是 deny 规则 → ask 规则 → 工具自检 → allow 规则 → **最后才是 BYPASS**；显式 ask 规则与工具自检的**硬 ASK**（见下一条）在 BYPASS 下仍会暂停 | 把 BYPASS 当"兜底放行"而不是"无条件全放行"；要真全放行，还得清掉 ask 规则并确认工具自检不会返回硬 ASK |
| **工具自检返回的 ASK** | 返回 `ask(...)` 即暂停等人（`DENY`/`ASK` 不可绕过） | 引擎只认**硬 ASK**：`decisionReason` 含 `safety`（大小写不敏感）才在 allow 规则/BYPASS 之前短路；静态工厂 `ask(message)` 不带 reason，是**建议性软 ASK**——引擎继续走规则表，allow 规则可把它放行（软 ASK 的消息也被替换丢弃） | 工具自检的 ASK 一律用 `PermissionDecision.builder()` 显式写 `.decisionReason("safety: ...")`；依赖静态工厂的"暂停"靠不住（软/硬实跑对照见 §7.3 场景二） |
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

## 7. 企业级应用场景

前面几节你搭起来的是"学习态"的权限闸门与确认流；这一节把它放到企业现场——本篇的全部机制（**三态决策、五模式、规则表、工具自检、暂停-恢复协议、外部执行**）在不同行业里反复解决的是同一类工程问题：**Agent 能力越强，"谁批准它动手"就越要讲清楚**。先按行业查速查表，再看 6 个重点场景的可运行 demo（每个都自带完整装配，照抄即可独立运行）。

> **验证口径两档（为什么有的场景给原文、有的只给形态）**：**确定性场景**走纯框架 API、代码路径里零模型调用——预期输出由代码决定，可逐字照抄（下文原文均为 /tmp 实跑取证）；**LLM 调用场景**的输出是模型生成内容，措辞每次不同——只描述结构形态、**以实际返回为准**，demo 全部经 `mvn compile` 编译验证（编译通过 = 用到的 API 真实存在）。这也呼应 §4 的口径：暂停-恢复是确定性协议，暂停前后模型说什么则不保证。

### 7.1 场景速查总表（按行业查）

查法三步：先在"现场"列找到你的业务 → 对照"卡点"是否就是你的疼处 → 按"落点"回到本篇对应节抄机制。

| 行业 | 现场 | 卡点 | 落点 |
|---|---|---|---|
| 电商零售 | 运营后台 Agent 连着商品库 | 改价/清库存类工具一放到底，误操作直接伤库存与价格 | §1 三态决策 + §2 规则注册：deny 挡死清库、ask 审批改价、allow 放行查询（§7.3 场景一） |
| 电商零售 | 营销 Agent 夜间批量调价 | 凌晨没人审批，任务挂到天亮 | §2 `DONT_ASK` + §6 无人值守：兜底 ASK 自动降级 DENY（§7.3 场景三） |
| 金融支付 | 客户资金操作助手 | 大额转账和小额查询同一套策略，合规审不过 | §3 工具自检读真实入参：金额超阈值强制问人（§7.3 场景二） |
| 金融支付 | 审批台对接 Agent 发起付款 | 同意/拒绝二选一不够，金额要改对才能放 | §4.2 恢复协议：确认可携带改过的 `ToolUseBlock`（§7.3 场景五） |
| 金融支付 | 多个调试 Agent 共用沙箱 | 以为 BYPASS=全放行，红线悄悄失效 | §3.1 的 BYPASS 行 + §6 警告：BYPASS 是兜底放行，deny/ask 规则照配（§7.3 场景四） |
| IT 运维 | 巡检 Agent 自动执行变更 | 生产变更由 Agent 进程直接动手 | §5 外部执行：`externalTool=true` 交运维平台执行后回传（§7.3 场景六） |
| IT 运维 | CI 流水线里的无人值守 Agent | 卡在权限确认等输入，流水线超时 | §2 `DONT_ASK`：没人可问就拒绝，绝不阻塞（§3.1 的 DONT_ASK 行） |
| IT 运维 | 沙箱调试临时提权 | 调试完忘记把模式切回来 | §6 `setPermissionMode` 按 session 显式切换 + 用完恢复 DEFAULT |
| 企业服务 SaaS | 每租户差异化权限策略 | 一套全局规则吃所有租户 | §2 `PermissionContextState` 随 `AgentState` 持久化，按会话各配各的（07 篇） |
| 企业服务 SaaS | 审批记忆"越用越顺手" | 同一类操作反复弹确认，用户烦 | §4 建议规则：确认时接受建议规则，同类调用不再打扰（配 store 不回写——§3.1 末行） |
| 医疗健康 | 病历 Agent 接导出功能 | 患者隐私导出必须永远拒绝 | §2 deny 规则 + §3.1：deny 在任何模式（含 BYPASS）下生效（§7.3 场景四） |
| 医疗健康 | 科室助手要读敏感病历 | 读可以，但每次都得有人点头 | §2 显式 ask 规则：命中即 ASK，换模式也去不掉（§7.3 场景四） |
| 政务与内容 | 公文起草 Agent 带审批链 | 审批制度有一套组织流程，框架层怎么接 | §4.3 分工：制度设计看 11/09 正本，协议落地用本篇暂停-恢复 |
| 政务与内容 | 催办系统接入暂停态 | Agent 暂停后前端拿不到"待办什么" | §4 流式出口：`RequireUserConfirmEvent.getToolCalls()` 直取待确认清单 |
| 政务与内容 | 编辑 Agent 自动发稿 | 发布动作要不要每篇都审 | §2 五模式对号入座：活跃期 `ACCEPT_EDITS` 提效、发布走 ask（注意 §3.1 的 ACCEPT_EDITS 行：2.0.3 未读工作目录） |

### 7.2 demo 工程：test72（一次给全，照抄即可跑）

六个场景共用一个纯 Java 小工程（非 Boot——本夹正文的惯例形态），逐场景一个 main 类。工作区目录统一落 `target/`（`mvn clean` 即带走，不污染工程根）。

```
test72/
├── pom.xml                                   # 依赖与编译配置（下方全文）
└── src/main/java/test/test72/
    ├── Scene01OpsPermissionGate.java         # 场景一：电商工具闸门——规则三表 + 引擎直驱（确定性·实跑）
    ├── Scene02TransferSelfCheck.java         # 场景二：金融转账金额自检——软/硬 ASK 对照（确定性·实跑）
    ├── Scene03UnattendedDontAsk.java         # 场景三：无人值守 DONT_ASK 边界（确定性·实跑）
    ├── Scene04BypassNotFreePass.java         # 场景四：BYPASS 实况——兜底放行不是全放行（确定性·实跑）
    ├── Scene05ApprovalConsoleHitl.java       # 场景五：审批台 HITL 暂停-恢复（LLM·形态档）
    └── Scene06ExternalTicketRun.java         # 场景六：运维工单外部执行交接（LLM·形态档）
```

pom.xml 全文（坐标与版本和本夹 01 篇 §2 依赖块逐字一致）：

```xml
<?xml version="1.0" encoding="UTF-8"?>
<!-- 企业级场景 demo 工程：坐标与版本与本夹正文 01 篇 §2 依赖块逐字一致 -->
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 http://maven.apache.org/xsd/maven-4.0.0.xsd">
    <modelVersion>4.0.0</modelVersion>

    <groupId>test</groupId>
    <artifactId>test72</artifactId>
    <version>1.0.0</version>
    <packaging>jar</packaging>

    <properties>
        <!-- 本体系编译目标 Java 21（AgentScope 要求 JDK 17+） -->
        <maven.compiler.source>21</maven.compiler.source>
        <maven.compiler.target>21</maven.compiler.target>
        <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
        <!-- 默认主类；逐场景运行时用 -Dexec.mainClass 覆盖 -->
        <exec.mainClass>test.test72.Scene01OpsPermissionGate</exec.mainClass>
    </properties>

    <dependencies>
        <!-- 工程层：传递引入 agentscope-core（权限系统全在 core，本夹各场景不引额外模块） -->
        <dependency>
            <groupId>io.agentscope</groupId>
            <artifactId>agentscope-harness</artifactId>
            <version>2.0.3</version>
        </dependency>
        <!-- 模型扩展模块：仅场景五/六（LLM 形态档）用 OpenAIChatModel 装配，确定性场景不发起调用 -->
        <dependency>
            <groupId>io.agentscope</groupId>
            <artifactId>agentscope-extensions-model-openai</artifactId>
            <version>2.0.3</version>
        </dependency>
    </dependencies>

    <build>
        <plugins>
            <!-- exec 跑法：mvn compile exec:java -Dexec.mainClass=test.test72.Scene01OpsPermissionGate -->
            <plugin>
                <groupId>org.codehaus.mojo</groupId>
                <artifactId>exec-maven-plugin</artifactId>
                <version>3.6.4</version>
            </plugin>
        </plugins>
    </build>
</project>
```

统一跑法（在 `test72/` 目录下，逐场景换 `-Dexec.mainClass`）：

```bash
mvn compile exec:java -Dexec.mainClass=test.test72.Scene01OpsPermissionGate
```

环境变量两句话：**确定性场景**（一/二/三/四）不发起模型调用，全程连 `MODEL_API_KEY` 都不需要——权限引擎 `PermissionEngine` 是 public 构造（javap 实证），可以脱离 Agent 直接驱动，这是单测与学习态最舒服的入口；**LLM 场景**（五/六）要真实 Key 才会得到模型回复。

### 7.3 重点场景

#### 场景一：电商运营后台的工具闸门——deny 挡死、ask 审批、allow 放行（确定性·实跑）

- **业务现场**：运营 Agent 连着商品库，能查商品、改价格、清库存。运营组的红线很清楚：查询随便用、改价要审批留痕、清库存永远不许。
- **痛点**：三种诉求一刀切就出事——全放行等于把生产库交给模型；全问人则查询也被打断。而且"没配规则的工具"要有个默认基调。
- **落点**：§1 三态决策 + §2 规则注册——`addDenyRule`/`addAskRule`/`addAllowRule` 三张表各管一条红线，没命中的走模式兜底（DEFAULT = 问人）。
- **设计要点**：规则注册后先打印清单再逐工具判定——`PermissionContextState` 的三张规则表有只读视图（javap 实证），上线前"打印一遍规则"是最便宜的审计。

```java
// src/main/java/test/test72/Scene01OpsPermissionGate.java
package test.test72;

import io.agentscope.core.permission.PermissionBehavior;
import io.agentscope.core.permission.PermissionContextState;
import io.agentscope.core.permission.PermissionDecision;
import io.agentscope.core.permission.PermissionEngine;
import io.agentscope.core.permission.PermissionMode;
import io.agentscope.core.permission.PermissionRule;
import io.agentscope.core.tool.ToolBase;
import java.util.Map;

/**
 * 场景一：电商运营后台的工具闸门——deny 挡死、ask 审批、allow 放行、其余兜底问人。
 * 运营 Agent 挂四个工具：商品查询（随便用）、改价（要审批）、清库存（永远拒绝）、
 * 审计日志（没配规则，走模式兜底）。规则注册后先打印清单，再逐工具过引擎。
 * 纯框架 API、零模型调用——预期输出逐字确定（PermissionEngine 是 public 构造，可脱离 Agent 直接驱动）。
 */
public class Scene01OpsPermissionGate {

    public static void main(String[] args) {
        // 权限上下文：DEFAULT 模式 + 三张规则表各配一条（ruleContent "*" = 全量命中，语义由工具 matchRule 解释）
        PermissionContextState permCtx = PermissionContextState.builder()
                .mode(PermissionMode.DEFAULT)
                .addAllowRule("product_search",
                        new PermissionRule("product_search", "*", PermissionBehavior.ALLOW, "userSettings"))
                .addAskRule("price_update",
                        new PermissionRule("price_update", "*", PermissionBehavior.ASK, "userSettings"))
                .addDenyRule("clean_inventory",
                        new PermissionRule("clean_inventory", "*", PermissionBehavior.DENY, "userSettings"))
                .build();

        // 引擎从上下文快照规则表——public 构造器，学习/单测里可以脱离 Agent 直接驱动（javap 实证）
        PermissionEngine engine = new PermissionEngine(permCtx);

        System.out.println("== 注册后的规则清单 ==");
        System.out.println("allow 表 = " + permCtx.getAllowRules());
        System.out.println("ask   表 = " + permCtx.getAskRules());
        System.out.println("deny  表 = " + permCtx.getDenyRules());

        System.out.println("== 逐工具判定 ==");
        // ① 查询：allow 规则放行
        judge(engine, new PermTool("product_search", "按关键词查商品"), Map.of("keyword", "保温杯"));
        // ② 改价：ask 规则命中 → 暂停等人（Agent 层表现为 RequireUserConfirmEvent）
        judge(engine, new PermTool("price_update", "改商品价格"), Map.of("sku", "S-1001", "price", 79.9));
        // ③ 清库存：deny 规则命中 → 拒绝，错误结果回给模型
        judge(engine, new PermTool("clean_inventory", "清空指定类目库存"), Map.of("category", "all"));
        // ④ 审计日志：没配任何规则 → 模式兜底（DEFAULT = 未命中就问人）
        judge(engine, new PermTool("audit_log", "查操作审计"), Map.of("range", "today"));
    }

    // 跑一次判定并打印三件事：结论、给模型/前端看的消息、决策依据（哪张表/哪个模式出的结果）
    private static void judge(PermissionEngine engine, ToolBase tool, Map<String, Object> input) {
        PermissionDecision d = engine.checkPermission(tool, input).block(); // main 里 block 即"订阅并等待"
        System.out.println(tool.getName() + " -> " + d.getBehavior() + " | " + d.getMessage()
                + " | reason=" + d.getDecisionReason());
    }

    /**
     * 演示用工具骨架：只带名字与描述，不实现执行逻辑——权限判定发生在执行前，本场景只看决策。
     * 两个 2.0.3 实证细节（javap + sources）：① ToolBase.Builder 没有 build()——配好的 Builder
     * 直接传给 super（ToolBase(Builder) 是 protected 构造器）；② 默认 checkPermissions 返回
     * passthrough(工具名)，覆写它即可把自检插进引擎第 3 步（本骨架不覆写，看纯规则行为）。
     * matchRule 覆写：ToolBase 默认实现只认 ruleContent==null（sources 实证）；本 demo 统一约定
     * "*" 表示全量命中——规则语义由工具自己的 matchRule 解释（正文 §2 record 字段说明的原话）。
     */
    static final class PermTool extends ToolBase {
        PermTool(String name, String description) {
            super(ToolBase.builder()
                    .name(name)
                    .description(description)
                    .inputSchema(Map.of("type", "object"))); // 最小 schema：权限判定只看工具名与规则，不看 schema 细节
        }

        @Override
        public boolean matchRule(String ruleContent, Map<String, Object> toolInput) {
            return ruleContent == null || "*".equals(ruleContent);
        }
    }
}
```

预期输出（确定性·实跑原文）：

```text
== 注册后的规则清单 ==
allow 表 = {product_search=[PermissionRule[toolName=product_search, ruleContent=*, behavior=ALLOW, source=userSettings]]}
ask   表 = {price_update=[PermissionRule[toolName=price_update, ruleContent=*, behavior=ASK, source=userSettings]]}
deny  表 = {clean_inventory=[PermissionRule[toolName=clean_inventory, ruleContent=*, behavior=DENY, source=userSettings]]}
== 逐工具判定 ==
SLF4J(W): No SLF4J providers were found.
SLF4J(W): Defaulting to no-operation (NOP) logger implementation
SLF4J(W): See https://www.slf4j.org/codes.html#noProviders for further details.
product_search -> ALLOW | Permission granted for product_search | reason=null
price_update -> ASK | Permission required for price_update | reason=Rule: *
clean_inventory -> DENY | Permission to use clean_inventory has been denied | reason=Rule: *
audit_log -> ASK | Permission required for audit_log | reason=Mode: default
```

开头三行 `SLF4J(W)` 是纯 Java 工程没引日志实现（SLF4J，Java 生态统一的日志门面）的无害提示，与本篇机制无关。末行 `audit_log` 没配任何规则——`reason=Mode: default` 就是"模式兜底"的直接证据；allow 规则命中的决策 `reason=null`（引擎不为它填 reason 字段），依据看消息原文。

#### 场景二：金融转账的高危金额自检——软 ASK 与硬 ASK 的 2.0.3 实况（确定性·实跑）

- **业务现场**：客户资金助手的转账工具，合规要求单笔 ≥ 5 万必须人工复核，小额正常放行。
- **痛点**：这个判断放配置层做不到——allow 规则匹配不到"金额"这种真实入参；必须写进工具的 `checkPermissions` 里读入参。而 2.0.3 里"返回 ASK"还有一层文档没写的讲究（见设计要点）。
- **落点**：§3 工具自检 + `PermissionDecision` 四静态构造/builder（javap 实证）；求值顺序里工具自检排在 allow 规则之前。
- **设计要点**：**实跑抓出的一条文档没写的实证边界（已补进 §3.1 的"工具自检返回的 ASK"行）**——引擎只把 `decisionReason` 含 `safety`（大小写不敏感）的工具 ASK 当**硬 ASK**（短路在 allow 规则之前）；静态工厂 `ask(message)` 不带 reason，是**建议性软 ASK**，引擎继续走规则表——对照组里软 ASK 直接被 allow 规则放行，连消息都没进结果。生产代码一律用 `builder().decisionReason("safety: ...")`。

```java
// src/main/java/test/test72/Scene02TransferSelfCheck.java
package test.test72;

import io.agentscope.core.permission.PermissionBehavior;
import io.agentscope.core.permission.PermissionContextState;
import io.agentscope.core.permission.PermissionDecision;
import io.agentscope.core.permission.PermissionEngine;
import io.agentscope.core.permission.PermissionMode;
import io.agentscope.core.permission.PermissionRule;
import io.agentscope.core.tool.ToolBase;
import java.util.Map;
import reactor.core.publisher.Mono;

/**
 * 场景二：金融转账工具的高危金额自检——工具代码里的"金库第二把钥匙"，外加一个 2.0.3 实跑抓出的坑。
 * 合规要求：单笔 ≥ 5 万必须人工复核。这个判断只能写在工具的 checkPermissions 里（读真实入参）。
 * 坑：2.0.3 引擎把工具返回的 ASK 分"软/硬"两种——decisionReason 含 "safety"（大小写不敏感）
 * 才是硬 ASK（短路在 allow 规则之前，BYPASS 也绕不过）；静态工厂 ask(message) 不带 reason，
 * 是建议性软 ASK，引擎继续走规则表——allow 规则会把它放行（sources 实证 + 本场景实跑对照）。
 * 纯框架 API、零模型调用——预期输出逐字确定。
 */
public class Scene02TransferSelfCheck {

    public static void main(String[] args) {
        // 权限上下文：给 bank_transfer 配了 allow 规则（配置层的意思"这工具日常放行"）
        PermissionContextState permCtx = PermissionContextState.builder()
                .mode(PermissionMode.DEFAULT)
                .addAllowRule("bank_transfer",
                        new PermissionRule("bank_transfer", "*", PermissionBehavior.ALLOW, "userSettings"))
                .build();
        PermissionEngine engine = new PermissionEngine(permCtx);

        System.out.println("== 工具自检直查（不经引擎，直接看工具自己的判断） ==");
        say("amount=800.0", new SafeTransferTool().checkPermissions(Map.of("amount", 800.0), permCtx).block());
        say("amount=80000.0", new SafeTransferTool().checkPermissions(Map.of("amount", 80000.0), permCtx).block());

        System.out.println("== 引擎完整判定（安全版工具：带 safety 标记的硬 ASK） ==");
        judge(engine, new SafeTransferTool(), Map.of("amount", 800.0));
        judge(engine, new SafeTransferTool(), Map.of("amount", 80000.0));

        System.out.println("== 对照组（简版工具：静态工厂软 ASK） ==");
        judge(engine, new SloppyTransferTool(), Map.of("amount", 80000.0));
        System.out.println("-> 对照说明：软 ASK 连消息都没进结果，直接被 allow 决策替换——"
                + "工具 ASK 必须用 builder 写 decisionReason（含 \"safety\"），否则只是建议。");
    }

    private static void say(String tag, PermissionDecision d) {
        System.out.println("[自检] " + tag + " -> " + d.getBehavior() + " | " + d.getMessage());
    }

    private static void judge(PermissionEngine engine, ToolBase tool, Map<String, Object> input) {
        PermissionDecision d = engine.checkPermission(tool, input).block();
        System.out.println("[引擎] amount=" + input.get("amount") + " -> " + d.getBehavior() + " | " + d.getMessage()
                + " | reason=" + d.getDecisionReason());
    }

    /** 两个转账工具共享的骨架：只差 checkPermissions 返回的 ASK 是"硬"还是"软"。 */
    abstract static class BaseTransferTool extends ToolBase {
        // 复核阈值：5 万元。真实项目从风控配置中心读，demo 里写死只为输出确定
        static final double REVIEW_THRESHOLD = 50_000.0;

        BaseTransferTool() {
            super(ToolBase.builder()
                    .name("bank_transfer")
                    .description("对公转账：按金额执行资金划付")
                    .inputSchema(Map.of("type", "object"))
                    .readOnly(false) // 写操作（动钱），权限层才有理由拦它
                    .concurrencySafe(true));
        }

        @Override
        public boolean matchRule(String ruleContent, Map<String, Object> toolInput) {
            return ruleContent == null || "*".equals(ruleContent); // 与场景一同一约定："*"=全量命中
        }
    }

    /**
     * 安全版：大额返回硬 ASK。PermissionDecision.builder() 五个 setter（javap 实证）：
     * behavior/message/decisionReason/updatedInput/suggestedRules——decisionReason 含 "safety"
     * 是 2.0.3 引擎判"硬 ASK"的唯一依据（sources 实证）。
     */
    static final class SafeTransferTool extends BaseTransferTool {
        @Override
        public Mono<PermissionDecision> checkPermissions(
                Map<String, Object> toolInput, PermissionContextState context) {
            double amount = amountOf(toolInput);
            if (amount >= REVIEW_THRESHOLD) {
                return Mono.just(PermissionDecision.builder()
                        .behavior(PermissionBehavior.ASK)
                        .message("单笔 " + amount + " 元超过复核阈值，需人工复核")
                        .decisionReason("safety: amount above review threshold") // 引擎按它认硬 ASK
                        .build());
            }
            // 小额：不表态，交回规则与模式判定（passthrough = "这事我说了不算"）
            return Mono.just(PermissionDecision.passthrough("小额转账，交回规则与模式判定"));
        }
    }

    /**
     * 简版（反面教材）：PermissionDecision 四个静态构造 allow/deny/ask/passthrough(String message)
     * （javap 实证）都不填 decisionReason——ask 出来的是软 ASK，引擎不当"必须问人"处理。
     */
    static final class SloppyTransferTool extends BaseTransferTool {
        @Override
        public Mono<PermissionDecision> checkPermissions(
                Map<String, Object> toolInput, PermissionContextState context) {
            double amount = amountOf(toolInput);
            if (amount >= REVIEW_THRESHOLD) {
                return Mono.just(PermissionDecision.ask("单笔 " + amount + " 元超过复核阈值，需人工复核"));
            }
            return Mono.just(PermissionDecision.passthrough("小额转账，交回规则与模式判定"));
        }
    }

    private static double amountOf(Map<String, Object> toolInput) {
        Object amountObj = toolInput.get("amount");
        return amountObj instanceof Number n ? n.doubleValue() : -1.0;
    }
}
```

预期输出（确定性·实跑原文）：

```text
== 工具自检直查（不经引擎，直接看工具自己的判断） ==
SLF4J(W): No SLF4J providers were found.
SLF4J(W): Defaulting to no-operation (NOP) logger implementation
SLF4J(W): See https://www.slf4j.org/codes.html#noProviders for further details.
[自检] amount=800.0 -> PASSTHROUGH | 小额转账，交回规则与模式判定
[自检] amount=80000.0 -> ASK | 单笔 80000.0 元超过复核阈值，需人工复核
== 引擎完整判定（安全版工具：带 safety 标记的硬 ASK） ==
[引擎] amount=800.0 -> ALLOW | Permission granted for bank_transfer | reason=null
[引擎] amount=80000.0 -> ASK | 单笔 80000.0 元超过复核阈值，需人工复核 | reason=safety: amount above review threshold
== 对照组（简版工具：静态工厂软 ASK） ==
[引擎] amount=80000.0 -> ALLOW | Permission granted for bank_transfer | reason=null
-> 对照说明：软 ASK 连消息都没进结果，直接被 allow 决策替换——工具 ASK 必须用 builder 写 decisionReason（含 "safety"），否则只是建议。
```

最后两行对照是本场景的黄金证据：同一个 8 万金额，带 `safety` 标记的硬 ASK 拦住了（reason 原样保留在结果里），静态工厂的软 ASK 被 allow 规则放行——决策整个被替换，工具里写的提示消息也没了。

#### 场景三：无人值守的 DONT_ASK 语义边界——降级的是兜底，不是显式规则（确定性·实跑）

- **业务现场**：夜间巡检 Agent 在 CI 里跑，凌晨三点没有人可以审批。
- **痛点**：以为配了 `DONT_ASK` 就万事大吉，但 DBA 还给慢查询工具配了显式 ask 规则——凌晨跑到它，到底是自动拒绝还是挂起等人到天亮？
- **落点**：§2 五模式表 `DONT_ASK` 行 + §3.1 的 DONT_ASK 行——**只有兜底 ASK 被降级**，显式 ask 规则在求值顺序第 2 步直接返回，不经降级转换。
- **设计要点**：同一套规则配两个模式对照跑，一行输出就能看清 `DONT_ASK` 改变的到底是什么。无人值守要拦某工具，配 deny 规则或干脆不注册，别指望 ask 规则自动变拒绝。

```java
// src/main/java/test/test72/Scene03UnattendedDontAsk.java
package test.test72;

import io.agentscope.core.permission.PermissionBehavior;
import io.agentscope.core.permission.PermissionContextState;
import io.agentscope.core.permission.PermissionDecision;
import io.agentscope.core.permission.PermissionEngine;
import io.agentscope.core.permission.PermissionMode;
import io.agentscope.core.permission.PermissionRule;
import io.agentscope.core.tool.ToolBase;
import java.util.Map;

/**
 * 场景三：无人值守的 DONT_ASK 语义边界——兜底 ASK 会降级，显式 ask 规则不会（§3.1 实证边界）。
 * 夜间巡检 Agent 配 DONT_ASK："没人可问就别做"。但 DBA 给慢查询工具配了一条显式 ask 规则
 * 要求"执行前问人"——凌晨跑到它时不会自动拒绝，而是真的 ASK 挂起等人（源码：显式 ask 规则在
 * 求值顺序第 2 步直接返回，不经过 DONT_ASK 的兜底转换）。纯框架 API、零模型调用。
 */
public class Scene03UnattendedDontAsk {

    public static void main(String[] args) {
        // 同一套规则配两份，只换模式——对照出 DONT_ASK 改变的到底是什么
        PermissionContextState night = baseRules(PermissionMode.DONT_ASK);
        PermissionContextState day = baseRules(PermissionMode.DEFAULT);
        PermissionEngine nightEngine = new PermissionEngine(night);
        PermissionEngine dayEngine = new PermissionEngine(day);

        ToolBase deploy = new PermTool("deploy_report", "生成部署巡检报告");
        ToolBase slowQuery = new PermTool("slow_query", "对生产库执行慢查询诊断");

        System.out.println("== 同一套规则，白天 DEFAULT vs 夜间 DONT_ASK ==");
        // ① 白天：没配规则的巡检工具 → 模式兜底 ASK（等值班的人点头）
        judge("[白天 DEFAULT]", dayEngine, deploy, Map.of("env", "prod"));
        // ② 夜间：同一个工具、同样没配规则 → 兜底 ASK 被 DONT_ASK 降级为 DENY（绝不阻塞等输入）
        judge("[夜间 DONT_ASK]", nightEngine, deploy, Map.of("env", "prod"));
        // ③ 夜间：DBA 配了显式 ask 规则的慢查询工具 → 仍是 ASK！显式 ask 规则不降级（§3.1）
        judge("[夜间 DONT_ASK]", nightEngine, slowQuery, Map.of("sql", "EXPLAIN ANALYZE ..."));
        System.out.println("-> 结论：DONT_ASK 只降级\"兜底 ASK\"；显式 ask 规则原样生效。"
                + "无人值守要拦某工具，配 deny 规则或干脆不注册，别指望 ask 规则自动变拒绝。");
    }

    // 两个上下文共用的规则表：只给 slow_query 配显式 ask 规则，deploy_report 裸奔走兜底
    private static PermissionContextState baseRules(PermissionMode mode) {
        return PermissionContextState.builder()
                .mode(mode)
                .addAskRule("slow_query",
                        new PermissionRule("slow_query", "*", PermissionBehavior.ASK, "projectSettings"))
                .build();
    }

    private static void judge(String tag, PermissionEngine engine, ToolBase tool, Map<String, Object> input) {
        PermissionDecision d = engine.checkPermission(tool, input).block();
        System.out.println(tag + " " + tool.getName() + " -> " + d.getBehavior() + " | " + d.getMessage()
                + " | reason=" + d.getDecisionReason());
    }

    /** 与场景一同一套演示骨架（每场景自包含，各自带一份）。 */
    static final class PermTool extends ToolBase {
        PermTool(String name, String description) {
            super(ToolBase.builder()
                    .name(name)
                    .description(description)
                    .inputSchema(Map.of("type", "object")));
        }

        @Override
        public boolean matchRule(String ruleContent, Map<String, Object> toolInput) {
            return ruleContent == null || "*".equals(ruleContent);
        }
    }
}
```

预期输出（确定性·实跑原文）：

```text
== 同一套规则，白天 DEFAULT vs 夜间 DONT_ASK ==
SLF4J(W): No SLF4J providers were found.
SLF4J(W): Defaulting to no-operation (NOP) logger implementation
SLF4J(W): See https://www.slf4j.org/codes.html#noProviders for further details.
[白天 DEFAULT] deploy_report -> ASK | Permission required for deploy_report | reason=Mode: default
[夜间 DONT_ASK] deploy_report -> DENY | Permission denied for deploy_report (dont_ask mode - user not available) | reason=User is not available to answer permission prompts
[夜间 DONT_ASK] slow_query -> ASK | Permission required for slow_query | reason=Rule: *
-> 结论：DONT_ASK 只降级"兜底 ASK"；显式 ask 规则原样生效。无人值守要拦某工具，配 deny 规则或干脆不注册，别指望 ask 规则自动变拒绝。
```

第三行是关键证据：夜间 `DONT_ASK` 下 `slow_query` 仍是 ASK——显式规则原样生效。若 CI 真跑到这里会挂起等输入，流水线超时；这正是 §3.1 那条"无人值守别配显式 ask 规则"实证边界的出处。

#### 场景四：医疗档案 Agent 的 BYPASS 实况——兜底放行不是全放行（确定性·实跑）

- **业务现场**：医院档案 Agent 在沙箱里调试，运维把模式切到 `BYPASS` 省掉确认弹窗；但两条红线必须任何模式下都守：患者隐私导出永远拒绝、敏感病历阅读永远问人。
- **痛点**：直觉里 BYPASS = "全放行"，红线在调试模式下悄悄失效才是最可怕的事故。
- **落点**：§3.1 的 BYPASS 行 + §6 警告块——求值顺序 deny(1) → ask(2) → 工具自检(3) 全排在 BYPASS 兜底(5) 之前。
- **设计要点**：BYPASS 上下文里**照配红线规则**——模式管基调、规则管例外；运行期切换用 `setPermissionMode`（§6，按 session 显式操作 + 用完恢复）。

```java
// src/main/java/test/test72/Scene04BypassNotFreePass.java
package test.test72;

import io.agentscope.core.permission.PermissionBehavior;
import io.agentscope.core.permission.PermissionContextState;
import io.agentscope.core.permission.PermissionDecision;
import io.agentscope.core.permission.PermissionEngine;
import io.agentscope.core.permission.PermissionMode;
import io.agentscope.core.permission.PermissionRule;
import io.agentscope.core.tool.ToolBase;
import java.util.Map;

/**
 * 场景四：医疗档案 Agent 的 BYPASS 实况——"兜底放行"不是"无条件全放行"（§3.1 实证边界）。
 * 沙箱调试时运维把模式切到 BYPASS 求省事；但 deny 规则（患者隐私导出）与显式 ask 规则
 * （敏感档案阅读）在 BYPASS 下原样生效——源码求值顺序：deny(1) → ask(2) → 工具自检(3)
 * 都排在 BYPASS 兜底(5) 之前。纯框架 API、零模型调用。
 */
public class Scene04BypassNotFreePass {

    public static void main(String[] args) {
        // BYPASS 上下文，但两条底线规则照配——模式管基调，规则管例外（本篇小结金句）
        PermissionContextState permCtx = PermissionContextState.builder()
                .mode(PermissionMode.BYPASS)
                .addDenyRule("pii_export",
                        new PermissionRule("pii_export", "*", PermissionBehavior.DENY, "userSettings"))
                .addAskRule("read_medical",
                        new PermissionRule("read_medical", "*", PermissionBehavior.ASK, "userSettings"))
                .build();
        PermissionEngine engine = new PermissionEngine(permCtx);

        System.out.println("== BYPASS 模式下的三个工具 ==");
        // ① deny 规则命中 → 照样 DENY（BYPASS 压不过 deny 规则）
        judge(engine, new PermTool("pii_export", "导出患者隐私数据"), Map.of("scope", "all"));
        // ② 显式 ask 规则命中 → 照样 ASK（BYPASS 压不过显式 ask 规则）
        judge(engine, new PermTool("read_medical", "阅读敏感病历"), Map.of("recordId", "MR-2031"));
        // ③ 没配任何规则 → 才轮到 BYPASS 兜底放行（消息里带 bypass mode 字样）
        judge(engine, new PermTool("gen_report", "生成科室周报"), Map.of("week", "46"));
        System.out.println("-> 结论：BYPASS 是\"兜底放行\"——前三步（deny/ask/工具自检）全过之后才放行。"
                + "要真全放行，得清掉 ask 规则并确认工具自检不会 ASK。");
    }

    private static void judge(PermissionEngine engine, ToolBase tool, Map<String, Object> input) {
        PermissionDecision d = engine.checkPermission(tool, input).block();
        System.out.println("[BYPASS] " + tool.getName() + " -> " + d.getBehavior() + " | " + d.getMessage()
                + " | reason=" + d.getDecisionReason());
    }

    /** 与场景一同一套演示骨架（每场景自包含，各自带一份）。 */
    static final class PermTool extends ToolBase {
        PermTool(String name, String description) {
            super(ToolBase.builder()
                    .name(name)
                    .description(description)
                    .inputSchema(Map.of("type", "object")));
        }

        @Override
        public boolean matchRule(String ruleContent, Map<String, Object> toolInput) {
            return ruleContent == null || "*".equals(ruleContent);
        }
    }
}
```

预期输出（确定性·实跑原文）：

```text
== BYPASS 模式下的三个工具 ==
SLF4J(W): No SLF4J providers were found.
SLF4J(W): Defaulting to no-operation (NOP) logger implementation
SLF4J(W): See https://www.slf4j.org/codes.html#noProviders for further details.
[BYPASS] pii_export -> DENY | Permission to use pii_export has been denied | reason=Rule: *
[BYPASS] read_medical -> ASK | Permission required for read_medical | reason=Rule: *
[BYPASS] gen_report -> ALLOW | Permission granted for gen_report (bypass mode) | reason=Bypass mode allows all operations
-> 结论：BYPASS 是"兜底放行"——前三步（deny/ask/工具自检）全过之后才放行。要真全放行，得清掉 ask 规则并确认工具自检不会 ASK。
```

三条输出对应 BYPASS 的三层语义：deny 规则照样拦、显式 ask 规则照样暂停、都没命中才轮到兜底放行（消息里带 `bypass mode` 字样，reason 写明 `Bypass mode allows all operations`）。

#### 场景五：审批台对接 HITL——暂停-恢复闭环与"改参数后批准"（LLM 调用·形态档）

- **业务现场**：企业采购 Agent 发起付款，前端审批台要弹出确认卡：展示工具名与入参，审批人可以批准、拒绝，也可以把金额改对再批准。
- **痛点**：审批不能只是"同意/拒绝"二选一——合同金额 88,000、模型填错入参的场景里，能改参数后放行才是真审批；且恢复必须走协议而不是在旧流上回消息。
- **落点**：§4 确认流——流式从 `RequireUserConfirmEvent.getToolCalls()` 拿待确认清单；恢复把 `ConfirmResult` 挂 `Msg.METADATA_CONFIRM_RESULTS` 发起新 `call`；§4.2 校验语义 + "改参数后批准"官方能力。
- **设计要点**：配了 ask 规则 ⇒ 上下文非 trivial ⇒ 权限引擎才启用（§3.1 的"默认上下文"行）；暂停时原 Flux 已结束，恢复是**新 call**——框架识别 ASKING 调用后先吃确认结果再从行动阶段续跑，不会重新推理一遍。

```java
// src/main/java/test/test72/Scene05ApprovalConsoleHitl.java
package test.test72;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.ConfirmResult;
import io.agentscope.core.event.RequireUserConfirmEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.permission.PermissionBehavior;
import io.agentscope.core.permission.PermissionContextState;
import io.agentscope.core.permission.PermissionMode;
import io.agentscope.core.permission.PermissionRule;
import io.agentscope.core.tool.ToolBase;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.extensions.model.openai.OpenAIChatModel;
import io.agentscope.harness.agent.HarnessAgent;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 场景五：企业采购付款的审批台——HITL 暂停-恢复闭环（LLM 调用·形态档）。
 * 采购助手发起付款（erp_payment 工具），权限 ask 规则判 ASK → Agent 暂停并流出
 * RequireUserConfirmEvent → 审批台展示工具名与入参、人工决策 → 把 ConfirmResult 挂在
 * metadata[METADATA_CONFIRM_RESULTS] 上发起新 call 恢复（恢复 = 新 call，不是在旧流上回消息）。
 * 本类演示"改参数后批准"（§4.2：确认可携带修改过的 ToolUseBlock）。
 * 预期输出为形态档：模型回复措辞每次不同，结构以实际返回为准。
 */
public class Scene05ApprovalConsoleHitl {

    // 模型三要素显式装配（本夹 01 篇 §3 口径）
    private static final OpenAIChatModel CHAT_MODEL = OpenAIChatModel.builder()
            .baseUrl("https://api.deepseek.com/v1")
            .apiKey(System.getenv("MODEL_API_KEY"))
            .modelName("deepseek-chat")
            .stream(true)
            .build();

    public static void main(String[] args) {
        // 权限上下文：给付款工具配显式 ask 规则。注意配了规则 ⇒ 上下文非 trivial ⇒ 权限引擎才启用
        // （"什么都不配"不等于"默认全问"——§3.1 实证边界）
        PermissionContextState permCtx = PermissionContextState.builder()
                .mode(PermissionMode.DEFAULT)
                .addAskRule("erp_payment",
                        new PermissionRule("erp_payment", "*", PermissionBehavior.ASK, "userSettings"))
                .build();

        // 自建 Toolkit 只装本场景工具（Toolkit.registerAgentTool(AgentTool) javap 实证；
        // builder.toolkit(...) 整体替换默认工具集），权限上下文经 builder.permissionContext 挂接
        Toolkit toolkit = new Toolkit();
        toolkit.registerAgentTool(new PaymentTool());

        try (HarnessAgent agent = HarnessAgent.builder()
                .name("procure-pay").agentId("procure-pay")
                .sysPrompt("你是采购付款助手；发起付款前先向用户复述收款方与金额。")
                .model(CHAT_MODEL)
                .toolkit(toolkit)
                .permissionContext(permCtx)
                .workspace(Path.of("target/test72-ws"))
                .build()) {

            RuntimeContext ctx = RuntimeContext.builder()
                    .userId("fin-u1").sessionId("s-pay-01")
                    .build();

            // ── 第一段：发起调用，流式接 RequireUserConfirmEvent（暂停点）──
            AtomicReference<List<ToolUseBlock>> pending = new AtomicReference<>();
            System.out.println("[第一段] 用户发起付款请求……");
            agent.streamEvents(new UserMessage("给供应商杭州云链科技支付第一季度服务费 88000 元"), ctx)
                    .doOnNext(event -> {
                        if (event instanceof RequireUserConfirmEvent confirm) {
                            pending.set(confirm.getToolCalls()); // 待确认的 ToolUseBlock 列表
                            System.out.println("[暂停] 权限 ASK，等人工确认（generateReason=PERMISSION_ASKING）");
                            confirm.getToolCalls().forEach(tc ->
                                    System.out.println("[待确认] " + tc.getName() + " 入参=" + tc.getInput()));
                        }
                    }).blockLast();

            if (pending.get() == null) {
                // 模型没发起付款调用就没有确认事件——形态档里可能出现，如实收尾
                System.out.println("本轮模型未发起付款工具调用，未触发权限确认，流程结束。");
                return;
            }

            // ── 审批台人工决策："改参数后批准"（§4.2 官方能力）——把金额修正为与合同一致再放行 ──
            ToolUseBlock original = pending.get().get(0);
            Map<String, Object> fixed = new HashMap<>(original.getInput());
            fixed.put("amount", 88000); // 审批人改过的入参；确认后框架按修改过的调用执行
            ToolUseBlock approved = new ToolUseBlock(original.getId(), original.getName(), fixed); // 三参构造(id,name,input) javap 实证
            List<ConfirmResult> results = List.of(new ConfirmResult(/* confirmed= */ true, approved));
            System.out.println("[审批] 人工批准（金额已修正为 88000），恢复会话……");

            // ── 第二段：恢复 = 新 call，确认结果挂在约定 metadata 键上（javap 实证常量）──
            UserMessage resume = UserMessage.builder()
                    .metadata(Map.of(Msg.METADATA_CONFIRM_RESULTS, results))
                    .build();
            Msg finalReply = agent.call(List.of(resume), ctx).block();
            System.out.println("[最终回复] " + (finalReply == null ? "（无）" : finalReply.getTextContent()));
        }
    }

    /**
     * 付款工具：本 demo 不真执行——权限 ASK 时根本走不到执行阶段，恢复后执行结果由模型
     * 下一轮推理消费。callAsync 沿用 ToolBase 基础实现即可（javap 实证为具体方法，非抽象）。
     */
    static final class PaymentTool extends ToolBase {
        PaymentTool() {
            super(ToolBase.builder()
                    .name("erp_payment")
                    .description("向指定供应商发起对公付款")
                    .inputSchema(Map.of("type", "object"))
                    .readOnly(false) // 资金写操作：权限层存在的主要理由
                    .concurrencySafe(false)); // 打款不该并发，语义上串行
        }

        @Override
        public boolean matchRule(String ruleContent, Map<String, Object> toolInput) {
            return ruleContent == null || "*".equals(ruleContent);
        }
    }
}
```

预期输出（**形态档**，以实际返回为准）：

```text
[第一段] 用户发起付款请求……
[暂停] 权限 ASK，等人工确认（generateReason=PERMISSION_ASKING）
[待确认] erp_payment 入参={payee=杭州云链科技, amount=88000, ...}   ←模型生成的调用入参，键名与措辞每次可能不同
[审批] 人工批准（金额已修正为 88000），恢复会话……
[最终回复] （一段中文答复：确认按审批结果继续付款流程，并复述收款方与金额——以实际返回为准）
```

若本轮模型没发起付款调用，会看到"本轮模型未发起付款工具调用…"收尾——形态档的正常现象，换更强制的话术重跑即可。 `[待确认]` 之后的真实入参就是审批台前端要渲染的确认卡内容。

#### 场景六：运维工单的外部执行——把执行权交出进程（LLM 调用·形态档）

- **业务现场**：运维工单助手接到"把 order-service 扩容到 8 实例"。这类生产变更不该由 Agent 进程自己动手——要走运维平台的手续。
- **痛点**：工具标 `externalTool=true` 后 Agent 会暂停，但"暂停之后谁执行、结果怎么回来、回复 ID 怎么对齐"是接工单系统时最容易接错的三件事。
- **落点**：§5 外部执行 + §4.1 触发点第二行——`RequireExternalExecutionEvent` 暂停（`generateReason=TOOL_SUSPENDED`），外部执行后把 `ToolResultBlock` 作为**消息内容块**回传（注意与权限确认放 metadata 不同——sources 实证：恢复入口按 `getContentBlocks(ToolResultBlock.class)` 收结果），replyId 经约定 metadata 键对齐。
- **设计要点**：恢复后框架先发 `ExternalExecutionResultEvent`（与原请求同 replyId），再从中断处继续推理；外部执行不需要配权限规则——暂停由 `externalTool` 标记触发，与权限引擎无关。

```java
// src/main/java/test/test72/Scene06ExternalTicketRun.java
package test.test72;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.RequireExternalExecutionEvent;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.tool.ToolBase;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.extensions.model.openai.OpenAIChatModel;
import io.agentscope.harness.agent.HarnessAgent;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 场景六：运维工单的外部执行交接——把执行权交出进程（LLM 调用·形态档）。
 * 扩容这类生产变更不该由 Agent 进程自己动手：工具标 externalTool=true 后，Agent 调它时
 * 发 RequireExternalExecutionEvent 并暂停（generateReason=TOOL_SUSPENDED），由运维平台
 * 真实执行，再把 ToolResultBlock 结果回传恢复（与权限确认不同：结果放在消息内容里，不是 metadata）。
 * 预期输出为形态档：模型回复措辞每次不同，结构以实际返回为准。
 */
public class Scene06ExternalTicketRun {

    // 模型三要素显式装配（本夹 01 篇 §3 口径）
    private static final OpenAIChatModel CHAT_MODEL = OpenAIChatModel.builder()
            .baseUrl("https://api.deepseek.com/v1")
            .apiKey(System.getenv("MODEL_API_KEY"))
            .modelName("deepseek-chat")
            .stream(true)
            .build();

    public static void main(String[] args) {
        // 自建 Toolkit 只装本场景工具；外部执行不需要配权限规则——暂停由 externalTool 标记触发
        Toolkit toolkit = new Toolkit();
        toolkit.registerAgentTool(new ScaleUpTool());

        try (HarnessAgent agent = HarnessAgent.builder()
                .name("ops-ticket").agentId("ops-ticket")
                .sysPrompt("你是运维工单助手；生产变更一律走工单，不自行执行变更。")
                .model(CHAT_MODEL)
                .toolkit(toolkit)
                .workspace(Path.of("target/test72-ws"))
                .build()) {

            RuntimeContext ctx = RuntimeContext.builder()
                    .userId("ops-u7").sessionId("s-ticket-46")
                    .build();

            // ── 第一段：发起调用，流式接 RequireExternalExecutionEvent（外部执行暂停点）──
            AtomicReference<RequireExternalExecutionEvent> external = new AtomicReference<>();
            System.out.println("[第一段] 用户提交扩容请求……");
            agent.streamEvents(new UserMessage("把 order-service 扩容到 8 个实例"), ctx)
                    .doOnNext(event -> {
                        if (event instanceof RequireExternalExecutionEvent ext) {
                            external.set(ext);
                            System.out.println("[暂停] 工具 externalTool=true，执行权交外部（generateReason=TOOL_SUSPENDED）");
                            ext.getToolCalls().forEach(tc ->
                                    System.out.println("[待执行] " + tc.getName() + " 入参=" + tc.getInput()));
                        }
                    }).blockLast();

            if (external.get() == null) {
                System.out.println("本轮模型未调用扩容工具，未触发外部执行，流程结束。");
                return;
            }

            // ── 外部系统（运维平台）真实执行后回传 ToolResultBlock（§5：作为下一次 call 的输入消息）──
            // 注意与权限确认的差异：外部执行结果放消息"内容块"里；replyId 经约定 metadata 键对齐，
            // 恢复后框架先发 ExternalExecutionResultEvent（与原请求同 replyId），再从中断处继续推理
            List<ToolResultBlock> results = external.get().getToolCalls().stream()
                    .map(tc -> ToolResultBlock.builder()
                            .id(tc.getId()).name(tc.getName())
                            .output(List.of(TextBlock.builder()
                                    .text("扩容完成：order-service 已运行 8 个实例").build()))
                            .state(ToolResultState.SUCCESS)
                            .build())
                    .toList();
            System.out.println("[外部] 运维平台执行完成，回传结果恢复会话……");

            UserMessage resume = UserMessage.builder()
                    .content(List.<ContentBlock>copyOf(results)) // ToolResultBlock 就是内容块的一种（泛型需显式形参）
                    .metadata(Map.of(
                            Msg.METADATA_EXTERNAL_EXECUTION_REQUEST_REPLY_ID, external.get().getReplyId()))
                    .build();
            Msg finalReply = agent.call(List.of(resume), ctx).block();
            System.out.println("[最终回复] " + (finalReply == null ? "（无）" : finalReply.getTextContent()));
        }
    }

    /**
     * 扩容工具：externalTool=true 后根本不在本进程执行——Agent 调它即暂停等外部结果，
     * 所以 callAsync 沿用 ToolBase 基础实现即可（永远不会被本地调到）。
     */
    static final class ScaleUpTool extends ToolBase {
        ScaleUpTool() {
            super(ToolBase.builder()
                    .name("server_scaleup")
                    .description("对指定服务做扩容变更（真实变更由运维平台执行）")
                    .inputSchema(Map.of("type", "object"))
                    .externalTool(true)); // 外部执行标记：本进程不执行，挂起等外部回传
        }

        @Override
        public boolean matchRule(String ruleContent, Map<String, Object> toolInput) {
            return ruleContent == null || "*".equals(ruleContent);
        }
    }
}
```

预期输出（**形态档**，以实际返回为准）：

```text
[第一段] 用户提交扩容请求……
[暂停] 工具 externalTool=true，执行权交外部（generateReason=TOOL_SUSPENDED）
[待执行] server_scaleup 入参={service=order-service, replicas=8}   ←模型生成的调用入参，键名与措辞每次可能不同
[外部] 运维平台执行完成，回传结果恢复会话……
[最终回复] （一段中文答复：基于运维平台回传的执行结果汇报扩容完成——以实际返回为准）
```

`[待执行]` 的入参就是运维平台工单系统要消费的执行指令——这就是 §4.1 表里"外部执行"触发点在一笔真实工单上的样子。

❓ 一问自查：为什么场景一~四的预期输出能逐字照抄，场景五/六只能给形态？（答案：前者纯框架 API、代码路径里零模型调用，输出由代码决定——连 §3.1 新增的"工具自检返回的 ASK"软/硬边界都是这么实跑出来的；后者有模型生成内容，措辞每次不同——只能描述结构、以实际返回为准，demo 里也绝不编造模型回复。）

## 8. 适用与不适用

**适用**：任何执行写操作/资金操作/生产资源操作的 Agent 都应有权限层；多租户下按租户差异化策略（`PermissionContextState` 是 `AgentState` 的一部分，随会话持久化，07 篇）；审批类工作流（外部执行工具）。

**不适用**：deny 规则与危险路径不是性能优化选项——不要为了测试方便全量 `BYPASS` 跑生产；权限系统不管模型输出的内容合规（那是护栏与内容安全的领域，本体系 [教程 12-Agent安全深度] 承接）。

## 9. 小结

金句：**规则管例外，模式管基调，工具自带检查管输入——"模型提议，代码执行，人裁决"，这三句话就是 HITL 的全部。**

合上书自测：

1. 三层组件的求值顺序？哪层在 `BYPASS` 下仍生效？
2. `DONT_ASK` 与 `BYPASS` 对 ASK 决策的处理有何本质不同？各适合什么场景？
3. 阻塞模式与流式模式下，分别从哪里拿到待确认的工具调用？恢复方式相同吗？
4. `externalTool = true` 的工具，`callAsync` 需要实现吗？结果怎么回到 Agent？

下一钩子：确认结果、会话历史、权限规则这些东西"存在哪"才能让 Agent 重启后一切如初？下一篇进入状态持久化——无状态引擎、`AgentState` 快照与跨进程恢复。

**本篇之后的路**：07 篇讲权限决策与 HITL 暂停态如何随 `AgentState` 落盘、重启后怎么续跑；11 篇讲沙箱（把"批准后的执行"关进隔离环境）；12 篇讲 Plan Mode（计划批准复用本篇的 ASK 协议）。生产上线前，§3.1 的七条实证边界建议逐条对照你的配置。

---

**变更史**：2026-10-14 初版（PermissionMode 五值/PermissionContextState builder/ConfirmResult 常量键/setPermissionMode 重载 javap 实证；决策流程与建议规则语义来自官方文档 2026-10 快照）。2026-10-15 初学者适配（定位降门槛 + 门禁三态/金库两把钥匙/前台记忆访客类比 + record 白话 + 四处一问自查；技术层零回退）。2026-10-24 知识深化（新增 §2.1 工具白名单 vs 权限规则两道门 + 四机制对照；§3.1 2.0.3 源码实证六处差异（DONT_ASK 只降兜底 ASK / BYPASS 不绕 ask 规则 / 默认 trivial 上下文不启用引擎 / ACCEPT_EDITS 未读工作目录 / 危险路径无内置调用点 / 建议规则不回写状态）；§4.1 三类规范触发点 + 自定义暂停；§4.2 恢复载荷七项校验语义与"改参数后批准"能力；§4.3 与 11/09 HITL 正本分工表；全部依据 2.0.3 `PermissionEngine` / `PermissionContextState` / `ReActAgent.CallExecution` sources 逐行核对，既有技术层零改动）。2026-11-13 企业级场景补充（新增 §7 企业级应用场景：速查表 15 行 6 组 + 6 重点场景——电商工具闸门/金融高危金额自检/无人值守 DONT_ASK 边界/BYPASS 实况四个确定性场景 /tmp/test72 实跑取证原文入文（零模型调用、零 Key 可跑），审批台 HITL 暂停恢复/运维外部执行两个 LLM 形态档 /tmp 编译验证零实跑；顺带实证沉淀新增一条边界（插在 BYPASS 行之后）：2.0.3 引擎只把 `decisionReason` 含 `safety` 的工具自检 ASK 当硬 ASK、静态工厂 `ask(message)` 为建议性软 ASK 可被 allow 规则放行——§2.1 表与 §3.1 BYPASS 行同步补注，"六处差异"扩为"七处"；原 §7/§8 顺移为 §8/§9，篇内既有引用全部落在 §1-§6 零受累，夹内 07/08/19 篇对本篇的引用均指 §2/§3.1 中部节同样零受累）。
