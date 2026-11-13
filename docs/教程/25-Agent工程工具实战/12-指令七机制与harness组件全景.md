# 教程 25-Agent工程工具实战：Agent 工程工具实战 — 12-指令七机制与 harness 组件全景

> **定位**：前十章讲的是"某一机制怎么配好"（01 配 CLAUDE.md、03 配 MCP/hooks、09 开子代理），本篇回答一个更高层的问题——**"我脑子里这条指令，到底该放进七个机制中的哪一个"**。CLAUDE.md、rules、skills、subagents、hooks、output styles、追加系统提示，七种机制各自控制三件事：指令**何时加载**进上下文、**压缩后还在不在**、**权威度多大**。放对位置，指令便宜又可靠；放错位置，要么天天烧 token、要么关键时刻掉链子。本篇同时给 harness（工具外围生态）七大组件全景表——含 25 夹此前未覆盖的 **LSP**（符号级代码智能）与 **plugins**（打包分发）——以及 2026-10 新特性 **mods** 与 hooks 的能力边界。
>
> **口径**：全部内容萃取自 Anthropic 官方工程文章（来源逐节标注，URL 与本地知识库路径见各节「来源」块）；官方机制语义以官方文章发表时点为准，落地前以 code.claude.com 文档核对。
> **读者前置**：[教程 25-Agent工程工具实战/01-上下文工程与CLAUDE规则]（CLAUDE.md 怎么写）、[教程 25-Agent工程工具实战/03-MCP与hooks高阶自动化]（四件套怎么配）——本篇不重讲配置细节，只做决策路由。
> **与既有篇的分工**：01/03/10 篇 = 操作层（某一机制怎么配）；本篇 = 决策层（什么指令放哪里）+ 组件全景（还有哪些件可装）。

## 1. 为什么需要一个总决策框架：每条指令都有三属性

先立一个心智模型：**你写给 Claude 的每一条指令，都不只是"一句话"，而是一个有三重属性的工程构件**：

1. **加载时机**——它是会话一开始就在场，还是碰到相关文件才被读进来，还是根本不进上下文（在进程外执行）？
2. **压缩命运**——长会话触发 compaction（上下文压缩）之后，这条指令是被重新注入、被丢弃、还是压根不参与压缩？
3. **权威度**——它是"建议"（模型多数时候遵守）、还是"系统提示级"（最高服从权重）、还是"确定性执行"（代码保证 100% 发生）？

直觉的做法是把所有指令全塞进 CLAUDE.md——反正它"总会被读到"。官方工程文章点名批了这个直觉：CLAUDE.md 每一行**无论当前任务是否相关都在烧 token**，而且随着文件增长，真正重要的指令被稀释、遵守率反而下降（"This consumes tokens and dilutes adherence to the instructions that actually matter"）。指令机制选型的本质，就是拿**上下文成本**换**权威度与时机精度**。

一条白话先立住：**七个机制不是七个功能，是七个"货架"**——同样一瓶货（一条指令），放错货架，要么过期（压缩丢了）、要么占地（不相关也占上下文）、要么压坏别的货（权威度过高覆盖默认行为）。

> **来源**：Steering Claude Code: when to use CLAUDE.md, skills, hooks, and subagents（2026-06-18，https://claude.com/resources/articles/steering-claude-code-skills-hooks-rules-subagents-and-more ；知识库 `02_knowledge_corpus/claude_com/article/steering-claude-code-skills-hooks-rules-subagents-and-more.md`）。

> **自查一问**：你现在这个项目的 CLAUDE.md 里，有没有"只在某类任务才用得上"的内容？有的话它正在为每一次会话付费。

## 2. 七机制总表：加载时机 × 压缩行为 × 上下文成本

这张表是本篇的核心规格，来自官方工程文章的原文对照表（中文化并保留全部语义，参数细节以官方为准）：

| 机制 | 何时加载 | 压缩后行为 | 上下文成本 | 适用场景 |
|------|---------|-----------|-----------|---------|
| **CLAUDE.md（根）** | 会话启动，整个会话常驻 | 记忆化：读一次缓存整个会话；压缩后清缓存从磁盘重读 | **高**——每行无论相关与否都计费 | 构建命令、目录结构、编码规范、团队共识 |
| **CLAUDE.md（子目录）** | 按需——Claude 读到该子目录下的文件时才加载 | 压缩后即失，直到再次触碰该子目录 | **低**——只在相关子目录工作时消耗 | 子目录特有的规范（如 `app/api/` 下自己的约定） |
| **Rules**（`.claude/rules/`） | 会话启动（无作用域）或仅当触碰匹配路径（`paths:` 作用域） | 压缩时重新注入 | **中**——无作用域 = 常驻；路径作用域才省 | 具体约束（如"所有 API handler 必须校验输入"） |
| **Skills**（`.claude/skills/`） | 启动只加载 name+description；body 在调用时才加载 | 已调用的 skills 压缩时重新注入，共享一个总预算，最老的先丢弃 | **低**——body 只在调用时进上下文 | 程序化流程（部署清单、发布检查单、评审流程） |
| **Subagents**（`.claude/agents/`） | 启动只加载 name、description、工具清单；body 仅在被调用时进入**它自己的**上下文窗口 | 只有最终消息（摘要+元数据）回到主会话 | **低**——调用前主上下文零成本；独立窗口隔离运行 | 可隔离的旁路任务（深搜、日志分析、依赖审计） |
| **Hooks** | 生命周期事件触发时 | **完全绕过压缩**（配置在主上下文之外） | **低**——配置不占上下文；仅部分输出（如拦截错误）回写 | 确定性自动化：lint、拦截命令、完成通知、PreCompact 备份 |
| **Output styles**（`.claude/output-styles/`） | 会话启动，注入系统提示 | **永不压缩** | **高**——占上下文窗口，且**覆盖默认系统提示** | 角色级变更（代码助手 → 通用助手） |
| **追加系统提示**（`--append-system-prompt`） | 会话启动，CLI flag 传入 | 永不压缩；仅本次调用有效 | **中**——首请求后进 prompt 缓存 | 语气、输出长度、格式偏好（附加不替换） |

读表的三个要点：

- **"压缩后行为"列是长会话的命门**。01 篇讲过 `/compact` 丢上下文的风险，本表给出七机制各自的官方答案：CLAUDE.md 根文件、无作用域 rules、已调用 skills 压缩后会被**重新注入**（这正是 01 篇"关键约束落盘才管长期"的机制原理）；子目录 CLAUDE.md 与路径作用域 rules 压缩后**即失**；hooks 与 output styles **根本不在压缩范围内**。
- **成本列的"高"不是禁止，是定价**。根 CLAUDE.md 高成本换来的是"全时段在场 + 压缩存活 + 团队共识载体"三重回报——01 篇的本仓实践（规则写约束不写介绍）就是在为这个高成本控量。
- **权威度排序藏在机制类型里**：output styles 注入系统提示 = 最高服从权重（官方原话 "carry the highest instruction-following weight of any method"）；hooks = 确定性执行（代码保证）；CLAUDE.md/rules/skills = 模型遵从（多数时候遵守、压力下可能失守）。

表格给的是属性清单，五种核心机制在一次真实长会话里的**时间线**长这样（时序图从上到下即会话推进方向，注意"压缩"一行各机制命运的分化）：

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}"}}%%
sequenceDiagram
    participant MD as 根 CLAUDE.md
    participant RL as Rules
    participant SK as Skills
    participant SA as Subagent
    participant HK as Hooks
    Note over MD,HK: 会话启动
    MD->>MD: 全文注入·整个会话常驻
    RL->>RL: 无作用域 rule 注入<br/>（带 paths 的不注入）
    SK->>SK: 仅 name+description 注入
    SA->>SA: 仅 name+description+工具清单注入
    Note over MD,HK: 工作中（按需加载）
    MD->>MD: 读到子目录文件<br/>→ 该目录 CLAUDE.md 载入
    SK->>SK: 调用 /skill 或自动匹配<br/>→ body 注入
    SA->>SA: 派发→独立上下文窗口运行<br/>仅最终消息回主会话
    HK->>HK: 生命周期事件触发<br/>在进程外执行·不占上下文
    Note over MD,HK: 压缩（compaction）触发
    MD->>MD: 清缓存·从磁盘重读
    RL->>RL: 重新注入
    SK->>SK: 已调用的重注入<br/>共享预算·最老的先丢
    SA--xMD: 子目录 CLAUDE.md / 未调用内容<br/>不回来（再触碰才载入）
    Note over MD,HK: 全程
    HK->>HK: 完全绕过压缩
```

图上最值得看的一行是**压缩段**：同样是"写了指令"，根 CLAUDE.md 从磁盘满血复活、已调 skill 在预算内续命、子目录内容直接消失——长会话里"规则突然不管用了"的多数悬案，答案就在这一行。

**一个补充事实**：进入 auto mode（Claude Code 2026-08 起的默认权限模式，见 02 篇 §6）时，settings 里**允许任意代码执行的宽泛规则会被临时搁置**（如 `Bash(python:*)`、全量 shell 白名单）——否则这些命令会绕过分类器直接执行。切回其他模式后规则自动恢复，settings 文件本身不被修改。这条对你的启示：**手动模式下的"省事型"宽泛 allow 规则，在 auto mode 下等于没配**，重要的命令该走窄规则。

> **来源**：同 §1 steering 文（总表与 auto mode 搁置规则）；Auto mode is now the default in Claude Code（2026-08-07，https://claude.com/resources/articles/auto-mode-default-in-claude-code ；知识库同目录 `auto-mode-default-in-claude-code.md`）。

> **自查一问**：对照总表，"部署清单"这种 30 行流程该进哪个机制？（答案在 §4 路由表——先自己答再看。）

## 3. 逐机制语义要点：每个货架的摆放细则

总表给的是骨架，本节补每个机制的官方细则——**都是"放这里时要注意什么"的操作语义**。

### 3.1 CLAUDE.md：两种加载形态 + 运营纪律

根 CLAUDE.md 与子目录 CLAUDE.md 的加载差异（§2 表已列）带来几条官方运营纪律：

- **200 行上限 + 指定 owner + 像 code 一样 review 它的变更**。官方 tip 原话："Keep CLAUDE.md under 200 lines, give it an owner, and review changes to it like code."——共享仓库里的 CLAUDE.md 会像所有无主配置文件一样疯长（每人都往里追加、没人删），成本随规模复利。
- **把它当"代码库导览 + 索引"写**，不是知识本体：给 Claude 一张地图，指向它按需去读的其他文件（01 篇 §6 的"上下文不是越多越好"与本条互证）。
- **monorepo 玩法**：每个团队目录放自己的子目录 CLAUDE.md，各团队只加载自己的规范；用 `claudeMdExcludes` 设置排除自己永远不碰的团队的文件。
- **组织级强制**：安全政策、合规要求这类"必须对组织内所有仓库生效"的内容，可以用 MDM/配置管理统一下发一份集中管理的 CLAUDE.md，且** individual settings 排除不掉它**（这是下面 §4 "Never do this" 反模式的组织级解法之一）。

### 3.2 Rules：给约束加"路径作用域"

Rules 是 `.claude/rules/` 下的 markdown 文件，语法核心是 frontmatter 的 `paths` 字段：

```markdown
---
paths:
  - "src/api/**"
  - "**/*.handler.ts"
---
All API handlers must validate input with Zod before processing.
```

官方判据一句话：**跨切关注点、散落在多个（但非全部）目录的文件级约束，用路径作用域 rule，不用嵌套 CLAUDE.md**——比如"migrations 只许追加不许改"这种约束，它管的文件散在好几处，rule + paths 一条就罩住，且 docs-only 的会话里它完全不占上下文。无作用域 rule 在机械语义上等同于把内容写进 CLAUDE.md（总是加载、总是计费）。

### 3.3 Skills：流程类指令的家

细则三点：① 触发双通道——斜杠命令显式调用（`/code-review`）或按 description 自动匹配任务；② 压缩时已调用 skills 共享一个注入总预算，**最老的先丢**——一场会话里连续调用很多 skill 时注意最早那个可能已不在场；③ 官方 tip："程序性指令（部署流程、发布检查单、评审流程）属于 skill，不属于 CLAUDE.md"。怎么写好 skill 本身是门手艺，25 夹有专篇：[教程 25-Agent工程工具实战/13-Skills完整构建指南]。

### 3.4 Subagents：隔离是选它的第一理由

官方给 skill 与 subagent 的分界判据（原文直译）：**"当你希望流程在主线程里演完、你能看见并干预每一步，用 skill；当旁路任务（深搜、日志分析、依赖审计）的中间产物会塞满主会话而你不会再引用它们，用 subagent。"** 补充两个规模事实：subagent 可嵌套至 **5 层**深；dynamic workflows（动态工作流）可编排**数十到上百个**后台代理而保真——因为编排计划与中间结果存在脚本变量里、不进 Claude 的上下文窗口。五层由稳到激进的实操见 [教程 25-Agent工程工具实战/10-多Agent与AgentTeams实操]。

### 3.5 Hooks：五类型与"绕过压缩"的语义

细则四点：① 注册位置三处——settings.json、managed policy settings、skill/agent 的 frontmatter；② 五类型——**command / HTTP / mcp_tool**（确定性执行）与 **prompt / agent**（用模型判断而非规则决定输出）；③ 低成本的来源是"配置活在主上下文之外"——它不是给模型读的指令，是 harness 跑的代码；④ 输出语义：拦截类 hook 的 stderr 会回写主上下文（Claude 得知道为什么被拒），多数 hook 输出**不**回写（比如 PreCompact 备份了聊天记录，Claude 并不知道备份文件在哪——需要 Claude 知道的事，别只做在 hook 里）。事件全家桶选型表见 [教程 25-Agent工程工具实战/03-MCP与hooks高阶自动化 §5]。

### 3.6 Output styles 与追加系统提示：最高权威的两把刀

两把刀都要慎用，且刀刃方向不同：

- **Output styles 替换默认系统提示**（除非 frontmatter 设 `keep-coding-instructions: true`）。默认系统提示里装着 Claude Code 作为**软件工程助手**的关键行为：改动范围控制、注释增删规则、安全关切处理、"宣告完成前先跑测试"的验证习惯。自定义 style 默认把这些全丢掉——Claude Code 从工程师助手退化成通用助手。官方建议：先看内置 styles（**Explanatory** 教学模式 / **Learning** 协作模式等），覆盖大多数需求且零维护。
- **追加系统提示是加法不是替换**：只增不改、只对本次调用生效。但它有**递减收益**（diminishing returns）——追加的指令越多，遵守越松，互相矛盾的指令尤其如此。

> **来源**：同 §1 steering 文 §Output styles / §Appending the system prompt。

> **自查一问**：如果你写了一个自定义 output style 却发现 Claude 不再主动跑测试了，最可能的原因是什么？（默认工程指令被 style 覆盖丢掉了——补 `keep-coding-instructions: true` 或换内置 style。）

## 4. 反模式路由表：五个"放错了"的信号与去处

官方文章给了五个具体的"放错位置"症状，每条都有明确的正确去处。这是本篇最实用的决策表：

| 症状（你在 CLAUDE.md 里写了……） | 为什么错 | 正确去处 |
|------|---------|---------|
| "Every time X, always do Y"（每次编辑后跑 prettier） | 靠模型自觉的"每次"不可靠——模型**选择**跑格式化和格式化**自动跑**是两回事 | **hook**（settings.json 注册，确定性触发） |
| "Never do this"（绝对禁止项） | 指令是错的工具——长会话、歧义场景、或任务文件里的 prompt 注入都可能让它失守；真正的护栏必须确定性 | **hook**（PreToolUse 检查后 exit 2 拦截）+ **permissions**（deny 规则）；组织级强制用 **managed settings**（管理员下发、本地配置不可覆盖） |
| 30 行的操作流程 | CLAUDE.md 是"事实"的家（构建命令、目录布局、规范），不是"流程"的家 | **skill**（`.claude/skills/`，调用才加载） |
| 只管某目录的规则但没写 paths | 无作用域 = 机械等价于 CLAUDE.md，永远计费 | **rule + `paths:`**（路径作用域，相关才加载） |
| 个人偏好写进项目级 CLAUDE.md | 项目的文件是团队共识的家；个人偏好被带给了每个同事 | **用户级文件**（user-level，任何仓库都加载、只属于你） |

把这张表压成一句路由口诀：**"每次都要"→hook，"绝不允许"→hook+权限，"一套流程"→skill，"只管一片"→scoped rule，"只管我自己"→用户级文件。剩下的"团队共识与代码库事实"才留在 CLAUDE.md。**

用一张图收拢七机制的决策路由（先按"触发方式"分流，再看"放在哪"）：

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}"}}%%
sequenceDiagram
    participant You as 你（路由）
    participant D as 一条新指令
    participant Out as 去处

    You->>D: 这条指令该放哪？
    You->>D: 问 1：必须 100% 发生吗？（确定性）
    alt 是
        D->>Out: hook 或 permissions（组织级 → managed settings）
    else 否
        You->>D: 问 2：长流程/专业流程？（调用才展开）
        alt 是
            alt 隔离运行、只要结论
                D->>Out: subagent
            else 主线程可见每步
                D->>Out: skill
            end
        else 否
            You->>D: 问 3：只与某些路径相关？
            alt 是
                D->>Out: rule + paths 作用域，或子目录 CLAUDE.md
            else 否（全团队随时该知道的事实：构建/结构/规范）
                D->>Out: 根 CLAUDE.md（≤200 行、有 owner）
            end
        end
    end
    opt 角色级换人设（支线，非日常去处）
        Note over D,Out: output style / 追加系统提示——最高权威、慎用
    end
```

图上读出一个要点：**分流主干是三问递进，output style 与追加系统提示挂在支线上**——官方语境里它们是"换角色/调风格"的特殊件，不是日常指令的常规去处。

> **来源**：同 §1 steering 文 §When to use each method。

> **自查一问**：五个症状里，哪一个的错误后果最隐蔽？（"Never do this"——它平时 100% 有效，让你误以为配了护栏，压力/注入场景才失守。）

## 4.5 扩展走查：用路由表审计一个真实仓库（本教程补充设计）

路由表最容易"看懂但不会用"——解法是拿一个真实仓库完整过一遍。审计对象就是**你正在读的仓库**：demo01 的 Claude Code 配置现状，七个机制里有三个在用、四个为空，这个"偏科"现状恰好能演示审计的完整思路。

**第一步：盘点现状**（`ls .claude/` + 根目录即可完成）：

| 机制 | 本仓现状 | 规模 |
|------|---------|------|
| CLAUDE.md（根） | ✅ 重度使用 | 315 行——超官方 200 行建议，但头部是 10 行路由表（"按需检索"设计，01 篇 §8 已裁决为渐进披露的合规形态） |
| CLAUDE.md（子目录） / Rules | ❌ 无 `.claude/rules/` | — |
| Skills | ✅ 6 个 | curl-gen / frontend-gen / learning-scaffold / md-style / mermaid-typora / project-steering |
| Subagents | ❌ 无 `.claude/agents/` | 会话内临时子代理在用（10 篇档位一） |
| Hooks | ❌ 无 settings.json | — |
| Output styles / 追加提示 | ❌ 无 | — |

**第二步：逐项审计——先判"在用的用对没有"，再判"空缺的是不是缺口"**。

在用的三项，对照 §2 总表逐个过：CLAUDE.md 315 行"超重"——但按 §2 的"高成本换三重回报"定价逻辑，它换来的是路由表的**按需检索**（每类任务只读自己那块），且关键铁律区每行都过 01 篇 §7 的"为什么+判据+边界"三要素——**行数超而结构性合规，审计结论是"保留 + 持续用 /doctor 瘦身复审"，不是"砍到 200 行"**（规则要看语义密度，不看行数死刑）。6 个 skills 逐个问"是流程吗"——全是（生成 curl / 生成前端 / 学习脚手架 / 排版规范 / mermaid 校验 / 项目推进），没有一个该挪去 CLAUDE.md——**货架挂对了**。

空缺的四项，逐个过 §4 路由表——**这是审计的真正产出**：

1. **Hooks 缺口的真实信号**：本仓每篇文档交付前要跑两个校验脚本（`check-md-structure.py` + `check-mermaid-audit.py`），现在写在 PLAN.md 续做协议里——**靠模型每次自觉记得跑**。按路由表第一行，"每次都要"就该 hook 化：PreToolUse 或 Stop hook 在 git commit 时自动跑双检、不合格 exit 2 拦截。这是真缺口——历史上"忘了跑自检就提交"发生过，靠人记的确定性要求就是 hook 的领地；
2. **Rules 缺口**：本仓有明确的路径相关约束（如项目篇的铁律六只管 `docs/项目/**`、教程篇的教材元素律只管 `docs/教程/**`），现在全部住在根 CLAUDE.md 里由路由表人工分发——若迁到 `.claude/rules/` + `paths:` 作用域，**分发电由机制自动完成**（Claude 碰到项目篇文件时规则自动在场）。这是"值得做但不紧急"：路由表当前能工作，等 CLAUDE.md 再膨胀时迁移的收益才超过迁移成本——**审计结论是"挂账"而不是"立刻做"**；
3. **Subagents 缺口**：无自定义子代理文件。对照 10 篇档位模型——会话内临时派发（档位一）已覆盖当前任务形态，且派发任务同质性不高（每篇文档的任务书都不同），**沉淀 `.claude/agents/` 文件的复用收益不足**——审计结论是"现状合理"。反例：如果每周都要做"同类文档的结构审计"，那就是该沉淀成 agent 文件的信号；
4. **Output styles**：无且**不该有**——本仓需要的正是 Claude Code 默认的工程助手行为（本篇 §3.6 讲过自定义 style 会丢默认工程指令），换人设对本仓是纯损失。**审计结论是"保持为空"**——空缺 ≠ 缺口，这是最重要的审计判断。

**第三步：提炼审计方法**（比结论更可迁移的三句）：①**在用的先审"用对没有"，再看"够不够"**——用错的机制比缺的机制危害大；②**空缺逐个过路由表问"有没有对应症状"**——有症状（如"靠人记的确定性动作反复被忘"）才是缺口，无症状的空缺是合理留白；③**每个结论都带"为什么现在不做"**——审计的产出不是待办清单，是"做/挂账/合理留白"三分类，挂账项要写清触发条件（如"CLAUDE.md 再膨胀时迁 rules"）。

> **扩展样例性质声明**：本节审计对象为本仓真实配置（数据为 2026-10-31 实盘盘点），方法为本教程对 §2/§4 路由表的应用示范。

## 5. harness 组件全景：七件套 + 两个易漏件

指令机制之外，官方在大型代码库文章里给了一张 harness（模型外围生态）组件全景表。harness 与模型的分工心法一句话：**"团队普遍误解是能力由模型单独决定；实践中，模型外围的生态（harness）对 Claude Code 表现的影响大过模型本身。"**（"the harness—determines how Claude Code performs more than the model alone"）

| 组件 | 它是什么 | 何时加载 | 最佳场景 | **最常见的错误用法**（官方原文归纳） |
|------|---------|---------|---------|------|
| CLAUDE.md | 自动读取的上下文文件 | 每次会话 | 项目规范、代码库知识 | 把可复用专业经验塞进去（那是 skill 的事） |
| Hooks | 关键时刻运行的脚本 | 事件触发 | 自动化一致行为、沉淀会话经验 | 该自动跑的事用 prompt 描述 |
| Skills | 按任务类型打包的指令 | 按需（相关才载） | 跨会话/跨项目的可复用专长 | 全塞进 CLAUDE.md |
| Plugins | skills+hooks+MCP 配置的打包件 | 配置后常在 | 把好配置分发给全组织 | 让好配置留在个人手里（tribal knowledge） |
| **LSP** | 经语言服务器提供实时代码智能 | 配置后常在 | 强类型语言的符号级导航与错误检测 | **以为它是自动的**（需装 code intelligence 插件与对应语言服务器） |
| MCP servers | 外部工具与数据的连接 | 配置后常在 | 接入内部工具 | 基础件还没配好就先建 MCP 连接 |
| Subagents | 隔离上下文的 Claude 实例 | 被调用时 | 探索与编辑分离、并行 | 在同一会话里又探索又编辑 |

表里两个此前篇章没讲过的件值得展开：

**LSP（Language Server Protocol，语言服务器协议）**——给 Claude 配上你 IDE 里的"转到定义/查找引用"。没有 LSP 时 Claude 靠文本模式匹配，在大代码库里 grep 一个常见函数名会命中成千上万处、烧上下文开文件确认哪个才对；有 LSP 时按**符号**过滤，只返回指向同一符号的引用——"过滤发生在 Claude 读任何东西之前"。官方案例：一家企业软件公司在全员铺开 Claude Code **之前**先组织级部署 LSP 集成，专门为了让 C/C++ 导航在大规模下可靠；对多语言代码库这是**最高价值投资之一**（"one of the highest-value investments"）。落地路径：安装对应语言的 code intelligence 插件 + 语言服务器二进制（文档见 code.claude.com 的 LSP 页）。注意表里"常见错误"列的提醒：它不是开箱自动的，要装、要配。

**Plugins（插件）**——把验证过有效的 skills、hooks、MCP 配置**打包成一个可安装单元**，新工程师入职第一天装上插件就拥有老手的全套上下文与能力；更新经 managed marketplace 组织级分发。官方案例：一家大型零售组织把"连接内部分析平台"的 skill 做成插件，先在业务侧铺开再推广。它的对立面是官方点名的组织病：**好配置部落化**（"good setups can stay tribal"）——能力只活在个别高手的机器上，人走了配置就没了。

另一张官方全景图是 build 顺序：**CLAUDE.md 打底 → hooks 让配置自我改进 → skills 按需供 expertise → plugins 分发 → MCP 连外部**，LSP 与 subagents 是补全的两翼。hooks 那一步官方给了一个多数团队没想到的用法：不止"防错"，更是**持续改进回路**——stop hook 在会话结束时趁上下文还热反思本次会话、提议 CLAUDE.md 更新；start hook 按开发者动态加载其模块专属上下文。"多数团队以为 hooks 是防 Claude 做错事的脚本，但更有价值的用法是持续改进。"（03 篇的 hooks 是"防错 + 自动化"口径，本条是官方给的第三种口径：**让配置自己长**。）

> **来源**：How Claude Code works in large codebases（2026-05-14，https://claude.com/resources/articles/how-claude-code-works-in-large-codebases-best-practices-and-where-to-start ；知识库同目录 `how-claude-code-works-in-large-codebases-best-practices-and-where-to-start.md`）。仓库级与组织级配置模式的全量展开在 [教程 25-Agent工程工具实战/15-大型代码库与长青项目实战]。

> **自查一问**：七组件表里，你们团队的"Claude Code 配置"现在活在谁的机器上？如果答案是"某个高手的"，你中的就是 plugins 那一行要治的病。

## 6. mods：hooks 之后的下一代定制点（2026-10 新）

2026-10-01 官方上线 mods——**用几行 TypeScript 改变 Claude Code 行为与外观的小函数**，随 plugins 分发，CLI 与桌面端通用。它和 hooks 的边界是本节要立的：

| 维度 | hooks | mods |
|------|-------|------|
| 形态 | 命令/HTTP 端点/prompt（配置声明） | TypeScript 函数（可编程） |
| 能力 | 事件触发时**执行**一段逻辑；不能改写事件、不能画 UI、不能替换功能 | 在事件**之前/之后/代替/包裹**运行：改写 prompt、拦截改写重试工具调用、批准或拒绝权限请求、**从工具输出里抹掉密钥再让 Claude 读**、编辑或替换界面元素、加按钮和输入框 |
| 沙箱 | 以配置权限为准 | **与 Claude Code 同权限、无沙箱**——只装可信来源（官方原话警告） |
| 叠加语义 | 按注册配置触发 | 同一事件多 mods 按**加载顺序**执行——先加载的先看到事件、最后看到结果，可跨作者堆叠 |

三个官方信号值得注意：① **内置功能正在 mods 化**——`/diff` 已经是一个 mod（可在插件里关掉或替换），官方计划把更多内置功能迁成 mods，最终形态是"小核心 + 按需装回"；② **企业安全件**：Team/Enterprise 与受管机器上内置 `sec-default` mod 最先加载，阻止用户安装的 mods 干危险事（比如覆盖权限 deny 规则），管理员可自建 mods 但应把 `sec-default` 加回加载列表；③ **可以自举**——让 Claude Code 自己写 mod、安装、热重载。团队玩法示例（官方列举）：CI/CD 状态面板 mod、生产配置改动强制确认 mod、审计日志 mod（最先加载、记录其他所有 mods 的调用）。

对本仓读者的落点：mods 目前是前沿特性，**hooks 能解决的不必上 mods**（生态更稳、配置更简单）；当你需要"改写事件内容 / 自定义 UI / 替换内置功能"这三类 hooks 做不到的事时，mods 是官方指定的出路。

> **来源**：Customize Claude Code with mods（2026-10-01，https://claude.com/resources/articles/claude-code-mods ；知识库同目录 `claude-code-mods.md`）。

## 7. 企业级应用场景

本篇的六块决策资产（三属性心智模型 §1 / 七机制总表 §2 / 逐机制语义要点 §3 / 反模式路由表 §4 / harness 组件全景 §5 / mods 边界 §6）在一个人手里是选型知识，在组织手里是配置治理制度——**"这条指令放哪"的裁决权从个人直觉变成组织级可复现的标准**，六类组织现场各有一道自己的坎。本节先给按组织形态分组的速查总表扫全貌，再展开五个重点场景，每个带一套可照抄工件。

> **工件口径**：本节 11 个工件的 frontmatter/JSON 语法、目录落位、hook 脚本行为均已在 /tmp 建副本实跑核对（frontmatter 解析 + 严格 JSON 解析 + 脚本真实输入输出取证 + 注释密度核对）；凡涉及"Claude 读到 skill/规则后行为怎么变""hook 打回后 Claude 怎么改道"的预期表现一律是**形态描述档**，以实际运行为准——不编造模型回复冒充实跑。

### 7.1 场景速查总表（六类组织 × 15 行）

| 组织形态 | 组织现场 | 卡点 | 落点（机制 → 节号） |
|---------|---------|------|-------------------|
| 平台工程团队 | 40+ 仓的 Claude Code 配置各长各的，没有统一裁决标准 | "指令放哪"靠个人理解，审计结论不可复现 | §4 路由表固化为审计 skill，全仓同一套判据（工件见本节场景一） |
| 平台工程团队 | "每次编辑后跑格式化"写进 CLAUDE.md 靠模型自觉 | 愿望式信任，时灵时不灵 | §4 症状一 → hook 确定性触发（事件怎么选见 03 篇 §5） |
| 平台工程团队 | "交付前必跑双检"只写在交付清单里靠人记得 | 确定性动作靠人肉记忆维系 | §4.5 审计法：靠人记的确定性要求就是 hook 的领地 |
| 金融合规团队 | 绝禁项（force push / 直连生产库）写成 CLAUDE.md 常驻条目 | 长会话/歧义/注入下失守，监管问"怎么保证的"答不出 | §4 症状二 → deny + PreToolUse exit 2 + managed settings（工件见本节场景二） |
| 金融合规团队 | 安全政策要求对全组织所有仓无条件生效 | 项目层配置各仓可自行修改 | §3.1 组织级集中下发 CLAUDE.md——individual settings 排除不掉 |
| 金融合规团队 | 规则库三年没人 review，谁都可以往里追加 | 文件疯长、重要指令被稀释 | §3.1 运营纪律：200 行上限 + 指定 owner + 像 code 一样 review 变更 |
| monorepo 研发组织 | 五个团队的规范全塞根 CLAUDE.md（800 行） | 不相关团队的规范每次会话都计费 | §3.1 monorepo 玩法：子目录 CLAUDE.md + claudeMdExcludes（工件见本节场景三） |
| monorepo 研发组织 | "migrations 只许追加"这类跨目录约束没去处 | 写根文件 = 全队常驻计费 | §3.2 rule + `paths:` 路径作用域——碰相关路径才加载 |
| monorepo 研发组织 | 大库 grep 常见函数名命中成千上万处 | 导航靠文本匹配烧上下文 | §5 LSP：符号级过滤，"过滤发生在 Claude 读任何东西之前" |
| 外包/多客户交付团队 | 个人偏好（回复中文/命名口味）提交进客户仓项目规则 | 项目层混入个人层，全队被带 | §4 症状五 → 用户级文件（任何仓库都加载、只属于你） |
| 外包/多客户交付团队 | 本机配的宽泛 allow 到新环境 auto mode 下突然失效 | 宽规则被搁置不自知，免审面归零 | §2 auto mode 搁置规则——重要命令写窄规则（权限语义详见 02 篇 §6） |
| 规模化采纳组织 | 好配置只活在两三个高手的机器上，人走配置没 | 官方点名的组织病：好配置部落化 | §5 plugins：skills+hooks+MCP 打包组织级分发（选型清单见本节场景四） |
| 规模化采纳组织 | 新人入职第一周上下文为零，配置靠手把手传 | 能力传递不可复制 | §5 plugins：入职第一天装上即拥有老手全套上下文与能力 |
| 成长期产品团队 | CLAUDE.md 停在一年前，同样的纠正每周重复手打 | 配置只防错不进化 | §5 hooks 第三口径：stop hook 反思会话提议更新（工件见本节场景五） |
| 成长期产品团队 | 长会话里"规则突然不管用了" | 不知规则被压缩丢弃 | §2 压缩行为列：根文件/无作用域 rules/已调 skills 重注入，子目录内容即失 |

15 行合起来正是 §1 那句话的组织级版本：每行卡点的根子都是**指令的三属性（加载时机/压缩命运/权威度）没有跟组织的需求对上**。

### 7.2 重点场景展开

#### 场景一：平台工程团队——把反模式路由表固化成审计 skill

**组织现场**：八人平台工程组管 40+ 个仓的 Claude Code 配置。各仓配置质量参差：有的 CLAUDE.md 塞满流程、有的绝禁项靠指令硬扛、有的确定性动作靠人肉记忆。组里想做一轮全仓治理，但"这条指令放哪"的裁决标准在每个人脑子里，两个人审同一个仓，结论对不上。

**痛点**：审计不可复现——标准没固化，人走标准走；审计一次就失效，新仓长出来又是野生的。§4.5 走查法是"一个人拿一个仓手过一遍"的教学形态，组织级要的是可分发的机械判据。

**落点**：§4 五症状路由表 + §4.5 审计方法三句——把路由表写成 skill，让 Claude 按统一判据审计任意仓库；§3.3 skills 触发双通道保证"审计"这个低频流程不占日常上下文。

**设计要点**：

- skill body 就是路由表的机械化：盘点 → 在用的过症状 → 空缺的问症状 → 三分类报告，顺序固定
- 三分类（做/挂账/合理留白）直接搬 §4.5 第三步——审计的产出不是待办清单，挂账项必须带触发条件
- 工件自包含：五症状清单全文写进 skill body，不引用本教程——照抄到任何仓库独立可用
- description 绑触发短语（"审计 Claude Code 配置"），写法遵循 [教程 25-Agent工程工具实战/13-Skills完整构建指南 §3]——description 是"何时触发我"的说明书

工件全文（`.claude/skills/audit-instruction-placement/SKILL.md`，自包含可照抄）：

```markdown
---
name: audit-instruction-placement
description: 审计当前仓库的 Claude Code 指令落位——逐条检查指令是否放进正确的机制（CLAUDE.md / rules / skills / subagents / hooks / output styles），输出"做 / 挂账 / 合理留白"三分类报告。Use when the user asks to 审计 Claude Code 配置、检查指令放没放对位置、给 CLAUDE.md 或 hooks 做体检、评估某个机制该不该配。
allowed-tools: [Read, Grep, Bash]
---

# 指令落位审计（Instruction Placement Audit）

<!-- 这个 skill 把组织统一的裁决标准固化下来，替代"这条指令该放哪"的口口相传：
     谁来审计都跑同一套判据，结论可复现、可互查——审计标准住在 skill 里而不是某个高手的脑子里。
     方法三句话（审计纪律，顺序固定）：
     ① 在用的先审"用对没有"——用错的机制比缺的机制危害大；
     ② 空缺的逐个对照症状清单问"有没有对应症状"——有症状才是缺口，无症状是合理留白；
     ③ 每条结论必须落到三分类之一并给判据——没有分类与判据的"建议优化配置"一律不合格。
     审计产出不是待办清单：是"做 / 挂账 / 合理留白"三分类，挂账项必须写清触发条件。 -->

## 第一步：盘点现状

逐项确认七个机制的现状（在用 / 为空），不跳项、不凭印象，用命令取证：

1. `find . -name "CLAUDE.md" -not -path "*/node_modules/*"`——根文件与各子目录文件在哪
2. `ls .claude/rules/ 2>/dev/null`——路径作用域规则
3. `ls .claude/skills/ 2>/dev/null`——技能
4. `ls .claude/agents/ 2>/dev/null`——子代理
5. 读 `.claude/settings.json` 与 `.claude/settings.local.json` 的 `hooks` 与 `permissions` 段
6. `ls .claude/output-styles/ 2>/dev/null`——自定义输出风格
7. 在仓库文档（README、构建文档、交付清单、团队 wiki 导出）里搜"每次""记得""别忘了""必须跑"——
   找出靠人记得维系的确定性动作；它们不表现为"少了某个配置文件"，恰是最常漏的真缺口

## 第二步：在用的逐条过五症状清单

对根 CLAUDE.md 与共享配置里的每一条指令，对照下列五行找症状；
命中哪行就引用哪行，禁止跳过判据直接给建议：

1. 症状："Every time X, always do Y"（每次编辑后跑格式化）——为什么错：靠模型自觉的"每次"不可靠，模型选择跑与格式化自动跑是两回事——去处：hook（settings.json 注册，确定性触发）
2. 症状："Never do this"（绝对禁止项）——为什么错：指令是错的工具，长会话、歧义场景、任务文件里的注入都可能让它失守——去处：hook（PreToolUse 检查后 exit 2 拦截）+ permissions.deny；组织级强制用 managed settings
3. 症状：30 行以上的操作流程——为什么错：CLAUDE.md 是"事实"的家（构建命令、目录布局、规范），不是"流程"的家——去处：skill（.claude/skills/，调用才加载）
4. 症状：只管某目录的规则但没写作用域——为什么错：无作用域等于永远计费——去处：rule + paths 路径作用域，或子目录 CLAUDE.md
5. 症状：个人偏好写进项目级 CLAUDE.md——为什么错：项目的文件是团队共识的家，个人偏好被带给了每个同事——去处：用户级文件（任何仓库都加载、只属于你）

## 第三步：为空的机制逐个问症状

1. hooks 为空——第一步第 7 项搜到"靠人记得"的项了吗？搜到即真缺口
2. rules 为空——有没有"只管某些路径"的约束正住在全量常驻文件里？
3. skills 为空——有没有 30 行以上的操作流程躺在 CLAUDE.md 或 wiki 里？
4. subagents 为空——有没有"中间产物塞满会话、结论才有用"的旁路任务？
5. output-styles 为空——多数仓库的正确答案就是保持为空：默认工程行为正是要的，空缺不等于缺口

<!-- 第三步的关键在"问症状"而不是"补齐全"：为空本身不是问题，
     为空且找不到对应症状才是健康状态；强行补齐只会装上用不到的机制。 -->

## 第四步：输出三分类报告

每条结论按固定格式给，缺分类或缺判据的重写：

1. 做——引用命中的症状行 + 具体配置动作（写进哪个文件、写什么）
2. 挂账——现在不做的理由 + 升级触发条件（什么情况出现时升为"做"）
3. 合理留白——为什么为空是正确的（无症状）

<!-- 质量判据：拿着报告动手的人不需要再读任何背景文章；
     每条"做"都能直接抄成配置，每条"挂账"都写得出触发条件；
     报告里出现"建议进一步优化"这类无判据措辞，视为审计失败重跑。 -->
```

**怎么用**：① 按路径落盘（目录名 = skill 名，主文件逐字叫 SKILL.md）；② 在任意待审计仓库的会话里说"审计这个仓的 Claude Code 配置"或 `/audit-instruction-placement`；③ 审计报告落盘存档，下一季度复跑对比。

**预期表现**：

- **结构性确定（实跑取证，2026-11-13）**：frontmatter 三键 name/description/allowed-tools 解析通过；name 为小写连字符、不含保留字；allowed-tools 解析为 Read/Grep/Bash；body 四步结构完整。
- **模型行为**：Claude 按 skill 四步产出报告——每条结论落"做/挂账/合理留白"三分类、引用命中的症状行、给具体配置动作；描述形态如此，以实际运行为准。

#### 场景二：金融合规团队——绝禁项搬迁对照（指令 → deny + hook + managed settings）

**组织现场**：合规审查团队在 CLAUDE.md 里维护一批"Never"条目：禁止 force push、禁止直连生产库、禁止删表。平时确实没出过事；监管检查时被问"这条红线是靠什么保证的"，团队拿不出机制级证据——能给出的只有"写在规则文件里，模型一般会遵守"。

**痛点**：§4 症状二的完整病理——指令是错的工具：长会话、歧义场景、任务文件里的 prompt 注入都可能让它失守；而且它平时 100% 有效，让团队误以为配了护栏（五个症状里最隐蔽的一个）。监管要的是确定性执行证据，模型遵从给不了。

**落点**：§4 症状二的去处——hook（PreToolUse exit 2 拦截）+ permissions deny 规则；组织级强制用 managed settings。三层分工：**deny 是静态法律**（精确模式一条拦一条）、**hook 是执法员**（token 级扫描兜住 deny 前缀匹配的空隙）、**managed settings 让成员本地改不掉**。

**设计要点**：

- 搬迁前先过定性判据：违反即事故才搬，质量级禁令留在 CLAUDE.md 当软约束（deny 只用于绝对红线）
- CLAUDE.md 整行删除、不保留软提醒副本——机制层已确定性拦截，留一行等于双重维护加每会话白付 token（§1 定价）
- 拦截理由写成"能行动的理由"——stderr 会原样给 Claude，给红线也给出路
- 每条搬迁登记进台账文件：定性/去处/证据位置三样齐，审计问起直接翻台账

工件一（`.claude/settings.json`，法律层 + hook 注册段——settings 是严格 JSON，注释与尾逗号都是语法错误）：

```json
{
  "permissions": {
    "deny": [
      "Bash(git push --force:*)",
      "Bash(git push -f:*)"
    ]
  },
  "hooks": {
    "PreToolUse": [
      {
        "matcher": "Bash",
        "hooks": [
          { "type": "command", "command": "python3 .claude/hooks/block_force_push.py" }
        ]
      }
    ]
  }
}
```

工件二（`.claude/hooks/block_force_push.py`，执法层脚本全文）：

```python
#!/usr/bin/env python3
# .claude/hooks/block_force_push.py —— PreToolUse 拦截 force push（绝禁项的执法层）
# 与 deny 规则的分工（法律层/执法层双层）：deny 是静态法律——前缀模式一条拦一条，
# 管得住"git push --force 开头"的写法；本脚本是执法员——做 token 级扫描，
# 兜住 deny 前缀匹配罩不到的变体（全局选项插中间、复合命令、+branch 强推写法）。
# 速度纪律：PreToolUse 在每次工具调用前都跑，本脚本只做内存里的 token 判断，零额外 IO。
import json
import sys

FORCE_FLAGS = {"-f", "--force"}  # git force push 的两种旗标写法


def is_force_push(tokens) -> bool:
    # 保守口径：宁可误拦让人走审批，不可漏拦覆盖远端历史。
    # git 与 push 只要求"都出现"（容忍 git -C repo push 这类全局选项插中间的写法）；
    # force 旗标与 +branch 只在 push 之后找——避免把提交信息里的"push"单词误判成强推。
    if "git" not in tokens or "push" not in tokens:
        return False
    if "--force-with-lease" in tokens:
        return False  # 带租约校验的受控覆盖：按本组织口径放行（要同拦就删掉本行）
    after_push = tokens[tokens.index("push") + 1:]
    return bool(FORCE_FLAGS & set(after_push)) or any(t.startswith("+") for t in after_push)


def main() -> int:
    try:
        data = json.load(sys.stdin)
    except json.JSONDecodeError:
        # 输入不可解析：fail-open 放行。硬边界由 deny 规则兜底（法律永不宕机），
        # 执法员宕机时让位给法律，而不是把大门焊死让所有人都过不去。
        print("block_force_push: 输入不可解析，已放行（deny 规则仍在兜底）", file=sys.stderr)
        return 0

    if data.get("tool_name") != "Bash":
        return 0  # 配置层 matcher 已收窄到 Bash，脚本里再防一层工具名

    cmd = (data.get("tool_input") or {}).get("command", "")
    if is_force_push(cmd.split()):
        # exit 2 + stderr：stderr 会原样给 Claude，所以写成"能行动的理由"——
        # 哪条红线、给哪条出路，Claude 拿到才能自己改道而不是瞎猜为什么被拦。
        print(
            "红线：禁止 force push（含 +branch 强推写法），远端历史受保护。"
            "确需覆盖远端时走人工审批：先在工单说明原因，由两人复核后代执行。",
            file=sys.stderr,
        )
        return 2
    return 0  # 未命中：沉默放行，审批弹窗照常走


if __name__ == "__main__":
    sys.exit(main())
```

**预期表现（脚本路实跑取证，2026-11-13）**——`echo '<样例>' | python3 .claude/hooks/block_force_push.py`：

| 输入样例 | stdout | stderr | 退出码 |
|---|---|---|---|
| `tool_name:"Bash"`，`command:"git push --force origin main"` | 无 | `红线：禁止 force push（含 +branch 强推写法），远端历史受保护。确需覆盖远端时走人工审批：先在工单说明原因，由两人复核后代执行。` | **2** |
| 同上，`command:"cd /srv/app && git push -f"`（复合命令） | 无 | 同上拦截理由 | **2** |
| 同上，`command:"git -C /srv/app push origin +release"`（+branch 强推变体） | 无 | 同上拦截理由 | **2** |
| `command:"git push --force-with-lease origin main"`（受控覆盖，本组织口径放行） | 无 | 无 | 0 |
| `command:"git push origin feature/auth"`（普通 push） | 无 | 无 | 0 |
| 输入 `not-json`（异常输入） | 无 | `block_force_push: 输入不可解析，已放行（deny 规则仍在兜底）` | 0 |

六路合起来正是法律层/执法层分工的活体演示：deny 管前缀精确匹配，hook 兜住复合命令与变体写法，异常时 fail-open 让位给 deny 兜底——**注意异常路 exit 0 而不是 exit 1**：hooks 里 exit 1 也是"非阻塞错误、动作放行"，把 fail-open 写成 exit 1 等于"放行"成了偶然行为而非决策。deny 路的拦截属运行时出口（本机 claude CLI 不可用，未实跑）：两条 deny 规则命中即静态拒绝——形态描述，以实际运行为准。

工件三（`platform/claude-config/migration-ledger.md`，搬迁台账全文——组织平台仓维护，每搬一条登一条）：

```markdown
# 绝禁项搬迁台账（migration ledger）

<!-- 为什么有这份文件：审计问"这条红线是怎么保证的"，"写在 CLAUDE.md 里"不是回答——
     指令是模型遵从，长会话、歧义场景、任务文件里的注入都可能让它失守。
     台账逐条记录每条禁令的定性、去处、证据位置；台账与配置同一提交更新，两边不许漂移。
     新增禁令先过搬迁判据，不判直接写的一律打回。 -->

## 搬迁判据（先定性再定去处）

1. 违反即事故（覆盖远端历史 / 数据外发 / 动生产）——去处：deny 规则 + PreToolUse hook；组织级同款进 managed settings
2. 质量级（写了不好但不是事故）——去处：留在 CLAUDE.md 当软约束；不进 deny（deny 只用于绝对红线）
3. 要全组织所有仓无条件生效、成员本地改不掉——去处：同款配置由 IT 下发为 managed settings

## 条目登记

### 条目一：禁止 git push --force

- **定性**：违反即事故——force push 覆盖远端历史，落搬迁判据第 1 类
- **搬迁前位置**：根 CLAUDE.md 原有条目「任何情况下都不许 git push --force，保护远端历史」（已删除，不保留软提醒副本）
- **为什么必须搬**：指令是模型遵从而护栏必须是确定性执行；它平时 100% 有效反而让人误以为配了护栏（最隐蔽）；审计问"怎么保证的"时答不出机制名
- **去处（法律层）**：.claude/settings.json 的 permissions.deny 两条——Bash(git push --force:*) 与 Bash(git push -f:*)，deny 优先于 allow 且无法被 allow 豁免
- **去处（执法层）**：.claude/hooks/block_force_push.py 经同文件 hooks 段注册 PreToolUse——token 级扫描兜住 deny 前缀匹配的空隙（全局选项插中间 / 复合命令 / +branch 强推写法）
- **组织兜底**：同两段配置由 IT 经 MDM/配置管理下发为 managed settings，成员本地覆盖不掉（下发路径以 code.claude.com settings 文档核对）
- **CLAUDE.md 留什么**：整行删除——机制层已确定性拦截，再留一行等于双重维护加每会话白付 token
- **证据位置**：拦截时 hook 的 stderr 即红线理由原文，会话转录可回放；验证方法见下节

## 验证方法（条目登记时同步登记，跑不出证据的条目按"未生效"登记）

1. 脚本路（每台开发机必跑）：echo 输入样例管道喂 .claude/hooks/block_force_push.py，核对退出码与 stderr——样例与预期输出见教程 12 篇场景二预期表现表
2. deny 路：/permissions 面板核对 deny 清单含两条 push 规则；命中 deny 的请求被静态拒绝
3. 组织层路（首次下发与每次改版各跑一遍）：抽查成员机器，managed settings 里本条目呈锁定态、本地 settings 无同键覆盖

<!-- 判定纪律：脚本路是基准证据（机械可复现）；deny 路证明静态层在场；
     组织层路证明成员改不掉。三路证据齐才许把条目标成"已落地"；
     只跑过脚本路就标"已落地"是本台账最常查出的假达标。 -->
```

**怎么用**：① 三工件按注释路径落盘，退出 hooks 所在会话重开（hooks 配置会话启动时加载）；② 台账里登记后续禁令（直连生产库/删表）照条目一的格式补登记；③ 组织级下发：同两段配置由 IT 经 MDM/配置管理下发为 managed settings（下发路径以 code.claude.com settings 文档核对），成员本地覆盖不掉。

#### 场景三：monorepo 研发组织——规范分发布局（子目录 CLAUDE.md + 路径作用域 rule）

**组织现场**：五个团队共用一个 monorepo，根 CLAUDE.md 涨到 800 行试图包揽所有团队规范：计费域的金额纪律、仓储域的拣货规则、迁移目录的追加约束全在里面。仓储团队的每次会话也在为计费规范付费；反过来，只改计费的会话还要背着迁移约束。

**痛点**：§1 定价问题的组织级放大——根文件每行无论相关与否都计费，800 行里与当前任务相关的不到一成；§3.1 说的"共享 CLAUDE.md 会像无主配置文件一样疯长"正在发生，没人敢删别人团队的规范。

**落点**：§3.1 monorepo 玩法两件——各团队目录放子目录 CLAUDE.md（只在相关目录工作时加载）+ `claudeMdExcludes` 排除自己永远不碰的团队；§3.2 一件——跨团队的目录级约束（migrations 只许追加）用 rule + `paths:` 作用域，不进任何 CLAUDE.md。

**设计要点**：

- 根文件瘦身后只装"五团队共享的事实"：构建入口、目录地图、跨团队约定——并立运营纪律（≤200 行 + owner + review）
- 子目录文件只装"在该目录干活才需要"的规范，全局共识不复制进来（复制即双重维护）
- 个人不碰哪些团队因人而异——claudeMdExcludes 放项目内个人层 `settings.local.json` 并进 .gitignore，不放团队层强加给全队
- 匹配模式的 glob 语义以 code.claude.com settings 文档核对（本篇口径：机制语义随版本演进，重大决策前复核）

工件 a（瘦身后的根 `CLAUDE.md` 全文）：

```markdown
# monorepo 协作导览（根 CLAUDE.md）

<!-- 根文件只装"五个团队共享的事实"：构建与测试入口、目录地图、跨团队约定。
     各团队自己的规范放各自子目录 CLAUDE.md——只有真的在该目录里干活才被加载，
     不相关团队的规范不再占用每一次会话的上下文（成本定价：根文件每行无论相关与否都计费）。
     运营纪律：本文件 ≤200 行、指定 owner（平台组）、变更走 PR review——
     共享的 CLAUDE.md 没有这三条就会像所有无主配置文件一样疯长。 -->

## 构建与测试

- 单服务构建：`./gradlew :services/<服务名>:build`
- 全量回归：`make ci`（约 12 分钟，提交前必跑）
- 数据库变更一律走 `db/migrations/` 新增迁移文件（只许追加的约束由 .claude/rules/ 作用域规则承载）

## 目录地图

- `services/billing/` 计费域——规范见该目录下 CLAUDE.md
- `services/warehouse/` 仓储域——规范见该目录下 CLAUDE.md
- `services/legacy-billing/` 旧计费（只读维护，任何人日常不碰）
- `db/migrations/` 数据库迁移（只追加）
- `platform/` 平台工程组管辖（含 .claude/ 配置与本文件）

## 跨团队约定

- 服务间只走 HTTP 契约，禁止直连对方库表
- 本文件只写全组织共识；团队规范写进各自子目录 CLAUDE.md，不要回灌这里
```

工件 b（`services/billing/CLAUDE.md` 全文——子目录规范的密度样例）：

```markdown
# billing 团队规范（services/billing/CLAUDE.md）

<!-- 本文件只在 Claude 触碰 services/billing/ 下的文件时才被加载（按需）；
     长会话压缩后即失，再次触碰该目录会重新载入——所以这里只放
     "在 billing 目录里干活才需要"的规范，全局共识回根 CLAUDE.md，不要复制进来。 -->

## 计费域约定

- 金额计算一律整数分，禁止浮点；展示层换算集中在 MoneyFormatter
- 计费事件先落 billing_events 表再发 Kafka，顺序不可反（对账依赖落库先行）
- 本域单测命名 BillingXxxTest，跑法：`./gradlew :services/billing:test`
```

工件 c（`.claude/rules/migrations-append-only.md` 全文——跨团队约束的作用域化）：

```markdown
---
paths:
  - "db/migrations/**"
---

<!-- 为什么用 paths 作用域而不是写进根 CLAUDE.md：这条约束只管迁移目录——
     写进根文件则每次会话都计费（包括与数据库无关的会话）；
     作用域化后只有真的触碰 db/migrations/ 下的文件时才被加载，
     与迁移无关的会话零成本；长会话压缩后按作用域语义重新注入，约束不丢。 -->

迁移脚本只许追加、不许修改或删除已合入的历史文件——下游环境的对账基线依赖历史文件字节不变。
新增 schema 变更一律新建 `V<日期>__<描述>.sql`；发现历史文件"需要修正"时，
追加一条新迁移来抵消，而不是改老文件。
```

工件 d（`.claude/settings.local.json` 全文——个人排除清单，须进 .gitignore）：

```json
{
  "claudeMdExcludes": [
    "services/legacy-billing/**/CLAUDE.md",
    "services/warehouse/**/CLAUDE.md"
  ]
}
```

**怎么用**：① 四工件按路径落盘（`settings.local.json` 是项目内个人层，确认已进 .gitignore）；② 各团队照工件 b 的密度样例自建子目录文件；③ 根文件瘦身走"逐条问归谁"：全组织共享留根、单团队进子目录、只管某些路径进 rules。

**预期表现**：

- **结构性确定（实跑取证，2026-11-13）**：四文件解析全过（两个 markdown 的 frontmatter paths 列表、两份严格 JSON）；目录落位与 §3.1/§3.2 的机制语义逐条对得上。
- **模型行为**：改 `services/billing/` 下文件时 billing 规范在场、仓储规范不在场；触碰 `db/migrations/` 时追加约束在场；docs-only 会话三者全不在场——加载时机按 §2 总表机械发生；"改迁移老文件被 rule 提醒"的具体对话表现以实际运行为准。

#### 场景四：规模化采纳组织——harness 组件选型清单（填好实例）

**组织现场**：180 人研发组织推进 Claude Code 采纳六个月，各团队装备不一：有的团队 skills 铺满、有的连 CLAUDE.md 都没有；架构组被反复问"我们接下来该上 LSP 还是 MCP？hooks 什么时候配？"——答案因团队而异，但没有一份统一的裁决文件。

**痛点**：§5 的 build 顺序（CLAUDE.md 打底 → hooks 自我改进 → skills → plugins → MCP，LSP/subagents 两翼）知道的人少，跳序的代价（基础件没配好先建 MCP、好配置部落化）每季都在重演；采纳推进靠会议推动而不是靠清单驱动。

**落点**：§5 组件全景表——每个组件拿"最佳场景 + 最常见错误"两列当判定依据；§5 hooks 第三口径把"配置进化"写成阶段 2 的达标项；现状三态（已达标/挂账/合理留白）与 §4.5 三分类同构。

**设计要点**：

- 清单按 build 顺序排阶段，每阶段三栏：装什么 / 判定标准（怎么算装好）/ 现状
- 判定标准全部可核验（行数上限、搜不到"Never"式条目、新人第一天装插件可用），不许写"覆盖良好"这类无法核对的措辞
- 挂账项必须带触发条件——"阶段 2 的 hooks 达标后，把 hooks+skills 打成首个插件"
- 季度复审：掉出判据的项降级登记——清单是活文件不是一次性报告

工件全文（`platform/claude-rollout/harness-adoption-checklist.md`，填好实例）：

```markdown
# harness 组件选型清单（按官方 build 顺序逐阶段装配）

<!-- 用法：每阶段的"判定标准"全部满足才进下一阶段——官方 build 顺序是依赖链不是并列菜单：
     CLAUDE.md 打底（没有共识载体，hooks 不知道该自动化什么）→ hooks 让配置自我改进
     → skills 按需供专业（流程从常驻文件搬出来）→ plugins 分发（验证过的配置才打包）
     → MCP 连外部（基础件齐了才接外面）；LSP 与 subagents 是两翼，按代码库形态加装。
     复审节奏：每季度对"现状"列重盘一次，掉出判据的项降级登记并写触发条件。 -->

## 组织快照（填好实例）

<!-- 快照先行：阶段判定都要对着组织形态读——同一个判据在 monorepo 与多仓、
     在 20 人与 2000 人组织里的达标样态不同，没有快照的清单是空表。 -->

- 规模：180 人研发、四个团队、单 monorepo；Claude Code 采纳第 6 个月
- 一句话现状：CLAUDE.md 与 skills 已铺开，hooks 与组织分发未起步

## 阶段 1：CLAUDE.md 打底

- 装什么：根 CLAUDE.md（全组织共识）+ 各子目录 CLAUDE.md（团队规范）
- 判定标准（全满足才算装好）：
  1. 根文件不超过 200 行、有指定 owner、变更走 PR review
  2. 内容只装事实与共识（构建命令 / 目录地图 / 规范），零 30 行以上流程
  3. 各团队规范在各自子目录文件里，根文件搜不到团队私货
- 本组织现状：已达标（2026-11 盘点：根文件 168 行，owner=平台组）

## 阶段 2：hooks 让配置自我改进

- 装什么：防错类（PreToolUse 红线拦截）+ 进化类（Stop 反思提议 CLAUDE.md 更新）
- 判定标准：
  1. 每条"绝禁项"都有 deny 或 hook 承载，CLAUDE.md 里搜不到"Never"式条目
  2. 靠人记得的确定性动作（提交前校验、格式化）全部 hook 化
  3. Stop 反思 hook 在跑，提案文件每周有人 review
- 本组织现状：未达标（挂账——触发条件：第一批绝禁项清单从合规组拿到后启动）

## 阶段 3：skills 按需供专业

- 装什么：跨会话复用的流程与专长（发布检查单、评审流程、内部平台操作手册）
- 判定标准：
  1. CLAUDE.md 与 wiki 里的 30 行以上流程全部迁成 skill（调用才加载）
  2. 每个 skill 的 description 写的是"何时触发我"而不是内容摘要
  3. 新流程先问"这是流程吗"再选去处，半年内不再新增流程类 CLAUDE.md 条目
- 本组织现状：已达标（14 个 skill，季度复审通过）

<!-- 阶段 3 最常见的翻车（官方组件表"最常见错误"列）：把可复用专业经验塞回
     CLAUDE.md——判定标准第 3 条就是防回灌的。 -->

## 阶段 4：plugins 分发（治部落化）

<!-- 治的病官方有名字：好配置部落化（good setups can stay tribal）——
     能力只活在个别高手的机器上，人走了配置就没了；
     判定标准第 2 条对应官方案例的验收口径：新人入职第一天装插件即拥有老手全套。 -->

- 装什么：把验证过的 skills + hooks + MCP 配置打包成插件，经组织 marketplace 分发
- 判定标准：
  1. 好配置不再只活在个人机器上：每个团队的有效配置至少有一份插件化副本
  2. 新人入职第一天装插件即拥有老手全套上下文，不再手把手传配置
  3. 插件更新走 marketplace 统一推送，无"各自手工同步"的私仓
- 本组织现状：未达标（挂账——触发条件：阶段 2 的 hooks 达标后，把 hooks+skills 打成首个插件）

## 阶段 5：MCP 连外部

- 装什么：内部工具与数据源的 MCP 连接（工单系统、内部检索、发布平台）
- 判定标准：
  1. 前四个阶段达标后才新增连接（官方点名的常见错误：基础件没配好先建 MCP）
  2. 凭据只进 local scope，不进项目共享层
  3. 每条连接有"这个能力为什么值得一条连接"的登记理由
- 本组织现状：未达标（挂账——触发条件：阶段 4 首个插件分发后启动）

<!-- 为什么 MCP 排最后：官方点名的常见错误——基础件还没配好就先建 MCP 连接；
     连接是给已就绪的配置体系接外部能力，不是配置体系的起点。 -->

## 两翼：LSP 与 subagents（按代码库形态加装）

<!-- 两翼不在 build 主链上：按代码库形态决定装不装——强类型大库装 LSP，
     探索编辑分离需求明显才动 subagents；文档仓硬上 LSP 和代码仓不给测试命令一样荒谬。 -->

- LSP：强类型大库必装——符号级导航把"grep 常见名命中成千上万处"变成"只返回同一符号的引用"，
  过滤发生在 Claude 读任何东西之前；注意它不是开箱自动的，要装 code intelligence 插件与语言服务器
  （本组织现状：Java 团队已装、前端团队挂账）
- subagents：探索与编辑分离、并行旁路任务用（本组织现状：按需会话内派发，暂不沉淀 agent 文件——合理留白）
```

**怎么用**：① 拷贝清单，把"组织快照"与"现状"列换成自己组织的盘点结果（盘点方法就是场景一 skill 的第一步）；② 每季度复审一次现状列；③ 任何"该不该上 X 组件"的争论先对清单阶段——上游阶段没达标就先补上游。

**预期表现**：

- **结构性确定**：五阶段顺序与 §5 build 顺序逐条对应；每阶段判定标准均可机械核对；现状三态与 §4.5 三分类同构。
- **模型行为**（清单本身无模型依赖，此档描述"用 Claude 协助盘点"时的表现）：让 Claude 按场景一 skill 跑完审计，把报告结论誊进现状列并补触发条件——形态描述，以实际运行为准。

#### 场景五：成长期产品团队——stop hook 让配置自我改进

**组织现场**：12 人产品团队，CLAUDE.md 停在一年前立项时的样子。成员每周在会话里重复同样的纠正（"对账逻辑先落库再发消息"），纠正只在当次会话有效——下一个会话、下一个成员照样踩。规则库只防错不进化，§5 说的"让配置自己长"的回路不存在。

**痛点**：教训的保质期 = 会话的保质期：口头纠正会话一关就蒸发，写进 CLAUDE.md 又要专门评审、没人推动，结果就是都不写。§5 官方给的第三种口径——stop hook 趁上下文还热反思会话、提议 CLAUDE.md 更新——正是治这个的，但团队不知道 hooks 还能这么用。

**落点**：§5 hooks 第三口径（stop hook 反思提议更新）+ §3.1 运营纪律的回路闭环（提议不直改——共享规则变更像 code 一样过 review）；Stop 事件语义与防死循环用夹内已实证形态（exit 2 打回、`stop_hook_active` 放行、官方连续 8 次打回上限）。

**设计要点**：

- 只拦"够长的会话"：转录低于阈值直接放行——一问一答没有可沉淀的纠偏密度，每次收尾都反思是骚扰
- 提案不直改：反思指令要求候选条目落 `.claude/proposals/` 提案文件，人工 review 后才进 CLAUDE.md——沉淀判据与改共享文件是两步（对齐 01 篇 §3 指令分流）
- 三重防死循环：反思指令自带停止条件（"没有教训就正常收尾"）+ `stop_hook_active` 为 true 直接放行 + 官方连续 8 次打回上限兜底
- 录用判据直接写进脚本（同一错误犯第二次/同类纠正重复手打）——判据与 01 篇 §3 的"when to add"同源

工件一（`.claude/settings.json` 的 hooks 段——Stop 事件不需要 matcher 字段）：

```json
{
  "hooks": {
    "Stop": [
      { "hooks": [ { "type": "command", "timeout": 10, "command": "python3 .claude/hooks/session_reflection.py" } ] }
    ]
  }
}
```

工件二（`.claude/hooks/session_reflection.py` 全文）：

```python
#!/usr/bin/env python3
# .claude/hooks/session_reflection.py —— Stop hook：会话收尾时反思、提议 CLAUDE.md 更新
# hooks 的第三种口径（教程 12 篇 §5）：不止防错，更要"让配置自己长"——
# 趁上下文还热反思本次会话，把反复出现的纠正沉淀为候选条目，交人工 review 后进 CLAUDE.md。
# 不直接改 CLAUDE.md：共享规则文件的变更要像代码一样过 review（12 篇 §3.1 纪律）。
import json
import sys

MIN_TRANSCRIPT_LINES = 20  # 短会话（一问一答）没有反思价值；阈值按团队会话长度调，环境变量可改


def main() -> int:
    # 设计底线：本 hook 是"增益件"不是"门禁件"——任何自身故障（解析失败、
    # 转录缺失）一律放行收工，绝不因为反思机制挂了而拦住用户下班。
    try:
        data = json.load(sys.stdin)
    except json.JSONDecodeError:
        return 0  # 输入不可解析：放行收工——反思是增益不是门禁，自身故障绝不拦收工

    if data.get("stop_hook_active"):
        return 0  # 已被本 hook 打回过一轮（官方输入字段）：反思机会给过了，放行收工

    transcript = data.get("transcript_path", "")
    lines = 0
    try:
        with open(transcript, encoding="utf-8") as f:
            lines = sum(1 for _ in f)
    except OSError:
        return 0  # 读不到转录同样放行——宁漏一反思，不卡一次收工

    if lines < MIN_TRANSCRIPT_LINES:
        return 0  # 短会话：没有可沉淀的纠偏密度，直接收工

    # 达到反思密度：exit 2 打回继续，stderr 即给 Claude 的反思指令——
    # 指令必须能行动：产出落在哪、什么算合格、为什么不许它经手直接改。
    # 反思指令自带停止条件（"没有教训就正常收尾"），配合 stop_hook_active
    # 检查与官方连续 8 次打回上限，三重防死循环。
    print(
        "收尾前先做一次配置反思：回顾本次会话里你被纠正过、或同类操作反复解释过的地方。"
        "若存在符合『同一错误犯第二次 / 同类纠正重复手打』的教训，"
        "把候选规则条目（为什么 + 判据 + 边界三栏缺一不写）追加到 .claude/proposals/ 提案文件；"
        "共享规则变更像代码一样过评审，你不许直接改 CLAUDE.md。"
        "没有可沉淀的教训就正常收尾，不要再产出文件。",
        file=sys.stderr,
    )
    return 2


if __name__ == "__main__":
    sys.exit(main())
```

**预期表现（脚本路实跑取证，2026-11-13）**——`echo '<样例>' | python3 .claude/hooks/session_reflection.py`：

| 输入样例 | stdout | stderr | 退出码 |
|---|---|---|---|
| `stop_hook_active:false`，`transcript_path` 指向 40 行转录（够长） | 无 | `收尾前先做一次配置反思：回顾本次会话里你被纠正过、或同类操作反复解释过的地方。若存在符合『同一错误犯第二次 / 同类纠正重复手打』的教训，把候选规则条目（为什么 + 判据 + 边界三栏缺一不写）追加到 .claude/proposals/ 提案文件；共享规则变更像代码一样过评审，你不许直接改 CLAUDE.md。没有可沉淀的教训就正常收尾，不要再产出文件。` | **2** |
| 同上，`stop_hook_active:true`（已被打回过一轮） | 无 | 无 | 0 |
| `transcript_path` 指向 1 行转录（短会话） | 无 | 无 | 0 |
| `transcript_path` 指向不存在的文件 | 无 | 无 | 0 |
| 输入 `not-json`（异常输入） | 无 | 无 | 0 |

打回后的模型行为属运行时出口（本机 claude CLI 不可用，未实跑）：Claude 收到反思指令后回顾会话、把合格教训写成提案文件、无教训则正常收尾；提案文件里条目是否按"为什么+判据+边界"三栏成形、是否只沉淀真反复的纠正——形态描述，以实际运行为准。

**怎么用**：① 两工件落盘并 `mkdir -p .claude/proposals`，退出会话重开加载 hooks；② 团队定一个每周提案 review 时段（15 分钟够了），通过即合入 CLAUDE.md 并在提案文件标注去向；③ 阈值 20 行按团队会话长度调。

> **自查一问**：把你的组织对号入座到速查表最像的一行——那一行的落点机制里，"裁决标准现在住在哪"？**答**：住在某个人脑子里 = 场景一要治的病（固化成 skill 才可复现）；住在没人 review 的共享文件里 = §3.1 要治的病（owner + review 纪律）；从没被裁决过 = §4.5 要治的病（先跑一遍审计再谈建设）。

## 8. 适用场景与不适用场景

**适用**：
- 你在给团队/仓库设计 Claude Code 配置体系，需要决定"这条指令放哪"——§2 总表 + §4 路由表直接查；
- 你在评估"为什么 Claude 不遵守某条规则"——先查它是否被放在了会被压缩丢弃或权威度不足的机制里，再怀疑模型；
- 你在规划 harness 演进（该上 LSP 吗？该做插件吗？）——§5 组件表按"最佳场景 + 常见错误"两列对照；
- 你需要向团队解释 CLAUDE.md 与 hooks 的边界（"每次都要"为什么必须 hook）——§4 表格逐条对应官方论述。

**不适用**：
- 想学某一机制的具体配置写法——去 01/03/10/13 篇，本篇只有语义没有教程；
- 想了解 auto mode 的权限语义与分类器细节——02 篇 §6 与其引用的官方文章；
- 把本篇总表当成永久不变的规格——机制语义随版本演进（mods 就是 2026-10 才出现的），重大使用决策前以 code.claude.com 文档复核。

## 9. 总结

- 每条指令有三属性：**加载时机、压缩命运、权威度**；七个机制就是七种属性组合的"货架"；
- 核心对照：CLAUDE.md 高成本常驻（压缩存活）、rules 管路径作用域约束、skills 装流程（调用才展开）、subagents 给隔离（只要结论）、hooks 做确定性（绕过压缩）、output styles 换人设（最高权威、覆盖默认系统提示）、追加系统提示做加法（递减收益）；
- 五症状路由口诀：**"每次都要"→hook，"绝不允许"→hook+权限，"一套流程"→skill，"只管一片"→scoped rule，"只管我自己"→用户级**；
- harness 七组件里最易漏的是 **LSP**（强类型大库最高价值投资之一）与 **plugins**（治"好配置部落化"）；hooks 的第三种口径是**让配置自我改进**（stop hook 提议 CLAUDE.md 更新）；
- mods 是 hooks 之后的能力补全（改写事件/自定义 UI/替换内置功能），但无沙箱，hooks 够用就不必上。

### 合上书自测

1. 七机制中，哪两个压缩后"即失"、哪三类压缩后"重新注入"、哪两类"根本不参与压缩"？（对照 §2 表作答）
2. "每次编辑后自动跑 prettier"为什么不能写在 CLAUDE.md？"绝对禁止 force push"为什么写在 CLAUDE.md 里不算护栏？
3. skill 与 subagent 的官方分界判据是什么？用你自己的一个真实任务各走一遍，判断该用哪个。
4. LSP 解决的是什么问题？"过滤发生在 Claude 读任何东西之前"是什么意思？
5. 一家团队的好配置只活在一位高手的机器上，官方给这个病起的什么名字？药方是哪个组件？
6. 自定义 output style 后 Claude 不再主动跑测试了，两个修法是什么？

下一步：13 篇把 §4 路由表里"一套流程→skill"的那条路走深——Skills 的完整构建指南（结构规范、description 写法、五种模式、测试与排障）。
