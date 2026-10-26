# Agentic UI 设计
> **定位**：本文是 React 路线的收官篇——从"渲染一条文本流"进化到"渲染一个 Agent 的完整行为"：事件协议设计、思考过程展示、工具调用透明化、生成式 UI（JSON→组件）、协议标准化（AG-UI 与自研事件流的取舍）、HITL 审批交互、错误交互。读者画像：已读完 [教程 00-Agent基础与核心/03-工具调用]，能实现流式对话界面的开发者。前置阅读：[教程 10-React前端与AgenticUI/02-React与SSE流式UI]、后端事件源见 [教程 10-React前端与AgenticUI/04-流式工具调用与事件协议]。
>
> **为什么这是架构师课题**：Agentic UI 的事件协议是前后端共同的架构契约——它决定了后端 ToolCallingManager 的拦截点暴露什么信息、HITL 挂起如何恢复、工具参数是否泄露敏感数据。协议设计错了，前后端要一起返工。本文与 [教程 10-React前端与AgenticUI/04-流式工具调用与事件协议] 构成同一契约的两端视角。


## 1. 从 Chat UI 到 Agentic UI：范式差异

传统聊天 UI 只有一种实体：消息（用户消息/助手消息）。Agent 的行为远比"一问一答"复杂——它会思考、调用工具、等待审批、出错重试、并行执行多个工具。

| 维度 | Chat UI | Agentic UI |
|------|---------|-----------|
| 展示单元 | 消息气泡 | 消息 + 思考块 + 工具卡片 + 审批卡 + 产物渲染 |
| 时间模型 | 一问一答串行 | 思考/工具/输出交错，可并行 |
| 用户角色 | 提问者 | 提问者 + 审批者 + 干预者（中断/纠偏） |
| 状态复杂度 | idle/streaming | 完整生命周期状态机（含挂起、恢复、失败分支） |
| 后端耦合 | 一个流式接口 | 事件协议 + 恢复接口 + 审批接口 + 取消接口 |

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    subgraph Round["Agent 单轮执行的 UI 时间线"]
        U["用户消息"] --> TH["思考块<br/>(collapsible)"]
        TH --> TC1["工具卡片: 查订单"]
        TC1 --> TC2["工具卡片: 查物流<br/>(与上一卡片并行)"]
        TC2 --> AP["审批卡: 退款操作<br/>⏸ 等待用户(HITL)"]
        AP -- "用户点允许" --> TH2["继续思考"]
        TH2 --> ANS["最终回答<br/>(流式)"]
        TC1 -.done.-> TC2
    end

    style U fill:#e3f2fd
    style TH fill:#fff9c4
    style TC1 fill:#e8f5e9
    style TC2 fill:#e8f5e9
    style AP fill:#ffebee
    style ANS fill:#e3f2fd
```

**设计原则**（本文用 React 落地；其 UX 原理展开见 §1.1 信任曲线、§3.4 透明度分级与 §7 错误交互）：
1. **过程透明**——用户能看见 Agent 在做什么（不是 30 秒白屏转圈）
2. **进度有形**——每个动作有进行中/完成/失败状态
3. **干预有门**——危险操作前用户有机会说"不"
4. **失败可懂**——错误信息给人看，不是堆栈

### 1.1 信任是唯一硬通货：Agent UX 的核心任务

上面四条设计原则背后是同一个底层事实：传统软件的交互是**确定性的**（用户点击 → 系统执行 → 固定结果，响应时间可预测），而 Agent 的交互是**概率性的**——响应时间不确定（可能 2 秒也可能 30 秒）、输出内容不确定（同样的输入可能得到不同回答）、执行路径不确定（可能调一个工具也可能调五个）、还可能出错（幻觉、工具调用失败、上下文超限、超时）。这决定了 **Agent UX 的核心任务不是美化界面，而是管理用户的不确定感与信任度**——用户不知道 Agent 在做什么、做得对不对时，再漂亮的界面也没用。

用户对 Agent 的信任不是线性增长的，而是随每次交互经历波动：

```mermaid
xychart-beta
    title "用户信任度随交互次数的变化"
    x-axis "交互次数" [1, 5, 10, 15, 20, 25, 30]
    y-axis "信任度" 0 --> 100
    line [50, 65, 75, 55, 70, 80, 85]
```

第 15 次左右的骤降代表一次"预期落差"——Agent 给出了不完美或错误的回答。本篇接下来的一切机制（§3.4 透明度分级、§7 错误交互）都在做两件事：**降低落差幅度，加速信任恢复**。


## 2. 事件协议：Agentic UI 的架构契约

### 2.1 事件模型定义

这是本体系前后端统一的 Agent 事件协议（TypeScript 侧定义；后端 sealed interface 镜像见 [教程 10-React前端与AgenticUI/04-流式工具调用与事件协议 §2]）：

```ts
// 每个事件都有：id（单调递增，用于断点恢复去重）+ type
interface BaseEvent { id: number; ts: number; }

type AgentEvent =
  // —— Agent 生命周期 ——
  | (BaseEvent & { type: 'round_start'; roundId: string })

  // —— 思考过程 ——
  | (BaseEvent & { type: 'thought_start'; thoughtId: string })
  | (BaseEvent & { type: 'thought_delta'; thoughtId: string; content: string })
  | (BaseEvent & { type: 'thought_end'; thoughtId: string })

  // —— 工具调用 ——
  | (BaseEvent & { type: 'tool_start';
      toolCallId: string; name: string;
      args: Record<string, unknown>;          // 后端已脱敏（DLP，见 [教程 12-Agent安全深度/03-数据泄露防护]）
      parallelGroup?: number })               // 同组并行工具
  | (BaseEvent & { type: 'tool_progress'; toolCallId: string; message: string })  // 长任务进度
  | (BaseEvent & { type: 'tool_end';
      toolCallId: string; status: 'success' | 'error';
      resultPreview?: string;                 // 截断的结果摘要，不是完整数据
      durationMs: number })

  // —— HITL 审批 ——
  | (BaseEvent & { type: 'approval_request';
      approvalId: string; toolCallId: string;
      action: string; reason: string;         // 为什么需要审批
      riskLevel: 'medium' | 'high' })
  | (BaseEvent & { type: 'approval_resolved'; approvalId: string; approved: boolean })

  // —— 输出与终结 ——
  | (BaseEvent & { type: 'token'; content: string })
  | (BaseEvent & { type: 'round_end'; roundId: string;
      usage: { promptTokens: number; completionTokens: number };
      finishReason: 'stop' | 'tool_loop_budget' | 'cancelled' | 'error' })
  | (BaseEvent & { type: 'error'; code: string; message: string; recoverable: boolean });
```

### 2.2 协议设计决策（为什么长这样）

| 决策 | 理由 | 备选与取舍 |
|------|------|-----------|
| 事件用 `type` 可辨识联合 | 前端 switch 穷尽检查、后端 sealed interface 一一映射 | 无 schema 的裸 JSON——类型不安全，弃 |
| `id` 单调递增进每条事件 | 断线重连去重与恢复（[教程 10-React前端与AgenticUI/02-React与SSE流式UI §3.2]） | 时间戳做 id——时钟偏移不可靠，弃 |
| 思考与输出分开（thought/token） | UI 折叠默认不同：思考默认收起、输出默认展开 | 混在一条流——前端无法区分渲染，弃 |
| 工具参数完整下发（脱敏后） | 用户需要看"Agent 要用什么参数执行"才能审批 | 只发工具名——审批变成盲签，不可接受 |
| `resultPreview` 而非完整结果 | 工具结果可能巨大（文件/列表），防前端卡死；详情按需拉取 | 全量推送——渲染内存失控，弃 |
| `approval_request` 是独立事件 | HITL 挂起可能持续数小时，与流的生命周期解耦（§6） | 阻塞在 SSE 里——连接白挂几小时，弃 |
| `parallelGroup` 标注并行组 | UI 把并行工具卡片排成一行，真实反映执行结构 | 不标——并行性不可见，过程失真 |
| `finishReason` 显式枚举 | "正常结束"和"预算耗尽被截断"必须让用户知道 | 统一 done——截断的回答被当成完整答案，误导 |

### 2.3 前端 reducer 状态机

```ts
interface AgentRoundState {
  status: 'running' | 'awaiting_approval' | 'done' | 'error' | 'cancelled';
  thoughts: Thought[];
  toolCalls: ToolCallInfo[];
  pendingApproval: ApprovalRequest | null;
  answerText: string;
  usage: TokenUsage | null;
  finishReason: string | null;
}

function agentRoundReducer(state: AgentRoundState, e: AgentEvent): AgentRoundState {
  switch (e.type) {
    case 'thought_delta':
      return { ...state,
        thoughts: updateThought(state.thoughts, e.thoughtId, t => ({ ...t, content: t.content + e.content })) };

    case 'tool_start':
      return { ...state,
        toolCalls: [...state.toolCalls,
          { id: e.toolCallId, name: e.name, args: e.args, status: 'running',
            parallelGroup: e.parallelGroup, progress: null, resultPreview: null, durationMs: 0 }] };

    case 'tool_progress':
      return { ...state,
        toolCalls: updateTool(state.toolCalls, e.toolCallId, t => ({ ...t, progress: e.message })) };

    case 'tool_end':
      return { ...state,
        toolCalls: updateTool(state.toolCalls, e.toolCallId, t =>
          ({ ...t, status: e.status, resultPreview: e.resultPreview, durationMs: e.durationMs })) };

    case 'approval_request':
      return { ...state, status: 'awaiting_approval', pendingApproval: e };

    case 'approval_resolved':
      return { ...state, status: 'running', pendingApproval: null };

    case 'token':
      return { ...state, answerText: state.answerText + e.content };  // 生产中走 rAF 批量刷新（[教程 10-React前端与AgenticUI/02-React与SSE流式UI] §4）

    case 'round_end':
      return { ...state, status: 'done', usage: e.usage, finishReason: e.finishReason };

    case 'error':
      return { ...state, status: e.recoverable ? 'running' : 'error' };

    default:
      return exhaustiveCheck(e);  // 编译期穷尽保护（TS 版 sealed switch，思想同 [教程 02-Java21语言基座/01-SealedClasses] §4）
  }
}
```

这套 reducer 与后端的审批状态机（[教程 11-企业级架构主干/09-Human-in-the-Loop与审批流 §状态机]）在 `awaiting_approval` 挂起/恢复的语义上严格对齐——同一张状态图，两端各实现一半。


## 3. 核心组件设计

### 3.1 思考块：默认折叠的推理过程

```tsx
const ThoughtBlock = React.memo(({ thought }: { thought: Thought }) => {
  const [open, setOpen] = useState(false);  // 默认收起：思考是辅助信息，不是主角
  return (
    <div className="thought-block">
      <button className="thought-toggle" onClick={() => setOpen(!open)}>
        💭 思考过程 {open ? '▾' : '▸'}
      </button>
      {open && <pre className="thought-content">{thought.content}</pre>}
    </div>
  );
});
```

**交互决策**：默认折叠降低认知负担；但**正在思考时**要有一个活动指示（"正在思考…"骨架屏），让用户知道系统没死——这就是"3 秒规则"：超过 3 秒的静默必须有可感知的进度信号（本篇 §8 反模式表的第一行"30 秒白屏"是它的反面）。

### 3.2 工具卡片：过程透明的核心

```tsx
function ToolCard({ tool }: { tool: ToolCallInfo }) {
  return (
    <div className={`tool-card tool-${tool.status}`}>
      <header>
        <ToolIcon name={tool.name} />
        <span className="tool-name">{tool.name}</span>
        <StatusBadge status={tool.status} />          {/* running: 旋转 / success: ✓ / error: ✗ */}
        {tool.durationMs > 0 && <span className="duration">{tool.durationMs}ms</span>}
      </header>
      <details>                                        {/* 参数默认收起，点开看 JSON */}
        <summary>参数</summary>
        <JsonViewer data={tool.args} />                {/* 只读高亮渲染，参数已由后端脱敏 */}
      </details>
      {tool.progress && <ProgressBar label={tool.progress} />}
      {tool.resultPreview && (
        <details>
          <summary>结果</summary>
          <pre>{tool.resultPreview}</pre>
        </details>
      )}
    </div>
  );
}

// 并行组渲染：同一 parallelGroup 的卡片排成一行
function ToolTimeline({ toolCalls }: { toolCalls: ToolCallInfo[] }) {
  const groups = useMemo(
    () => groupByParallel(toolCalls),
    [toolCalls]
  );
  return (
    <div className="tool-timeline">
      {groups.map((group, i) => (
        <div key={i} className="parallel-group">
          {group.map(t => <ToolCard key={t.id} tool={t} />)}
        </div>
      ))}
    </div>
  );
}
```

**后端配合点**：`tool_progress` 事件要求长任务工具通过 `ToolContext` 或日志通道回报进度（实现见 [教程 10-React前端与AgenticUI/04-流式工具调用与事件协议 §3]）。前端没有魔法——进度可见性是后端事件喂出来的。

### 3.3 审批卡：HITL 的前端形态

```tsx
function ApprovalCard({ approval, onRespond }: {
  approval: ApprovalRequest;
  onRespond: (approved: boolean, comment?: string) => void;
}) {
  const [comment, setComment] = useState('');
  return (
    <div className={`approval-card risk-${approval.riskLevel}`}>
      <h3>⚠️ 需要您的确认</h3>
      <p>Agent 请求执行：<strong>{approval.action}</strong></p>
      <p className="reason">{approval.reason}</p>
      <div className="approval-actions">
        <button className="btn-danger" onClick={() => onRespond(true, comment)}>允许执行</button>
        <button className="btn-safe" onClick={() => onRespond(false, comment)}>拒绝</button>
      </div>
      <textarea placeholder="备注（会写入审计日志）" value={comment} onChange={e => setComment(e.target.value)} />
    </div>
  );
}
```

**关键设计**：拒绝是安全默认（"允许"用醒目危险色提示后果，不是诱导点击）；备注写入审计日志——前端交互设计与后端审计要求（[教程 11-企业级架构主干/04-工具执行可观测与审计 §审计数据模型]）直接挂钩。

**确认交互的设计原则**（审批卡是"高风险操作确认弹窗"的 Agent 形态，四条原则对任何确认场景通用）：

- **展示足够的信息**：让审批者在充分了解上下文的情况下做决策——Agent 的推理理由（`reason`）、将要执行的操作（`action` + 脱敏后参数）、预期结果都要在卡上。审批不是盲签（§8 反模式表第二行）。
- **默认安全**：确认弹窗的**默认焦点/默认按钮**应落在"取消"或"需要更多信息"上，而不是"确认执行"——回车连按或误触都不应触发危险操作。上文"允许执行"用醒目危险色，就是这条原则的视觉实现。
- **支持修改**：不要只给"批准/拒绝"两个选项。允许用户修改 Agent 的方案后再批准——备注框是最低形态，完整形态是可编辑参数后重新提交。
- **时间戳与等待预期**：审批可能排队等待（§6 的挂起可以持续数小时），要展示预计等待时间，避免审批者以为"点了没反应"。

### 3.4 工具执行透明度分级：给谁看、看多少

§3.2 的工具卡片回答"怎么渲染"，这一节回答它的前置问题：**展示多少内容、给谁看**。Agent 调用工具的透明度不是二值的（展示/隐藏），而是四级分档，对应不同的用户群体和场景：

| 等级 | 用户感知 |
|------|----------|
| 等级 1：隐形 | 用户不知道工具被调用 |
| 等级 2：摘要 | 显示"正在查询数据库" |
| 等级 3：详情 | 显示 SQL 语句和结果 |
| 等级 4：原始 | 显示完整的 API 请求/响应 |

| 等级 | 适用场景 | 适用用户 |
|------|----------|----------|
| 隐形 | 简单查询、内部辅助 | 终端消费者 |
| 摘要 | 常规业务操作 | 业务用户 |
| 详情 | 关键决策、数据敏感操作 | 分析师、审计员 |
| 原始 | 调试、开发 | 工程师 |

分级落到交互上有三个配套要点：

- **工具名称的"翻译"**：Agent 内部的工具名对用户不友好，需要一个展示层映射——`knowledge_base_search_v2` 展示为"搜索知识库"，附一句"在公司知识库中查找相关文档"。工具卡片上的 `tool.name` 应取翻译后的展示名，原始内部名放进 `details` 折叠区。
- **参数脱敏**：`tool_start` 事件的 `args` 在后端已脱敏（§2.1），但展示层还要把一道关——详情级展示 SQL 时，移除或遮盖 WHERE 条件中的 PII；API key、用户密码类字段永不进 UI。
- **结果预览 + 可中断**：`resultPreview` 是截断摘要（§2.2 协议决策），完整结果走"查看完整结果"折叠区按需拉取；长时间运行的工具（如大规模数据查询）必须支持用户中断——`tool_progress` 事件与教程 02 篇的停止按钮（`AbortController` 取消，后端取消传播见 [教程 10-React前端与AgenticUI/04-流式工具调用与事件协议 §5]）共同支撑这条，中断按钮明确标注"停止当前操作"。

透明的内容放在界面什么位置，常见三种视觉模式：

三种展示方式各看一眼。内联展示——工具结果融进回复文本：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    A["Agent 回复中嵌入工具结果"] --> A1["根据查询结果（1,247 条记录），Q3 销售额…"]
```

适合一句话就能带过的轻结果——用户无感切换，阅读不打断。

侧边面板——主对话与执行详情分区：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    B["主对话区"] --> B1["侧边：工具执行详情"]
    B1 --> B2["可折叠 / 可关闭"]
```

适合重结果（长表格、大图表）——想看的展开细看，不想看的收起不占地方。

悬浮卡片——按需揭示来源：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    C["鼠标悬停关键词"] --> C1["弹出：来源工具和数据"]
```

适合溯源场景——正文保持干净，疑心重的用户悬停即查。三种方式按"信息重量"选：轻用内联、重用侧栏、溯源用悬浮。

**推荐组合**：摘要内联 + 详情侧边面板——用户在主对话区看到结果概要，需要深入了解时打开侧边面板查看执行细节。悬浮卡片适合"来源引用"类的轻量溯源。


### 3.5 思考过程展示的尺度：动作级、摘要级与原始级

§3.4 回答了工具信息"给谁看、看多少"，思考过程有同一个问题——`thought_delta` 事件流到手（协议见 §2.1），展示到什么粒度？全透明有真实代价：原始思维链又长又绕，逐字阅读是认知负担；模型的犹豫、试错、自我否定全部暴露，会把不确定感"传染"给用户，§1.1 信任曲线的落差被放大；推理内容还可能复述系统提示、或回显被注入污染的检索内容（[教程 12-Agent安全深度/00-Prompt注入分类与案例 §间接注入]）。但完全不展示就退回"30 秒白屏"反模式。工程解法是**三档展示尺度 + 渐进披露**：

| 档位 | 形态 | 用户看到 | 认知负担 |
|------|------|----------|----------|
| 动作级 | 一句话状态标签 | "正在规划查询方案…"（不展开） | 最低 |
| 摘要级 | 压缩过的步骤摘要 | "先查订单主档，再对物流去重"，每步可展开 | 中 |
| 原始级 | 思维链原文（折叠区） | `thought_delta` 逐字内容 | 高，仅主动展开者承担 |

渐进披露是三档的落地形态：默认摘要级，原文收进折叠区（§3.1 的 `ThoughtBlock` 就是这个形态）；摘要句尽量带"依据指向"（"因为订单号缺失，先查主档"），让用户不展开也能校验推理方向。选档判据：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    S["思考流到手：选展示档位"] --> Q1{"单轮通常 ≤10 秒？"}
    Q1 -- "是" --> L1["动作级：一句话状态<br/>「正在规划查询方案…」"]
    Q1 -- "否" --> Q2{"高风险领域？"}
    Q2 -- "是" --> L2["摘要级 + 原文可展开<br/>摘要句带依据指向"]
    Q2 -- "否" --> L3["摘要级为主<br/>原文收进折叠区"]
```

两条边界必须划清。**其一，思考内容是否可展示是后端决策，不是前端决策**——推理模型吐不吐 reasoning 内容、自定义 Handler 收不收集思考事件、涉密场景整体关闭（§9 不适用场景第二条），决定权都在数据源头（[教程 13-Observation可观测/05-前端展示：SSE推送观测时间线] 的观测事件收集器把思考/工具阶段事件经 SSE 推给前端）；"前端折叠起来"不等于脱敏——拿不到才不可能泄露。**其二，摘要不是前端对原文做截断**——截断产物经常停在半句，比不展示更糟；摘要应由后端在思考结束时一并产出（前端最多做"前 N 字预览"并明示是预览），协议若要加摘要字段，扩展决策归 [教程 10-React前端与AgenticUI/04-流式工具调用与事件协议]。


### 3.6 多轮长会话的导航设计：回溯、目录化与搜索定位

以上组件都在渲染"当前轮"；会话拉长到几十轮后出现新的失败模式——**用户找不回刚才看过的东西**：想核对第 3 轮给出的参数只能一直往上滚，想在两千字的回答里找那段 SQL 只能肉眼扫。导航设计回答三个定位需求：

| 需求 | 组件形态 | 设计判据 |
|------|----------|----------|
| 回到第 N 轮 | 轮次锚点：每轮容器带 `id={roundId}`，概要条/时间轴点击跳转 | 锚点从第一天就要有——§6 的跨刷新恢复、审批回溯、错误定位全以 `roundId` 为坐标；事后补锚点等于重排会话 DOM |
| 长回答内定位 | 目录化：`round_end` 后从回答的 Markdown 标题生成 mini 目录 | 只在流式结束后生成——流式期间标题未定，目录跳动反而干扰阅读；无标题短回答不生成（判据：≥3 个标题或 ≥2 屏） |
| 跨轮找内容 | 搜索定位：关键词命中轮次高亮 + 逐命中跳转 | 单会话（≤百轮）前端全文检索足够；跨会话/跨月检索必须走后端接口（数据在持久化层，[教程 11-企业级架构主干/06-历史记录持久化与合规 §对话回放]），禁止把全历史拉到前端建索引 |

与 [教程 10-React前端与AgenticUI/02-React与SSE流式UI §4.6] 的分工要划清：那边虚拟列表管**性能**（视口外的轮次不进 DOM），本节管**信息架构**（用户怎么表达"我要去第 3 轮"）。两者交界处有个必踩的坑：虚拟列表下锚点跳转不能直接 `scrollIntoView`——目标轮次可能根本没渲染。正解是先按 `roundId` 定位到列表索引、触发该轮渲染，再执行滚动——这是导航与虚拟列表之间的接口契约，不是二选一的选型。


## 4. 生成式 UI：JSON → 组件

最高阶的 Agentic UI：Agent 不只输出文本，还输出**结构化的 UI 描述**，前端按注册表渲染成真实交互组件。

### 4.1 架构

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    LLM["LLM 结构化输出<br/>(教程 05-SpringAI核心机制/06-结构化输出)"] --> SCHEMA["UI Schema<br/>(受限 DSL，非任意 HTML)"]
    SCHEMA -->|SSE payload| REG["前端组件注册表<br/>type → 组件"]
    REG --> C1["OrderTable"]
    REG --> C2["ChartCard"]
    REG --> C3["ConfirmForm"]
    REG --> X["未知 type<br/>→ 安全降级为 JSON 展示"]

    style SCHEMA fill:#fff9c4
    style REG fill:#e3f2fd
    style X fill:#ffebee
```

### 4.2 实现：受限 DSL + 注册表

```tsx
// 1. 受限的 UI Schema（可辨识联合，与后端结构化输出契约对齐）
type UISpec =
  | { kind: 'order_table'; orders: Order[] }
  | { kind: 'metric'; label: string; value: string; trend?: 'up' | 'down' }
  | { kind: 'confirm_form'; fields: FormField[]; submitLabel: string }
  | { kind: 'chart'; chartType: 'line' | 'bar'; data: DataPoint[] };

// 2. 注册表：kind → 渲染器。新组件能力 = 注册一个条目，前端无需改核心代码
const registry: { [K in UISpec['kind']]: React.FC<Extract<UISpec, { kind: K }>> } = {
  order_table: OrderTable,
  metric: MetricTile,
  confirm_form: ConfirmForm,
  chart: ChartCard,
};

// 3. 渲染器：未知 kind 安全降级，绝不执行任何"代码"
function GenerativeBlock({ spec }: { spec: UISpec }) {
  const Component = registry[spec.kind];
  if (!Component) return <details><summary>未支持的内容块</summary><pre>{JSON.stringify(spec, null, 2)}</pre></details>;
  return <Component {...spec} />;
}
```

**规格参考：本节用到的 TypeScript 类型工具**（来源：[TypeScript Handbook: Utility Types](https://www.typescriptlang.org/docs/handbook/utility-types/)、[Mapped Types](https://www.typescriptlang.org/docs/handbook/2/mapped-types.html)）

这张表回答：registry 那一行复杂类型签名里的每个部件是什么、组合起来保证了什么？

| 工具 | 签名 | 含义 |
|---|---|---|
| 索引访问 | `UISpec['kind']` | 取联合所有成员 `kind` 字段的字面量联合（`'order_table' \| 'metric' \| ...`）——注册表的键域直接从协议推导，不手工重抄 |
| `Extract<T, U>` | `Extract<UISpec, { kind: K }>` | 从联合 `T` 中筛出可赋给 `U` 的成员——按 `kind` 精确取出该组件对应的 Spec 类型，使每个 `React.FC<...>` 的 props 逐组件精确 |
| 映射类型 | `{ [K in Keys]: ValueType }` | 对键域每个成员生成一个属性——registry 的每个 `kind` 都**必须**有对应组件，漏注册编译报错 |

### 4.3 安全红线（为什么必须是受限 DSL）

**永远不要让 LLM 输出 HTML/JSX 直接渲染**（`dangerouslySetInnerHTML`）。间接 Prompt 注入（[教程 12-Agent安全深度/00-Prompt注入分类与案例 §间接注入]）可以让 RAG 文档内容污染 LLM 输出——若输出可直接变成可执行 UI，等于把 XSS 的钥匙交给攻击者。受限 DSL + 白名单注册表是唯一安全形态：
- LLM 只能选择**已注册的组件类型**和**数据**，不能注入代码
- 数据经 `JsonViewer` 级别的只读渲染，无脚本执行面
- 组件内部对数据做二次校验（数值范围、枚举值）

**规格参考：dangerouslySetInnerHTML**（React DOM 特殊 prop，来源：[react.dev 通用组件参考](https://react.dev/reference/react-dom/components/common#dangerously-set-inner-html)）

这张表回答：这个逃生舱的签名、语义、以及为什么本体系对它亮红灯？

| 项 | 形态 | 说明 |
|---|---|---|
| 签名 | `dangerouslySetInnerHTML={{ __html: string }}` | 以原始 HTML 注入节点的唯一 React 通道（`innerHTML` 的声明式形态）；与 `children` **二选一**，同时用会报错 |
| 关键行为 | React **不做任何净化** | `__html` 里的 `<script>`、事件属性原样生效——净化责任完全在使用者，名字里的 "dangerously" 就是免责声明 |
| 本体系边界 | 禁止用于渲染 LLM 输出 | LLM 输出可能被间接注入污染（上文红线），一切生成内容走受限 DSL + 注册表的只读渲染 |


## 5. 协议标准化：AG-UI 与自定义事件流的关系

§2 的事件协议是本体系的自研契约；业界已经有一个开放标准在做同一件事——AG-UI（Agent-User Interaction Protocol）。本节回答三个问题：它和 MCP/A2A 各管哪一段、和自研 SSE 协议怎么取舍、Spring WebFlux 侧怎么适配。结论先说：**AG-UI 不是 §2 的替代品，而是"要不要把自研契约对齐到一个公共标准"的架构选项**。

### 5.1 三种协议各连一端：MCP / A2A / AG-UI

官方 README 的分工一句话说清："MCP gives agents tools; A2A allows agents to communicate with other agents; AG-UI brings agents into user-facing applications."（[AG-UI 仓库](https://github.com/ag-ui-protocol/ag-ui)）。三者是**互补**关系，不是三选一：MCP 的工程细节见 [教程 05-SpringAI核心机制/07-工具调用进阶与ToolCallingManager]，A2A 见 [教程 22-前沿专题/07-Agent间协作协议工程化]，AG-UI 对的就是本篇 §2 的自研事件协议。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    U["用户"] --> FE["前端 / 应用<br/>（Agentic UI）"]
    FE -->|"用户输入 / 审批答复"| AG["Agent 运行时<br/>（规划 / 工具循环 / 状态）"]
    AG -->|"有序事件流：文本 / 工具 / 状态 / 错误"| FE
    AG -->|"MCP：工具发现与调用"| T["工具 / 数据源"]
    AG -->|"A2A：Agent 间协作"| AG2["其他 Agent"]

    style FE fill:#e3f2fd
    style AG fill:#fff9c4
    style T fill:#e8f5e9
    style AG2 fill:#e8f5e9
```

### 5.2 AG-UI 是什么：一次请求进，一条有序事件流出

规范 1.0 的定义原话是 "one request in, one ordered stream of typed events out"——前端 POST 一个 `RunAgentInput`，Agent 回一条带类型的有序事件流，把用户能看到的全部（文本、工具调用、推理、共享状态、进度）都装进去（[AG-UI 规范 1.0](https://github.com/ag-ui-protocol/ag-ui/blob/main/docs/spec/1.0/index.mdx)）。

版本与成熟度（2026-10-24 核对）：**当前冻结版本是 1.0**，规范声明已发布版本永不修改；1.1 还在 draft。npm 包 `@ag-ui/core` 最新 1.0.3，元数据里 `agui.protocolVersion = "1.0"`（[npm](https://www.npmjs.com/package/@ag-ui/core)）。

| 协议要素 | 1.0 的规定 |
|---------|-----------|
| 入参 | `RunAgentInput`：`threadId`/`runId`/`messages` 必填；`state`/`tools`/`context`/`resume` 可选 |
| 出参 | 有序事件流；必须以 `RUN_STARTED` 或 `RUN_ERROR` 开头，以 `RUN_FINISHED` 或 `RUN_ERROR` 结束 |
| 默认传输 | HTTP + SSE：POST 一个 JSON 入参，响应 `text/event-stream`，每条 `data` **恰好一个**协议事件 |
| 断流恢复 | 不做流恢复（不用 SSE 的 `Last-Event-ID`）；重跑就是新 `runId` 的新 run |

### 5.3 事件族与"事件 → UI 动作"映射（1.0 共 31 个类型）

规范把事件分成**八个家族、三十一个事件类型**，其中只有 run 生命周期是生产方必须实现的，其余家族都是"有话说才发"（[事件族清单](https://github.com/ag-ui-protocol/ag-ui/blob/main/docs/spec/1.0/events/index.mdx)）。下表只列每族的代表事件与 UI 动作，完整 31 个以官方 schema 为准：

| 家族 | 代表事件（1.0） | UI 动作 | 与 §2.1 自研事件的对应 |
|------|----------------|---------|----------------------|
| Runs 与 steps | `RUN_STARTED` / `RUN_FINISHED` / `RUN_ERROR` / `STEP_STARTED` / `STEP_FINISHED` | 建/收本轮状态、终态渲染、错误卡、步骤时间线 | `round_start` / `round_end` / `error` |
| 文本消息 | `TEXT_MESSAGE_START` / `CONTENT` / `END`（`CHUNK` 为三段简写） | 开气泡、增量追加、收尾 | `token` |
| 工具调用 | `TOOL_CALL_START` / `ARGS` / `END` / `RESULT`（`CHUNK` 简写） | 建工具卡、增量显示参数、结案、结果折叠 | `tool_start` / `tool_progress` / `tool_end` |
| 推理 | `REASONING_START` / `MESSAGE_START` / `MESSAGE_CONTENT` / `MESSAGE_END` 等 | 思考块展开/折叠 | `thought_start` / `thought_delta` / `thought_end` |
| 共享状态 | `STATE_SNAPSHOT` / `STATE_DELTA` / `MESSAGES_SNAPSHOT` | 同步 Agent 状态与消息历史 | 无直接对应（自研协议没有状态同步） |
| Activity | `ACTIVITY_SNAPSHOT` / `ACTIVITY_DELTA` | 渲染对话流之外的进度面板 | `tool_progress` 的部分语义 |
| 子代理 | `SUBAGENT_STARTED` / `FINISHED` / `ERROR` | 子代理时间线与归属 | `parallelGroup` 只是并行标记，不等价 |
| 透传 | `RAW` / `CUSTOM` | 应用自定义处理或直接忽略 | 无直接对应 |

**一个反直觉点：1.0 没有独立的"审批请求"事件**。HITL 走的是 `RUN_FINISHED` 的 `outcome.type = "interrupt"`，由 `interrupts[]` 携带 `id`/`reason`/`message`/`toolCallId`/`responseSchema`/`expiresAt`；恢复是**新 run**，在 `RunAgentInput.resume` 里用 `ResumeEntry`（`interruptId`/`status`/`payload`）逐条作答（[Interrupts and Resume](https://github.com/ag-ui-protocol/ag-ui/blob/main/docs/spec/1.0/basic/patterns/interrupt-resume.mdx)）。这与本篇 §6"流终止于挂起点、审批走 REST、恢复开新流"的架构**同构**——标准协议把这条经验固化成了事件语义。

### 5.4 自研 SSE 协议 vs AG-UI：取舍判据

取舍先看四个维度：**可控性**（自研按业务裁剪 vs 公共 schema + `CUSTOM`/`RAW`/`metadata` 扩展）、**前端成本**（自研要自己写 reducer 与类型 vs 生态 SDK）、**互通性**（自研只能接自家后端 vs LangGraph/CrewAI 等桥接生态）、**演进风险**（自研自己承担兼容 vs 跟冻结版本但要升级适配）。

| 场景 | 建议 |
|------|------|
| 单产品单前端、事件强业务定制、团队小 | 自研，别为标准化付适配税 |
| 多前端（Web/桌面/移动）、要接第三方 Agent UI | AG-UI |
| 后端要接多个 Agent 框架/供应商 | AG-UI（桥接生态是它的主场） |

**两票升档**：① 需要接非自家前端/第三方 UI；② 需要接非自家 Agent 框架。两票任一命中就值得上 AG-UI；都未命中，自研更便宜——自研是"主权"，AG-UI 是"外交"。

### 5.5 Spring WebFlux 侧适配形态：内部模型不动，边界做翻译

适配铁律：**领域层的内部事件模型（§2.1）是唯一事实源，AG-UI 只出现在边界包**。这样协议升级不会穿透业务代码。下面是**概念代码**（AG-UI 协议映射，不是 Spring AI API；`Map` 只是序列化载体，生产可换 record + Jackson）：

```java
// 文件：demo/demo01/ui/agui/AgUiEventMapper.java（概念代码：内部事件 → AG-UI 1.0 事件）
import java.util.Map;

public final class AgUiEventMapper {

    /** 内部 round_start → RUN_STARTED；protocolVersion 声明生产方讲 1.0，别省。 */
    public static Map<String, Object> runStarted(String threadId, String runId) {
        return Map.of(
                "type", "RUN_STARTED",
                "threadId", threadId,
                "runId", runId,
                "protocolVersion", "1.0");
    }

    /** 内部 token → TEXT_MESSAGE_CONTENT；messageId 把同一条消息的增量串起来。 */
    public static Map<String, Object> textDelta(String messageId, String delta) {
        return Map.of(
                "type", "TEXT_MESSAGE_CONTENT",
                "messageId", messageId,
                "delta", delta);
    }
}
```

三个适配要点：**① 工具参数是增量字符串**——`TOOL_CALL_ARGS.delta` 是参数文本的片段，不是完整 args 对象；后端可以一次性发完整片段，也可以按 token 增量发，前端 reducer 必须按 `toolCallId` 累积拼接。**② 终态与配对**——流必须以 `RUN_STARTED` 或 `RUN_ERROR` 开头；关闭 run 前必须关闭已打开的 message/tool call/step/subagent；开流后的失败只能发 `RUN_ERROR`，不能再改 HTTP 状态码。这与 [教程 10-React前端与AgenticUI/04-流式工具调用与事件协议] 的"成对与恰好一次"是同一条硬要求——协议换了，账不换。**③ 不要伪造**——内部事件比 AG-UI 多的信息放 `CUSTOM` 或 `metadata`，不要塞进语义不匹配的标准事件字段。

### 5.6 成熟度与风险：版本钉死 + 适配层隔离

1.0 是**冻结版本**（发布后永不修改，schema 按摘要钉死），1.1 还在 draft，SDK 只从最新冻结版生成、不跟 draft——这比多数早期协议稳。但规范同时提醒：**新增的终态对旧 consumer 会被剥离、而剥离后"无 outcome = success"**，所以升级时不能只看"新增事件是否安全"。工程纪律五条：

| 纪律 | 做法 | 为什么 |
|------|------|--------|
| 版本钉死 | 依赖 `@ag-ui/core` 1.0.x，对齐 spec 1.0；`RUN_STARTED` 声明 `protocolVersion` | 1.1 draft 在演进，冻结版才是契约 |
| 适配层隔离 | AG-UI DTO 只出现在 `ui/agui` 包，领域层用内部事件模型 | 协议升级不穿透业务代码 |
| 录制回放 | 录真实事件流做回放/conformance 测试 | 升级时能发现 schema 与顺序破坏 |
| 未知事件策略 | consumer 容忍未知事件并告警，不崩溃 | 规范要求 tolerant reader |
| 终态回归 | 升级前专门回归 `outcome` 三态与 interrupt/resume | 新终态对旧 consumer 可能读成 success |

## 6. HITL 挂起与跨连接恢复

审批可能几小时后才有回应，SSE 连接不应挂着等（连接成本、代理超时）。架构决策：**流终止于挂起点，审批走 REST，恢复是新流**。

```mermaid
sequenceDiagram
    participant FE as 前端
    participant BE as WebFlux 后端
    participant Store as PendingToolStore(持久化)

    FE->>BE: POST /chat (SSE 开始)
    BE->>FE: tool_start / approval_request 事件
    Note over BE: 挂起：轮次状态 Checkpoint 化<br/>（教程 13-Observation可观测/07-指标治理：Token计量、SLO与基数熔断 §2 检查点）
    BE->>FE: round_end(finishReason="awaiting_approval")
    Note over FE: 连接正常关闭，UI 显示审批卡

    FE->>BE: POST /approvals/{id} {approved, comment}
    BE->>Store: 更新审批状态 + 写审计日志
    BE--xFE: 202 Accepted（含恢复端点）
    FE->>BE: POST /chat/resume/{roundId} (新 SSE)
    BE->>FE: 从 Checkpoint 恢复：继续工具循环/生成
    BE->>FE: tool_end / token / round_end
```

前端配合点：
- `round_end.finishReason === 'awaiting_approval'` 时，UI 把本轮标记为"挂起中"而非"完成"
- 审批响应返回 `resumeEndpoint`，用普通 `useChatStream` 开新流
- 用户刷新页面后，通过 `GET /rounds/active` 查回挂起中的轮次，重渲染审批卡（**跨刷新恢复**——会话状态持久化的消费端，[教程 11-企业级架构主干/06-历史记录持久化与合规 §对话回放]）


## 7. 错误交互：出错时的用户体验决定了信任底线

§1.1 信任曲线里跌幅最陡的一段就是出错时刻。错误交互的目标不是掩盖错误，而是**把信任谷底抬起来**——出错时的用户体验决定了信任底线。

### 7.1 错误分类与处理策略

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    E["Agent 错误"] --> T1["瞬时错误<br/>网络超时/API 限流"]
    E --> T2["逻辑错误<br/>工具返回错误数据"]
    E --> T3["能力错误<br/>Agent 无法完成任务"]
    E --> T4["安全错误<br/>越权/敏感操作"]

    T1 --> S1["自动重试 + 进度提示"]
    T2 --> S2["展示问题 + 询问用户"]
    T3 --> S3["诚实说明 + 提供替代方案"]
    T4 --> S4["阻断操作 + 安全提示"]
```

### 7.2 四类错误的交互设计

**瞬时错误（可重试）**——告诉用户发生了什么、系统正在怎么做、用户可以做什么：

```
⚠️ 查询超时，正在重试...（第 2/3 次）
[取消] [立即重试]
```

**逻辑错误（需要用户介入）**——这是最需要人工介入（Human-in-the-Loop）的场景（[教程 11-企业级架构主干/09-Human-in-the-Loop与审批流]）。不要默默选择一个可能错误的结果，把选择权交给用户：

```
🔍 查询到 3 个匹配的客户：
   1. 张三（上海） - 最近活跃
   2. 张三（北京） - 已注销
   3. 张三（深圳） - 活跃

请选择您要查询的客户，或者补充更多信息。
```

**能力错误（Agent 做不到）**——**诚实 > 掩饰**。承认局限并提供替代方案，比假装能做到但给出错误结果好得多；每一次"假装能做到"都是对信任的透支：

```
抱歉，我目前无法直接访问外部网站。
不过我可以通过以下方式帮助您：
   1. 根据您的描述搜索内部知识库
   2. 指导您如何在浏览器中查找该信息

您希望怎么做？
```

**安全错误**——不可协商，直接阻断，清晰说明原因和后续步骤：

```
⛔ 该操作需要管理员权限。
已自动终止，并记录到安全审计日志。

如需申请权限，请联系：admin@company.com
```

四类错误落到事件协议上都是 §2.1 的 `error` 事件：`code` 承载错误类别，`recoverable` 标注"瞬时/致命"——前端据此决定展示"重试按钮"还是"终止卡片"（reducer 分支见 §2.3）。

### 7.3 错误恢复的用户心理：信任恢复曲线

```mermaid
xychart-beta
    title "错误发生后用户信任度恢复曲线"
    x-axis "交互次数(错误后)" [0, 1, 2, 3, 4, 5]
    y-axis "信任度" 0 --> 100
    line [75, 35, 45, 55, 65, 72]
```

良好的错误交互可以把信任谷底从 35 抬高到 55 左右，关键因素有四个：

- **及时性**：错误发生后立即告知，不要等用户自己发现。
- **可理解**：用用户能理解的语言解释错误，不要展示原始 stack trace（协议层纪律是 ErrorEvent 只带 code + 人话，见 [教程 10-React前端与AgenticUI/04-流式工具调用与事件协议 §6]；本篇是它的 UI 侧）。
- **可操作**：给出用户可以采取的具体后续步骤（重试/换种问法/转人工）。
- **可归因**：说清楚是系统的问题还是用户输入的问题，不要甩锅给用户。


### 7.4 低置信答案的置信标注：不确定性的视觉语言

§7.1-§7.3 处理的是"已知的错"——错误已经发生。更隐蔽的信任杀手是"还不知道对不对"：Agent 给出了流畅、完整、但置信度低的答案。无标注的低置信答案是幻觉最高效的传播路径——用户把猜测当事实引用，事后发现时透支的信任远多于一次显式报错（§1.1 的落差不在"错了"，在"被骗了"）。前端要回答两件事：置信从哪来、长什么样。

**置信从哪来**：不是前端算的，是后端多源信号——自评估打分（模型自查一致性，[教程 15-架构师进阶/10-自我反思与Agent评估]）、检索证据强度（命中数量与相互一致度，观测口径见 [教程 13-Observation可观测/09-Advisor与RAG观测：检索质量可观测]）、工具结果完整度（超时/部分失败）。多源合成的信号是**范围**不是精确概率——UI 语义必须分档，展示"置信度 87%"这类伪精确数字反而制造确定性假象。

| 档位 | 语义 | 视觉语言 | 必配交互 |
|------|------|----------|----------|
| 有据 | 工具结果或多篇一致文献支撑 | 无标注（默认态） | 来源可溯源 |
| 部分有据 | 证据有限或相互冲突 | 琥珀色角标 + 虚线边框 | 角标可展开："依据 2 篇文档，其中 1 篇已过旧" |
| 推断 | 无直接证据，模型外推 | 灰蓝底纹 + "推断"徽标 | 展开推断依据 + 行动出口 |

三条判据：**颜色语义不越位**——不确定性用琥珀/虚线，不用纯红（红色是 §7.2 错误的专属语义，挪用会让用户误读成"答错了"）；**标注必须可解释**——只给低置信徽标不给原因是恐吓不是透明，点击展开为什么低置信；**低置信必配行动出口**——"换个问法/补充背景/转人工"，呼应 §7.3 的可操作要素，让用户对不确定性有事可做而不是干焦虑。阈值按领域校准：医疗/法律/金融场景"部分有据"就要从严降档，闲聊场景可整体关闭标注（处处标注等于狼来了）。数据侧：置信信号作为事件协议的扩展字段下发（扩展决策归 [教程 10-React前端与AgenticUI/04-流式工具调用与事件协议]），前端只做视觉映射，不自算置信。


### 7.5 Agent 主动求助：澄清问题的交互形态

§7.2 的逻辑错误是"事后问"——已经查错了再让用户选。对称的场景是"事前问"：需求模糊时（"帮我看看那个问题"——哪个问题？）先澄清再动手。何时问、何时猜，判据是一条成本对比：**澄清成本**（一次交互往返，打断用户心流）对阵**错答成本**（整轮重做 + 信任损耗）——预期错答成本高于澄清成本就问，反之宁可给出可纠错的猜测。问的形态按交互成本从低到高分四档：

| 形态 | 适用 | 设计判据 |
|------|------|----------|
| 快捷选项 chips | 意图二选一、参数补全（"查今天的还是本周的？"） | 选项穷尽且互斥——用户在选项里找不到想要的，这次澄清就是负体验；必留"其他（请补充）"逃生口 |
| 结构化表单 | 需同时澄清 ≥3 个维度（报销查询：时段+部门+单据类型） | 每项带默认值，改哪个答哪个；多问题合并成一屏，禁止挤牙膏式逐条追问 |
| 自由文本追问 | 开放性缺口（目标描述太笼统） | 问题里复述已理解的部分（"你是想分析 A 的 B，对吗？"），不让用户从零再来一遍 |
| 默认值 + 可纠错 | 低风险高频场景（日常查询） | 不问了，按最可能解释执行并显式声明假设（"已按上周数据统计，需要别的时段请说"）——把澄清降级为可逆的猜测 |

两条收口纪律：**一次澄清 ≤2-3 个问题**——再多就是审讯，用户宁可弃用；**低风险高频场景宁猜勿问**——每次都反问的助手没人用，猜测必须"显式声明 + 可纠错"，沉默的猜测才是事故。与审批的关系要分清：审批（§3.3，后端状态机见 [教程 11-企业级架构主干/09-Human-in-the-Loop与审批流]）是"方案已定，求放行"——默认焦点落在拒绝侧；澄清是"方案未定，求输入"——默认动作是"按推荐项办"。两者共用卡片+选项+备注的 UI 骨架，但默认按钮语义相反，把审批交互原样套给澄清，用户会把"确认理解"点成"确认执行"。协议侧：澄清挂起与 §6 的审批挂起共用"流终止于挂起点、答复走 REST、恢复开新流"的同一机制；要不要独立的 clarification 事件类型（而非复用 approval_request）属事件协议扩展，归 [教程 10-React前端与AgenticUI/04-流式工具调用与事件协议]。


## 8. 常见误区与反模式

| 反模式 | 症状 | 纠正 |
|--------|------|------|
| 30 秒白屏 | 工具执行期间无任何反馈 | thought/tool_start 事件驱动过程展示；3 秒规则 |
| 审批盲签 | 审批卡只显示"是否允许"没有参数/理由 | tool args（脱敏后）+ riskLevel + reason 全量展示 |
| 完整工具结果进事件 | 大结果撑爆前端内存/卡顿 | resultPreview + 详情按需 REST 拉取 |
| LLM 输出直接渲染 HTML | 间接注入 → XSS | 受限 DSL + 白名单注册表（§4.3） |
| 挂起时连接干等 | SSE 连接挂几小时等审批 | 流终止于挂起点，审批走 REST，恢复开新流 |
| 截断当完成 | 预算耗尽的部分回答被当完整答案 | finishReason 显式渲染（"回答因预算限制被截断"） |
| 事件协议无版本 | 后端加事件类型前端静默崩溃 | 协议带 version 字段；未知 type 安全跳过 |
| 思考过程强制展开 | 认知过载 | 默认折叠，正在思考时显示活动指示 |
| 出错静默或甩锅 | 用户自己发现异常；错误提示怪用户 | §7.3 四要素：及时/可理解/可操作/可归因 |
| 错误一律硬答 | 能力不足时装作能答，给出错误结果 | 能力错误诚实说明 + 替代方案（§7.2） |


## 9. 适用场景与不适用场景

### 适用场景

- 工具调用密集的 Agent（客服工单、数据分析、运维巡检）——工具卡片/并行组直接适用
- 有危险操作需审批的 Agent（退款、删除、变更）——审批卡 + 挂起恢复
- 结果天然结构化的场景（报表、订单、图表）——生成式 UI
- 高风险行业（金融/医疗）——过程透明与审计备注是合规需求（[教程 15-架构师进阶/17-Agent治理与合规框架]）

### 不适用场景

- 纯文本闲聊 Agent——完整 Agentic UI 是过度设计，token 流 + 简单状态即可
- 思考过程本身涉密（含敏感推理或系统提示）——thought 事件应可配置关闭（后端过滤）
- 用户完全没有干预意愿/能力的场景——HITL 卡片无意义，直接走策略降级
- 嵌入第三方页面的小组件——生成式 UI 的注册表模式在小构件里成本过高，降级为纯文本


## 10. 总结

收尾先给一张**交互完整性清单**——它把本篇全部机制按交互阶段收拢，验收一个 Agentic UI 时逐行核对：

| 阶段 | 必须有 | 最好有 |
|------|--------|--------|
| 请求发出 | 加载动画 | 预计耗时 |
| 推理中 | 步骤时间线 | 可展开的思考链 |
| 工具调用 | 工具摘要 | 参数详情（可展开） |
| 结果生成 | 流式打字 | Markdown 实时渲染 |
| 结果完成 | 复制/再试按钮 | 来源引用、相关推荐 |
| 出错 | 错误说明 | 恢复选项 |
| 高风险操作 | 确认弹窗 | 可修改方案 |

| 概念 | 一句话 |
|------|--------|
| Agentic UI | 渲染 Agent 的行为（思考/行动/挂起/恢复），不只是文本流 |
| 事件协议 | 前后端共同契约：可辨识联合 + 单调 id + 显式 finishReason |
| 工具卡片 + 并行组 | 过程透明的核心组件；进度由后端事件喂出 |
| 透明度四级 | 隐形/摘要/详情/原始，按用户群体与场景选档（§3.4） |
| 审批卡 | 拒绝为安全默认；参数+理由+备注进审计；支持修改与等待预期（§3.3） |
| 生成式 UI | 受限 DSL + 白名单注册表，JSON→组件，永不直接渲染 LLM 的 HTML |
| 挂起恢复 | 流终止于挂起点，审批走 REST，恢复开新流（Checkpoint 支撑，§6） |
| 错误四类 | 瞬时重试/逻辑问人/能力诚实/安全阻断——错误交互决定信任底线（§7） |
| 信任曲线 | Agent UX 的核心任务是管理不确定感：降落差、加速恢复（§1.1） |
| 3 秒规则 | 静默超过 3 秒必须有可感知进度信号 |
| 协议版本化 | version + 未知 type 安全跳过，前后端独立演进 |
| 思考展示三档 | 动作级/摘要级/原始级，渐进披露；摘要后端产，前端不截断（§3.5） |
| 会话导航三件套 | 轮次锚点 + 长回答目录化 + 搜索定位；锚点第一天就要有（§3.6） |
| 置信标注 | 分档不标伪精确百分比；可解释 + 必配行动出口；红色留给错误（§7.4） |
| 澄清求助 | 澄清成本 vs 错答成本定"问不问"；一次 ≤2-3 问；低风险宁猜勿问（§7.5） |
| AG-UI | Agent↔前端的开放事件协议；与自研协议按"两票升档"取舍，适配层隔离（§5） |

Agent UX 的最终目标是一个看似矛盾的双重追求：一方面让用户感觉 Agent"像一个聪明的同事"，另一方面让用户始终清楚"这是一个需要监督的 AI 工具"。在拟人化和透明化之间找到平衡，是 Agentic UI 设计者最核心的功课。

## 11. 合上书自测

先别翻回去——下面 10 问凭记忆作答，再对照前文核查：

1. 事件协议里每条事件的单调 `id` 服务于什么能力？用时间戳做 id 为什么被否决？
2. 工具结果为什么不整份进事件流？`resultPreview` 与"详情按需拉取"各自承担什么？
3. `dangerouslySetInnerHTML` 的 `{ __html }` 意味着什么责任？生成式 UI 为什么必须改走受限 DSL + 白名单注册表？
4. HITL 挂起时为什么让 SSE 流正常终止、审批走 REST，而不是让连接挂着等？用户刷新页面后靠什么接口找回挂起中的轮次？
5. 注册表类型 `{ [K in UISpec['kind']]: React.FC<Extract<UISpec, { kind: K }>> }` 里，索引访问与 `Extract` 分别保证了什么？漏注册一个 `kind` 会发生什么？
6. 透明度四个等级（隐形/摘要/详情/原始）分别适合什么用户？工具名翻译与参数脱敏各守哪一道关？
7. 四类错误（瞬时/逻辑/能力/安全）的交互策略各是什么？为什么"能力错误"必须诚实而不是硬答？确认弹窗的默认按钮为什么不能是"确认执行"？
8. 思考过程展示为什么默认摘要级而非全透明？三档尺度各配什么任务？"前端折叠"为什么不算脱敏？
9. 置信标注为什么分档而不显示"置信度 87%"？低置信标注必须配哪两样东西？澄清四形态的选档判据是哪条成本对比？
10. MCP、A2A、AG-UI 各连接哪两端？AG-UI 1.0 用什么机制表达 HITL 挂起与恢复？自研协议与 AG-UI 的取舍有哪"两票"？

**React 路线到此完成**。下一步进入实践：[项目/04-React-Agent控制台](../../项目/04-React-Agent控制台/00-需求分析与生产态架构.md) — 把教程 00-Agent基础与核心/03-工具调用 的全部知识组合成一个完整的 Agent 前端项目。后端配套深化见 [教程 10-React前端与AgenticUI/04-流式工具调用与事件协议]。
