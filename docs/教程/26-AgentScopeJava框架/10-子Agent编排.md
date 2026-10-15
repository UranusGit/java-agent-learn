# 子 Agent 编排

> **定位**：本篇讲多智能体的第一形态——主 Agent 委派子 Agent：三种声明方式、`agent_spawn` 的同步/后台双模式、后台任务的反向通知、七个编排工具、流式转发与安全边界，约 35 分钟。读者画像：**初学者按序读**——§1 先想明白"为什么要委派"（一段话讲透），§2-3 是本篇核心（声明怎么写、spawn 怎么跑，各有一张图），§4-5 是工具清单与通知机制（扫一遍知道有这些能力），§6-8 是安全与进阶（平台化时再精读）。前置阅读：[教程 26-AgentScopeJava框架/04-工具系统全解]（子 Agent 编排本质是一组内置工具）、09 篇（为什么需要委派——上下文预算）。`SubagentDeclaration` / `AgentSpawnTool` / `SubagentsMiddleware` / `DynamicSubagentsMiddleware` 均 javap 实证存在于 2.0.3。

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

builder.subagent(SubagentDeclaration.builder()
        .name("reviewer")
        .description("代码审查专家。当用户需要 review PR、找代码问题时使用。")
        .workspaceMode(WorkspaceMode.ISOLATED)
        .model("qwen3-max")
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

主 Agent 看到 reminder 自然接续——**不需要在 prompt 里教模型"记得调 task_output 轮询"**（那是老版本做法；轮询 = 反复主动去查"好了没"，通知 = 好了主动送上门，后者省心且省 token）。反向通知、barrier 等待、主动查询三种收集方式按场景选：默认靠通知；必须等齐时用 barrier（结果直接写进本次工具返回）；想中途看进度用 `task_output(block=false)`。

## 6. 隔离、持久与安全边界

- **ISOLATED（默认）**：子 Agent 独立工作区（自动开子目录），运行时状态按"父 sessionId × 用户"分桶——同一用户在不同对话 spawn 同名子 Agent 互不污染；**SHARED**：直接用主工作区（`general-purpose` 即此类）。
- **persistSession(true)**：按 `(parentSessionId, agentId, label)` 生成确定性 key，多次 spawn 复用同一子 Agent 实例（对话历史保留）——适合"跨轮次积累"的助手。
- **递归保护**：子 Agent 不能再 spawn 子 Agent（强制叶子），另有 3 层硬上限——编排深度失控在框架层就被闸死。
- **权限继承**：父的所有 DENY 规则自动传给子（`inheritParentPermissions(false)` 可关）——**安全边界不因委派而松动**；Plan Mode 下 spawn 的子 Agent 自动继承只读限制（12 篇）。
- **userId 透传**：父的 `RuntimeContext.userId` 自动带到子，多租户隔离链不断（07/08 篇的隔离体系在委派下依然闭合）。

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

下一钩子：委派出去的任务跑在别人的"机器"上安全吗？让 Agent 自己长出新能力（技能）又怎么管？下一篇讲沙箱与技能体系。

---

**变更史**：2026-10-14 初版（SubagentDeclaration/AgentSpawnTool/七工具/source 转发语义以官方文档 2026-10 快照为准并与 jar 类清单交叉核对；`CTX_FORCE_SYNC` 常量与 `channel()` 方法 javap 实证）。2026-10-15 初学者适配（定位降门槛 + 项目经理/外卖系统/JD类比 + spawn/轮询白话 + 两处一问自查；技术层零回退）。
