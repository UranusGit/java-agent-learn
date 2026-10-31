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

## 10. 适用场景与不适用场景

**适用**：你要从零构建第一个 skill（§1-§3 顺序照走）；skill 写完不触发/乱触发/不照做（§7 排障表直接对号）；团队要规划 skill 库（§4 九分类盘点缺口 + §9 分发机制）；你想把重复手工检查自动化（§8 验证回路）。

**不适用**：找"skills vs MCP vs subagents 该用哪个"的决策依据——去 [教程 25-Agent工程工具实战/12-指令七机制与harness组件全景 §4]；想了解 skills 在 Spring AI 侧的对应物（工具规范/ToolCallback）——那是 Java 教程的领地，本篇只管 Claude Code 侧；把本篇 frontmatter 规格当永久契约——字段随版本演进，发布前以官方文档复核。

## 11. 总结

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
