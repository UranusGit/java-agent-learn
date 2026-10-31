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

## 10. 总结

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
