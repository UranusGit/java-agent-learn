# 子 Agent 编排

> **定位**：本篇讲多智能体的第一形态——主 Agent 委派子 Agent：三种声明方式、`agent_spawn` 的同步/后台双模式、后台任务的反向通知、七个编排工具、流式转发与安全边界，约 35 分钟。读者画像：**初学者按序读**——§1 先想明白"为什么要委派"（一段话讲透），§2-3 是本篇核心（声明怎么写、spawn 怎么跑，各有一张图），§4-5 是工具清单与通知机制（扫一遍知道有这些能力），§6-8 是安全与进阶（平台化时再精读）；§3.1 与 §6.1 把"能并行多少、能套多深、该不该派"算成可核对的账。前置阅读：[教程 26-AgentScopeJava框架/04-工具系统全解]（子 Agent 编排本质是一组内置工具）、09 篇（为什么需要委派——上下文预算）。`SubagentDeclaration` / `AgentSpawnTool` / `SubagentsMiddleware` / `DynamicSubagentsMiddleware` 均 javap 实证存在于 2.0.3。

## 1. 为什么需要委派

主 Agent 直扛所有事的问题不是"做不到"而是**上下文会爆**：读 20 个文件做调研，过程材料全挤进主对话。委派的本质是**上下文隔离**——子 Agent 是一个临时实例，在**自己的会话**里跑完任务，只把最终结果作为一条工具结果交回父对话。主对话保持精瘦。类比：项目经理自己读 20 份标书会把自己桌子堆满，派个专员去读、只交回一页结论——桌子始终干净，结论一份不少。

官方口径的委派判据：任务"可独立处理、上下文重、可并行"才值得 spawn（spawn = 生成/派生一个实例，下同）；短平快的活直接在主对话干。**先猜后验**：如果把"读 20 个文件"交给子 Agent，父上下文里最终多了几条消息？（答案：一条工具结果——子 Agent 的全部过程都留在它自己的会话里。）

❓ 一问自查：什么样的任务不值得 spawn？（答案：短平快、过程材料少的——比如"把这句话翻译一下"；spawn 有构建开销，收益抵不过成本。判据：可独立处理、上下文重、可并行，三条都不占就别派。）

## 2. 三种声明方式

子 Agent 的声明三来源，构建时合并：

| 方式 | 适用 | 怎么配 |
|---|---|---|
| 内置 `general-purpose` | 通用兜底（镜像主 Agent 能力、共享主工作区） | 总是可用，零配置 |
| 工作区 spec 文件 | 项目特有、可版本控制 | `workspace/subagents/<id>.md`（文件名即 agent_id） |
| 编程式声明 | 运行时才确定（远程、动态） | `builder.subagent(SubagentDeclaration...)` |

工作区 spec 的 frontmatter 全字段（官方文档实证，重点标注）：

```markdown
<!-- workspace/subagents/reviewer.md -->
---
description: 代码评审专家。当用户需要 review PR、找代码问题时使用。   # 必填：模型决定委派与否的唯一依据
workspace:
  mode: isolated            # isolated（默认，独立工作区）| shared（与父共享）
model: openai:gpt-4o-mini   # 可选；不写继承父 Agent
steps: 8                    # 可选；单次最大迭代数
temperature: 0.2            # 可选；覆盖生成参数
hidden: false               # true 时不出现在模型可见列表（仍可程序化 spawn）
mode: subagent              # primary / subagent / all（默认）；primary 禁止被 spawn
tools: [read_file, grep_files]   # 可选；工具白名单
---

你是一个专注代码评审的子 agent……（正文 = 子 Agent 的系统提示）
```

编程式等价形态（`SubagentDeclaration.builder()`，javap 实证）：

```java
// AgentScope Java 2.0.3
import io.agentscope.harness.agent.subagent.SubagentDeclaration;

// 子 Agent 声明的 model 只收字符串 id（javap 实证无 Model 重载），经 ModelRegistry 解析；
// 想让它用显式 builder 所建实例：启动时命名注册——named 匹配优先于 SPI（resolve 源码实证）
io.agentscope.core.model.ModelRegistry.register("reviewer-model",
        OpenAIChatModel.builder()
                .baseUrl("https://api.deepseek.com/v1")   // 审查子 Agent 用推理档
                .apiKey(System.getenv("DEEPSEEK_API_KEY"))
                .modelName("deepseek-reasoner")
                .build());

builder.subagent(SubagentDeclaration.builder()
        .name("reviewer")
        .description("代码审查专家。当用户需要 review PR、找代码问题时使用。")
        .workspaceMode(WorkspaceMode.ISOLATED)
        .model("reviewer-model")            // 命中上面的命名注册；未注册时才按 SPI 找 dashscope 扩展
        .steps(8)
        .tools(List.of("read_file", "grep_files"))
        .build());
```

> **💡 提示**：`description` 写"它是谁"不如写"什么时候用它"——"代码评审专家"远不如"当用户要 review PR、找代码风格问题时使用"有效，这是模型决定是否委派的唯一依据。类比招聘 JD：写"资深工程师"不如写"负责 PR 评审与风格把关"——模型是照着 description 判断"这活该不该派给他"的。

## 3. agent_spawn：同步与后台

主 Agent 推理时像调普通工具一样调 `agent_spawn`，**`timeout_seconds` 参数决定执行模式**。先用一张时序图把两种模式与反向通知串起来。

读图引导：上半段是同步路径（等结果），下半段是后台路径（拿 task_id 先走、结果以后提醒送回）。

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}"}}%%
sequenceDiagram
    autonumber
    participant P as 主 Agent（父）
    participant S as 子 Agent（独立会话）

    rect rgb(235, 242, 250)
        note over P,S: 同步模式（timeout_seconds > 0）
        P->>S: agent_spawn(id, task, timeout=30)
        S-->>P: 结果作为工具结果返回（源会话不变瘦）
    end
    rect rgb(235, 250, 240)
        note over P,S: 后台模式（timeout_seconds = 0）
        P->>S: agent_spawn(id, task, timeout=0)
        S-->>P: 立即返回 task_id（子继续在后台跑）
        P->>P: 主对话继续其他工作
        S-->>P: 完成后以 system-reminder 注入下一轮推理
    end
```

- **`> 0`（默认 30，上限 600）——同步**：父在这一步等结果，结果即工具返回值；超时后**自动升格为后台任务**（`status: timeout_promoted` + `task_id`），子 Agent 继续跑不死；
- **`= 0 ——后台**：立即返回 `task_id`，子 Agent 在后台跑。

应用侧可以强行改写模型的选择（编排层要确定性时）——`RuntimeContext` 放 `AgentSpawnTool.CTX_FORCE_SYNC = true`（javap 实证常量所在类），可选 `CTX_FORCE_SYNC_TIMEOUT_SECONDS` 指定硬超时；强制同步超时**直接中断不升格**。同一轮多个同步 spawn 可并行推进（Toolkit 默认 `parallel=true`），父等齐这批结果再进下一轮推理——一次天然的 fan-out / fan-in。

读图引导：三个互不依赖的子任务并行开跑，父在一轮推理里等齐三份结果；有依赖的 D 必须等上游结果后再派发。

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}", "flowchart": {"curve": "basis", "wrappingWidth": 280, "nodeSpacing": 14, "rankSpacing": 20}}}%%
flowchart LR
    R["主 Agent 一轮推理"] --> A["spawn A<br/>调研模块 1"]
    R --> B["spawn B<br/>调研模块 2"]
    R --> C["spawn C<br/>扫描依赖"]
    A --> W["等齐 barrier<br/>（同轮并行推进）"]
    B --> W
    C --> W
    W --> MERGE["合并三份结果<br/>进入下一轮推理"]
    MERGE --> D["依赖上游结果<br/>再派发 D"]
```

### 3.1 并行、嵌套与超时：框架给的三条硬边界

把"能开多少、能套多深、等多久"三件事分开看，默认值都在 2.0.3 里可查：

| 边界 | 默认/上限 | 实证落点 | 生产含义 |
|---|---|---|---|
| 单次同步等待 | 默认 30s，上限 600s | `AgentSpawnTool` 的 `timeout_seconds` 参数说明与 `MAX_TIMEOUT_SECONDS = 600` | 超过上限的值不会生效；长任务用后台模式 |
| 嵌套深度 | `MAX_SPAWN_DEPTH = 3` | `AgentSpawnTool` 常量与 `nextDepth > MAX_SPAWN_DEPTH` 判断 | 深链超过 3 层直接返回错误字符串，不抛异常 |
| 单轮并行度 | 无框架上限，`Toolkit` 默认 `parallel=true` | `Toolkit` 默认配置 + spawn 工具说明"同轮多个同步调用并行" | 并行度 = 模型一轮里发起的调用数，**没有内置信号量** |
| 子 Agent 迭代步数 | `steps = 10` | `SubagentDeclaration.Builder.steps` 默认值 | 子 Agent 不是无限跑，超步数按 `MAX_ITERATIONS` 收口 |
| 后台任务投递 | 每次提醒最多 10 条结果/摘要 | `MAX_DELIVERIES_PER_REMINDER = 10`、`MAX_TASK_SUMMARY_ENTRIES = 10` | 第 11 条起提示 `... and N more — call task_list()` |

两个容易误解的点：

1. **"叶子"与"深度 3"不是同一条防线**。标准路径创建的子 Agent 走 `asLeafSubagent()`（不再挂子 Agent 中间件，提示词里明写 "NO spawning further subagents"），这是常规形态；`AgentSpawnTool` 仍保留 `MAX_SPAWN_DEPTH = 3` 的计数器，服务自定义/嵌套装配的场景。排查"为什么子 Agent 不能再派活"时先看是哪条路径。
2. **并行没有内置限流**。`WorkspaceTaskRepository` 的后台执行用 `Executors.newCachedThreadPool(...)`（sources 实证），同步并行由 `Toolkit` 的 Reactor 调度决定——两者都不替你封顶。生产上要自己加并发闸（信号量 / 有界线程池 / `Toolkit(parallel=false)`），否则一次模型"批量派 20 个"就会同时打 20 条模型调用链。

容量估算（**前提**：每个子 Agent 每步至少 1 次模型调用，父轮 fan-out 为 F，单实例并发会话数为 S，子 Agent 平均步数为 s）：

`峰值在途模型调用 ≈ F × S × s`；若模型网关配额为 Q（并发请求上限），则必须满足 `F × S × s ≤ Q × 0.7`（留 30% 给重试与主 Agent）。例：F=5、S=20、s=8 → 800 个潜在并发调用；Q=200 时单实例就超了 4 倍，必须把 F 或 S 降下来，或在网关层排队。监控上至少记三个数：同轮 spawn 数（F）、活跃父会话数（S）、子 Agent 步数分布（s 的 P95）——没有这三个数，限流只能靠猜。

一个反直觉的结论：并行度越高，总 token 越省不了（每个子任务仍要付自己的系统提示），省的是**墙钟时间**——`T_wall ≈ max(子任务) + 合并` 而不是 `Σ(子任务)`。用并行换时间，不要用并行换成本。

### 3.2 上下文隔离的量化：父对话到底多承担多少

"隔离"不是抽象词，可以按 token 算。标准路径下子 Agent 有**独立的 sessionId**（`DefaultAgentManager` javadoc 明说"sessionId 独立于父会话分配"），父对话新增的只有：一次 `agent_spawn` 调用（工具调用结构约 +10 token + 参数）+ 一条工具结果（+8 token + 结果文本）。也就是：

`父上下文增量 ≈ 结果 token + 30`（结果为空时也有结构开销）

对照"父自己干"：`父上下文增量 ≈ 全部中间步骤的 (输入 + 输出 + 工具结果)`。算例（**假设**）：调研任务子 Agent 跑 8 步、每步 6k 输入 / 0.8k 输出、工具结果 2k，父自己干会在父对话里累积约 `8×(0.8k+2k)=22.4k` token 的中间材料（输入部分本来就要携带，不计增量）；子 Agent 只回一条 1k token 的结论，父增量 ≈1k+30。**隔离省下的是父对话每轮重复携带的 22.4k**，不是总计算量——总计算量反而因为子 Agent 的独立系统提示与重复读文件而变大（§6.1）。

隔离的边界也要说清：`workspace.mode: shared` 时子 Agent 直接用父工作区，**上下文隔离仍在、文件隔离没有**——子 Agent 写坏的文件父 Agent 立刻看得见。要文件也隔离就用默认 `ISOLATED`（独立子目录）；但隔离不是安全边界，真正的权限与沙箱仍在父/子各自的配置里（06/11 篇）。

### 3.3 超时该设多少：用分位数定，不用拍脑袋

同步超时的本质是**父轮愿意为子任务等多久**。设子任务时长的 P50/P95/P99 分别为 8s/35s/90s，则：

- `timeout = 30s`：落在 P50（8s）与 P95（35s）之间，能同步拿回大部分结果，长尾转后台——父轮不会被拖死，但会让"多一次提醒"成为常态；
- `timeout = 60s`：覆盖到 P95 以上，同步率明显提升，代价是慢任务把父轮拖到 60s；
- `timeout = 600s`（上限）：几乎不会升格，但父轮可能被一个卡死的子任务拖 10 分钟。

判据：**交互式场景按 P95 定（30–60s），批处理场景按 P99 或直接后台模式**。升格不是失败——`timeout_promoted` 会带着 `task_id` 回来，子任务继续跑；真正要避免的是"父轮长时间空等"。如果业务必须确定性同步（编排层不允许后台），用 `CTX_FORCE_SYNC` + 一个比 P99 更短的硬超时，接受"超时即中断"的语义（§3）。

最后一个数：超时升格率（`timeout_promoted` 次数 / spawn 次数）超过 30%，说明 timeout 定低了或子任务该改后台。

## 4. 七个编排工具

| 工具 | 职责 | 备注 |
|---|---|---|
| `agent_spawn` | 创建子 Agent（同步或后台） | 返回 `agent_key` 实例句柄 |
| `agent_send` | 向已有子 Agent 追加消息 | 按 `agent_key` 或 `label` 寻址 |
| `agent_list` | 列当前活跃子 Agent | — |
| `task_output` | 按 `task_id` 查后台任务结果 | 可阻塞可非阻塞 |
| `wait_async_results` | barrier：等指定任务全部完成 | `task_ids="id1,id2"` 或 `wait_all=true` |
| `task_cancel` | 取消后台任务 | 任意节点可调（共享存储下） |
| `task_list` | 列所有后台任务状态 | — |

**职责分界**：`agent_spawn`/`agent_send` 管**实例**（建、联），`task_output`/`wait_async_results`/`task_cancel`/`task_list` 管**后台任务结果**（查、等、取消），桥梁是 `task_id`。类比外卖系统：spawn/send 是"下单、催单"，task 系列是"查单、等餐齐、退单"，`task_id` 是订单号。与 `todo_write`（12 篇任务清单——Agent 给自己列的待办）是两回事，别混。

❓ 一问自查：`task_output` 和 `wait_async_results` 的分工？（答案：前者查**单个**任务的结果（可等可不等）；后者是 barrier 等**一组**任务全部完成——三份并行调研等齐再汇总就用它。）

> **⚠️ 注意**：`wait_async_results` 不传 `task_ids` 也不传 `wait_all` 时只等"任意一条消息到达"（inbox-any 语义），**不是 wait-all**——要等齐一组必须显式给参数。

## 5. 后台反向通知：不用轮询

后台任务完成后，**下一次推理开始前**框架把结果作为系统提醒自动注入对话末尾：

```text
<system-reminder>
后台任务已交付：
- task_id=xxx，agent=research-analyst，status=COMPLETED
  结果摘要：...
</system-reminder>
```

主 Agent 看到 reminder 自然接续——**不需要在 prompt 里教模型"记得调 task_output 轮询"**（那是老版本做法；轮询 = 反复主动去查"好了没"，通知 = 好了主动送上门，后者省心且省 token）。反向通知、barrier 等待、主动查询三种收集方式按场景选：默认靠通知；必须等齐时用 barrier（结果直接写进本次工具返回）；想中途看进度用 `task_output(block=false)`。通知本身也有容量边界：每次提醒最多聚合 10 条结果、SYSTEM 里的任务摘要最多 10 条，超出会折叠成"还有 N 条，调 `task_list()`"（`SubagentsMiddleware` 常量实证）。批量派 50 个后台任务的场景，别指望一条提醒把 50 份结果全带回来——要么分批 barrier，要么让父主动 `task_list` 再按需取。

## 6. 隔离、持久与安全边界

- **ISOLATED（默认）**：子 Agent 独立工作区（自动开子目录），运行时状态按"父 sessionId × 用户"分桶——同一用户在不同对话 spawn 同名子 Agent 互不污染；**SHARED**：直接用主工作区（`general-purpose` 即此类）。
- **persistSession(true)**：按 `(parentSessionId, agentId, label)` 生成确定性 key，多次 spawn 复用同一子 Agent 实例（对话历史保留）——适合"跨轮次积累"的助手。
- **递归保护**：子 Agent 不能再 spawn 子 Agent（强制叶子），另有 3 层硬上限——编排深度失控在框架层就被闸死。
- **权限继承**：父的所有 DENY 规则自动传给子（`inheritParentPermissions(false)` 可关）——**安全边界不因委派而松动**；Plan Mode 下 spawn 的子 Agent 自动继承只读限制（12 篇）。
- **userId 透传**：父的 `RuntimeContext.userId` 自动带到子，多租户隔离链不断（07/08 篇的隔离体系在委派下依然闭合）。

### 6.1 失败传播与成本放大：委派不是免费的

委派的收益是**父上下文变瘦**，代价是**总 token 变多**——两笔账要分开记。失败传播先看一张表：

| 失败位置 | 父 Agent 看到什么 | 父流会挂吗 | 处置 |
|---|---|---|---|
| 同步子 Agent 内部报错 | 一条工具结果（错误文本） | 不会（错误被捕获成结果） | 父可重试/换 agent；监控工具结果状态 |
| 同步等待超时 | `status: timeout_promoted` + `task_id` | 不会 | **不要重试同一任务**，它已在后台继续跑 |
| 强制同步超时（`CTX_FORCE_SYNC`） | `status: timeout` | 不会 | 子 Agent 被中断，需重新派发 |
| 后台任务失败/取消 | 终态 `FAILED` / `CANCELLED`，随下一次提醒或 `task_output` 返回 | 不会 | 父必须显式检查终态，别把"没结果"当"还在跑" |
| 远程子 Agent 不可达 | 工具结果错误 | 不会 | 失败隔离生效，降级到本地或稍后重试 |

后台任务的状态机是 `PENDING → RUNNING → COMPLETED | FAILED | CANCELLED`，后三者 `isTerminal() == true`（`TaskStatus` sources 实证）——**`FAILED` 也是终态**，不会被反向通知"重试"。父 Agent 的提醒里如果只看到"已完成 N 个"，要区分完成与失败，别用"收到提醒"当成功判据。

成本放大公式（**前提**：子 Agent 不使用 prompt cache 复用、父上下文已含系统提示）：

`C_委派 = C_父轮 + Σ_i (s_i × (I_i + O_i) × P) + C_结果注入`

其中 `s_i` 是第 i 个子 Agent 的步数，`I_i/O_i` 是每步输入/输出 token，`P` 是单价，`C_结果注入` 是子结果写回父上下文后的后续轮次重复计费。对照"父自己干"的 `C_直干 ≈ 直接执行步数 × (当前父上下文 + 新增) × P`。

算例（**假设**，仅示范量级）：子 Agent 8 步、每步输入 6k token、输出 0.8k；父直接干需要 25k token 输入。子任务自身 ≈ 8×(6k+0.8k)=54.4k token；加父轮 1k 与结果注入 0.5k，总计 ≈55.9k，**约为直干的 2.2 倍**。但父上下文从"25k 过程材料"降到"1 条结果"——如果这 25k 会在后续 10 轮里反复计费，直干的真实成本是 `25k × 10 = 250k`，委派反而便宜 4 倍多。**判据**：过程材料会被后续轮次反复携带 → 委派；一次性、短小的活 → 别派。

把上面的账压成一张决策表（阈值是工程经验，按团队成本改）：过程材料 > 10k token 且后续还要多轮 → 派；单次 < 3k token 且无并行收益 → 不派；需要看中间步骤 → 不派（子 Agent 只回终态）。

## 7. 流式转发：父流里看子 Agent 干活

父用 `streamEvents` 时，同步子 Agent 的中间事件**实时转发**进父流——每个子事件带 `source` 路径（如 `"main/researcher"`），父事件的 `source` 为 `null`。消费端按 source 分流：

```java
// AgentScope Java 2.0.3
parent.streamEvents(new UserMessage("派研究员调研 AI 趋势"), ctx)
        .doOnNext(event -> {
            String src = event.getSource();                 // null=父；非 null=子 Agent 路径
            String prefix = (src != null) ? "[" + src + "] " : "";
            if (event.getType() == io.agentscope.core.event.AgentEventType.TEXT_BLOCK_DELTA) {
                System.out.print(prefix
                        + ((io.agentscope.core.event.TextBlockDeltaEvent) event).getDelta());
            } else if (event.getType() == io.agentscope.core.event.AgentEventType.AGENT_START
                    && src != null) {
                System.out.println("── 子 Agent 启动: " + src);
            }
        })
        .blockLast();
```

转发行为边界（官方文档实证）：`streamEvents` + 同步本地子 Agent ✅ 实时转发；`call()` 模式 ✗（结果以工具结果字符串返回）；`timeout_seconds=0` 后台 ✗（终态走反向通知）；远程子 Agent 需 `remoteStreaming=true`（默认）。**子 Agent 内部出错被捕获写成一条工具结果，不会把父流打挂**——父流不受子失败传染。

## 8. 暴露给用户与远程子 Agent

**`expose_to_user`**：默认子 Agent 对用户不可见；开启后（spawn 参数 / 声明三态 / RuntimeContext 覆盖，优先级：ctx > 声明 > LLM 参数 > 默认 false）子 Agent 成为用户可直连入口，事件流发 `SUBAGENT_EXPOSED`（02 篇事件表）——"分支对话"场景：用户绕过父 Agent 直接和专家子 Agent 聊。配套的 `agent.channel(...)` / `ChatUiChannel` 在 2.0.3 实证存在（13 篇展开）。

**远程子 Agent**：声明里只填 `url`（+ 可选 `headers`），子 Agent 走远程 HTTP 服务（Agent Protocol）执行，同样支持同步/后台；`remoteStreamDetail` 控制回传事件密度（STATUS/FULL/VERBOSE），`remoteAskPolicy` 控制远程 HITL 确认的处理（默认 DENY 自动拒）。这是跨服务 Agent 编排的雏形——完整协议 13 篇讲。

## 9. 适用与不适用

**适用**：重上下文调研（代码审查/资料搜集）、可并行的独立子任务（fan-out/fan-in）、需要"专家人设"的专项处理（reviewer/coder/planner 各一个 spec）、跨服务委派（远程子 Agent）。

**不适用**：简单顺序步骤（直接在主对话做，spawn 的构建开销不值）；强状态耦合的子任务（拆不干净就别拆，共享工作区模式是逃生口不是默认）；无递归需求别开 `persistSession`（状态累积是双刃剑）。

## 10. 小结

金句：**spawn 是开分会场，结果一张纪要回主会——上下文隔离靠它，并行靠它，专家人设还是靠它；但会场的门只有一层（不许再开）。**

合上书自测：

1. 委派解决的主对话问题是什么？父上下文最终多几条消息？
2. `timeout_seconds > 0` 同步超时后发生什么？`= 0` 呢？`CTX_FORCE_SYNC` 改变了什么？
3. 后台任务结果怎么回到主 Agent？需要轮询吗？
4. 父的 DENY 权限规则会传给子 Agent 吗？Plan Mode 下 spawn 的子 Agent 有什么限制？
5. `wait_async_results()` 什么都不传时等的是什么？要"全部完成"该怎么传？
6. 单轮并行度、嵌套深度、同步等待各有什么框架上限？哪个其实没有内置限流？
7. 委派的总 token 通常是直干的几倍？什么情况下委派反而更便宜？

下一钩子：委派出去的任务跑在别人的"机器"上安全吗？让 Agent 自己长出新能力（技能）又怎么管？下一篇讲沙箱与技能体系。

---

**变更史**：2026-10-14 初版（SubagentDeclaration/AgentSpawnTool/七工具/source 转发语义以官方文档 2026-10 快照为准并与 jar 类清单交叉核对；`CTX_FORCE_SYNC` 常量与 `channel()` 方法 javap 实证）。2026-10-15 初学者适配（定位降门槛 + 项目经理/外卖系统/JD类比 + spawn/轮询白话 + 两处一问自查；技术层零回退）。2026-10-24 深化（新增 §3.1 并行/嵌套/超时三条硬边界与容量公式、§6.1 失败传播表与成本放大算例；`MAX_SPAWN_DEPTH = 3`、`MAX_TIMEOUT_SECONDS = 600`、`steps = 10`、`MAX_DELIVERIES_PER_REMINDER = 10`、`WorkspaceTaskRepository` cachedThreadPool、`TaskStatus` 终态均为 2.0.3 jar/sources 实证；既有正文零回退）。 2026-10-28 模型配置统一显式形态（子 Agent 声明 `SubagentDeclaration.model` javap 实证仅收字符串 id——改走 `ModelRegistry.register` 命名注册通道：显式 builder 建实例、按名引用，named 匹配优先于 SPI 为 resolve 源码实证）。
