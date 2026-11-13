# 教程 25-Agent工程工具实战：Agent 工程工具实战 — 13-Skills 完整构建指南

> **定位**：12 篇的决策路由表里，"一套流程→skill"是出镜率最高的一条路；03 篇给过 skills 的概念与配置位置，本篇把"怎么构建一个**生产级** skill"一次讲透——结构规范与 frontmatter 硬规则（哪些写错直接不工作）、description 写法（触发是 skill 的命门）、Anthropic 内部数百个 skill 聚出的**九分类**选型框架、写 body 的六条官方心得、五种编排模式、测试三矩阵与六症排障、以及"把你的手工检查变成 Claude 自跑的验证回路"四形态。全部内容萃取自 Anthropic 官方完整指南与 Claude Code 团队的内部实践复盘，案例忠实原文。
>
> **口径**：来源逐节标注（官方 URL + 知识库本地路径）；机制语义以官方文章发表时点为准，落地前以 code.claude.com/skills 文档核对。
> **读者前置**：[教程 25-Agent工程工具实战/03-MCP与hooks高阶自动化 §2]（skills 是什么、放哪）；[教程 25-Agent工程工具实战/12-指令七机制与harness组件全景 §3.3]（skills 的加载/压缩语义）。
> **耗时预告**：官方给的数字——如果你已明确 top 2-3 个要自动化的工作流，用 skill-creator 从零到第一个能跑的 skill 约 **15-30 分钟**。

## 1. 先纠一个最大误解：skill 是文件夹，不是 markdown 文件

官方内部复盘开篇点名的高频误解：**"skills are just markdown files" 是错的**。一个 skill 是一个**文件夹**——SKILL.md 只是入口，文件夹里还可以装可执行脚本、参考文档、模板资产，Claude 会自己发现、浏览、调用它们。Anthropic 内部最有效的那些 skill，恰恰是把配置选项（包括注册动态 hooks）和文件夹结构用足了的。

先回答"什么该做成 skill"。官方给的量化判据：**这件事你做过至少 5 次吗？未来还会做至少 10 次吗？**两个都 yes 才值得做。不要投机性预建——最好的 skill 都来自真实重复的任务。

skill 文件夹的标准结构与三层渐进披露（progressive disclosure，12 篇 §5 出现过的概念，这里是它的完整落地形态）：

```
your-skill-name/
├── SKILL.md          # 必需——主文件：YAML frontmatter + 正文指令
├── scripts/          # 可选——可执行代码（Python/Bash…）
│   ├── process_data.py
│   └── validate.sh
├── references/       # 可选——按需加载的文档
│   ├── api-guide.md
│   └── examples/
└── assets/           # 可选——输出用的模板/字体/图标
    └── report-template.md
```

三层加载语义（对照 12 篇 §2 表的"Skills"行，这里给全展开）：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    A["一个 skill 文件夹"] --> B["第①层 frontmatter<br/>name + description"]
    A --> C["第②层 SKILL.md 正文<br/>完整指令"]
    A --> D["第③层 链接文件<br/>references / scripts / assets"]
    B --> B1["会话启动即进系统提示<br/>只回答'何时该用我'"]
    C --> C1["Claude 判断与任务相关<br/>（或你敲 /命令）才加载"]
    D --> D1["Claude 按需再读<br/>只为当前任务取相关文件"]
    B1 -.只花常驻的小钱.-> E["token 成本逐层递减<br/>专业深度逐层递增"]
    C1 -.调用才花钱.-> E
    D1 -.用到哪个读哪个.-> E
```

图上要得出的一句话：**渐进披露的本质是"把专业深度藏进按需层"——description 终年在场（便宜），正文等触发（中等），细节文件用到才读（精准）**。写 skill 时问自己"这段内容属于哪一层"，就是做上下文成本决策。

> **来源**：The Complete Guide to Building Skills for Claude（2026-01，官方 33 页 PDF；https://claude.com/resources/articles/complete-guide-to-building-skills-for-claude ，PDF 全文已收录知识库正文；知识库 `02_knowledge_corpus/claude_com/article/complete-guide-to-building-skills-for-claude.md`）+ Lessons from building Claude Code: How we use skills（2026-06-03，https://claude.com/resources/articles/lessons-from-building-claude-code-how-we-use-skills ；知识库同目录 `lessons-from-building-claude-code-how-we-use-skills.md`）。

> **自查一问**：你设想中的第一个 skill，它的"细节内容"现在打算写在 SKILL.md 正文里还是 references/ 里？

## 2. frontmatter 硬规则规格表：写错这些，skill 直接不工作

frontmatter（SKILL.md 顶部的 YAML 块）是 Claude 决定"是否加载你的 skill"的唯一依据，规格全部来自官方完整指南：

| 字段 | 必需性 | 规则 | 说明 |
|------|--------|------|------|
| `name` | **必需** | 仅 kebab-case（`notion-project-setup` ✅）；禁空格/下划线/大写；**应与文件夹名一致** | 触发依据之一 |
| `description` | **必需** | **必须同时包含**"做什么 + 何时用（触发条件）"；≤1024 字符；**禁 XML 尖括号 `<` `>`**；写用户可能说的具体任务；涉及文件类型就点名 | 触发的决定性字段，见 §3 专节 |
| `license` | 可选 | 开源时写（MIT / Apache-2.0 常见） | — |
| `allowed-tools` | 可选 | 如 `"Bash(python:*) Bash(npm:*) WebFetch"` | 限制该 skill 可用的工具面 |
| `compatibility` | 可选 | 1-500 字符 | 声明环境要求：目标产品、系统依赖、是否需要联网 |
| `metadata` | 可选 | 任意自定义键值 | 官方建议：`author` / `version` / `mcp-server` |

**安全禁区（frontmatter 为什么有禁区）**：禁 XML 尖括号；**禁止用 "claude" 或 "anthropic" 作为 skill 名**（保留字）。原因一句话：frontmatter 会进系统提示——恶意内容可以借它注入指令，所以解析器对它从严。另外两条文件级硬规则：主文件必须**逐字叫 `SKILL.md`**（`SKILL.MD`、`skill.md` 都不认）；**skill 文件夹里不要放 README.md**——所有文档进 SKILL.md 或 references/（发布到 GitHub 时仓库根的 README 是给人看的，与 skill 文件夹内互不相干）。

最小可用的 SKILL.md 长这样（官方模板骨架）：

```markdown
---
name: your-skill-name
description: What it does. Use when user asks to [specific phrases].
---

# Your Skill Name

## Instructions

# Step 1: [First Major Step]
Clear explanation of what happens.

## Examples

## Troubleshooting
```

> **来源**：同 §1 完整指南 §Technical requirements / Reference B。

## 3. description 写法：写给模型扫，不是写给人读

机制原理一句话（官方工程团队原话）：**Claude Code 会话启动时会构建"所有可用 skill 及其 description"的清单，Claude 扫这份清单来决策"这个请求有没有 skill 可用"——所以 description 不是摘要，是"何时触发我"的说明书**（12 篇 §3.3 说的"只加载 name+description"，本节讲怎么写好那几十个字）。

官方给的强/弱对照（忠实原文案例）：

```text
# 弱——太泛、无触发词
description: This skill helps with PDFs and documents.

# 强——具体动词 + 具体场景 + 边界
description: Comprehensive PDF manipulation toolkit for extracting text and
tables, creating new PDFs, merging/splitting documents, and handling forms.
When Claude needs to fill in a PDF form or programmatically process, generate,
or analyze PDF documents at scale. Use for document workflows and batch
operations. Not for simple PDF viewing or basic conversions.
```

强版本给了模型**多个决策数据点**：具体动词（extract/create/merge）、具体用例（表单填写/批处理）、明确边界（"不用于简单查看"）。官方归纳的结构公式：**[做什么] + [何时用/触发短语] + [关键能力（+ 不适用边界）]**。给 skill 起昵称触发词也有效——官方例子里 `babysit-pr` 的 description 直接写"Trigger on 'babysit', 'watch CI', 'make sure this lands'"。

判断写得够不够好的土办法（官方建议）：直接问 Claude——"**When would you use the [skill name] skill?**"它会把 description 背给你听，缺什么一听便知。

> **来源**：How to create Skills: Key steps, limitations, and examples（2025-11-19，https://claude.com/resources/articles/how-to-create-skills-key-steps-limitations-and-examples ；知识库同目录 `how-to-create-skills-key-steps-limitations-and-examples.md`）+ 同 §1 内部复盘 §Write descriptions for the model。

## 4. 九分类：Anthropic 内部数百个 skill 的选型地图

该做哪种 skill？Anthropic 把内部全部 skill 编目后聚成**九类**——官方观察：**最好的 skill 干净地落在一类里；什么都想做的 skill 跨好几类、把 agent 搞糊涂**。这九类也是盘点你自家 skill 库缺口的框架：

| # | 类别 | 干什么 | 官方示例（忠实原文） |
|---|------|--------|---------------------|
| 1 | Library & API reference | 讲清某库/CLI/SDK 的正确用法 + 边缘案例清单 | `billing-lib`（内部计费库的 footguns）/ `internal-platform-cli`（每个子命令的用法示例）/ `sandbox-proxy`（出网网关配置与 "connection refused" 排查） |
| 2 | **Product verification** | 验证代码真的能工作（配 playwright/tmux 等外部工具） | `signup-flow-driver`（无头浏览器跑注册→邮箱验证→onboarding，每步断言状态）/ `checkout-verifier`（Stripe 测试卡走结账 UI、验证发票落库）/ `tmux-cli-driver`（需要 TTY 的交互式 CLI 测试） |
| 3 | Data & analysis | 连接数据/监控栈：带凭证的取数库、dashboard id、常用查询模式 | `funnel-query`（"看 signup→activation→paid 要 join 哪些事件表"+ 哪张表有权威 user_id）/ `grafana`（datasource UID、问题→dashboard 对照表）/ `datadog`（`@request_id` vs `trace_id` 字段对照） |
| 4 | Business automation | 重复流程一键化；把历史结果存日志帮模型保持一致 | `standup-post`（聚合工单/GitHub/Slack → 增量式站会帖）/ `create-<ticket>-ticket`（强制 schema 合法值 + 建单后流程）/ `weekly-recap` |
| 5 | Scaffolding & templates | 生成带组织规范的框架样板（天然语言需求、纯代码盖不住的） | `new-<framework>-workflow` / `new-migration`（迁移文件模板 + 常见坑）/ `create-app`（auth/logging/deploy 配置预接线） |
| 6 | Code quality & review | 组织内质量与评审；含确定性脚本；可挂 hooks 或 GitHub Action 自动跑 | `adversarial-review`（spawn 换脑子子代理来批判、修到只剩 nitpick）/ `code-style` / `testing-practices` |
| 7 | CI/CD & deployment | 取码/推码/部署流程 | `babysit-pr`（盯 PR→重试 flaky CI→解冲突→开 auto-merge）/ `deploy-<service>`（构建→冒烟→灰度比对错误率→回归自动回滚）/ `cherry-pick-prod`（隔离 worktree→摘樱桃→解冲突→模板 PR） |
| 8 | Runbooks | 从症状出发的多工具排查，产出结构化报告 | `<service>-debugging`（症状→工具→查询模式映射）/ `oncall-runner`（拉告警→查常见嫌疑→格式化结论）/ `log-correlator`（给 request id，从所有经手系统拉对齐日志） |
| 9 | Infrastructure ops | 例行维护与运维流程（含需护栏的危险操作） | `<resource>-orphans`（找孤儿资源→发 Slack→浸泡期→人确认→级联清理）/ `dependency-management` / `cost-investigation` |

表里有个官方给的**投资优先级信号**值得单独放大：九类中 **verification 类对 Claude 输出质量的可测量提升最大**——"值得让一个工程师花一周，只把你们的验证 skill 做到优秀"（原话 "Verification skills have had the most measurable impact on Claude's output quality internally. It can be worth having an engineer spend a week just making your verification skills excellent."）。§8 的验证回路就是这一类的工程化。

> **来源**：同 §1 内部复盘 §Types of skills（九类与全部示例忠实原文）。

> **自查一问**：九类里哪一类是官方点名的"性价比之王"？你现在手头哪个手工检查最该进这一类？

## 5. 写 body 的六条官方心得（来自内部数百个 skill 的复盘）

frontmatter 管触发，SKILL.md 正文管执行质量。六条心得按"最反直觉优先"排：

**① 别复述默认行为**。Claude 已经会写代码、会读你的代码库——重复它默认就会做的事，只加上下文不加价值。知识型 skill 应聚焦"把 Claude 推出它的默认思路"的信息。官方样板是 frontend-design skill：它是 Anthropic 工程师与客户反复迭代"设计品味"磨出来的，专门避开 Inter 字体、紫色渐变这类 AI 味经典款——**没有它 Claude 也能写前端，有了它写得不 AI 味**。

**② Gotchas 区是全 skill 信号密度最高的部分**。从 Claude 实际踩的坑里长出来、持续追加。官方三个真实例子照抄感受一下："`subscriptions` 表是 append-only——你要的行是 version 最大的那行，不是 `created_at` 最新的那行"；"这个字段在 API 网关叫 `@request_id`、在计费服务叫 `trace_id`，同一个值"；"Staging 在 Stripe webhook 实际没处理时也返回 200——真实状态去 `payment_events` 查"。这些恰恰是通用模型永远猜不到、只有你们的库才知道的事。

**③ 整个文件系统都是渐进披露的素材**。SKILL.md 当 hub，细则分文件当 spokes，hub 里放一张"症状→该读哪个文件"的对照表（官方例子：queue-debugging skill 的 SKILL.md 告诉 Claude——任务卡住读 `stuck-jobs.md`、死信读 `dead-letters.md`、重试风暴读 `retry-storms.md`）。函数签名与用法细则拆 `references/api.md`；最终产物是文档的，模板放 `assets/`。

**④ 别把 Claude 铺进轨道（avoid railroading）**。skill 可复用，所以写得太具体是慢性毒药——每个场景它都死板照办。官方对照例（cherry-pick skill）：差写法是六步编号把每条 git 命令写死；好写法是——"把提交摘到干净分支上。解冲突时保留原意。如果落不干净，解释为什么。"口诀：**给目标与约束，不给每一步**。

**⑤ 想清楚 setup**。需要用户上下文的 skill（发站会帖到哪个 Slack 频道？），用官方模式：skill 目录放 `config.json`，指令写明"读不到配置就先问用户、把答案存回 config.json"；要结构化选项就用 AskUserQuestion 工具。

**⑥ 给脚本、给库、给记忆**。三个进阶手段：把常用逻辑做成 `scripts/` 或小型函数库（docstring 里写 gotcha——"user_id 在注册完成前是 null"），Claude 用回合做**组装**而不是重造样板，还能现场生成一次性脚本调你的库回答"What happened on Tuesday?"；skill 可以自带**记忆**——`standup-post` 每次把成稿追加进 `standups.log`，下次运行先读自己的历史，天然知道"和昨天比变了什么"（持久化目录用 `${CLAUDE_PLUGIN_DATA}` 环境变量拿稳定路径）；最后是**按需 hooks**——skill 可以注册只在被调用期间生效的 hooks，官方两个例子值得抄：`/careful`（只在你要碰生产时调用，激活期用 PreToolUse 拦 `rm -rf`、`DROP TABLE`、force-push、`kubectl delete`——常开会把人逼疯）与 `/freeze`（调试期冻结指定目录外的所有 Edit/Write——"我想加点日志，但总忍不住顺手'修'无关代码"）。

> **来源**：同 §1 内部复盘 §Tips for making skills（六条与全部示例忠实原文）。

> **自查一问**：六条里哪条直接约束"指令写多细"？——④。那你昨天写的那个 skill 里六步编号的流程，该怎么改？

## 5.5 扩展走查：拿一个真实 skill 对照全篇规格（本教程补充设计）

规格表看得再多，不如**拿一个活文件逐条对照**一遍。下面用本仓真实在用的 `.claude/skills/curl-gen/`（为 Spring Boot controller 方法生成可导入 Postman 的 curl 命令）做一次完整走查——它 71 行、单文件、无子目录，恰好展示"小型 skill 怎么把本篇的规格用足"。

**对照 §2 frontmatter 规格表**——description 一行同时给了四样东西：

> *"读取 Spring Boot controller 源码，为指定接口方法生成可直接导入 Postman 的 curl 命令。触发词如「生成 xxx 的 curl」「给这个接口出个 curl」「导入 postman 测一下」等。凡用户给出 controller 方法（如 demo.demo05.platform.controller.RobotController#robots）要求生成 curl，一律先用本 skill。只读源码，不改任何文件。"*

逐项核对：**做什么**（生成可导入 Postman 的 curl）+ **触发词**（三个中文真实说法 + 一个结构化触发形态"用户给出 controller 全限定方法名"）+ **边界**（"只读源码，不改任何文件"）——§3 的公式 `[做什么]+[何时触发]+[边界]` 全中。且触发词是**中文的真实说法**：§3 说触发短语该是"用户可能说的话"，你的用户说中文，触发词就写中文——语言不是问题，真实性才是。

**对照 §5 六条心得**，它命中了四条：

| 心得 | 在这个 skill 里的落点 |
|------|---------------------|
| ① 别复述默认行为 | 没有写"Curl 是什么、HTTP 方法有哪些"——直入拼接规则 |
| ② **Gotchas 是最高信号区** | 两条 Gotcha 都从真实踩坑长出来：★ 强制收尾条文（"历史上曾因漏跑 pbcopy 被用户纠正，2026-10-06 升格为强制条文"——**Gotcha 的来源就是踩坑记录，连日期都在**）；"GET + @RequestBody 是合法的，curl 照常带 --data 但要提醒读者浏览器测不了"——不看代码很难想到的组合 |
| ③ 渐进披露（文件树） | **这条没做**——71 行单文件。判断：它的内容量（拼接流程 + body 规则）在单文件可承受范围，拆文件收益为负（多一跳加载）。**渐进披露是手段不是义务**——SKILL.md 该多大取决于内容，不取决于原则 |
| ④ 防轨道化 | 样例值规则给了类型级默认而不是逐字段死表（"`int` → 0，分页类字段给 1/10 更贴近真实用法"、"枚举取第一个常量"）——**给规则给判断依据，不穷举每个字段** |
| ⑤ setup 想清楚 | 端口约定（8081）、host（127.0.0.1）直接写死在流程里——它的用户只有一个仓库一个端口，config.json 的模式是给"多环境用户"准备的，这里不需要 |
| ⑥ 给脚本/记忆/按需 hooks | 未用——同样是"内容量不需要"。它的强制收尾用**正文条文**而非 hook 实现，因为 pbcopy 要在"生成完成后"这个语义时点跑，交给 skill 正文比挂 hook 更贴切 |

**走查能挑出的两条改进**（走查不是表扬，要能挑出毛病才算学会了规格）：①description 缺**否定触发词**——"生成 API 文档""生成接口说明"这类相邻请求会不会误触发？§7 排障表的标准做法是加一句"不用于生成文档，文档走 xxx"；②四类核心样例（§2 的 Examples 区）缺失——"无参数方法""嵌套 record"这两个高频形态各给一个最小输入/输出对照，新会话首次触发的稳定性会更高。

**从这次走查提炼的三条判断句**（比规格更接近"手感"）：Gotcha 的入库标准是"**踩过才算**"——没踩过的坑写进去是猜测，猜测会稀释真坑的权重；单文件 vs 文件树的选择依据是**内容量**不是规范偏好；skill 的"完整性"以**触发稳定性 + 产出可复用**为准，不以元素齐全为准。

> **扩展样例性质声明**：本节走查对象为本仓真实文件（`.claude/skills/curl-gen/SKILL.md`），分析为本教程补充；走查方法 = §2-§7 的规格逐条对照。

## 6. 五种编排模式：body 的结构选型

完整指南给的模式库——skill 正文组织成哪五种骨架，按任务形态对号入座（每种模式官方都配了完整示例，此处收骨架与判据，细节回源文）：

| 模式 | 何时用 | 骨架要点 |
|------|--------|---------|
| ① 顺序工作流编排 | 多步骤必须按序执行 | 显式步骤编号 + 步骤间依赖声明 + 每阶段校验 + **失败回滚指令** |
| ② 多 MCP 协调 | 流程横跨多个服务 | 清晰分阶段（Phase 1 Figma → Phase 2 Drive → Phase 3 Linear → Phase 4 Slack）+ 跨 MCP 传数据 + 阶段前校验 + 集中错误处理 |
| ③ 迭代精炼 | 产出质量随迭代提升（报告类） | 初稿 → 质量检查脚本（`scripts/check_report.py`）→ 修复回路 → 达阈值才定稿；**写明何时停止迭代** |
| ④ 上下文感知工具选择 | 同一目标、不同情境用不同工具 | 决策树写清判据（>10MB 走云存储/协作文档走 Notion/代码走 GitHub/临时文件走本地）+ 给 Claude 解释选择的要求 |
| ⑤ 领域智能注入 | skill 的价值是"工具访问之外的专业知识" | 动作前嵌合规检查（制裁名单/辖区/风险评级）+ 通过才执行/不过转人工 + 全程审计留痕 |

选型前先过一个官方前置问题——**problem-first 还是 tool-first**（Home Depot 类比：带着"我要修橱柜"的问题进店，还是拿着新买的电钻问能干啥）：前者用户描述结果、skill 编排工具（模式①③⑤常见）；后者用户已有工具连接、skill 教最佳用法（模式②④常见）。大多数 skill 有明显偏向，想清楚你在写哪一种。

> **来源**：同 §1 完整指南 §Patterns（Chapter 5）。

## 7. 测试三矩阵与六症排障

**测试**：官方给的覆盖面是三场景矩阵——①正常操作（典型请求应完美处理）；②边界（数据缺失/格式意外/指令含糊——应优雅降级或说清缺什么）；③**超范围请求**（看似相关但不该触发的任务——skill 应保持沉默）。深层验证再做两组：触发测试（显式请求与自然语言请求都该触发；相似但不同的请求不触发）与功能测试（同样输入多次运行结果一致吗；示例文档与实际行为一致吗）。性能对比用同一任务开/关 skill 跑对照：官方给的参考形态——关：15 轮往返、3 次失败 API、12000 tokens；开：2 个澄清问题、0 失败、6000 tokens。

**排障**：六个高频症状与官方第一修复动作——

| 症状 | 首查 |
|------|------|
| 上传报"找不到 SKILL.md" | 文件名逐字核对（大小写敏感）；YAML 有没有漏 `---` 定界符或引号没闭合 |
| 从不触发 | description 太泛/缺触发词；问 Claude "When would you use…" 听它背一遍 |
| 触发太频繁 | 加**负向触发**（"Do NOT use for simple data exploration"）、写具体、划边界 |
| 加载了但 MCP 调用失败 | 先**绕过 skill 直接调 MCP** 验证——失败就是 MCP 的问题不是 skill 的；再查工具名大小写 |
| 加载了但不照指令做 | 指令太啰嗦/关键指令埋没/语言含糊（"validate things properly" ❌ → "CRITICAL: 调用 create_project 前校验：名字非空、至少一名成员、开始日期不早于今天" ✅）；**关键校验改用脚本做**——"代码是确定性的，语言解释不是"（官方原话） |
| 又慢又降智 | SKILL.md 超重（官方建议 <5000 词，细则移 references/）；同时启用的 skill 太多（20-50 个以上考虑精选与分包） |

> **来源**：同 §1 完整指南 §Testing and iteration / §Troubleshooting；上传三面的安装差异（Claude.ai 传 Settings / Claude Code 放 `.claude/skills/` / API 走 `/v1/skills` 端点）同指南 §Distribution。

## 8. 验证回路：把"我每次都要手工检查的那件事"变成 skill

这一节是九分类里 verification 类的专深展开，来自 Claude Code 团队成员的专文。出发点：agentic 循环 = 收集上下文 → 动手 → **验证结果**——前两步 Claude 已经很会，验证环节里"代码库里的确定性信号"（类型检查/lint/测试/运行时报错）它自己能观察到，**你每次都要手工补的那几步检查，就是 verification loop 的原料**。

先知道内置件：`/verify` skill（构建、运行、观察你的应用）；工具链信号（**把确切的构建与测试命令写进 CLAUDE.md**，别让 Claude 猜）；Code Review（研究预览的多代理评审服务）；GitHub Actions（同一套检查在每次 push/PR 上自动跑）；Managed Agents 的 rubrics（独立评分代理，失败自动打回重做）。

自建验证 skill 的最小形态（官方原文示例照抄，一个几行的日志卫生检查器）：

```markdown
# .claude/skills/verify-log-hygiene/SKILL.md
---
name: verify-log-hygiene
description: Check that error logs include the request ID and never include
  the request body. Use when the diff touches error handling or logging.
allowed-tools: [Read, Edit, Grep]
---
Read the error-handling paths in the current diff. For each log call on an
error path, confirm it includes the request ID and does not pass the request
body, headers, or any user-supplied payload. Report each violation with
file:line, then fix it: add the request ID where it's missing and strip the
payload from the log call.
```

官方 pro tip 值得全文抄：**检查不必是定性的才配进这里**——"拒绝任何删列却不带回填步骤的迁移"是一条通用 linter 永远不会查、但项目专属 skill 一查一个准的确定性规则。**任何你反复手工执行的检查，都有资格被捕获成回路。**

写好后选"在哪跑"——四形态是一条成熟度阶梯（每级都有明确的"升级信号"）：

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}"}}%%
sequenceDiagram
    participant You as 你（建设者）
    participant L as 验证回路（成熟度阶梯）

    You->>L: ① Standalone 独立调用起步<br/>跨切检查 · 不是每次都要
    Note over L: 升级信号：每次改动后你都在手动跑它
    You->>L: ② Embedded 内嵌——追加进产出型 skill 的 body<br/>只管自己那条流水线（仅对你可编辑的 skill 可用）
    Note over L: 升级信号：独立到想单跑时才拆开
    You->>L: ③ Chained 链式——skill 尾部调下一个 skill<br/>（⚠ 链式增加 token 消耗，铺开前先试跑）
    Note over L: 升级信号：链条稳定、同一套 gates 想覆盖全团队
    You->>L: ④ On every PR——不再依赖作者自觉<br/>验证从个人基建变成团队基建
    Note over You,L: 官方实例：/code-review 找 bug → /simplify 清 diff<br/>→ /verify 确认端到端 → 碰 UI 再加 /design 对照 DESIGN.md
```

图上四级各有一句官方判据：standalone 的升级信号是"你每次改动后都在跑它"；embedded 只对**你可编辑**的 skill 可用（内置 skill 与插件管理的 skill 更新时会被覆盖——那种用链式包一层）；chain 的 Anthropic 实例就是 Claude Code 团队自己的日常——`/code-review` 找 bug、`/simplify` 清理 diff、`/verify` 确认端到端行为、改动碰 UI 再加一道 `/design` 对照 DESIGN.md；on-PR 的意义是验证从**个人基建**变成**团队基建**（"作者忘了调用也一样过闸"），但链条还在频繁调整时先别上——每次调整都会变成全团队可见的事件。

> **来源**：Building verification loops in Claude Code with skills（2026-07-22，https://claude.com/resources/articles/building-verification-loops-in-claude-code-with-skills ；知识库同目录 `building-verification-loops-in-claude-code-with-skills.md`）。

> **自查一问**：四形态阶梯里，你团队现在卡在哪一级？卡住的理由是能力不够，还是链条还没稳定？

## 9. 分发、组合与度量（团队规模化三件事）

- **分发**：小团队直接把 skills 提交进仓库（`./.claude/skills/`）；规模变大后走 **plugin marketplace**——每个入库 skill 都占一点上下文，市场制让团队成员自选安装。Anthropic 内部没有中央审批团队：新 skill 先放 GitHub 沙箱文件夹在 Slack 里自传播，有了口碑由 owner 提 PR 进市场（有机生长制）。
- **组合**：skill 间依赖没有原生的包管理，但**直接在指令里按名字引用其他 skill**即可——"CSV 生成 skill 的最后一步调用 file-upload skill"，模型会自动调用（前提是它已安装）。
- **度量**：Anthropic 用一个 PreToolUse hook 记录全公司 skill 调用日志，据此发现热门 skill 与**触发不足**（undertriggering）的 skill——skill 的运营也要看数据，不是写完就完。

> **来源**：同 §1 内部复盘 §Distributing / §Composing / §Measuring。

## 10. 企业级应用场景

前九节讲的是"怎么把一个 skill 建合格"；本节讲这些机制**落在组织现场长什么样**——按研发职能盘一遍谁在什么事上用、卡点是什么、落到本篇哪节哪个机制，并配六件可照抄的组织级工件。与 §11 的分工：那边回答"该不该做成 skill"（选型判断题），本节回答"企业里谁在用、怎么用成体系"（组织现场题）。全部场景只锚定本篇已讲的机制，零新机制主张。

### 10.1 场景速查总表（按职能分组，15 现场表）

**平台工程与效能团队**

| 组织现场 | 卡点 | 落点（机制 + 节号） |
|---|---|---|
| 新服务脚手架统一——auth/日志/部署配置不再各抄各的 | 规范躺在 wiki，生成靠人手，两层永远不同步 | 脚手架与模板类（§4 分类⑤）+ 渐进披露文件树（§5 ③）→ 场景二工件 |
| 公司 skill 库盘点与推广 | 同一件事三个组写了三个 skill，重复造轮子还互不知情 | 九分类盘点缺口（§4）+ 分发三位置与晋升（§9）→ 场景四工件 |
| 给"Claude 算不算做完了"立全团队标准 | 产出质量忽高忽低，全看使用者自觉 | 验证回路 on-PR 形态（§8 ④）——验证从个人基建变团队基建 |

**后端研发团队**

| 组织现场 | 卡点 | 落点（机制 + 节号） |
|---|---|---|
| "提交前手工 curl 一遍"的团队纪律 | 纪律靠人记，总有人忘，漏一次就是线上 | 验证回路 standalone ①（§8）+ 确定性脚本（§7）→ 场景一工件 |
| diff 改了错误处理，日志卫生没人查 | request id 缺失、敏感字段进日志，出事无法追查 | 官方 verify-log-hygiene 形态（§8）——触发面绑 diff 触及文件类型（§3） |
| flaky CI 重试与盯 PR 占人力 | 人盯 PR 会被打断，agent 盯不会 | CI/CD 与部署类（§4 分类⑦）：babysit-pr 形态（盯 PR→重试 CI→解冲突→auto-merge） |

**QA 测试与 SRE 运维**

| 组织现场 | 卡点 | 落点（机制 + 节号） |
|---|---|---|
| 回归注册/结账流程全靠人工点浏览器 | 回归慢且漏，人工步骤进不了 agent 循环 | 产品验证类（§4 分类②，官方点名 ROI 最高）：signup-flow-driver / checkout-verifier 形态 |
| oncall 半夜告警不知道先查哪个工具 | 症状→工具→查询的映射只在老师傅脑子里 | Runbooks 类（§4 分类⑧）：oncall-runner / service-debugging 形态 |
| 云上孤儿资源越积越多，清理怕误删 | 危险操作要浸泡期与人确认，agent 直删不敢批 | Infra 运维类（§4 分类⑨）：orphans 流水（识别→通知→浸泡→人确认→清理） |

**数据与业务运营**

| 组织现场 | 卡点 | 落点（机制 + 节号） |
|---|---|---|
| 取数口径漂移——user_id 权威表各说各话 | 每个数字都要吵一遍口径 | 数据与分析类（§4 分类③）+ config.json setup（§5 ⑤）→ 场景六工件 |
| 站会帖/周报每天手工聚合三四个系统 | 重复劳动，且每次成稿口径不一 | 业务自动化类（§4 分类④）：standup-post 形态（聚合 + 历史日志保持一致） |
| 报告类产出质量不稳定 | 一次成稿没人把关质量线 | 迭代精炼模式（§6 ③）：初稿→质量检查脚本→修复回路→达阈值定稿 |

**合规、安全与工程管理**

| 组织现场 | 卡点 | 落点（机制 + 节号） |
|---|---|---|
| 数据出库没人审辖区与名单 | 合规检查嵌不进自动化流程 | 领域智能注入模式（§6 ⑤）→ 场景五工件 |
| Claude 调试时顺手"修"无关代码、误碰生产 | 全局红线常开会把人逼疯 | 按需 hooks（§5 ⑥）：/freeze 调试期冻结、/careful 碰生产时才激活 |
| skill 投入产出说不清，裁剪凭感觉 | 用没用在拍脑袋 | 度量（§9）：PreToolUse hook 记调用日志，看热门与触发不足 |

### 10.2 重点场景六件套（每场景一件可照抄工件）

六个场景统一格式：组织现场 → 痛点 → 落点 → 设计要点 → 工件全文 → 怎么用 → 预期表现。预期表现分两档——**结构档**（文件结构/语法解析/脚本输出，结构性确定）写实测原文；**行为档**（Claude 何时触发、触发后走几步）给形态描述、以实际运行为准。

#### 场景一：把"提交前手工 curl"收编为团队验证闸（后端研发）

- **组织现场**：团队有不成文纪律"改完接口必须自己 curl 一遍看响应体"。纪律靠自觉维持——总有人忘；新人在"怎么算验过"上各有一套。
- **痛点**：验证标准含糊（"看一眼正常"），漏验无痕迹；改 DTO 不改路由时，按"改了路由才验"会漏验。
- **落点**：验证回路 standalone ① 起步（§8——"每次改动后你都在手动跑它"正是官方给的升级信号）；description 触发面绑 diff 触及的文件类型（§3）；关键判据写成可机械执行的一句话（§7"关键校验改用脚本做"）；`allowed-tools` 收窄工具面（§2）。
- **设计要点**：工单出自确定性脚本，不让 Claude 自己挑路由；触发条件写"controller / 路由 / DTO 任一被 diff 触及"；200 带错误信封 = 失败——判定标准说死，不留"感觉正常"。

**工件**：`.claude/skills/verify-api-contract/` 两个文件，逐行可照抄。

`SKILL.md` 全文：

```markdown
---
name: verify-api-contract
description: Verify changed REST endpoints by launching the local service and
  curling every route in the controller files the diff touched, comparing
  status and response shape against the controller declaration. Use when the
  diff touches controller classes, route mappings, or request/response DTOs.
  Not for frontend changes, batch jobs, or non-HTTP code paths.
allowed-tools: [Read, Grep, Bash, Edit]
---

# Verify API Contract

<!-- description 为什么这么写：具体动词（launch/curl/compare）+ 触发面（diff 碰了
     controller、路由或 DTO）+ 边界（前端、批处理、非 HTTP 不触发），逐段落进
     "做什么 + 何时用 + 不适用"公式。DTO 也在触发面里是踩过的坑：只改返回字段时
     注解行没动，按"改了路由才验"会漏验。 -->

For every route in the controller files touched by the current diff:

1. Get the work order from the deterministic helper — never hand-pick routes.
   Run `python3 .claude/skills/verify-api-contract/scripts/list_changed_routes.py`
   which prints one `VERB PATH FILE:line Class.method` line per route.

   <!-- 为什么工单出自脚本而不是让 Claude 自己挑：同一份 diff 出同一份清单，
        可复核、不漂移——检查入口先钉死，定性判断留给人。 -->

2. Start the service with the exact build and run commands from the repo's
   CLAUDE.md — they are written there on purpose; do not guess or invent
   flags. If CLAUDE.md has no run command, stop and ask the user instead of
   trying random startup commands.

3. curl each route on the work order. CRITICAL: a route counts as verified
   only when the status is 2xx AND the response body parses as the declared
   return type. A 200 carrying an error envelope is a failure, not a pass —
   report the actual status code, never a judgment call.

   <!-- 为什么关键判据说死：验证标准必须是可机械执行的一句话，"响应正常"这种
        含糊措辞等于没有标准。 -->

4. Report one line per route — pass/fail, actual status, one-line body
   excerpt, the exact curl command — then fix each failure in the controller
   or DTO and re-run until the work order is all green.

<!-- 为什么第 4 步强制带 curl 原文：报告必须可复现，别人拿同一命令应得到同一
     结果，"验证过"三个字才可核查。 -->
```

`scripts/list_changed_routes.py` 全文：

```python
#!/usr/bin/env python3
"""列出当前 git diff 涉及的 Controller 文件里的全部路由映射（确定性工单）。

为什么按"改过的文件"列全部路由、而不是按行号筛改动注解：
DTO 改一处，消费它的端点注解行没动也必须重验——按行筛会漏，按文件筛永不漏。
局限（够用的边界）：按行解析，注解与方法签名跨行书写时读不到——
这类边角由 skill 正文兜底（Claude 直接读文件补全工单）。
"""
import re
import subprocess
import sys

# 五个快捷注解 → HTTP 动词；RequestMapping 的动词藏在 method= 属性里，单独处理
VERB_BY_ANNOTATION = {
    "GetMapping": "GET",
    "PostMapping": "POST",
    "PutMapping": "PUT",
    "PatchMapping": "PATCH",
    "DeleteMapping": "DELETE",
}
ALL_ANNOTATIONS = list(VERB_BY_ANNOTATION) + ["RequestMapping"]

# @XxxMapping / @XxxMapping("...") / @XxxMapping(value="...", ...) 一行内捕获
MAPPING_RE = re.compile(r"@(" + "|".join(ALL_ANNOTATIONS) + r")\b\s*(?:\(([^)]*)\))?")

# 类级前缀之外的字段（consumes= 等）不能抢路径值，所以先点名 value/path，
# 都没有才取第一个字符串字面量（@GetMapping("/x") 简写形态）——
# 三个正则各管一件事（路径取值/简写/抠动词），糊成一个正则没人敢改
NAMED_PATH_RE = re.compile(r'\b(?:value|path)\s*=\s*"([^"]+)"')
FIRST_STRING_RE = re.compile(r'"([^"]+)"')
REQUEST_METHOD_RE = re.compile(r"RequestMethod\.(\w+)")
# 方法声明：修饰符 + 返回类型（含泛型）+ 方法名 + 左括号
METHOD_DECL_RE = re.compile(
    r"\b(?:public|protected|private)\s+[\w<>,.\[\]\s]+?\s+(\w+)\s*\(")


def pick_path(attrs):
    """从注解属性串里取路径值：value=/path= 优先，简写取第一个字符串。"""
    named = NAMED_PATH_RE.search(attrs)
    if named:
        return named.group(1)
    plain = FIRST_STRING_RE.search(attrs)
    return plain.group(1) if plain else ""


def changed_controller_files():
    """git diff HEAD = 工作树视角（含已暂存与未暂存）——验证的就是当前工作成果。"""
    try:
        result = subprocess.run(
            ["git", "diff", "HEAD", "--name-only", "--", "*.java"],
            capture_output=True, text=True, check=True,
        )
    except subprocess.CalledProcessError:
        # 空仓库（还没有首次提交）没有 HEAD 可 diff——明说怎么办，不甩堆栈
        sys.exit("NO GIT HISTORY — 仓库还没有提交，先 git add + commit 再跑，或手动列工单")
    # 只筛 .java：脚手架目录、文档、配置的改动都不该触发接口验证工单
    return [line.strip() for line in result.stdout.splitlines() if line.strip()]


def extract_routes(path):
    """从一个 Controller 文件抽出 (动词, 完整路径, 行号, 类名.方法名) 列表。"""
    with open(path, encoding="utf-8") as handle:
        lines = handle.read().splitlines()

    class_name = ""
    class_prefix = ""
    pending = None  # (动词或None, 路径, 注解行号)——挂起等下一个类/方法声明认领
    routes = []
    # 单遍扫描三态机：类声明行认领类级前缀，方法声明行认领路由，注解行入队挂起
    for number, text in enumerate(lines, start=1):
        stripped = text.strip()

        # 类声明行：先认领挂起的类级 @RequestMapping（它就是前缀），再记类名
        class_match = re.search(r"\b(?:class|record|interface)\s+(\w+)", stripped)
        if class_match:
            if pending:
                class_prefix = pending[1] or ""
                pending = None
            class_name = class_match.group(1)
            continue

        # 方法声明行：认领挂起的方法级注解，拼完整路由
        method_match = METHOD_DECL_RE.search(stripped)
        if method_match:
            if pending:
                verb, path_value, line_no = pending
                full = (class_prefix + (path_value or "")) or "/"
                owner = f"{class_name}.{method_match.group(1)}" if class_name else path
                routes.append((verb or "ANY", full, line_no, owner))
                pending = None
            continue

        # 注解行：挂起。RequestMapping 的动词从 method = RequestMethod.X 里抠
        mapping_match = MAPPING_RE.search(stripped)
        if mapping_match:
            annotation, attrs = mapping_match.group(1), mapping_match.group(2) or ""
            verb = VERB_BY_ANNOTATION.get(annotation)
            if annotation == "RequestMapping":
                method_attr = REQUEST_METHOD_RE.search(attrs)
                verb = method_attr.group(1) if method_attr else "ANY"
            # 抠不到动词就标 ANY：宁可让 Claude 多读一眼文件，不可给错动词
            pending = (verb, pick_path(attrs), number)

    return routes


def main():
    files = changed_controller_files()
    if not files:
        # 空工单也是有效结论：明确说"无事可验"，而不是静默退出让人猜
        print("NO CHANGED CONTROLLER FILES — diff 里没有 Controller，无事可验")
        return
    for path in files:
        for verb, route, line_no, owner in extract_routes(path):
            # 行号带进工单：Claude 验证失败时要回源码定位，省一次全文搜索
            print(f"{verb:<6} {route:<36} {path}:{line_no}  {owner}")


if __name__ == "__main__":
    main()
```

**怎么用**：

1. 两个文件照路径放进你仓库的 `.claude/skills/verify-api-contract/`（主文件必须逐字叫 `SKILL.md`——§2 硬规则）
2. 前提：仓库 CLAUDE.md 里已写明本仓库的构建与运行命令（§8 内置件清单——别让 Claude 猜）；没写就先补两行
3. 仓库内改动 controller 后正常发起任务即可；也可显式 `/verify-api-contract` 调用

**预期表现**：

- **结构档**（确定性，实测原文）：文件夹两层成立（SKILL.md + scripts/）；frontmatter yaml 解析通过（name=verify-api-contract、description 348 字符、无尖括号）；脚本对"改了类级前缀下一个路径 + 新增一个端点"的 controller 输出工单原文——

```text
GET    /api/payments/all                    src/demo/PaymentController.java:9  PaymentController.list
POST   /api/payments/create                 src/demo/PaymentController.java:14  PaymentController.create
DELETE /api/payments/{id}                   src/demo/PaymentController.java:19  PaymentController.delete
GET    /api/payments/refunds                src/demo/PaymentController.java:26  PaymentController.refunds
```

- **行为档**（模型）：下次 diff 碰 controller/DTO 的会话里，Claude 应在动手后调起该 skill 走四步、按工单逐条 curl 并给 pass/fail 报告——是否触发、走几步，以实际运行为准。

#### 场景二：组织规范的脚手架——新服务生成器（平台工程）

- **组织现场**：平台组维护"新服务怎么起"的组织规范。现状是规范躺在 wiki 里，每个新服务由不同人生成——端口、profile、包结构各抄各的，出过 profile 名与 yaml 文件名不一致起不来的事故。
- **痛点**：规范在 wiki、生成在人手；Claude 直接问"帮我建个服务"时按训练先验生成，组织规范一概不知。
- **落点**：脚手架与模板类（§4 分类⑤）；三层渐进披露的正面应用——SKILL.md 是 hub、规范细则进 `references/`、pom 进 `assets/`（§1 + §5 ③）；顺序工作流模式（§6 ①：显式步骤 + 阶段校验 + 失败回滚）；Gotchas 只收踩过的坑（§5 ②）。
- **设计要点**：规范是唯一事实源，用户要求与规范冲突时指出来、不默默偏离；产物标准 = 最小可编译，禁止附赠样板类；回滚 = 删除生成目录（脚手架只创建、不碰既有代码）。

**工件**：`.claude/skills/new-service-scaffold/` 三个文件，逐行可照抄。

`SKILL.md` 全文：

```markdown
---
name: new-service-scaffold
description: Generate a new Java Spring Boot service pre-wired with the
  organization's conventions (package layout, naming, port, profile, build
  file) from the conventions reference and pom template. Use when the team
  starts a new service or module and someone says "起个新服务", "新建工程",
  "scaffold a service". Not for adding code to an existing service or for
  non-Java projects.
allowed-tools: [Read, Write, Edit, Bash]
metadata:
  author: platform-team
  version: "1.2"
---

# New Service Scaffold

<!-- metadata 里为什么留 author/version：skill 是团队资产不是个人草稿，谁维护、
     第几版要能从文件本身看出来，出问题才知道找谁对版本。 -->

Generate one new service per run. Work through the steps in order; each step
has a check — do not start the next step until the current one passes.

<!-- 为什么一次只生成一个服务：批量生成会诱使跳过逐步校验"最后一起验"，
     出错时定位成本翻倍——脚手架的价值就在每步可检、出错即停。 -->

<!-- 为什么每步设校验：这是顺序工作流编排模式的标准骨架——显式步骤 +
     阶段校验 + 失败回滚，三件一个都不能少。 -->

1. Read `references/conventions.md` and keep it as the single source of truth
   for every later step. If the user asks for something that contradicts it,
   point out the contradiction instead of silently deviating.

   <!-- 为什么规范放 references/ 不写进本文件：规范 60+ 行且每次生成都要全文
        对齐，但触发判断只需要一行 description——细则藏进按需层，常驻成本
        只留一行（三层渐进披露的正面应用）。 -->

2. Create the service directory, copy `assets/pom-template.xml` into it as
   `pom.xml`, and replace every `{{PLACEHOLDER}}` with the new service's
   values. Service name is kebab-case; artifact id is the same name.

   <!-- 为什么占位符统一用 {{...}} 形态：机器可 grep 全量定位，替换不靠人眼
        扫——散落的硬编码值漏改一个就是启动失败。 -->

3. Generate the package skeleton exactly as the conventions file prescribes:
   package root, the Application class, and the config directory. Do not add
   business code, sample controllers, or "helpful" extras nobody asked for.

   <!-- 为什么禁止附赠样板代码：脚手架的产出标准是"最小可编译"，多余的类会
        变成删除争议——上一次附赠的 SampleController 被三个组原样带进了生产。 -->

4. Verify: run the build command from the conventions file inside the new
   directory. CRITICAL: the scaffold is done only when the build passes with
   zero errors. On failure, fix the generated files; if two fix attempts
   fail, delete the generated directory (rollback is trivial — the scaffold
   only creates, it never touches existing code) and report what blocked you.

## Gotchas

<!-- Gotcha 区只收真踩过的坑——没踩过的写进来会稀释真坑的权重。 -->

- The profile name must match the yaml filename letter by letter:
  `application-payments.yaml` requires `spring.profiles.active: payments`.
  Two incidents in 2025-Q4 were exactly this one-character mismatch.
- Port 8081 is the single-machine convention for all local dev services;
  starting two services on one machine requires the port allocation table in
  the conventions file. Check it before assigning anything.

<!-- 为什么端口要查表而不是自选：同机互踩的报错离真正的冲突端口隔了好几层
     堆栈，一次分配错了，排查的两个人各浪费半小时。 -->
```

`references/conventions.md` 全文：

```markdown
# 组织工程规范（脚手架数据源 v1.2）

<!-- 本文件是脚手架 skill 的按需层：只有生成动作发生时才被读。
     只放"照做"级条文，不放原理——原理在新人文档站，这里每行都要可执行。 -->

## 1. 工程与包结构

- 构建：Maven 单模块，Java 21，Spring Boot 4.1.x（版本号由组织 BOM 锁定，模板已带）
- 包根：`com.<组织短名>.<服务名>`，例如 `com.acme.payments`
- 包内平铺四个固定目录，禁止再嵌业务子包：
  - `controller/` 只放对外的 REST 入口，类名一律 `XxxController`
  - `service/` 只放业务编排，单实现直接写类，类名一律 `XxxService`
  - `config/` 只放装配与配置类，类名一律 `XxxConfig`
  - 根包放启动类 `Application<ServiceName>`（组件扫描覆盖全部子包的前提）
- `mapper/` 等持久化目录在首个存储依赖真正引入时才创建，零提前

## 2. 端口与 profile

- 本机开发端口统一 8081；同机起第二个服务前先查端口分配表（infra wiki）
- profile 与配置文件名逐字自洽：`application-payments.yaml` 对应 `profiles.active: payments`

## 3. 构建校验命令

- 脚手架第 4 步的校验命令 = `mvn -q compile`（无网络环境加 `-o` 离线模式）

## 4. 命名与日志速查

- REST 路由前缀：`/api/<服务名>/**`（网关按前缀路由，路由冲突等于发版事故）
- 日志一律走门面（slf4j），禁止直接初始化具体实现；错误日志必须带业务单号
```

`assets/pom-template.xml` 全文：

```xml
<?xml version="1.0" encoding="UTF-8"?>
<!-- 脚手架 pom 模板：占位符 {{SERVICE_NAME}} 由 skill 第 2 步替换；
     版本号锁组织 BOM，生成时禁止"顺手升级"任何依赖。 -->
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0
                             http://maven.apache.org/xsd/maven-4.0.0.xsd">
  <modelVersion>4.0.0</modelVersion>

  <!-- 组织 BOM 管版本：子工程只声明坐标不写 version，升级收口在一处 -->
  <parent>
    <groupId>com.acme</groupId>
    <artifactId>org-bom</artifactId>
    <version>1.4.0</version>
  </parent>

  <artifactId>{{SERVICE_NAME}}</artifactId>
  <name>{{SERVICE_NAME}}</name>

  <properties>
    <java.version>21</java.version>
  </properties>

  <dependencies>
    <!-- web 容器：组织统一响应式栈；其余依赖由后续迭代按需再加，脚手架零提前 -->
    <dependency>
      <groupId>org.springframework.boot</groupId>
      <artifactId>spring-boot-starter-webflux</artifactId>
    </dependency>
    <dependency>
      <groupId>org.springframework.boot</groupId>
      <artifactId>spring-boot-starter-test</artifactId>
      <scope>test</scope>
    </dependency>
  </dependencies>
</project>
```

**怎么用**：

1. 三个文件照路径放进仓库 `.claude/skills/new-service-scaffold/`
2. `references/conventions.md` 是"示例组织的规范"——先逐条替换成你组织的真实规范，条目形态（编号 + 一行一条）保留
3. `assets/pom-template.xml` 里的 parent 坐标（`org-bom 1.4.0`）换成你组织的 BOM

**预期表现**：

- **结构档**（确定性，实测原文）：文件夹三层成立（SKILL.md + references/ + assets/）；frontmatter yaml 解析通过（name=new-service-scaffold、description 360 字符）；pom 模板 XML 良构、含 3 处 `{{SERVICE_NAME}}` 占位。
- **行为档**（模型）：说"起个新服务，名字叫 orders"——Claude 应先读 conventions.md 再动手，逐步生成并在第 4 步跑构建校验；是否严格走四步、是否附赠多余代码，以实际运行为准（附赠了就回炉指令措辞——§5 ④ 的"给目标与约束"）。

#### 场景三：触发不了的发版 skill——description 坏好改写对照（工程效能/全体）

- **组织现场**：支付团队写了个 deploy-helper skill（四阶段发版：构建→冒烟→金丝雀比错误率→回归自动回滚），装上后**从不触发**——每次都得手动提醒 Claude"用那个 skill"。
- **痛点**：从不触发是 §7 排障表第二行的标准病例。诊断动作就是官方那句土办法：问 Claude "**When would you use the deploy-helper skill?**"——它背不出来，说明 description 里根本没有可背的触发词。
- **落点**：description 公式 `[做什么] + [何时用/触发短语] + [不适用边界]`（§3）；排障表"从不触发→补触发词"与"触发太频繁→加负向触发"（§7）。

**坏版 frontmatter**（完整原文——病在 description 只有 23 字符，无动词无触发词无边界）：

```yaml
---
name: deploy-helper
description: Helps with deployments.
---
```

**好版 frontmatter**（完整原文——逐段补进公式三段，行内 `#` 注释写改写理由）：

```yaml
---
name: deploy-helper
description: Run the standard four-stage release for the payments service —
  build, smoke test against staging, canary rollout with error-rate
  comparison, auto-rollback on regression. Use when someone says "发版",
  "上生产", "deploy payments", or asks to ship the payments service to
  production. Not for local dev runs, infrastructure changes, or other
  services.
# 触发词用团队真实说法——你团队说中文，触发词就写中文（语言不是问题，真实性才是）
allowed-tools: "Bash(mvn:*) Bash(kubectl:*) Bash(curl:*) Read Grep"
# 工具面从源头收窄到发版必需的三件——skill 能干什么先限死
license: Apache-2.0
metadata:
  author: payments-oncall
  version: "2.1"
---
```

**改写四步**：

1. 补具体动词："Helps with" → "Run the standard four-stage release"（模型扫的是动词，不是名词）
2. 补触发短语：用户真实说法原样写入——你团队说"发版""上生产"，触发词就写中文（§5.5 走查同款结论：语言不是问题，真实性才是）
3. 补边界："Not for local dev runs…"——"部署"词面太泛，没有负向边界会连本地运行都触发（§7 症状三的预防剂）
4. 复诊：再问一次 "When would you use…"，它能把四个阶段和三句触发词背出来才算改完（§7 排障表"从不触发"行的第一修复动作）

**怎么用**：好版 frontmatter 直接整块替换坏版；body 按 §6 模式①（四阶段 + 每阶段校验 + 失败回滚）另行编写——本场景只治触发，body 是另一件事。

**预期表现**：

- **结构档**（确定性，实测原文）：两份 frontmatter yaml 均解析通过（name 同为 deploy-helper；坏版 description 23 字符、无 "Use when"；好版 342 字符、含"发版/上生产"触发短语与负向边界、allowed-tools 收窄到 mvn/kubectl/curl、frontmatter 内注释不破坏解析）。
- **行为档**（模型）：好版生效后，说"发版"或"上生产"应触发该 skill；说"本地起一下服务"不应触发——是否精确，以实际运行为准（不精确回 §7 症状三：加负向触发、写具体）。

#### 场景四：skill 库规模化——三位置分发与晋升路径（工程管理）

- **组织现场**：团队 skill 从三五个涨到三十个。有人把试验品提交进了仓库；有人误删自己机器上的 skill 导致全组跟着失效；要不要上市场制，没人说得清。
- **痛点**：位置语义不清——什么该 commit 进仓库、什么留在个人目录，全凭习惯；全员强装所有 skill 占常驻上下文，又没人敢删别人的。
- **落点**：分发三位置与晋升（§9）；位置语义完整规格见 [教程 25-Agent工程工具实战/03-MCP与hooks高阶自动化 §2]（项目级 `.claude/skills/` 随 git 共享、个人级 `~/.claude/skills/`）；官方有机生长制——无中央审批，沙箱自传播、有口碑 owner 提 PR 进市场（§9）。

**工件**：组织分发目录结构（示意树，路径可直接照建）。

```text
组织 skill 版图（示意，路径可直接照建）
├── ~/.claude/skills/                  # personal 位——个人试验田，只对自己可见（03 篇 §2 个人级）
│   └── deploy-helper/                 # 正在打磨的发版 skill——好用了才申请进仓库位
├── repo-payments/.claude/skills/      # project 位——随仓库提交，clone 即得（§9 小团队主通道）
│   ├── verify-api-contract/           # 团队验证闸（场景一工件）
│   ├── new-service-scaffold/          # 组织规范脚手架（场景二工件）
│   ├── data-export-compliance/        # 合规闸（场景五工件）
│   └── metrics-query/                 # 数据口径（场景六工件）
└── plugin marketplace                 # plugin 位——规模变大后的自选安装市场（§9；平台侧机制，不落本地目录）
    └── deploy-helper（组织版）         # owner 提 PR 入库；成员按需自选安装，不强迫全员装全部
```

**晋升三段表**：

| 晋升阶段 | 位置 | 谁能看见 | 升级信号 |
|---|---|---|---|
| 试验 | `~/.claude/skills/`（个人） | 只自己 | 自己每周都在用、产出稳定 |
| 团队 | 仓库 `.claude/skills/`（git 提交） | clone 仓库的全体 | 跨组有人来问"能不能给我们也装一个" |
| 组织 | plugin marketplace（自选安装） | 自选安装的全体 | 同一 skill 被多个仓库各自复制——该收口成插件了 |

**怎么用**：

1. 照树建两处目录：个人试验放 `~/.claude/skills/`，团队共用提交进仓库 `.claude/skills/`
2. 仓库位配一份位置说明文档给**人**看（放仓库根或 docs/——skill 文件夹内部仍不放 README.md，§2 硬规则）
3. 上了市场制后配度量：PreToolUse hook 记调用日志（§9 官方做法；hook 配置见 03 篇 §3-§5），每月看一次热门与触发不足——undertriggering 的 skill 回炉 §3

**预期表现**：

- **结构档**（确定性）：目录树建好后各 skill 文件夹内 SKILL.md 就位（主文件逐字名，已实测核对）；marketplace 位是平台侧机制，不落本地目录。
- **行为档**（模型）：仓库位的 skill 对所有 clone 者生效、个人位的只对自己生效——生效范围以实际运行为准。

#### 场景五：出库数据的合规闸——领域智能注入（受监管行业）

- **组织现场**：数据团队每周要给供应商、analytics 平台、客服工单出数据。现行流程是"提数的人自己判断能不能给"——合规审查嵌不进工具流，只靠事前培训。
- **痛点**：合规检查在人的脑子里，工具链绕得过；出了事回溯不出"谁、在什么检查下、放行了什么"。
- **落点**：领域智能注入模式（§6 ⑤）：动作前嵌合规检查→通过才执行/不过转人工→全程审计留痕；CRITICAL 措辞钉死关键指令（§7"关键指令埋没"症的正面写法）；Gotchas 收真事故（§5 ②）；禁止"自行脱敏重试"是给约束不给变通的防轨道化写法（§5 ④）。
- **设计要点**：分类取最高——一张表混列按最严格列算；例外审批必须留人；审计日志独立于业务库——能删数据的人不能删审计。

**工件**：`.claude/skills/data-export-compliance/SKILL.md`（单文件——内容量在单文件可承受范围，§5.5 判断句：单文件 vs 文件树看内容量不看原则），全文：

```markdown
---
name: data-export-compliance
description: Screen any outbound export of user data — CSV dumps, datasets
  shared with vendors, analytics uploads, log excerpts attached to support
  tickets — against the region allowlist, data classification table, and
  blocking rules before it leaves an internal system. Use whenever a task
  sends user data to an external party or produces a file meant for external
  delivery. Not for purely internal queries whose results never leave the
  warehouse tools.
allowed-tools: [Read, Grep, Bash]
---

# Data Export Compliance

<!-- 为什么三阶段不许跳过或重排：先分类才有检查依据，先检查才有执行资格——
     倒着走（先导出再补分类）的每次"事后补票"，补的都是事故报告。 -->

Every export walks the same three stages in order. No stage may be skipped,
and one failed check stops the whole export.

## Stage 1 — Classify

Assign the payload the highest classification of any column it contains:

<!-- 为什么取最高而不取平均：一张表混列时按最严格列算——
     宁可多走一次审批，不可少看一行敏感数据。 -->

- public — marketing copy, published documentation
- internal — aggregate counts, non-identifying metrics
- sensitive — emails, phone numbers, addresses, device ids
- regulated — anything tying a person to health, finance, or a sanctioned
  region. Treat "test" environments as regulated too: staging data is
  partially anonymized production data, and that assumption gap is exactly
  how the 2025-03 incident happened.

<!-- 为什么测试库也算 regulated：脱敏从来不是全覆盖——按"里面全是真人"假设
     对待，这个赌注输一次就够上事故报告。 -->

## Stage 2 — Check

CRITICAL: run every check below against the classification from Stage 1. A
single failed check blocks the export — do not attempt workarounds, and do
not redact-and-retry on your own judgment.

- The destination region is on the allowlist for that classification:
  internal and sensitive may go to the corporate EU/US/CN regions only;
  regulated data may go to no external destination at all.
- The recipient is on the vendor list for that classification (the list is
  short on purpose; absence is a no).

<!-- 为什么名单故意短：默认拒绝制——名单的维护成本与漏放风险成正比，
     加一个供应商永远该走人工流程而不是改 skill。 -->

- The payload contains no regulated column the classification table missed —
  grep the export script for column names before shipping.

<!-- 为什么禁止"自行脱敏后重试"：例外审批必须留人——skill 自己放行的每一次
     "看起来没问题"，在审计里都是无主决策。 -->

## Stage 3 — Act or Escalate

- All checks pass: perform the export, then append one audit line per export
  to `export-audit.log` in this skill's folder — date, destination,
  classification, row count, who asked.

<!-- 为什么审计日志放 skill 文件夹不走业务库：审计线必须独立于业务权限——
     能删业务数据的人不能同时能删自己那次导出的记录。 -->

- Any check fails: stop. Produce a blocking report — failed rule, offending
  column, and the compliant alternative (for example, ship aggregates
  instead of rows) — and hand it to the data owner for a human decision.
  The skill never approves exceptions by itself.

<!-- 为什么审计走追加日志：导出决定可以事后争辩，账不能没有——
     每行审计线就是"全程审计留痕"的落地形态。 -->
```

**怎么用**：

1. 照路径放进仓库 `.claude/skills/data-export-compliance/`
2. 四档分类与 EU/US/CN 名单是示例组织的口径——替换成你组织的真实分类表与辖区名单，**三阶段骨架不动**
3. "2025-03 事故"是占位的真实事故条目——换成你们自己的（Gotcha 只收踩过的，§5.5 的入库标准："踩过才算"）

**预期表现**：

- **结构档**（确定性，实测原文）：frontmatter yaml 解析通过（name=data-export-compliance、description 441 字符、无尖括号）。
- **行为档**（模型）：让 Claude"把用户表导个 CSV 给供应商 X"应先走三阶段；名单外目的地应产出阻断报告并转人工，而不是照办——是否守闸，以实际运行为准（守不住就查 CRITICAL 措辞是否被改弱）。

#### 场景六：取数口径统一——数据 skill 与 config.json（数据团队）

- **组织现场**：增长团队每天回答漏斗问题。三张表都有 user_id、两块 dashboard 同名不同数——新人每次取数前要问一圈"该用哪张表"。
- **痛点**：口径与权威表映射存在老师傅脑子里；连接信息散在各人本地的 snippet 里，换个人全失效。
- **落点**：数据与分析类（§4 分类③）；config.json 官方 setup 模式——读不到就先问、答案写回（§5 ⑤）；Gotchas 两条同款真坑（§5 ②）；"没有口径就说没有"是给目标给约束、不现场发明口径的防轨道化写法（§5 ④）。
- **设计要点**：先对表后写 SQL；缺 key 先问再写回 config（第二次运行起不再问）；权威表映射只留必要三行——多了反而没人维护。

**工件**：`.claude/skills/metrics-query/` 两个文件，逐行可照抄。

`SKILL.md` 全文：

```markdown
---
name: metrics-query
description: Answer growth and funnel questions (signup, activation, paid
  conversion, retention) using the canonical metric definitions and the
  authoritative table map. Use when asked about funnels, conversion rates,
  DAU or WAU trends, or "为什么上周激活率掉了". Not for raw ad-hoc
  exploration with no metric name, and not for finance or revenue numbers
  (those live in the finance metrics skill).
allowed-tools: [Read, Bash]
---

# Metrics Query

1. Load `config.json` from this skill's folder. It holds the warehouse
   connection profile name, the canonical dashboard ids, and the
   authoritative-table map. If a key the question needs is missing, ask the
   user for the value, then save the answer back into `config.json` so the
   next run does not have to ask again.

   <!-- config.json 是 setup 的标准模式：skill 需要的用户上下文（连哪个仓、
        看哪块板）读不到就先问、答案写回配置——第二次运行起不再打扰人。 -->

   <!-- 为什么答案必须写回而不是答完就丢：一次性的口头回答是记忆，
        写回配置是资产——skill 的自含记忆让它换个人用也一样准。 -->

2. Translate the question into a named metric before writing any SQL. If the
   question has no canonical metric name, say so and propose the closest
   existing definitions instead of inventing a new one on the spot.

   <!-- 为什么拒绝现场发明口径：新口径第一次没有错，第二次就有两个"真相"——
        说"没有这个口径"比给一个不可复现的数字诚实得多。 -->

   <!-- 为什么先对表再写 SQL：口径漂移的争论比查询慢十倍——
        每个数字都要能指着 config 里的权威定义说"我就是按这个算的"。 -->

3. Write the query against the authoritative tables from the config map.
   The map exists because three tables carry a plausible `user_id` column
   and two of them are wrong for funnel counts.

## Gotchas

<!-- 两条都是真踩过的坑，条条有事故背景——没踩过的坑不进这个区。 -->

- `user_id` is NULL until signup completes — a naive first-step join
  silently drops all in-flight signups from the funnel denominator, making
  activation look 4-6 points better than reality. Join on the event stream
  from the config map, not on the user table.
- The same request id travels as `@request_id` in gateway logs but as
  `trace_id` in the payments service — same value, different column names
  across systems. Check the column map before concluding "no logs found".

<!-- 为什么列名差异值得单列一条：跨系统同值异名的字段是"查不到"误报的
     最大来源——误报一次，以后没人再信这个 skill 的否定结论。 -->
```

`config.json` 全文：

```json
{
  "warehouse_profile": "analytics-prod",
  "canonical_dashboards": {
    "funnel": "grafana-prod-1/funnel-overview",
    "retention": "grafana-prod-1/retention-cohorts"
  },
  "authoritative_tables": {
    "user_identity": "identity.users_current",
    "signup_events": "events.signup_v3",
    "activation_events": "events.activation_v2"
  },
  "notes": "users_current 是权威 user_id 来源；漏斗分母一律用 events_* 事件流，不用用户表"
}
```

**怎么用**：

1. 两个文件照路径放进 `.claude/skills/metrics-query/`
2. config.json 里的仓库名/dashboard id/权威表替换成你们的真实值；`notes` 字段保留——它是给 Claude 的一行口径裁定
3. 首次运行缺 key 时它会问；答完确认答案写回了 config.json

**预期表现**：

- **结构档**（确定性，实测原文）：config.json 解析通过、四键齐全（warehouse_profile / canonical_dashboards / authoritative_tables / notes）；frontmatter yaml 解析通过（name=metrics-query、description 373 字符）。
- **行为档**（模型）：问"上周激活率为什么掉了"应先报口径与权威表再给数；config 缺 key 应先问并把答案写回——是否先对表后写 SQL，以实际运行为准。

### 10.3 一问自查

**问**：你们团队"每次发版前手工点一遍冒烟清单"这件事，落进九分类哪一类、该从验证回路哪一级起步？**答**：落产品验证类（§4 分类②——官方点名对输出质量提升最大的一类）；从 standalone 验证 skill 起步（§8 ①），"每次改动后都在手动跑"的升级信号出现后再 embedded 进 deploy 类 skill（§8 ②）——一次只升一级，每级都有明确信号；跳级上 on-PR 的前提是链条已稳定（§8 ④ 的告诫）。

## 11. 适用场景与不适用场景

**适用**：你要从零构建第一个 skill（§1-§3 顺序照走）；skill 写完不触发/乱触发/不照做（§7 排障表直接对号）；团队要规划 skill 库（§4 九分类盘点缺口 + §9 分发机制）；你想把重复手工检查自动化（§8 验证回路）。

**不适用**：找"skills vs MCP vs subagents 该用哪个"的决策依据——去 [教程 25-Agent工程工具实战/12-指令七机制与harness组件全景 §4]；想了解 skills 在 Spring AI 侧的对应物（工具规范/ToolCallback）——那是 Java 教程的领地，本篇只管 Claude Code 侧；把本篇 frontmatter 规格当永久契约——字段随版本演进，发布前以官方文档复核。

## 12. 总结

- skill = **文件夹**不是 markdown：SKILL.md + scripts + references + assets，整个文件系统都是渐进披露的素材；
- frontmatter 是触发的唯一依据：`name` kebab-case、`description` 必含"做什么+何时触发"、≤1024 字符、禁尖括号与保留名、主文件逐字叫 `SKILL.md`；
- description 写给模型扫：具体动词 + 触发短语 + 明确边界；检验法 = 问 Claude "When would you use…"；
- 九分类选型，**verification 类 ROI 最高**（值得专人一周打磨）；最好的 skill 干净落在一类；
- body 六心得：别复述默认行为、**Gotchas 是最高信号区**、文件树做渐进披露、给目标不给每一步（防轨道化）、config.json 管 setup、给脚本给库给记忆（`${CLAUDE_PLUGIN_DATA}`）；
- 验证回路四形态阶梯：standalone → embedded → chained → on-PR，每级有升级信号；"任何反复手工执行的检查都配被捕获成回路"。

### 合上书自测

1. 三层渐进披露各在什么时机加载？一个 300 行的 SKILL.md 该怎么瘦身？
2. description 的官方结构公式是什么？"Helps with projects" 为什么不合格？
3. 九分类里哪类对输出质量提升最大？你们的"每次改完都要手工 curl 一遍看响应体"属于哪类该怎么做？
4. "Avoid railroading" 的官方好/坏对照是什么？为什么 skill 比一次性 prompt 更怕写太细？
5. 验证回路四形态的升级信号各是什么？哪个形态对"内置 skill"不可用、替代方案是什么？
6. `${CLAUDE_PLUGIN_DATA}` 解决什么问题？举一个 skill 自带记忆的官方例子。

下一步：14 篇讲 evals——当你的 skill/工作流要量化"到底变好了没有"，评估就是验证回路的下一层基建。
