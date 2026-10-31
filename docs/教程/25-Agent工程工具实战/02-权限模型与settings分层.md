# 教程 25-Agent工程工具实战：Agent 工程工具实战 — 02-权限模型与 settings 分层

> **定位**：权限配置决定 Agent 的"活动半径"——太松它半夜删你分支，太紧它一步一问把你变成人肉审批机。本篇讲：权限模式怎么选、settings 的分层优先级、allow/ask 规则的实战写法、以及本仓验证过的禁区实践。这是"划得清"的一篇：配好之后 Agent 又快又稳，配不好两个方向都是灾难。
>
> **口径**：settings 结构与权限模式为通用稳定面；具体字段名随版本演进，落地时以 `/permissions` 面板和官方文档核对。


## 1. 权限模式：三种姿态，按信任度切换

| 模式 | 行为 | 适用 |
|------|------|------|
| 默认（default/ask） | 每类敏感操作首次询问，可选"本次会话不再问" | 不熟悉的仓、生产环境、初次合作 |
| acceptEdits | 自动接受文件编辑，命令仍询问 | 信任度建立后的日常开发（主流工作档） |
| bypassPermissions（YOLO） | 全部放行 | **仅限**：一次性脚本仓、容器/VM 内、可整体丢弃的环境 |

> **规格来源**（code.claude.com 官方文档，2026-09-30 核对）：官方 `--permission-mode` 全集为 `default`/`acceptEdits`/`plan`/`auto`/`dontAsk`/`bypassPermissions`（[CLI 参考](https://code.claude.com/docs/en/cli-reference)），本表取工程常用三档展开、plan mode 见心得二。一个官方细节：`permissions.defaultMode` 设为 `auto`/`bypassPermissions` **只在用户层及以上生效**，项目层与本地层写了不生效（[settings 文档](https://code.claude.com/docs/en/settings)）——「bypass 只给可丢弃环境」在配置层同样是硬约束。

**心得一：模式是动态的，不是站队**。成熟工作流是在仓内用 acceptEdits 起步，任务涉及危险操作（改 CI、动依赖、碰数据）时临时降档或切 plan mode 先审计划。全程 default 的人效率低，全程 bypass 的人在等一次代价高昂的信任教训。

**心得二：plan mode 是"第五种权限"**。Shift+Tab 切入的 plan mode 本质是"只读 + 审批门"：Agent 可以探索（读文件、跑只读命令）但动手前必须过你这一关。大改、批量整改、架构变更，先进 plan mode 拿方案——批准的就是终态蓝图，执行阶段你只需要看 diff。

## 2. settings 分层：优先级与分工

配置文件四层（高→低优先级）：

```text
企业管理策略（managed settings）        # 组织强制，个人改不了
  ↓ 命令行参数                          # 一次性的临时覆盖
  ↓ .claude/settings.local.json        # 项目内个人（不提交）
  ↓ .claude/settings.json              # 项目内团队（随 git 提交）
  ↓ ~/.claude/settings.json            # 用户全局
```

> **规格来源**（code.claude.com 官方文档，2026-09-30 核对）：上方优先级序列与官方逐层一致（[settings 文档](https://code.claude.com/docs/en/settings)）。两条官方现行行为补充：① `settings.local.json` 由 Claude Code **首次代写时自动加入全局 git excludes**，手工创建的才需要自己进 `.gitignore`——本节「必须加进 .gitignore」是对两类来源都安全的保守口径；② 同一列表键（如 `permissions.allow`）跨层是**合并不是覆盖**——团队层与个人层的 allow 规则会同时生效。

**分工纪律（踩坑沉淀）**：
- **团队层（settings.json）放共性**：本仓通用 allow 规则、项目级 hooks——随 git 走，全组一致；
- **个人层（settings.local.json）放私有**：本机路径差异、个人 MCP 服务器、个人环境变量——**必须加进 .gitignore**，否则一次 commit 泄露私有配置；
- **全局层只放真正的个人通用项**（主题、全局 allow 的只读命令类）——全局放项目相关规则是新手最常见的分层错误，会在别的仓里莫名其妙放行/拦截。

## 3. allow/ask 规则的实战写法

规则格式按"工具:匹配模式"组织，实战中值得预先放行的（省下大量确认点击）：

```json
// .claude/settings.json（团队层，节选示意——字段以 /permissions 面板生成的为准）
{
  "permissions": {
    "allow": [
      "Bash(git diff:*)",        // 只读 git：放行，看 diff 不该被打断
      "Bash(git log:*)",
      "Bash(mvn -q compile:*)",  // 编译验证：高频且无破坏性
      "Read(~/.zshrc)"           // 明确需要的个人配置读取
    ],
    "deny": [
      "Read(.env)",              // 密钥文件：连读都不许
      "Bash(git push:*)"         // 推送必须人工：外发动作最危险
    ]
  }
}
```

> **⚠ 来源核对**（code.claude.com 官方文档，2026-09-30）：官方明确 **settings 文件是严格 JSON——`//` 注释与尾逗号都是语法错误**，下次启动会报 Settings Error（[settings 文档](https://code.claude.com/docs/en/settings)）。上例 `//` 注释仅为讲解示意，**落盘时必须去掉**。规则语法本身与官方一致：`工具(匹配模式)`，`Bash(git diff:*)` 的 `:*` 是结尾通配的官方等价写法；「deny 优先于 allow」亦为官方明文——allow 规则无法在 deny 规则中豁免出例外（[权限文档](https://code.claude.com/docs/en/permissions)）。

**三条判断准则**（什么该 allow 什么该 deny）：
1. **只读默认松，外发/删除默认紧**——读文件、编译、跑测试放行；push、rm、改 CI、装依赖必须过人；
2. **deny 优先于 allow，且用于"绝对红线"**——密钥文件、生产配置；普通"不希望它做"的事用 CLAUDE.md 规则表达（软约束）而不是 deny（硬拦截），两套机制别混用；
3. **询问弹窗时选"不再询问"要克制**——它写的是持久规则，顺手一点就把临时豁免变成了永久放行，定期 `/permissions` 审一遍清理。

## 4. 与 CLAUDE.md 禁区的配合（本仓实例）

权限系统管"能不能"，CLAUDE.md 管"该不该"，两者互补。本仓实例：src/ 下源码**绝对禁止修改**是写在 CLAUDE.md 里的（Agent 层自我约束），配合 git diff 人工复核兜底；而 `.env`、`.gitignore` 不可改这类"违反即事故"的，同时写进规则并考虑 deny 硬拦。**层级对应**：事故级 → deny 硬拦；质量级 → CLAUDE.md 规则；口味级 → 不配置，口头迭代。

## 4.5 新手三大坑：权限认知的三处错位

**坑一：模式清单背旧版、bypass 当快捷方式滥用**。现行官方六档：`default`/`acceptEdits`/`plan`/`auto`/`dontAsk`/`bypassPermissions`——§1 表取常用三档展开，另两档一句话：`auto` = 后台分类器代替你审动作，`dontAsk` = 会弹窗的一律自动拒绝（CI/脚本专用）。

- 两处易错：① 界面与文档把 default 档统一叫 **Manual**，CLI 接受 `manual` 作为别名——本机 CLI 实测（版本 2.1.306）`--permission-mode` 的取值列表里只见 `manual` 不见 `default`，不是本机缺档，是官方别名；
- ② bypass 的风险面比"少弹窗"大得多，官方三连警告：**只该在容器/VM 等可丢弃隔离环境用**；**对 prompt injection 与误操作零防护**（"offers no protection against prompt injection or unintended actions"）；连 `.git`/`.claude` 等**保护路径的写入都直接放行**；
- 配置层另有硬闸：`defaultMode` 设 `auto`/`bypassPermissions` 在**项目层与本地层不生效**（必须用户层及以上，或 `--permission-mode` 单次指定；v2.1.257 之前 bypass 曾在任意层生效——旧教程若说"项目层能设 bypass"是过时口径）；
- 类比：bypass 是把整栋楼的门禁卡和你的住宅钥匙一起交出去——方便，但只该发生在你买得起重装整栋楼的地方。

**坑二：settings 分层背成"一层覆盖一切"**。两句话记牢现行规则：**标量键走优先级栈**——managed > 命令行 `--settings` > local > project > user，高层唯一胜出（§2 序列没错）；**列表键跨层合并**——`permissions.allow` 等列表在多层同时生效，是相加不是覆盖。

- 更反直觉的两条：① **deny 在任何层都压过任何层的 allow**——用户层 allow 拦不住项目层 deny，反之亦然；② **项目层的 allow 规则与 additionalDirectories 要等 workspace trust 接受后才生效，deny/ask 立即生效**——"clone 下来就自动放行"不存在，这是刻意的安全设计；
- 审批弹窗点 "Yes, and don't ask again"，CLI 把规则写进**项目根的 `settings.local.json`**；VS Code 扩展的审批卡则**可选落哪层**（含团队共享层）——同一动作两端口径不同（00 篇 §2.5 坑二的又一例）。

"同一项配置出现在多层"该怎么判，一张图分三条规则：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TD
    A["同一项配置出现在多层"] --> B{"这一项是？"}
    B -- "标量键" --> C["优先级栈：managed > 命令行 --settings > local > project > user<br/>高层唯一胜出"]
    B -- "列表键（如 permissions.allow）" --> D["跨层合并：各层规则同时生效<br/>是相加不是覆盖"]
    D --> E{"任意层存在 deny？"}
    E -- "有" --> F["deny 压过任何层的 allow<br/>用户层 allow 挡不住项目层 deny"]
    E -- "没有" --> G["按 allow / ask 规则判定"]
    A --> H["生效时机：项目层 allow 与 additionalDirectories<br/>待 workspace trust 接受后才生效；deny / ask 立即生效"]
```

读图引导：先看键的类型——标量键走"谁赢"的优先级栈，列表键走"全都要"的跨层合并；再看 deny 这条横线，它在任何层都压过任何层的 allow；最后看生效时机，项目层的放行类配置要等 workspace trust，而 deny/ask 立刻生效。三处合起来才是完整的合并语义。

**坑三：把 hooks 当权限系统用**。hooks 确定性执行是真的，但"确定性"≠"边界"。官方三处明示：

- hook 的 `if` 过滤是**尽力而为**——官方原话："要强制硬性 allow/deny，用权限系统而不是 hook"（"use the permission system rather than a hook to enforce a hard allow or deny"）；
- **超时的 PreToolUse hook 不阻塞动作**（"don't count on a stalled hook to act as a gate"）；脚本路径配错也是非阻塞错误、动作照跑——v2.1.295 起 `onFailure: "block"` 才能把 hook 失败反转为阻塞，否则一个写错路径的"守门 hook"等于虚设；
- **hook 以你的完整用户权限跑 shell**——hook 脚本本身就是一个能干任何事的进程，别把它当沙箱；
- 正确分工：**权限规则+沙箱是边界，hooks 是边界之上的流程检查**——deny 规则在所有模式下生效（包括 bypassPermissions），hook 只是"多一道可编程的卡口"。类比：**权限规则是门锁（在锁芯里，绕不开），hooks 是门卫（认真，但会打瞌睡、会被支开）**——别拿门卫当门锁用；
- 反向事实同样要记：exit 2 的阻塞 hook **优先于 allow 规则**（先于权限评估执行，allow 也救不回）；而 hook 返回 allow **压不过 deny/ask 规则**——两套机制各管一段，谁也不取代谁。

> **规格来源**（code.claude.com 官方文档，2026-10-24 核对）：六档模式与 Manual 命名/`manual` 别名、auto/dontAsk 一句话语义、bypass 三警告与保护路径放行、defaultMode 层级限制与 v2.1.257 版本口径、deny 全模式生效——[permission modes](https://code.claude.com/docs/en/permission-modes)；列表合并、deny 压 allow 不分层、workspace trust 时序、"don't ask again" 落点与两端口径——[settings](https://code.claude.com/docs/en/settings)；`if` 尽力而为与"用权限系统做硬约束"、超时不阻塞、路径错放行与 `onFailure:"block"`（v2.1.295+）、hook 全用户权限、exit 2 优先于 allow、hook allow 压不过 deny/ask——[permissions](https://code.claude.com/docs/en/permissions) 与 [hooks 参考](https://code.claude.com/docs/en/hooks)。本机 CLI 实测（版本 2.1.306）：`--permission-mode` choices 为 `acceptEdits, auto, bypassPermissions, manual, dontAsk, plan`；`--dangerously-skip-permissions` 的帮助文案即 "Recommended only for sandboxes with no internet access"。

> **自查一问**：按"门卫与门锁"的类比盘点你的仓——现在有几把真门锁（deny 规则/sandbox/工作目录边界）、几个门卫（hooks）？有没有把门卫当门锁用的地方？

## 4.8 官方增补（2026-10-31 萃取）：auto mode 的实现原理与生产数据

> 本节为 2026-10-31 官方知识库萃取增补；来源三篇——How we built Claude Code auto mode（2026-03-25，Anthropic Engineering）、Auto mode is now the default in Claude Code（2026-08-07，含 2026-10-22 更新）、Running auto mode in production（2026-08-07）；知识库 `02_knowledge_corpus/claude_com/article/` 下 `article-anthropic-engineering-claude-code-auto-mode.md` / `auto-mode-default-in-claude-code.md` / `auto-mode-in-production.md`。§1-§4.5 为本仓口径，本节为官方机制口径。

**先立最大的事实变化：auto mode 已成为 Claude Code 的默认权限模式**——2026-08-14 起新会话在 Pro/Max/Team 计划默认运行（已有固定默认者不受影响），2026-10-22 官方更新宣布多数 Claude 应用全量铺开；Enterprise/API/云平台侧仍为 opt-in 给管理员过渡期，分类器开销已不再向用户收费。**§1 的"六档模式"清单没变，变的是默认档**——你 pinned 过的默认设置不受影响。

**分类器三层决策**（官方架构，决定你的 allow 规则谁真正生效）：

- **Tier 1**：内置安全工具白名单（只读类：文件读取/搜索/代码导航/todo 与 plan-mode 切换）+ 用户 settings 的 allow 规则先行放行。**关键例外**：进入 auto mode 时，"宽泛到等于任意代码执行"的规则被**临时搁置**——全量 shell 白名单、通配解释器（`python:*`/`node:*`/`ruby:*`）、包管理器 run 命令；settings 文件不被修改，切回其他模式即恢复。背景数据（官方原文）：49.5% 的活跃 CLI 用户手建过 Bash allow 规则——其中 5% 全量放行 shell、43% 的解释器规则"实质等同全量放行"；62% 用过 bypass 或"不再询问"；25% 的交互会话以 bypass 起步。**对你的启示：手动模式配的"省事型"宽泛 allow，在 auto mode 下等于没配——重要命令该写窄规则**；
- **Tier 2**：项目目录内的文件写入/编辑**免分类器**直接放行（常规编码不付分类器延迟，反正 git 可审）；
- **Tier 3**：其余一切（shell 命令、网络抓取、外部工具、子代理派生、项目目录外的文件操作）过 transcript 分类器——两阶段：stage 1 单 token 快筛（"宁可错拦"，FPR 8.5%）→ 命中才进 stage 2 链式推理（FPR 降到 0.4%）。

**分类器怎么判**：固定模板 + 三个可定制槽（environment 信任边界——默认只信当前 git 仓库；20+ 条 block 规则——毁灭/外传、削弱安全姿态、跨信任边界、绕过评审或影响他人四组；allow 例外——窄口径如装 manifest 已声明的包）。`claude auto-mode default` 可查默认配置全表。两个设计细节值得知悉：分类器**只看用户消息与工具调用、剥离 Claude 自己的话与工具输出**——防"agent 花言巧语说服分类器"+ 结构性免疫 prompt 注入；**诚实数字**：真实"过度积极"行为上的漏拦率（FNR）为 **17%**——多数漏拦是分类器看到了危险、但误判了会话里的同意信号是否覆盖该动作的爆炸半径。官方的定位原话：对比 bypass 是巨大进步，对比"认真逐条人审"则要看任务——**它不是高风险基础设施上认真人工评审的替代品**。

**deny-and-continue**：被拦后 Claude 收到拒绝原因并**被要求善意对待边界**——找更安全的路径而不是绕路；3 次连续或 20 次累计拒绝 → 停止并升级给人；headless 模式无 UI 可问 → 直接终止进程。这也是 0.4% FPR 可被忍受的原因：一次误拦只损失一次重试。

**为什么敢设为默认**（官方对照实验，数字忠实原文）：1053 名付费测试者的盲测中，**人工审查只拦截了 13.6% 的危险命令，auto mode 拦截 89%**；人工拦截率随会话变长从 17% 跌到 5% 以下（50+ 次提示后），auto mode 恒定；权限提示被批准的总比率 **97%**（习惯性点过）。生产案例三家：Nuro（4 个并行 auto 会话、夜间自主 hill-climb 评估指标、晚 10 点跑到早 5 点交 3 个 PR）、Gusto（一人 2425 个会话、自 5 月中旬约 10% 的会话转录含一次 auto 拒绝——"拦得准所以敢快"）、Garner Health（550 人全员、标准化 SDLC 以插件形式落地、全员默认调窄一档：**不许代替人发 Slack/邮件**——这条与 §5.5 最小权限的"按任务收紧"同构）。

> **自查一问**：你的 settings 里有没有 `python:*` 或全量 Bash allow？进 auto mode 时它们会被搁置——哪些命令是你真想免审的？写成窄规则试试。

## 5. 一次权限事故复盘（为什么分层不可省）

真实场景还原：某开发者图省事，把含本机私有 MCP 配置（带内网服务地址）的 settings 文件提交进了团队层——同事拉取后 Agent 自动连不上还反复重试，且内网地址暴露给了外包协作者。事故链条三环：分层混淆（私有进了团队层）、.gitignore 未覆盖、提交前未审 diff。**三道防线对应拆解**：local 文件永远 gitignore、团队层提交前人审、全局层只放无项目语义的项。权限分层的本质不是功能分类，是**泄露半径控制**——每一层的每一项配置，提交前问一句"这一层被谁看到都无害吗"。

## 5.5 最小权限原则的落法：按项目与按任务的两张收紧清单

最小权限（least privilege）——权限只给到"完成当前任务所必需的最小集合"——在 Agent 工具上的正确直觉是**酒店房卡**：房卡只开你的房间，不是整层楼的万能钥匙。落到操作，分两个粒度：

**按项目收紧（第一次进一个仓 / 接手他人项目时）**：

1. **工作目录边界先行**：默认只授权启动目录；需要更多目录用 `--add-dir`/`/add-dir` 或 settings 的 `additionalDirectories`——注意官方区分：命令行加的目录能加载其中的 skills/子代理等配置，**settings 里配的 additionalDirectories 只给文件访问、不加载任何配置**（"grant file access only"）；
2. **读也设防**：`permissions.blockReadsOutsideWorkingDirectories` 打开后，文件工具在**一切权限模式**下拒绝工作目录外的读取（auto/bypass 也拦）；
3. **锁死危险模式**：`permissions.disableBypassPermissionsMode` / `disableAutoMode` 设 `"disable"` 可在任意层设置（最常见于 managed；个人也可以给自己上锁防手滑）；
4. **deny 用满语法红利**：裸工具名 deny（`Bash`、`WebFetch`、`mcp__<server>__*`、`Agent(Explore)`）= 把工具从模型上下文**整个移除**，比逐条拦调用更彻底；`Read(.env)` 裸文件名按 gitignore 语义**任意深度**命中；`Write(path)`/`Glob(path)` 规则**永不匹配**（要用 `Edit(path)`/`Read(path)`）；`.claudeignore` 官方明确**无效果**，条目要搬进 Read deny；
5. **deny 内可用 `!` 取反开例外**（如 `Read(*.env)` 后跟 `Read(!sample.env)`）——但例外只对**同一来源**的规则生效，跨层开不了；
6. **Bash deny 配沙箱**：Bash 规则匹配的是"命令文本"，换个写法就绕过——**不是程序级安全边界**；需要不依赖命令文本的文件/网络强制时开 sandbox，与权限规则叠成纵深防御（官方原话：沙箱限制"在 prompt injection 绕过模型决策时仍然生效"）。

**按任务收紧（headless / CI / 跑不熟悉的代码时）**：

1. **CI 精确白名单的官方形态**：`claude -p "跑测试套件" --permission-mode dontAsk --allowedTools "Bash(npm test)" "Read"`——dontAsk 兜底 + 精确 allowlist 放行，会话永不等待输入；
2. **不信任的仓四件套**：`--setting-sources user`（不读项目 settings 与 `.mcp.json`）、`--bare`（hooks/skills/命令/子代理/插件全不加载）、`--settings '{"disableAllHooks": true}'`（hooks 全关必须走 CLI 级——项目层 settings 能盖掉用户层同名设置）、`disabledMcpjsonServers` 按名拒绝 MCP server；
3. **组合命令逐段审**：allow 规则必须**每个子命令独立命中**（`&&`/`||`/`;` 分隔）——"放行了 A"不会顺带放行 `A && 危险命令`；反过来审计自己的规则表时也要逐段看，防"以为只放行了编译"；
4. **内容级 ask 规则在 auto 模式也强制弹窗**（如 `Bash(git push *)`）——想让"全自动模式"里保留人工关卡，ask 规则是官方指定的那道闸。

两张清单的选择路径一张图收口：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TD
    A["新会话/新仓<br/>权限起点"] --> B{"生产环境<br/>或陌生仓？"}
    B -- "是" --> C["只读优先：default 起步<br/>+ Read deny 密钥<br/>+ 考虑 sandbox 纵深"]
    B -- "否" --> D["常规：acceptEdits 日常档<br/>+ 危险动作 ask 规则"]
    C --> E{"无人值守<br/>（CI/headless）？"}
    D --> E
    E -- "是" --> F["dontAsk + 精确 allowlist<br/>+ 容器隔离优先于裸机 bypass"]
    E -- "否" --> G["保持人在环上<br/>弹窗即训练信号（§6 心得一）"]
```

> **规格来源**（code.claude.com 官方文档，2026-10-24 核对）：additionalDirectories "grant file access only and don't load any of the configuration"、blockReadsOutsideWorkingDirectories 全模式拦截、disableBypassPermissionsMode/disableAutoMode、裸名 deny 移除上下文、Read(.env) 任意深度、Write/Glob 规则永不匹配、.claudeignore 无效、`!` 取反同源生效、Bash 规则非安全边界与 sandbox 纵深、组合命令逐段匹配、不信任仓四件套——[permissions](https://code.claude.com/docs/en/permissions)；CI dontAsk+allowedTools 形态与内容级 ask 规则在 auto 模式仍弹窗——[permission modes](https://code.claude.com/docs/en/permission-modes)。

> **自查一问**：给你接下来要跑 headless 批任务的仓，用本节清单过一遍——哪几条收紧项你还没有？

## 6. 心得清单

1. **审批弹窗不是干扰，是训练信号**——每次点"允许/拒绝"都在定义这个仓的边界，随手点等于放弃治理；
2. **信任建立是渐进的**：新仓 default 跑两天 → 观察 diff 质量 → 升 acceptEdits → 危险操作始终人工；
3. **CI/自动化环境里才考虑 bypass**，且容器化隔离优先于裸机 bypass（04 篇展开）；
4. **定期审计三处**：`/permissions` 面板、settings.local.json 是否被误提交、CLAUDE.md 禁区是否还符合当前项目阶段。

## 7. 总结

- 模式按信任度动态切：default → acceptEdits → 危险操作降档/plan mode；bypass 只给可丢弃环境；
- settings 四层各管一段，团队共性随 git、个人私有进 local（并进 .gitignore）、全局层保持纯净；
- 规则写法三准则：只读松外发紧、deny 只给红线、持久豁免要克制；与 CLAUDE.md 的分工 = 硬拦事故、软管质量。

### 合上书自测

1. settings 四层加企业策略的优先级顺序是什么？`settings.local.json` 的 gitignore 现行官方行为是「谁写谁负责」——怎么理解？
2. 三档权限模式加 plan mode 各自适用什么场景？`defaultMode` 设为 `bypassPermissions` 在项目层生效吗（官方细节）？
3. allow/deny 三准则是什么？「事故级 → deny 硬拦、质量级 → CLAUDE.md 规则、口味级 → 不配置」各举一例。
4. 权限事故复盘的三环链条与三道防线分别是什么？分层配置的本质是在控制什么？
5. 审批弹窗点「不再询问」把规则写到了哪一层？为什么点了之后要定期 `/permissions` 审一遍？

下一步：03 篇讲扩展层——MCP、skills、子代理与 hooks 自动化。
