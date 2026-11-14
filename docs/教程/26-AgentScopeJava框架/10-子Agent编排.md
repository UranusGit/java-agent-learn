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
                .apiKey(System.getenv("MODEL_API_KEY"))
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

## 9. 企业级应用场景

前面几节你掌握的是"委派"这台机器的每个零件；这一节把它放进企业现场——本篇的全部机制（**声明三来源、`agent_spawn` 同步/后台双模、七个编排工具、反向通知、隔离与权限继承、流式转发、远程子 Agent**）在不同行业里反复回答的是同一组问题：**什么活该派出去、派给谁、结果怎么收回来**。先按行业查速查表，再看 6 个重点场景的可运行 demo（前五个确定性场景逐字可抄，场景六走真实推理回合）。

> **验证口径两档（为什么有的场景给原文、有的只给形态）**：**确定性场景**走纯框架 API 或判据计算、代码路径里零模型调用——预期输出由代码决定，可逐字照抄（下文原文均为 /tmp 实跑取证）；**LLM 调用场景**的输出是模型生成内容，措辞每次不同——只描述结构形态、**以实际返回为准**，demo 全部经 `mvn compile` 编译验证（编译通过 = 用到的 API 真实存在）。这也呼应 §1 的委派判据：spawn 有构建开销——demo 同样不为演示而烧真调用。

### 9.1 场景速查总表（按行业查）

查法三步：先在"现场"列找到你的业务 → 对照"卡点"是否就是你的疼处 → 按"落点"回到本篇对应节抄机制。

| 行业 | 现场 | 卡点 | 落点 |
|---|---|---|---|
| 电商零售 | 大促活动多线调研 | 5 个竞品活动玩法一起摸，过程材料把主对话塞爆 | §1 委派判据 + §3.2 父上下文只收一条结论 |
| 电商零售 | 客服"转专家"分支对话 | 用户要直连退货专家，不想和通用客服绕圈子 | §8 `expose_to_user`：子 Agent 成为用户可直连入口 |
| 电商零售 | 大促素材批量合规审 | 50 份素材后台并行审，结果收不齐、轮询又费 token | §3 `timeout_seconds=0` 后台 + §5 反向通知（每次提醒最多 10 条，分批收） |
| 金融风控 | 贷前并行尽调 | 工商/司法/舆情三路核查要等齐才能出报告 | §3 同轮多个同步 spawn 并行 + §4 `wait_async_results` barrier 等齐 |
| 金融风控 | 信审模型成本分层 | 审查想用推理档、汇总想用快档，一个模型装不下 | §2 model 字符串 id + `ModelRegistry` 命名注册分层 |
| 金融风控 | 单路核查卡住 | 一路子任务超时把父轮拖死，或误把升格当失败重复派发 | §3.3 按 P95 定 timeout + §6.1 `timeout_promoted` 不重试 |
| 企业服务 SaaS | 跨服务专家编排 | OCR/抽取能力在别的服务里，编排代码不想感知部署 | §8 远程子 Agent `url` 声明（Agent Protocol） |
| 企业服务 SaaS | 多租户同名子 Agent | 租户 A、B 各 spawn 一个"reviewer"会不会互串 | §6 运行时状态按"父 sessionId × 用户"分桶 + userId 透传 |
| 企业服务 SaaS | 专家团上线核对 | 声明配错没人发现，模型委派行为诡异 | §2 description 即 JD + hidden/mode 字段（模型可见清单） |
| IT 运维 | 告警归并后台跑 | 洪峰里归并任务跑后台，主对话还要继续应答 | §3 后台模式拿 `task_id`；收齐/撤单走 §4 `task_list`/`task_cancel` |
| IT 运维 | 巡检子任务失控 | 子 Agent 自己再派子 Agent，深度失控打爆配额 | §6 递归保护（强制叶子 + `MAX_SPAWN_DEPTH = 3`）+ §3.1 并行无内置限流 |
| IT 运维 | 巡检过程可视 | 值班想实时看到子 Agent 正在查什么 | §7 `streamEvents` 按 `source` 路径分流渲染 |
| 内容传媒 | 审稿成本核算 | 委派后总 token 反而变多，什么时候划算 | §6.1 成本放大公式与"派/不派"决策表 |
| 研发效能 | PR 合并前评审 | 大 diff 把主对话塞满，评审完对话已不可用 | §2 声明 reviewer 专家（只读工具白名单）+ §1 上下文隔离 |
| 研发效能 | CI 回归修复委派 | 修复的试错轨迹不想污染主对话 | §1 委派判据 + §6 `workspaceMode: SHARED` 共享工作区落修复 |

### 9.2 demo 工程：test76（一次给全，照抄即可跑）

六个场景共用一个纯 Java 小工程（非 Boot——本夹正文的惯例形态），逐场景一个 main 类。场景六的工作区目录落 `target/`（`mvn clean` 即带走，不污染工程根）。

```
test76/
├── pom.xml                                   # 依赖与编译配置（下方全文）
└── src/main/java/test/test76/
    ├── Scene01ExpertCrew.java                # 场景一：专家团声明检视（确定性·实跑）
    ├── Scene02ModelTierRegistry.java         # 场景二：命名注册模型分层（确定性·实跑）
    ├── Scene03CapacityLedger.java            # 场景三：fan-out 容量账与超时定档（确定性·实跑）
    ├── Scene04VisibleListJd.java             # 场景四：模型可见清单即 JD（确定性·实跑）
    ├── Scene05RemoteDelegate.java            # 场景五：远程子 Agent 声明检视（确定性·实跑）
    └── Scene06ContractReview.java            # 场景六：合同审查委派真实回合（LLM·形态档）
```

pom.xml 全文（坐标与版本和 01 篇 §2 依赖块逐字一致）：

```xml
<?xml version="1.0" encoding="UTF-8"?>
<!-- 企业级场景 demo 工程：坐标与版本与 01 篇 §2 依赖块逐字一致 -->
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 http://maven.apache.org/xsd/maven-4.0.0.xsd">
    <modelVersion>4.0.0</modelVersion>

    <groupId>test</groupId>
    <artifactId>test76</artifactId>
    <version>1.0.0</version>
    <packaging>jar</packaging>

    <properties>
        <!-- 本体系编译目标 Java 21（AgentScope 要求 JDK 17+） -->
        <maven.compiler.source>21</maven.compiler.source>
        <maven.compiler.target>21</maven.compiler.target>
        <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
        <!-- 默认主类；逐场景运行时用 -Dexec.mainClass 覆盖 -->
        <exec.mainClass>test.test76.Scene01ExpertCrew</exec.mainClass>
    </properties>

    <dependencies>
        <!-- 工程层：传递引入 agentscope-core（01 篇 §2） -->
        <dependency>
            <groupId>io.agentscope</groupId>
            <artifactId>agentscope-harness</artifactId>
            <version>2.0.3</version>
        </dependency>
        <!-- 模型扩展模块：必选——harness/core jar 里没有模型实现，漏引编译报"找不到符号"（01 篇 §2 jar tf 实证） -->
        <dependency>
            <groupId>io.agentscope</groupId>
            <artifactId>agentscope-extensions-model-openai</artifactId>
            <version>2.0.3</version>
        </dependency>
    </dependencies>

    <build>
        <plugins>
            <!-- exec 跑法：mvn compile exec:java -Dexec.mainClass=test.test76.Scene01ExpertCrew -->
            <plugin>
                <groupId>org.codehaus.mojo</groupId>
                <artifactId>exec-maven-plugin</artifactId>
                <version>3.6.4</version>
            </plugin>
        </plugins>
    </build>
</project>
```

统一跑法（在 `test76/` 目录下，逐场景换 `-Dexec.mainClass`）：

```bash
mvn compile exec:java -Dexec.mainClass=test.test76.Scene01ExpertCrew
```

环境变量两句话：**确定性场景**（一至五）不发起模型调用，`MODEL_API_KEY` 给个占位值也能跑（`export MODEL_API_KEY=dummy`；场景一/三/四/五连模型对象都不建，没有这个变量也照跑）；**LLM 场景**（六）要真实 Key 才会得到回复。

### 9.3 重点场景

#### 场景一：研发效能·PR 评审专家团——声明即花名册（确定性·实跑）

- **业务现场**：效能平台要给研发团队配三个专家子 Agent：评审、拆解、回归修复。上线前架构师要核对一遍"专家团花名册"——每个专家用什么模型、给几步预算、开哪些工具、文件隔离怎么定。
- **痛点**：声明散在 spec 文件里各写各的，模型、步数、工具白名单配错没人发现；评审专家误配了 `write_file` 就是"评审顺手改代码"的事故。
- **落点**：§2 编程式声明——`SubagentDeclaration.builder()` 三份声明建出来，getter 族（javap 实证）打成一检视表；`description` 按"什么时候用它"写（§2 的 JD 类比），模型照它决定委派与否。
- **设计要点**：**声明是配置即代码**——检视表进启动日志，配错在上线前肉眼可见；评审类专家锁只读白名单，修复类才开写权限且配 `SHARED` 工作区（落回主工作区）。

```java
// src/main/java/test/test76/Scene01ExpertCrew.java
package test.test76;

import io.agentscope.harness.agent.subagent.SubagentDeclaration;
import io.agentscope.harness.agent.subagent.WorkspaceMode;
import java.util.List;

/**
 * 场景一：研发效能平台——PR 评审专家团声明检视（正文 §2 三种声明方式·编程式声明）。
 * 平台启动时用 SubagentDeclaration.builder() 声明三个专家子 Agent：
 * 每份声明 = 一张"招聘 JD"（name + 什么时候用我的 description + 配额与工具白名单），
 * 合并进主 Agent 后模型照 description 决定"这活该不该派给他"。
 * 纯声明、零模型调用——预期输出逐字确定。
 */
public class Scene01ExpertCrew {

    public static void main(String[] args) {
        // 专家一：评审——description 按"什么时候用它"写（正文 §2 提示：这是模型委派的唯一依据）
        SubagentDeclaration reviewer = SubagentDeclaration.builder()
                .name("reviewer")
                .description("代码评审专家。当用户要 review PR、找代码风格或安全问题、评审合并前改动时使用。")
                .workspaceMode(WorkspaceMode.ISOLATED)   // 独立工作区（默认）：子 Agent 在自己的子目录里读代码
                .model("review-model")                   // 只收字符串 id（javap 实证无 Model 重载），spawn 时经 ModelRegistry 解析
                .steps(8)                                // 子 Agent 最大迭代步数：不是无限跑
                .tools(List.of("read_file", "grep_files")) // 只读工具白名单：评审不该改代码
                .build();

        // 专家二：拆解——需求跨模块时先出实施计划
        SubagentDeclaration planner = SubagentDeclaration.builder()
                .name("planner")
                .description("改动拆解专家。当需求跨多个模块、需要先出实施计划再动手时使用。")
                .workspaceMode(WorkspaceMode.ISOLATED)
                .model("plan-model")
                .steps(6)
                .tools(List.of("read_file", "grep_files"))
                .build();

        // 专家三：回归修复——CI 挂了之后定位并修复
        SubagentDeclaration regression = SubagentDeclaration.builder()
                .name("regression-fixer")
                .description("回归修复专家。当 CI 流水线失败、需要定位并修复历史用例回归时使用。")
                .workspaceMode(WorkspaceMode.SHARED)     // 修复要落回主工作区：与父共享文件可见性
                .model("plan-model")
                .steps(10)
                .tools(List.of("read_file", "write_file", "grep_files")) // 修复需要写权限
                .build();

        // ── 启动期检视：把三份声明打成一张"专家团花名册"，上线前肉眼核对配置 ──
        System.out.println("── 专家团声明检视（builder 编程式声明，正文 §2）──");
        System.out.printf("%-18s %-14s %-8s %-42s %s%n",
                "agent_id", "model", "steps", "tools", "workspace");
        printRow(reviewer);
        printRow(planner);
        printRow(regression);
        // persistSession 默认 false（javap 实证 Builder 未设即 false）：专家团按"一次性任务"委派，
        // 跨轮次积累的助手才需要 persistSession(true)（正文 §6）
        System.out.println("persistSession 默认 = " + reviewer.isPersistSession() + "（一次性委派，跨轮续聊才开 true）");
    }

    // 一行一条：打印一份声明的关键字段（getter 族 javap 实证）
    private static void printRow(SubagentDeclaration d) {
        System.out.printf("%-18s %-14s %-8d %-42s %s%n",
                d.getName(),
                d.getModel(),
                d.getSteps(),
                String.join(",", d.getTools()),
                d.getWorkspaceMode());
    }
}
```

预期输出（确定性·实跑原文）：

```text
── 专家团声明检视（builder 编程式声明，正文 §2）──
agent_id           model          steps    tools                                      workspace
reviewer           review-model   8        read_file,grep_files                       ISOLATED
planner            plan-model     6        read_file,grep_files                       ISOLATED
regression-fixer   plan-model     10       read_file,write_file,grep_files            SHARED
persistSession 默认 = false（一次性委派，跨轮续聊才开 true）
```

#### 场景二：平台成本治理·信审模型分层——命名注册通道（确定性·实跑）

- **业务现场**：信审平台的子 Agent 分两档用模型：条款审查/风险研判用推理档（deepseek-reasoner，贵但想得深），拆解/汇总用快档（deepseek-chat，便宜且快）。声明里的 `model` 只收字符串 id——两档怎么各归各位？
- **痛点**：把模型实例硬塞进声明做不到（无此重载）；要是所有子 Agent 共用一个档位，要么审查深度不够、要么成本翻倍。
- **落点**：§2 编程式等价形态——启动时 `ModelRegistry.register("业务名", 实例)` 命名注册，声明里 `.model("业务名")` 按名引用；spawn 时注册表解析，**named 命中优先于 SPI**（resolve 源码实证：先查命名表，命中即返回）。
- **设计要点**：注册表是进程级静态表——同进程所有 Agent 的字符串 id 都从这一份解析，这正是"配置一次、处处按名引用"的分层点；解析不出的名字抛 `IllegalArgumentException`，拼写错误在启动期暴露而不是运行期。

```java
// src/main/java/test/test76/Scene02ModelTierRegistry.java
package test.test76;

import io.agentscope.core.model.Model;
import io.agentscope.core.model.ModelRegistry;
import io.agentscope.extensions.model.openai.OpenAIChatModel;

/**
 * 场景二：平台成本治理——命名注册模型分层（正文 §2 编程式声明的 model 字符串 id 通道）。
 * 子 Agent 声明的 model 只收字符串 id，spawn 时经 ModelRegistry 解析：
 * 启动时把不同档位的模型按业务名注册进注册表，声明里按名引用——
 * 审查类子 Agent 用推理档，拆解类用快档，成本与质量各归各位。
 * 注册与解析都是纯内存操作、零模型调用——预期输出逐字确定。
 */
public class Scene02ModelTierRegistry {

    public static void main(String[] args) {
        // 命名注册一：推理档——给"审查/深思考"类子 Agent 用（贵但想得深）
        ModelRegistry.register("review-model", OpenAIChatModel.builder()
                .baseUrl("https://api.deepseek.com/v1")
                .apiKey(System.getenv("MODEL_API_KEY"))   // 注册不触网；真调用才发请求
                .modelName("deepseek-reasoner")
                .build());

        // 命名注册二：快档——给"拆解/汇总"类子 Agent 用（便宜且快）
        ModelRegistry.register("plan-model", OpenAIChatModel.builder()
                .baseUrl("https://api.deepseek.com/v1")
                .apiKey(System.getenv("MODEL_API_KEY"))
                .modelName("deepseek-chat")
                .build());

        // canResolve：只查"这个名字解析得出来吗"，不创建实例（sources 实证：命中即 true）
        System.out.println("canResolve(\"review-model\") = " + ModelRegistry.canResolve("review-model"));
        System.out.println("canResolve(\"plan-model\")   = " + ModelRegistry.canResolve("plan-model"));
        System.out.println("canResolve(\"no-such-model\") = " + ModelRegistry.canResolve("no-such-model"));

        // resolve：命名注册命中优先于 SPI（resolve 源码实证：namedModels 先查，命中即返回）
        Model resolved = ModelRegistry.resolve("review-model");
        System.out.println("resolve(\"review-model\") → " + resolved.getClass().getSimpleName()
                + "，modelName = " + ((OpenAIChatModel) resolved).getModelName());

        // 解析不出来的名字：抛 IllegalArgumentException——配置错的暴露时机在启动期，不在运行期
        try {
            ModelRegistry.resolve("no-such-model");
        } catch (IllegalArgumentException e) {
            System.out.println("resolve(\"no-such-model\") 抛 IllegalArgumentException ✓（拼写错误启动期即暴露）");
        }
    }
}
```

预期输出（确定性·实跑原文；开头三行 SLF4J(W) 是纯 Java 工程没引日志实现的无害提示，与机制无关）：

```text
SLF4J(W): No SLF4J providers were found.
SLF4J(W): Defaulting to no-operation (NOP) logger implementation
SLF4J(W): See https://www.slf4j.org/codes.html#noProviders for further details.
canResolve("review-model") = true
canResolve("plan-model")   = true
canResolve("no-such-model") = false
resolve("review-model") → OpenAIChatModel，modelName = deepseek-reasoner
resolve("no-such-model") 抛 IllegalArgumentException ✓（拼写错误启动期即暴露）
```

`no-such-model` 两个出口都对得上：`canResolve` 返回 false（SPI 只按各家自己的 id 模式匹配，不会乱命中）、`resolve` 抛 IAE——**声明里写错的 model id 活不过启动期**。

#### 场景三：金融风控·并行尽调——fan-out 容量账与超时定档（确定性·实跑）

- **业务现场**：贷前尽调平台一次派 4 路子 Agent 并行核查借款人材料（工商/司法/舆情/流水），高峰期 10 个信审员同时在线；模型网关只给了 200 并发配额。开闸前要算两笔账：并行开多大不超配额、同步等多久不拖死信审员。
- **痛点**：§3.1 的公式不落成数字就是墙上的标语——直到某天模型"一轮批量派 20 个"、网关 429 打爆全线，才知道并行没有内置限流。
- **落点**：§3.1 容量公式 `F × S × s ≤ Q × 0.7` 与三条硬边界（同步默认 30s/上限 600s、深度 3、步数 10）+ §3.3 超时分位数判据（交互按 P95、批处理按 P99 或后台）。
- **设计要点**：这两笔账上线前算、上线后盯——监控至少记三个数（同轮 spawn 数 F、活跃父会话数 S、子 Agent 步数分布的 P95），没有这三个数，限流只能靠猜。

```java
// src/main/java/test/test76/Scene03CapacityLedger.java
package test.test76;

/**
 * 场景三：金融风控·并行尽调——fan-out 容量账与同步超时定档
 * （正文 §3.1 三条硬边界与容量公式 + §3.3 超时分位数判据）。
 * 尽调平台要一次派 N 路子 Agent 并行核查借款人材料：开几路不被模型网关配额掐死、
 * 同步等多久不把父轮拖死——上线前把两笔账算成可核对的数字。
 * 纯判据计算、不触碰框架 API——预期输出逐字确定。
 * （框架硬边界常量为包私有：javap -p 实证，字面量按正文 §3.1 表实证值落码）
 */
public class Scene03CapacityLedger {

    public static void main(String[] args) {
        // ── 第一笔账：容量公式（正文 §3.1）峰值在途模型调用 ≈ F × S × s，须 ≤ Q × 0.7 ──
        // F=父一轮 fan-out 数；S=单实例并发会话数；s=子 Agent 平均步数；Q=模型网关并发配额
        int fanOut = 4;        // 一轮推理里派 4 路尽调子 Agent
        int sessions = 10;     // 尽调高峰期 10 个信审员同时在线
        int avgSteps = 6;      // 每路子 Agent 平均 6 步（每步至少 1 次模型调用）
        int quota = 200;       // 网关给本服务的并发配额

        int budget = (int) (quota * 0.7);   // 留 30% 给重试与主 Agent 自身
        int peak = fanOut * sessions * avgSteps;
        System.out.println("── 容量账（正文 §3.1：峰值在途 ≈ F × S × s ≤ Q × 0.7）──");
        System.out.println("输入 F=" + fanOut + "，S=" + sessions + "，s=" + avgSteps + "，Q=" + quota);
        System.out.println("预算 = " + quota + "×0.7 = " + budget + "；峰值 = " + peak
                + (peak <= budget ? " ≤ 预算 ✓" : " > 预算 ✗ 超载"));
        if (peak > budget) {
            // 超载时的降载路径：优先砍 F（用户感知最小），其次限 S（排队），最后网关层排队兜底
            int maxFanOut = budget / (sessions * avgSteps);
            System.out.println("F 最大可开 = " + budget + "/(" + sessions + "×" + avgSteps + ") = " + maxFanOut
                    + "；F=" + maxFanOut + " 时峰值 = " + maxFanOut * sessions * avgSteps + " ≤ 预算 ✓");
        }

        // ── 第二笔账：同步超时定档（正文 §3.3：交互按 P95 定，批处理按 P99 或直接后台）──
        int p50 = 8, p95 = 35, p99 = 90;    // 子任务时长分位数（秒），来自尽调任务的实测分布
        int timeout = 60;                    // 交互场景定档：覆盖 P95(35s)，长尾升格为后台不拖死父轮
        System.out.println("── 同步超时定档（正文 §3.3）──");
        System.out.println("子任务时长分位数 P50=" + p50 + "s / P95=" + p95 + "s / P99=" + p99 + "s");
        System.out.println("交互场景选 timeout=" + timeout + "s（≥P95 → 同步拿回大部分，长尾转后台 timeout_promoted）");
        System.out.println("升格率告警线 = 30%（timeout_promoted 次数 / spawn 次数，超过说明定低了或该改后台）");
    }
}
```

预期输出（确定性·实跑原文）：

```text
── 容量账（正文 §3.1：峰值在途 ≈ F × S × s ≤ Q × 0.7）──
输入 F=4，S=10，s=6，Q=200
预算 = 200×0.7 = 140；峰值 = 240 > 预算 ✗ 超载
F 最大可开 = 140/(10×6) = 2；F=2 时峰值 = 120 ≤ 预算 ✓
── 同步超时定档（正文 §3.3）──
子任务时长分位数 P50=8s / P95=35s / P99=90s
交互场景选 timeout=60s（≥P95 → 同步拿回大部分，长尾转后台 timeout_promoted）
升格率告警线 = 30%（timeout_promoted 次数 / spawn 次数，超过说明定低了或该改后台）
```

账算出来是"超载 → 降载到 F=2"，不是拍脑袋改——**每一行输出都能回溯到 §3.1/§3.3 的公式**，这就是"可核对的账"。

#### 场景四：平台产品·专家团上线核对——模型可见清单即 JD（确定性·实跑）

- **业务现场**：专家团声明写完要上线，平台组想先"亲眼看看模型将会看到什么"——模型决定委派前读到的那份清单长什么样、写得好坏的 description 渲染出来差在哪。
- **痛点**：`hidden`、`mode` 这些字段配了没有生效，只有线上"模型总不委派某专家"才暴露；而且那时代码和配置都对，问题出在模型的视野里，最不好查。
- **落点**：§2 的 description/hidden/mode 字段——框架把每个子 Agent 的 `name + description` 渲染成清单拼进系统提示；本 demo 调框架**同一份**公开渲染方法（`SubagentsMiddleware.renderSubagentSection`，javap 实证 public static；新 API 首现规格：入参 `List<SubagentEntry>`（record：name、description、factory、declaration 四件）+ `boolean isSessionMode`，返回拼进系统提示的整段文本），把模型的视野在上线前打出来核对。
- **设计要点**：渲染只读 name/description 与 declaration 的 hidden/mode（sources 实证：hidden=true 不进清单、mode=PRIMARY 不进清单、无 declaration 视为可见），factory 不被调用——demo 里用占位 lambda；被过滤的声明仍在、仍可程序化 spawn，只是不进模型视野。

```java
// src/main/java/test/test76/Scene04VisibleListJd.java
package test.test76;

import io.agentscope.harness.agent.middleware.SubagentEntry;
import io.agentscope.harness.agent.middleware.SubagentsMiddleware;
import io.agentscope.harness.agent.subagent.SubagentDeclaration;
import java.util.List;

/**
 * 场景四：平台产品——模型可见清单即 JD（正文 §2 的 description/hidden/mode 字段落地）。
 * 子 Agent 不是配给用户看的，是配给模型看的：框架把每个子 Agent 的
 * name + description 渲染成清单拼进系统提示，模型照清单决定委派谁——
 * description 写得好坏、hidden/mode 设成什么，直接决定模型"看得见谁"。
 * 本 demo 用框架自己的渲染方法（与运行时同一份输出）做上线前核对。
 * 纯渲染、零模型调用——预期输出逐字确定。
 */
public class Scene04VisibleListJd {

    public static void main(String[] args) {
        // 专家一：JD 写法标准——"什么时候用它"写进 description（正文 §2 提示）
        SubagentDeclaration good = SubagentDeclaration.builder()
                .name("reviewer")
                .description("代码评审专家。当用户要 review PR、找代码风格或安全问题、评审合并前改动时使用。")
                .build();
        // 专家二：JD 写法反面——只写"它是谁"，模型无从判断什么活该派它
        SubagentDeclaration vague = SubagentDeclaration.builder()
                .name("helper")
                .description("全能小助手。")
                .build();
        // 专家三：mode=PRIMARY——只许当主入口、禁止被 spawn（正文 §2 frontmatter mode 字段）
        SubagentDeclaration concierge = SubagentDeclaration.builder()
                .name("concierge")
                .description("主入口接待员，负责打招呼与分流。")
                .mode(SubagentDeclaration.Mode.PRIMARY)
                .build();

        // 渲染方法与运行时同一份（javap 实证：SubagentsMiddleware.renderSubagentSection(
        //   List<SubagentEntry>, boolean isSessionMode) 返回拼进系统提示的整段；
        //   SubagentEntry(String name, String description, SubagentFactory, SubagentDeclaration) 为 record；
        //   渲染只读 name/description/declaration 的 hidden 与 mode，factory 不被调用——占位 lambda 即可）
        String section = SubagentsMiddleware.renderSubagentSection(
                List.of(
                        new SubagentEntry(good.getName(), good.getDescription(), rc -> null, good),
                        new SubagentEntry(vague.getName(), vague.getDescription(), rc -> null, vague),
                        new SubagentEntry(concierge.getName(), concierge.getDescription(), rc -> null, concierge)),
                false); // false = 编排模式：工具名用 agent_spawn/agent_send/agent_list

        System.out.println("── 第一次渲染：3 个声明进清单，看模型看得见谁 ──");
        System.out.println(idsBlock(section));

        // hidden=true：从模型清单消失，但声明仍在——仍可程序化 spawn（正文 §2 frontmatter hidden 字段）
        SubagentDeclaration hiddenHelper = SubagentDeclaration.builder()
                .name("helper")
                .description("全能小助手。")
                .hidden(true)
                .build();
        String section2 = SubagentsMiddleware.renderSubagentSection(
                List.of(
                        new SubagentEntry(good.getName(), good.getDescription(), rc -> null, good),
                        new SubagentEntry(hiddenHelper.getName(), hiddenHelper.getDescription(), rc -> null, hiddenHelper),
                        new SubagentEntry(concierge.getName(), concierge.getDescription(), rc -> null, concierge)),
                false);
        System.out.println("── 第二次渲染：helper 置 hidden=true 后 ──");
        System.out.println(idsBlock(section2));
    }

    // 从整段里截出"### Available agent ids"清单块（渲染模板的清单落点，sources 实证）
    private static String idsBlock(String section) {
        int from = section.indexOf("### Available agent ids");
        int to = section.indexOf("### When to use subagents");
        return section.substring(from, to).stripTrailing();
    }
}
```

预期输出（确定性·实跑原文；开头三行 SLF4J(W) 为无害提示）：

```text
SLF4J(W): No SLF4J providers were found.
SLF4J(W): Defaulting to no-operation (NOP) logger implementation
SLF4J(W): See https://www.slf4j.org/codes.html#noProviders for further details.
── 第一次渲染：3 个声明进清单，看模型看得见谁 ──
### Available agent ids
- `reviewer`: 代码评审专家。当用户要 review PR、找代码风格或安全问题、评审合并前改动时使用。
- `helper`: 全能小助手。
── 第二次渲染：helper 置 hidden=true 后 ──
### Available agent ids
- `reviewer`: 代码评审专家。当用户要 review PR、找代码风格或安全问题、评审合并前改动时使用。
```

读这份输出三件事一次看清：**concierge（mode=PRIMARY）两次都没出现**——主入口不许被 spawn；**helper 的"全能小助手"原文进了模型视野**——这正是"JD 写不清、模型派不对"的病灶本体；**helper 置 hidden 后从清单消失**——hidden 不是删声明，是藏视野（仍可程序化 spawn）。demo 只截取了清单块，整段渲染还含 spawn/send/list 工具说明等固定段落（与正文 §4 七工具同一套）。

#### 场景五：企业服务 SaaS·跨服务委派——远程子 Agent 声明检视（确定性·实跑）

- **业务现场**：风控中台要把 PDF 抽取能力委派给隔壁团队部署的文档服务——编排代码不想感知"子 Agent 在哪台机器上跑"，只想要一句声明把它接进来。
- **痛点**：跨服务调用自己封 HTTP 客户端、自己管重试与超时，编排代码被部署细节污染；对方服务换了地址，这边要发版。
- **落点**：§8 远程子 Agent——声明里只填 `url`（+ 可选 `headers`），spawn 时框架走 Agent Protocol（跨服务 Agent 之间的标准 HTTP 协议）执行，同步/后台、超时升格与本地子 Agent **同一套语义**（§3）；`remoteAskPolicy=DENY` 把远端的 HITL 确认请求自动拒掉（§8 默认）。
- **设计要点**：**编排拓扑和部署拓扑解耦**——声明里没有机器只有 url；本地/远程在声明检视里用 `isRemote()` 一个字段区分，编排代码零改动。

```java
// src/main/java/test/test76/Scene05RemoteDelegate.java
package test.test76;

import io.agentscope.harness.agent.subagent.RemoteAskPolicy;
import io.agentscope.harness.agent.subagent.SubagentDeclaration;
import io.agentscope.harness.agent.subagent.protocol.RemoteStreamDetail;
import java.util.Map;

/**
 * 场景五：中台跨服务委派——远程子 Agent 声明检视（正文 §8 远程子 Agent）。
 * OCR/文档抽取能力部署在另一个服务里，本平台的声明只填 url：
 * spawn 时框架走 Agent Protocol 把任务发过去，同步/后台两档语义与本地完全一致——
 * "子 Agent 在哪台机器上跑"对编排代码透明。
 * 纯声明、零网络调用——预期输出逐字确定。
 */
public class Scene05RemoteDelegate {

    public static void main(String[] args) {
        // 远程声明：name/description 照常写（模型委派判据不变），只多一个 url 定位远端服务
        SubagentDeclaration remote = SubagentDeclaration.builder()
                .name("pdf-ocr")
                .description("PDF 抽取专家。当材料是 PDF 或扫描件、需要 OCR 与结构化抽取时使用。")
                .url("https://agent-svc.internal:8443")          // 远端 Agent Protocol 服务地址
                .headers(Map.of("X-Team", "risk"))               // 透传给远端的鉴权/路由头
                .remoteStreaming(true)                            // 远端事件流回传开关（默认 true）
                .remoteStreamDetail(RemoteStreamDetail.STATUS)    // 回传密度：STATUS/FULL/VERBOSE
                .remoteAskPolicy(RemoteAskPolicy.DENY)            // 远端 HITL 确认请求一律自动拒（默认）
                .build();

        System.out.println("── 远程声明检视（正文 §8）──");
        System.out.println("name = " + remote.getName() + "，isRemote = " + remote.isRemote());
        System.out.println("url = " + remote.getUrl());
        System.out.println("headers = " + remote.getHeaders());
        System.out.println("remoteStreaming = " + remote.isRemoteStreaming()
                + "，streamDetail = " + remote.getRemoteStreamDetail()
                + "，askPolicy = " + remote.getRemoteAskPolicy());

        // 对照：本地声明 isRemote=false、url=null——同一张检视表区分本地/远程
        SubagentDeclaration local = SubagentDeclaration.builder()
                .name("local-reviewer")
                .description("代码评审专家。当用户要 review PR、找代码问题时使用。")
                .build();
        System.out.println("── 本地声明对照 ──");
        System.out.println("name = " + local.getName() + "，isRemote = " + local.isRemote()
                + "，url = " + local.getUrl());
    }
}
```

预期输出（确定性·实跑原文）：

```text
── 远程声明检视（正文 §8）──
name = pdf-ocr，isRemote = true
url = https://agent-svc.internal:8443
headers = {X-Team=risk}
remoteStreaming = true，streamDetail = STATUS，askPolicy = DENY
── 本地声明对照 ──
name = local-reviewer，isRemote = false，url = null
```

demo 只做声明检视、零网络调用；真到 spawn 时，同步派发会阻塞等远端结果、`timeout_seconds=0` 后台派发立即拿 `task_id`（§3 双模语义原样适用），`remoteStreamDetail=STATUS` 表示远端只回状态级事件、不回逐帧正文。

#### 场景六：法务合规·合同审查——委派真实推理回合（LLM 调用·形态档）

- **业务现场**：法务前台 Agent 收到合同问题不自己啃全文：模型照 description 主动委派"条款审查专家"，子 Agent 在自己的会话里逐条比对条款、跑若干步，只把风险清单作为一条工具结果交回父对话。
- **痛点**：前台自己审，合同原文、逐条比对过程全挤进主对话——一个会话审两份合同后上下文就满了，而且前台拿快档模型、审查深度不够。
- **落点**：§2 声明 + 场景二的命名注册（审查专家走 `review-model` 推理档、前台走快档，两层各付各的模型钱）+ §3 同步 spawn 双模 + §7 流式转发。
- **设计要点**：主对话新增的只有一次 spawn 调用 + 一条工具结果（§3.2 量化：父上下文增量 ≈ 结果 token + 30），条款比对的全部中间过程留在子 Agent 会话里；装配期只多一行 `.subagent(...)`——七个编排工具由此自动挂上。

```java
// src/main/java/test/test76/Scene06ContractReview.java
package test.test76;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.model.ModelRegistry;
import io.agentscope.extensions.model.openai.OpenAIChatModel;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.subagent.SubagentDeclaration;
import java.nio.file.Path;
import java.util.List;

/**
 * 场景六：法务合规——合同审查委派真实推理回合（正文 §2 声明 + §3 同步 spawn + §7 流式转发）。
 * 法务前台 Agent 收到合同问题不自己啃全文：模型照 description 主动调 agent_spawn
 * 委派"条款审查专家"，子 Agent 在自己的会话里读材料跑若干步，只把风险清单
 * 作为一条工具结果交回父对话——主对话保持精瘦。
 * 需真实 MODEL_API_KEY（推理回合会真实调用模型）；运行形态见正文场景说明。
 */
public class Scene06ContractReview {

    public static void main(String[] args) {
        // 命名注册审查档模型（场景二机制）：子 Agent 声明按名引用（正文 §2）
        ModelRegistry.register("review-model", OpenAIChatModel.builder()
                .baseUrl("https://api.deepseek.com/v1")
                .apiKey(System.getenv("MODEL_API_KEY"))
                .modelName("deepseek-reasoner")
                .build());

        // 专家声明：description 写"什么时候用它"——这是模型决定委派的唯一依据
        SubagentDeclaration reviewer = SubagentDeclaration.builder()
                .name("reviewer")
                .description("合同条款审查专家。当用户提交合同文本、需要核对付款/违约/保密条款风险时使用。")
                .model("review-model")
                .steps(8)
                .tools(List.of("read_file", "grep_files"))   // 只读白名单：审查不改文件
                .build();

        // 主 Agent：装配期只多一行 .subagent(...)——子 Agent 编排工具由此自动挂上
        try (HarnessAgent agent = HarnessAgent.builder()
                .name("legal-intake").agentId("legal-intake")
                .sysPrompt("你是法务前台：收到合同问题先委派审查专家核对，再把结论汇总成风险清单答复。")
                .model(OpenAIChatModel.builder()             // 主 Agent 自己用快档：汇总结论不需要推理档
                        .baseUrl("https://api.deepseek.com/v1")
                        .apiKey(System.getenv("MODEL_API_KEY"))
                        .modelName("deepseek-chat")
                        .build())
                .subagent(reviewer)                           // javap 实证：Builder.subagent(SubagentDeclaration)
                .workspace(Path.of("target/test76-ws"))
                .build()) {

            RuntimeContext ctx = RuntimeContext.builder()
                    .userId("legal-u1").sessionId("contract-2026-001")
                    .build();

            // 同步委派：模型默认按 timeout_seconds=30 同步等子 Agent 结果（正文 §3）；
            // 子 Agent 内部报错也只会成为一条工具结果，父流不会被传染（正文 §6.1 失败传播表）。
            // 合同条款内联在提问里（demo 自包含，不依赖读者仓库文件）
            Msg reply = agent.call(new UserMessage(
                    "这是框架合同两条关键条款：第 4 条付款——验收后 180 天内一次性支付；"
                            + "第 9 条违约责任——任一方违约的赔偿上限为已付款项的 10%。"
                            + "帮我审查这两条有没有坑，给出风险清单。"), ctx)
                    .block();
            System.out.println(reply.getTextContent());
        }
    }
}
```

预期输出（**形态档**，以实际返回为准）：终端最终打印**一段风险清单式汇总答复**（逐条列付款/违约条款的风险与修改建议）——它是子 Agent 审查结论经前台合并的产物。过程中模型应先发起一次 `agent_spawn(reviewer)` 同步委派：子 Agent 以 `review-model`（deepseek-reasoner）在自己的会话里跑（≤8 步），全部条款比对留在它的会话里，父对话只多一条工具结果；若把 `call` 换成 `streamEvents`，可看到 `source="main/reviewer"` 前缀的子事件实时转发进父流（§7）。

排查两则：模型不委派、自己直接答——`description` 判据太弱或系统提示与任务措辞打架（回到场景四核对清单）；等待超时——返回 `timeout_promoted` + `task_id`，子任务继续在后台跑，**不要重试同一任务**（§6.1 失败传播表）。

❓ 一问自查：场景一至五的预期输出为什么能逐字照抄、场景六为什么只能给形态？（答案：前五者纯框架 API 或判据计算、代码路径里零模型调用，输出由代码决定；场景六触发真实推理回合，子 Agent 与前台的措辞每次不同——只能描述结构、以实际返回为准，demo 也绝不编造模型回复。）

## 10. 适用与不适用

**适用**：重上下文调研（代码审查/资料搜集）、可并行的独立子任务（fan-out/fan-in）、需要"专家人设"的专项处理（reviewer/coder/planner 各一个 spec）、跨服务委派（远程子 Agent）。

**不适用**：简单顺序步骤（直接在主对话做，spawn 的构建开销不值）；强状态耦合的子任务（拆不干净就别拆，共享工作区模式是逃生口不是默认）；无递归需求别开 `persistSession`（状态累积是双刃剑）。

## 11. 小结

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

**变更史**：2026-10-14 初版（SubagentDeclaration/AgentSpawnTool/七工具/source 转发语义以官方文档 2026-10 快照为准并与 jar 类清单交叉核对；`CTX_FORCE_SYNC` 常量与 `channel()` 方法 javap 实证）。2026-10-15 初学者适配（定位降门槛 + 项目经理/外卖系统/JD类比 + spawn/轮询白话 + 两处一问自查；技术层零回退）。2026-10-24 深化（新增 §3.1 并行/嵌套/超时三条硬边界与容量公式、§6.1 失败传播表与成本放大算例；`MAX_SPAWN_DEPTH = 3`、`MAX_TIMEOUT_SECONDS = 600`、`steps = 10`、`MAX_DELIVERIES_PER_REMINDER = 10`、`WorkspaceTaskRepository` cachedThreadPool、`TaskStatus` 终态均为 2.0.3 jar/sources 实证；既有正文零回退）。 2026-10-28 模型配置统一显式形态（子 Agent 声明 `SubagentDeclaration.model` javap 实证仅收字符串 id——改走 `ModelRegistry.register` 命名注册通道：显式 builder 建实例、按名引用，named 匹配优先于 SPI 为 resolve 源码实证）。2026-11-13 企业级场景补充（新 §9 企业级应用场景：15 行六行业速查总表 + 6 个重点场景 test76 纯 Java demo 工程〔场景一至五确定性 /tmp 实跑原文取证，场景六 LLM 形态档 mvn compile 编译验证零实跑；实跑中以 dummy key 意外触达一次真实端点，在 401 鉴权处即断、零计费，装配与主推理请求链由此实证走通〕。新实证：`SubagentsMiddleware.renderSubagentSection(List<SubagentEntry>, boolean)` 为 public static 且 `isVisibleToLlm` 过滤语义 = hidden→不进清单、mode=PRIMARY→不进清单、无 declaration→视为可见（sources）；`SubagentEntry` 四参 record（name/description/factory/declaration）；`ModelRegistry.canResolve` 不创建实例、`resolve` named 命中优先于 SPI；`TaskStatus.isTerminal()`；`OpenAIChatModel.build()` 仅校验 modelName 非空、不触网（sources）；框架硬边界常量 `MAX_TIMEOUT_SECONDS`/`MAX_SPAWN_DEPTH`/`MAX_DELIVERIES_PER_REMINDER`/`MAX_TASK_SUMMARY_ENTRIES` javap -p 实证为私有/包私有，demo 按正文 §3.1/§5 实证值落字面量并注明）。原 §9/§10 顺移为 §10/§11——夹内与全库引用均锚 §1-§8 或篇级，零受累）。
