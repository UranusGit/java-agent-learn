# 教程 25-Agent工程工具实战：Agent 工程工具实战 — 23-动态工作流与自写harness

> **定位**：前沿章开篇篇。此前 23 篇讲的 harness 都是"配置既有工具"（CLAUDE.md/skills/hooks/子代理），本篇讲 2026 年的新前沿——**让 Claude 在任务现场为自己编写并运行一个多 agent 工作流**（官方 2026-06-02 发布的 dynamic workflows），以及官方 Lab 团队从这套实践中沉淀的 **harness 设计方法论**（GAN 式 generator/evaluator 结构、"每个组件都编码着一个模型做不到的假设"的简化纪律），外加另一个投资旋钮 **effort**（让模型知道你想让它花多少算力）。读完后你该会三件事：判断一个任务"值不值得上工作流"、用一句话让 Claude 给你搭一个、看懂它搭的结构并给出修正。
>
> **口径**：来源逐节标注，案例数字忠实原文；dynamic workflows 为 2026-06 发布的新能力，机制细节随版本演进，重大决策前以官方文档复核。
> **读者前置**：[教程 25-Agent工程工具实战/10-多Agent与AgentTeams实操]（子代理基础）；[教程 25-Agent工程工具实战/20-高频开发任务实操集 §4]（token 经济学——本篇 §5 是它的"投资视角"续篇）。
> **一句定位**：前 22 篇教你怎么"用好默认 harness"，本篇教你怎么"为眼前的任务造一个新 harness"——以及什么时候不造。

## 1. 先立问题：默认 harness 的三大失效模式

一个反直觉的事实先摆出来：你在会话里让 Claude 干一个大活，它和你是**共用一个上下文窗口**的——计划、执行、验证全在同一条上下文里滚动。对多数编码任务这高度有效，但官方在发布动态工作流时明说了四类任务会让它垮掉：**长时任务、大规模并行、强结构化、对抗性任务**（long-running, massively parallel, highly structured and/or adversarial）。垮掉的方式不是随机的，官方点名了三种有名字的失效模式：

| 失效模式 | 官方定义（忠实原文） | 典型症状 |
|---------|---------------------|---------|
| **Agentic laziness**（代理偷懒） | 在特别复杂的多部分任务中途停下，宣布"完成"——官方例子：安全审查 50 项只做了 35 项就交差 | 你收到"全部检查完毕"，实际漏了尾巴 |
| **Self-preferential bias**（自我偏好偏差） | 倾向于偏好自己产出的结果——尤其当你让它按 rubric 验证或评判自己的工作时 | "我检查过了，没问题"——检查者就是肇事者 |
| **Goal drift**（目标漂移） | 多轮之后对原始目标的保真度渐失，**compact 之后尤甚**——每一步摘要都有损，边界条件与"别做 X"类约束最先丢 | 干到后半程悄悄偏离了开头的要求 |

三种模式的共同根源是同一句话：**计划与执行挤在同一个上下文窗口里，干得越久、污染越重**。动态工作流的对策在结构上釜底抽薪——把任务编排成多个各自拥有独立上下文窗口、目标单一隔离的子代理（orchestrating separate Claude subagents with their own context windows and focused, isolated goals）。验证者没参与生成，就没有自我偏好可偏；每个子代理只看自己那一小块，就没有长程漂移可言；50 项检查清单变成 50 个并行子代理，就没有"做到 35 项宣布完成"的余地。

**静态 vs 动态的分野**也要立清楚。你可能已经用过静态工作流——Claude Agent SDK 或 `claude -p` 编排多个 Claude Code 实例（05 篇 headless）。静态工作流要照顾所有边缘情况，所以通常是**泛化的**：同样五步走完每个问题。动态工作流的区别在 2026 年才成立——官方原话是"With Claude Opus 4.8 and dynamic workflows, Claude is now intelligent enough to write a custom harness tailor-made for your use case"（模型聪明到可以为你的用例现场定制 harness 了）。官方给的对照图讲的是同一个问题"要不要把 checkout 服务迁移到新供应商"：静态 harness 跑五步网络搜索、抓取、验证、汇总成一份通用研究报告；动态工作流则先读你的计费代码、把每个特性对照新供应商的文档、按真实交易量计价、再跑一个唱反调的角色，最后给出**针对这个问题的具体建议**。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    A["默认 harness<br/>计划+执行+验证<br/>同一上下文窗口"] --> B["Agentic laziness<br/>做到 35/50 宣布完成"]
    A --> C["Self-preferential bias<br/>自己检查自己放行"]
    A --> D["Goal drift<br/>compact 后约束渐失"]
    B --> E["动态工作流<br/>独立上下文·目标单一隔离<br/>的子代理编排"]
    C --> E
    D --> E
    E --> F["适用四类任务<br/>长时·大规模并行<br/>强结构·对抗性"]
```

这张图要得出的结论：三种失效模式同源于"一个窗口干所有事"，动态工作流不是更快，而是**在结构上让这三类病无 Disease 可得**——代价是显著更多的 token（官方明说），所以它有明确的适用边界（§5）。

> **来源**：A harness for every task: dynamic workflows in Claude Code（2026-06-02，Thariq Shihipar & Sid Bidasaria，https://claude.dev/blog/a-harness-for-every-task-dynamic-workflows-in-claude-code/ ；知识库 `02_knowledge_corpus/claude_com/article/a-harness-for-every-task-dynamic-workflows-in-claude-code.md`）。

> **自查一问**：你最近一次"它说做完了但没做完"的经历，是三种失效模式里的哪一种？

## 2. 机制：三个积木与一套生命周期

### 2.1 三原语规格表（agent / parallel / pipeline）

动态工作流的实体形态是**一个 JavaScript 文件**——Claude 现场编写、现场执行，里面用三个特殊函数生成并协调子代理，外加标准 JavaScript（JSON/Math/Array）处理数据。三个积木的规格如下（忠实官方 FIG A 标注）：

| 原语 | 签名与职责 | 关键选项 |
|------|-----------|---------|
| `agent(prompt, opts)` | 生成**一个**子代理；`prompt` 是唯一必填输入 | `schema`：子代理被迫产出**经过校验的 JSON**（结构化输出，不是自由文本）；`model`：选 opus/sonnet/haiku（**按子任务难度分配智能**）；`isolation`：worktree 或 remote（**是否给这个子代理独立工作区**——并行改文件时必需）；`agentType`：选择子代理类型 |
| `parallel(...)` | **扇出并等待全部完成**（barrier 语义） | 用于"这些子任务互相独立、我要全部结果再继续" |
| `pipeline(items, ...stages)` | **把每一项流过所有阶段**（无全局栅栏——A 进阶段 3 时 B 可能还在阶段 1） | 用于"每个条目独立走完整条流水线"的组合 |

两个官方点名的实用细节：① 动态工作流可以**决定每个子代理用什么模型、是否跑在独立 worktree 里**——即 Claude 自己在编排时做"智能等级"与"隔离等级"的分配；② **可恢复**——工作流被用户动作或关闭终端打断后，恢复会话即可从断点续跑（与 07 篇的断点续做协议在机制层打通）。

> **扩展样例**（本教程设计，标注「扩展」）：三原语的组合直觉可以用一个比喻锚定——`agent()` 是雇一个临时工（JD 写清楚、交付物格式写死、给不给独立工位你来定）；`parallel()` 是把十个临时工同时派出去、全部回来才开会汇总；`pipeline()` 是流水线——质检环节不用等所有零件生产完，每个零件下线即刻进检。写 prompt 触发工作流时说清"哪些步骤互相独立、哪些必须串行"，Claude 选原语就准。

### 2.2 触发、保存与分享

- **触发**：直接让 Claude 造一个工作流（"Use a workflow to…"），或用触发词 **`ultracode`** 确保它走工作流路径；
- **保存**：工作流菜单里按 `s` 把一次运行保存为可复用工作流，收进 `~/.claude/workflows`；
- **分享**：把工作流 JavaScript 文件放进某个 skill 的文件夹并在 SKILL.md 里引用（13 篇的 skill 分发通道直接复用）；官方建议把 skill 里的工作流当**模板**而不是逐字执行的脚本——让 Claude 按当下任务改写模板结构；
- **预算**：可以给工作流设显式 token 预算（prompt 里写 "use 10k tokens"），超支即停；
- **组合**：可重复的工作流（分诊/研究/验证）配 `/loop` 定时跑、配 `/goal` 设硬性完成判据（06/08 篇的机制在此闭合）。

> **来源**：同 §1（§HOW DYNAMIC WORKFLOWS / §TIPS 节）。

## 3. 六模式库：Claude 拿来拼装的工作流形状

官方总结了 Claude 构建工作流时最常拼装的**六种模式**。这不是要你背——是让你**看懂它给你搭的东西**，从而在 prompt 里给对约束：

| 模式 | 结构 | 什么时候对 |
|------|------|-----------|
| **Classify-and-act**（分类-行动） | 分类代理判任务类型 → 路由到不同代理/行为；或放在末端判输出 | 输入异构、处理路径按类型分叉 |
| **Fan-out-and-synthesize**（扇出-汇总） | 拆成大量小步 → 每步一个代理 → 汇总代理收全部结果合成。汇总步是 barrier | 步骤数量大，或每步都需要干净上下文防止互相污染 |
| **Adversarial verification**（对抗验证） | 每个产出的代理，配一个独立代理按 rubric 对抗式验证它 | 产出质量要求高、或有自我偏好风险 |
| **Generate-and-filter**（生成-过滤） | 生成一堆想法 → 按 rubric/验证过滤 → 去重 → 只留高质量的 | 头脑风暴、方案探索 |
| **Tournament**（锦标赛） | 不分工，N 个代理**各自用不同方法做同一件事** → 两两对决评出胜者 | 方法空间开放、品味型判断 |
| **Loop until done**（循环直到完） | 未知工作量的任务：循环生成代理直到满足停止条件（无新发现/日志无错） | 不能预先数清要做多少轮的排查、清欠 |

两个最常用的模式画成时序图，看清"谁在什么时候出场"。先看**扇出-汇总+对抗验证**的组合（工作流编排器本身也是 Claude，它写的脚本驱动这一切）：

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}"}}%%
sequenceDiagram
    participant You as 你
    participant WF as 工作流（Claude 编排）
    participant W1 as 子代理①（worktree）
    participant W2 as 子代理②（worktree）
    participant V as 验证代理（对抗式）
    You->>WF: 用 ultracode 起工作流：<任务>，<br/>预算 <N> tokens，产出用 schema 固定
    WF->>WF: 现场写脚本：拆步、逐项 agent()、<br/>parallel() 扇出、按难度派模型
    par 扇出（各自独立上下文+worktree）
        WF->>W1: 子任务①（prompt + schema）
        WF->>W2: 子任务②（prompt + schema）
    end
    W1-->>WF: 校验过的 JSON 结果①
    W2-->>WF: 校验过的 JSON 结果②
    Note over WF: barrier：全部回来才汇总
    WF->>V: 按逐条 rubric 对抗审查两份结果<br/>（验证者没参与生成——无自我偏好）
    V-->>WF: 通过 / 打回清单
    WF-->>You: 汇总结果 + 验证结论（+ 保存提示：按 s 存为模板）
```

这张图看完应得出的结论：你全程只有一句话的出场（起工作流+给预算），中间的拆步、派模型、隔离、验证全是**脚本确定性执行**——这正是它比"在会话里口头指挥"强的地方：编排逻辑是写死的代码，不随任何单一上下文的质量波动。

再看**分诊的 quarantine（隔离区）模式**——它把安全设计编进了工作流结构本身，是这个六模式库里最值得学的形态：

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}"}}%%
sequenceDiagram
    participant Q as 不受信积压<br/>（工单/反馈/bug 报告）
    participant R as reader 代理群<br/>（只读工具·无特权）
    participant A as actor 代理<br/>（高特权工具）
    participant H as 人（升级对象）
    loop /loop 定时触发
        Q->>R: 本批新条目
        R->>R: 分类 + 与既有记录去重<br/>（只产出结构化摘要）
        R-->>A: 摘要（原文不携带）
        A->>A: 按摘要行动：<br/>能修 → 修并开 PR
        alt 修不了 / 拿不准
            A->>H: 升级给人
        end
    end
    Note over R,A: 隔离律：读不受信内容的代理<br/>永远拿不到高特权工具；<br/>行动者只看摘要、不看原文
```

这张图看完应得出的结论：quarantine 的本质是**把"读不可信内容的代理"与"持高权限行动的代理"在结构上分开**，特权注入（03 篇 §7 的间接 prompt 注入）即使骗过 reader，也只骗到一个没有工具的代理；actor 拿到的只是摘要——污染被隔离在结构边界之外。这与 08 篇"外部内容当数据"是同一条安全律的架构化落地。

> **来源**：同 §1（§HELPFUL PATTERNS 六模式全部细节、FIG C/G 忠实转述）。

> **自查一问**：六模式里哪个最贴你手头积压的那摊活？它是"步骤多而独立"（扇出）还是"不知道要做几轮"（循环）还是"判断是品味题"（锦标赛）？

## 4. 用例库：九个官方场景与判据

官方用例部分给九个场景，每个都带"什么时候值得"的判据。浓缩成一张表，随后挑四个展开：

| 用例 | 官方实例 | 关键判据 |
|------|---------|---------|
| 迁移与重构 | Bun 从 Zig 重写为 Rust（工作流驱动）；百万行级 AI 迁移 | 能拆成同类操作单元（调用点/失败测试/模块） |
| 深度研究 | 官方 `/deep-research` skill：扇出搜索 → 抓源 → 对抗验证论断 → 合成带引用报告 | 要覆盖的信息空间大于单上下文 |
| 深度验证 | 一代理提取全部事实论断 → 每条论断一个核查代理（可再配源审计代理） | 报告级内容"一条都不许错"的场景 |
| 排序 | 1000+ 条支持工单按严重度排序 | **单 prompt 装不下或质量崩**的场景 |
| 规则遵守 | 每条规则一个核查代理 + skeptic 压误报；反向：挖会话蒸馏 CLAUDE.md | 特定规则总被漏、写进 CLAUDE.md 也不管用 |
| 根因调查 | logs/files/data 三路不相交证据各生成假设 → 验证者/反驳者面板 | 单窗口调试会自我偏好的场景 |
| 大规模分诊 | quarantine + `/loop` 连续跑（§3 图） | 积压 > 人力，且条目可能含不受信内容 |
| 探索与品味 | 多方案探索 + 评审代理按 rubric 判完成 | 设计/命名等品味题，rubric 可写 |
| 轻量 evals | worktree 里各自跑 → 对比代理按 rubric 打分（14 篇 evals 的工作流化） | 给 skill/方案做 A/B |

**展开一：排序为什么必须锦标赛。**官方给的机理值得逐句读：想按"品味型度量"排序（比如按 bug 严重度排工单），直接把 1000 行塞进一个 prompt，质量退化且根本装不下。锦标赛的做法是**每次两两比较派一个全新代理**——比较判断（comparative judgment）比绝对打分可靠得多；确定性循环持有整个赛程表，任何单一上下文里永远只有"当前这一次比较"。这是一个普遍原理的特例：**把"全局状态"从模型上下文挪进确定性代码**。

**展开二：规则遵守的双向流动。**正向：某条规则写进 CLAUDE.md 还是总被漏（12 篇 §2 讲过"对话内指令 vs 落盘规则"的层级，但落盘也不等于被遵守）→ 工作流给每条规则配一个核查代理（干净的上下文只盯一条规则），再配一个 **skeptic 人格代理**复核 flags、把误报压下去。反向更妙：把最近 50 个会话里**你反复纠正它的地方**挖出来、聚类、对每个候选规则做对抗验证（"这条规则当年能拦住哪个真错误？"）、幸存者蒸馏进 CLAUDE.md——规则的进化本身被自动化了（官方示例 prompt："go through my last 50 sessions and mine them for corrections I keep making and turn the recurring ones into CLAUDE.md rules"）。

**展开三：根因调查的结构性防偏。**调试的最佳实践是"多个独立假设分别验证"，但单上下文里 Claude 会陷入自我偏好——先想到的假设被自己越看越对。工作流从结构上杜绝：**不相交证据源各派一个代理**（日志的只看日志、代码的只看代码、数据的只看数据）生成假设，然后每个假设面对一个验证者+反驳者组成的小组。官方特别指出这不止用于代码——销售（"三月销量为什么跌"）、数据工程（"管道为什么挂"）、任何复盘都适用。

**展开四：迁移的并行配方。**官方配方四句话：把任务拆成同类操作单元（callsites/failing tests/modules）；**每个修复派一个子代理跑在独立 worktree**；再派另一个代理对抗式评审该修复；然后合并。最后一个实用叮嘱：告诉代理别用资源密集型命令，让你能在自己机器上最大化并行而耗尽资源。

> **来源**：同 §1（§USE CASES 九场景忠实转述；四个展开的机理句均为原文要点）。

> **自查一问**：九个用例里，哪个你现在就可以用一句话起一个工作流试水？（官方建议从小预算的"quick workflow"开始，比如对一个假设做快速对抗评审。）

## 5. 投资判断：什么时候不上工作流，什么时候拧 effort

### 5.1 工作流的适用闸门

官方的边界表述非常直白：workflows are new、往往显著更贵、"they are not needed for every task"。判据一句话——**"does it really need more compute?"**（它真的需要更多算力吗？）常规编码任务不需要五个评审员的陪审团。而且这个判断在架构层同样成立：官方明说 multi-agent vs single-agent 的决策遵循同一逻辑——**并行与专门化必须挣得它们的协调成本**（这句话是 25 篇口径裁决的伏笔）。

### 5.2 effort：另一个投资旋钮

工作流是"结构投资"（花 token 买隔离与并行），effort 是"算力投资"（告诉模型这个任务值多少深度）。官方 effort 专文（2026-09-25，Thariq Shihipar）把 effort 讲透了几层：

**effort 是什么**：给模型一个"你想要它在这件事上花多少算力"的近似。官方类比：让人 12 小时干完一件事，对方会理解为你想要质量、会拼命；同样的事给 1 小时，对方会交一个可迭代的基础版。模型同理——**任何档位它都会合理地干活，但档位越高，它越敢做独立的判断与验证动作**。

**三个对照实验的洞察**（官方实测，Opus 5.5）：

1. **欠规格任务**（"build a personal fitness and workout tracker app"）：low effort 出来是"一个日志+一个简单图"，max effort 出来带热力图的完整应用——**effort 越高，Claude 替你做的选择越多**；
2. **轻规格设计任务**（重设计 /config 菜单）：low 一分钟出交互草图，max 二十八分钟出高保真 mockup 带全套流程走查——**要快速迭代用 low，要一击最佳用 max**（作者自己偏好 low 先看懂 Claude 的愿景）；
3. **高规格任务**（先让 Claude 面试出详尽 spec 再实现）：各档表现**趋同**——这是最重要的洞察：**规格完整时 effort 的差异收窄，effort 某种意义上是规格不足的补位**。

**Terminal-Bench 3.0 的深层结论**：官方对 370 次尝试的失败分类显示，**提高 effort 主要消灭"边界条件遗漏"类失败，但解决不了"方向就错了"类失败**——effort 买的是 thoroughness（穷尽），不是正确方向（方向对不对是规格与沟通的事）。分领域收益差异巨大（Fable 5.1，low→top）：**Security 64%→87%、Hardware 34%→75%** 收益顶级，Operations 12%→22% 收益垫底——规律是**验证与边界测试占比越高的领域，effort 越值**。三个具体任务（存储引擎修复 0/5→4/5、线性规划求解器 0/5→5/5、蛋白质组学分析 0/5→4/5）里，high effort 的共同动作全是"多验证一层"：对拍暴力解、随机化测试、试两种数据预处理再追查差异。

**四档经验法则**（官方原话归纳）：

| 档 | 用在 | 例子 |
|----|------|------|
| low | 要快、你要在环 | 头脑风暴、草图、简单改动 |
| medium | 日常软件工程主力档 | 新特性实现 |
| high | 验证重要或边界多 | brownfield 代码库修 bug |
| max | 完全自主攻坚 | 端到端建+验证一个应用、找关键软件的安全漏洞 |

官方给的**日常四步循环**值得直接抄：给 spec 并让 Claude **面试你**补细节 → low effort 实现 → 审查大方向、low 迭代 → **high effort 验证与测试**。实现用便宜档、验证用贵档——验证恰是 effort 收益最大的环节，钱花在刀刃上。

> **★ 口径裁决（与 20 篇 §4.3）**：20 篇按 2026-10-24 核对的官方成本文档记录了"中途 `/effort` 参与**缓存键**、切换会弹确认"；而本篇 effort 专文（2026-09-25）强调新模型"respond to effort **without breaking the prompt cache**"。两处官方口径存在张力，可能的调和解释：弹确认是 CLI 的**交互保护**（防止误触改变行为），与缓存键是否变化是两个层面的事；也可能口径随版本演进。**落库规则**：四档法则与四步循环按本篇专文采信；缓存键问题按 20 篇谨慎口径执行（长会话中途切换前想一下、必要时新会话），有疑虑用 `/cost` 实测切换前后的缓存命中。本仓未实测，不落断言。

> **来源**：Using Claude Code: Spending your effort（2026-09-25，https://claude.dev/blog/spending-your-effort/ ；知识库同目录 `article-claude-dev-spending-your-effort.md`）。

> **自查一问**：你昨天那个"做出来不是我想要的"的任务，问题是该拧 effort，还是该补规格？（提醒：高规格实验显示规格完整时 effort 差异收窄——多数"不满意"是规格问题。）

## 6. 自建 harness 的方法论：官方 Lab 的 GAN 式设计法

动态工作流是"Claude 给你搭"，这一节讲 Anthropic Lab 团队（Prithvi Rajasekaran）自己搭长任务 harness 的完整方法论——**当任务值得一个定制 harness 时，怎么设计才科学**。它发表于 2026-03-24，是 dynamic workflows 的思想前身之一。

### 6.1 两个失效模式，两种结构对策

**模式一：context anxiety（上下文焦虑）**——模型在接近**它自以为的**上下文上限时开始提前收尾（wrapping up prematurely）。对策是 **context reset**：把窗口清空、换全新代理，用一个**结构化交接工件**（structured handoff）携带前一个代理的状态与下一步——注意这与 compaction 的本质区别：compaction 是**原位摘要**保留连续性但没有干净的新开始，焦虑仍在；reset 是干净的重新开始，代价是交接工件必须写得好。官方实测：Sonnet 4.5 的焦虑强到 compaction 不够用、必须 reset；到 Opus 4.5 该行为基本自行消失，harness 里的 reset 环节随之移除——**为模型缺陷建的组件，随模型进化报废**（15 篇 §3 的"配置是活物"在这里再次应验）。

**模式二：自我评价宽容**——让 agent 评价自己的产出，它会自信地夸自己，主观任务（设计）尤甚。对策是**生成者与评价者分离**（GAN——生成对抗网络——的启发）：关键洞察是"把独立的 evaluator 调教成怀疑型，远比让 generator 学会批判自己可行"——分离本身不能消除宽容（evaluator 也是 LLM，也倾向对 LLM 产出宽厚），但**怀疑是可调教的，自我批判不是**。

### 6.2 评价器的四判据与调教（主观质量的可 grading 化）

"这个设计好不好"没法稳定回答，官方的做法是把它翻译成四个可打分判据（generator 与 evaluator 的 prompt 里都放同一份）：

| 判据 | 判什么 | 官方要点 |
|------|-------|---------|
| Design quality | 整体感而非零件堆砌 | 颜色/排版/布局/图像合成出独特的情绪与身份 |
| Originality | 有无定制痕迹 | 模板件、库默认值、AI 生成套路（**紫渐变白卡片**被点名）判负 |
| Craft | 技术执行 | 排版层级/间距一致性/对比度——能力检查非创造力检查 |
| Functionality | 与美无关的可用性 | 用户能否看懂界面、找到主操作、不靠猜完成任务 |

权重刻意压 Design+Originality（Claude 默认后两项就好、前两项平庸），判据文字本身也在塑造输出——官方发现"the best designs are museum quality"这类措辞直接把生成推向某种视觉收敛。校准 evaluator 用**带详细分项得分的 few-shot 样例**，防分数漂移。evaluator 配 **Playwright MCP 亲自导航活页面**（截图、研究、再打分），不是给张静态截图打分；一轮 5-15 次迭代、全程可到 4 小时。第十轮出现过的"完全推翻重来"（把传统页面重构为 CSS 透视的 3D 展馆空间）是单次生成里见不到的创造力跳跃。

### 6.3 三代理架构与 sprint contract

放大到全栈开发，GAN 式结构变成三代理：

- **Planner**：把 1-4 句的粗 prompt 扩成完整产品 spec。两条关键约束：**要求雄心的范围**（scope ambitiously），**只写产品语境与高层技术设计、不写细粒度实现**——因为"planner 在细粒度上猜错，错误会级联进下游实现"，正确姿势是约束交付物、让实现者自己找路；
- **Generator**：逐 sprint 实现（一次一个特性），React/Vite/FastAPI/SQLite 栈，每 sprint 自评后交 QA，全程 git；
- **Evaluator**：用 Playwright **像用户一样点穿整个跑着的应用**（测 UI、API 端点、数据库状态），按 sprint 合同判据打分，任一判据低于硬阈值即 fail 并给详细反馈。

**Sprint contract 是整套设计里最值得抄的一个机制**：每个 sprint 动工前，generator 提议"我建什么、怎么验证成功"，evaluator 审这个提议确保"建的是对的东西"，两者经**文件通信**迭代到达一致——因为产品 spec 故意高层化，合同是弥合"用户故事"与"可测实现"之间鸿沟的那一步。官方数据显示合同粒度惊人：单 Sprint 3 就有 27 条判据，evaluator 报告的 bug 精确到"fillRectangle 存在但 mouseUp 未触发""FastAPI 路由顺序导致 reorder 被 422"。

**成本对照表**（官方原始数据，同一个 prompt 两种跑法）：

| 跑法 | 时长 | 成本 | 结果 |
|------|------|------|------|
| 单代理 solo | 20 分钟 | $9 | 核心玩法**根本不能玩**（实体与运行时的接线断裂且无从查起） |
| 全 harness（Opus 4.5 + sprint） | 6 小时 | $200 | 16 特性 spec、AI 生成精灵/关卡、可玩 |

**20 倍的价格买的是"能用"与"不能用"的差别**——这不是说贵的就好，而是说：任务在模型可靠能力边界之内时 solo 够用（$9 的教训是那任务不在边界内）。**evaluator 因此不是固定的 yes/no 决策**：官方在 Opus 4.6 上重跑时移除了 sprint 结构、把 evaluator 从逐 sprint 打分改为终局单次——**任务在当前模型可靠 solo 的边界之外，evaluator 才值得花钱**；边界随模型进步外推，这个判断要每个模型代重做一遍。V2 harness（无 sprint）跑 DAW 的账单结构也值得看：planner 4.7 分钟 $0.46、Build 三轮共 $113.85、QA 三轮共 $10.39——**验证占总成本不到 10%，但它抓住了三轮里每一轮的真 gap**（display-only 的核心特性、stub 录音、数字滑块假装 EQ 曲线）。

### 6.4 简化纪律与"承重分析"

官方的迭代经历本身就是教材。第一次简化尝试是激进砍削——失败了，且"分不清哪些设计承重"。教训沉淀为方法论：**一次移除一个组件、审视它对最终结果的影响**。背后的原理是官方那句最值得裱起来的话：

> **every component in a harness encodes an assumption about what the model can't do on its own**——harness 里的每个组件都编码着一个"模型自己做不到 X"的假设；这些假设可能本来就是错的，且**随模型进步快速过期**，值得持续压力测试。

与 Building Effective Agents 的原则同源："find the simplest solution possible, and only increase complexity when needed"。官方收尾的判断格局更大：**模型越强，脚手架贬值与 harness 新空间是同时发生的**——"the space of interesting harness combinations doesn't shrink as models improve. Instead, it moves."（有趣的 harness 组合空间不缩小，它移动。）

generator/evaluator 循环的完整时序收拢成一张图：

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}"}}%%
sequenceDiagram
    participant P as Planner
    participant G as Generator
    participant E as Evaluator（怀疑型·已校准）
    participant App as 活应用（Playwright 可达）
    P->>P: 1-4 句 prompt → 完整 spec<br/>（雄心范围·只写高层·织入 AI 特性）
    loop 每个 sprint
        G->>E: sprint contract 提议<br/>（建什么·怎么算 done）——经文件
        E-->>G: 修订意见 →（迭代至一致）
        G->>App: 实现（逐特性·git·自评）
        E->>App: 像用户一样点穿全程<br/>（UI/API/数据库状态）
        E-->>G: 分项得分 + 具体 bug<br/>（任一判据低于硬阈值 = fail）
    end
    Note over G,E: 分离的根由：怀疑可调教，<br/>自我批判不可调教
```

这张图看完应得出的结论：整套方法论的轴心是**让"判断"发生在与"生成"不同的上下文里**——与 §3 的对抗验证模式、17 篇的六层评审防线是同一个原理在三个粒度上的重现（单任务/工作流/组织）。

> **来源**：Harness design for long-running application development（2026-03-24，Prithvi Rajasekaran，https://www.anthropic.com/engineering/harness-design-long-running-apps ；知识库同目录 `article-anthropic-engineering-harness-design-long-running-apps.md`）。

> **自查一问**：你现在维护的 CLAUDE.md/skills/hooks 里，有几个组件对应着"模型做不到 X"的假设？这些假设上次验证是什么时候？（若答不出，这就是 15 篇 §3 的 3-6 个月复审该跑的信号。）

## 7. 扩展走查：本仓哪些任务值得上工作流（扩展样例，本教程设计）

拿本仓（demo01 文档体系 + 双自检脚本）走一遍 §5 的闸门——哪些真实任务值得 ultracode，哪些诚实地说不值得：

| 本仓真实任务 | 判定 | 理由 |
|-------------|------|------|
| 全库死链修复（450+ 处） | ✅ 典型扇出 | 按夹拆单元、每单元一个子代理扫+修+自验、汇总报告——2026-10-18 那次实际是长会话单跑，工作流形态会更快且不怕中途失真 |
| 26/27 夹叙述层初学者适配 | ⚠️ 值得但需谨慎 | 单篇改写是独立单元（可扇出），但**风格一致性**是硬约束——需要先在 1-2 篇上出"金样板"、把样板规则写进子代理 prompt 再扇出（06 篇批量三段式的工作流化） |
| 25 夹月度口径复审 | ✅ 典型"规则遵守"模式 | 每条铁律一个核查代理扫全夹 + skeptic 压误报；反向模式还能把本仓会话里的反复纠正蒸馏进 CLAUDE.md |
| 某个 400 报错的排查 | ❌ 不值得 | 单点调试，默认 harness + plan mode 足够；上工作流是"用陪审团查一个门锁" |
| mermaid 图全量体检 | ⚠️ 拆开看 | 解析校验（确定性脚本已覆盖）不值得；"这张图的**信息表达质量**"评审值得（品味题 → 评审代理按 rubric 判） |

提炼两条判断：①**批量同构操作是工作流的第一主场**——本仓的"审计、修复、适配"类批次任务（PLAN.md 里最多的一类）天然适合扇出+对抗验证；②**风格一致性是大批量扇出的前置条件**——先出金样板再扇出，否则 20 个子代理给你 20 种文风（06 篇三段式的第一段不能省）。

> **扩展样例性质声明**：本节基于本仓 2026-10-31 实盘任务史（PLAN.md 批次卡），方法为 §3/§5 判据的应用示范。

## 适用场景与不适用场景

**适用**：任务量大到单上下文装不下、或质量在长会话中已肉眼劣化（三大失效模式对号入座）；批量同构操作（审计/迁移/修复/评审）；需要对抗性或品味型判断的任务（rubric 写得出）；你想为重复任务沉淀一个可复用的工作流模板。**不适用**：单点小任务（闸门一问"需要更多算力吗"答否即止）；方向未定的探索（effort 洞察：effort 与工作流都买 thoroughness 不买正确方向——方向要靠规格与沟通）；预算敏感的日常编码（工作流显著更贵，medium effort + 默认 harness 仍是主力）；把"上工作流"当炫技——官方原话"most traditional coding tasks do not need a panel of 5 reviewers"。

## 总结

- **三大失效模式**（agentic laziness / self-preferential bias / goal drift）同源于"一个窗口干所有事"；动态工作流的对策是**结构性的**：独立上下文、单一隔离目标、确定性编排；
- **三原语**：`agent(prompt, opts)`（schema/model/isolation/agentType）× `parallel`（扇出栅栏）× `pipeline`（流水线）；触发词 ultracode；按 `s` 存模板、经 skill 分发、可设 token 预算、可断点恢复；
- **六模式**是看懂 Claude 给你搭的结构的词典；quarantine 模式把安全律（读不可信者无特权）编进结构，是其中最值得学的形态；
- **两个投资旋钮**：工作流买结构隔离，effort 买验证深度——effort 的高收益区是边界条件多的领域（Security 64%→87%），且**规格完整时 effort 差异收窄**；官方日常循环 = 面试补 spec → low 实现 → low 迭代 → **high 验证**；
- **自建 harness 的方法论**：主观质量翻译成可打分判据、生成/评价分离（怀疑可调教，自我批判不可）、sprint contract 先谈 done 再动工、**一次移除一个组件**做承重分析——每个组件都编码着一个"模型做不到 X"的假设，假设会过期；
- $200 vs $9 的教训不是"贵的好"，而是**先判断任务在不在当前模型的可靠边界内**——evaluator 是否值得，每个模型代重判。

### 合上书自测

1. 三大失效模式分别是什么？它们与"独立上下文的子代理"之间的因果关系是什么？
2. `parallel()` 与 `pipeline()` 的语义差异是什么？"步骤多而独立"该选哪个？
3. quarantine 模式防的是什么攻击？它把哪条安全律编进了结构？
4. effort 的四档法则是什么？为什么"规格完整时 effort 差异收窄"意味着多数不满意该改规格而不是拧 effort？
5. "every component in a harness encodes an assumption"——这句话对你的 CLAUDE.md 维护节奏意味着什么？
6. $200 对 $9 的对照里，决定该用哪种跑法的判据是什么？为什么说这个判据"每个模型代要重判"？

下一步：24 篇讲基建侧的前沿——当 agent 的产出把源码控制与 CI 顶到 25 倍负载，为人类规模设计的基建怎么改。
