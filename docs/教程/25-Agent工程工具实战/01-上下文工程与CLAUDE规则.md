# 教程 25-Agent工程工具实战：Agent 工程工具实战 — 01-上下文工程与 CLAUDE.md

> **定位**：上下文是你给 Agent 的"唯一现实"——它没看到的文件等于不存在，你写错的规则它会很认真地执行错。**本篇按「图主文辅」编写：每个知识点由一张自足的核心图或核心表承载（真实样例写进消息/图节点/表格单元格），只看核心呈现即可掌握该知识点；文字只做读图读表引导、边界细节与官方口径补充。时序图为最优形态——决策、交互、生命周期类知识点全部时序化（alt 分支表达决策出口），全篇 5 图均为时序图；枚举/对照/规格用表（5 张）——三层体系表（§1）、四问终审时序图（§2）、指令分流时序图（§3）、会话生命周期时序图（§4）、差/好给法时序图（§5）、三层配比表（§6）、病灶+处方表（§7）、六条新旧对照表（§8）。**
>
> **口径**：行为与命令以本机在用版本为准；路由/加载顺序等实现细节见 [教程 24-开源代码深度分析/02-claude-code源码架构]。

## 1. 知识点一：CLAUDE.md 三层体系——各管一段，拼接不覆盖

核心表（三层的位置、真实样例、各管什么、加载顺序——一张表全承载）：

| 层 | 位置 | 管什么 | 真实样例 | 加载序 | 版本控制 |
|----|------|--------|---------|--------|---------|
| 用户层 | `~/.claude/CLAUDE.md` | 个人偏好，跨项目生效 | `始终用中文回复；偏好 mermaid 时序图讲解` | **第 1 读** | 私有 |
| 项目层 | `./CLAUDE.md`（或 `./.claude/CLAUDE.md`） | 团队共识 | `文档验证一律 curl 禁 mvn test`；`绝对禁止触碰 src/ 一行不许改` | **第 2 读** | 随 git 提交 |
| 本地层 | `CLAUDE.local.md` | 本机私有 | `本机 JDK 路径 = /Users/x/…` | **第 3 读（最后）** | 官方要求 gitignore |

**表的机制行（拼接不是覆盖）**：三层**全部拼进上下文、互不覆盖**——与 02 篇 settings 的"高层覆盖低层"完全不同，CLAUDE.md 没有优先级栈，**用户规则与项目规则冲突时没有裁判，模型可能任选其一**（官方原话）。加载序由文件系统位置决定：越靠近启动位置的越后读（本地备注是该位置最后被读到的）。记忆口诀：**settings 记"谁赢"（高层唯一生效），CLAUDE.md 记"谁后读"（更具体，但冲突即隐患）**。类比：**settings 像盖章——旧章被新章盖住，同一格永远只有一枚章生效；CLAUDE.md 像叠便签——张张都贴在墙上，互相矛盾时只能看模型挑哪张**。

三种典型的混层错误：①把个人偏好写进项目层——队友被迫继承你的"回复用中文"；②把团队铁律写进用户层——换一台机器规则就消失，且新队友根本看不到；③把本机路径写进项目层并提交——污染所有人的仓库。共同根源是没分清"内容归谁管"，而不是文件放错目录。另注：分层是**按需生长**的——本机实测 `~/.claude/CLAUDE.md` 存在而 `~/.claude/rules/` 不存在，不必一步配齐，规则涨到哪层就建哪层。

> **规格来源**（code.claude.com 官方文档，2026-09-30 核对）：三层位置（项目层 `./CLAUDE.md` 或 `./.claude/CLAUDE.md`、用户层 `~/.claude/CLAUDE.md`、`CLAUDE.local.md` 同等加载且官方要求 gitignore）、"All discovered files are concatenated into context rather than overriding each other"、加载顺序与 local 排后、"Neither set overrides the other: if a user rule and a project rule conflict, Claude may follow either one"——均见 [memory 文档](https://code.claude.com/docs/en/memory)。

## 2. 知识点二：规则录用终审——一条内容配不配写进 CLAUDE.md

核心图（四问终审的审问时序——alt 分支即四个出口：删/挪走/写入）：

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}"}}%%
sequenceDiagram
    participant You as 你（终审官）
    participant R as 一条候选规则
    participant D as 去处

    You->>R: 问 1：模型能从代码库自己推出来吗？
    alt 能——如「本项目使用 Spring Boot 4.1」「按 controller/service 分包」
        R-->>D: 删——挤占上下文的死重
    else 不能
        You->>R: 问 2：每个会话都需要它吗？
        alt 只局部用 / 多步流程——如发版检查单
            R-->>D: 挪走 → skill 或按路径生效的 .claude/rules/
        else 常驻
            You->>R: 问 3：删掉这行会导致 Claude 犯错吗？
            alt 不会
                R-->>D: 删（官方逐行删留判据：不会就删）
            else 会——坑点/禁区/异于工具默认的约定
                You->>R: 问 4：违反了有可执行判据吗？
                alt 没有
                    R-->>D: 补出判据再写——否则遵从靠运气
                else 有
                    R-->>D: 写入：为什么 + 判据 + 边界（全篇参考线 ≤200 行）
                end
            end
        end
    end
```

**读图说明**：终审是一次"你 vs 规则候选"的审问过程，四问依次拦、alt 分支即出口。问 1 是官方 `/doctor` 裁剪判据——删"模型能从代码库自己推出的内容（目录布局、依赖列表、架构综述）"，留"坑点、理由、与工具默认不同的约定"；问 2 是官方分流口径——多步流程或局部条目不该常驻；问 3 是官方逐行删留判据原话 **"Would removing this line actually cause Claude to make mistakes?"**（删掉这行会导致犯错吗？不会就删）；问 4 拦住"写规则不写介绍"的反面——"本项目是一个基于 Spring Boot 的优雅架构……"这类恭维式介绍答不出判据，Agent 不需要恭维你的项目，需要的是可执行判据。配套硬线：**单份 CLAUDE.md 目标 200 行以内**——官方原话"更长的文件消耗更多上下文并降低遵从率"。类比：这份终审单是**教练手册**——只写新人猜不到的那几页；保姆手册连菜谱都抄一遍，遵从率反而越写越低。

> **规格来源**（2026-10-24 核对）：`/doctor` 裁剪判据（"cuts content Claude can derive from the codebase…keeps pitfalls, rationale, and conventions that differ from tool defaults"）、200 行参考线、skill/路径规则分流——均见 [memory 文档](https://code.claude.com/docs/en/memory)。

> **自查一问**：翻开你项目的 CLAUDE.md 逐条过四问——有几条能走到"写入"出口？

## 3. 知识点三：指令分流——一条指令/纠正去哪

核心图（一条指令的分流时序——三问路由到四个去处，样例进消息）：

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}"}}%%
sequenceDiagram
    participant You as 你（分流）
    participant D as 一条指令/纠正
    participant S as 会话（本次有效）
    participant M as auto memory
    participant K as skill
    participant C as CLAUDE.md

    You->>D: 接住一条新指令
    You->>D: 问 1：同类事需要反复解释吗？
    alt 不用（一次性任务）
        D->>S: 会话内直接说<br/>样例：这个任务里别动 tests 目录
    else 要（同一错误犯第二次/评审被抓/纠正又手打一遍）
        You->>D: 问 2：团队共识还是个人偏好？
        alt 个人偏好（跨项目）
            D->>M: 自动沉淀（官方四类：用户偏好/反馈纠正/项目进展/外部参考）<br/>样例：回复始终用中文
        else 团队项目共识
            You->>D: 问 3：是多步流程吗？
            alt 是
                D->>K: 沉淀成 skill<br/>样例：发版检查单 → /发布检查（03 篇）
            else 否（单条判据）
                D->>C: 写进规则文件——要点名「把这个写进 CLAUDE.md」<br/>样例：验证一律 curl 打接口
            end
        end
    end
```

**读图说明**：这张时序图拦住三大坑之最坑——**把临时指令写进 CLAUDE.md 变成常驻污染**（"这个任务别动 tests"写进规则文件，下个不相关任务里它还在守着过期禁令——CLAUDE.md 是**刻在门框上的规矩**，临时指令是**墙上的便利贴**，便利贴过期要撕，刻错了才难改）。路由三问：**反复性**（一次性→会话内；反复→沉淀）、**归属**（个人偏好→auto memory 自动管，团队共识→文件承载）、**形态**（多步流程→skill，单条判据→CLAUDE.md）。两个易混点：auto memory 是官方自动存的（四类），**要点名"写进 CLAUDE.md"才会进规则文件**——两套存储别混；口头纠正只管本次会话，纠正后追加一句"把这个教训记下来"才形成长期闭环。

> **规格来源**（2026-10-24 核对）："when to add"判据（同一错误犯第二次/评审被抓/纠正重复手打）、auto memory 四类与"add this to CLAUDE.md"分流——见 [memory 文档](https://code.claude.com/docs/en/memory)。

## 4. 知识点四：会话上下文管理——/clear、/compact 与落盘

核心图（一次长会话的生命周期时序——你、会话、进度文件三方交互，纪律全在消息里）：

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}"}}%%
sequenceDiagram
    participant You as 你
    participant S as 会话（上下文窗口）
    participant F as 进度文件（PLAN.md）

    S->>S: 执行中——上下文持续累积
    Note over S: 占用升高 · 早期细节开始稀释 · 成本随全量历史上涨
    alt 换了新任务
        You->>S: /rename 留名 → /clear（旧上下文是干扰不是遗产）
        Note over S: 干净起点 · 新任务开始 · 事后 /resume 可找回旧会话
    else 同任务继续变长
        You->>F: 长任务进度写入 PLAN.md（结论落盘）
        You->>S: /compact 保留 CLAUDE.md 铁律要点、当前任务进度、<br/>已验证的结论；丢弃中间排查过程
        S->>F: 读取落盘进度（compact 甚至换会话都无损的前提）
        Note over S: 已压缩（保留指示生效）→ 继续执行
    end
```

**读图说明**：会话是消耗品——上下文塞得越多，早期细节越稀释、成本越高，整条纪律就是这张三方交互的时序：**换任务即 `/clear`**（旧任务的上下文对新任务是纯干扰，Agent 会拿旧假设套新问题；多任务并行用多会话，不在一个会话里接力）；**`/compact` 必须带指示**——裸 compact 让模型自行取舍、常丢你要的约束，图上的 compact 消息就是带指示模板原文；**"进度落盘"是全局保险**——先写 PLAN.md 再压缩，compact 甚至换会话都无损（本仓断点续做协议的底层）。两个时机细节：①`/clear` 前先 `/rename`，"丢"的是上下文不是历史；②compact 本身就是一次大请求（按全量上下文计费），**临近上限才压**，别当例行保养——平时代价最低的做法是让结论及时落盘，压缩只是兜底。会话中口头纠正 Agent 只管本次，长期效力走 §3 的分流时序。

> **规格来源**：`/compact` 官方签名即 `/compact [instructions]`（[命令参考](https://code.claude.com/docs/en/commands)）。

## 5. 知识点五：给上下文的给法——同一任务两种给法的产出差距

先看反面（差给法的返工循环，样例为真实会话形态）：

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}"}}%%
sequenceDiagram
    autonumber
    participant You as 你
    participant CC as Claude Code

    You->>CC: 帮我把这个项目的文档整改一下，有点乱
    Note over CC: "乱"没有定义 → 自行发明整改标准
    CC-->>You: 第一版产出（与预期错位）
    You->>CC: 不对，应该按 PLAN 的清单来
    Note over CC: 规则源现在才到 → 已按错误标准改了一轮
    CC-->>You: 第二版产出（又偏）
    You->>CC: 验证也要跑……
    Note over You,CC: 两三轮返工起步 · 每轮你都在当转译层
```

**读图说明**：差给法的病根只有一个——任务描述里没有"规则的指针"和"完成的判据"，Agent 只能自行发明标准，而它发明的标准几乎必然与你的预期错位，每轮纠正都在烧你的注意力。

再看正面（好给法的一次过，四件齐备）：

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}"}}%%
sequenceDiagram
    autonumber
    participant You as 你
    participant CC as Claude Code

    You->>CC: 按 docs/PLAN.md 的"整改通用动作清单"逐篇整改<br/>铁律与样板见 CLAUDE.md 路由表指向的章节<br/>每完成一篇 git commit 并更新 PLAN 进度表<br/>验证 = 结构自检与 mermaid audit 双 0 发现
    Note over CC: 规则源 + 样板锚 + 验收命令 + 提交纪律<br/>四件齐备 → 可自主推进且方向不漂
    CC->>CC: 逐篇整改 · 自跑双检 · 自回写进度
    CC-->>You: 全部完成 + 验收证据（双 0 发现的输出原文）
    Note over You: 你只审终态：进度表 + 双检输出
```

**读图说明**：好给法一句话装下四件——**规则源指针**（按哪份清单）、**样板锚**（铁律在哪）、**验收命令**（双 0 发现）、**提交纪律**（commit + 进度回写）。差距不在模型能力，在给法。五条 ROI 心得按序浓缩（每条都能在上图找到落点）：①**入口指路 > 粘贴代码**——让 Agent 自己读 `file:line`，比粘贴准且省窗口（只在它读不到处才粘贴，如外部报错截图）；②**给验收标准 > 给实现步骤**——"跑通 mvn compile 且 curl 返回 200"让它自己闭环，实现细节它比你懂；③**负样本同样值钱**——"禁止 X，因为上次 X 导致了 Y"比愿望更能约束行为；④**大任务先要计划**——进 plan mode 审完再放行，计划的第一个产物是"它理解的任务是什么"；⑤**警惕上下文污染**——它复述错误结论时要求**重新验证**而不是辩论，模型会顺着对话往回找补，重跑实证才是断点。

## 6. 知识点六：上下文三层配比——不是越多越好

核心表（窗口里的三种来源各承担什么，样例为实际分工）：

| 层 | 放什么 | 真实样例 | 归置判断句 |
|----|--------|---------|-----------|
| **常驻层**（CLAUDE.md） | 判据与禁区，越短越硬 | 开头 10 行路由表：`要办 X → 先读 §A 再检索 §B` | 下次还要用、且每个任务都用 → 放这 |
| **任务层**（会话对话） | 按需给现场信息 | `本次只改 03 篇 · 基线是全绿` | 只这个任务用 → 放这 |
| **检索层**（Agent 自己读） | 一切细节，不预塞 | `细节自己读 PLAN.md §3` | Agent 自己能读到 → 别动，它有工具 |

**表的机制行（为什么不是越多越好）**：新手倾向"把所有背景塞给它"，结果长上下文稀释注意力、规则遵从率反而降——三层各归其位的分工就是解法。本仓 6000+ tokens 的 CLAUDE.md 之所以还能高效工作，靠的就是开头 10 行**路由表**把"平权全文"降维成"按需检索"——路由结构优先于堆长度（§2 问 2 的表格落地形态）。

反模式同样值得点名，它是三层的反面合并：把检索层的细节（目录结构、依赖清单）预塞进常驻层，把任务层的现场信息（"上次失败在哪"）忘在会话里不落盘，把常驻层的判据（验证纪律）降级成对话里的临时叮嘱——三路各放错一层的结果是：窗口被死重占满、换会话丢失关键状态、规则靠模型"这次记得"碰运气。

## 7. 知识点七：条目写法改造——保姆清单 vs 为什么+判据+边界

核心表（改造前后的真实条目对照——病灶表与处方表两张，样例全文在单元格）：

改造前（保姆清单，三条全病）：

| 病条原文 | 病灶诊断 | 死在终审第几问 |
|---------|---------|---------------|
| `本项目使用 Spring Boot 4.1 与 Java 21` | pom.xml 自己能看——挤占上下文、零遵从收益 | 问 1（可推导 → 删） |
| `代码按 controller/service/mapper 分包` | 目录结构自己能看 | 问 1（可推导 → 删） |
| `注意代码质量，写得优雅一点` | "优雅"不可验证；官方正反对照例恰好是这种——"Use 2-space indentation" 能执行，"Format code properly" 不能 | 问 4（无判据 → 补判据再写） |

改后（为什么 + 判据 + 边界，每条三要素齐）：

| 改后条目原文 | 为什么存在 | 判据（违反了会怎样） | 边界 |
|-------------|-----------|--------------------|------|
| `文档验证一律 curl 打接口，禁止 mvn test 当验证手段` | 项目篇练的是服务对外 HTTP 行为，JUnit 看不到 | 验证步骤里出现 mvn test 即违规 | 纯算法、无 HTTP 出口的单元验证除外 |
| `提交信息一律带「教程25夹：」前缀` | 并行会话按前缀归属提交，防 cherry-pick 错包 | git log 里出现裸信息即违规 | 无 |

**表的机制行（两张表怎么对着读）**：官方两条口径在这两张表上分工——`/doctor` 裁剪判据管**该不该写**（病条表第三列的问 1/问 4 即终审图的出口），"concrete enough to verify" 管**写成什么样**（处方表的"判据"栏）。三要素各自防一种失效：**为什么**防规则被模型权衡掉、**判据**防"遵从靠运气"、**边界**防规则误伤例外场景。

> **自查一问**：把你 CLAUDE.md 里最长的那条规则按"为什么/判据/边界"三栏拆解——缺的是哪一栏？

## 8. 知识点八：官方新口径——从中央仓库到渐进披露

**动作量级先立住**：为 Claude Opus 5 / Fable 5 等新一代模型，官方删掉了 Claude Code 系统提示的 **80% 以上，编码评估零可测损失**。原因：旧约束是给旧模型"防最坏情况"设计的（如旧系统提示的"默认不写注释、绝不写多段 docstring"），新模型判断力足够，约束反成干扰。更普遍的病灶是**同一次请求里多条指令互相打架**——系统提示说"文档酌情保留注释"、skill 说"DO NOT add comments"、用户说"能用就行"，模型要额外费力调和。核心呈现是下面这张新旧对照表（枚举对照型知识点用表），表的魂一句话：**别把 CLAUDE.md 当"所有已知实践的中央仓库"，做一棵按时加载的文件树**：

| Then（旧规则） | Now（新规则） | 官方理由与例子 |
|----------------|---------------|----------------|
| 给 Claude 规则 | **让 Claude 用判断** | 新系统提示只说："Write code that reads like the surrounding code: match its comment density, naming, and idiom." |
| 给 Claude 示例 | **设计接口** | 用法示例会把新模型框进特定探索空间；TodoWrite 曾约 9100 字符的何时使用清单+示例，现在只剩一句职责 + status 枚举（pending/in_progress/completed）+ 一条规则——**枚举与参数本身就是指令** |
| 全部前置 | **渐进披露** | 系统提示曾内置完整评审与验证细节，现在拆成按需 skills；工具有延迟加载（ToolSearch 搜到完整定义才占上下文）——别当"中央仓库"，做一棵按时加载的文件树 |
| 重复自己 | **简单的工具描述** | 旧模型对上下文末尾的指令更敏感、需重复强调；新模型可以把工具用法只写在工具描述里，删系统提示里的重复 |
| 记忆存 CLAUDE.md | **自动记忆** | 旧口径鼓励 `#` 快捷键往 CLAUDE.md 存记忆；现在 Claude 自动保存与工作相关的记忆 |
| 简单规格 | **丰富引用** | Claude 能处理的引用复杂度大增：spec 可以是 HTML artifact、**一套详细的测试套件、或另一个代码库里要移植的函数**（"代码是高保真的指令——HTML mockup 通常比文字描述或截图效果好"）；rubric 也是引用的一种 |

**读表说明**：CLAUDE.md 的官方新口径（与 §1 三层体系互补）从表上可直接读出——**保持轻量、简述仓库用途，把大部分 token 花在代码库的 gotchas 上**；Claude 看文件系统就能自己得出的"显然之事"不要写（§2 终审问 1）；有多种验证指令就做成 verification skill 再从 CLAUDE.md 引用（渐进披露）。落地工具：`/doctor` 可自动给 skills 与 CLAUDE.md **瘦身（rightsize）**。

**与本仓口径的张力，显式裁决**：本仓 CLAUDE.md 6000+ tokens、立场是"常驻层放判据与禁区"——看起来与官方"轻量化"相悖，实则同构：**本仓头部的路由表就是官方"渐进披露"的落地形态**（按需检索取代平权全文），而官方删的是"模型看得出来的事实"与"互相打架的重复约束"——§2 终审图拦下的正是这类。行动项：**每逢大模型升级，按 15 篇 §3 的"3-6 个月复审"节奏用 `/doctor` 给本仓 CLAUDE.md 做一次瘦身复审**。

> **规格来源**（2026-10-31 萃取）：The new rules of context engineering for Claude 5 generation models（2026-07-24，Anthropic Engineering，https://claude.com/resources/articles/the-new-rules-of-context-engineering-for-claude-5-generation-models ；知识库 `02_knowledge_corpus/claude_com/article/the-new-rules-of-context-engineering-for-claude-5-generation-models.md`）。逐行删留判据与 ≤200 行参考线出自官方 webinar（Advanced Patterns，2026-03-24）。

## 9. 验证清单 + 总结

```text
□ 每条规则是"可执行判据"而非背景介绍（§2 问 4 / §7 三要素）？
□ 四问终审走一遍：可推导的删了吗？局部的挪 skill/rules 了吗（§2）？
□ 三层分工对吗——团队共识/个人偏好/本机私有各在其层（§1）？
□ 临时指令没有写进 CLAUDE.md，纠正都落盘了（§3）？
□ 长会话预案：进度有落盘文件，/compact 模板已备（§4）？
□ 任务给法四件齐：规则源/样板锚/验收命令/提交纪律（§5）？
□ 开头有路由结构（§6 三层配比的常驻层形态）？
```

**总结**：三层各管一段、拼接不覆盖；四问终审定去留；指令按反复性×归属×形态分流；会话纪律换任务 `/clear`、compact 带指示、进度落盘；给法四件齐备胜过千言；配比上常驻判据短硬、现场按需、细节靠检索；条目写"为什么+判据+边界"；官方新口径的魂是渐进披露——轻量索引 + 按时加载。

### 合上书自测

1. 三层各在哪个路径、各管什么？哪层随 git、哪层必须 gitignore？加载顺序是什么、冲突时谁裁判？
2. 四问终审是哪四问？"删掉这行会导致犯错吗"拦的是哪类内容？
3. 一条临时指令的四个去处各是什么？auto memory 与 CLAUDE.md 的分流动作是什么？
4. `/compact` 带指示的模板长什么样？"已落盘"为什么能让 compact 与换会话都无损？
5. 差给法与好给法的差距在哪四件上？五条 ROI 心得分别对应哪张图的哪个环节？
6. 六条新旧对照里你的 CLAUDE.md 踩了几条 Then？"渐进披露"与本仓路由表是什么关系？

下一步：02 篇讲"划得清"——权限模型与 settings 分层。
