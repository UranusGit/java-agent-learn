# 教程 25-Agent工程工具实战：Agent 工程工具实战 — 05-headless 工程化与多端协同

> **定位**：把 Agent 从"交互式助手"升级为"工程基础设施"。三块：headless 模式让 Agent 进脚本与 CI、多会话/worktree 并行让一台机器变成一个团队、CLI 与 Desktop 及远程端的协同分工。附带成本控制与失败恢复的实战心得。**图主文辅**：过程交互用时序图（会话续做/并行收口/失败复盘），规格清单用表（flag/输出格式/编排四要素/多端分工），样例进消息与单元格。
>
> **口径**：命令行为本机在用版本实测通用面；具体 flag 随版本演进，落地以 `claude --help` 为准。
> **官方增补（2026-10-31 萃取）**：七机制的上下文成本定价表（headless 长跑的成本地基）见 [教程 25-Agent工程工具实战/12-指令七机制与harness组件全景 §2]；官方把 prompt 排成定时 routines 的新形态见 [教程 25-Agent工程工具实战/19-Academy课程学习路径 §3.2]；成本与评估的联动（收益在噪声内不合并）见 [教程 25-Agent工程工具实战/14-评估evals实操 §5]。

## 1. 知识点一：headless 三用法——Agent 变成管道命令

`claude -p "<任务>"` 进入非交互模式：执行、输出、退出——Agent 从此可以被脚本编排。三个工程化用法：

**① 一次性提问（带上下文管道）**：

```bash
# 把日志喂给 Agent 做归因——管道输入 + 单次输出
cat error.log | claude -p "归因这个报错，给出最小修复建议，不要改文件"
# 输出 JSON 供脚本消费
claude -p "统计本仓 TODO 数量" --output-format json
```

本篇用到的 flag 就地给齐规格（全部为官方在列项，2026-09-30 对官方 CLI 参考核对），后文不再重复解释：

| flag | 官方语义 | 本篇用法 |
|------|---------|---------|
| `-p` / `--print` | 非交互模式：打印响应后退出，不进交互 REPL | headless 的总开关，①②③全部基于它 |
| `--output-format` | 打印模式的输出格式，取值 `text` / `json` / `stream-json` | 脚本消费用 `json`，人工阅读用 `text`（§6 复盘的教训③） |
| `--continue` / `-c` | 接续当前目录**最近一次**会话 | §4 失败恢复：会话崩了救场 |
| `--resume` / `-r` | 按 ID 或名字恢复指定会话，无参则弹会话选择器 | 隔天/换机的续做入口 |

> 完整 flag 集（`--model`、`--max-turns`、`--worktree`、`--allowedTools` 等）见[官方 CLI 参考](https://code.claude.com/docs/en/cli-reference)；落地时以本机 `claude --help` 为准。

**② CI/流水线里的自动评审**：PR 钩子里跑 `claude -p "按 .claude/评审清单.md 审查这次 diff，输出问题列表" --output-format text`——评审标准沉淀在仓里（01 篇的规则层），执行标准化且每次口径一致。

**③ 定时任务**：cron 触发 headless 任务（夜间依赖升级检查、文档结构自检修复）。**心得**：headless 任务的 prompt 要比交互式更"闭合"——明确输入、明确输出格式、明确禁区（"不要修改文件，只输出报告"），因为没有人盯梢，**闭合性就是安全性**。配合 02 篇：headless 场景权限走仓内 settings，绝不为自动化临时放宽。

## 2. 知识点二：三个高频坑——格式选错、权限卡死、会话 ID 丢失

三个坑全部以官方口径核对（[headless 文档](https://code.claude.com/docs/en/headless)，2026-10-24），flag 集另经本机 v2.1.306 `claude --help` 实测核对。

**坑一：`--output-format` 选错——给脚本的输出被"人类独白"污染**。三格式的消费对象完全不同，选错轻则解析炸、重则 CI 永远绿（脚本从人话里 grep 不出失败）：

| 格式 | 形态 | 给谁消费 | 关键字段/伴生 flag |
|------|------|---------|-------------------|
| `text`（默认） | 纯文本 | 人眼/日志归档 | 无结构，脚本禁用 |
| `json` | **单个** JSON 结果对象 | 一次性取结果的脚本 | `result`（正文）、`session_id`、`total_cost_usd`（含分模型明细）；配 `--json-schema` 时结构化产物在 `structured_output` 字段 |
| `stream-json` | **一行一个** JSON 事件 | 要"边跑边看"的监控/编排 | token 级增量需再加 `--verbose` 与 `--include-partial-messages`；**最后一行**是 result 汇总 |

判据一句话：要不要"边跑边看"——不要就 `json`（一次拿全），要才 `stream-json`；给人看才用 `text`。比 grep 正文更硬的一层是 `--json-schema`：把"输出什么形态"用 JSON Schema 锁死，脚本读 `structured_output` 判业务成败，退出码只兜进程级失败。类比：**`text` 是随手写的信、`json` 是填好的标准表单、`stream-json` 是现场直播——脚本只该消费表单和直播，不该拆信**。

**坑二：headless 无权限交互——要么被拒、要么干等，权限必须预配**。交互会话里审批弹窗有人点，`-p` 会话里没有。官方机制分两段（v2.1.302+）：不指定模式时 `-p` 以 **Manual 档起步**（`manual`，即 02 篇所记 `default` 的官方别名），需要审批的调用**直接被拒**（官方："a call that needs approval is denied unless something approves it"）；若挂了权限宿主（`--permission-prompt-tool` 或 SDK 回调）则反过来**干等宿主回答**。所以 headless 的权限三件套是必配不是可选：

1. **`--allowedTools` 预授权白名单**：权限规则语法（同 02 篇 §3），`Bash(git diff *)` 尾部 `*` 是前缀匹配——**星号前的空格是语义的一部分**（官方提醒：漏了空格的 `git diff*` 会连 `git diff-index` 都匹配上）；反向黑名单 `--disallowedTools` 同形；
2. **`--permission-mode` 定基调**：`dontAsk` = 凡是要问的一律拒（官方定位"locked-down CI"）；`auto` = 分类器模型代你审；`acceptEdits` = 自动收文件编辑、命令仍按规则。三档是 02 篇 §1 模式表在无人值守场景的落地——**bypass 之外有两个中间档，别一步跳到裸奔**；
3. **`--permission-prompts none`**（无人值守闸）：明确声明"没人能批"——会弹窗的一律拒、并告诉 Claude 别重试，顺带移除 `AskUserQuestion` 这类必须有人答的工具；denials 在 stream-json 里成 `permission_denied` 事件、最终结果里汇总为 `permission_denials`，脚本可审计。

类比：**headless 是把家门钥匙交给快递员——`--allowedTools` 是"只准开这三层抽屉"的清单，`--permission-mode dontAsk` 是"开不了的抽屉放门口别硬撬"，`--dangerously-skip-permissions` 才是把整串钥匙交出去（仅限 02 篇说的可丢弃环境）**。

**坑三：会话续做依赖 ID，而 ID 会丢**。`--continue` 的精确边界：只接**当前目录**最近一次会话，且 v2.1.257+ 起**不会**接一个还在运行的后台会话；`--resume` 按 ID/名字/`.jsonl` 转录文件绝对路径恢复，且**按 ID 可跨目录找到本机任意项目的会话**（官方："finds the session by its ID in any project on this machine"）。工程纪律四条：①编排脚本要从 `json` 输出里**抓 `session_id` 存下来**，隔天续做报 ID，不赌"当前目录最近一次"；②给会话起名（`-n/--name`，本机 `claude --help` 在列）后可按名字 resume，比记 UUID 可读；③`--fork-session` 恢复时**分叉新 ID** 不复用原 ID——要在同一恢复点上试两条分支时用；④两个隐藏陷阱：`--no-session-persistence`（不落盘 = 永不可 resume，只给一次性任务用）、会话文件默认受 30 天保留清扫（`cleanupPeriodDays`）——隔月才想起续的任务可能已被清。与 07 篇 §3 的立场互锚不变：resume 救刚崩的会话，落盘协议管隔天续做。

核心图（一次会话从结束到续做的续接时序——两条死路与三条活路全在图上）：

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}"}}%%
sequenceDiagram
    participant You as 你（隔天/救场）
    participant CLI as claude CLI
    participant S as 会话转录（.jsonl）

    Note over S: 会话正常结束或崩溃——已落盘（默认持久化）
    alt --continue：救刚崩的会话
        You->>CLI: claude --continue
        CLI->>S: 接当前目录最近一次<br/>⚠ 不接还在运行的后台会话（v2.1.257+）
        CLI-->>You: 恢复运行
    else --resume：隔天/换机续做
        You->>CLI: claude --resume <ID/名字/.jsonl 路径>
        CLI->>S: 按 ID 可跨目录找本机任意项目（官方原话）
        CLI-->>You: 恢复运行
        opt 同一恢复点试两条分支
            You->>CLI: --fork-session → 分叉新 ID，不复用原 ID
        end
    else --no-session-persistence 的会话
        Note over You,S: ❌ 死路 1：不落盘 = 永不可 resume（只给一次性任务用）
    else 隔月才想起续做
        Note over You,S: ❌ 死路 2：超过 30 天保留期（cleanupPeriodDays）已被清扫
    end
```

读图说明：只有两条死路——没落盘与超过保留期，这正是"ID 会丢"的两种物理解释；`--continue` 依赖"当前目录最近一次"这个隐含条件，`--resume` 才是按 ID 跨目录的续做入口；`--fork-session` 是恢复点上的分支而不是再恢复一次。

**节末自查**：CI 里跑批量整改，三个坑各对应哪条必配项？"CI 永远绿"最可能是哪个坑的哪种形态？

## 3. 知识点三：headless 进 CI——编排四要素

把 headless 钉进流水线，每次编排固定四要素——**输入、输出、权限、预算**，缺一个都是等待中的事故（官方 [headless 文档](https://code.claude.com/docs/en/headless) 2026-10-24 核对 + 本机 v2.1.306 flag 实测）：

| 要素 | 配置面 | 一句话判据 |
|------|--------|-----------|
| 输入 | 管道喂料（`gh pr diff \|`、`cat log \|`）；多轮程序化喂入用 `--input-format stream-json` | 让 Claude 读管道里的 diff，就不需要 Bash 权限去拉数据（官方 PR 审查示例的同款思路） |
| 输出 | `--output-format json` + `--json-schema`（业务判据）；退出码（进程成败）；stream-json 首个 `system/init` 事件的 `mcp_server_errors`（依赖判活） | 三层判据各管一层：业务成败看 `structured_output`，进程成败看退出码，环境残废看 init |
| 权限 | `--allowedTools` 白名单 + `--permission-mode dontAsk/auto` + 仓内 settings allowlist（02 篇 §2）+ `--bare`（跳过本机 hooks/MCP/CLAUDE.md 自动发现，每台机器同一起点——CI 确定性地基，另需 `ANTHROPIC_API_KEY`）；无人值守再加 `--permission-prompts none` | 无人值守 = 权限全预配（§2 坑二），绝不为自动化临时放宽 |
| 预算 | `--max-budget-usd`（花费上限，超支即停）、后台工作默认等 10 分钟（`CLAUDE_CODE_PRINT_BG_WAIT_CEILING_MS` 可调）、SIGTERM 终止退出码 **143** | 无人盯梢时预算是唯一缰绳：模型打转烧的是真钱 |

两个可直接改的形态：

**形态 A：PR 审查机器人**（思路示意，schema 与路径按仓替换）：

```bash
# PR 钩子里：diff 走管道（免 Bash 权限）、json 出结果、白名单限权、预算兜底
gh pr diff "$PR" | claude -p "按 .claude/评审清单.md 审查此 diff，按指定 schema 输出问题清单" \
  --output-format json --json-schema "$(cat review-schema.json)" \
  --allowedTools Read Grep --permission-mode dontAsk \
  --max-budget-usd 2 \
  || { echo "claude 进程失败（退出码 $?）"; exit 1; }
# 业务判据：脚本读 structured_output 的问题数，决定是否 block 这个 PR
```

**形态 B：批量重构编排**——每个子任务一个 git worktree（§4）+ 一份 06 篇剧本文件 + 并行 `claude -p` 进程各自留 `session_id` 可续（§2 坑三）+ 主脚本收口 diff 审查。与交互式多 Agent（10 篇）的分工：CI 无人值守选脚本编排（可控、零实验特性依赖），人在环上的真并行才用 teams。

**节末自查**：四要素里哪两个是"没配就立刻翻车"（被拒/干等），哪两个是"没配会慢慢失血"（烧钱/静默降级）？

## 4. 知识点四：多会话并行——一台机器一个团队

**Git worktree 是并行的正确姿势**：两个会话同仓同分支会互相踩工作区；`git worktree add` 给每个会话独立目录、独立分支，互不感知，最后以分支合并收口。

```bash
git worktree add ../demo01-taskA feature-a   # 会话 A：cd ../demo01-taskA 后启动 claude
git worktree add ../demo01-taskB feature-b   # 会话 B：另一目录另一分支
# 各自完成后按分支正常 merge/review
```

> **规格来源**（2026-09-30 核对）：除手工 `git worktree add` 外，官方 CLI 还内置 `claude --worktree <名字>`（`-w`）——自动在 `<仓库>/.claude/worktrees/<名字>` 建 worktree 并在其中启动会话（[CLI 参考](https://code.claude.com/docs/en/cli-reference)），与本节手工法等价；批量脚本建树时手工法更直接。

核心图（两路并行从拆分到收口的全程时序——正交前提与合并收口都在消息里）：

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}"}}%%
sequenceDiagram
    participant You as 你（tech lead）
    participant W1 as 会话 A（worktree taskA）
    participant W2 as 会话 B（worktree taskB）

    Note over You: 并行前先花两分钟划文件边界——<br/>两个任务都要动 ChatService 就别并行（正交是前提）
    You->>W1: git worktree add + 派发子任务（各闭环一个子任务）
    You->>W2: git worktree add + 派发子任务
    W1-->>You: 完成报告 + diff
    W2-->>You: 完成报告 + diff
    You->>You: 主会话收口审查（两份 diff）→ 按分支 merge/review
    Note over You: 并行度上限是人不是工具——<br/>同时盯三路的审查质量会崩，两路是甜点
```

**读图补充（分工心得）**：①**并行任务要"正交"**——改不同模块/不同文件集的两个任务才适合并行；并行前划文件边界，省两小时合并冲突；②**主会话当"总指挥"**：复杂工程里主会话负责拆任务、派发（内建子代理或开新终端会话）、收口审查，子会话各自闭环一个子任务——你自己就是这个微型团队的 tech lead；③**并行度上限是人不是工具**——实测两路并行是审查质量与吞吐的甜点。

## 5. 知识点五：CLI × Desktop × 远程——多端协同分工

核心表（场景 → 用哪端 → 协同形态）：

| 场景 | 用哪端 | 协同形态 |
|------|--------|---------|
| 现场改码/长任务 | CLI（本机） | 主战场 |
| 通勤/外出轻决策 | Desktop 或远程会话 | 云端会话接续任务，回工位 CLI 收口 |
| 阅读分析/资料讨论 | Desktop | 结论以文字带回 CLI 会话（手动粘贴要点，不靠自动同步） |

**协同心得**：跨端传递的**是结论不是上下文**——在 Desktop 讨论清楚的架构决策，回 CLI 时给的是一段凝练的决策描述（甚至直接让它写进 CLAUDE.md/ADR），不要指望两端的会话状态互通。把"跨端产出落盘为文件"作为习惯，多端才真正协同而非互相追赶。

## 6. 知识点六：一次失败的 headless 任务复盘（闭合性的价值）

核心图（真实教训的三处失配连环爆时序——每处失配对应一闭）：

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}"}}%%
sequenceDiagram
    participant You as 你
    participant CC as Claude（headless，无人盯梢）

    You->>CC: claude -p "优化一下这些文档"（交互式 prompt 原样照搬）
    Note over CC: 失配 ①：范围没闭——全仓都成了它的猎场
    CC->>CC: "优化"无判据 → 自创标准大改一通（失配 ②：判据没闭）
    CC->>CC: 无禁区声明 → 顺手重排了不该动的归档目录
    CC-->>You: text 人类可读输出（未指定 --output-format）
    Note over You: 失配 ③：输出没闭——脚本没法判断成败，废话没法进流水线
    You->>You: 三处失配连环爆：返工 + 回滚归档目录
```

**读图说明（修复后的任务形态）**："只处理 `docs/教程/10-*/` 下的 .md；优化 = 按附件检查单修结构与注释密度；禁止重命名文件；结束时输出 JSON `{"changed": [...], "audit": "pass|fail"}`"。三条经验固化成 headless prompt 模板：**范围闭包（只动哪个目录）+ 判据闭包（改成什么样算对）+ 输出闭包（机器可读的结果）**——三处失配各对应一闭。

## 7. 成本与节奏控制

1. **模型分档**：日常编辑/简单查询用轻量模型，架构决策/疑难杂症上重模型——会话内 `/model` 随时切，别全程重模型烧钱也别全程轻模型受苦；
2. **上下文即成本**：01 篇的 `/clear`/`/compact` 纪律同时是省钱纪律；长会话后半段的每个请求都在为整个历史付费；
3. **批处理思维**：同类小任务攒成一次批任务（"把这三个文件都加注释"）比三次会话便宜且口径一致；
4. **失败恢复**：会话崩了用 `claude --continue` 接续最近会话、`--resume` 选择历史会话——前提还是 01 篇那条：**重要进度已落盘**，会话恢复才有意义。

## 8. 心得总纲（全夹收束）

1. **Agent 工具的成熟度标志，是从"对话"走向"配置"**：规则进 CLAUDE.md、边界进 settings、流程进 skills、门禁进 hooks、任务进 headless——配置资产越厚，对话负担越轻；
2. **信任是分层的**：意愿层（规则）、机制层（权限/hook）、验证层（diff/接口验证）——三层齐备才敢谈并行与自动化；
3. **所有心得的第一性原理是同一条**：Agent 是放大器，放大的既是你的工程能力也是你的工程债——上下文混乱它放大混乱，流程严谨它放大严谨。

## 9. 本篇验证清单

```bash
claude --help                       # 核对本机版本支持的 flag（-p/--output-format/--continue/--resume）
claude -p "本仓 README 第一段是什么？只回答内容"   # 最小 headless 闭环：应原样答出，不改任何文件
git worktree list                   # 并行前检查现存 worktree
```

## 10. 企业级应用场景

> **本节做什么**：§1-§7 回答「headless 怎么用、坑在哪、怎么编排」；本节回答「**真实组织里谁把 Agent 钉进了工程流水线、卡在哪、靠本篇哪个机制接住**」。§10.1 是看图题（每类组织的现场长什么样），§10.2 是照抄题（六个场景各配可照抄工件：CI workflow / schema / 编排脚本 / 命令序列）。与 §11 总结分工：那边收束知识点，这边是组织现场题。**本节零新机制**——所有落点都锚回 §1-§7 已讲过的 flag、字段与纪律。

### 10.1 场景速查总表（按组织形态/研发职能）

| 组织形态/职能 | 现场：这个组织在做什么 | 卡点：为什么这事不好办 | 落点：本篇哪个机制接住 |
|---|---|---|---|
| 平台工程团队 | 给 30+ 微服务仓统一接 PR 评审机器人 | 各仓人审口径漂移，同一问题这里算 blocker、那里没人提 | 评审清单进仓 + headless 自动评审（§1 用法②）+ 编排四要素（§3 形态 A） |
| 平台工程团队 | 每晚定时跑依赖升级检查、文档结构自检修复 | 无人盯梢，任务跑飞、烧钱没人知道 | 定时任务三闭包 prompt（§1 用法③ + §6）+ `--max-budget-usd` 缰绳（§3） |
| 平台工程团队 | CI 里的 Claude 任务时而被拒、时而干等到超时 | 交互会话的审批弹窗在 `-p` 里没人点 | 权限三件套必配（§2 坑二）+ `--bare` 确定性地基（§3 权限要素） |
| 初创/远程团队 | 成员跨时区：通勤端做决策、工位端写码 | 两端会话状态不互通，回工位对不上上下文 | 传结论不传状态 + 跨端产出落盘为文件（§5 协同心得） |
| 初创/远程团队 | 每天早上要一页昨日进展同步全队 | 站会靠人肉回忆昨晚各自动了什么 | 夜间 headless 简报落盘进仓（§1 用法③ + §5） |
| 初创/远程团队 | 没有预算岗，月底才发现 AI 花销失控 | 单任务便宜、批量跑起来烧钱无感 | 模型分档（§7）+ `total_cost_usd` 采集台账（§2 坑一） |
| 外包交付团队 | 验收前一批整改子任务要赶工 | 串行做不完，硬并行又互踩工作区 | worktree 正交并行 + 两路甜点（§4） |
| 外包交付团队 | 子任务各自只动独立文件集，怕合并冲突 | 任务不正交，并行省的两小时全赔进冲突里 | 并行前划文件边界（§4 正交判据）+ 编排收口（§3 形态 B） |
| 外包交付团队 | 验收要留过程证据：改了什么、可否续查 | headless 跑完即散，事后无法追溯 | `session_id` 台账（§2 坑三纪律①）+ json 结果归档（§2 坑一） |
| 开源维护者 | issue 洪峰，分诊打标跟不上 | 一条条开会话分诊，又贵口径又散 | 管道单次提问 + 批处理思维（§1 用法① + §7 第 3 条） |
| 开源维护者 | 贡献者 PR 初审要标准化、反馈要可聚合 | 人审输出格式五花八门，脚本没法统计 | `--json-schema` 锁死输出结构（§2 坑一） |
| 开源维护者 | 隔月回来深挖某条 issue，上下文早已丢失 | `--continue` 只接最近一次，30 天保留期还会清掉旧会话 | `session_id` 台账 + `--resume` 按 ID 跨目录（§2 坑三） |
| 金融合规团队 | 监管要求每笔 AI 自动化操作可归因留证 | Agent 黑箱跑完，说不清它想干什么、被拦了什么 | `permission_denials` 审计 + 结构化结论落档（§2 坑二 + §3 输出要素） |
| 金融合规团队 | 无人值守只读巡检，怕它越权写库删文件 | 权限靠自觉 = 合规事故温床 | 只读白名单 + `dontAsk` + `--permission-prompts none`（§2 坑二三件套） |
| 政企/大厂信息化 | AI 花销要进部门预算台账、按任务归因 | 终端跑完即散，成本说不清、进不了报表 | `total_cost_usd` 逐任务采集（§2 坑一）+ 模型分档（§7） |

> 共同判据一眼看穿：上表能落地的行，全部是「**任务要脱离人在环、被脚本/定时器编排**」——这正是 headless 的定义本身（§1）。反例同样一眼看穿：需要人来点审批、来回追问澄清的任务（架构讨论、疑难联调）一行都没有——那是交互会话的主场，硬塞进 `-p` 只会撞上 §2 坑二的「要么被拒、要么干等」。

### 10.2 重点场景 × 可照抄工件

六个场景按「组织类型｜一句话标题」展开。工件共同口径：**照抄即可独立运行**（引用的辅助文件同场景内给全）；预期表现分两档——**结构性确定**的（参数语义 / schema 结构 / yaml 语法 / 本篇已讲明的 json 字段清单）写原文，**模型行为**的（headless 跑出的自然语言结论）只写形态并以实际运行为准。外围工具（`gh`/`jq`/cron）只负责取送料与结果消费，不属于 Claude 机制面。

#### 场景一｜平台工程团队：PR 审查机器人进 CI

- **组织现场**：平台组维护 30+ 个微服务仓的统一流水线；各仓 PR 评审靠仓主自觉，同一个问题在 A 仓算 blocker、在 B 仓没人提。
- **痛点**：评审标准沉不进工具、执行不标准化；人审吞吐跟不上 PR 洪峰。
- **落点**：§1 用法②（评审清单进仓）+ §3 四要素与形态 A + §2 坑一/坑二。
- **设计要点**：
  1. diff 走管道喂料——Agent 读 stdin 即可干活，全程零命令权限（§3 输入要素）；
  2. `--json-schema` 锁死问题清单结构，脚本只读 `structured_output` 判业务成败，退出码只兜进程失败（§3 输出三层判据）；
  3. `dontAsk` + `--permission-prompts none` 双保险，CI 里绝不干等（§2 坑二）；
  4. `--bare` 抹平 runner 环境差异，每次评审同一起点（§3 权限要素）；
  5. `--max-budget-usd 2` 单 PR 预算封顶，模型打转烧到上限必停（§3 预算要素）。

工件一：评审标准最小起跑版（`.claude/评审清单.md`，按团队口径扩写——这就是 01 篇「规则进文件」的落点）：

```markdown
<!-- .claude/评审清单.md：评审标准沉淀在仓里，headless 每次按同一口径执行 -->
- 变更是否有未处理的错误路径（吞异常、漏判空、漏超时）
- 新增依赖是否必要，有没有更轻的替代
- 敏感信息（密钥/凭证/内网地址）是否出现在代码或日志里
```

工件二：CI workflow 全文（`.github/workflows/claude-pr-review.yml`）：

```yaml
# .github/workflows/claude-pr-review.yml
# 平台工程团队·PR 审查机器人：PR 新开或更新时自动跑 headless 评审。
# 评审口径沉淀在仓内评审清单（规则层），执行标准化且每次口径一致；
# 脚本只消费结构化结果（json 是表单、text 是信——脚本不拆信）。
name: claude-pr-review

on:                      # 触发时机：opened + synchronize——PR 新开与每次推送都重审最新 diff
  pull_request:
    types: [opened, synchronize]

permissions:             # 最小权限面：机器人只读代码、只写 PR 评论，不给写仓权限
  contents: read
  pull-requests: write

# 单 job 三步走：取 diff → headless 评审 → 消费 structured_output 判挡不挡；
# 评审口径的修改只落在评审清单文件里，机器人 workflow 零改动
jobs:
  review:
    runs-on: ubuntu-latest
    steps:
      - uses: actions/checkout@v4
        with:
          fetch-depth: 0        # 拉全历史：gh pr diff 要与 base 分支比对出完整 diff

      # 第一步·输入要素：diff 先落文件再走管道喂给 Agent——
      # Claude 读 stdin 里的 diff 即可干活，全程不需要任何 Bash 命令权限
      - name: 取 PR diff
        run: |
          gh pr diff "${{ github.event.pull_request.number }}" > pr.diff
        env:
          GH_TOKEN: ${{ github.token }}

      # 第二步·输出/权限/预算三要素一次配齐：
      #   输出  = --json-schema 锁死结构；业务成败读 structured_output，进程成败看退出码，三层判据各管一层
      #   权限  = 只读白名单 + dontAsk（要问的一律拒）+ --permission-prompts none（无人值守闸：没人能批）
      #   预算  = --max-budget-usd 2——无人盯梢时预算是唯一缰绳，模型打转烧到 2 美元必停
      #   --bare = 跳过 runner 机器的本机 hooks/MCP/CLAUDE.md 自动发现，每次 CI 同一起点（确定性）
      - name: headless 评审
        run: |
          cat pr.diff | claude -p "按 .claude/评审清单.md 审查此 diff，按指定 schema 输出问题清单" \
            --output-format json \
            --json-schema "$(cat review-schema.json)" \
            --allowedTools Read Grep \
            --permission-mode dontAsk \
            --permission-prompts none \
            --max-budget-usd 2 \
            --bare > review-result.json \
            || { echo "claude 进程失败（退出码 $?）"; exit 1; }

      # 第三步·消费结构化结果：只读 structured_output 的统计字段决定挡不挡 PR——
      # 不 grep 正文人话，从根上杜绝「CI 永远绿」（脚本从人话里 grep 不出失败）
      - name: 按 structured_output 判业务成败
        run: |
          COUNT=$(jq '.structured_output.issues | length' review-result.json)
          echo "评审问题数 = $COUNT"
          if [ "$COUNT" -gt 0 ]; then
            jq -r '.structured_output.issues[] | "- [\(.severity)] \(.file): \(.description)"' \
              review-result.json > comment.md
            gh pr comment "${{ github.event.pull_request.number }}" --body-file comment.md
            exit 1          # 业务判据不通过 → workflow 红、PR 被挡；通过则绿灯合并
          fi
        env:
          GH_TOKEN: ${{ github.token }}
```

工件三：评审 schema 全文（仓根 `review-schema.json`，workflow 第二步 `$(cat review-schema.json)` 读它）：

```json
{
  "$schema": "https://json-schema.org/draft/2020-12/schema",
  "type": "object",
  "description": "PR 评审的结构化产物：Claude 的输出被 --json-schema 锁死成这个形态，落在 json 结果对象的 structured_output 字段里",
  "properties": {
    "pass": {
      "type": "boolean",
      "description": "整单评审结论：true = 无阻塞问题可放行"
    },
    "issues": {
      "type": "array",
      "description": "问题清单，每条一个问题；无问题必须是空数组而不是省略字段",
      "items": {
        "type": "object",
        "properties": {
          "severity": {
            "type": "string",
            "enum": ["blocker", "major", "minor"],
            "description": "问题级别：blocker 必须修、major 应修、minor 可延后"
          },
          "file": {
            "type": "string",
            "description": "问题所在文件路径"
          },
          "description": {
            "type": "string",
            "description": "一句话说清问题与修复建议"
          }
        },
        "required": ["severity", "file", "description"]
      }
    }
  },
  "required": ["pass", "issues"]
}
```

**怎么用**：四个文件入仓即生效——PR 新开或每次推送自动评审。本地想先试一轮：把第一步换成 `git diff main...HEAD > pr.diff`，再逐条跑第二、三步里的命令（`ANTHROPIC_API_KEY` 走本机环境变量）。

**预期表现**（两档口径）：

- **结构性确定**：workflow 通过 yaml 解析、schema 通过 JSON 解析；Claude 的输出落在 json 结果对象的 `structured_output` 字段，形状 = `pass`（boolean）+ `issues` 数组（每项 `severity`/`file`/`description`，无问题时为空数组）；问题数 > 0 时第三步 `exit 1` → workflow 红、PR 被挡，评论以 `- [级别] 文件: 描述` 逐行贴出。
- **模型行为**：`issues` 里每条问题的具体内容（它挑出什么毛病、建议怎么修）**以实际运行为准**——不把模型会说什么写死进脚本预期。

#### 场景二｜金融合规团队：夜间合规巡检留证

- **组织现场**：银行/证券科技部门的仓要过监管检查，「每笔 AI 自动化操作可归因」是硬要求；巡检每晚定时跑、全程无人值守。
- **痛点**：巡检结论说不清——它想干什么、被拦了什么、花了多少钱；权限靠自觉 = 合规事故温床。
- **落点**：§1 用法③（定时任务）+ §2 坑二三件套与 `permission_denials` + §3 输出三层判据与预算要素。
- **设计要点**：
  1. 只读白名单（`Read Grep`），没有 Bash——巡检物理上改不了任何文件（§2 坑二）；
  2. `--permission-prompts none` 明确「没人能批」，被拒动作全部进 `permission_denials` 留档——被拒 = 机制正常工作，这正是审计证据（§2 坑二）；
  3. 结论走 `--json-schema` 锁死结构，违规清单机读归档（§3 输出要素）；
  4. `total_cost_usd` 与 `session_id` 一并落档——成本归因 + 隔天复盘可按 ID resume（§2 坑一/坑三）。

工件一：巡检脚本全文（`scripts/nightly-compliance-scan.sh`，依赖 `claude`/`jq` 在 PATH）：

```bash
#!/usr/bin/env bash
# scripts/nightly-compliance-scan.sh
# 金融合规团队·夜间只读巡检：扫最近一次提交里的合规红线（硬编码密钥/敏感字段进日志/对外输出未脱敏）。
# cron 每晚触发，结果落档为「可归因三件套」——结构化结论 + 权限拒绝记录 + 成本，
# 监管要证据时按日期取档即可。机制锚点：定时任务（§1 用法③）+ 权限三件套（§2 坑二）+ 四要素（§3）。
set -euo pipefail

REPO="${REPO:-/srv/app-repo}"               # 巡检目标仓：全程只读，脚本不写它的任何文件
OUT_DIR="${OUT_DIR:-/var/log/compliance}"   # 证据落档目录：按日期归档，保留期按监管要求另定
STAMP="$(date +%Y%m%d)"
mkdir -p "$OUT_DIR"

cd "$REPO"

# 输入要素：diff 走管道喂料——巡检进程零命令权限也能拿到内容（官方 PR 审查示例的同款思路）
DIFF="$(git diff HEAD~1 HEAD)"              # 只看最近一次提交：夜间任务锚定「今天新增了什么」

# 权限三件套逐项配齐（§2 坑二，无人值守是必配不是可选）：
#   --allowedTools "Read Grep"    只读白名单，没有 Bash——巡检物理上改不了任何文件
#   --permission-mode dontAsk     凡是要问的一律拒（官方 locked-down CI 档），不会干等到超时
#   --permission-prompts none     无人值守闸：明确声明没人能批；被拒动作汇总进 permission_denials 可审计
# 预算要素：--max-budget-usd 5——无人盯梢时预算是唯一缰绳
printf '%s' "$DIFF" | claude -p "按合规红线检查这段代码变更：硬编码密钥、日志打印敏感字段、对外输出未脱敏。只输出结论，不改任何文件。" \
  --output-format json \
  --json-schema "$(cat schemas/audit-schema.json)" \
  --allowedTools Read Grep \
  --permission-mode dontAsk \
  --permission-prompts none \
  --max-budget-usd 5 > "$OUT_DIR/scan-$STAMP.json" \
  || { echo "巡检进程失败（退出码 $?），转人工巡检"; exit 1; }

# 输出要素·三层判据各管一层（§3）：
#   业务成败 = structured_output.violations 是否为空（结构被 schema 锁死）
#   权限审计 = permission_denials——被拒调用全部留档，证明「它想越权但被机制挡住了」
#   成本归因 = total_cost_usd——这笔巡检花的预算，进部门台账
VIOLATIONS=$(jq '.structured_output.violations | length' "$OUT_DIR/scan-$STAMP.json")
DENIALS=$(jq '.permission_denials | length' "$OUT_DIR/scan-$STAMP.json")
COST=$(jq -r '.total_cost_usd' "$OUT_DIR/scan-$STAMP.json")
jq -r '.session_id' "$OUT_DIR/scan-$STAMP.json" > "$OUT_DIR/session-$STAMP.txt"  # 会话 ID 留档：复盘时报 ID resume（§2 坑三）

# 违规非零 → 接贵司告警通道（占位 echo，替换成邮件/IM 真发送）；权限拒绝只记账不告警——被拒 = 机制正常工作
if [ "$VIOLATIONS" -gt 0 ]; then
  echo "[合规] $STAMP 夜检发现 $VIOLATIONS 处违规，证据：$OUT_DIR/scan-$STAMP.json"
fi
echo "[合规] $STAMP 夜检完成：违规 $VIOLATIONS / 被拒调用 $DENIALS / 成本 $COST 美元"
```

工件二：巡检 schema 全文（仓根 `schemas/audit-schema.json`，脚本 `$(cat schemas/audit-schema.json)` 读它）：

```json
{
  "$schema": "https://json-schema.org/draft/2020-12/schema",
  "type": "object",
  "description": "夜间合规巡检的结构化产物：结论字段锁死成 clean + violations，监管取证时结构稳定可机读",
  "properties": {
    "clean": {
      "type": "boolean",
      "description": "true = 本次巡检未踩任何红线"
    },
    "violations": {
      "type": "array",
      "description": "违规清单；无违规为空数组",
      "items": {
        "type": "object",
        "properties": {
          "rule": {
            "type": "string",
            "enum": ["hardcoded-secret", "sensitive-log", "unmasked-output"],
            "description": "踩中的红线：hardcoded-secret 硬编码密钥 / sensitive-log 日志打印敏感字段 / unmasked-output 对外输出未脱敏"
          },
          "file": {
            "type": "string",
            "description": "违规所在文件路径"
          },
          "evidence": {
            "type": "string",
            "description": "证据描述：哪个位置、什么形态的问题（描述形态，不搬运密钥原文）"
          }
        },
        "required": ["rule", "file", "evidence"]
      }
    }
  },
  "required": ["clean", "violations"]
}
```

**怎么用**：crontab 加一行（工作日凌晨 2 点跑）：`0 2 * * *  REPO=/srv/app-repo OUT_DIR=/var/log/compliance /opt/app/scripts/nightly-compliance-scan.sh >> /var/log/compliance/cron.log 2>&1`；违规告警的占位 `echo` 换成贵司邮件/IM 通道即可。

**预期表现**（两档口径）：

- **结构性确定**：脚本通过 `bash -n` 语法校验；`scan-YYYYMMDD.json` 含 `structured_output`（`clean` + `violations` 数组，每项 `rule` 三选一/`file`/`evidence`）、`permission_denials`、`total_cost_usd`、`session_id` 字段；违规数与被拒调用数分别汇总打印进 cron 日志。
- **模型行为**：`violations` 里各条证据的具体描述**以实际运行为准**。

#### 场景三｜开源维护者：issue 洪峰批量分诊

- **组织现场**：热门开源项目 issue 积压上百条，维护者业余时间维护——逐条开会话分诊，又贵口径又散。
- **痛点**：分诊结果无法聚合（人读的散文没法统计）；隔月深挖某条 issue 时上下文早已丢失。
- **落点**：§1 用法①（管道单次提问）+ §2 坑一（json + schema）+ §2 坑三（`session_id` 台账）+ §7 第 3 条（批处理思维）。
- **设计要点**：
  1. 同类小任务攒成一次批任务——比逐个开会话便宜且口径一致（§7）；
  2. 每条结果抓 `session_id` 进台账——隔天深挖报 ID resume，不赌「当前目录最近一次」（§2 坑三纪律①）；
  3. `--max-budget-usd 1` 单条封顶，20 条积压有明确花费上界（§3 预算要素）；
  4. 分类四选一枚举进 schema，分诊结果直接可打 label。

工件一：分诊 schema 全文（仓根 `triage-schema.json`）：

```json
{
  "$schema": "https://json-schema.org/draft/2020-12/schema",
  "type": "object",
  "description": "issue 分诊的结构化产物：分类四选一 + 一行建议，批量脚本按字段直接打标",
  "properties": {
    "category": {
      "type": "string",
      "enum": ["bug", "feature", "question", "docs"],
      "description": "issue 分类，四选一"
    },
    "advice": {
      "type": "string",
      "description": "一行处理建议，给维护者看；不自动回复贡献者——回复由人过目后再发"
    }
  },
  "required": ["category", "advice"]
}
```

工件二：批处理脚本全文（`scripts/issue-triage-batch.sh`，依赖 `gh`/`claude`/`jq`；`gh` 只负责列 issue 与取正文，属外围取送料）：

```bash
#!/usr/bin/env bash
# scripts/issue-triage-batch.sh
# 开源维护者·issue 洪峰分诊：把积压 issue 批量喂给 headless Agent 分类打标。
# 同类小任务攒成一次批任务（§7 批处理思维：比逐个开会话便宜且口径一致）；
# 每个任务的 session_id 追加进台账——隔天要深挖某条 issue 时直接报 ID 续做（§2 坑三纪律①）。
# 依赖：gh、claude、jq 都在 PATH；triage-schema.json 与本脚本同目录。
set -euo pipefail

LEDGER="triage-ledger.tsv"        # 会话台账：issue 号 + session_id + 分类，这是隔天续做的钥匙
: > "$LEDGER.tmp"                 # 每轮重写临时台账：旧 session 超 30 天保留期已被清扫（cleanupPeriodDays），台账跟着最新一轮走

# 逐条分诊：单条失败只跳过、不拖垮整批（headless 的退出码兜进程级失败）
for ISSUE in $(gh issue list --state open --limit 20 --json number -q '.[].number'); do
  echo "== 分诊 issue #$ISSUE =="
  # 输入要素：issue 正文走管道（Agent 不需要 gh/Bash 权限）；输出要素：--json-schema 锁死分类结构
  if ! gh issue view "$ISSUE" | claude -p "给这个开源项目 issue 分类：bug/feature/question/docs 之一，并给一行处理建议" \
        --output-format json \
        --json-schema "$(cat triage-schema.json)" \
        --allowedTools Read Grep \
        --permission-mode dontAsk \
        --max-budget-usd 1 > "issue-$ISSUE.json"; then
    echo "issue #$ISSUE 分诊进程失败，跳过继续"   # 单条失败不拖垮整批（进程级失败由退出码兜住，§3 输出要素）
    continue
  fi
  # 从 json 结果抓字段：session_id 进台账（坑三：不赌「当前目录最近一次」），分类直接可打 label
  SID=$(jq -r '.session_id' "issue-$ISSUE.json")
  LABEL=$(jq -r '.structured_output.category' "issue-$ISSUE.json")
  printf '%s\t%s\t%s\n' "$ISSUE" "$SID" "$LABEL" >> "$LEDGER.tmp"
done

mv "$LEDGER.tmp" "$LEDGER"
echo "批量完成：$(wc -l < "$LEDGER" | tr -d ' ') 条分诊结果；台账（含 session_id）见 $LEDGER"
```

**怎么用**：仓库根目录执行 `bash scripts/issue-triage-batch.sh`；跑完按台账的分类列批量打 issue label；隔天要深挖某条时 `claude --resume <台账里的 session_id>`（按 ID 可跨目录找回，§2 坑三）。

**预期表现**（两档口径）：

- **结构性确定**：脚本通过 `bash -n` 语法校验；每条 issue 产出 `issue-<编号>.json`（含 `result`/`session_id`/`structured_output` 字段）；台账为「编号→session_id→分类」三列 TSV；单条失败只跳过、不中断整批。
- **模型行为**：每条 issue 的分类与建议内容**以实际运行为准**。

#### 场景四｜外包交付团队：交付冲刺 worktree 并行

- **组织现场**：交付团队验收前收到一批整改单（文档注释密度、日志脱敏……），各自只动独立文件集，串行做不完。
- **痛点**：硬并行互踩工作区；headless 跑完即散，某路收口审查不过时无法回到原恢复点返工。
- **落点**：§4（worktree 正交并行 + 两路甜点 + 主会话收口）+ §3 形态 B + §2 坑三（session 台账续做）。
- **设计要点**：
  1. 每个子任务一个 git worktree、独立分支——同仓同分支两个会话必互踩（§4）；
  2. 任务描述自带范围闭包（只动哪个目录）——§6 三闭包第一条在编排清单里的落法；
  3. `acceptEdits` 自动收文件编辑 + `--permission-prompts none`——编辑放行、其余一律拒，不会干等也不会越权（§2 坑二）；
  4. 并行度锁死两路：并行度上限是人不是工具（§4 读图补充③）；
  5. 子任务内部若有后台工作挂住，headless 默认等 10 分钟，可用 `CLAUDE_CODE_PRINT_BG_WAIT_CEILING_MS` 调（§3 预算要素）。

工件：并行编排脚本全文（`scripts/parallel-delivery-sweep.sh`，依赖 `claude`/`jq`；重复执行前先清理上一轮 worktree 与分支）：

```bash
#!/usr/bin/env bash
# scripts/parallel-delivery-sweep.sh
# 外包交付团队·交付冲刺并行：验收前有一批互不相干的整改子任务（各自只动独立文件集）。
# 按 worktree 正交并行法推进（§4）：每个子任务独立目录、独立分支，互不踩工作区；
# 每路 headless 留 session_id 台账（崩了按 ID resume 续做，§2 坑三）；
# 两路为并行甜点——并行度上限是人不是工具，审查质量优先。
# 重复执行前先清理上一轮：git worktree remove ../sweep-<名> + git branch -D <分支名>。
set -euo pipefail

REPO="$(pwd)"
# 子任务清单「任务名:分支名:任务描述」——描述必须自带范围闭包（§6 三闭包第一条：只动哪个目录）
TASKS=(
  "docs-cleanup:feature/docs-cleanup:只处理 docs/ 目录下的 .md，按检查单修结构与注释密度，禁止重命名文件"
  "log-scrub:feature/log-scrub:只把 logger.debug 里的敏感字段换成掩码写法，不动任何业务逻辑"
)

PIDS=()
for T in "${TASKS[@]}"; do
  NAME="${T%%:*}"; REST="${T#*:}"; BRANCH="${REST%%:*}"; PROMPT="${REST#*:}"
  # worktree = 并行的正确姿势：同仓同分支两个会话会互相踩工作区，独立目录独立分支互不感知（§4）
  git worktree add "$REPO/../sweep-$NAME" -b "$BRANCH"
  (
    cd "$REPO/../sweep-$NAME"
    # 权限三件套（§2 坑二）+ 预算兜底（§3）：acceptEdits 自动收文件编辑，
    # 命令类调用仍按规则；配合 --permission-prompts none，会弹窗的一律拒——不会干等也不会越权
    if claude -p "$PROMPT。结束时在最终回复里给出改动文件清单。" \
         --allowedTools Read Grep Edit \
         --permission-mode acceptEdits \
         --permission-prompts none \
         --max-budget-usd 5 \
         --output-format json > "$REPO/../sweep-$NAME.result.json"; then
      # session_id 进台账：这一路收口审查不通过时，按 ID resume 回到同一恢复点返工（不重跑全任务）
      SID=$(jq -r '.session_id' "$REPO/../sweep-$NAME.result.json")
      printf '%s\t%s\n' "$NAME" "$SID" >> "$REPO/../sweep-session-ledger.tsv"
      echo "[$NAME] 完成，结果见 sweep-$NAME.result.json"
    else
      echo "[$NAME] headless 失败（退出码 $?），可按台账 session_id resume 续做"
    fi
  ) &
  PIDS+=("$!")        # 记录子进程号；两路真并行（人的审查带宽是上限，不加第三路）
done

wait                  # 等全部并行子进程退出，再进入收口阶段

# 收口（§4 读图补充②）：主会话当 tech lead——逐份 diffstat 审查，通过才按分支 merge/review
for T in "${TASKS[@]}"; do
  NAME="${T%%:*}"
  ( cd "$REPO/../sweep-$NAME" && git diff --stat > "$REPO/../sweep-$NAME.diffstat.txt" )
done
echo "全部子任务结束：diffstat 与 result.json 已落盘；主会话逐份审查后按分支 merge/review"
```

**怎么用**：在交付仓根目录 `bash scripts/parallel-delivery-sweep.sh`；跑完逐份读 `sweep-<名>.diffstat.txt` 与 `sweep-<名>.result.json`，你自己（或主会话）当 tech lead 逐份审查，通过才按分支 merge/review；某路要返工时 `claude --resume <台账里的 session_id>`。

**预期表现**（两档口径）：

- **结构性确定**：脚本通过 `bash -n` 语法校验；两路并行时生成两个 worktree 目录、两条分支、两份 `result.json` 与台账 `sweep-session-ledger.tsv`；任一路失败不打断另一路，失败信息提示按台账 `session_id` resume。
- **模型行为**：每一路的改动内容与改动文件清单**以实际运行为准**——收口审查别省，这正是「主会话当 tech lead」的本意（§4）。

#### 场景五｜初创/远程团队：夜间简报与多端决策落盘

- **组织现场**：8 人远程团队跨三个时区；通勤/出差用 Desktop 或远程会话做轻决策，回工位用 CLI 写码。
- **痛点**：站会同步靠人肉回忆；两端会话状态不互通，回工位对不上上下文。
- **落点**：§1 用法③（定时任务）+ §2 坑一（text 给人眼）+ §5（传结论不传状态 + 跨端产出落盘为文件）。
- **设计要点**：
  1. 简报落盘进仓——多端可见的事实源是文件不是会话（§5）；
  2. 给人眼的输出用 `text`（信纸）：这任务没有下游脚本，按 §2 坑一判据「给谁消费」选格式；
  3. Desktop 端讨论的结论回 CLI 后用 headless 整理成 ADR 草稿——传的是结论文本，`dontAsk` 下零工具调用、零写权限，草稿由脚本重定向落盘。

工件一：简报脚本全文（`scripts/daily-brief.sh`）：

```bash
#!/usr/bin/env bash
# scripts/daily-brief.sh
# 分布式小团队·跨时区同步：夜间 headless 生成「昨日进展简报」落盘为仓内文件。
# 早上各时区同事直接读文件——跨端协同传的是落盘文件，不是会话状态（§5 协同心得）。
# text 格式给人眼（§2 坑一：这任务没有下游脚本，人看的用 text；信就该用信纸写）。
set -euo pipefail

REPO="${REPO:-$(pwd)}"
BRIEF="$REPO/docs/briefs/$(date +%Y-%m-%d).md"   # 简报落盘进仓：多端可见的事实源就是这个文件
mkdir -p "$(dirname "$BRIEF")"
cd "$REPO"

# 输入要素：git log 走管道（Agent 不需要 git 权限）；prompt 三闭包：范围（这份记录）+
# 判据（三节结构）+ 输出（面向站会的一页简报），闭合性就是安全性（§1 用法③心得）
git log --since="24 hours ago" --oneline | \
  claude -p "把这份提交记录整理成一页简报：昨天完成了什么 / 进行中 / 风险各一节，面向第二天早上的站会" \
  --output-format text \
  --allowedTools Read \
  --permission-mode dontAsk \
  --max-budget-usd 1 > "$BRIEF" \
  || { echo "简报生成失败（退出码 $?）"; exit 1; }

echo "简报已落盘：$BRIEF（各端直接读文件，不传会话）"
```

工件二：定时触发（crontab 一行，工作日 7:30 生成、赶在亚太时区站会前）：

```bash
# crontab -e 追加一行：工作日早上 7:30 自动生成简报（§1 用法③：定时任务）
30 7 * * 1-5  REPO=/srv/team-repo /opt/team/scripts/daily-brief.sh >> /var/log/daily-brief.log 2>&1
```

工件三：Desktop 结论 → ADR 草稿的落盘命令（每次 Desktop 讨论完、回工位后手动执行一次）：

```bash
# 传的是结论文本不是会话状态（§5 协同心得）：结论贴进 prompt，Agent 只做格式化；
# dontAsk 下零工具调用、零写权限，草稿由脚本重定向落盘——多端协同落盘为文件
claude -p "把这段决策整理成 ADR 草稿：背景 / 决策 / 备选方案 / 取舍理由四节。<把 Desktop 讨论的结论要点贴在这里>" \
  --output-format text \
  --permission-mode dontAsk > "docs/adr/$(date +%Y%m%d)-decision-draft.md"
```

**怎么用**：工件一 + 工件二装到一台常开机器即全自动；工件三是「每次跨端讨论完」的手动收口动作——贴结论、回车、得草稿，再人工过目后归档。

**预期表现**（两档口径）：

- **结构性确定**：脚本通过 `bash -n` 语法校验；简报与 ADR 草稿分别落在 `docs/briefs/<日期>.md` 与 `docs/adr/<日期>-decision-draft.md`；`dontAsk` 下两条命令都不会触发任何工具调用。
- **模型行为**：简报三节与 ADR 四节的具体文字**以实际运行为准**。

#### 场景六｜政企/大厂信息化：AI 成本台账与模型分档治理

- **组织现场**：信息化部门几十个 headless 任务在跑，AI 花销要进部门预算、按任务归因，月底出报表。
- **痛点**：终端跑完即散，成本说不清、进不了报表；全员一个模型档位——要么烧钱要么受苦。
- **落点**：§2 坑一（json 结果对象自带 `total_cost_usd`，含分模型明细）+ §7 第 1 条（模型分档）+ §3 预算要素。
- **设计要点**：
  1. 每笔任务跑完立刻采 `total_cost_usd` 进 CSV 台账——字段结构性确定，不靠事后翻终端历史；
  2. 模型档位走环境变量配置：轻任务配轻量档、难任务上重档（§7——分档本身是省钱第一杠杆）；
  3. `session_id` 一并进台账：成本可追溯到具体会话（§2 坑三）。

工件：成本台账脚本全文（`scripts/cost-ledger.sh`，依赖 `claude`/`jq`；模型别名用环境变量注入，不硬编码进脚本）：

```bash
#!/usr/bin/env bash
# scripts/cost-ledger.sh
# 政企信息化部门·AI 花销进部门预算台账：批量 headless 任务逐条采集 total_cost_usd
# （json 结果对象的标配字段，含分模型明细，§2 坑一），追加成 CSV——
# 月底成本归因直接出报表，不用翻终端历史。模型分档本身就是省钱第一杠杆（§7 第 1 条）。
# 模型别名走环境变量（各司 /model 列表口径不同，禁止硬编码在脚本里）。
set -euo pipefail

MODEL_LIGHT="${MODEL_LIGHT:?请在环境变量配置轻量档模型别名}"
MODEL_HEAVY="${MODEL_HEAVY:?请在环境变量配置重档模型别名}"
LEDGER="ai-cost-ledger.csv"

# 表头只在首次建档时写；列 = 日期 / 任务名 / 模型档位 / 会话 ID / 美元成本
[ -f "$LEDGER" ] || echo "date,task,model,session_id,cost_usd" > "$LEDGER"

# 采集一笔任务：跑 headless → 抓 session_id 与 total_cost_usd → 追加进台账
run_task() {
  local TASK_NAME="$1" MODEL="$2" PROMPT="$3"
  claude -p "$PROMPT" \
    --model "$MODEL" \
    --output-format json \
    --permission-mode dontAsk \
    --max-budget-usd 2 > "/tmp/ai-task-$TASK_NAME.json" \
    || { echo "[$TASK_NAME] 进程失败（退出码 $?），本条不进台账"; return 1; }
  # total_cost_usd / session_id 是 json 结果对象的结构性字段（以实际数值为准）
  printf '%s,%s,%s,%s,%s\n' \
    "$(date +%F)" "$TASK_NAME" "$MODEL" \
    "$(jq -r '.session_id' "/tmp/ai-task-$TASK_NAME.json")" \
    "$(jq -r '.total_cost_usd' "/tmp/ai-task-$TASK_NAME.json")" >> "$LEDGER"
}

# 轻任务配轻量档、难任务上重档——别全程重模型烧钱也别全程轻模型受苦（§7 模型分档）
run_task "docs-lint"  "$MODEL_LIGHT" "检查 docs/ 下新增文档的章节编号连续性，输出问题清单" \
  || true
run_task "api-review" "$MODEL_HEAVY" "审查 src/api/ 最近一次提交的接口设计，输出评审意见" \
  || true
echo "台账已更新：$(tail -n +2 "$LEDGER" | wc -l | tr -d ' ') 条任务记录 → $LEDGER"
```

**怎么用**：`MODEL_LIGHT=<轻量档别名> MODEL_HEAVY=<重档别名> bash scripts/cost-ledger.sh`（别名以本机 `/model` 列表为准）；要治理的任务仿照 `run_task` 两行扩进脚本，cron 月底聚合 CSV 出报表。

**预期表现**（两档口径）：

- **结构性确定**：脚本通过 `bash -n` 语法校验；台账 CSV 表头固定为 `date,task,model,session_id,cost_usd`、每任务一行；未配模型别名时脚本直接报错退出（`:?` 守卫）。
- **模型行为**：`cost_usd` 的具体数值与任务产出的结论内容**以实际运行为准**。

**节末自查**：把六个场景翻回 §10.1 速查表逐行验一遍——为什么表里没有一行「需要人来点审批」的任务？答：headless 的舞台是无人值守，凡要人审批/来回澄清的任务留在交互会话——这正是 §2 坑二的权限第一课（Manual 档起步即拒、没人能批就别发起），也是本篇「闭合性就是安全性」的组织级推论。

## 11. 总结

- headless 三用法（管道提问/CI 评审/定时任务），闭合性 prompt + 仓内权限是安全双保险；三格式给三种消费者（信/表单/直播）；
- 权限三件套必配（allowedTools/mode/prompts none），Manual 档起步被拒、挂宿主干等——无人值守权限全预配；
- 续做靠 session_id 落盘 + resume 按 ID 跨目录；两条死路（不落盘/30 天清扫）；四要素编排（输入/输出/权限/预算）；
- worktree 并行两路为甜点，任务正交是前提，主会话当 tech lead；多端协同传结论不传状态，跨端产出落盘为文件；
- 成本控制 = 模型分档 + 上下文纪律 + 批处理 + 进度落盘。全夹终：工具配置化的厚度，决定你使用 Agent 的段位。

### 合上书自测

1. `-p` 与 `--output-format` 怎么组合让 Agent 变成管道命令？三种输出格式各给谁消费？
2. headless prompt 的「三闭包」（范围/判据/输出）是什么？§6 复盘里的三个失配各对应哪一闭？
3. `--continue` 与 `--resume` 的语义差别是什么？为什么「隔天续做」不能依赖 resume？两条"不可恢复"死路各是什么？
4. worktree 并行为什么要求任务正交？并行度甜点是多少，瓶颈在工具还是在人？
5. 多端协同「传结论不传状态」——回传前应在 Desktop 端完成哪个转化步骤？
6. `--json-schema` 与退出码各判哪一层成败？`mcp_server_errors` 让 CI 能捕获什么？
7. headless 权限三件套（`--allowedTools`/`--permission-mode`/`--permission-prompts none`）各拦哪类事故？`Bash(git diff *)` 星号前的空格为什么不能丢？
8. headless 编排四要素是什么？`--bare` 为什么是 CI 确定性地基？

下一步：06 篇讲实战剧本与 prompt 模板库——单次任务怎么交（三段式骨架与五个即用剧本）。
