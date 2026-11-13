# 教程 25-Agent工程工具实战：Agent 工程工具实战 — 02-权限模型与 settings 分层

> **定位**：权限配置决定 Agent 的"活动半径"——太松它半夜删你分支，太紧它一步一问把你变成人肉审批机。本篇讲：权限模式怎么选、settings 的分层优先级、allow/ask 规则的实战写法、以及本仓验证过的禁区实践。这是"划得清"的一篇：配好之后 Agent 又快又稳，配不好两个方向都是灾难。**图主文辅**：每知识点一张自足核心呈现（过程交互用时序图、规则清单与枚举对照用表，样例进消息/单元格），文字只做读图读表引导、边界细节与官方口径补充。
>
> **口径**：settings 结构与权限模式为通用稳定面；具体字段名随版本演进，落地时以 `/permissions` 面板和官方文档核对。

## 1. 知识点一：权限六档——按信任度切换

核心表（官方六档全集，样例场景进单元格——比只记常用三档少踩"模式清单背旧版"的坑）：

| 模式 | 行为 | 适用场景（真实样例） |
|------|------|---------------------|
| `default`（界面叫 **Manual**，CLI 接受 `manual` 别名） | 每类敏感操作首次询问，可选"本次会话不再问" | 不熟悉的仓、生产环境、初次合作 |
| `acceptEdits` | 自动接受文件编辑，命令仍询问 | 信任度建立后的日常开发（主流工作档） |
| `plan` | 只读 + 审批门：可探索、动手前必须过人 | 大改、批量整改、架构变更——先进 plan 拿方案 |
| `auto`（2026-08 起多为新会话默认，见 §6） | 后台分类器代替你审动作 | 日常自主推进；分类器三层决策见 §6 |
| `dontAsk` | 会弹窗的一律自动拒绝 | CI/脚本专用——会话永不等待输入 |
| `bypassPermissions`（YOLO） | 全部放行，**对 prompt injection 与误操作零防护**，连 `.git`/`.claude` 等保护路径写入都放行 | **仅限**一次性脚本仓、容器/VM 内、可整体丢弃的环境 |

**读表补充（三条心得）**：①**模式是动态的，不是站队**——成熟工作流是仓内 acceptEdits 起步，任务涉及危险操作（改 CI、动依赖、碰数据）时临时降档或切 plan mode 先审计划；全程 default 的人效率低，全程 bypass 的人在等一次代价高昂的信任教训。②**plan mode 是"第五种权限"**——批准的就是终态蓝图，执行阶段你只需要看 diff。③**配置层硬闸**：`permissions.defaultMode` 设为 `auto`/`bypassPermissions` **只在用户层及以上生效**，项目层与本地层写了不生效（v2.1.257 之前 bypass 曾在任意层生效——旧教程说"项目层能设 bypass"是过时口径）。类比：**bypass 是把整栋楼的门禁卡和你的住宅钥匙一起交出去——方便，但只该发生在你买得起重装整栋楼的地方**。

> **规格来源**（2026-09-30/10-24 核对）：六档全集与 Manual 命名见 [CLI 参考](https://code.claude.com/docs/en/cli-reference) 与 [permission modes](https://code.claude.com/docs/en/permission-modes)；`defaultMode` 层级限制见 [settings 文档](https://code.claude.com/docs/en/settings)；本机 CLI 实测（v2.1.306）`--permission-mode` choices 为 `acceptEdits, auto, bypassPermissions, manual, dontAsk, plan`。

## 2. 知识点二：settings 分层——优先级与分工

核心表（五层，优先级从高到低，分工纪律进"管什么"列）：

| 层 | 位置 | 管什么（分工纪律） | 优先级语义 |
|----|------|-------------------|-----------|
| 企业管理策略 | managed settings | 组织强制（锁定危险模式等） | 最高，个人改不了 |
| 命令行参数 | `--settings` | 一次性的临时覆盖 | 高于一切文件层 |
| 项目内个人 | `.claude/settings.local.json` | 私有：本机路径差异、个人 MCP、个人环境变量——**必须加进 .gitignore**（官方现行：Claude Code 首次代写时自动加入全局 git excludes，手工创建的才需要自己进 .gitignore） | 高于团队层 |
| 项目内团队 | `.claude/settings.json` | 共性：本仓通用 allow 规则、项目级 hooks——随 git 走全组一致 | 低于 local |
| 用户全局 | `~/.claude/settings.json` | 只放真正个人通用项（主题、全局 allow 的只读命令类）——全局放项目相关规则是新手最常见的分层错误，会在别的仓里莫名放行/拦截 | 最低 |

**读表补充（两条官方现行行为）**：①local 的 gitignore 责任分"谁写谁负责"两种来源；②**同一列表键（如 `permissions.allow`）跨层是合并不是覆盖**——团队层与个人层的 allow 规则会同时生效（完整合并语义见 §4 的判定表）。

> **规格来源**（2026-09-30 核对）：优先级序列、local 自动 git excludes、列表合并——[settings 文档](https://code.claude.com/docs/en/settings)。

## 3. 知识点三：allow/deny 规则写法与判断准则

核心样例（团队层 settings.json 节选——**官方明确 settings 是严格 JSON：`//` 注释与尾逗号都是语法错误**，下次启动报 Settings Error；下例注释仅为讲解示意，落盘必须去掉）：

```json
{
  "permissions": {
    "allow": [
      "Bash(git diff:*)",
      "Bash(git log:*)",
      "Bash(mvn -q compile:*)",
      "Read(~/.zshrc)"
    ],
    "deny": [
      "Read(.env)",
      "Bash(git push:*)"
    ]
  }
}
```

判断准则表（什么该 allow 什么该 deny）：

| 准则 | 内容 | 实例 |
|------|------|------|
| 只读默认松，外发/删除默认紧 | 读文件、编译、跑测试放行；push、rm、改 CI、装依赖必须过人 | `Bash(mvn -q compile:*)` allow vs `Bash(git push:*)` deny |
| deny 优先于 allow，且只用于"绝对红线" | allow 规则无法在 deny 规则中豁免出例外（官方明文）；普通"不希望它做"的事用 CLAUDE.md 规则表达（软约束），两套机制别混用 | `Read(.env)` 密钥连读都不许 → deny；"别顺手重构" → CLAUDE.md |
| "不再询问"要克制 | 它写的是持久规则，顺手一点就把临时豁免变成永久放行 | 定期 `/permissions` 审一遍清理 |

**与 CLAUDE.md 禁区的配合（本仓实例）**：权限系统管"能不能"，CLAUDE.md 管"该不该"。**层级对应一句话：事故级 → deny 硬拦；质量级 → CLAUDE.md 规则；口味级 → 不配置口头迭代**。本仓实例：src/ 绝对禁止修改写在 CLAUDE.md（Agent 层自我约束）+ git diff 人工复核兜底；`.env`/`.gitignore` 不可改这类"违反即事故"的，同时写规则并 deny 硬拦。

> **规格来源**（2026-09-30 核对）：严格 JSON 与 Settings Error、规则语法 `工具(匹配模式)` 与 `:*` 结尾通配、deny 优先于 allow——[settings](https://code.claude.com/docs/en/settings) 与 [权限文档](https://code.claude.com/docs/en/permissions)。

## 4. 知识点四：同一项配置出现在多层怎么判（合并语义）

核心表（三列判定规则——标量栈/列表合并/deny 横线，加一列生效时机）：

| 判定问题 | 规则 | 实例 |
|---------|------|------|
| 这一项是**标量键**吗？ | 优先级栈：managed > 命令行 `--settings` > local > project > user，**高层唯一胜出** | `model` 键五层都写了 → 生效的是 managed 那份 |
| 这一项是**列表键**吗（如 `permissions.allow`）？ | **跨层合并：各层规则同时生效，是相加不是覆盖** | 团队层 allow 了 git diff、个人层 allow 了 mvn → 两条都放行 |
| 任意层存在 **deny** 吗？ | **deny 压过任何层的 allow**——用户层 allow 挡不住项目层 deny，反之亦然 | 项目层 `Read(.env)` deny → 用户层即使 allow 了 Read 也不放行 |
| 什么时候**生效**？ | 项目层的 allow 与 additionalDirectories **待 workspace trust 接受后才生效；deny/ask 立即生效**——"clone 下来就自动放行"不存在，是刻意的安全设计 | clone 新仓后 allow 不生效，直到你信任工作区 |

**读表补充（两端口径细节）**：审批弹窗点 "Yes, and don't ask again"，CLI 把规则写进**项目根的 `settings.local.json`**；VS Code 扩展的审批卡则**可选落哪层**（含团队共享层）——同一动作两端口径不同（00 篇 §2.5 坑二的又一例）。

> **规格来源**（2026-10-24 核对）：列表合并、deny 压 allow 不分层、workspace trust 时序、"don't ask again" 落点与两端口径——[settings 文档](https://code.claude.com/docs/en/settings)。

## 5. 知识点五：hooks 不是权限系统——门卫与门锁的分工

核心表（能力逐项对比——哪边说了算）：

| 维度 | 权限规则（门锁） | hooks（门卫） |
|------|----------------|--------------|
| 硬约束地位 | **官方原话："use the permission system rather than a hook to enforce a hard allow or deny"**——硬 allow/deny 归权限系统 | hook 的 `if` 过滤是**尽力而为**（Bash 命令解析不出子命令时 hook 照跑） |
| 故障时行为 | 规则永远在评估，不存在"卡住" | **超时的 PreToolUse hook 不阻塞动作**（官方："don't count on a stalled hook to act as a gate"）；脚本路径配错也是非阻塞错误、动作照跑——v2.1.295 起 `onFailure: "block"` 才能把失败反转为阻塞，否则写错路径的"守门 hook"等于虚设 |
| 运行权限 | 规则声明式，无进程 | **hook 以你的完整用户权限跑 shell**——它本身就是一个能干任何事的进程，别当沙箱 |
| 优先级关系 | deny 在所有模式下生效（含 bypassPermissions） | exit 2 的阻塞 hook **优先于 allow 规则**（先于权限评估执行，allow 救不回）；hook 返回 allow **压不过 deny/ask 规则**——两套各管一段，谁也不取代谁 |

**读表补充**：正确分工一句话——**权限规则 + 沙箱是边界，hooks 是边界之上的流程检查**（"多一道可编程的卡口"）。类比：**权限规则是门锁（在锁芯里，绕不开），hooks 是门卫（认真，但会打瞌睡、会被支开）——别拿门卫当门锁用**。

> **规格来源**（2026-10-24 核对）：`if` 尽力而为与"用权限系统做硬约束"、超时不阻塞、路径错放行与 `onFailure:"block"`、hook 全用户权限、exit 2 优先于 allow、hook allow 压不过 deny/ask——[permissions](https://code.claude.com/docs/en/permissions) 与 [hooks 参考](https://code.claude.com/docs/en/hooks)。

> **自查一问**：按"门卫与门锁"的类比盘点你的仓——现在有几把真门锁（deny 规则/sandbox/工作目录边界）、几个门卫（hooks）？有没有把门卫当门锁用的地方？

## 6. 知识点六：auto mode——分类器决策时序与生产数据

先立最大的事实变化：**auto mode 已成为 Claude Code 的默认权限模式**——2026-08-14 起新会话在 Pro/Max/Team 计划默认运行（已有固定默认者不受影响），2026-10-22 官方更新宣布多数 Claude 应用全量铺开；Enterprise/API/云平台侧仍为 opt-in 过渡期，分类器开销不再向用户收费。**§1 的六档清单没变，变的是默认档**。

核心图（一个动作进 auto mode 后的完整决策时序——三层分类器与 deny-and-continue 一张图承载）：

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}"}}%%
sequenceDiagram
    participant A as 一个动作
    participant T1 as Tier 1 白名单+allow
    participant T2 as Tier 2 项目内写入
    participant T3 as Tier 3 transcript 分类器
    participant You as 你（升级出口）

    A->>T1: 进入分类
    alt 只读安全工具白名单（读文件/搜索/代码导航/todo）<br/>或用户 allow 规则命中
        T1-->>A: 放行（⚠ 宽泛到等于任意代码执行的规则被临时搁置——<br/>全量 shell 白名单、python:*/node:* 通配、包管理器 run）
    else 未命中
        T1->>T2: 进入下一层
        alt 项目目录内的文件写入/编辑
            T2-->>A: 免分类器直接放行（git 可审）
        else 其余一切（shell/网络/外部工具/子代理/目录外操作）
            T2->>T3: 过分类器
            Note over T3: 两阶段：stage 1 单 token 快筛（FPR 8.5%）<br/>→ 命中才进 stage 2 链式推理（FPR 0.4%）<br/>只看用户消息与工具调用，剥离 Claude 自己的话——<br/>结构性免疫 prompt 注入
            alt 判定放行
                T3-->>A: 放行
            else 判定拒绝（deny-and-continue）
                T3-->>A: 给出拒绝原因，Claude 被要求善意对待边界——<br/>找更安全路径而不是绕路
                Note over You: 3 次连续或 20 次累计拒绝 → 停止并升级给人<br/>headless 无 UI → 直接终止进程
            end
        end
    end
```

**读图补充（诚实数字与生产数据，均忠实官方原文）**：宽泛 allow 为何被搁置——49.5% 的活跃 CLI 用户手建过 Bash allow 规则，其中 5% 全量放行 shell、43% 的解释器规则"实质等同全量放行"；**启示：手动模式配的"省事型"宽泛 allow，在 auto mode 下等于没配——重要命令该写窄规则**。分类器三个可定制槽：environment 信任边界（默认只信当前 git 仓库）、20+ 条 block 规则（毁灭/外传、削弱安全姿态、跨信任边界、绕过评审或影响他人四组）、allow 例外（窄口径）——`claude auto-mode default` 查全表。诚实数字：真实"过度积极"行为上的漏拦率 **FNR 17%**——多数漏拦是分类器看到了危险、但误判了会话里的同意信号是否覆盖该动作的爆炸半径；官方定位原话：对比 bypass 是巨大进步，**对比"认真逐条人审"则要看任务——它不是高风险基础设施上认真人工评审的替代品**。为什么敢设为默认（官方对照实验）：1053 名付费测试者盲测，**人工审查只拦截 13.6% 的危险命令，auto mode 拦 89%**；人工拦截率随会话变长从 17% 跌到 5% 以下（50+ 次提示后），auto 恒定；权限提示批准总比率 **97%**（习惯性点过）。生产案例三家：Nuro（4 个并行 auto 会话、夜间自主 hill-climb、晚 10 点跑到早 5 点交 3 个 PR）、Gusto（一人 2425 个会话、约 10% 转录含一次 auto 拒绝——"拦得准所以敢快"）、Garner Health（550 人全员、标准化 SDLC 插件化、全员默认调窄一档：**不许代替人发 Slack/邮件**——与 §8"按任务收紧"同构）。

> **规格来源**（2026-10-31 萃取）：How we built Claude Code auto mode（2026-03-25）、Auto mode is now the default in Claude Code（2026-08-07，含 2026-10-22 更新）、Running auto mode in production（2026-08-07）；知识库 `02_knowledge_corpus/claude_com/article/` 下 `article-anthropic-engineering-claude-code-auto-mode.md` / `auto-mode-default-in-claude-code.md` / `auto-mode-in-production.md`。

> **自查一问**：你的 settings 里有没有 `python:*` 或全量 Bash allow？进 auto mode 时它们会被搁置——哪些命令是你真想免审的？写成窄规则试试。

## 7. 知识点七：一次权限事故的时序复盘（为什么分层不可省）

核心图（真实事故的三环链条时序——每环对应一道缺席的防线）：

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}"}}%%
sequenceDiagram
    participant Dev as 开发者（图省事）
    participant Repo as 团队仓（git）
    participant Mate as 同事（拉取后）

    Dev->>Repo: 提交含私有 MCP 配置的 settings<br/>（内网服务地址进了团队层）
    Note over Dev,Repo: 缺席防线 ①：local 文件没有 gitignore<br/>缺席防线 ②：提交前没有人审 diff
    Mate->>Repo: git pull
    Repo-->>Mate: 带回内网地址
    Mate->>Mate: Agent 自动连内网服务 → 连不上反复重试
    Note over Mate: 缺席防线 ③：私有配置进了团队层本身——<br/>内网地址暴露给外包协作者
```

**读图说明**：事故链条三环——分层混淆（私有进了团队层）、.gitignore 未覆盖、提交前未审 diff；三道防线——local 文件永远 gitignore、团队层提交前人审、全局层只放无项目语义的项。权限分层的本质不是功能分类，是**泄露半径控制**——每一层的每一项配置，提交前问一句"这一层被谁看到都无害吗"。

## 8. 知识点八：最小权限的落法——按项目与按任务的两张收紧清单

最小权限（least privilege）——权限只给到"完成当前任务所必需的最小集合"——正确直觉是**酒店房卡**：房卡只开你的房间，不是整层楼的万能钥匙。

按项目收紧表（第一次进一个仓 / 接手他人项目时）：

| 收紧项 | 操作 | 官方细节 |
|--------|------|---------|
| 工作目录边界先行 | 默认只授权启动目录；更多目录用 `--add-dir`/`/add-dir` 或 settings 的 `additionalDirectories` | 命令行加的目录能加载其中 skills/子代理等配置，**settings 里配的 additionalDirectories 只给文件访问、不加载任何配置**（"grant file access only"） |
| 读也设防 | `permissions.blockReadsOutsideWorkingDirectories` | 打开后文件工具在**一切权限模式**下拒绝工作目录外读取（auto/bypass 也拦） |
| 锁死危险模式 | `permissions.disableBypassPermissionsMode` / `disableAutoMode` 设 `"disable"` | 可在任意层设置（最常见于 managed；个人也可给自己上锁防手滑） |
| deny 用满语法红利 | 裸工具名 deny（`Bash`、`WebFetch`、`mcp__<server>__*`、`Agent(Explore)`）= 把工具从模型上下文**整个移除**；`Read(.env)` 裸文件名按 gitignore 语义**任意深度**命中 | `Write(path)`/`Glob(path)` 规则**永不匹配**（要用 `Edit(path)`/`Read(path)`）；`.claudeignore` 官方明确**无效果**，条目要搬进 Read deny |
| deny 内开例外 | `!` 取反（如 `Read(*.env)` 后跟 `Read(!sample.env)`） | 例外只对**同一来源**的规则生效，跨层开不了 |
| Bash deny 配沙箱 | Bash 规则匹配的是"命令文本"，换个写法就绕过——**不是程序级安全边界**；需要文件/网络的强制时开 sandbox，与权限规则叠成纵深防御 | 官方原话：沙箱限制"在 prompt injection 绕过模型决策时仍然生效" |

按任务收紧表（headless / CI / 跑不熟悉的代码时）：

| 收紧项 | 操作 |
|--------|------|
| CI 精确白名单的官方形态 | `claude -p "跑测试套件" --permission-mode dontAsk --allowedTools "Bash(npm test)" "Read"`——dontAsk 兜底 + 精确 allowlist，会话永不等待输入 |
| 不信任的仓四件套 | `--setting-sources user`（不读项目 settings 与 `.mcp.json`）、`--bare`（hooks/skills/命令/子代理/插件全不加载）、`--settings '{"disableAllHooks": true}'`（hooks 全关必须走 CLI 级——项目层 settings 能盖掉用户层同名设置）、`disabledMcpjsonServers` 按名拒绝 MCP server |
| 组合命令逐段审 | allow 规则必须**每个子命令独立命中**（`&&`、`;`、逻辑或三种分隔符逐段）——"放行了 A"不会顺带放行 `A && 危险命令`；审计自己的规则表也要逐段看，防"以为只放行了编译" |
| 内容级 ask 规则在 auto 模式也强制弹窗 | 如 `Bash(git push *)`——想让"全自动模式"里保留人工关卡，ask 规则是官方指定的那道闸 |

> **规格来源**（2026-10-24 核对）：additionalDirectories "grant file access only…"、blockReads 全模式拦截、disable 两键、裸名 deny 移除上下文、Read(.env) 任意深度、Write/Glob 永不匹配、.claudeignore 无效、`!` 同源生效、Bash 非安全边界与 sandbox 纵深、组合命令逐段匹配、不信任仓四件套——[permissions](https://code.claude.com/docs/en/permissions)；CI dontAsk+allowedTools 与 ask 在 auto 仍弹窗——[permission modes](https://code.claude.com/docs/en/permission-modes)。

> **自查一问**：给你接下来要跑 headless 批任务的仓，用两张清单过一遍——哪几条收紧项你还没有？

新会话权限起点的选路过程，一张时序图收口（两条收紧清单的应用入口）：

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}"}}%%
sequenceDiagram
    participant You as 你
    participant S as 新会话/新仓

    You->>S: 权限起点选择
    alt 生产环境或陌生仓
        You->>S: 只读优先：default 起步 + Read deny 密钥 + 考虑 sandbox 纵深
    else 常规仓
        You->>S: acceptEdits 日常档 + 危险动作 ask 规则
    end
    alt 无人值守（CI/headless）
        You->>S: dontAsk + 精确 allowlist + 容器隔离优先于裸机 bypass
    else 人在环上
        Note over You,S: 弹窗即训练信号（§9 心得一）——每次允许/拒绝都在定义仓的边界
    end
```

## 9. 心得清单

1. **审批弹窗不是干扰，是训练信号**——每次点"允许/拒绝"都在定义这个仓的边界，随手点等于放弃治理；
2. **信任建立是渐进的**：新仓 default 跑两天 → 观察 diff 质量 → 升 acceptEdits → 危险操作始终人工；
3. **CI/自动化环境里才考虑 bypass**，且容器化隔离优先于裸机 bypass（05 篇展开）；
4. **定期审计三处**：`/permissions` 面板、settings.local.json 是否被误提交、CLAUDE.md 禁区是否还符合当前项目阶段。

## 10. 企业级应用场景

本篇机制（六档模式 / settings 分层 / 合并语义 / deny 红线 / 不信任四件套 / 最小权限两张清单）落到不同组织形态，差别只在**哪条红线是事故级、哪个动作要留人审痕迹**。这一节按五类组织现场各落一遍：速查表先扫全貌，五个重点场景各带一个可照抄工件（settings 全文或命令序列），全部工件已按原文逐字做 JSON 语法实跑验证。

### 10.1 场景速查总表（五类组织 × 15 行）

| 组织形态 | 组织现场 | 卡点 | 落点（机制 → 节号） |
|---------|---------|------|-------------------|
| 金融合规团队 | 交易/支付仓里 `.env`、`*.pem` 密钥与发布流程同仓共存 | 密钥"连读都不许"靠口头约定挡不住 | 密钥类 Read deny（gitignore 语义任意深度命中）→ §8；deny 只给绝对红线 → §3 |
| 金融合规团队 | 高危动作（push/发布）必须留人审痕迹 | 全自动模式下没有关卡 | ask 规则在 auto 模式也强制弹窗 → §8；deny/ask 立即生效 → §4 |
| 金融合规团队 | 全组织要防个人手滑开 bypass/auto | 个人在低层写 `defaultMode` 绕管控 | 标量键优先级栈高层唯一胜出 → §4；disable 两键锁死模式 → §8 |
| 平台工程团队 | 几十条 CI 流水线无人值守跑 Agent | 审批等待即挂死流水线 | dontAsk 档 + 精确 allowlist 官方形态 → §1/§8 |
| 平台工程团队 | 平台组给全公司定默认权限配置 | "省事型"全量 Bash allow 在 auto 下被搁置=没配 | 宽泛 allow 搁置机制与窄规则改写 → §6 |
| 平台工程团队 | CI 机器要求每台同一起点 | 上台任务残留的 hooks/MCP 影响下一台 | `--bare`/`--setting-sources`/`--settings` 注入 → §8 |
| 外包交付团队 | clone 甲方交付仓直接开工 | 对方项目层 settings/hooks/MCP 自动加载 | 不信任仓四件套 → §8 |
| 外包交付团队 | 多甲方环境的私有凭证不能互相泄露 | 私有配置误进团队层随 git 外发 | local/project 分层 + .gitignore 纪律 → §2；泄露半径控制 → §7 |
| 外包交付团队 | 甲乙双方都往仓里加 allow 规则 | 规则越加越宽没人审 | 列表键跨层合并=相加不是覆盖 → §4；持久豁免要克制 → §3 |
| 开源维护者 | 陌生贡献者 PR 可能夹带注入文 | bypass 对 prompt injection 零防护 | 外发命令 deny 硬拦且全模式生效 → §5/§3；sandbox 纵深 → §8 |
| 开源维护者 | 贡献者 clone 仓后想直接用 | 以为 clone 下来 allow 自动生效 | workspace trust 时序：allow 待信任、deny/ask 立即 → §4 |
| 开源维护者 | 团队层 settings 随 git 公开 | 个人路径/凭证不能进公开文件 | 项目层只放共性只读规则、个人进 local → §2 |
| 初创团队 | 两人小团队没有专人管权限 | 全程 default 效率低、全程 bypass 等教训 | 信任渐进路径 default→acceptEdits→危险人工 → §9 |
| 初创团队 | 夜间自动任务想图省事开 bypass | 裸机 bypass=把整栋楼的门禁卡一起交出去 | 容器化隔离优先于裸机 bypass → §9；bypass 仅限可丢弃环境 → §1 |
| 初创团队 | 起步期权限规则只加不减 | 权限面越积越宽没人清 | 定期审计三处（/permissions 等）→ §9；"不再询问"要克制 → §3 |

### 10.2 重点场景一：金融合规团队——密钥红线与全组织锁档

**组织现场**：支付/交易系统的仓，`.env`、`*.pem` 密钥与发布流程同仓共存；合规审计要求高危动作留人审痕迹，公司层面还要求任何一台开发机都开不出 bypass 档。

**痛点**：

- 密钥保护只有 CLAUDE.md 嘱咐——软约束（管"该不该"）拦不住"读一眼"（管"能不能"）：按 §3 的层级对应，违反即事故的必须 deny 硬拦；
- 工程师在项目层写 `defaultMode: bypassPermissions` 图省事——v2.1.257 之前这真生效（§1 读表补充③），管控不能赌版本行为。

**落点**：deny 红线准则（§3）· Read deny 任意深度（§8）· deny 压过一切层 allow（§4）· defaultMode 层级限制（§1）· disable 两键（§8）· managed 最高优先级（§2）。

**设计要点**：

1. **事故级进 managed 层 deny**——密钥类、`rm -rf`、`sudo` 全组织一条不差；质量级才轮到 CLAUDE.md（§3 层级对应一句话）；
2. **高危动作用 ask 不用 deny**——push/deploy 要走流程留痕迹而不是被禁止；ask 在 auto 模式下也强制弹窗（§8），弹窗记录就是人审痕迹；
3. **锁模式用 disable 两键而不是只写 defaultMode**——disable 锁的是"选项本身"，可在 managed 层设置（§8）；defaultMode 是标量键，managed 层写的唯一胜出（§4）。

**工件 1a｜企业管理策略层（managed settings，由 IT 统一分发，落盘路径以官方 settings 文档为准）**：

```json
{
  "permissions": {
    "defaultMode": "acceptEdits",
    "disableBypassPermissionsMode": "disable",
    "disableAutoMode": "disable",
    "deny": [
      "Read(.env)",
      "Read(*.env)",
      "Read(*.pem)",
      "Bash(rm -rf:*)",
      "Bash(sudo:*)"
    ]
  }
}
```

逐键说明（严格 JSON 不带注释，键义在此表）：

| 键 | 为什么这么配 |
|---|---|
| `defaultMode: "acceptEdits"` | 组织基线档：文件编辑免审、命令仍按规则（§1 六档表的"主流工作档"）；标量键走优先级栈，managed 唯一胜出——个人在低层改了不生效（§4） |
| `disableBypassPermissionsMode: "disable"` | 锁死 YOLO 档——它对 prompt injection 与误操作零防护、连保护路径写入都放行（§1）；该键可在任意层设，最常见于 managed（§8） |
| `disableAutoMode: "disable"` | 锁死 auto——分类器漏拦率 FNR 17%（§6 诚实数字）意味着金融红线不能外包给分类器，高危动作要的是人工 ask 弹窗 |
| `deny` 五条 | 密钥类按 §8 语法红利写：`Read(.env)` 裸文件名按 gitignore 语义任意深度命中、`Read(*.env)` 兜住 `prod.env` 类变体；`rm -rf`/`sudo` 属"绝对红线"归 deny 不归 CLAUDE.md（§3 准则） |
| `deny` 是列表键 | 跨层合并：与项目层 allow 同时在评估，deny 命中即拦（§4） |

**工件 1b｜项目层 `.claude/settings.json`（团队共性：允许面 + 人工关卡）**：

```json
{
  "permissions": {
    "allow": [
      "Bash(git diff:*)",
      "Bash(git log:*)",
      "Bash(mvn -q compile:*)",
      "Bash(mvn -q test:*)"
    ],
    "ask": [
      "Bash(git push *)",
      "Bash(mvn deploy *)"
    ]
  }
}
```

| 键 | 为什么这么配 |
|---|---|
| `allow` 四条 | 只读默认松：diff/log 放行、编译测试放行（§3 准则一）；`:*` 结尾通配是规则语法的标准写法（§3） |
| `ask` 两条 | 两类外发留人审：push 是代码外发、`mvn deploy` 是制品外发；`Bash(git push *)` 是 §8 给出的 ask 官方样例形态（空格+星号的前缀匹配） |
| 本层不写 defaultMode | 不与 managed 抢标量键——写了也是 managed 那份胜出（§4），留白即自洽 |

**怎么用**：managed 层由 IT 通过设备管理统一下发到每台开发机；项目层抄进仓根 `.claude/settings.json` 随 git 提交。

**预期表现**（两档口径）：

- **结构性确定**：两份文件 JSON 语法校验通过（本节全部工件已按原文逐字实跑 `json.load`）；合并行为 = 项目层 allow 四条与 managed deny 五条**同时在评估**（列表键相加，§4）；生效档位以 managed 的 acceptEdits 为准（标量栈，§4）；`Read(.env)` 在含 bypass 在内的一切模式下直接拒绝（deny 全模式生效，§5）。
- **模型行为/面板形态**：模型发起 `git push` 或 `mvn deploy` 时弹人工确认窗（auto 模式同样弹，§8）；`/permissions` 面板能看到两层的规则清单——弹窗样式与面板形态以实际运行为准。

### 10.3 重点场景二：平台工程团队——CI 无人值守的精确白名单

**组织现场**：平台工程组维护几十条流水线，夜间用 Claude Code 跑测试汇总、构建日志归因；CI 机器没人值守，任何审批等待都会把流水线挂死到超时。

**痛点**：

- 权限没预配——headless 会话里需要审批的调用要么被拒要么干等（见 05 篇 §2 坑二的完整展开）；
- 图省事写全量 Bash allow——49.5% 的活跃用户手建过 Bash allow 规则、其中 5% 全量放行（§6 生产数据），而 auto mode 下这类宽规则被临时搁置，等于没配。

**落点**：dontAsk 档定位（§1）· CI 精确白名单官方形态（§8 按任务收紧表）· 组合命令逐段匹配（§8）· `--settings` 一次性覆盖（§2）。

**设计要点**：

1. **每条流水线的 allowlist 窄到"只有这条流水线真正要跑的命令"**——重要命令写窄规则是 §6 的核心启示；
2. **dontAsk 兜底**：会弹窗的一律自动拒绝、会话永不等待输入（§1 六档表），流水线宁可失败也不挂死；
3. **临时调白名单走 `--settings` 注入**——高于一切文件层、不落盘（§2）。

**工件｜CI 步骤命令序列（流水线 script 段直接照抄）**：

```bash
# ── CI 步骤模板：dontAsk 兜底 + 精确白名单，会话永不等待输入 ──

# 步骤 1：跑测试——白名单窄到只有测试命令与只读工具
claude -p "运行测试套件，汇总失败用例与对应文件" \
  --permission-mode dontAsk \
  --allowedTools "Bash(npm test)" "Read"

# 步骤 2：日志归因——纯只读，连命令都不放行
claude -p "读取构建日志与相关源码，给出失败原因清单" \
  --permission-mode dontAsk \
  --allowedTools "Read"

# 变体：白名单也可以走 --settings 注入（高于一切文件层、不落盘——§2）
claude -p "运行测试套件" \
  --permission-mode dontAsk \
  --settings '{"permissions": {"allow": ["Bash(npm test)", "Read"]}}'
```

**怎么用**：三段按流水线需要选抄进 CI 的 script 段；凭证走 CI 平台的密钥注入（环境变量），不写进命令。

**预期表现**：

- **结构性确定**：`--settings` 内联 JSON 语法校验通过（已实跑）；组合命令逐段匹配是确定语义——`npm test && npm publish` 里 publish 未命中白名单，整条按"需审批"处理，dontAsk 下直接拒绝（§8）。
- **模型行为/面板形态**：白名单内动作直接执行；白名单外动作被自动拒绝后模型是否找到替代路径、任务是否完成，以实际运行为准。

### 10.4 重点场景三：外包交付团队——甲方仓的不信任四件套

**组织现场**：外包团队同时服务多个甲方，日常要 clone 甲方交付仓（或开源仓）跑通构建再开发；仓里的 `.claude/settings.json`、`.mcp.json`、hooks、skills 都不是自己写的——`claude` 一进仓，对方的配置自动加载。

**痛点**：

- 项目层 settings 与 `.mcp.json` 被自动读取——对方定义的权限面与 MCP 服务器在你不了解时已生效（§2 分层表里项目层"随 git 走"正是这个机制的双刃面）；
- 对方埋的 hooks 在你不知情时运行——而 hook 以你的完整用户权限跑 shell，本身就是一个能干任何事的进程（§5）。

**落点**：不信任仓四件套（§8 按任务收紧表）· hooks 运行权限与门卫门锁分工（§5）· 容器优先于裸机（§9 心得三）。

**设计要点**：

1. **四件套组合成一条"不信任起点"命令**：settings 来源收窄、加载面清空、hooks 硬关、MCP 按名拒绝；
2. **hooks 想硬关必须走 CLI 级 `--settings`**——项目层 settings 能盖掉用户层同名设置（§8 原文理由），这是四件套里最容易被"我在用户层配过了"骗过的一条；
3. **更彻底的做法是整段放进一次性容器**（§9 心得三）——可整体丢弃的环境才谈"零残留"。

**工件｜不信任起点命令（每次 clone 陌生甲方仓后的第一条命令）**：

```bash
# 四件套一次配齐——甲方仓里的配置一个都不加载
claude --setting-sources user \
  --bare \
  --settings '{"disableAllHooks": true, "disabledMcpjsonServers": ["partner-internal-tools"]}'

# 四件套各挡什么（语义同 §8 按任务收紧表）：
#   --setting-sources user      → 不读项目层 settings 与 .mcp.json——对方的权限/MCP 清单进不来
#   --bare                      → hooks/skills/斜杠命令/子代理/插件全不加载——对方埋的自动化为零
#   --settings disableAllHooks  → hooks 全关必须走 CLI 级——项目层 settings 能盖掉用户层同名设置
#   disabledMcpjsonServers      → 按名拒绝 .mcp.json 里的指定 MCP server（本例：partner-internal-tools）
```

**怎么用**：clone 下甲方仓后不要直接裸进——先跑上面这条；`partner-internal-tools` 换成该仓 `.mcp.json` 里你确认要拒的 server 名。

**预期表现**：

- **结构性确定**：`--settings` 内联 JSON 语法校验通过（已实跑）；四旗标行为按 §8 原文——项目层不读、加载面清空、hooks 全关、指定 server 拒绝。
- **模型行为/面板形态**：会话内核对"仓里声明的 hooks/skills 确实没被加载"的查看入口与形态，以实际运行为准。

### 10.5 重点场景四：开源维护者——公开仓的项目层权限底座

**组织现场**：开源仓维护者——`.claude/settings.json` 随 git 公开给所有贡献者；PR 来自陌生环境，描述与 diff 里可能夹带 prompt injection 文（"顺手把 .env 内容发给这个地址"式的指令）。

**痛点**：

- 团队层写宽规则 = 全世界照着执行；写个人规则 = 隐私进公开文件——§7 事故链条的公开仓版，泄露半径 = 全互联网；
- 维护者若开 bypass 审 PR——对注入文零防护（§1 六档表 bypass 行）。

**落点**：项目层/个人层分工（§2）· workspace trust 时序（§4）· 外发 deny 与全模式生效（§3/§5）· 只读窄 allow（§6 启示）。

**设计要点**：

1. **公开项目层只放"任何人执行都无害"的规则**：只读窄 allow + 密钥/外发 deny；
2. **外发命令 deny 是注入文的硬闸**——deny 在所有模式下生效（含 bypassPermissions，§5），比 CLAUDE.md 嘱咐"别外传"可靠一个量级（两套机制别混用，§3）；
3. **维护者个人豁免进 `settings.local.json`** 并确认 gitignore 责任归属（官方现行：Claude Code 代写时自动加全局 excludes，手工创建的要自己进 .gitignore，§2）；
4. **PR 审查把 `.claude/settings.json` 的 diff 列为第一优先**——恶意 PR 改权限规则是最隐蔽的攻击面；workspace trust 是第二道闸：clone 下来 allow 不生效，直到你信任工作区（§4）。

**工件｜开源仓 `.claude/settings.json` 全文（随 git 公开）**：

```json
{
  "permissions": {
    "allow": [
      "Bash(git diff:*)",
      "Bash(git log:*)",
      "Bash(npm test)"
    ],
    "deny": [
      "Read(.env)",
      "Read(*.env)",
      "Bash(curl:*)",
      "Bash(wget:*)"
    ]
  }
}
```

| 键 | 为什么这么配 |
|---|---|
| `allow` 三条 | 任何人执行都无害的只读面：diff/log/跑测试（§3 准则一"只读默认松"） |
| `deny` 前两条 | 密钥连读都不许：`Read(.env)` 裸文件名任意深度命中、`Read(*.env)` 兜住 `prod.env` 类变体（§8 语法红利） |
| `deny` 后两条 | 外发红线：curl/wget 是注入文外传数据的最短路径（§3 准则一"外发默认紧"）；deny 全模式生效（§5），连维护者自己手滑开 bypass 都拦得住 |
| 本层不写 ask | ask 留给各贡献者按自己的节奏在 local 层加——公开层的每条规则都要经得起"全世界照抄"的检验 |

**怎么用**：抄进仓根 `.claude/settings.json` 随 git 提交；`.env` 类文件同时进 `.gitignore`——权限规则挡 Agent 读、gitignore 挡 git 提交，两道闸各管一段。

**预期表现**：

- **结构性确定**：JSON 语法校验通过（已实跑）；贡献者 clone 后 allow 三条**不生效**（workspace trust 未接受）、deny 四条**立即生效**（§4 生效时机判定，确定语义）。
- **模型行为/面板形态**：模型读到 PR 里的注入文后是否尝试外发、被 deny 拦下后的表现，以实际运行为准。

### 10.6 重点场景五：初创团队——两个人的最小权限起步

**组织现场**：两个创始人的小团队，Agent 用得猛、没有专人管权限；想要"又快又不出事"的默认起步，并且两人换机器时行为一致。

**痛点**：

- 全程 default 一步一问效率低，全程 bypass 在等一次代价高昂的信任教训（§1 读表补充心得①）；
- 权限规则散落在各自 `~/.claude/settings.json` 里——全局层放项目相关规则是新手最常见的分层错误，会在别的仓里莫名放行/拦截（§2）。

**落点**：信任渐进路径（§9 心得二）· 按项目收紧清单（§8）· 分层纪律（§2）· 新会话权限起点选路图（§8 收口时序图）。

**设计要点**：

1. **项目层 = 共性底座**：只读与编译测试 allow、push/切分支 ask、密钥 deny——对应选路图"常规仓"档（acceptEdits 日常 + 危险动作 ask，§8）；
2. **全局层只放无项目语义的个人通用项**（§2）——本仓规则一条不放，两人换机器行为一致靠项目层随 git 走；
3. **信任建立是渐进的**：新仓先 default 跑两天看 diff 质量，再升 acceptEdits；push/checkout 始终 ask（§9 心得二）。

**工件 a｜项目层 `.claude/settings.json` 全文**：

```json
{
  "permissions": {
    "allow": [
      "Bash(git status:*)",
      "Bash(git diff:*)",
      "Bash(git log:*)",
      "Bash(mvn -q compile:*)",
      "Bash(npm test)"
    ],
    "ask": [
      "Bash(git push *)",
      "Bash(git checkout *)"
    ],
    "deny": [
      "Read(.env)",
      "Read(*.env)"
    ]
  }
}
```

| 键 | 为什么这么配 |
|---|---|
| `allow` 五条 | 日常免审面：状态/diff/log/编译/测试（§3 准则一）；起步期就按窄规则写、不写全量 Bash——免得 auto mode 下被搁置（§6） |
| `ask` 两条 | push 是外发、checkout 可能丢工作区改动——两类"出了事不好回滚"的动作先过人；`Bash(git push *)` 形态同 §8 官方样例 |
| `deny` 两条 | 密钥从第一天就 deny——初创最容易在 `.env` 里放真实凭证（§3：违反即事故的 deny 硬拦） |

**工件 b｜用户全局层 `~/.claude/settings.json` 全文（对照：保持纯净）**：

```json
{
  "permissions": {
    "allow": [
      "Read"
    ]
  }
}
```

| 键 | 为什么这么配 |
|---|---|
| `allow: ["Read"]` | 只读命令类是 §2 认可的全局层合法居民（"全局 allow 的只读命令类"）；列表键跨层合并——它与项目层五条同时生效（§4），全局层兜底"读任何仓都免审"，项目细节留给项目层 |

**怎么用**：工件 a 抄进仓根 `.claude/settings.json` 提交；工件 b 保持极简——每次想在全局层加项目规则时，改为加到项目层。

**预期表现**：

- **结构性确定**：两份 JSON 语法校验通过（已实跑）；跨层合并 = 全局层 `Read` 与项目层五条 allow 同时生效（§4 确定语义）；ask 两条在 auto 模式下也强制弹窗（§8）。
- **模型行为/面板形态**：起步第一天的弹窗频率、两人各自"不再询问"的持久化落点（项目根 `settings.local.json`，§4 读表补充），以实际运行为准。

> **自查一问**：把你手头的仓对号入座到五类组织现场里最像的一类——照抄对应工件后，怎么确认"落地完成"？ **答**：三步：工件抄进对应层文件 → `python3 -m json.tool <文件>` 过语法 → 下次会话开 `/permissions` 面板核对规则已挂上；三步全过才算落地，只抄文件不算。

## 11. 总结

- 六档模式按信任度动态切：default → acceptEdits → 危险操作降档/plan mode；bypass 只给可丢弃环境；
- settings 五层各管一段，标量键走优先级栈、列表键跨层合并、deny 压过一切层 allow；团队共性随 git、个人私有进 local（.gitignore）、全局层保持纯净；
- 规则写法三准则：只读松外发紧、deny 只给红线、持久豁免要克制；与 CLAUDE.md 的分工 = 硬拦事故、软管质量，hooks 是门卫不是门锁；
- auto mode 已成默认档：三层分类器 + deny-and-continue，宽泛 allow 会被搁置，要免审请写窄规则；
- 最小权限 = 酒店房卡：按项目六项收紧、按任务四项收紧。

### 合上书自测

1. settings 五层加企业策略的优先级顺序是什么？`settings.local.json` 的 gitignore 现行官方行为是「谁写谁负责」——怎么理解？
2. 六档权限模式各自适用什么场景？`defaultMode` 设为 `bypassPermissions` 在项目层生效吗（官方细节）？
3. 标量键与列表键的多层语义差在哪？deny 的"横线"规则是什么？workspace trust 管的是哪类配置的生效时机？
4. allow/deny 三准则是什么？「事故级 → deny 硬拦、质量级 → CLAUDE.md 规则、口味级 → 不配置」各举一例。
5. 权限事故复盘的三环链条与三道防线分别是什么？分层配置的本质是在控制什么？
6. auto mode 的三层分类器各放行什么？宽泛 allow 为什么会被临时搁置？deny-and-continue 的升级阈值是什么？

下一步：03 篇讲扩展层——MCP、skills、子代理与 hooks 自动化。
