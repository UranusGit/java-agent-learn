# 教程 25-Agent工程工具实战：Agent 工程工具实战 — 03-MCP 与 hooks 高阶自动化

> **定位**：扩展层四件套。MCP 接外部世界（数据库/API/浏览器），skills 沉淀可复用流程，子代理隔离上下文干脏活，hooks 把"人肉盯梢"变成自动闭环——hooks 是四件套里 ROI 最高、也最少人用足的，本篇给最大篇幅。**图主文辅**：过程交互用时序图（hook 生命周期/权限与 hooks 的评估时序/组合流水线），规则清单与枚举对照用表（三 scope/五事件/退出码语义/事件全家桶/选型），样例进消息与单元格，文字只做补充。
>
> **官方增补（2026-10-31 萃取）**：hooks 五类型的压缩语义与输出回写规则见 [教程 25-Agent工程工具实战/11-指令七机制与harness组件全景 §3.5]；skills 的完整构建指南见 [教程 25-Agent工程工具实战/13-Skills完整构建指南]；hooks 之后的新一代定制点 mods 见 [教程 25-Agent工程工具实战/12-指令七机制与harness组件全景 §6]。

## 1. 知识点一：MCP 三 scope——凭据只进 local

核心表（三 scope 的存储、用途与实战判据）：

| scope | 存哪 | 用途 | 实战判据 |
|-------|------|------|---------|
| local（默认） | `~/.claude.json` 内该项目路径下，仅本项目可见 | 只有一个项目用、且含凭据 | **凭据类一律 local，不进 git** |
| project | `.mcp.json`（随 git） | 团队共享的无凭据服务 | 提交前确认不含密钥；首次加载需用户批准 |
| user | `~/.claude.json` 全局段 | 个人跨项目常用（如浏览器控制） | 少而精，多了拖慢启动与注意力 |

**读表补充（三条实战心得）**：①**给 Agent 的 MCP 一律最小权限**——数据库接只读账号、浏览器接独立 profile，Agent 会真实执行 MCP 工具，接上生产写库等于把 root 给了它；②**工具数量影响行为质量**——挂 40 个工具选错率明显上升，按任务启停（会话内 `/mcp` 管理），做 A 任务别让 B 域工具在候选里；③**Desktop 同协议不同入口**——桌面端用连接器（connectors）配 MCP（含远程 OAuth 型），适合"读 Notion/查内部系统"的对话场景；CLI 适合"用 MCP 工具改代码"的现场场景。

**三不该用场景**（官方 webinar 口径，2026-03-24）——MCP 是"让 Claude 对外部状态做推理"的插座，下面三类需求各有更便宜的正确落点：①**包装 Claude 本可用 Bash 直接调的 CLI**（如 `gh`）——纯浪费上下文，Bash 就够；②**确定性任务**（Prettier/lint 这类每次都要跑且无判断的）→ hooks（§4）；③**用户手动触发的脚本** → hook 或斜杠命令。正向判据是一句官方原话：**"MCPs are for when Claude needs to reason over external state"**（Claude 需要对**外部状态做推理**时才用 MCP）；实操判据：同一份文件/上下文你已经手动拖给 Claude 超过一两次，就该给它接 MCP 了。

> **规格来源**（2026-09-30 核对）：三 scope 与存储位置、`claude mcp add --scope`（短写 `-s`）、project 首次加载需批准——[MCP 文档](https://code.claude.com/docs/en/mcp)。来源：Claude Code Advanced Patterns webinar（2026-03-24，知识库 `02_knowledge_corpus/claude_com/webinar/claude-code-advanced-patterns.md`；演示复盘见 21 篇）。

## 2. 知识点二：Skills 与子代理——流程标准化与脏活隔离

**Skills**（`.claude/skills/<名称>/SKILL.md` 项目级随 git 共享，或 `~/.claude/skills/` 个人级）里放"指令包"：触发词 + 步骤化的 prompt + 约束。适合沉淀：发版检查单、代码评审清单、文档生成模板。**心得**：skills 的价值不是"省打字"，是**流程标准化**——新人 clone 仓库就继承全组打磨过的 Agent 用法。判断要不要写成 skill：**同一套指令你手打过第三遍，就该沉淀了**。与本仓实践对应：mermaid 校验、文档结构自检这类"每篇必跑"的固定动作，都是 skill 形态的天然候选。（旧的单文件 `.claude/commands/` 已并入 skills 体系，存量兼容。）

**子代理**（`.claude/agents/<名称>.md` 定义，frontmatter 声明名字/职责描述/可用工具/模型）两条核心价值：①**上下文隔离**——让子代理去"扫全仓找所有 TODO 并汇总"，几百个文件的搜索结果不会污染主会话，主会话只收一份摘要（主对话上下文是稀缺资源，脏活外包是保护它的第一手段）；②**角色固化**——定义"代码评审官"子代理（只读工具 + 评审清单 prompt），每次获得稳定视角，避免主会话"既当运动员又当裁判"。**心得**：别滥用——简单查找主会话自己做更快；子代理适合**结果大、过程脏、可并行**的任务（全库审计、批量格式检查、长文档摘要）。

> **规格来源**（2026-09-30 核对）：skills 两路径与 commands 并入、子代理两位置与 frontmatter 字段集 `name`/`description`/`tools`/`model`——[skills 文档](https://code.claude.com/docs/en/skills)、[子代理文档](https://code.claude.com/docs/en/sub-agents)（完整样例见 10 篇 §3）。

## 3. 知识点三：hooks 五事件——一次工具调用的生命周期

核心图（hooks 在一次工具调用全程的触发时序——五事件各在哪个点、典型用法进消息）：

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}"}}%%
sequenceDiagram
    participant C as Claude（要动手）
    participant H as hooks（你的命令）
    participant T as 工具（Bash/Write…）
    participant You as 你（通知出口）

    C->>H: PreToolUse（工具调用前）
    alt 拦截器命中黑名单（危险命令/受保护路径写入）
        H-->>C: exit 2 拦下——比 CLAUDE.md 规则硬一档，可编程的 deny
    else 放行
        H->>T: 动作照常执行
        T-->>H: PostToolUse（工具成功后）
        Note over H: 格式化闭环：自动跑 formatter/lint——<br/>Agent 写完即合规，消灭"改完再手动格式化"整类工作
        H-->>C: 反馈回上下文
    end
    opt UserPromptSubmit（prompt 提交后）
        You->>H: 上下文注入：自动塞当前分支/环境状态，省得每次手动交代
    end
    opt Stop（Agent 结束回合）
        H-->>You: 通知：长任务跑完推系统通知，人不用守着
    end
    opt SessionStart（会话启动）
        H->>C: 自动注入项目状态摘要（PLAN.md 进度），冷启动即续做
    end
```

**读图说明**：hooks = 在工作流固定事件点自动执行你的命令（配置在 settings 的 `hooks` 段：事件 → matcher → handlers）。图上五事件各挂其位：**PreToolUse 是拦截器**、**PostToolUse 是格式化闭环**、**UserPromptSubmit 是上下文注入**、**Stop 是通知**、**SessionStart 是冷启动注入**。三条心得：①**hooks 是"机制信任"，CLAUDE.md 是"意愿信任"**——规则可能被权衡掉，hook 命令一定执行；质量门禁用 hooks，行为偏好用规则（与 02 篇 deny/规则分层同构）；②**PreToolUse 拦截脚本要快**——每次工具调用前都跑，只做字符串匹配级判断，重逻辑放 PostToolUse；③**先 Post 后 Pre**——先配 PostToolUse 格式化（零风险立见效），PreToolUse 拦截器等有手感再上。

> **规格来源**（2026-09-30 核对）：五事件名与配置层级均为官方在列（[hooks 参考](https://code.claude.com/docs/en/hooks)）；官方事件全集更大（Notification/SubagentStop/SessionEnd/PreCompact 等，见 §5 全家桶表），不为配齐硬凑。

## 4. 知识点四：退出码语义——「2 拦、0 沉默、其他放行」

核心表（三档退出码 + 五事件上 exit 2 的精确效果——记反的三种死法全在这张表）：

| 退出码 | 语义 | 官方依据与死法 |
|--------|------|---------------|
| exit 0 | 成功：应用你打印的 JSON 字段；无输出 = 没有意见，**走正常权限流程** | "staying silent doesn't approve it"——沉默时审批弹窗照常弹出，**exit 0 ≠ 批准**；要主动放行必须 exit 0 且显式打印 JSON 的 allow |
| **exit 2** | **阻塞**：动作被拦下，stderr 成为给 Claude 看的拦截理由 | exit 1 是 Unix 惯例失败码，但在 hooks 里是**非阻塞错误、动作放行**——守门脚本必须 `exit 2`，用 exit 1 会静默放行（最易踩） |
| 其他码 | 非阻塞错误：动作照常执行，界面只多一条 "<hook 名> hook error" 提示 | 要返回 JSON 决策必须 exit 0——非 0/2 的退出码连 `permissionDecision: "allow"` 都按失败丢弃 |

| 事件 | exit 2 的效果 | 一句话判据 |
|------|--------------|-----------|
| PreToolUse | 拦下工具调用 | 守门脚本标配 |
| UserPromptSubmit | 拒掉整条 prompt（不到 Claude） | prompt 黑名单 |
| Stop | **不许停**——Claude 被打回去继续干 | "没跑验证不许收工"的执行器 |
| PostToolUse | **拦不了**（工具已跑完），stderr 作为反馈给 Claude | 事后纠偏，不是拦截 |
| PermissionRequest | exit 2 **不被理会**——要拒须用 JSON 的 `decision.behavior: "deny"` | 该事件认 JSON 不认码 |

**读表补充（JSON 决策的精确字段集）**：PreToolUse 用专属的 `hookSpecificOutput`（`permissionDecision` 取 `allow`/`deny`/`ask`/`defer` 四值 + `permissionDecisionReason` + 可改写入参的 `updatedInput`），**其余事件用顶层 `decision`——唯一合法值 `"block"`**，放行就省略它；旧博客的 `approve`/`block` 两值已废弃（官方映射为 `allow`/`deny`），照抄静默失效。多 hook 决策冲突优先级 `deny` > `defer` > `ask` > `allow`。最后一条反直觉：**exit 2 压倒一切**——同一 hook 同时打印 `permissionDecision: "allow"` 也拦（官方 "Even a permissionDecision of "allow" doesn't let the action through"）。类比：**exit 2 是裁判掏红牌，掏了之后你说什么都没用；exit 0 只是"本轮无判罚"，绝不是判你赢**。

> **规格来源**（2026-10-24 核对）：三档语义、逐事件 exit 2 效果、JSON 字段集与废弃值映射、exit 2 压倒 allow——[hooks 参考 · Exit code 2](https://code.claude.com/docs/en/hooks)。

## 5. 知识点五：事件全家桶选型——三用途 × 十二事件

核心表（先定用途再挑事件；官方全集三十余个，全配等于没配，只挂工程高频十二个）：

| 事件 | 触发点 | 最强用途 | 一句话判据 |
|------|--------|---------|-----------|
| PreToolUse | 工具调用前 | 拦截 | 要"看内容才决定放不放"（deny 规则管不了的动态判断） |
| PermissionRequest | 弹审批窗时 | 拦截 | 要"替人答审批"（白名单代批/夜间代拒） |
| UserPromptSubmit | prompt 提交后 | 注记+拦截 | 要"每次开口前自动补背景"或"拦某类 prompt" |
| Stop | 回合结束时 | 拦截 | 要"没满足条件不许收工"（exit 2 打回去继续） |
| TaskCompleted | 任务标记完成时 | 拦截 | 要"测试不绿不许关单"（团队协作门禁） |
| PostToolUse | 工具成功后 | 注记 | 要"刚写完的文件立刻格式化/给 Claude 提示" |
| PostToolUseFailure | 工具失败后 | 注记 | 要"失败自动附排查线索" |
| SessionStart | 会话启动/恢复 | 注记 | 要"冷启动自带项目状态"（每次会话都跑，务必快） |
| Notification | 发通知时 | 自动化 | 要"权限等待/空闲提醒转推外部渠道" |
| SubagentStop | 子代理结束时 | 拦截 | 要"子代理产出不合格打回去"（block 语义同 Stop） |
| FileChanged | 被监视文件变化 | 自动化 | 要"不管谁改的（含 Bash/外部进程），变了就跑" |
| PreCompact / PostCompact | 上下文压缩前后 | 拦截/自动化 | 要"压缩前抢救落盘 / 压缩后存档摘要"（PreCompact 的 exit 2 能挡住压缩） |

**读表补充（hook 类型三选一）**：`command`（跑命令，主力）、`prompt`（让模型单轮判一遍——判据直接写成人话如"拦任何读 .env 的 Bash"，默认超时 30 秒）、`agent`（拉起带工具的子代理实地核验——能读文件跑测试再下结论，实验特性，默认 60 秒）。选型口诀：**字符串匹配选 command，"讲道理"的判据选 prompt，"要证据"的核验选 agent**——后两者每次触发都是模型调用，高频事件上慎用。

**节末自查**：需求是"每次 Claude 写完 Java 文件自动跑编译检查，失败才打断它"——选哪个事件、哪种类型、要不要 async？

## 6. 知识点六：三个高频坑——退出码记反之外的两坑

**坑二：MCP server 崩了是"静默降级"**——像外包员工没来上班却没人通知前台：你照常派活，Agent 找不到工具就换条路硬做或宣布做不了，**没有弹窗报错**。官方精确口径分三种情形（2026-10-24 核对）：①交互会话且 tool search（工具定义不预载、用到才查，现行默认开启）在，连接失败**会**告知 Claude 并由它报告——不算静默；②关闭 tool search 的配置下，官方明说 "Claude Code doesn't report failed server connections to Claude"——Claude 全程不知情，纯静默；③`claude -p` 无头跑：远程 server 自动重连五次失败后 "the run continues without the server's tools"——任务继续、工具没了。另注意：stdio 型 server（本机子进程）**不会自动重连**，掉了就是掉了。排错入口三处，由外到内：`claude mcp list`（会话外体检：✔ Connected / ! Needs authentication / ✘ Failed，✘ 行尾自 v2.1.219 附失败详情）；会话内 `/mcp` 面板（每 server 状态与**工具数**，工具数变 0 就是这条出事了；支持 Reconnect、`/mcp reconnect all` 一键重试，v2.1.284+；与 08 篇 `/doctor` 分工：`/doctor` 查配置合法性、`/mcp` 查连接与工具存活）；headless 判活：`--output-format stream-json` 的首个 `system/init` 事件带 `mcp_server_errors` 字段——CI 里 server 没起来就让它 fail（05 篇收进编排四要素）。

**坑三：hooks 里跑重活，每一步都在排队**——hooks 挂在事件点等于给每步动作装收费站，PreToolUse/PostToolUse 在**每次**工具调用上触发且默认**同步阻塞**（官方 async 节开篇："By default, hooks block Claude's execution until they complete"）。官方代价账：`if` 双层收窄（`if` 不命中则**根本不启动进程**，避免 process spawn overhead）；UserPromptSubmit 默认超时 **600 压到 30 秒**（它在每条 prompt 前跑且阻塞处理，"a stuck hook stalls the session"）；SessionEnd 总预算 **1.5 秒**全家共享；prompt/agent 型 hook 超时 **30 秒 / 60 秒**（agent 型每次触发拉起最多 50 轮的子代理——每次都是真金白银的模型调用）。三条对策：①匹配粒度收到最小（`matcher: "Bash"` 只管 Bash，`if: "Bash(git push *)"` 砍到具体子命令）；②重活后台化（`async: true` 立即放行、跑完下轮送达，但失去拦截权、decision 类字段全无效；`asyncRewake: true` 再加"退出码 2 才唤醒 Claude"）；③找慢 hook 有仪表——`claude --debug-file <路径>` 起会话，日志里每条 hook 一行 `Hooks: PostToolUse:Write [… ] finished with status 0 (31ms)`，搜 `Hooks:` 看行尾毫秒数即知谁在拖。对"重逻辑放 PostToolUse"按官方语义补半步：PostToolUse 同样默认阻塞——真正的解法不是换事件，是**收窄匹配 + async**。

## 7. 知识点七：hooks 与权限模型的分工——一次工具调用的评估时序

核心图（02 篇"门锁与门卫"的时序版——deny 规则永远先行，hook 的 allow 翻不了案）：

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}"}}%%
sequenceDiagram
    participant C as Claude（发起调用）
    participant P as 权限规则（门锁）
    participant H as PreToolUse hook（门卫）
    participant T as 工具

    C->>P: 一次工具调用先过规则
    alt deny 规则命中（任何层）
        P-->>C: 直接拒——官方 "Deny and ask rules are still evaluated<br/>regardless of what the hook returns"，hook 打印 allow 也翻不了案
    else 未命中
        P->>H: 进入 hook 评估
        alt hook 给出 deny / exit 2
            H-->>C: 拦下（exit 2 压倒一切）
        else hook 打印 allow
            H->>T: 放行（ask 规则仍会再问）
        else hook 沉默 exit 0
            H->>P: 走正常权限流程（沉默 ≠ 批准）
        end
    end
```

**读图说明（三条硬边界，官方明文）**：①**deny/ask 规则永远先行**——hook 的 allow 翻不了 deny 的案，权限规则是法律、hook 是法律之下的执法员；②**`if` 过滤是 best-effort**——硬 allow/deny 官方结论原话"use the permission system rather than a hook"；③**分工判据**：无条件永远拦/放 → deny/allow 规则（声明式，一行顶一个脚本，永不失效）；看内容/状态的有条件决策 → PreToolUse hook（可编程的活口）；**通过之后自动做某事 → 只有 hooks 能干**（权限系统没有"然后"）。一句话收束：**权限模型管"能不能"（静态边界），hooks 管"然后呢"（动态动作）**——把"能不能"写成 hook 脚本，等于把法律降级成执法员的自由裁量。

**节末自查**："禁止读 .env"该配在哪？"读到 .env 就把内容脱敏后再给 Claude"又该配在哪？

## 8. 知识点八：组合实战——一条"文档发布流水线"把四件套串起来

核心图（单一能力各自为战价值有限，组合起来才是工程——一次文档发布的全链路时序）：

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}"}}%%
sequenceDiagram
    participant You as 你
    participant SS as SessionStart hook
    participant SK as skill（/发布检查）
    participant SA as 子代理×2
    participant PH as PostToolUse hook
    participant PT as PreToolUse hook

    You->>SS: 打开会话准备发布
    SS-->>You: 自动注入项目状态（当前批次、上篇收口位置）——冷启动即知道干到哪
    You->>SK: /发布检查
    SK->>SK: 承载检查单：结构自检/mermaid 校验/死链扫描/字数下限
    SK->>SA: 并行派两个互不依赖的检查（结构审计 + 引用审计）
    SA-->>You: 各自返回摘要——主会话不被过程污染
    Note over PH: 编辑文档时自动跑结构自检脚本<br/>写坏的围栏当场红字，不等发布前
    You->>PT: 提交发布动作
    PT-->>You: 拦截对已发布归档目录的写入（红线硬拦）
    opt 收尾
        You->>You: Stop hook 推完成通知
    end
    Note over You: 人在环上的点只剩"决策"（是否发布）——<br/>一切"检查与通知"全部下放
```

**读图说明**：这条流水线的每个环节都是前文一节的直接应用（SessionStart 注入→§3、skill 检查单→§2、子代理并行→§2、PostToolUse 闭环→§3、PreToolUse 红线→§4 的 exit 2）。组装原则：**人在环上的点只剩"决策"，一切"检查与通知"全部下放**。同样思路可迁移到发版流水线、数据订正流水线——凡是"固定检查单 + 危险动作拦截 + 完成通知"结构的流程都适用。

## 9. 四件套选型速查

核心表（需求类型 → 载体）：

| 需求类型 | 载体 | 要点回指 |
|---------|------|---------|
| 接外部系统 | MCP | 三 scope 管理 + 最小权限（§1） |
| 重复流程固化 | Skills | 第三遍手打就该沉淀（§2） |
| 脏活隔离/角色固化 | 子代理 | 结果大、过程脏、可并行（§2） |
| 质量门禁/自动通知 | Hooks | Post 先行 Pre 慎用，拦截必须 exit 2（§3-§4） |

## 10. 总结

- MCP 最小权限 + 按任务启停；凭据只进 local scope；三不该用场景各有更便宜落点；
- skills 沉淀流程标准（第三遍手打就该沉淀），子代理保护主上下文（结果大过程脏可并行）；
- hooks 五事件：PostToolUse 格式化是入门第一配置，PreToolUse 守门是机制级信任，拦截必须 `exit 2`（exit 1 静默放行是最易踩的坑）；退出码三档 + exit 2 压倒一切；重活收窄匹配 + async；
- hooks 与权限规则：deny 永远先行、门锁与门卫各管一段；组合流水线让"检查与通知"全部下放，人只剩决策。

### 合上书自测

1. MCP 三 scope 各存哪里？凭据类为什么只进 local？挂 40 个工具会发生什么、怎么治理？三不该用场景的正向判据是哪句原话？
2. hooks 五事件各自的触发点与最典型用法是什么？哪两个事件构成「先拦后补」的守门与闭环？
3. PreToolUse 拦截脚本命中黑名单后，官方规定用哪个退出码表达「拦截」？exit 0 打印 `permissionDecision: "allow"` 与裸 exit 0 的差别是什么？
4. 「hooks 是机制信任、CLAUDE.md 是意愿信任」——各自的适用面是什么？与 02 篇 deny/规则分层如何同构？
5. skills 与子代理各自解决什么问题？「第三遍手打就该沉淀」与「结果大、过程脏、可并行」分别是哪个的判据？
6. hooks 退出码三档各是什么语义？「沉默 ≠ 批准」与「exit 2 压倒 JSON allow」分别防哪种想当然？PostToolUse 为什么"拦不了"？
7. MCP server 掉线的三个排错入口是什么？"Agent 没报错"在 tool search 关闭的配置下意味着什么？headless 里靠哪个字段判活？
8. hooks 与 02 篇权限规则的分工判据是什么？"通过之后自动做某事"为什么只有 hooks 能干？
9. 一条 5 秒的 PostToolUse 测试 hook 会让一轮 20 次工具调用的任务至少慢多少？哪个字段能让它不挡路？

下一步：04 篇讲任务分解与人机分步协作——配置就绪后，先想清楚"任务怎么切、每步谁做"再进任务轨道；headless 工程化顺延至 05 篇。
