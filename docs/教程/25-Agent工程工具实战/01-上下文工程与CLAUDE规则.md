# 教程 25-Agent工程工具实战：Agent 工程工具实战 — 01-上下文工程与 CLAUDE.md

> **定位**：上下文是你给 Agent 的"唯一现实"——它没看到的文件等于不存在，你写错的规则它会很认真地执行错。**本篇按「图主文辅」编写：每个知识点由一张自足的核心图承载（真实样例写进图节点），只看图即可掌握该知识点；图下文字只做读图引导、边界细节与官方口径补充。** 九个知识点九组核心图：三层体系与加载（§1）、规则录用终审（§2）、指令分流（§3）、会话管理（§4）、给上下文的给法（§5）、三层配比（§6）、条目写法改造（§7）、官方新口径（§8）。
>
> **口径**：行为与命令以本机在用版本为准；路由/加载顺序等实现细节见 [教程 24-开源代码深度分析/02-claude-code源码架构]。

## 1. 知识点一：CLAUDE.md 三层体系——各管一段，拼接不覆盖

核心图（三层的位置、样例内容、加载顺序、拼接机制——一张图全承载）：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    U["① 用户层 ~/.claude/CLAUDE.md<br/>样例：始终用中文回复<br/>样例：偏好 mermaid 时序图讲解<br/>〔个人偏好 · 跨项目生效〕"] -->|第 1 被读| P["② 项目层 ./CLAUDE.md<br/>样例：文档验证一律 curl 禁 mvn test<br/>样例：绝对禁止触碰 src/ 一行不许改<br/>〔团队共识 · 随 git 提交〕"]
    P -->|第 2 被读| L["③ 本地层 CLAUDE.local.md<br/>样例：本机 JDK 路径 = /Users/x/…<br/>〔本机私有 · 官方要求 gitignore〕"]
    L -->|第 3 被读（最后）| X["Agent 上下文（常驻区）<br/>三层全部拼入 · 互不覆盖<br/>⚠ 用户规则与项目规则冲突时<br/>模型可能任选其一（官方原话）"]
```

**读图说明**：这张图是三层体系的完整答案——三个文件节点给的是**位置 + 真实内容样例 + 各管什么**（团队共识进项目层随 git、个人偏好进用户层、本机私有进本地层且必须 gitignore）；箭头序号是**加载顺序**：越靠近启动位置的越后读（你的本地备注是该位置最后被读到的）；终点节点承载机制核心——**拼接不是覆盖**：与 02 篇 settings 的"高层覆盖低层"完全不同，CLAUDE.md 三层互不覆盖、全部常驻，因此**两层冲突没有裁判，模型任选其一**。记忆口诀：**settings 记"谁赢"，CLAUDE.md 记"谁后读"**。

三种典型的混层错误，每个都对应图上一条边的错放：①把个人偏好写进项目层——队友被迫继承你的"回复用中文"；②把团队铁律写进用户层——换一台机器规则就消失，且新队友根本看不到；③把本机路径写进项目层并提交——污染所有人的仓库。反例的共同根源是没分清"内容归谁管"，而不是文件放错目录。另注：分层是**按需生长**的——本机实测 `~/.claude/CLAUDE.md` 存在而 `~/.claude/rules/` 不存在，不必一步配齐，规则涨到哪层就建哪层。

> **规格来源**（code.claude.com 官方文档，2026-09-30 核对）：三层位置（项目层 `./CLAUDE.md` 或 `./.claude/CLAUDE.md`、用户层 `~/.claude/CLAUDE.md`、`CLAUDE.local.md` 同等加载且官方要求 gitignore）、"All discovered files are concatenated into context rather than overriding each other"、加载顺序与 local 排后、"Neither set overrides the other: if a user rule and a project rule conflict, Claude may follow either one"——均见 [memory 文档](https://code.claude.com/docs/en/memory)。

## 2. 知识点二：规则录用终审——一条内容配不配写进 CLAUDE.md

核心图（四问终审，每问带样例，三个出口：删/挪走/写入）：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    A["一条候选内容"] --> B{"问 1<br/>模型能从代码库<br/>自己推出来吗？"}
    B -- "能（pom/目录/架构综述）" --> D["删——挤占上下文的死重<br/>样例：本项目使用 Spring Boot 4.1<br/>样例：按 controller/service 分包"]
    B -- "不能" --> E{"问 2<br/>每个会话都需要它吗？"}
    E -- "只局部用/多步流程" --> F["挪走<br/>多步流程 → skill（如发版检查单）<br/>局部规则 → .claude/rules/ 按路径生效"]
    E -- "是（常驻）" --> G{"问 3<br/>删掉这行会导致<br/>Claude 犯错吗？"}
    G -- "不会" --> D
    G -- "会（坑点/禁区/异于默认的约定）" --> H{"问 4<br/>违反了有可执行判据吗？"}
    H -- "没有" --> I["补出判据再写<br/>否则遵从靠运气"]
    H -- "有" --> J["写入：为什么 + 判据 + 边界<br/>样例：验证一律 curl 禁 mvn test<br/>越短越硬越好（参考线 ≤200 行）"]
```

**读图说明**：这条终审线回答"什么配进 CLAUDE.md"的全部判据。问 1 是官方 `/doctor` 裁剪判据——删"模型能从代码库自己推出的内容（目录布局、依赖列表、架构综述）"，留"坑点、理由、与工具默认不同的约定"；问 2 是官方分流口径——多步流程或局部条目挪去 skill/路径规则，不该常驻；问 3 是官方逐行删留判据原话 **"Would removing this line actually cause Claude to make mistakes?"**（删掉这行会导致犯错吗？不会就删）；问 4 落到写法质量。配套硬线：**单份 CLAUDE.md 目标 200 行以内**——官方原话"更长的文件消耗更多上下文并降低遵从率"。三条心得浓缩进图里：写规则不写介绍（问 4 拦"介绍"）、路由结构优先于堆长度（超 200 行先建路由表再拆 rules）、禁区要绝对化（"尽量别动"会被权衡掉，"绝对禁止、一行不许"才拦得住）。

> **规格来源**（2026-10-24 核对）：`/doctor` 裁剪判据（"cuts content Claude can derive from the codebase…keeps pitfalls, rationale, and conventions that differ from tool defaults"）、200 行参考线、skill/路径规则分流——均见 [memory 文档](https://code.claude.com/docs/en/memory)。

> **自查一问**：翻开你项目的 CLAUDE.md 逐条过四问——有几条能走到"写入"出口？

## 3. 知识点三：指令分流——一条指令/纠正去哪

核心图（"反复性 × 归属 × 形态"三问路由到四个去处，每去处带样例）：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    A["一条新指令或一次纠正"] --> B{"同类事需要<br/>反复解释吗？"}
    B -- "不用（一次性任务）" --> C["会话内直接说<br/>样例：这个任务里别动 tests 目录<br/>本次有效 · 不落任何文件"]
    B -- "要（犯第二次/评审被抓/又手打一遍）" --> D{"团队共识还是个人偏好？"}
    D -- "个人偏好（跨项目）" --> E["auto memory（自动沉淀）<br/>官方自动存四类：用户偏好/反馈纠正<br/>项目进展/外部参考<br/>样例：回复始终用中文"]
    D -- "团队项目共识" --> F{"是多步流程吗？"}
    F -- "是" --> G["skill<br/>样例：发版检查单 → /发布检查<br/>（03 篇）"]
    F -- "否" --> H["CLAUDE.md 规则<br/>要点名『把这个写进 CLAUDE.md』<br/>样例：验证一律 curl 打接口"]
```

**读图说明**：这张图拦住三大坑之最坑——**把临时指令写进 CLAUDE.md 变成常驻污染**（"这个任务别动 tests"写进规则文件，下个不相关任务里它还在守着过期禁令）。路由三问：**反复性**（一次性→会话内；反复→沉淀）、**归属**（个人偏好→auto memory 自动管，团队共识→文件承载）、**形态**（多步流程→skill，单条判据→CLAUDE.md）。两个易混点在图上有标注：auto memory 是官方自动存的（四类），**要点名"写进 CLAUDE.md"才会进规则文件**——两套存储别混；口头纠正只管本次会话，纠正后追加一句"把这个教训记下来"才形成长期闭环。

> **规格来源**（2026-10-24 核对）："when to add"判据（同一错误犯第二次/评审被抓/纠正重复手打）、auto memory 四类与"add this to CLAUDE.md"分流——见 [memory 文档](https://code.claude.com/docs/en/memory)。

## 4. 知识点四：会话上下文管理——/clear、/compact 与落盘

核心图（会话的状态迁移，纪律写在迁移边上）：

```mermaid
stateDiagram-v2
    state "执行中（上下文持续累积）" as Running
    state "上下文将满" as NearlyFull
    state "已压缩（保留指示生效）" as Compacted
    state "已落盘（进度进文件）" as Persisted
    state "新会话（干净起点）" as Fresh

    [*] --> Running
    Running --> NearlyFull: 占用升高（历史越堆越满）
    NearlyFull --> Compacted: /compact 带"保留什么、丢弃什么"
    Compacted --> Running: 继续执行
    Running --> Fresh: 换任务 → /clear（旧上下文是干扰不是遗产）
    Fresh --> Running: 新任务开始
    Running --> Persisted: 长任务进度写入 PLAN.md/进度文件
    Persisted --> Compacted: compact 无损
    Persisted --> Fresh: 换会话续做
```

**读图说明**：会话是消耗品——上下文塞得越多，早期细节越稀释、成本越高，整条纪律就是这张状态图：**换任务即 `/clear`**（旧任务的上下文对新任务是纯干扰，Agent 会拿旧假设套新问题；多任务并行用多会话，不在一个会话里接力）；**`/compact` 必须带指示**——裸 compact 让模型自行取舍、常丢你要的约束，带指示的模板：`/compact 保留 CLAUDE.md 铁律要点、当前任务进度和已验证的结论，丢弃中间排查过程`；**"已落盘"是全局保险**——进度制度化写进 PLAN.md/进度文件后，compact 甚至换会话都无损（本仓断点续做协议的底层）。会话中口头纠正 Agent 只管本次，长期效力走 §3 的分流图。

两个时机细节图上没画但影响执行：①`/clear` 前先 `/rename` 给旧会话留名，事后 `/resume` 能找回——"丢"的是上下文不是历史；②compact 本身就是一次大请求（按全量上下文计费），**临近上限才压**，别把它当例行保养——平时代价最低的做法是让结论及时落盘，压缩只是兜底。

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

核心图（窗口里的三种来源各承担什么，样例为实际分工）：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    R1["常驻层 CLAUDE.md<br/>只放判据与禁区 · 越短越硬<br/>样例：开头 10 行路由表<br/>『要办 X → 先读 §A 再检索 §B』"] -->|注入| W["Agent 上下文窗口<br/>注意力是稀缺资源"]
    R2["任务层 会话对话<br/>按需给现场信息<br/>样例：本次只改 03 篇 · 基线是全绿"] -->|注入| W
    R3["检索层 Agent 自己读<br/>细节不预塞 · 它有工具<br/>样例：细节自己读 PLAN.md §3"] -->|按需拉取| W
    W --> OUT["遵从率高 · 方向不漂"]
```

**读图说明**：新手倾向"把所有背景塞给它"，结果长上下文稀释注意力，规则遵从率反而降——图上三路来源的分工就是解法：**常驻层**（CLAUDE.md）只留判据与禁区；**任务层**（对话）按需给现场信息；**检索层**（它自己读文件）承担一切细节。本仓 6000+ tokens 的 CLAUDE.md 之所以还能高效工作，靠的就是开头 10 行**路由表**把"平权全文"降维成"按需检索"——路由结构优先于堆长度（§2 问 2 的图上落地形态）。

反模式同样值得点名，它是图上三路的反面合并：把检索层的细节（目录结构、依赖清单）预塞进常驻层，把任务层的现场信息（"上次失败在哪"）忘在会话里不落盘，把常驻层的判据（验证纪律）降级成对话里的临时叮嘱——三路各放错一层的结果是：窗口被死重占满、换会话丢失关键状态、规则靠模型"这次记得"碰运气。判据只有一句：**这条信息下次还要用吗？要且每任务都用 → 常驻层；只这个任务用 → 任务层；Agent 自己能读到 → 检索层，别动。**

## 7. 知识点七：条目写法改造——保姆清单 vs 为什么+判据+边界

核心图（改造前后的真实条目对照，病灶与处方都在图上）：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    B1["病条 1：本项目使用 Spring Boot 4.1 与 Java 21<br/>病灶：pom.xml 自己能看——问 1 即删"] --> T["保姆清单三条全病<br/>前两条挤占上下文零遵从收益<br/>第三条不可验证"]
    B2["病条 2：代码按 controller/service/mapper 分包<br/>病灶：目录结构自己能看——问 1 即删"] --> T
    B3["病条 3：注意代码质量，写得优雅一点<br/>病灶：『优雅』不可验证<br/>官方对照：2-space 缩进能执行<br/>Format properly 不能"] --> T
    T -->|处方| P["每条三要素齐：<br/>为什么存在（防被权衡掉）<br/>违反了会怎样（可验证）<br/>边界在哪（防误伤例外）"]
    P --> G1["改后 1：文档验证一律 curl 打接口，<br/>禁止 mvn test 当验证手段。<br/>为什么：项目篇练的是 HTTP 行为。<br/>判据：验证步骤出现 mvn test 即违规。<br/>边界：纯算法无 HTTP 出口除外。"]
    P --> G2["改后 2：提交信息一律带「教程25夹：」前缀。<br/>为什么：并行会话防 cherry-pick 错包。<br/>判据：git log 出现裸信息即违规。"]
```

**读图说明**：左边三条是真实的保姆清单样例——前两条死在终审问 1（模型自己能推出来），第三条死在问 4（"优雅"写不出判据，官方正反对照例恰好就是这种："Use 2-space indentation" 能执行，"Format code properly" 不能）；右边两条改后样例逐条带三要素。官方两条口径在图上合一：`/doctor` 裁剪判据管**该不该写**（§2 的问 1/问 3），"concrete enough to verify" 管**写成什么样**（问 4 + 本图三要素）。

> **自查一问**：把你 CLAUDE.md 里最长的那条规则按"为什么/判据/边界"三栏拆解——缺的是哪一栏？

## 8. 知识点八：官方新口径——从中央仓库到渐进披露

核心图（Claude 5 代模型的一次官方自我颠覆，动作量级在箭头上）：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    OLD["旧：中央仓库式<br/>CLAUDE.md = 所有已知实践的堆场<br/>系统提示内置评审细则与验证细节<br/>工具描述写 9100 字符的何时使用清单<br/>约束样例：默认不写注释 · 绝不多段 docstring"] -->|"官方为 Claude 5 代删除系统提示 80% 以上<br/>编码评估零可测损失"| NEW["新：轻量索引 + 按时加载<br/>CLAUDE.md = 简述仓库用途 + gotchas + 路由表<br/>细节 → skills 按需调用<br/>工具 → ToolSearch 搜到才占上下文<br/>指令写一处不重复（新模型不丢尾部指令）"]
```

**读图说明**：这张图是 §8 的魂——**渐进披露取代全部前置**：旧形态把一切塞进常驻上下文（中央仓库），新形态是"一棵按时加载的文件树"（CLAUDE.md 轻量索引 + skills 按需 + 工具延迟加载）。病灶在旧节点里：多条指令互相打架（系统提示说"酌情保留注释"、skill 说"DO NOT add comments"、用户说"能用就行"——模型要费力调和）；新节点的三条都进了官方系统提示现行文本。落地工具：`/doctor` 可自动给 skills 与 CLAUDE.md **瘦身（rightsize）**。六条新旧对照全表（图装不下的枚举细节，表格补充）：

| Then（旧规则） | Now（新规则） | 官方理由与例子 |
|----------------|---------------|----------------|
| 给 Claude 规则 | **让 Claude 用判断** | 新系统提示只说："Write code that reads like the surrounding code: match its comment density, naming, and idiom." |
| 给 Claude 示例 | **设计接口** | 用法示例会把新模型框进特定探索空间；TodoWrite 现在只剩一句职责 + status 枚举 + 一条规则——**枚举与参数本身就是指令** |
| 全部前置 | **渐进披露** | 拆成按需 skills；工具延迟加载——别当"中央仓库"，做一棵按时加载的文件树 |
| 重复自己 | **简单的工具描述** | 新模型不丢尾部指令，工具用法只写在工具描述里，删系统提示里的重复 |
| 记忆存 CLAUDE.md | **自动记忆** | 旧口径鼓励 `#` 快捷键存 CLAUDE.md；现在自动保存相关记忆 |
| 简单规格 | **丰富引用** | spec 可以是 HTML artifact、一套测试套件、或要移植的函数——"代码是高保真的指令" |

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
