# Agentic UI 设计
> **定位**：本文是 React 路线的收官篇——从"渲染一条文本流"进化到"渲染一个 Agent 的完整行为"：事件协议设计、思考过程展示、工具调用透明化、生成式 UI（JSON→组件）、HITL 审批交互、错误交互。读者画像：已读完 [教程 00-Agent基础与核心/03-工具调用]，能实现流式对话界面的开发者。前置阅读：[教程 10-React前端与AgenticUI/02-React与SSE流式UI]、后端事件源见 [教程 10-React前端与AgenticUI/04-流式工具调用与事件协议]。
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

**设计原则**（本文用 React 落地；其 UX 原理展开见 §1.1 信任曲线、§3.4 透明度分级与 §6 错误交互）：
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

第 15 次左右的骤降代表一次"预期落差"——Agent 给出了不完美或错误的回答。本篇接下来的一切机制（§3.4 透明度分级、§6 错误交互）都在做两件事：**降低落差幅度，加速信任恢复**。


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
| `approval_request` 是独立事件 | HITL 挂起可能持续数小时，与流的生命周期解耦（§5） | 阻塞在 SSE 里——连接白挂几小时，弃 |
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

**交互决策**：默认折叠降低认知负担；但**正在思考时**要有一个活动指示（"正在思考…"骨架屏），让用户知道系统没死——这就是"3 秒规则"：超过 3 秒的静默必须有可感知的进度信号（本篇 §7 反模式表的第一行"30 秒白屏"是它的反面）。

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

- **展示足够的信息**：让审批者在充分了解上下文的情况下做决策——Agent 的推理理由（`reason`）、将要执行的操作（`action` + 脱敏后参数）、预期结果都要在卡上。审批不是盲签（§7 反模式表第二行）。
- **默认安全**：确认弹窗的**默认焦点/默认按钮**应落在"取消"或"需要更多信息"上，而不是"确认执行"——回车连按或误触都不应触发危险操作。上文"允许执行"用醒目危险色，就是这条原则的视觉实现。
- **支持修改**：不要只给"批准/拒绝"两个选项。允许用户修改 Agent 的方案后再批准——备注框是最低形态，完整形态是可编辑参数后重新提交。
- **时间戳与等待预期**：审批可能排队等待（§5 的挂起可以持续数小时），要展示预计等待时间，避免审批者以为"点了没反应"。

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

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    subgraph INLINE["内联展示"]
        A["Agent 回复中嵌入工具结果"] --> A1["根据查询结果（1,247 条记录），Q3 销售额…"]
    end

    subgraph SIDE["侧边面板"]
        B["主对话区"] --> B1["侧边：工具执行详情"]
        B1 --> B2["可折叠 / 可关闭"]
    end

    subgraph HOVER["悬浮卡片"]
        C["鼠标悬停关键词"] --> C1["弹出：来源工具和数据"]
    end
```

**推荐组合**：摘要内联 + 详情侧边面板——用户在主对话区看到结果概要，需要深入了解时打开侧边面板查看执行细节。悬浮卡片适合"来源引用"类的轻量溯源。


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


## 5. HITL 挂起与跨连接恢复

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


## 6. 错误交互：出错时的用户体验决定了信任底线

§1.1 信任曲线里跌幅最陡的一段就是出错时刻。错误交互的目标不是掩盖错误，而是**把信任谷底抬起来**——出错时的用户体验决定了信任底线。

### 6.1 错误分类与处理策略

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

### 6.2 四类错误的交互设计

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

### 6.3 错误恢复的用户心理：信任恢复曲线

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


## 7. 常见误区与反模式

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
| 出错静默或甩锅 | 用户自己发现异常；错误提示怪用户 | §6.3 四要素：及时/可理解/可操作/可归因 |
| 错误一律硬答 | 能力不足时装作能答，给出错误结果 | 能力错误诚实说明 + 替代方案（§6.2） |


## 8. 适用场景与不适用场景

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


## 9. 总结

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
| 挂起恢复 | 流终止于挂起点，审批走 REST，恢复开新流（Checkpoint 支撑） |
| 错误四类 | 瞬时重试/逻辑问人/能力诚实/安全阻断——错误交互决定信任底线（§6） |
| 信任曲线 | Agent UX 的核心任务是管理不确定感：降落差、加速恢复（§1.1） |
| 3 秒规则 | 静默超过 3 秒必须有可感知进度信号 |
| 协议版本化 | version + 未知 type 安全跳过，前后端独立演进 |

Agent UX 的最终目标是一个看似矛盾的双重追求：一方面让用户感觉 Agent"像一个聪明的同事"，另一方面让用户始终清楚"这是一个需要监督的 AI 工具"。在拟人化和透明化之间找到平衡，是 Agentic UI 设计者最核心的功课。

## 10. 合上书自测

先别翻回去——下面 7 问凭记忆作答，再对照前文核查：

1. 事件协议里每条事件的单调 `id` 服务于什么能力？用时间戳做 id 为什么被否决？
2. 工具结果为什么不整份进事件流？`resultPreview` 与"详情按需拉取"各自承担什么？
3. `dangerouslySetInnerHTML` 的 `{ __html }` 意味着什么责任？生成式 UI 为什么必须改走受限 DSL + 白名单注册表？
4. HITL 挂起时为什么让 SSE 流正常终止、审批走 REST，而不是让连接挂着等？用户刷新页面后靠什么接口找回挂起中的轮次？
5. 注册表类型 `{ [K in UISpec['kind']]: React.FC<Extract<UISpec, { kind: K }>> }` 里，索引访问与 `Extract` 分别保证了什么？漏注册一个 `kind` 会发生什么？
6. 透明度四个等级（隐形/摘要/详情/原始）分别适合什么用户？工具名翻译与参数脱敏各守哪一道关？
7. 四类错误（瞬时/逻辑/能力/安全）的交互策略各是什么？为什么"能力错误"必须诚实而不是硬答？确认弹窗的默认按钮为什么不能是"确认执行"？

**React 路线到此完成**。下一步进入实践：[项目/04-React-Agent控制台](../../项目/04-React-Agent控制台/00-需求分析与生产态架构.md) — 把教程 00-Agent基础与核心/03-工具调用 的全部知识组合成一个完整的 Agent 前端项目。后端配套深化见 [教程 10-React前端与AgenticUI/04-流式工具调用与事件协议]。
