# 教程 25-Agent工程工具实战：Agent 工程工具实战 — 19-Academy 官方课程学习路径

> **定位**：新增批次的收官篇。前面 12-18 篇是"文章的萃取"——官方工程实践按主题重组；本篇给**课程的课表**——Claude Academy（academy.claude.com）把同样的知识组织成了带课时、带 quiz、带结业徽章的**系列课程**，适合"想按官方教学顺序完整过一遍"的读者。本篇给三样东西：核心课程的总览表（课时/学完能做什么）、按读者目标分线的修读路径、以及**每门课与本夹 12-18 篇的映射**——课与篇互相锚定，课给动手顺序、篇给深度与决策框架。
>
> **口径**：课程信息（课时/lesson 数/学习目标）忠实知识库收录的 Academy 课程页原文；课程内容随官方更新演进，以 academy.claude.com 当前版本为准。
> **读者前置**：无——本篇是路径图，也是全夹的另一个入口（按官方课程体系进来找篇章）。

## 1. Academy 是什么：官方的免费课程体系

Claude Academy 是 Anthropic 的官方免费学习平台（部分课程需登录保存进度），课程形态为 **lesson 制**——每课一个知识点、附 quiz 与结业徽章（badge）。与官方博客文章的分工：**文章给"为什么与怎么做"的论述，课程给"按什么顺序动手"的训练**。本夹 12-18 篇萃取自文章侧，本篇把课程侧接进来。

与 Claude Code 直接相关的核心课一览（课时数据忠实课程页）：

| 课程 | 课时 | 学完你能做什么（忠实课程页学习目标） | 本夹对应 |
|------|------|--------------------------------------|---------|
| **Claude Code 101** | 12 lessons / 1.5 hr / quiz+badge | 解释 agent 与聊天式 AI 工具的差别；理解 agentic loop、上下文窗口、工具与权限如何协同；在终端/VS Code/JetBrains/Desktop/Web 五端安装；用 manual/auto-accept/Plan Mode 写有效 prompt；掌握 **Explore → Plan → Code → Commit** 工作流；用 /compact /clear /context 管理上下文；建 CLAUDE.md 持久项目记忆；建子代理；接 MCP；写 hooks | 00/01/02/03/08/09 篇的全景对应 |
| **Claude Code in action** | 9 lessons / 1 hr / quiz+badge | **Steer**：plan mode 圈定范围、定向 compaction 让摘要留住重点、rewind 菜单纠偏、人工驾驶与自主 goal-loop 的选择；**Configure**：写精简且真被遵守的 CLAUDE.md、把重复流程打包成 skills、按任务选权限模式、用 hooks 强制不可协商规则；**Automate**：把 prompt 排成基础设施上的定时 routines、进 headless、接 GitHub action 与托管 code review；**Verify**：按监督比例验证无人值守运行、hooks 用真实测试结果做轮次门禁、把可信配置打包成 plugin 给全团队装 | 01/02/03/04/05/12 篇 + 17 篇（code review） |
| **Introduction to agent skills** | 6 lessons / 1 hr | 讲清 skills 是什么、放哪、怎么匹配请求；从零建合法 frontmatter 的 skill 并验证加载；写有效 description 与 allowed-tools 预授权；用渐进披露/参考文件/可执行脚本组织大 skill；**在 skills/CLAUDE.md/subagents/hooks/MCP 之间做选择**；经仓库/插件/企业托管分发；用 skills validator 与 `claude --debug` 排障 | 12 篇 §4 + 13 篇全篇 |
| **Introduction to subagents** | 4 lessons / 45 min | 讲清子代理机制（独立上下文窗口、输入怎么进、摘要怎么回）；让 Claude 帮你写自定义子代理（code review、文档生成等）；**设计可靠子代理：结构化输出格式、障碍上报、受限工具面**；判断何时用子代理、识别常见反模式 | 10 篇 + 12 篇 §3.4 |
| **Introduction to MCP** | （入门课） | MCP 基础：服务器概念、配置、连接 | 03 篇 §1 |
| **MCP: advanced topics** | （进阶课） | MCP 深水区（认证、部署、调试等） | 03 篇 + [教程 12-Agent安全深度]（MCP 安全纵深） |
| **AI-native SDLC playbook**（课程版） | （主题课） | AI 原生软件开发生命周期全景 | 11 篇 vibe coding + 16 篇 |

两条辅助线：**产品通识课**（claude-101、claude-platform-101、introduction-to-claude-cowork、introduction-to-claude-tag——不写代码的使用者入口，对应 18 篇行业矩阵的其他格）与 **API 开发课**（tool-use-with-the-messages-api、building-with-the-claude-api——构建者路线，与本仓 26/27 夹的 Java 框架教程互为参照，不在本夹展开）。另有 **ai-fluency 系列**（面向学生/教师/企业等的 AI 素养课，18 篇行业线可作培训素材）。

> **来源**：Claude Academy 课程页（知识库 `02_knowledge_corpus/academy/courses/` 下 `claude-code-101.md`、`claude-code-in-action.md`、`introduction-to-agent-skills.md`、`introduction-to-subagents.md` 等；在线版 academy.claude.com/courses/）。

> **自查一问**：你现在的水平落在哪张课表行？如果 101 的十项学习目标你已经全都能做到，你的入口就是 in-action。

## 2. 两条修读路径：按目标选线

课程间的依赖关系与两条推荐路径一张图：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    C101["Claude Code 101<br/>12L·1.5h·入门主干"] --> IA["Claude Code in action<br/>9L·1h·长会话与自动化"]
    C101 --> SK["agent skills<br/>6L·1h"]
    C101 --> SA["subagents<br/>4L·45min"]
    IA --> MCP["MCP 入门 → 进阶<br/>外部系统接入"]
    SK --> SDLC["AI-native SDLC playbook<br/>全景方法论"]
    SA --> SDLC
    MCP --> SDLC
    C101 -.已会用?.-> IA
```

**日常使用者线**（目标：把 Claude Code 用成日常主力）：101 → in-action →（按需）skills / subagents。101 建心智模型与日常节奏；in-action 解决"从单次 prompt 到长时少监督会话"的跨越——它的四模块（steer/configure/automate/verify）恰好是本夹 01/02/03/05 四篇的课程化版本。

**工程化线**（目标：团队级落地与自动化）：使用者线基础上 + MCP 两门 → SDLC playbook。MCP 是接外部系统的门槛课；SDLC playbook 把全部能力拼成开发全流程（对应本夹 11 篇 + 16 篇）。

**对照建议**：课程学完一节，回本夹对应篇读深水区——课给"怎么做的顺序"，篇给"为什么这样、边界在哪、坑在哪"。

## 3. 重点课程精讲：101 的四段与 in-action 的四模块

### 3.1 Claude Code 101：四段 12 lessons

- **What is Claude Code?（2L）**：先立心智模型再写 prompt——agent 与聊天助手的分界、**agentic loop（收集上下文 → 行动 → 验证结果）**、治理每一步的工具与权限。学完"剩下所有课都能 click"（课程原话）；
- **Your first prompt（2L）**：五端安装（终端/VS Code/JetBrains/Desktop/Web）+ 第一个 prompt——重点在 **approval mode、auto-accept、Plan Mode 如何改变 Claude 的响应方式**，按任务选监督级别；
- **Daily workflows（3L）**：本课的精华段——**Explore → Plan → Code → Commit 四拍节奏**（官方日常主工作流）；上下文管理命令保持长会话快速专注；**提交前用"自己的眼睛 + 新鲜上下文的评审者"复查改动**——注意最后这条就是 17 篇六层评审第①层的个人版；
- **Customizing Claude Code（5L）**：CLAUDE.md → 子代理 → skills → MCP → hooks，五件定制全走一遍——课程的原话目标："最终你拥有的不是一份通用安装，而是按你实际工作方式调校的配置。"

前置要求（课程页原文）：会用编辑器与命令行、有 Claude 账号或 API key；**不假设任何 AI 工具使用经验**。面向人群：新入行开发者、没用过 coding agent 的资深工程师、以及"试过 coding assistant 觉得不行"的人——课程明说要展示"与 agent 协作而不是对着它工作"的差别。

### 3.2 Claude Code in action：四模块 9 lessons

这门课的定位一句话（课程页原话）：**"Run long, hands-off Claude Code sessions you can trust"（跑得起长、可托付的少监督会话）**——面向"已会用单次 prompt、想进入更长更自主会话"的开发者。四个模块不是并列关系，而是**自治程度递增的阶梯**——每上一级，验证义务同步加重：

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}"}}%%
sequenceDiagram
    participant Dev as 开发者（学习者）
    participant CC as Claude Code 会话

    Note over Dev,CC: 模块① Steer 驾驶——自治低 · 人工在环
    Dev->>CC: plan mode 圈定范围 · 定向 compaction 保重点 · rewind 纠偏<br/>人工驾驶 vs goal-and-loop 自主运行的判据
    Note over Dev,CC: 模块② Configure 配置——把判断写进配置
    Dev->>CC: 精简且真被遵守的 CLAUDE.md · 流程打包成 skills ·<br/>按任务选权限模式 · hooks 管 non-negotiable
    Note over Dev,CC: 模块③ Automate 自动化——人不在场也要按管道走
    Dev->>CC: prompt 排成定时 routines · job 要自己的管道降级 headless ·<br/>接入 PR（托管 code review + GitHub action）
    Note over Dev,CC: 模块④ Verify 验证——自治阶梯的收口闸
    Dev->>CC: 按监督比例验证无人值守的运行（监督越少 · 验证越重）<br/>hooks 用真实测试结果做轮次门禁 · 验证过的配置打包 plugin 全团队装
```

四模块：

- **Steer（驾驶）**：plan mode 圈定工作范围；**定向 compaction**（让摘要保留你指定的重点——01 篇 §4 的课程版）；**rewind 菜单纠偏**（回退到会话早前状态换条路走——08 篇回退能力的官方课）；人工驾驶 vs **自主 goal-and-loop 运行**的选择判据；
- **Configure（配置）**：写"精简且真被遵守"的 CLAUDE.md；重复流程打包成 skills；按任务选权限模式；**hooks 强制不可协商的规则**——注意课程用的限定词：hooks 管的是 non-negotiable（02 篇权限模型 + 03 篇 hooks 的课程浓缩）；
- **Automate（自动化）**：把 prompt 排成 Anthropic 基础设施上的**定时 routines**（新特性，本夹此前未展开）；job 需要自己的管道时降级到 headless（05 篇）；接入 PR——托管 code review + GitHub action（17 篇六层评审的接入点）；
- **Verify（验证）**：**"按你监督的比例验证无人值守的运行"**（监督越少、验证越重——这句是全课的风险分配总纲）；hooks 用**真实测试结果做轮次门禁**（gate turns on real test results）；把验证过的配置打包成 plugin 全团队安装（12 篇 §5 plugins + 17 篇防部落化）。

### 3.3 两门机制课与 subagents 课的独有内容

skills 课的独有增量：**skills validator 与 `claude --debug` 排障工具**（13 篇 §7 的排障表之外的工具化手段）与**触发/加载/优先级冲突/运行时四类问题的诊断路径**。subagents 课的独有增量是**可靠性三件套**：结构化输出格式（让摘要可解析）、障碍上报（卡住时明确报告而不是硬编）、受限工具面——09 篇讲了怎么开子代理，这门课讲怎么让子代理**可靠**。

> **来源**：同 §1（四段/模块结构与引文忠实课程页）。

> **自查一问**："按监督比例验证"——如果你明晚要跑一个过夜自主任务，按这条原则你的验证配置该比平时重还是轻？

## 4. 课程与本夹篇章的总映射表

双向查找用（从课找篇、从篇找课）：

| Academy 课程模块 | 本夹篇章 | 分工 |
|----------------|---------|------|
| 101·Daily workflows（Explore→Plan→Code→Commit） | 05 实战剧本 / 10 vibe coding 五拍循环 | 课给四拍节奏；篇给五剧本模板与场景化变体 |
| 101 / in-action·CLAUDE.md | 01 上下文工程与CLAUDE规则 | 课给写法；篇给三层体系、压缩行为与配比心得 |
| 101·permissions / in-action·权限模式 | 02 权限模型与settings分层 | 课给选择；篇给分层优先级、auto mode 深水（§2.5） |
| 101·hooks / in-action·hooks 门禁 | 03 MCP与hooks高阶自动化 | 课给强制规则；篇给事件全家桶与高频坑 |
| in-action·headless / routines | 04 headless工程化与多端协同 | 课给入口；篇给多会话并行与成本控制 |
| in-action·rewind / steer | 08 指尖操作与诊断面板 | 课给纠偏操作；篇给键位全集与仪表盘读法 |
| skills 课全篇 | 12 §4 决策位 + 12 构建指南 | 课给动手顺序与排障工具；篇给规格、九分类与编排模式 |
| subagents 课 | 09 多Agent与AgentTeams + 12 §3.4 | 课给可靠性三件套；篇给五层形态与反模式 |
| MCP 两门课 | 03 §1 + [教程 12-Agent安全深度] | 课给配置；篇给三 scope 管理与安全纵深 |
| SDLC playbook 课 | 10 vibe coding + 15 迁移 + 16 内部实践 | 课给流程框架；篇给场景打法与机构案例 |

用法建议：**初学按课走（顺序感），深水按篇查（决策感）**；两边都过一遍后，00 篇 §6.5 的知识地图就是你的总索引。

## 5. 适用场景与不适用场景

**适用**：偏好体系化课程、要按官方教学顺序完整学一遍（本篇给路径）；已读过本夹部分篇章、想检验覆盖面（§4 映射表反向查）；带新人/团队培训排课表（两条线直接引用）；找课程的排障工具线索（validator、`claude --debug`）。

**不适用**：想直接深入某一主题（直接去对应篇，本篇只是路径图）；期待课程内容转述（本篇只给结构与映射，lesson 内容请上 Academy 原站或读知识库收录的课程页）；API 开发方向（tool-use/messages-api 两门课属构建者路线，Java 侧请看本仓 26/27 夹）。

## 6. 总结

- Academy 课程 = 官方知识的**训练态**（lesson 制 + quiz + 徽章），文章 = **论述态**；本夹 12-18 篇接的是论述态，本篇接训练态；
- 两条路径：**日常使用者线**（101 → in-action → skills/subagents）与**工程化线**（+ MCP 两门 → SDLC playbook）；
- 101 的精华是 **Explore → Plan → Code → Commit** 四拍节奏与"自己的眼睛 + 新鲜上下文评审者"的提交前复查；in-action 的总纲是**"按监督比例验证"**——监督越少、验证与门禁越重；
- 两门机制课的独有增量：skills validator / `claude --debug` 排障路径；子代理可靠性三件套（结构化输出/障碍上报/受限工具面）；
- §4 映射表是课程与篇章的双向索引——课给顺序，篇给深度。

### 合上书自测

1. Explore → Plan → Code → Commit 四拍各自解决什么问题？它与 11 篇五拍循环的对应关系是什么？
2. "按监督比例验证"怎么指导你配置一个过夜自主任务的 hooks 门禁？
3. 子代理可靠性三件套是什么？分别防哪种失败？
4. 课程与本夹篇章的分工一句话是什么？你会按什么顺序给新同事排课？
5. 101 面向人群的第三类（"试过 coding assistant 觉得不行"的人）为什么被单独点名？

## 收官说明（全夹 20 篇总览）

至此本夹新增批次收官：**00-11 篇为方法论章（本机实践打底 + 04 分解框架），12-19 篇为官方知识库萃取续章（官方实践口径）**。全夹现在的完整地图：总览与双端定位（00）→ 上下文（01）→ 权限（02）→ MCP/hooks（03）→ 任务分解与人机分步（04）→ headless（05）→ 剧本模板（06）→ 长任务（07）→ 安全（08）→ 指尖与仪表（09）→ 多 Agent（10）→ vibe coding 方法论收官（11）→ 指令机制与 harness 全景（12）→ Skills（13）→ 评估（14）→ 大型代码库（15）→ 迁移现代化（16）→ 内部案例（17）→ 行业案例（18）→ 课程路径（19）→ 实操三连（20 任务包/21 直播/22 时序）→ 前沿章（23-25）。两条口径的分工：**本机经验篇讲"我们踩过的坑"，官方萃取篇讲"官方怎么定义与解决"——冲突处以本仓实测定律优先，差异显式标注**。
