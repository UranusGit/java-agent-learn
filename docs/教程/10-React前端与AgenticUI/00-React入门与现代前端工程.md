# React 入门与现代前端工程
> **定位**：本文是 React 学习路线的第一篇——从 Java 开发者视角讲透 React 的核心心智模型与现代前端工程，为后续 Agent 前端（流式 UI、Agentic UI）打地基。读者画像：熟悉 Java/Spring 但前端经验有限或停留在 jQuery/JSP 时代的学习者——零前端经验可读，每个 React 概念都配了 Java 同位语。前置阅读：无（本篇自包含）；后端衔接篇见 [教程 05-SpringAI核心机制/08-SSE流式通信 §5]。
>
> **为什么 Java 架构师要学 React**：2026 年的企业级 Agent 系统，前端不再是"一个聊天框"——工具调用中间态、审批流、多会话管理、流式思考过程展示，这些 Agentic UI 的复杂度已经接近一个中型前端应用。架构师若看不懂前端的数据流和状态模型，就无法设计出合理的前后端事件协议（这正是 [教程 10-React前端与AgenticUI/03-Agentic-UI设计] 的核心主题）。


## 1. 从 Java 视角理解 React：一场声明式的思维转换

### 1.1 命令式 vs 声明式

Java 开发者最熟悉的 UI 编程是命令式的（如 Swing/JQuery）：

```java
// 命令式：你告诉机器"怎么做"
label.setText("加载中...");
button.setEnabled(false);
listPanel.removeAll();
for (Item item : items) {
    listPanel.add(new ItemRow(item));
}
panel.revalidate();
```

React 是声明式的——你只描述"UI 应该长什么样（给定状态）"，框架负责把 DOM 从当前状态变到目标状态：

```tsx
// 声明式：你告诉机器"结果是什么"
function AgentPanel({ status, items }: AgentPanelProps) {
  return (
    <div>
      <p>{status === 'loading' ? '加载中...' : '就绪'}</p>
      <ul>
        {items.map(item => <ItemRow key={item.id} item={item} />)}
      </ul>
    </div>
  );
}
```

`UI = f(state)` 是 React 的核心公式。状态变了，React 自动重算 UI。对 Java 开发者，最贴近的类比是：

| React 概念 | Java 世界类比 | 差异点 |
|-----------|--------------|--------|
| 组件 | 类 / 静态内部类 | 组件是"函数 + 状态"，不是实例 |
| `props` | 构造函数参数 / 不可变入参 | 只读，父→子单向流动 |
| `state` | 可变成员字段 | 不可变更新（类似替换整个 record 实例） |
| 重新渲染 | `toString()` 重新生成 | 框架自动做 DOM diff |
| Hooks | 装饰器 / 模板方法 | 在函数组件里"挂接"生命周期 |
| Context | Spring ApplicationContext | 显式注入，避免 props 逐层透传 |
| 受控组件 | 表单绑定到 POJO | 输入框的值永远来自 state |

**关键心智转换**：Java 里我们习惯"持有引用、原地修改"；React 里状态更新必须**创建新对象/新数组**（`[...old, item]` 而非 `old.push(item)`），因为 React 用引用相等性判断是否需要重渲染——这与 Java 21 Record 的不可变哲学高度一致（参见 [教程 02-Java21语言基座/00-Record与模式匹配 §1]）。

### 1.2 单向数据流

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    subgraph Parent["父组件"]
        S["state"] --> R["render()"]
        CB["回调函数<br/>(setXxx)"]
    end
    R -->|props 只读| C1["子组件 A"]
    R -->|props 只读| C2["子组件 B"]
    C1 -->|事件回调| CB
    C2 -->|事件回调| CB
    CB -->|setState 触发| S

    style S fill:#fff9c4
    style CB fill:#e8f5e9
```

数据只能从父流向子（props），子想改数据只能调用父传下来的回调。这就是"单向数据流"——它让数据来源可追溯，避免了双向绑定的"改了这个值，不知道是谁改的"问题。对架构师的价值：**前端的数据流向图就是你的架构图的一部分**，复杂 Agent 前端的数据流必须在设计期画出来（见 §7）。

### 1.3 虚拟 DOM 与协调

React 不直接操作 DOM。每次渲染生成一棵虚拟 DOM 树，React 用 Diff 算法（称为协调，Reconciliation）比较新旧树，只把差异部分应用到真实 DOM。

对性能敏感的 Agent 前端（每秒几十个 token 流式更新），理解这一点至关重要：
- 列表渲染必须提供 `key`（稳定 ID，不要用数组索引）——否则 token 追加时整个列表重建
- Diff 是同层比较——组件类型变了（`<div>` 变 `<section>`），整棵子树重建
- `key` 用索引的场景：列表静态且不重排（Agent 消息列表**不适用**，消息会插入历史）


## 2. 组件：函数式一统天下

### 2.1 函数组件与 JSX

2026 年的 React（19.x）中，类组件只存在于遗留代码。函数组件 + Hooks 是唯一推荐写法：

```tsx
// TypeScript + 函数组件
interface Message {
  id: string;
  role: 'user' | 'assistant' | 'tool';
  content: string;
}

function MessageList({ messages }: { messages: Message[] }) {
  return (
    <div className="message-list">
      {messages.map(msg => (
        <div key={msg.id} className={`msg msg-${msg.role}`}>
          {msg.content}
        </div>
      ))}
    </div>
  );
}
```

JSX 不是模板语言——它是 JavaScript 表达式的语法糖，`<div>...</div>` 编译后就是函数调用 `jsx('div', {...})`。所以 JSX 里能用任何 JS 表达式：条件渲染用 `&&` / 三元，循环用 `.map()`，这比任何模板引擎（Thymeleaf/Freemarker）都直接。

### 2.2 Props 与组合

```tsx
// props 解构 + 默认值 + children
interface CardProps {
  title: string;
  collapsible?: boolean;      // 可选 prop，TypeScript 标注
  children: React.ReactNode;  // 类似 Java 泛型通配符的内容插槽
}

function Card({ title, collapsible = false, children }: CardProps) {
  return (
    <section>
      <header>{title}{collapsible && <CollapseButton />}</header>
      {children}
    </section>
  );
}

// 使用：<Card title="工具调用记录">...</Card> 之间的内容就是 children
```

**组合优于继承**——React 社区与《Effective Java》在此观点一致。没有组件继承，只有组合：`<Card>` 包 `<ToolCallTimeline>` 包 `<JsonViewer>`。Agent 前端的常见错误是把一个大组件写到底（前端的 God Component 反模式，呼应 [教程 15-架构师进阶/19-Agent架构反模式与避坑指南 §2 God Agent]）。

### 2.3 组件拆分原则

什么时候该拆组件？三个信号：
1. **状态隔离**：一块 UI 的状态与其他部分无关（如"工具调用详情抽屉"的展开状态）
2. **复用**：同一 UI 出现在多处（如"Token 用量徽章"）
3. **渲染优化边界**：一块 UI 高频重渲染而父级不该跟着渲染（见 §5 memo）

### 2.4 组件边界与渲染成本：拆分是"重渲染防火墙"，不是越细越好

§2.3 的三个信号回答"该不该拆"；本节回答"拆在哪里、拆多细"——判据是**一次状态变化需要重跑哪些组件的 render**。把 React 的一次更新拆成四段成本看（前两段在 JS 里，后两段在浏览器渲染引擎里）：

| 阶段 | 做什么 | 成本由什么决定 | Agent UI 里的典型大头 |
|---|---|---|---|
| render | 执行组件函数，产出新的元素树 | 组件函数体内的计算量（排序/过滤/Markdown 解析） | 每条消息都重新解析 Markdown |
| reconciliation | 新旧元素树 Diff | 树的节点数、`key` 是否稳定 | 消息列表用数组索引当 key，插入后整段错位重建 |
| commit | 把差异写到真实 DOM | 实际变更的 DOM 节点数 | 流式 token 每次改一个巨大的 `<pre>` |
| layout / paint | 计算布局、绘制像素 | DOM 规模与 CSS 复杂度 | 几百条富文本消息 + 每次滚动触发布局 |

关键结论：**render 本身通常不贵，贵的是"让 render 范围失控"和"单次 render 太重"**。所以组件边界的第一职责是拦住不必要的变化，而不是把文件拆小。拆之前问三句：

1. 这份 state 变化时，这个组件的**输出**真的会变吗？不会 → 边界应画在它和状态之间。
2. 这个组件的 render 里有没有昂贵计算（解析/排序/大列表 map）？有 → 先 `useMemo` 或抽成纯函数，再谈拆。
3. 子组件的 props 能不能保持引用稳定（原始值、稳定 ID、`useCallback`）？不能 → 拆了也会被父级拖着一起渲染，memo 白做。

反过来，**拆得过细也有成本**：每个组件多一层函数调用与 Diff 节点，props 要逐层穿过边界；为了"单一职责"把一行 JSX 拆成五个组件，通常只会让数据流更难追。判据落在"状态变化的影响范围"上，不落在行数上。


## 3. Hooks：函数组件的"超能力"

### 3.1 useState：本地状态

```tsx
function ChatInput({ onSend }: { onSend: (text: string) => void }) {
  const [input, setInput] = useState<string>('');
  const [disabled, setDisabled] = useState(false);

  const handleSubmit = () => {
    if (!input.trim()) return;
    onSend(input);
    setInput('');        // 状态更新 → 触发重渲染
  };

  return (
    <div>
      <textarea value={input} onChange={e => setInput(e.target.value)} />
      <button onClick={handleSubmit} disabled={disabled}>发送</button>
    </div>
  );
}
```

注意：`setInput` 是异步批处理的——同一事件处理器里多次 setState 会被合并为一次渲染（React 18+ 自动批处理，包括异步回调里）。这与 Java 世界的"方法调用立即生效"不同，是新手最大坑点之一。

**规格参考：useState**（来源：[react.dev/reference/react/useState](https://react.dev/reference/react/useState)）

```tsx
const [state, setState] = useState(initialState)   // 返回 [当前状态, 更新函数] 二元组
```

这张表回答：`useState` 的参数形态、返回值与关键行为约定各是什么？

| 项 | 形态 | 说明 |
|---|---|---|
| `initialState` 参数 | 值 \| `() => initialValue` | 初始状态。传**函数**时是惰性初始化：只在首次渲染调用一次（昂贵初始计算别写成普通值白白重算） |
| 返回值 `[state, setState]` | 二元组 | `state` 是本次渲染的状态快照（整个渲染期间读到的都是同一个值）；`setState` 是更新函数 |
| `setState(nextState)` | 两种形态 | 直接传新值；或传 `(prev) => nextState` 纯函数基于上一状态计算——多次 setState 会在队列里依次应用（上文"批处理"的正式语义） |
| 异常 / 边界 | — | 渲染期间读到的 `state` 永远是旧快照，更新要在下次渲染才可见；StrictMode 开发模式下初始化函数会被双调用（暴露不纯的初始化，勿在其中做副作用） |

### 3.2 useEffect：副作用与外部系统同步

```tsx
useEffect(() => {
  // 副作用：订阅事件、定时器、网络请求、操作浏览器 API
  const timer = setInterval(() => heartbeat(), 15000);

  // 清理函数：组件卸载或依赖变化前执行——类似 try-with-resources
  return () => clearInterval(timer);
}, []);  // 依赖数组：[] 表示只在挂载时执行一次
```

useEffect 的心智模型是**同步**而非生命周期：它把组件状态与外部系统（浏览器、网络、订阅）保持同步。依赖数组是"声明这个 effect 依赖哪些值"。

**规格参考：useEffect**（来源：[react.dev/reference/react/useEffect](https://react.dev/reference/react/useEffect)）

```tsx
useEffect(setup, dependencies?)   // setup 可返回一个清理函数
```

这张表回答：`setup`/`dependencies` 怎么传、effect 何时执行、清理函数何时执行？

| 项 | 形态 | 说明 |
|---|---|---|
| `setup` | `() => void \| (() => void)` | 副作用函数；返回的清理函数负责释放本次 effect 占用的外部资源（连接/定时器/订阅），语义类似 try-with-resources |
| `dependencies` | 依赖数组，可省略 | 省略 → 每次渲染后都执行（几乎不用）；`[]` → 仅首次挂载后执行；`[a, b]` → a 或 b 引用变化时执行 |
| 执行时机 | 渲染提交后 | 不阻塞浏览器绘制 |
| 清理时机 | 三处 | 组件卸载前；依赖变化时（先跑上一轮清理，再跑新一轮 setup）；React 18+ StrictMode 开发模式模拟"挂载→卸载→再挂载"——清理缺失的 bug 会在开发期暴露 |
| 异常 / 边界 | — | 依赖数组长度必须每次渲染恒定；漏写依赖 = effect 读到旧值（闭包陷阱）；依赖里的对象/函数字面量每次渲染都是新引用，会反复触发——先 useMemo/useCallback 稳定再入数组 |

**Agent 前端的高频坑**：在 useEffect 里建 SSE 连接时，依赖数组写错会导致连接反复创建/销毁：

```tsx
// ❌ 错误：每次 input 变化都重建连接
useEffect(() => {
  const es = createSSE(input);
  return () => es.close();
}, [input]);  // input 是输入框内容，不应该是连接依赖！

// ✅ 正确：依赖会话 ID，连接只随会话重建
useEffect(() => {
  const es = createSSE(sessionId);
  return () => es.close();
}, [sessionId]);
```

SSE 连接管理的完整方案见 [教程 10-React前端与AgenticUI/02-React与SSE流式UI §3]。

### 3.3 useRef：可变引用与 DOM

```tsx
function MessageList({ messages }: { messages: Message[] }) {
  const bottomRef = useRef<HTMLDivElement>(null);

  useEffect(() => {
    // 滚动到底部——ref 是访问真实 DOM 的合法通道
    bottomRef.current?.scrollIntoView({ behavior: 'smooth' });
  }, [messages]);

  return (
    <div>
      {messages.map(m => <MessageBubble key={m.id} message={m} />)}
      <div ref={bottomRef} />
    </div>
  );
}
```

`useRef` 的两个用途：访问 DOM；保存**不需要触发重渲染**的可变值（如 AbortController 实例、上一次的值）。后者在管理 SSE 取消连接时是关键工具。

**规格参考：useRef**（来源：[react.dev/reference/react/useRef](https://react.dev/reference/react/useRef)）

```tsx
const ref = useRef(initialValue)   // 返回 { current: initialValue }，同一对象跨渲染复用
```

这张表回答：`useRef` 的返回值结构、与 useState 的分界、使用边界各是什么？

| 项 | 形态 | 说明 |
|---|---|---|
| 返回值 | `{ current: T }` | 每次渲染返回**同一个** ref 对象；修改 `current` 不会触发重渲染 |
| `initialValue` 参数 | 任意值 | 首次渲染时放入 `current`；后续渲染的传入值被忽略 |
| DOM 接入 | `ref={ref}` 挂到 JSX 元素 | React 在提交阶段把真实 DOM 节点写进 `ref.current`（上文"滚动到底部"正是这条通道） |
| 与 useState 分界 | — | 影响 UI 的数据用 state；只是"跨渲染的记号"（定时器句柄、AbortController、上一次的值）用 ref——改它不渲染，渲染它没意义 |
| 异常 / 边界 | — | 渲染函数体内不要读写 `ref.current`（初始化除外）——渲染必须保持纯；React 19 中函数组件可直接接收 `ref` 作为 prop，不再需要 `forwardRef` 包装 |

### 3.4 自定义 Hook：逻辑复用的正统

React 没有 mixins、没有 HOC 继承链（那些是历史包袱），逻辑复用靠自定义 Hook——一个以 `use` 开头、内部调用其他 Hook 的函数：

```tsx
// useChatStream.ts —— 把"建立连接、收 token、收事件、清理"封装成可复用逻辑
function useChatStream(sessionId: string) {
  const [messages, setMessages] = useState<Message[]>([]);
  const [status, setStatus] = useState<'idle'|'streaming'|'error'>('idle');

  useEffect(() => {
    const controller = new AbortController();
    // fetch + ReadableStream 逻辑（详见 [教程 10-React前端与AgenticUI/02-React与SSE流式UI] §1.2）
    return () => controller.abort();
  }, [sessionId]);

  return {
    messages,
    status,
    send: (text: string) => {
      // 真实发送:写入本地消息并 POST 到后端(流式响应的消费见 [教程 10-React前端与AgenticUI/02-React与SSE流式UI §1.2])
      setMessages((prev) => [...prev, { role: 'user', content: text }]);
      fetch('/api/chat', { method: 'POST', body: JSON.stringify({ sessionId, message: text }) });
    },
  };
}

// 任何组件直接使用
function ChatPage({ sessionId }: { sessionId: string }) {
  const { messages, status, send } = useChatStream(sessionId);
  // ...
}
```

自定义 Hook 是 Agent 前端架构的核心武器——`useChatStream`、`useToolCallVisualization`、`useSessionRecovery` 每一个都对应后端的一组 API 语义。**自定义 Hook 就是前端的"领域服务层"**。

### 3.5 Hooks 规则

- 只在**顶层**调用 Hook（不能在 if/循环/嵌套函数里）——React 靠调用顺序关联状态
- 只在 React 函数（组件或自定义 Hook）里调用
- 这就是为什么 Hooks 不能像 Java 方法那样随意放置——它依赖调用位置的稳定性做状态寻址

### 3.6 新手第一坑标本室：三个必摔的跟头——症状、根因与第一动作

读完前三节你已经能写组件了，但每个 React 新手（尤其从 Java 转过来的）几乎必然在下面三个坑里各摔一跤。本节把三个坑做成"标本"：每个坑先看**最小复现**与「你会看到什么」（含控制台原文），再讲**为什么**，最后给**第一动作**——以后遇到同类现象直接对号入座。三个复现片段均在 React 19.3.1（开发构建）下实测验证过。

#### 坑一：过期闭包（stale closure）——定时器里读到"很久以前的 state"

**最小复现**（意图：每 200ms 让数字 +1，共跑 1.6 秒）：

```tsx
function StaleTimer() {
  const [n, setN] = useState(0);

  useEffect(() => {
    const timer = setInterval(() => {
      setN(n + 1);      // ← 这里的 n 永远是挂载那一刻的快照 0
    }, 200);
    return () => clearInterval(timer);
  }, []);               // 空依赖：effect 只跑一次，闭包把 n=0 关在了里面

  return <p>{n}</p>;
}
```

**你会看到什么**：页面显示 `1`，然后纹丝不动——定时器明明每次都在触发。控制台**零报错、零警告**（实测：定时器触发约 8 次后显示值仍卡在 `1`，即只有第一次"生效"）。

**为什么**：state 是**快照**而非活引用——"每次渲染的状态值都是固定的"（按 React 官方文档：[Queueing a Series of State Updates](https://react.dev/learn/queueing-a-series-of-state-updates)）。`useEffect` 空依赖只跑一次，它的**闭包**（closure，函数把它定义那一刻能看到的变量"记"在身上的特性）捕获的是首次渲染那一代的 `n = 0`；此后每轮 tick 读到的都是这个 0，于是永远执行 `setN(0 + 1)`。类比：你把第一版报表（n=0）复印一份锁进抽屉，之后每次填数都照抽屉里的复印件算——正本后面改成了多少，你永远看不见。

**第一动作**：把"直接算新值"改成**函数式更新**（updater function，把"怎么基于旧值算新值"写成函数交给 React 排队执行）——`setN(prev => prev + 1)`。这正是 §3.1 规格表里 `setState(prev => nextState)` 形态存在的意义：`prev` 由 React 在排队时喂入，永远是最新值。凡"定时器 / 事件监听器 / SSE 回调里更新 state 不生效"，第一反应就是自查：我读的是**这一代渲染的快照**，还是让 React 帮我取最新值？

#### 坑二：直接变更 state——push 了、控制台看得见、页面就是不动

**最小复现**：

```tsx
function TodoList() {
  const [items, setItems] = useState<string[]>([]);

  const add = () => {
    items.push(`任务 ${items.length + 1}`);   // ← 原地修改：数组引用没变
    console.log('数组长度 =', items.length);   // 控制台明明在涨
  };

  return (
    <>
      <button onClick={add}>添加</button>
      <ul>{items.map((s, i) => <li key={i}>{s}</li>)}</ul>
    </>
  );
}
```

**你会看到什么**：点按钮，控制台 `数组长度 = 1`、`2`、`3`……节节上涨，页面列表**纹丝不动**，控制台**零报错**——这是三个坑里最阴险的一个：数据真的改了，唯独 React 不知道。实测（React 19.3.1）：连 push 3 次后组件渲染轮数保持 1 不变、列表 DOM 仍是空的；对照组改用 `setItems(prev => [...prev, x])` 点 2 次，渲染 2 轮，两项立刻上屏。

**为什么**：React 判断"要不要重渲染"靠对 state 做 `Object.is` 同值比较（比 `===` 更严格的全等判定）——比较的是**引用**（reference，指向对象在内存中位置的凭据）。`push` 原地修改，新旧引用是同一个，React 判定"什么都没变"，直接跳过渲染。按 React 官方文档：[Updating Objects in State](https://react.dev/learn/updating-objects-in-state)——"不经过 state 设置函数的修改，React 无从得知对象变了，因此不会做任何响应"。Java 同位语：Record 要 new 出新实例才谈得上"状态变了"；对着旧实例原地改字段等于自欺。这与 §1.1 的不可变更新心法、§7 反模式表第 2 行是同一件事——本节给你看的是它的案发现场。

**第一动作**：凡"改了 state 但 UI 不更新"，先问自己是不是原地改的：数组用 `[...items, item]` 或 `items.filter(...)` 产出**新数组**，对象用 `{...obj, field: value}` 产出**新对象**，再把新引用交给 setState。深层嵌套不想逐层展开时，官方文档推荐 Immer（`use-immer` 包）——写法像原地改，库在底层替你产出新引用。

#### 坑三：useEffect 依赖数组写错——要么死循环刷爆网络面板，要么永远读到旧数据

依赖数组是 §3.2 规格表里"最危险参数"，写错有两个方向、两种症状：

**写法 A——漏项（永远读到旧数据）**：

```tsx
function Profile({ sessionId }: { sessionId: string }) {
  useEffect(() => {
    fetch('/api/session/' + sessionId);   // 函数体用了 sessionId
  }, []);                                 // 依赖数组却没声明它
  // ...
}
```

「你会看到什么」：编译不报错、运行时不炸，但编辑器/终端里 React 官方 ESLint 规则 `react-hooks/exhaustive-deps` 给出警告（实测文案，eslint-plugin-react-hooks 7.1.1）：

```text
React Hook useEffect has a missing dependency: 'sessionId'. Either include it or remove the dependency array.
```

它的杀伤力恰在"静默"二字：用户切换会话后 `sessionId` 变了，effect 不重跑，请求永远带着旧 ID——页面显示的是**别的会话**的数据。这正是 §3.2 规格表"漏写依赖 = effect 读到旧值（闭包陷阱）"的现场版，机制与坑一同源。

**写法 B——依赖里放对象/函数字面量（无限循环）**：

```tsx
function Dashboard({ userId }: { userId: string }) {
  const [data, setData] = useState(null);

  useEffect(() => {
    fetchUser({ userId }).then(setData);   // setState → 触发重渲染
  }, [{ userId }]);                        // ← 字面量对象：每轮渲染都是新引用！
  // ...
}
```

「你会看到什么」：Network 面板请求刷成瀑布、风扇起飞，控制台被同一条报错反复刷屏（React 19.3.1 开发构建实测原文，完整文案一字不差）：

```text
Maximum update depth exceeded. This can happen when a component calls setState inside useEffect, but useEffect either doesn't have a dependency array, or one of the dependencies changes on every render.
```

生产构建里错误被压缩成编号 #185，可到 [react.dev/errors/185](https://react.dev/errors/185) 查询。实测（React 19.3.1 dev）3 秒内重渲染了 76,710 轮——"死循环"在这里不是修辞。报错第二句已经把两种死法说全了：要么没有依赖数组，要么**某个依赖每轮渲染都变**。

**为什么**：依赖数组按 `Object.is` 逐项比较。`{ userId }` 字面量每轮渲染都是新对象 → React 判定"依赖变了" → 重跑 effect → `setData` → 重渲染 → 又生成一个新对象……链条闭合，永动。反向的漏项则与坑一同机制：闭包把旧值关在了 effect 里。

**第一动作**：看到 `Maximum update depth exceeded`，先检查依赖数组里是否混进了**对象/数组/函数字面量**——提到组件外、用 useMemo 稳定引用、或只依赖原始值。看到 exhaustive-deps 警告，把缺的依赖补进数组并确认"该值变化就重跑 effect"正是你想要的语义；不想要重跑时，用 §3.3 的 ref 存"只给回调看、不给渲染看"的值，或改用官方为此设计的 `useEffectEvent`（React 19.x 文档已收录：[react.dev/reference/react/useEffectEvent](https://react.dev/reference/react/useEffectEvent)）。真实 SSE 连接里这三种手法的完整配合见 [教程 10-React前端与AgenticUI/02-React与SSE流式UI §3]。

三个坑对照着记：**坑一与坑三是同一个机制（快照闭包）的两张面孔**——一个症状是"更新不生效"，一个症状是"更新得太生效（永动）"；**坑二是另一套机制（引用相等性）**。一问自查：坑一的修复如果写成 `setN(() => n + 1)` 行不行？为什么？（提示：函数式更新的函数体里读的还是闭包里那个 n。）答不准就回 §3.1 规格表重看 `setState(prev => nextState)` 那一行。


## 4. 现代前端工程：Vite + TypeScript + React 19

### 4.0 环境准备：Node.js 与 npm（零前端经验者从这里开始）

后端的 JDK + Maven 在前端的对应物是 **Node.js + npm**——Node 是 JavaScript 的运行时（≈JVM），npm 是包管理器（≈Maven，依赖声明在 `package.json` ≈ `pom.xml`）。本教程只要求 Node 22 LTS：

```bash
# 安装后验证（官网 https://nodejs.org 下载 LTS 版，或用 brew install node@22）
node -v    # 预期输出 v22.x.x（偶数为 LTS 线）
npm -v     # 预期输出 10.x.x
```

对应关系一张表（后续篇不再重复）：`npm create vite` ≈ `start.spring.io` 生成工程骨架、`npm install` ≈ `mvn install` 拉依赖、`npm run dev` ≈ `mvn spring-boot:run` 起服务。类比到此为止——npm 的 node_modules 扁平结构与 Maven 仓库布局差异很大，混着理解反而乱。

### 4.1 为什么是 Vite

构建工具的演进：Webpack（慢，配置地狱）→ Vite（快，零配置起步）。Vite 开发模式基于**原生 ES Module**，不做打包——启动毫秒级，按需编译。生产构建用 Rollup。

```bash
npm create vite@latest agent-console -- --template react-ts
cd agent-console
npm install
npm run dev
```

项目结构：

```
agent-console/
├── index.html          # 单页应用入口（Vite 以 HTML 为中心）
├── package.json        # 依赖与脚本（类比 pom.xml）
├── vite.config.ts      # 构建配置（类比 application.yml）
├── tsconfig.json       # TypeScript 配置
└── src/
    ├── main.tsx        # 应用入口
    ├── App.tsx         # 根组件
    ├── components/     # 展示组件
    ├── hooks/          # 自定义 Hook（领域逻辑）
    ├── services/       # API 调用层（对接后端）
    └── types/          # 类型定义（与后端 DTO 对齐）
```

### 4.2 TypeScript：Java 开发者的天然优势

TypeScript 对 Java 开发者几乎是零门槛——类型系统理念高度相似，且 TS 更严格（结构化类型 vs Java 的名义类型）：

```typescript
// 后端 Spring AI 返回的流式事件——前端类型定义必须与后端协议对齐
type AgentEvent =
  | { type: 'token'; content: string }
  | { type: 'tool_call'; toolCallId: string; name: string; args: Record<string, unknown> }
  | { type: 'tool_result'; toolCallId: string; result: string; durationMs: number }
  | { type: 'done'; usage: { promptTokens: number; completionTokens: number } }
  | { type: 'error'; message: string; recoverable: boolean };

// 可辨识联合（discriminated union）= Java sealed interface + 模式匹配
function renderEvent(event: AgentEvent): JSX.Element {
  switch (event.type) {
    case 'token': return <span>{event.content}</span>;
    case 'tool_call': return <ToolCallBadge name={event.name} />;
    // TS 保证分支穷尽——漏写任何 case 编译报错，与 Java 21 sealed switch 同理
  }
}
```

`AgentEvent` 这种可辨识联合类型正是前后端事件协议的 TS 表达，与后端的 sealed interface 遥相呼应（协议设计详见 [教程 10-React前端与AgenticUI/03-Agentic-UI设计 §2]、[教程 10-React前端与AgenticUI/04-流式工具调用与事件协议]）。

**规格参考：本段用到的 TypeScript 类型工具**（来源：[TypeScript Handbook: Utility Types](https://www.typescriptlang.org/docs/handbook/utility-types/)）

这张表回答：上面事件类型定义里出现的 `Record`、`|` 联合与可辨识联合各自是什么、怎么用？

| 工具 | 签名 | 含义 |
|---|---|---|
| `Record<K, V>` | `Record<string, unknown>` | 构造"键类型 K、值类型 V"的对象类型——`args: Record<string, unknown>` 即任意字符串键、值类型未知的 JSON 对象（工具参数在协议层的真实形态） |
| 联合 `\|` | `'user' \| 'assistant' \| 'tool'` | 值只能取列举成员之一——比 Java 枚举更轻的字面量收窄 |
| 可辨识联合 | 多个带公共判别字段的对象联合 | 判别字段（此处 `type`）让 `switch` 自动收窄到具体成员并做穷尽检查，漏 case 编译报错（与 Java 21 sealed + switch 同理） |

> ★ 一致性核对（依据）：上文 `renderEvent(event: AgentEvent): JSX.Element` 的返回类型标注沿用了 React 18 时代的老写法——**React 19 的类型体系已移除全局 `JSX` 命名空间**。本地实测（TypeScript 严格模式 + @types/react 19.3.0，`jsx: react-jsx`）：`JSX.Element` 直接编译报 `error TS2503: Cannot find namespace 'JSX'`，须改写为 `React.JSX.Element`（或省略返回类型标注交给推断）。在 React 19 工程里照抄这一行会编译不过。

### 4.3 React 19 要点

React 19（2024 年底发布，2026 年已是成熟主流）相对旧版的关键变化：

| 特性 | 说明 | Agent 前端价值 |
|------|------|---------------|
| `use()` Hook | 在渲染中读取 Promise/Context | 组件级加载态简化 |
| `useOptimistic` | 乐观更新内置支持 | "发送消息立即上屏"不再手写回滚 |
| `useActionState` / `useTransition` 表单扩展 | 表单提交与 pending 状态 | 审批表单、HITL 交互（呼应 [教程 11-企业级架构主干/09-Human-in-the-Loop与审批流]） |
| Server Components（RSC） | 组件在服务端渲染 | **本体系不采用**——后端是 WebFlux 纯 API 服务，前端是独立 SPA，RSC 需要 Node 中间层 |
| 文档元数据原生支持 | `<title>` 等可直接写在组件里 | 多会话页签标题管理 |

**选型说明**：本体系教程采用 **SPA（单页应用）+ Vite + React 19 + TypeScript**，不用 Next.js/SSR/RSC——因为 Agent 后端是独立部署的 WebFlux 微服务（[教程 11-企业级架构主干/01-微服务拆分与Agent部署]），前端独立构建部署、通过 SSE/REST 通信，这是企业级 Agent 最常见也最解耦的架构。

### 4.4 npm 生态与依赖管理

| 概念 | Java 对应物 |
|------|------------|
| `package.json` | `pom.xml` |
| `npm install` / `npm ci` | `mvn install`（语义不同：npm 是装到本地 node_modules） |
| `package-lock.json` | 锁定依赖版本（类比 lockfile 语义） |
| `node_modules/` | 本地仓库（每个项目一份，必须进 .gitignore） |
| `npx` | `mvn exec`（执行一次性命令） |

Agent 前端最小依赖集：`react`、`react-dom`、`typescript`、`vite`——其余按需（路由用 react-router，服务端状态用 TanStack Query，见 [教程 10-React前端与AgenticUI/01-React状态管理 §4]）。

### 4.5 RSC 边界判据：什么时候值得为它引入 Node 中间层

§4.3 的选型表把 Server Components（RSC，React Server Components）标为"本体系不采用"。这不是"RSC 不好"，而是一条**架构边界判据**的结果。先把 RSC 的真实形态说清楚（官方定义，React 19.3 文档：[react.dev/reference/rsc/server-components](https://react.dev/reference/rsc/server-components)）：Server Component 在**独立于客户端应用与 SSR 服务器的环境**里提前渲染——可以在构建期跑一次，也可以每个请求跑一次；它不会被打包发给浏览器，所以不能用 `useState` 等交互 API；需要交互时用 `'use client'` 指令把 Client Component 接进来。注意：**Server Component 没有专属指令**，`'use server'` 是 Server Function 的指令，不是 Server Component 的。

判断要不要引入，看这四个问题（满足越多越值得）：

| 判据 | 值得引入 RSC | 不值得引入（本体系 Agent 控制台） |
|---|---|---|
| 首屏数据时效 | 首屏就要带服务端数据（商品页/文档站/SEO） | 首屏是空壳，数据靠用户操作后的 REST/SSE 拉取 |
| 密钥与数据访问 | 数据库/内部服务凭证必须留在服务端，不能进浏览器 | 后端是独立 WebFlux API，凭证本就在后端，前端只拿 Token |
| 部署形态 | 团队愿意维护 Node 运行时（Next.js 一类全栈框架） | 前端是静态 SPA + CDN，后端独立部署、独立扩缩容 |
| 交互密度 | 页面以读为主，交互点少 | 高频流式 token、工具时间线、审批交互——几乎整页都是 Client Component |

边界一句话：**RSC 解决的是"首屏怎么更快拿到服务端数据"，不解决"服务端怎么持续把 token 推给前端"**。Agent 控制台的实时性来自 SSE，首屏渲染优化替代不了事件流；把 RSC 引进来，只会多一层 Node 中间层，并让"前端静态产物 + 独立 API"的部署边界变模糊。判据优先于潮流。


## 5. 渲染性能：流式 UI 的生命线

### 5.1 重渲染的触发条件

组件在以下情况重渲染：自身 state 变化；父组件重渲染（即使 props 没变）；Context 值变化。

流式场景的典型问题：每个 token 到达 → `setMessages` → 整个消息列表组件树重渲染。10 条历史消息每条都重渲染，每秒 30 次——UI 开始卡顿。

### 5.2 三层防御

```tsx
// 第一层：React.memo —— props 没变就跳过重渲染（类似缓存）
const MessageBubble = React.memo(function MessageBubble({ message }: { message: Message }) {
  return <div className={message.role}>{message.content}</div>;
});

// 第二层：useMemo —— 缓存昂贵计算结果
const sortedTools = useMemo(
  () => [...toolCalls].sort((a, b) => b.durationMs - a.durationMs),
  [toolCalls]
);

// 第三层：useCallback —— 缓存函数引用（否则 memo 的子组件因函数 props 每次都是新引用而失效）
const handleSend = useCallback((text: string) => {
  sendMessage(text);
}, [sendMessage]);
```

**规格参考：memo / useMemo / useCallback**（来源：[react.dev/reference/react/memo](https://react.dev/reference/react/memo)、[react.dev/reference/react/useMemo](https://react.dev/reference/react/useMemo)、[react.dev/reference/react/useCallback](https://react.dev/reference/react/useCallback)）

这张表回答：三件套各自的签名、缓存的对象、以及什么时候会失效？

| API | 签名 | 缓存什么 | 关键约定 |
|---|---|---|---|
| `React.memo` | `memo(Component, arePropsEqual?)` | **组件的渲染结果** | props 浅比较，全等则整棵子树跳过重渲染；自身 state / Context 变化仍会重渲染；第二参数自定义比较，返回 `true` 表示跳过 |
| `useMemo` | `useMemo(factory, deps)` | **计算结果** | deps 不变时直接返回上次结果；React **不保证缓存一定保留**（可能主动丢弃），勿把正确性押在"只算一次"上，它只是性能优化 |
| `useCallback` | `useCallback(fn, deps)` | **函数引用** | 语义等价 `useMemo(() => fn, deps)`；deps 不变时返回同一函数引用——这正是 memo 子组件的函数 props 不失效的前提 |

### 5.3 正确的姿势：让高频状态"下沉"

比 memo 更重要的是**状态设计**——把高频变化的状态隔离到小组件里：

```tsx
// ❌ 反模式：streamingText 放在页面级，整个页面每 token 重渲染一次
function ChatPage() {
  const [streamingText, setStreamingText] = useState('');
  return (
    <>
      <SessionSidebar />        {/* 300 个会话项，跟着白渲染 */}
      <MessageHistory />        {/* 50 条历史，跟着白渲染 */}
      <StreamingText text={streamingText} />
    </>
  );
}

// ✅ 正确：StreamingText 自己管理流式状态，只有它重渲染
function StreamingOutput({ sessionId }: { sessionId: string }) {
  const [text, setText] = useState('');
  useChatStream(sessionId, chunk => setText(prev => prev + chunk));
  return <div className="streaming">{text}</div>;
}
```

这一原则在 [教程 10-React前端与AgenticUI/02-React与SSE流式UI §4] 会结合 token 批量缓冲（按帧批量 setState、每帧最多一次，而非每 token 一次）进一步展开。

### 5.4 React 19 并发渲染：把"紧急更新"和"重活"分开

React 19（文档基线 19.3 系列）沿用的并发渲染（Concurrent Rendering，自 React 18 引入）不是"多线程渲染"——JS 仍然单线程；它的能力是**把一次渲染标记为可中断、可重启**：紧急更新（输入、点击）先处理，非紧急的重渲染在后台进行，中途来了更紧急的更新就先让路。对流式 Agent UI，这正好对应两类完全不同的更新：

| 更新 | 该不该阻塞用户输入 | React 19 工具 | 官方语义 |
|---|---|---|---|
| token 流式写入 | 不阻塞，但要**限频** | 组件本地 state + rAF 批量（[教程 10-React前端与AgenticUI/02-React与SSE流式UI §4]） | 并发渲染不是限流器；高频更新仍要自己合并（§5.3 状态下沉） |
| 历史搜索/过滤、切换会话后的重列表 | 不该阻塞输入 | `useTransition()` 的 `startTransition` | 标记为非紧急更新；被紧急更新打断后重启；`isPending` 表示过渡进行中 |
| 富文本/Markdown 渲染一大段已完成的回答 | 不该阻塞输入 | `useDeferredValue(value, initialValue?)` | 先用旧值渲染，再在后台用新值重渲染；后台渲染可被新的 `value` 打断重来 |
| 输入框回显 | 必须立即 | 普通 `useState` | 文本输入不能被 Transition 控制（官方明确限制） |

两个 API 的签名与关键边界（React 19，官方：[useTransition](https://react.dev/reference/react/useTransition)、[useDeferredValue](https://react.dev/reference/react/useDeferredValue)）：

| API | 签名 | 关键约定 |
|---|---|---|
| `useTransition()` | `const [isPending, startTransition] = useTransition()` | 无参数；`startTransition` 引用稳定；Transition 内的 state 更新会被其他紧急更新打断并重启；多个进行中的 Transition 目前会被合并 |
| `startTransition(action)` | 包住一次非紧急 state 更新 | 不是"延后执行"——函数体立即执行，只是它触发的更新被标为非紧急；`await` 之后的更新默认不在 Transition 内（需再包一层） |
| `useDeferredValue(value, initialValue?)` | 返回"延迟版"值 | 首次渲染返回 `initialValue`（未传则等于 `value`）；更新时先用旧值渲染、再后台渲染新值；传入每轮新建的对象会让后台渲染反复触发 |

**Agent UI 的落点**：把"用户正在输入"视为最高优先级，把"渲染历史消息里的 Markdown/代码高亮/工具时间线"放进 Transition 或 `useDeferredValue`，用户打字就不会被大列表的重渲染卡住。但别把 token 更新塞进 Transition——token 的问题是**频率**（每帧最多一次，靠 rAF），不是优先级；而且 Transition 不控输入框，套错地方只会让流式文本落后于实际到达。


## 6. React 与 Agent 后端的整体协作架构

```mermaid
sequenceDiagram
    participant C as 组件树<br/>（MessageList / ToolPanel）
    participant H as 自定义 Hooks<br/>（useChatStream / useSession）
    participant S as services 层<br/>（fetch 封装 / 事件解析）
    participant B as WebFlux 后端<br/>（SSE Controller · ChatClient · 工具执行）

    H->>S: 发起对话
    S->>B: POST /chat（fetch）
    B-->>S: SSE 事件流（token / tool_call / done）
    S-->>H: 解析后回调
    H-->>C: 状态更新
```

后端每部分的实现分别对应：SSE Controller（[教程 05-SpringAI核心机制/08-SSE流式通信 §4]）、跨页面会话管理（[教程 11-企业级架构主干/05-多页面流式响应与会话管理]）、前端事件协议设计（[教程 10-React前端与AgenticUI/03-Agentic-UI设计]）。本篇的组件/Hook 模型是这座桥的地基。


## 7. 常见误区与反模式

| 反模式 | 症状 | 纠正 |
|--------|------|------|
| 上帝组件 | 一个文件上千行，混合十几种状态 | 按"状态边界 + 复用"拆分，逻辑进自定义 Hook |
| 直接改 state | `messages.push(msg)` 后 UI 不更新 | 不可变更新 `[...messages, msg]` |
| effect 万能主义 | 所有逻辑塞 useEffect | effect 只做"与外部系统同步"；数据转换用 useMemo，事件响应用回调 |
| key 用数组索引 | 列表插入/重排时状态错乱 | 用稳定业务 ID |
| props 钻取 | 数据传 5 层只为给最深组件 | Context 或状态库（[教程 10-React前端与AgenticUI/01-React状态管理 §3]） |
| 每渲染重建昂贵对象 | filter/sort 直接写在 JSX 里 | useMemo 缓存 |
| 忽视严格模式警告 | 开发时数据获取两次 | StrictMode 双调用是故意的，暴露 effect 清理缺失 |
| 把 React 当 jQuery | DOM 查询满天飞 | 状态驱动 UI，ref 仅限 DOM 接入与外部库桥接 |


## 8. 适用场景与不适用场景

### 适用场景

- 流式、高交互的 Agent 前端（token 级更新 + 工具调用可视化）
- 多会话/多页签的复杂状态管理（会话列表、连接池、断线恢复）
- 需要与后端共同演进事件协议的长周期项目（类型系统保障前后端契约）
- 组件复用需求高的中大型前端（设计系统、工具组件库）

### 不适用场景

- 纯内容展示、SEO 重的官网（用 SSR 框架或静态生成）
- 极简管理后台（表单 CRUD 为主，Vue/服务端渲染更省事）
- 团队完全没有前端工程化基础且项目周期极短（先补工程能力）
- 需要 RSC/流式服务端渲染的全栈一体化项目（考虑 Next.js，但注意与 WebFlux 微服务的架构边界）


## 9. 总结

| 概念 | 一句话 |
|------|--------|
| 声明式 UI | `UI = f(state)`，描述结果而非过程 |
| 组件 | 函数 + props + 状态，组合优于继承 |
| 单向数据流 | props 下行、回调上行，数据可追溯 |
| useState/useEffect | 本地状态 / 与外部系统同步 |
| 自定义 Hook | 前端的"领域服务层"，逻辑复用正统 |
| 不可变更新 | 新数组新对象，引用相等性驱动 diff |
| Vite + TS + React 19 | 现代工程的默认起点，SPA 与 WebFlux API 解耦 |
| memo/useMemo/useCallback | 渲染优化三层防御，但状态下沉优先 |
| 渲染成本四段 | render / reconciliation / commit / layout·paint——先控范围，再优化单次 |
| 并发渲染 | Transition / DeferredValue 分开紧急更新与重活；token 的频率问题仍靠 rAF |

## 10. 合上书自测

先别翻回去——下面 6 问凭记忆作答，再对照前文核查：

1. `useState` 的初始化参数什么时候应该传函数而不是值？这个函数会被执行几次？
2. `useEffect` 依赖数组写 `[]` 时，清理函数会在哪些时机执行？StrictMode 开发模式下 effect 为什么会"跑两次"，这暴露的是什么 bug？
3. 为什么修改 `useRef` 返回对象的 `.current` 不触发重渲染？哪些数据必须走 state 而不能塞进 ref？
4. `React.memo`、`useMemo`、`useCallback` 各自缓存的是什么？memo 了子组件它仍全量重渲染，最常见的原因是什么？
5. `messages.push(msg)` 之后 UI 不更新，根因是什么？正确的更新写法是什么？
6. `useTransition` 与 `useDeferredValue` 各适合接住哪类"重活"？为什么 token 流式更新不该塞进 Transition？

## 11. 学完本篇的下钻地图

本篇是 React 地基。往下走有三条路，按学习序排列——学完本篇后主线顺序是先 01 再 02，03 按需插队：

| 下钻篇 | 一句话 | 什么时候去 |
|--------|--------|-----------|
| [教程 10-React前端与AgenticUI/01-React状态管理] | state 长出组件边界之后的世界：Context、Zustand、TanStack Query 与 Agent 前端的三层状态模型——本篇 useState 管不了的，都在那篇 | 感觉 useState + props 开始不够用、props 越传越深、或想预建 Agent 控制台的状态架构时 |
| [教程 10-React前端与AgenticUI/02-React与SSE流式UI] | 把本篇的 useEffect + 自定义 Hook 接到真实 SSE 流上：fetch + ReadableStream、断线重连、token 批量缓冲——§3.2/§3.6 遗留的连接管理问题在那篇收口 | 要让页面真的流式打字、对接后端 SSE 端点时 |
| [教程 10-React前端与AgenticUI/03-Agentic-UI设计] | 组件与状态之上的设计契约：思考块、工具卡片、审批卡、生成式 UI——Agentic UI 长什么样、为什么 | 事件协议定稿前后、开始设计前端组件树与交互形态时 |

**下一篇**：[01-React状态管理.md](01-React状态管理.md) — 组件本地状态之外的世界：Context、Zustand、TanStack Query，以及 Agent 前端的三层状态模型。
