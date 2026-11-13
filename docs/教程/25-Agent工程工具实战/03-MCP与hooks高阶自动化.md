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

## 10. 企业级应用场景

> **本节做什么**：正文（§1-§8）回答"四件套怎么配、退出码怎么不踩雷、与权限规则怎么分工"；本节回答**这套机制在企业里谁靠它吃饭、卡在哪、用哪个知识点接住**。与 §9 选型速查的分工：那边是**需求类型 → 载体**的选型判断题，本节是**组织现场 → 可照抄工件**的落地题——六个场景各带自包含工件（hook 脚本全文 + settings.json 的 hooks 段），照抄即可用。
>
> **取证口径**：hook 脚本的**结构性输出**（对样例 hook input JSON 的 stdout/stderr/退出码）全部经本机实跑取证，文中给的预期输出就是实录原文；**"Claude 拿到反馈后怎么调整"属模型行为**，只给形态描述、以实际运行为准。`claude mcp list` / `/mcp` 面板等运行时出口一律给**形态描述档**（§6 已核对官方口径），不冒充实跑。工件路径约定：脚本放仓库 `.claude/hooks/`，配置段放项目根 `.claude/settings.json`（随 git 全组共享）或 `.claude/settings.local.json`（个人）。复跑方式：`echo '<样例 JSON>' | python3 脚本`——**本节样例 JSON 一律不含反斜杠转义**，因为 zsh/bash 的 echo 都会解释转义序列，样例里若含 `\n` 这类转义会把 JSON 喂坏（实测踩过），读者自造样例时同样注意。

### 10.1 场景速查总表（按组织形态）

| 组织形态·业务线 | 现场：这家组织在做什么 | 卡点：为什么这事不好办 | 落点：本篇哪个机制接住 |
|---|---|---|---|
| 平台工程·monorepo 管控 | 全组用 Agent 改码，有人一句"顺手调下 CI"让 Agent 改了 infra 目录，流水线瘫了 | deny 规则只能静态拦路径，管不了随调用动态判断；CLAUDE.md 叮嘱是意愿信任，会被权衡掉 | §4 exit 2 拦截 + §3 机制信任 + §7 硬边界归 deny 规则（§10.2 场景一） |
| 平台工程·hooks 规模化铺开 | hooks 配了一大把，每步工具调用都卡一下，没人说得清谁在拖 | hooks 默认同步阻塞，PreToolUse/PostToolUse 每次调用都跑 | §6 代价账三对策：matcher+if 收窄 / async:true / --debug-file 找慢 hook（§10.7 场景六） |
| 平台工程·上下文工程 | 每条 prompt 都要人工交代当前分支/工作区状态，忘了就改错分支 | 人肉铺垫必漏，还占 prompt 篇幅 | §3 UserPromptSubmit 上下文注入 + §5 注记类事件（§10.5 场景四） |
| 金融合规·Agent 接数据源 | Agent 要查内部数据做分析，写权限凭据一旦挂上等于把 root 给了它 | MCP 工具会真实执行，权限给大就是事故 | §1 最小权限只读账号 + 凭据只进 local scope（§10.6 场景五） |
| 金融合规·破坏性命令治理 | rm -rf / force push / DROP TABLE 从 Agent 手里溜出去没有闸 | 事后审计能看见但拦不住，事前没有机制 | §4 exit 2 黑名单拦截 + §3 机制信任（§10.3 场景二） |
| 金融合规·监管审计留痕 | 监管要求"Agent 跑过的每条命令可回溯"，只记被拦的不够 | 审计要全量过手记录，靠人贴日志必漏 | §5 注记类事件 + PreToolUse 留痕（§10.3 场景二） |
| 初创团队·一人数职 | 一两个人带 Agent 跑长任务，人守着屏幕等审批、等跑完 | 人被 Agent 绑死，切个活都要回头盯 | §5 Notification 自动化转推 + PermissionRequest 替人答审批（§10.5 场景四） |
| 初创团队·MCP 掉线盲区 | Agent 突然"变笨"，没人知道是哪个 MCP server 掉了 | 静默降级没有弹窗，Agent 自己绕路硬做 | §6 静默降级三情形 + 三排错入口（§10.6 场景五） |
| 外包交付·验收前移 | 外包代码没跑测试就想收工，问题拖到验收才爆 | 收工是天然闸口，但"跑没跑测试"要有可机判的判据 | §4 Stop 的 exit 2=不许停 + stop_hook_active 防死循环（§10.5 场景四） |
| 外包交付·流程对齐 | 每接一个外包项目都要口头重新交代一遍检查流程 | 流程在人头上，换项目就丢 | §2 skills："第三遍手打就该沉淀" |
| 外包交付·环境一致性 | 交付方与甲方各自配 MCP，工具清单对不齐 | 配置散在各机器上，没有共享锚点 | §1 project scope 随 git 共享无凭据配置（§10.6 场景五） |
| 开源维护·密钥泄漏 | 贡献者把带 token 的 MCP 配置提交进仓库 | project scope 随 git，密钥进了历史就删不干净 | §1 三 scope 判据：凭据一律 local，project 只放无凭据（§10.6 场景五） |
| 开源维护·CI 判活 | CI 里 headless 跑 Agent，MCP server 起失败任务照跑、结果带病 | 无头模式重连五次失败后任务继续、工具没了 | §6 mcp_server_errors 判活让 CI fail（§10.6 场景五） |
| 政企信息化·文档规范落地 | 多项目并行，结构规范靠发布前人工审，问题发现太晚 | "检查与通知"散在各人手里，没有流水线 | §8 组合流水线：SessionStart 注入 + skill 检查单 + PostToolUse 自检 + PreToolUse 红线 |
| 政企信息化·数据订正流水线 | 订正要"固定检查单 + 危险动作拦截 + 完成通知"三件套，靠人串 | 人串流程必漏环 | §8 组装原则：人只剩决策，检查与通知全部下放 |

> 15 行扫完是三个形状：**"看内容才决定的动态拦截"**（exit 2 守门——场景一/二/四）、**"过手留痕与现场补给"**（注记类——场景二/三/四）、**"配置与性能治理"**（MCP 三 scope 与代价账——场景五/六）。后面六个场景把三个形状各摆到真实现场跑一遍。

### 10.2 场景一：平台工程·受保护路径守门——把「infra/ 谁都不许动」写成 exit 2（guard_protected_paths.py）

- **组织现场**：平台组维护 monorepo，`infra/`（Terraform/CI 配置）、`.github/`（工作流）、`docker/`（部署物）只允许平台组两个人改。其余 20 个开发者人人用 Agent 干活，一句"顺手把 CI 也调一下"就可能让 Agent 改坏全组流水线。
- **痛点**：deny 规则能静态拦路径清单，但"随调用动态判断"的需求它写不了（比如将来要加"锁定文件不行、其余 infra 文件可以"就得读上下文）；写进 CLAUDE.md 靠模型权衡，是意愿信任——§3 心得一的原话：规则可能被权衡掉，hook 命令一定执行。
- **落点**：§4 退出码三档——命中 `exit 2`、stderr 当拦截理由；§7 硬边界分工——解析失败等异常态 fail-open 放行，无条件红线交 deny 规则兜底。
- **设计要点**：
  - matcher 收窄到 `Write|Edit`（§6 收窄律），脚本里再防一层工具名——配置层与脚本层双防；
  - **拦截理由写成"能行动的理由"**：哪条红线 + 两条出路，Claude 拿到能自己改道（模型行为：收到该 stderr 后会转而生成 patch 或提示走工单——形态描述，以实际运行为准）；
  - 受保护清单留在脚本顶部常量（生产可改环境变量）：脚本 = 机制、清单 = 策略，分开维护；
  - 异常输入 fail-open：守门脚本自己宕机时让位给权限规则，不把大门焊死。

**工件一：settings.json 的 hooks 段**（项目根 `.claude/settings.json`）：

```json
{
  "hooks": {
    "PreToolUse": [
      {
        "matcher": "Write|Edit",
        "hooks": [
          { "type": "command", "command": "python3 .claude/hooks/guard_protected_paths.py" }
        ]
      }
    ]
  }
}
```

**工件二：守门脚本全文**（`.claude/hooks/guard_protected_paths.py`）：

```python
#!/usr/bin/env python3
# .claude/hooks/guard_protected_paths.py —— PreToolUse 守门：受保护路径写入拦截
# 职责只有一件事：判断本次 Write/Edit 的目标路径是否落进受保护目录。
# 判断必须是"字符串匹配级"的（§3 心得二：PreToolUse 在每次工具调用前都跑，
# 要快）；重活（扫描/测试）不属于这里——那是 PostToolUse 或 async 的事。
import json  # hook 通过 stdin 送来 JSON 输入，解析它就是本脚本的全部"重活"
import os
import sys

# 受保护目录清单：相对仓库根的路径前缀。生产上把清单放进环境变量或配置文件，
# 平台组改清单不用动脚本——脚本 = 机制，清单 = 策略，分开才好维护。
PROTECTED_PREFIXES = ("infra/", ".github/", "docker/")


def main() -> int:
    # hook 输入从 stdin 整段读入（官方 schema：session_id/cwd/tool_name/tool_input 等）
    try:
        data = json.load(sys.stdin)
    except json.JSONDecodeError:
        # 输入不可解析：fail-open 放行。§7 分工判据——无条件硬拦该用 deny 权限规则
        # （那是"法律"，永不失效），守门脚本只是"有条件的执法员"，执法员宕机时
        # 让位给法律，而不是把大门焊死让所有人都过不去。
        print("guard: 输入不可解析，已放行（硬边界请配 deny 规则兜底）", file=sys.stderr)
        return 0

    if data.get("tool_name") not in ("Write", "Edit"):
        # 配置层 matcher 已收窄到 Write|Edit，这里再防一层：别的工具一律放行
        return 0

    ti = data.get("tool_input") or {}
    file_path = ti.get("file_path", "")
    # 归一化成相对仓库根的路径再比对前缀（cwd 字段由 hook 输入自带）
    cwd = data.get("cwd", "")
    rel = os.path.relpath(file_path, cwd) if file_path else ""
    hit = any(rel.startswith(p) for p in PROTECTED_PREFIXES)

    if not hit:
        # 放行 = 裸 exit 0 且不打印任何 JSON。§4 退出码表：沉默 ≠ 批准，审批弹窗
        # 照常走——守门员对没碰红线的写入本来就不该有意见，这是正确语义。
        return 0

    # 命中：exit 2 + stderr。必须是 2 而不是 1——§4 最易踩的死法：exit 1 在 hooks
    # 里是"非阻塞错误、动作放行"，守门脚本写 exit 1 等于没装。
    # stderr 会原样给 Claude 看，所以要写成"能行动的理由"（哪条红线、给哪两条出路），
    # Claude 拿到后才能自己改道，而不是瞎猜为什么被拦。
    print(
        f"红线：{rel} 在受保护目录（{'、'.join(PROTECTED_PREFIXES)}）内，由平台组管控，"
        "Agent 不得直接写入。请把改动写成 patch 文件放到 /tmp 交人工评审，"
        "或提示用户走平台组工单。",
        file=sys.stderr,
    )
    return 2


if __name__ == "__main__":
    sys.exit(main())
```

**怎么用**：① 两份工件按注释路径落盘；② 退出 hooks 所在的会话重开（hooks 配置会话启动时加载）；③ 想脱离 claude 先验脚本行为，按下面三路喂样例输入。

**预期表现（实跑取证，2026-11-13）**——`echo '<样例>' | python3 .claude/hooks/guard_protected_paths.py`：

| 输入样例（哪一路） | stdout | stderr | 退出码 |
|---|---|---|---|
| `{"session_id":"e4f2a1","transcript_path":"/home/dev/.claude/projects/mono/transcript.jsonl","cwd":"/tmp/guard-demo","hook_event_name":"PreToolUse","permission_mode":"default","tool_name":"Write","tool_input":{"file_path":"/tmp/guard-demo/infra/main.tf","content":"terraform config block"}}`（命中 infra/） | 无 | `红线：infra/main.tf 在受保护目录（infra/、.github/、docker/）内，由平台组管控，Agent 不得直接写入。请把改动写成 patch 文件放到 /tmp 交人工评审，或提示用户走平台组工单。` | **2** |
| 同上，`file_path` 换 `/tmp/guard-demo/src/app.py`（不命中） | 无 | 无 | 0 |
| 输入 `not-json`（异常输入） | 无 | `guard: 输入不可解析，已放行（硬边界请配 deny 规则兜底）` | 0 |

三路合起来正是 §4 那张表的活体演示：命中 exit 2、未命中沉默放行、异常是非阻塞错误——**注意异常路 exit 0 而不是 exit 1**：这里我们主动选择放行（fail-open 决策），而不是把 exit 1 当"失败"随手返回——exit 1 在 hooks 里也是放行，但那样"放行"就成了偶然行为而非决策。

### 10.3 场景二：金融合规·危险命令黑名单 + 全量审计——拦截与留痕一个脚本（audit_guard_bash.py）

- **组织现场**：支付团队的合规员要求：Agent 在开发机上跑的每条 shell 命令都要可回溯（监管审计），且 `rm -rf`、`git push --force`、裸 `DROP TABLE` 这类破坏性操作必须事前拦截（事故复盘里三条都真实发生过）。
- **痛点**：只拦不记，审计员没法回答"Agent 到底跑过什么"；只记不拦，事故只能事后追责。两件事在大部分团队是两套系统，维护成本翻倍。
- **落点**：§4 exit 2 黑名单拦截 + §5 PreToolUse 注记用法——同一个 hook 输入流，一半当门卫、一半当台账。
- **设计要点**：
  - **先留痕再裁决**：被拦下的尝试也入审计——合规上"发生了什么"包括没成功的尝试；
  - 黑名单用**子串 + 忽略大小写**匹配：宁可多拦让人改写命令，不可漏拦（实测 `Drop TABLE` 变体被大小写归一抓到）；
  - 审计文件路径走环境变量 `CLAUDE_AUDIT_LOG`（默认当前目录 `agent-audit.jsonl`），生产指向按天滚动的集中采集路径；
  - matcher 只收到 `Bash` 一层、不再往下砍——全量审计要求所有 Bash 过手，砍细了就漏记（性能代价见场景六的取舍）。

**工件一：settings.json 的 hooks 段**（项目根 `.claude/settings.json`）：

```json
{
  "hooks": {
    "PreToolUse": [
      {
        "matcher": "Bash",
        "hooks": [
          { "type": "command", "command": "python3 .claude/hooks/audit_guard_bash.py" }
        ]
      }
    ]
  }
}
```

**工件二：脚本全文**（`.claude/hooks/audit_guard_bash.py`）：

```python
#!/usr/bin/env python3
# .claude/hooks/audit_guard_bash.py —— PreToolUse：Bash 危险命令黑名单 + 全量审计留痕
# 合规需求的两半在同一脚本里：
#   半一（拦截）：黑名单命中 exit 2 拦下，stderr 给出合规理由；
#   半二（留痕）：未命中的命令也逐条追加进审计日志——监管审计要"全量过手记录"，
#               只记被拦的不够：审计员要能回答"它到底跑过什么"。
import json  # stdin 的 hook 输入解析
import os
import sys
from datetime import datetime, timezone

# 审计日志落点：环境变量可覆盖，默认当前目录。生产上应指向集中采集的路径
# （按天滚动的 jsonl，再由日志管道收走），默认值保证照抄即可跑。
AUDIT_LOG = os.environ.get("CLAUDE_AUDIT_LOG", "agent-audit.jsonl")

# 黑名单用"子串 + 忽略大小写"匹配：宁可多拦（让人改写成具体命令），不可漏拦。
# 每条都是一类事故的总结：递归误删、force push 冲掉同事提交、
# 管道执行远程脚本（供应链投毒经典入口）、生产库裸删表。
BLACKLIST = ("rm -rf", "git push --force", "git push -f", "curl | sh", "drop table")


def main() -> int:
    try:
        data = json.load(sys.stdin)
    except json.JSONDecodeError:
        # 与守门脚本同一取舍：解析失败放行，硬边界交 deny 规则兜底
        print("audit_guard: 输入不可解析，已放行", file=sys.stderr)
        return 0

    if data.get("tool_name") != "Bash":
        return 0  # 配置层 matcher 已收窄到 Bash，这里再防一层

    command = (data.get("tool_input") or {}).get("command", "")
    lowered = command.lower()

    # 先留痕再裁决：被拦下的尝试同样入审计——审计要的是"发生了什么"，
    # 包括没成功的恶意/危险尝试（合规上这往往比成功记录更重要）。
    entry = {
        "ts": datetime.now(timezone.utc).isoformat(timespec="seconds"),
        "session": data.get("session_id", "?"),
        "command": command,
        "blocked": False,  # 命中黑名单时改写为 True 再落盘
    }
    hit = next((p for p in BLACKLIST if p in lowered), None)
    if hit:
        entry["blocked"] = True
        entry["rule"] = hit
    with open(AUDIT_LOG, "a", encoding="utf-8") as f:
        f.write(json.dumps(entry, ensure_ascii=False) + "\n")

    if hit:
        # exit 2 拦截（§4：必须 2，exit 1 是非阻塞放行）；理由写"合规语言"——
        # 触了哪条红线 + 指出合规替代动作，Claude 据此改走人工审批而不是再试一次。
        print(
            f"合规拦截：命令命中黑名单规则「{hit}」。生产数据/主分支的破坏性操作"
            "必须走人工审批，禁止 Agent 直接执行；请改为生成待审批的变更单，"
            "或提示用户人工操作。",
            file=sys.stderr,
        )
        return 2
    return 0  # 未命中：静默放行（审计已留痕，对工具调用本身无意见）


if __name__ == "__main__":
    sys.exit(main())
```

**怎么用**：① 落盘两个工件；② `mkdir -p /tmp/audit-demo && cd /tmp/audit-demo`（让审计文件落在看得见的地方）；③ 按下表三路喂样例；④ `cat agent-audit.jsonl` 对账。

**预期表现（实跑取证，2026-11-13）**：

| 输入样例（哪一路） | stdout | stderr | 退出码 |
|---|---|---|---|
| `{"session_id":"c81d07","transcript_path":"/home/dev/.claude/projects/pay/transcript.jsonl","cwd":"/tmp/audit-demo","hook_event_name":"PreToolUse","permission_mode":"default","tool_name":"Bash","tool_input":{"command":"rm -rf /tmp/audit-demo/oldbuild","description":"清理旧构建目录"}}`（命中） | 无 | `合规拦截：命令命中黑名单规则「rm -rf」。生产数据/主分支的破坏性操作必须走人工审批，禁止 Agent 直接执行；请改为生成待审批的变更单，或提示用户人工操作。` | **2** |
| 同上，`command` 换 `ls -la target/`（未命中） | 无 | 无 | 0 |
| 同上，`command` 换 `psql -c "Drop TABLE users;"`（大小写变体） | 无 | `合规拦截：命令命中黑名单规则「drop table」。…`（理由同第一行） | **2** |

审计日志实录（`ts` 随实跑时刻变）：

```text
{"ts": "2026-11-13T00:43:16+00:00", "session": "c81d07", "command": "rm -rf /tmp/audit-demo/oldbuild", "blocked": true, "rule": "rm -rf"}
{"ts": "2026-11-13T00:43:16+00:00", "session": "c81d07", "command": "ls -la target/", "blocked": false}
{"ts": "2026-11-13T00:43:16+00:00", "session": "c81d07", "command": "psql -c \"Drop TABLE users;\"", "blocked": true, "rule": "drop table"}
```

模型行为口径：命中路 Claude 收到 stderr 后的典型形态是**放弃该命令并改走替代路径**（生成变更单/提示人工）——不会无限重试同一条命令，因为拦截理由里写明了"禁止 Agent 直接执行"。以实际运行为准。

### 10.4 场景三：研发效能·PostToolUse 格式化闭环——写完即合规（format_after_edit.sh）

- **组织现场**：前端团队定了 prettier、Python 组定了 ruff，但 Agent 写完的文件经常不合规范，全组靠"记得手动跑一遍格式化"兜底——漏一次，CI 的 lint 关就红一次。
- **痛点**：格式化这件事的正确时机是"文件写完的下一秒"，人不在环上就该发生；靠记忆必漏。另外 formatter 报错时 Agent 并不知道（它只看到文件写成功），错误要拖到 lint 才暴露。
- **落点**：§3 PostToolUse 格式化闭环（五事件图的标准用法）+ §4 事件表——PostToolUse 的 exit 2 **拦不了**（工具已跑完）但 **stderr 会作为反馈给 Claude**，正好用在这："你刚写的文件语法有问题"。
- **设计要点**：
  - formatter 命令全部环境变量化（`TS_FORMATTER`/`PY_FORMATTER`）：测试换桩（`true`/`false`）即可脱离真实工具链验证；团队没定方案的语言留空跳过，不乱碰；
  - **同步 vs async 的取舍**（§6）：默认同步跑——formatter 是秒级操作，换来"失败立刻反馈给 Claude"；若实测拖慢明显，加 `async: true` 后台化 + `asyncRewake: true`（只有退出码 2 才唤醒 Claude），代价是成功时不再有任何反馈；
  - 未登记的扩展名直接放行：没定方案的文件不格式化，宁缺毋滥；
  - JSON 字段抽取用 python3 + `shlex.quote`，不让 bash 手撕 JSON（引号转义事故高发区）。

**工件一：settings.json 的 hooks 段**（项目根 `.claude/settings.json`）：

```json
{
  "hooks": {
    "PostToolUse": [
      {
        "matcher": "Write|Edit",
        "hooks": [
          { "type": "command", "command": "bash .claude/hooks/format_after_edit.sh" }
        ]
      }
    ]
  }
}
```

**工件二：脚本全文**（`.claude/hooks/format_after_edit.sh`）：

```bash
#!/usr/bin/env bash
# .claude/hooks/format_after_edit.sh —— PostToolUse：写完即格式化的闭环
# 为什么放 PostToolUse（§3）：格式化必须发生在文件真的写完之后——PreToolUse 时
# 文件还没落盘，没东西可格式化。也正因工具已跑完，PostToolUse"拦不了"（§4 事件表），
# 本脚本不试图拦任何事，只做"善后 + 失败时给 Claude 一句话反馈"。
# 三条格式化命令都可被环境变量覆盖：测试时换成桩（true/false）即可脱离真实工具链验证。

set -u  # 引用未定义变量立即报错——hook 脚本要快速失败，不能带着空变量乱格式化

# formatter 在顶部集中：换工具只改这里。留空 = 该语言跳过（团队还没定方案的语言）
TS_FORMATTER="${TS_FORMATTER:-npx prettier --write}"
PY_FORMATTER="${PY_FORMATTER:-ruff format}"

TOOL=""   # 先给默认值：stdin 不是合法 JSON 时 python3 解析失败、eval 什么都不
FILE=""   # 定义，这时 TOOL 保持空串走"其他工具"分支静默放行（fail-open）
input=$(cat)  # hook 输入 JSON 从 stdin 读入（与 python 守门脚本同协议）

# 用 python3 抽字段：bash 原生解析 JSON 是事故高发区（引号/转义），交给专业工具，
# shlex.quote 保证抽出来的值回填成 shell 安全字面量
eval "$(printf '%s' "$input" | python3 -c '
import json, sys, shlex
d = json.load(sys.stdin)
print("TOOL=" + shlex.quote(d.get("tool_name", "")))
ti = d.get("tool_input") or {}
print("FILE=" + shlex.quote(ti.get("file_path", "")))
')" 2>/dev/null

case "$TOOL" in
  Write|Edit) ;;          # 只认 Write/Edit；matcher 层已收窄，这里是第二道防
  *) exit 0 ;;            # 其他工具（Bash/Read…）没有"写文件后格式化"一说，静默放行
esac

[ -f "$FILE" ] || exit 0  # 文件不在盘上（如刚被删）：没有格式化对象，放行

case "$FILE" in
  *.ts|*.tsx|*.js|*.jsx)
    # shellcheck disable=SC2086 —— formatter 变量有意保留单词拆分（命令可带多参数）
    $TS_FORMATTER "$FILE" ;;
  *.py)
    $PY_FORMATTER "$FILE" ;;
  *)
    exit 0 ;;             # 未登记的扩展名：团队没定方案的文件不乱碰
esac

status=$?
if [ "$status" -ne 0 ]; then
  # formatter 失败（多半是 Agent 写出了语法错误）：exit 2 + stderr——
  # §4 事件表：PostToolUse 的 exit 2 拦不了工具（已跑完），但 stderr 会作为
  # 反馈给 Claude，正好用它告诉 Claude"你刚写的文件格式化失败，去检查语法"。
  echo "格式化失败：$FILE 无法通过 formatter（多半是语法错误），请检查刚写入的内容。" >&2
  exit 2
fi
exit 0  # 成功：静默 exit 0（文件已合规，无需打扰上下文）
```

**怎么用**：① 落盘两个工件；② 想脱离 claude 先验行为：`mkdir -p /tmp/fmt-demo/src && echo 'export class App {}' > /tmp/fmt-demo/src/App.ts`，再按下表三路喂样例（`TS_FORMATTER="true"` / `"false"` 是格式化命令的桩，分别模拟成功与语法错误）。

**预期表现（实跑取证，2026-11-13）**：

| 输入样例（哪一路） | 运行方式 | stdout | stderr | 退出码 |
|---|---|---|---|---|
| `{"session_id":"b90e33","transcript_path":"/home/dev/.claude/projects/web/transcript.jsonl","cwd":"/tmp/fmt-demo","hook_event_name":"PostToolUse","tool_name":"Write","tool_input":{"file_path":"/tmp/fmt-demo/src/App.ts","content":"export class App {}"},"tool_response":{"success":true}}`（格式化成功路） | `TS_FORMATTER="true"` 喂入 | 无 | 无 | 0 |
| 同上，`content` 换 `"export clas App {"`（语法错误路） | `TS_FORMATTER="false"` 喂入 | 无 | `格式化失败：/tmp/fmt-demo/src/App.ts 无法通过 formatter（多半是语法错误），请检查刚写入的内容。` | **2** |
| 同第一路，但 `tool_name` 换 `"Bash"`（非写文件路） | `TS_FORMATTER="false"` 喂入（桩是 false 也不触发） | 无 | 无 | 0 |

模型行为口径：语法错误路的 stderr 进上下文后，Claude 的典型形态是**回头读该文件、修语法、重写**——这正是"闭环"两个字的意思：反馈回到了能修它的人手里。以实际运行为准。

### 10.5 场景四：外包交付·收工门禁三件套——注记/拦截/自动化三类各一（inject_context.sh + stop_gate.sh + notify_done.sh）

- **组织现场**：甲方把一个迭代外包给五人小团队，要求：① 交付代码必须经过测试才能标记完成；② 沟通低成本——别每次都问"现在在哪个分支、改动提交了没"；③ 人不在终端前守着，Agent 等审批/干完活要能找到人。
- **痛点**：①靠自觉，验收阶段集中爆雷；②每次对话人工铺垫现场，漏了就改错分支；③人被 Agent 绑定——切去开会就全网干等。
- **落点**：§5 全家桶表三类用途各取一件——**注记**（UserPromptSubmit 自动补现场）、**拦截**（Stop 没验证不许收工）、**自动化**（Notification 转推桌面）。
- **设计要点**：
  - Stop 门禁的判据必须**可机判**：用"验证标记文件时间戳 vs 源码 mtime"对账——跑完测试 `touch .verify-stamp`（可由 CI 脚本末尾代劳），源码比标记新 = 改了没重验；
  - **防死循环双保险**：hook 输入自带 `stop_hook_active` 字段（本轮已因 Stop hook 被打回继续过则为 true——为 true 直接放行，官方文档明示要检查它）；官方框架另有连续 8 次打回的强制上限兜底；
  - 注入器**最小知情**：只读 git 现场、刻意不读 prompt 内容——注入器不需要知道你说了什么；
  - 通知命令可覆盖（`NOTIFIER_CMD=echo`）：测试与 CI 里把"要发的通知"打印出来断言，不真的弹窗。

**工件一：settings.json 的 hooks 段**（三个事件各挂一条——Stop/UserPromptSubmit/Notification 不需要 matcher 字段）：

```json
{
  "hooks": {
    "UserPromptSubmit": [
      { "hooks": [ { "type": "command", "command": "bash .claude/hooks/inject_context.sh" } ] }
    ],
    "Stop": [
      { "hooks": [ { "type": "command", "timeout": 10, "command": "bash .claude/hooks/stop_gate.sh" } ] }
    ],
    "Notification": [
      { "hooks": [ { "type": "command", "command": "bash .claude/hooks/notify_done.sh" } ] }
    ]
  }
}
```

**工件二：注记——现场自动注入**（`.claude/hooks/inject_context.sh`）。官方语义（hooks 参考 · Exit code 0 节）：UserPromptSubmit/SessionStart 等事件上，**纯文本 stdout 会作为上下文注入**给 Claude——所以 exit 0 后打印的每行 Claude 都看得见：

```bash
#!/usr/bin/env bash
# .claude/hooks/inject_context.sh —— UserPromptSubmit：每条 prompt 自动补现场背景
# §3 时序图的 UserPromptSubmit 位：把"每次都要手动交代的现场"（当前分支、
# 工作区干不干净）变成自动交代。官方语义（hooks 参考 · Exit code 0）：
# UserPromptSubmit/SessionStart 等事件上，纯文本 stdout 会作为上下文注入给
# Claude——所以本脚本 exit 0 后打印的每行都会被 Claude 看到。

set -u

input=$(cat)  # 读取 hook 输入。本脚本刻意不读 prompt 内容——注入器只需要
              # 仓库现场，不需要知道你说了什么（最小知情，少一分误用面）

branch=$(git branch --show-current 2>/dev/null || echo "无 git 仓库")  # 当前分支；非仓库目录给兜底文案

dirty=$(git status --porcelain 2>/dev/null | head -5)  # 未提交改动前 5 项——够 Claude 知道现场，不刷屏
if [ -n "$dirty" ]; then
  printf '现场：分支 %s，工作区有未提交改动（前 5 项）：\n%s\n' "$branch" "$dirty"
else
  printf '现场：分支 %s，工作区干净。\n' "$branch"
fi
exit 0  # exit 0 + 纯文本 stdout = 注入上下文（机制锚点：§3 注记类事件）
```

**工件三：拦截——收工门禁**（`.claude/hooks/stop_gate.sh`）：

```bash
#!/usr/bin/env bash
# .claude/hooks/stop_gate.sh —— Stop 事件：没跑验证不许收工
# §4 事件表：Stop 上的 exit 2 = "不许停"——Claude 被打回去继续干，stderr 就是
# 打回理由。门禁判据必须可机判：本脚本用"验证标记文件的时间戳"对账——
# 跑完测试后 touch .verify-stamp（可由 CI 脚本末尾代劳）；只要源码比标记新，
# 就是"改过但没重新验证"，不许收工。
#
# 防死循环双保险：
#   ① stop_hook_active：hook 输入自带字段，本轮 Claude 已因 Stop hook 被打回
#      继续过则为 true——为 true 直接放行（官方文档明示要检查它，防止对
#      永远无法满足的条件无限打回）；
#   ② 官方框架还有连续 8 次打回上限兜底（连续打回 8 次强制结束回合）。

set -u

STAMP="${VERIFY_STAMP:-.verify-stamp}"  # 验证标记：跑完测试 touch 它
SRC_DIR="${GATE_SRC_DIR:-src}"          # 受门禁管辖的源码目录

input=$(cat)  # hook 输入 JSON 从 stdin 读入

# stop_hook_active 为 true：这轮"继续"本身就是上一场打回的产物，
# 条件若还没满足再拦一次也只会空转——放行，把裁决留给新一轮改动
active=$(printf '%s' "$input" | python3 -c 'import json,sys;print(json.load(sys.stdin).get("stop_hook_active", False))' 2>/dev/null)
[ "$active" = "True" ] && exit 0

# 判据一：标记不存在 = 从来没在本仓库验证过——第一次收工前必须跑测试，打回
if [ ! -f "$STAMP" ]; then
  echo "收工门禁：未发现验证标记（$STAMP）。收工前先跑测试，通过后 touch $STAMP 确认。" >&2
  exit 2
fi

# 判据二：找源码里比标记新的文件——有 = 改了没重验。只取前 3 个当证据，
# 理由写清"先跑测试"，Claude 拿到就知道下一步该干什么
newer=$(find "$SRC_DIR" -type f -newer "$STAMP" 2>/dev/null | head -3)
if [ -n "$newer" ]; then
  echo "收工门禁：以下文件改于上次验证之后，先重新跑测试再收工：" >&2
  echo "$newer" >&2
  exit 2
fi
exit 0  # 源码都不新于标记：验证结论仍有效，可以收工
```

**工件四：自动化——通知转推**（`.claude/hooks/notify_done.sh`）：

```bash
#!/usr/bin/env bash
# .claude/hooks/notify_done.sh —— Notification 事件：提醒转推桌面通知
# §5 全家桶表：Notification 属自动化用途——Agent 等你批权限/空闲提醒时，
# 通知飞到桌面，人不用守在终端前刷屏。
# 通知命令可被环境变量覆盖（NOTIFIER_CMD）：测试与 CI 里设 NOTIFIER_CMD=echo，
# 把"要发的通知"打印出来即可断言，不真的弹窗打扰同一台机器上的人。

set -u

input=$(cat)  # hook 输入 JSON 从 stdin 读入

# Notification 输入自带 message 字段（通知文本）与可选 title；都抽出来给通知命令。
# 同样用 python3 + shlex.quote 抽字段，避免 bash 手撕 JSON 的引号事故
eval "$(printf '%s' "$input" | python3 -c '
import json, sys, shlex
d = json.load(sys.stdin)
print("MSG=" + shlex.quote(d.get("message", "Claude Code 需要你")))
print("TITLE=" + shlex.quote(d.get("title", "Claude Code")))
')" 2>/dev/null || { MSG="Claude Code 需要你"; TITLE="Claude Code"; }

if [ -n "${NOTIFIER_CMD:-}" ]; then
  # 显式覆盖：测试/CI 环境。$NOTIFIER_CMD 有意保留单词拆分，让覆盖值可带参数
  # shellcheck disable=SC2086
  $NOTIFIER_CMD "[$TITLE] $MSG"
  exit 0
fi

case "$(uname -s)" in
  Darwin)
    # macOS：osascript 弹系统通知；正文里的双引号要转义，防 AppleScript 断裂
    safe_msg=${MSG//\"/\\\"}
    safe_title=${TITLE//\"/\\\"}
    osascript -e "display notification \"$safe_msg\" with title \"$safe_title\"" ;;
  Linux)
    notify-send "$TITLE" "$MSG" ;;  # Linux 桌面通知标准入口
  *)
    # 其他平台没有统一通知入口：打到 stdout 兜底（不丢信息，只是不弹窗）
    printf '[%s] %s\n' "$TITLE" "$MSG" ;;
esac
exit 0  # 通知是纯自动化动作：永远 exit 0，对会话无意见
```

**怎么用**：① 四份工件按注释路径落盘；② 团队把"跑完测试 touch .verify-stamp"写进测试脚本末尾（或交付检查单）；③ 想脱离 claude 验证：注入器在任意 git 仓库里直接跑，门禁按下面建一个演示仓：

```bash
# 建演示仓（与实跑取证同构）：一个源文件、一个标记，制造"改了没重验"
rm -rf /tmp/stopgate-demo && mkdir -p /tmp/stopgate-demo/src && cd /tmp/stopgate-demo
echo 'class A {}' > src/A.java && touch .verify-stamp && sleep 1 && echo 'class B {}' > src/B.java
```

**预期表现（实跑取证，2026-11-13）**：

| 路数 | 输入样例 | stdout | stderr | 退出码 |
|---|---|---|---|---|
| 门禁·无标记 | `{"session_id":"a7c9d0","transcript_path":"/home/dev/.claude/projects/app/transcript.jsonl","cwd":"/tmp/stopgate-demo","hook_event_name":"Stop","stop_hook_active":false}`（删掉标记后喂） | 无 | `收工门禁：未发现验证标记（.verify-stamp）。收工前先跑测试，通过后 touch .verify-stamp 确认。` | **2** |
| 门禁·改了没重验 | 同上（标记旧、`src/B.java` 新） | 无 | `收工门禁：以下文件改于上次验证之后，先重新跑测试再收工：` + 文件清单（`src/B.java`） | **2** |
| 门禁·重验通过 | 同上（`touch .verify-stamp` 后喂） | 无 | 无 | 0 |
| 门禁·防死循环 | 同上但 `"stop_hook_active":true`（无标记也放行） | 无 | 无 | 0 |
| 注入·干净工作区 | `{"session_id":"a7c9d0","transcript_path":"/home/dev/.claude/projects/app/transcript.jsonl","cwd":"/tmp/inject-demo","hook_event_name":"UserPromptSubmit","prompt":"帮我看看构建为什么挂了"}` | `现场：分支 main，工作区干净。` | 无 | 0 |
| 注入·有未提交改动 | 同上，`prompt` 换 `"继续收尾"`（演示仓有未提交的 `TODO.txt`） | `现场：分支 main，工作区有未提交改动（前 5 项）：` + `?? TODO.txt` | 无 | 0 |
| 通知·权限等待 | `{"session_id":"a7c9d0","transcript_path":"/home/dev/.claude/projects/app/transcript.jsonl","cwd":"/tmp/stopgate-demo","hook_event_name":"Notification","message":"Claude 正在等待你的权限批准：Bash(git push)","title":"Claude Code"}`，`NOTIFIER_CMD=echo` 运行 | `[Claude Code] Claude 正在等待你的权限批准：Bash(git push)` | 无 | 0 |

模型行为口径：门禁打回后 Claude 的典型形态是**去跑测试、重 touch 标记、再次收工**；注入的两行现场信息会让它在没被交代的情况下就知道分支与工作区状态。注入文本上限 10,000 字符（超出官方会落盘为文件只传路径与预览），本注入器输出只有一两行，远在限内。以实际运行为准。

> **规格来源**（2026-11-13 核对，[hooks 参考](https://code.claude.com/docs/en/hooks)）：`stop_hook_active` 字段语义（"already continuing as a result of a stop hook"）与连续 8 次打回上限；Notification 输入的 `message`/`title` 字段；UserPromptSubmit/SessionStart 的 exit 0 纯文本 stdout 注入上下文（上限 10,000 字符）。

### 10.6 场景五：开源维护·MCP 配置治理——三 scope 红线与掉线排错（.mcp.json + local scope 命令）

- **组织现场**：开源项目维护者要在仓库里放一份 MCP 配置，让贡献者 clone 后开箱即用（文档检索、无凭据的公共查询）；同时自己本地连着一个带只读账号的生产库 MCP。
- **痛点**：①带凭据的配置一旦进 git，密钥就进了历史，撤销（force push 也删不掉 fork/缓存）；②贡献者环境的 MCP server 掉线时**静默降级**——Agent 照常干活，工具悄悄没了，issue 区会出现"Agent 做不了 X"的玄学报告。
- **落点**：§1 三 scope 判据（凭据只进 local、project 只放无凭据、首次加载需用户批准）+ §6 静默降级三情形与三排错入口。
- **设计要点**：
  - **project scope 放无凭据服务**：`.mcp.json` 进 git 前逐 server 检查——没有 token、没有密码、没有内网地址；
  - **凭据走 local scope**：本机的生产库连接用 `claude mcp add --scope local` 配置，落在本机 `~/.claude.json` 的该项目段，永不进 git；
  - 工具数量纪律（§1）：每个 server 是一把"工具候选膨胀"的开关——A 任务用不到的 server 会话内 `/mcp` 停掉；
  - CI 里判活：headless 跑 Agent 时检查 `mcp_server_errors` 字段（见下方排错表），server 起不来让任务 fail，不让它带病出报告。

**工件一：project scope 配置**（仓库根 `.mcp.json`，随 git 共享——全程无凭据）：

```json
{
  "mcpServers": {
    "project-docs": {
      "type": "stdio",
      "command": "npx",
      "args": ["-y", "@modelcontextprotocol/server-filesystem", "./docs"]
    }
  }
}
```

语法验证（实跑）：`python3 -c "import json; json.load(open('.mcp.json'))"` 通过，无输出即合法。

**工件二：local scope 凭据命令**（维护者本机终端执行，一次即可——落 `~/.claude.json`，不进 git）：

```bash
# 只读账号 + 本机环境变量传值：$PROD_DB_URL 由 shell 展开，token 不出现在任何仓库文件里
claude mcp add --scope local prod-readonly -- npx -y <团队只读库 MCP 包名> "$PROD_DB_URL"
```

**掉线排错三入口（形态描述档——§6 已核对官方口径，输出以各自环境的实际运行为准）**：

| 入口 | 在哪用 | 形态（看到什么算什么病） |
|---|---|---|
| `claude mcp list` | 会话外体检（终端直接跑） | 逐 server 一行：`✔ Connected` / `! Needs authentication` / `✘ Failed`（✘ 行尾 v2.1.219 起附失败详情） |
| `/mcp` 面板 | 会话内 | 每 server 状态与**工具数**——工具数变 0 就是这条出事了；`Reconnect` / `reconnect all` 一键重试（v2.1.284+）；与 `/doctor` 分工见 §6 |
| `mcp_server_errors` 字段 | CI/headless | `--output-format stream-json` 首个 `system/init` 事件携带——CI 脚本读到非空就让任务 fail |

静默降级对照（§6 三情形，治理动作跟情形走）：tool search 开启（现行默认）→ 连接失败会告知 Claude，不算静默；tool search 关闭 → **Claude 全程不知情**，纯静默——靠上面三入口兜住；`claude -p` 无头 → 远程 server 重连五次失败后任务继续、工具没了——CI 判活是唯一闸。stdio 型 server 不自动重连，掉了就重开会话。

### 10.7 场景六：规模化团队·hooks 代价账落地——从反面配置到正面配置（before/after settings.json）

- **组织现场**：30 人团队给 Agent 挂了"全仓扫描"类的质量脚本，跑了一周大家集体抱怨"Agent 变卡了"，但没人说得清是哪条 hook 在拖。
- **痛点**：hooks 默认**同步阻塞**（§6 官方代价账：默认挡住执行直到跑完）——一条挂在 PostToolUse 上的 5 秒扫描脚本，一轮 20 次工具调用的任务光排队就 100 秒；SessionEnd 上再挂个 10 秒的报告脚本，超出的部分直接被官方 1.5 秒总预算砍掉，等于白配。
- **落点**：§6 代价账三对策——matcher+if 收窄、async 后台化、超时贴预算；找慢 hook 用 `claude --debug-file`。
- **设计要点**：反面配置的每个错都对得上 §6 的一条对策——逐条对照改，改完用 debug 日志验收。

**反面配置**（`settings.json`——三个典型错：无 matcher、同步重活、SessionEnd 超预算）：

```json
{
  "hooks": {
    "PostToolUse": [
      {
        "hooks": [
          { "type": "command", "command": "python3 .claude/hooks/full_repo_scan.py", "timeout": 300 }
        ]
      }
    ],
    "SessionEnd": [
      { "hooks": [ { "type": "command", "command": "python3 .claude/hooks/session_report.py", "timeout": 10 } ] }
    ]
  }
}
```

**正面配置**（改后）：

```json
{
  "hooks": {
    "PostToolUse": [
      {
        "matcher": "Write|Edit",
        "hooks": [
          { "type": "command", "async": true, "command": "python3 .claude/hooks/full_repo_scan.py", "timeout": 120 }
        ]
      }
    ],
    "PreToolUse": [
      {
        "matcher": "Bash",
        "hooks": [
          { "type": "command", "if": "Bash(git push *)", "command": "python3 .claude/hooks/prepush_check.py", "timeout": 10 }
        ]
      }
    ],
    "SessionEnd": [
      { "hooks": [ { "type": "command", "command": "python3 .claude/hooks/session_report.py", "timeout": 1 } ] }
    ]
  }
}
```

两份配置 JSON 均经 `python3 json` 解析验证（2026-11-13 实跑，语法合法）。逐条对照：

| 改动点 | 反面的问题 | 正面的机制依据 |
|---|---|---|
| PostToolUse 的 matcher 收窄到 Write 与 Edit 两种工具 | 无 matcher = 每次**任何**工具调用都全量扫描 | §6 收窄律：matcher 不命中根本不启动进程（精确值见上方正面配置） |
| 扫描 hook 加 `async: true` | 同步 = Claude 干等 5 秒/次 | §6：立即放行、跑完下轮送达；代价是 decision 类字段全失效——扫描本就不拦，无损失 |
| 新增 PreToolUse 守门（`if: "Bash(git push *)"`） | 拦截类需求被混进 PostToolUse | 守门必须同步（要拦截权，async 会失去它）；`if` 不命中不启动进程（§6 双层收窄的官方原样） |
| SessionEnd `timeout: 10` → `1` | 官方 SessionEnd 总预算 1.5 秒全家共享，配 10 秒必被砍 | 超时贴着预算配，省得误判"脚本坏了" |

**找慢 hook 的验收出口（形态描述档）**：`claude --debug-file /tmp/hooks-debug.log` 起会话干一轮活，然后搜日志里的 `Hooks:` 行——§6 引用的官方行样例形状是 `Hooks: PostToolUse:Write [… ] finished with status 0 (31ms)`，行尾毫秒数即每条 hook 的实际开销，谁在拖一目了然（以实际日志为准）。

**节末一问自查**：问——你们组要立三条规矩：「不许动 infra/」（硬红线）、「连着生产凭证的命令要看来源再放行」（动态判断）、「每次写完文件自动跑结构自检」（通过之后自动做某事），各配在哪？答——硬红线配 **deny 权限规则**（声明式、永不失效，§7 法律位）；动态判断配 **PreToolUse hook 且拦截必须 exit 2**（场景一/二的执法员位）；"通过之后自动做某事"**只有 hooks 能干**（§7 分工判据，场景三/四）——三条全写进 CLAUDE.md 是最常见的错法：意愿信任接不住机制级需求。

## 11. 总结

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
