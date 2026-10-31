# 教程 25-Agent工程工具实战：Agent 工程工具实战 — 12-指令七机制与 harness 组件全景

> **定位**：前十章讲的是"某一机制怎么配好"（01 配 CLAUDE.md、03 配 MCP/hooks、09 开子代理），本篇回答一个更高层的问题——**"我脑子里这条指令，到底该放进七个机制中的哪一个"**。CLAUDE.md、rules、skills、subagents、hooks、output styles、追加系统提示，七种机制各自控制三件事：指令**何时加载**进上下文、**压缩后还在不在**、**权威度多大**。放对位置，指令便宜又可靠；放错位置，要么天天烧 token、要么关键时刻掉链子。本篇同时给 harness（工具外围生态）七大组件全景表——含 25 夹此前未覆盖的 **LSP**（符号级代码智能）与 **plugins**（打包分发）——以及 2026-10 新特性 **mods** 与 hooks 的能力边界。
>
> **口径**：全部内容萃取自 Anthropic 官方工程文章（来源逐节标注，URL 与本地知识库路径见各节「来源」块）；官方机制语义以官方文章发表时点为准，落地前以 code.claude.com 文档核对。
> **读者前置**：[教程 25-Agent工程工具实战/01-上下文工程与CLAUDE规则]（CLAUDE.md 怎么写）、[教程 25-Agent工程工具实战/03-MCP与hooks高阶自动化]（四件套怎么配）——本篇不重讲配置细节，只做决策路由。
> **与既有篇的分工**：01/03/09 篇 = 操作层（某一机制怎么配）；本篇 = 决策层（什么指令放哪里）+ 组件全景（还有哪些件可装）。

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

**一个补充事实**：进入 auto mode（Claude Code 2026-08 起的默认权限模式，见 02 篇 §2.5）时，settings 里**允许任意代码执行的宽泛规则会被临时搁置**（如 `Bash(python:*)`、全量 shell 白名单）——否则这些命令会绕过分类器直接执行。切回其他模式后规则自动恢复，settings 文件本身不被修改。这条对你的启示：**手动模式下的"省事型"宽泛 allow 规则，在 auto mode 下等于没配**，重要的命令该走窄规则。

> **来源**：同 §1 steering 文（总表与 auto mode 搁置规则）；Auto mode is now the default in Claude Code（2026-08-07，https://claude.com/resources/articles/auto-mode-default-in-claude-code ；知识库同目录 `auto-mode-default-in-claude-code.md`）。

> **自查一问**：对照总表，"部署清单"这种 30 行流程该进哪个机制？（答案在 §4 路由表——先自己答再看。）

## 3. 逐机制语义要点：每个货架的摆放细则

总表给的是骨架，本节补每个机制的官方细则——**都是"放这里时要注意什么"的操作语义**。

### 3.1 CLAUDE.md：两种加载形态 + 运营纪律

根 CLAUDE.md 与子目录 CLAUDE.md 的加载差异（§2 表已列）带来几条官方运营纪律：

- **200 行上限 + 指定 owner + 像 code 一样 review 它的变更**。官方 tip 原话："Keep CLAUDE.md under 200 lines, give it an owner, and review changes to it like code."——共享仓库里的 CLAUDE.md 会像所有无主配置文件一样疯长（每人都往里追加、没人删），成本随规模复利。
- **把它当"代码库导览 + 索引"写**，不是知识本体：给 Claude 一张地图，指向它按需去读的其他文件（01 篇 §4 的"上下文不是越多越好"与本条互证）。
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

细则四点：① 注册位置三处——settings.json、managed policy settings、skill/agent 的 frontmatter；② 五类型——**command / HTTP / mcp_tool**（确定性执行）与 **prompt / agent**（用模型判断而非规则决定输出）；③ 低成本的来源是"配置活在主上下文之外"——它不是给模型读的指令，是 harness 跑的代码；④ 输出语义：拦截类 hook 的 stderr 会回写主上下文（Claude 得知道为什么被拒），多数 hook 输出**不**回写（比如 PreCompact 备份了聊天记录，Claude 并不知道备份文件在哪——需要 Claude 知道的事，别只做在 hook 里）。事件全家桶选型表见 [教程 25-Agent工程工具实战/03-MCP与hooks高阶自动化 §4.6]。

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
| CLAUDE.md（根） | ✅ 重度使用 | 315 行——超官方 200 行建议，但头部是 10 行路由表（"按需检索"设计，01 篇 §4.8 已裁决为渐进披露的合规形态） |
| CLAUDE.md（子目录） / Rules | ❌ 无 `.claude/rules/` | — |
| Skills | ✅ 6 个 | curl-gen / frontend-gen / learning-scaffold / md-style / mermaid-typora / project-steering |
| Subagents | ❌ 无 `.claude/agents/` | 会话内临时子代理在用（10 篇档位一） |
| Hooks | ❌ 无 settings.json | — |
| Output styles / 追加提示 | ❌ 无 | — |

**第二步：逐项审计——先判"在用的用对没有"，再判"空缺的是不是缺口"**。

在用的三项，对照 §2 总表逐个过：CLAUDE.md 315 行"超重"——但按 §2 的"高成本换三重回报"定价逻辑，它换来的是路由表的**按需检索**（每类任务只读自己那块），且关键铁律区每行都过 01 篇 §4.5 的"为什么+判据+边界"三要素——**行数超而结构性合规，审计结论是"保留 + 持续用 /doctor 瘦身复审"，不是"砍到 200 行"**（规则要看语义密度，不看行数死刑）。6 个 skills 逐个问"是流程吗"——全是（生成 curl / 生成前端 / 学习脚手架 / 排版规范 / mermaid 校验 / 项目推进），没有一个该挪去 CLAUDE.md——**货架挂对了**。

空缺的四项，逐个过 §4 路由表——**这是审计的真正产出**：

1. **Hooks 缺口的真实信号**：本仓每篇文档交付前要跑两个校验脚本（`check-md-structure.py` + `check-mermaid-audit.py`），现在写在 PLAN.md 续做协议里——**靠模型每次自觉记得跑**。按路由表第一行，"每次都要"就该 hook 化：PreToolUse 或 Stop hook 在 git commit 时自动跑双检、不合格 exit 2 拦截。这是真缺口——历史上"忘了跑自检就提交"发生过，靠人记的确定性要求就是 hook 的领地；
2. **Rules 缺口**：本仓有明确的路径相关约束（如项目篇的铁律六只管 `docs/项目/**`、教程篇的教材元素律只管 `docs/教程/**`），现在全部住在根 CLAUDE.md 里由路由表人工分发——若迁到 `.claude/rules/` + `paths:` 作用域，**分发电由机制自动完成**（Claude 碰到项目篇文件时规则自动在场）。这是"值得做但不紧急"：路由表当前能工作，等 CLAUDE.md 再膨胀时迁移的收益才超过迁移成本——**审计结论是"挂账"而不是"立刻做"**；
3. **Subagents 缺口**：无自定义子代理文件。对照 10 篇档位模型——会话内临时派发（档位一）已覆盖当前任务形态，且派发任务同质性不高（每篇文档的任务书都不同），**沉淀 `.claude/agents/` 文件的复用收益不足**——审计结论是"现状合理"。反例：如果每周都要做"同类文档的结构审计"，那就是该沉淀成 agent 文件的信号；
4. **Output styles**：无且**不该有**——本仓需要的正是 Claude Code 默认的工程助手行为（01 篇 §3.6 讲过自定义 style 会丢默认工程指令），换人设对本仓是纯损失。**审计结论是"保持为空"**——空缺 ≠ 缺口，这是最重要的审计判断。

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

## 7. 适用场景与不适用场景

**适用**：
- 你在给团队/仓库设计 Claude Code 配置体系，需要决定"这条指令放哪"——§2 总表 + §4 路由表直接查；
- 你在评估"为什么 Claude 不遵守某条规则"——先查它是否被放在了会被压缩丢弃或权威度不足的机制里，再怀疑模型；
- 你在规划 harness 演进（该上 LSP 吗？该做插件吗？）——§5 组件表按"最佳场景 + 常见错误"两列对照；
- 你需要向团队解释 CLAUDE.md 与 hooks 的边界（"每次都要"为什么必须 hook）——§4 表格逐条对应官方论述。

**不适用**：
- 想学某一机制的具体配置写法——去 01/03/09/12 篇，本篇只有语义没有教程；
- 想了解 auto mode 的权限语义与分类器细节——02 篇 §2.5 与其引用的官方文章；
- 把本篇总表当成永久不变的规格——机制语义随版本演进（mods 就是 2026-10 才出现的），重大使用决策前以 code.claude.com 文档复核。

## 8. 总结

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
