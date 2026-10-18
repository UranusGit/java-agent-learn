# 教程 25-Agent工程工具实战：Agent 工程工具实战 — 03-MCP 与 hooks 高阶自动化

> **定位**：扩展层四件套。MCP 接外部世界（数据库/API/浏览器），skills 沉淀可复用流程，子代理隔离上下文干脏活，hooks 把"人肉盯梢"变成自动闭环——hooks 是四件套里 ROI 最高、也最少人用足的，本篇给最大篇幅。全部从工程使用角度讲"什么场景配什么、配完得到什么"。
>
> **口径**：MCP 三 scope、skills/子代理目录约定、hooks 事件名均为通用稳定面；字段细节以官方文档与本机 `/mcp`、settings 面板核对。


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

## 2. Skills：把重复流程变成一句 `/命令`

`.claude/skills/<名称>/SKILL.md`（项目级，随 git 共享）或 `~/.claude/skills/`（个人级）里放"指令包"：触发词 + 步骤化的 prompt + 约束。适合沉淀：发版检查单、代码评审清单、文档生成模板。

> **规格来源**（2026-09-30 核对）：两个路径均为官方在列（[skills 文档](https://code.claude.com/docs/en/skills)）；另注——旧的单文件 `.claude/commands/` 自定义命令已并入 skills 体系（`.claude/commands/deploy.md` 与 `.claude/skills/deploy/SKILL.md` 都生成 `/deploy`，存量文件继续兼容）。

**心得**：skills 的价值不是"省打字"，是**流程标准化**——新人 clone 仓库就继承全组打磨过的 Agent 用法。判断要不要写成 skill：同一套指令你手打过第三遍，就该沉淀了。与本仓实践对应：mermaid 校验、文档结构自检这类"每篇必跑"的固定动作，都是 skill 形态的天然候选。

## 3. 子代理（subagents）：给脏活一个隔离的上下文

`.claude/agents/<名称>.md` 定义专用子代理（frontmatter 声明名字、职责描述、可用工具、模型）。

> **规格来源**（2026-09-30 核对）：`.claude/agents/` 与 `~/.claude/agents/` 两个位置、frontmatter 字段集 `name`/`description`/`tools`/`model` 均为官方规格（[子代理文档](https://code.claude.com/docs/en/sub-agents)；完整样例见 09 篇 §3）。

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

## 6. 总结

- MCP 最小权限 + 按任务启停；凭据只进 local scope；
- skills 沉淀流程标准，子代理保护主上下文，两者都是"上下文工程"的延伸；
- hooks 四事件五用法：PostToolUse 格式化是入门第一配置，PreToolUse 守门是机制级信任——配好后"盯梢型使用"彻底下线。

### 合上书自测

1. MCP 三 scope 各存哪里？凭据类为什么只进 local？挂 40 个工具会发生什么、怎么治理？
2. hooks 五事件各自的触发点与最典型用法是什么？哪两个事件构成「先拦后补」的守门与闭环？
3. PreToolUse 拦截脚本命中黑名单后，官方规定用哪个退出码表达「拦截」？其他非零码会发生什么？
4. 「hooks 是机制信任、CLAUDE.md 是意愿信任」——各自的适用面是什么？与 02 篇 deny/规则分层如何同构？
5. skills 与子代理各自解决什么问题？「第三遍手打就该沉淀」与「结果大、过程脏、可并行」分别是哪个的判据？

下一步：04 篇讲工程层——headless、CI 集成与多会话并行。
