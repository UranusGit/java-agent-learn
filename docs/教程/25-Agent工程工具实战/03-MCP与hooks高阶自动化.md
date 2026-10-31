# 教程 25-Agent工程工具实战：Agent 工程工具实战 — 03-MCP 与 hooks 高阶自动化

> **定位**：扩展层四件套。MCP 接外部世界（数据库/API/浏览器），skills 沉淀可复用流程，子代理隔离上下文干脏活，hooks 把"人肉盯梢"变成自动闭环——hooks 是四件套里 ROI 最高、也最少人用足的，本篇给最大篇幅。全部从工程使用角度讲"什么场景配什么、配完得到什么"。
>
> **口径**：MCP 三 scope、skills/子代理目录约定、hooks 事件名均为通用稳定面；字段细节以官方文档与本机 `/mcp`、settings 面板核对。
> **官方增补（2026-10-31 萃取）**：hooks 五类型的压缩语义与输出回写规则见 [教程 25-Agent工程工具实战/12-指令七机制与harness组件全景 §3.5]；skills 的完整构建指南见 [教程 25-Agent工程工具实战/13-Skills完整构建指南]；hooks 之后的新一代定制点 mods 见 [教程 25-Agent工程工具实战/12-指令七机制与harness组件全景 §6]。


## 1. MCP：给 Agent 接上外部世界的标准插座

**一句话**：MCP（Model Context Protocol）让 Agent 通过统一协议调用外部工具服务器——Postgres 只读查询、浏览器自动化、内部 API 网关，都做成 MCP server 后 Agent 直接可用。

**三 scope 管理**（`claude mcp add` 的 `--scope`）：

| scope | 存哪 | 用途 | 心得 |
|-------|------|------|------|
| local（默认） | 项目私有配置 | 只有一个项目用、且含凭据 | 凭据类一律 local，不进 git |
| project | `.mcp.json`（随 git） | 团队共享的无凭据服务 | 提交前确认不含密钥 |
| user | 全局 | 个人跨项目常用（如浏览器控制） | 少而精，多了拖慢启动与注意力 |

> **规格来源**（code.claude.com 官方文档，2026-09-30 核对）：三 scope 与官方一致（[MCP 文档](https://code.claude.com/docs/en/mcp)），存储位置精确形态——local（默认）存 `~/.claude.json` 内该项目路径下、仅本项目可见；project 存项目根 `.mcp.json` 随 git 共享（首次加载需用户批准）；user 存 `~/.claude.json` 全局段。切换用 `claude mcp add --scope`（短写 `-s`）。

**实战心得**：
1. **给 Agent 的 MCP 一律最小权限**——数据库接只读账号、浏览器接独立 profile。Agent 会真实执行 MCP 工具，接上生产写库等于把 root 给了它；
2. **工具数量影响行为质量**：挂 40 个工具，选错工具率明显上升。按任务启停 MCP（会话内 `/mcp` 管理），做 A 任务就别让 B 域的工具在候选里；
3. **Desktop 同协议不同入口**：桌面端用连接器（connectors）配 MCP（含远程 OAuth 型服务），适合"读 Notion/查内部系统"的对话场景；CLI 适合"用 MCP 工具改代码"的现场场景。

**三不该用场景**（官方 webinar 口径，2026-03-24）——MCP 是"让 Claude 对外部状态做推理"的插座，下面三类需求各有更便宜的正确落点：① **包装 Claude 本可用 Bash 直接调的 CLI**（如 `gh`）——纯浪费上下文，Bash 就够；② **确定性任务**（Prettier/lint 这类每次都要跑且无判断的）→ hooks（§4）；③ **用户手动触发的脚本** → hook 或斜杠命令。对应的正向判据也是一句官方原话：**"MCPs are for when Claude needs to reason over external state"**（Claude 需要对**外部状态做推理**时才用 MCP）；实操判据：同一份文件/上下文你已经手动拖给 Claude 超过一两次，就该给它接 MCP 了。

> **来源**：Claude Code Advanced Patterns webinar（2026-03-24，知识库 `02_knowledge_corpus/claude_com/webinar/claude-code-advanced-patterns.md`；演示复盘见 21 篇）。

## 2. Skills：把重复流程变成一句 `/命令`

`.claude/skills/<名称>/SKILL.md`（项目级，随 git 共享）或 `~/.claude/skills/`（个人级）里放"指令包"：触发词 + 步骤化的 prompt + 约束。适合沉淀：发版检查单、代码评审清单、文档生成模板。

> **规格来源**（2026-09-30 核对）：两个路径均为官方在列（[skills 文档](https://code.claude.com/docs/en/skills)）；另注——旧的单文件 `.claude/commands/` 自定义命令已并入 skills 体系（`.claude/commands/deploy.md` 与 `.claude/skills/deploy/SKILL.md` 都生成 `/deploy`，存量文件继续兼容）。

**心得**：skills 的价值不是"省打字"，是**流程标准化**——新人 clone 仓库就继承全组打磨过的 Agent 用法。判断要不要写成 skill：同一套指令你手打过第三遍，就该沉淀了。与本仓实践对应：mermaid 校验、文档结构自检这类"每篇必跑"的固定动作，都是 skill 形态的天然候选。

## 3. 子代理（subagents）：给脏活一个隔离的上下文

`.claude/agents/<名称>.md` 定义专用子代理（frontmatter 声明名字、职责描述、可用工具、模型）。

> **规格来源**（2026-09-30 核对）：`.claude/agents/` 与 `~/.claude/agents/` 两个位置、frontmatter 字段集 `name`/`description`/`tools`/`model` 均为官方规格（[子代理文档](https://code.claude.com/docs/en/sub-agents)；完整样例见 10 篇 §3）。

两条核心价值：

1. **上下文隔离**：让子代理去"扫全仓找所有 TODO 并汇总"，几百个文件的搜索结果不会污染主会话——主会话只收到一份摘要。主对话的上下文是稀缺资源，脏活外包是保护它的第一手段；
2. **角色固化**：定义一个"代码评审官"子代理（只读工具 + 评审清单 prompt），每次 `/agent 评审` 获得稳定视角，避免主会话"既当运动员又当裁判"。

**心得**：别滥用——简单查找主会话自己做更快；子代理适合**结果大、过程脏、可并行**的任务（全库审计、批量格式检查、长文档摘要）。

## 4. Hooks：ROI 最高的自动化（重点）

hooks = 在 Agent 工作流的固定事件点自动执行你的命令。配置在 settings 的 `hooks` 段，核心事件与实战用法：

| 事件 | 触发点 | 高价值用法 |
|------|--------|-----------|
| PreToolUse | 工具调用**前** | **拦截器**：对 Bash/Write 做守门（如阻止对受保护路径的写入、拦截危险命令）——比 CLAUDE.md 规则硬一档，机制等同 02 篇 deny 但可编程 |
| PostToolUse | 工具调用**后** | **格式化闭环**：每次 Edit/Write 后自动跑 formatter/lint，Agent 写完即合规，消灭"改完再手动格式化"整类工作 |
| UserPromptSubmit | 用户提交 prompt 后 | **上下文注入**：把当前分支/gantt 状态/环境信息自动塞进上下文，省得每次手动交代 |
| Stop | Agent 结束回合 | **通知**：长任务跑完推一条系统通知，人不用守着 |
| SessionStart | 会话启动 | 自动注入项目状态摘要（PLAN.md 进度等），冷启动即续做 |

> **规格来源**（code.claude.com 官方文档，2026-09-30 核对）：五个事件名均为官方在列，配置层级（settings 的 `hooks` 段 → 事件 → matcher → handlers）与官方一致（[hooks 参考](https://code.claude.com/docs/en/hooks)）；官方事件全集更大——另有 `Notification`、`SubagentStop`、`SessionEnd`、`PreCompact`、`PostToolUseFailure`、`PermissionRequest` 等，本表只挂正文用到的五个，不为配齐硬凑。

**形态示例**（settings.json hooks 段的思路示意，字段以官方文档为准）：

```text
PostToolUse 匹配 Edit|Write → 执行 prettier/eslint --fix 到目标文件
PreToolUse  匹配 Bash       → 脚本检查命令黑名单（rm -rf /、生产库连接串），命中则非零退出拦截
Stop        无匹配          → osascript 发一条"任务完成"通知
```

> **⚠ 来源核对**（code.claude.com 官方文档，2026-09-30）：上例「命中则非零退出拦截」需精确化——官方语义里**退出码 2 才是阻塞码**（`PreToolUse` 命中即拦下工具调用、`UserPromptSubmit` 拒掉 prompt）；**其他非零码是"非阻塞错误"，动作照常执行**（[hooks 参考 · Exit code 2](https://code.claude.com/docs/en/hooks)）。拦截脚本必须 `exit 2`——用 exit 1 会静默放行，这是写守门脚本最容易踩的坑。

**三条心得**：
1. **hooks 是"机制信任"，CLAUDE.md 是"意愿信任"**——规则可能被权衡掉，hook 命令一定会执行。质量门禁（格式化、测试前置检查）用 hooks，行为偏好用规则，和 02 篇的 deny/规则分层同构；
2. **PreToolUse 拦截脚本要快**——它在每次工具调用前跑，慢脚本会拖累所有操作；只做字符串匹配级别的判断，重逻辑放 PostToolUse；
3. **先 Post 后 Pre**：上手 hooks 先配 PostToolUse 格式化（零风险、立见效），PreToolUse 拦截器等你对事件模型有手感再上。

## 4.5 三个高频坑：退出码记反、server 静默降级、重活拖慢每一步

三个坑都来自"想当然"与真实机制的偏差，每个给官方口径与排错入口。

**坑一：hooks 的退出码语义记反——「2 拦、0 沉默、其他放行」，根本没有「approve 码」**（[hooks 参考](https://code.claude.com/docs/en/hooks)，2026-10-24 核对）：

```text
exit 0   成功：应用你打印的 JSON 字段；无输出 = 没有意见，走正常权限流程
exit 2   阻塞：动作被拦下，stderr 成为给 Claude 看的拦截理由
其他码   非阻塞错误：动作照常执行，界面上只多一条 "<hook 名> hook error" 提示
```

记反的三种死法：①以为 exit 1 会拦——官方明说 exit code 1 "even though 1 is the conventional Unix failure code"：它是 Unix 惯例失败码，但在 hooks 里**是非阻塞错误，动作放行**，守门脚本必须 `exit 2`（§4 已核对过，此处补全语义）；②以为 exit 0 = 批准——0 只是"没意见"，官方原话 "staying silent doesn't approve it"：沉默时审批弹窗照常弹出；要**主动**放行（替人跳过弹窗）必须 exit 0 并显式打印 JSON 的 allow，这不是退出码能表达的事；③想用 JSON 决策却配了非零退出码——官方规则：**要返回 JSON 决策必须 exit 0**，非 0/2 的退出码连你打印的 `permissionDecision: "allow"` 都按失败丢弃（"To return a JSON decision, exit 0"）。主动放行的唯一写法：

```json
{
  "hookSpecificOutput": {
    "hookEventName": "PreToolUse",
    "permissionDecision": "allow",
    "permissionDecisionReason": "只读 git 命令，白名单放行"
  }
}
```

JSON 决策的精确字段集：PreToolUse 用专属的 `hookSpecificOutput`（`permissionDecision` 取 `allow`/`deny`/`ask`/`defer` 四值 + `permissionDecisionReason` + 可改写工具入参的 `updatedInput`），**其余事件用顶层 `decision`——且唯一合法值是 `"block"`**，放行就省略它。旧博客里的 `approve`/`block` 两个值已废弃，官方映射为 `allow`/`deny`，照抄会静默失效。多个 hook 决策冲突时优先级 `deny` > `defer` > `ask` > `allow`。最后一条反直觉：**exit 2 压倒一切**——同一 hook 同时打印 `permissionDecision: "allow"` 也拦（官方 "Even a permissionDecision of "allow" doesn't let the action through"）。类比：exit 2 是裁判掏红牌，掏了之后你说什么都没用；exit 0 只是"本轮无判罚"，绝不是判你赢。

**exit 2 在不同事件上干的不是同一件事**（官方逐事件表的高频五行的精确效果）：

| 事件 | exit 2 的效果 | 一句话判据 |
|------|--------------|-----------|
| PreToolUse | 拦下工具调用 | 守门脚本标配 |
| UserPromptSubmit | 拒掉整条 prompt（不到 Claude） | prompt 黑名单 |
| Stop | **不许停**——Claude 被打回去继续干 | "没跑验证不许收工"的执行器 |
| PostToolUse | **拦不了**（工具已跑完），stderr 作为反馈给 Claude | 事后纠偏，不是拦截 |
| PermissionRequest | exit 2 **不被理会**——要拒须用 JSON 的 `decision.behavior: "deny"` | 该事件认 JSON 不认码 |

**节末自查**：守门脚本命中黑名单该用哪个退出码？exit 0 + `permissionDecision: "allow"` 组合的作用是什么、把退出码错写成 1 会发生什么？

**坑二：MCP server 崩了是"静默降级"——工具悄悄消失，Agent 照常干活**。像外包员工没来上班却没人通知前台：你照常派活，Agent 找不到工具就换条路硬做或宣布做不了，**没有弹窗报错**。官方精确口径分三种情形（[MCP 文档](https://code.claude.com/docs/en/mcp)，2026-10-24 核对）：① 交互会话且工具搜索（tool search，工具定义不预载、用到才查的机制，现行默认开启）在，连接失败**会**告知 Claude 并由它报告——这种情形不算静默；② 关闭 tool search 的配置下，官方明说 "Claude Code doesn't report failed server connections to Claude"——Claude 全程不知情，这才是纯静默；③ `claude -p` 无头跑：远程 server 自动重连五次失败后，"the run continues without the server's tools"——任务继续、工具没了。另注意：stdio 型 server（本机子进程）**不会自动重连**，掉了就是掉了，与远程 server 的五次退避重连不同。

排错入口三处，由外到内：

```bash
claude mcp list    # 会话外体检：每 server 一行健康状态 ✔ Connected / ! Needs authentication / ✘ Failed to connect
# ✘ 行尾自 v2.1.219 起附带失败详情（HTTP 状态码 + server 返回的错误文本）
```

- **会话内 `/mcp` 面板**：每个连接的 server 显示状态与**工具数**（工具数变 0 就是这条出事了），支持 Reconnect、按项目 Disable；`/mcp reconnect all` 一键重试全部失败 server（交互会话 v2.1.284+）。与 09 篇 `/doctor` 的分工：`/doctor` 查配置合法性，`/mcp` 查连接与工具存活；
- **headless 判活**：`--output-format stream-json` 的首个 `system/init` 事件（报告本次装配清单的开局事件）带 `mcp_server_errors` 字段——CI 里 server 没起来就让它 fail，靠它（05 篇 §1.6 收进编排四要素）。

**节末自查**：挂了三个 MCP 的会话里某个 server 掉线，第一条排查命令是什么？"Agent 没报错"能证明"server 活着"吗？

**坑三：hooks 里跑重活，每一步都在排队**。hooks 挂在事件点上，等于给 Agent 的每步动作装了收费站——PreToolUse/PostToolUse 在**每次**工具调用上触发，且默认**同步阻塞**到跑完（官方 async 节开篇："By default, hooks block Claude's execution until they complete"）。官方的代价账（[hooks 参考](https://code.claude.com/docs/en/hooks)，2026-10-24 核对）：

| 配置点 | 官方数字/行为 | 代价 |
|--------|-------------|------|
| matcher + `if` 双层收窄 | `if`（按权限规则语法再筛一层的条件）不命中则**根本不启动进程** | 不收窄 = 每次 Bash 都白起一个进程 |
| UserPromptSubmit 默认超时 | 600 压到 **30 秒** | 官方原话：它在每条 prompt 前跑且阻塞处理，"a stuck hook stalls the session"——卡住的 hook 拖死整个会话 |
| SessionEnd 总预算 | **1.5 秒**全家共享 | 清理脚本超时就别想收尾 |
| prompt/agent 型 hook 超时 | 30 秒 / 60 秒 | agent 型每次触发拉起最多 50 轮的子代理——**每次都是真金白银的模型调用** |

三条对策：①**匹配粒度收到最小**——`matcher: "Bash"` 只管 Bash，`if: "Bash(git push *)"` 把脚本启动机会砍到具体子命令（官方注释原话：不命中即 "avoiding the process spawn overhead"）；②**重活后台化**——`async: true` 立即放行、跑完下轮送达（但失去拦截权，decision 类字段全部无效），`asyncRewake: true` 再加"退出码 2 才唤醒 Claude"；③**找慢 hook 有仪表**——`claude --debug-file <路径>` 起会话，日志里每条 hook 一行 `Hooks: PostToolUse:Write [.claude/hooks/log-write.sh] finished with status 0 (31ms)`，搜 `Hooks:` 看行尾毫秒数即知谁在拖。对 §4 心得二"重逻辑放 PostToolUse"按官方语义补半步：PostToolUse 同样默认阻塞——真正的解法不是换事件，是**收窄匹配 + async**。

**节末自查**：一个 5 秒的 PostToolUse 测试 hook 会让一轮 20 次工具调用的任务至少慢多少？哪个字段能让它不挡路？

## 4.6 hooks 事件全家桶选型表：三用途 × 一句话判据

§4 的五事件是入门面，官方事件全集三十余个（[hooks 参考](https://code.claude.com/docs/en/hooks)，2026-10-24 核对），全配等于没配。选型先定**用途**再挑**事件**——三用途：**拦截**（改写或拦下动作）、**注记**（往 Claude 上下文塞 `additionalContext`）、**自动化**（纯副作用：通知/清理/审计，Claude 看不看无所谓）。本表只挂工程高频的十二个，不为配齐硬凑（本机 v2.1.306 `/hooks` 面板选 All events 可逐条核对）：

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

第二个维度是 **hook 类型**：`command`（跑命令，主力）、`prompt`（让模型单轮判一遍——判据直接写成人话如"拦任何读 .env 的 Bash"，默认超时 30 秒）、`agent`（拉起带工具的子代理实地核验——能读文件跑测试再下结论，实验特性，默认 60 秒）。选型口诀：字符串匹配选 command，"讲道理"的判据选 prompt，"要证据"的核验选 agent——后两者每次触发都是模型调用，高频事件上慎用。

**节末自查**：需求是"每次 Claude 写完 Java 文件自动跑编译检查，失败才打断它"——选哪个事件、哪种类型、要不要 async？

## 4.7 hooks 与权限模型的分工：确定性自动化 ≠ 安全边界（与 02 篇互锚）

02 篇的 allow/deny 规则与 hooks 的 PreToolUse 拦截看着同构，官方划了三条硬边界（[hooks 参考](https://code.claude.com/docs/en/hooks)，2026-10-24 核对）：

1. **deny/ask 规则永远先行**：官方明文 "Deny and ask rules are still evaluated regardless of what the hook returns"——hook 打印 `allow` 也翻不了 deny 规则的案。权限规则是法律，hook 是法律之下的执法员；
2. **`if` 过滤是 best-effort**：Bash 命令解析不出子命令时 hook 照跑不误，官方结论原话——硬 allow/deny "use the permission system rather than a hook"。安全边界（密钥、外发、删除）永远落 02 篇 §3 的 deny 规则，不落 hook；
3. **分工判据**：无条件永远拦/放 → deny/allow 规则（声明式，一行顶一个脚本，永不失效）；看内容/看状态有条件决策 → PreToolUse hook（可编程的活口）；**通过之后自动做某事** → 只有 hooks 能干（权限系统没有"然后"）。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    A["一次工具调用"] --> B{"02 篇权限规则<br/>deny 命中？"}
    B -- "命中" --> X["直接拒——hook 的 allow 翻不了案"]
    B -- "未命中" --> C{"PreToolUse hook<br/>给出决策？"}
    C -- "deny / exit 2" --> X
    C -- "allow" --> D["放行（ask 规则仍会再问）"]
    C -- "沉默 exit 0" --> E["走正常权限流程"]
```

一句话收束：**权限模型管"能不能"（静态边界），hooks 管"然后呢"（动态动作）**——把"能不能"写成 hook 脚本，等于把法律降级成执法员的自由裁量，该回 02 篇补规则。

**节末自查**："禁止读 .env"该配在哪？"读到 .env 就把内容脱敏后再给 Claude"又该配在哪？

## 5. 组合实战：一次"文档发布流水线"把四件套串起来

单一能力各自为战价值有限，组合起来才是工程。一条实测高效的发布流水线：

1. **SessionStart hook** 注入项目状态（当前批次、上篇收口位置）——冷启动即知道干到哪了；
2. **skill**（`/发布检查`）承载检查单：结构自检、mermaid 校验、死链扫描、字数下限——固定动作全在其中；
3. **子代理**并行跑两个互不依赖的检查（结构审计 + 引用审计），各自返回摘要，主会话不被过程污染；
4. **PostToolUse hook** 对每次文档编辑自动跑结构自检脚本——写坏的围栏当场红字，不等发布前；
5. **Stop hook** 推完成通知 + **PreToolUse 拦截**阻止对已发布归档目录的写入。

这条流水线的每个环节都是前文一节的直接应用；组装原则：**人在环上的点只剩"决策"（是否发布），一切"检查与通知"全部下放**。四件套的组合思路同理可迁移到发版流水线、数据订正流水线——凡是"固定检查单 + 危险动作拦截 + 完成通知"结构的流程，都适用。

## 6. 四件套选型速查

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    A{需求类型} -- "接外部系统" --> B["MCP<br/>三scope管理+最小权限"]
    A -- "重复流程固化" --> C["Skills<br/>第三遍手打就该沉淀"]
    A -- "脏活隔离/角色固化" --> D["子代理<br/>结果大过程脏可并行"]
    A -- "质量门禁/自动通知" --> E["Hooks<br/>Post先行Pre慎用"]
```

## 7. 总结

- MCP 最小权限 + 按任务启停；凭据只进 local scope；
- skills 沉淀流程标准，子代理保护主上下文，两者都是"上下文工程"的延伸；
- hooks 四事件五用法：PostToolUse 格式化是入门第一配置，PreToolUse 守门是机制级信任——配好后"盯梢型使用"彻底下线。

### 合上书自测

1. MCP 三 scope 各存哪里？凭据类为什么只进 local？挂 40 个工具会发生什么、怎么治理？
2. hooks 五事件各自的触发点与最典型用法是什么？哪两个事件构成「先拦后补」的守门与闭环？
3. PreToolUse 拦截脚本命中黑名单后，官方规定用哪个退出码表达「拦截」？其他非零码会发生什么？
4. 「hooks 是机制信任、CLAUDE.md 是意愿信任」——各自的适用面是什么？与 02 篇 deny/规则分层如何同构？
5. skills 与子代理各自解决什么问题？「第三遍手打就该沉淀」与「结果大、过程脏、可并行」分别是哪个的判据？
6. hooks 退出码三档（0/2/其他）各是什么语义？「沉默 ≠ 批准」与「exit 2 压倒 JSON allow」分别防哪种想当然？
7. MCP server 掉线的三个排错入口是什么？「Agent 没报错」在 tool search 关闭的配置下意味着什么？
8. hooks 与 02 篇权限规则的分工判据是什么？「硬 allow/deny 用权限系统」的官方依据是哪两条？

下一步：04 篇讲任务分解与人机分步协作——配置就绪后，先想清楚"任务怎么切、每步谁做"再进任务轨道；headless 工程化顺延至 05 篇。
