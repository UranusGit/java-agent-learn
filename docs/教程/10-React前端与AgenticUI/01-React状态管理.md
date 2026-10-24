# React 状态管理
> **定位**：本文讲透 React 应用的状态管理全景——从 useState 的边界出发，经过 Context、Zustand，到服务端状态，最终落到 Agent 前端的三层状态模型。读者画像：已读完 [教程 10-React前端与AgenticUI/00-React入门与现代前端工程]，能写函数组件与自定义 Hook 的开发者。前置阅读：[教程 10-React前端与AgenticUI/00-React入门与现代前端工程 §3 Hooks]。
>
> **为什么状态管理是 Agent 前端的核心难题**：一个 Agent 控制台同时存在——高频流式状态（每秒几十 token）、会话级状态（历史、连接）、全局状态（用户、主题、租户）、服务端状态（会话列表、配额）。不分类管理，必然演变成"全局一个大 store，改一个 token 全页面重渲染"的灾难。这与后端把"控制面/数据面"分离是同构的架构问题（[教程 11-企业级架构主干/00-管控分离架构 §2]）。


## 1. 状态的分类学：先分类，再选型

90% 的状态管理混乱源于"没分类就选库"。先建立分类框架：

```mermaid
mindmap
  root((前端状态))
    本地 UI 状态
      输入框内容
      弹窗开关
      抽屉展开态
      useState / useReducer
    客户端全局状态
      当前会话 ID
      主题 / 语言
      侧边栏布局
      Context / Zustand
    服务端状态
      会话列表
      用户信息 / 配额
      历史消息
      TanStack Query
    高频流式状态
      token 流
      工具执行中间态
      下沉到小组件 + ref 缓冲
```

四类状态的**更新频率、共享范围、一致性要求完全不同**，选型策略也不同。核心原则：

> **本地状态不上提（避免无关重渲染），全局状态不下放（避免 props 钻取），服务端状态不用客户端库管理（丢失缓存/重验证/失效语义），高频状态要隔离（避免连坐渲染）。**

### 1.1 三层状态模型：按"真相住在哪"分层

上面的四分类按**更新频率与共享范围**切。换一个互补的视角——按**真相（source of truth，一份数据的权威版本存在哪、谁说了算）**切，任何 state 都能归入三层：

| 层 | 真相住在哪 | 解决什么问题 | 生命周期 | Agent 控制台例子 |
|----|-----------|-------------|---------|----------------|
| ① 本地 state | 组件自己（渲染之间的记忆） | 一块 UI 自己的交互瞬时值，别人不需要知道 | 随组件挂载/卸载生灭 | 输入框草稿、抽屉展开、hover 态 |
| ② 跨组件共享 state | 浏览器内存（store / Context） | 多个组件要读写同一份**客户端生成**的数据 | 随页面会话生灭 | 会话列表、当前会话 ID、主题、布局 |
| ③ 服务端状态 | **服务器**——客户端持有的只是缓存副本 | 让客户端数据与远端真相对齐（拉取、缓存、失效、重验证） | 跨页面持续存在，随缓存策略淘汰 | 历史消息、配额、用户信息；**SSE 推送与轮询是它的特殊形态**——不是"拉一次存住"，而是服务端主动把最新真相同步过来 |

归层判据一句话：**问"这份数据的权威版本变了，谁说了算"**——组件自己说了算是①，前端说了算是②，后端说了算是③。③最容易误判：历史消息看起来"是前端在用"，但它是数据库表的**投影**（投影 = 数据库数据在客户端的一份影子副本，改影子不算数）——真相在数据库，所以归③。四分类里的"高频流式状态"在三层视角下是①的特例：它天然只属于本地，只是额外背了"高频率"这条约束。

**为什么"什么都往一个全局 store 塞"是错的**——把三层压平成一层的三个恶果：

1. **③塞进 store = 手工重新发明缓存**：服务端数据进了 Zustand 后，失效、重拉、窗口聚焦重验证、竞态（先发的请求后到、旧数据覆盖新数据）全要自己手写——§4 TanStack Query 开箱即用的语义被全部放弃，还容易写出"删了会话、列表不刷新"的账实不符。
2. **①塞进 store = 重渲染范围失控**：输入框内容进了全局 store，每敲一个字，全应用订阅者都把 selector 跑一遍——本该是输入框自己的私事，被强行变成了公共广播。
3. **生命周期错配**：组件卸载后它的本地瞬时值理应一起消失，但全局 store 不会自动清——残留的草稿、消失不了的抽屉开关，都是"房子拆了垃圾还在"。

类比后端：本地变量不进 Redis，服务间共享状态不上报数据库，数据库真相绝不复制进内存就当权威——前端三层模型与 [教程 11-企业级架构主干/00-管控分离架构] 的"谁管辖什么"是同一条划分纪律。§5 的三层架构图就是本判据落到 Agent 控制台的产物。

一问自查：会话列表是②还是③？（提示：会话记录的真相存在哪？谁删了它才算真删？）

### 1.2 作用域分层：本地 / 会话 / 应用全局

§1.1 按"真相住在哪"分层；工程落地还要再按**作用域**分一维——同一份真相，能活多久、跨不跨会话、跨不跨页签，决定了它该放哪。两维交叉，Agent 控制台的状态才有落点：

| 作用域 | 生命周期 | 典型状态 | 存放位置 | 四个测试：刷新 / 切会话 / 关页签 / 换页签 |
|---|---|---|---|---|
| 本地 UI | 随组件挂载/卸载 | 输入框草稿、抽屉展开、hover | `useState` / `useReducer` | 全丢——这是对的 |
| 会话级 | 随"当前会话"切换，可跨组件 | 当前会话 ID、该会话的滚动位置、未发送草稿、连接状态 | Zustand 按 `sessionId` 分键；或 URL（会话 ID） | 会话 ID 活（在 URL）；草稿看产品选择；关页签丢 |
| 应用全局 | 随应用生命周期 | 登录用户、租户、主题、功能开关 | Context / Zustand + 持久化 | 活（持久化时）；换页签通常共享（`localStorage` 或 BroadcastChannel） |

判据一句话：**分别问"刷新后还要吗 / 切会话后还要吗 / 关页签后还要吗 / 另一个页签要不要同步"**——四个答案的组合就是作用域。最容易放错的是"会话级"：有人把它塞进应用全局（切会话后旧会话的草稿/滚动位置串台），有人把它塞进本地（切回来一切归零）。会话级状态的正解通常是**以 `sessionId` 为键的映射**，而不是一个全局单值：

```tsx
const drafts = useChatStore(s => s.draftsBySession);   // Record<sessionId, string>
const setDraft = useChatStore(s => s.setDraft);
<textarea value={drafts[sessionId] ?? ''} onChange={e => setDraft(sessionId, e.target.value)} />
```


## 2. 本地状态：useState 与 useReducer

### 2.1 useState 的适用边界

```tsx
const [input, setInput] = useState('');
const [isDrawerOpen, setIsDrawerOpen] = useState(false);
```

单个独立值、更新逻辑简单——useState 完美。它的边界：**多个状态互相依赖、更新逻辑有分支**时，多个 useState 会出现"状态组合非法"的中间态。

### 2.2 useReducer：状态转换机

当一个状态集合有明确的"事件 → 转换"语义时，useReducer 是正解——它把状态更新从"散落的 setXxx"收敛为**一个纯函数转换器**：

```tsx
// Agent 前端的"连接状态机"：状态与事件都有穷尽定义
interface StreamState {
  phase: 'idle' | 'connecting' | 'streaming' | 'awaiting_tool' | 'done' | 'error';
  bufferedText: string;
  activeToolCallId: string | null;
  error: string | null;
}

type StreamAction =
  | { type: 'CONNECT' }
  | { type: 'FIRST_TOKEN' }
  | { type: 'TOKEN'; content: string }
  | { type: 'TOOL_START'; toolCallId: string }
  | { type: 'TOOL_END' }
  | { type: 'FINISH' }
  | { type: 'FAIL'; message: string }
  | { type: 'RESET' };

function streamReducer(state: StreamState, action: StreamAction): StreamState {
  switch (action.type) {
    case 'CONNECT':
      return { ...state, phase: 'connecting', error: null };
    case 'FIRST_TOKEN':
      return { ...state, phase: 'streaming' };
    case 'TOKEN':
      return { ...state, bufferedText: state.bufferedText + action.content };
    case 'TOOL_START':
      return { ...state, phase: 'awaiting_tool', activeToolCallId: action.toolCallId };
    case 'TOOL_END':
      return { ...state, phase: 'streaming', activeToolCallId: null };
    case 'FINISH':
      return { ...state, phase: 'done' };
    case 'FAIL':
      return { ...state, phase: 'error', error: action.message };
    case 'RESET':
      return initialStreamState;
  }
}
```

注意这个模式与后端的状态机设计**完全同构**——[教程 05-SpringAI核心机制/04-Agent状态管理 §状态机]、[教程 11-企业级架构主干/09-Human-in-the-Loop与审批流 §审批状态机] 中的 Mermaid 状态图，可以直接映射为前端 reducer。前后端用同一张状态图对齐，是事件协议设计（[教程 10-React前端与AgenticUI/03-Agentic-UI设计 §2]）的沟通基础。

**判断标准**：状态转换图能画出来 → useReducer；只是几个独立开关 → useState。

**规格参考：useReducer**（来源：[react.dev/reference/react/useReducer](https://react.dev/reference/react/useReducer)）

```tsx
const [state, dispatch] = useReducer(reducer, initialArg, init?)
```

这张表回答：`useReducer` 三个参数怎么传、`dispatch` 有什么性质、reducer 要遵守什么纪律？

| 项 | 形态 | 说明 |
|---|---|---|
| `reducer` | `(state, action) => newState` | 纯函数：只依赖入参算出新状态，**禁止副作用**（发请求/写外部变量）——StrictMode 开发模式会双调用 reducer，不纯的写法当场暴露 |
| `initialArg` | 任意值 | 初始状态 |
| `init`（可选） | `(initialArg) => initialState` | 惰性初始化函数，仅首次渲染调用一次 |
| 返回值 `dispatch` | `(action) => void` | **引用跨渲染稳定**（可放心进依赖数组、传给 memo 子组件而不破坏缓存）；触发组件重渲染 |
| 异常 / 边界 | — | 必须不可变更新（返回新对象，不原地改）；上文 `StreamAction` 可辨识联合让漏写 case 编译报错 |

**基础案例**（最小形态，先跑通直觉）：

```tsx
function Counter() {
  // reducer 内联成一个两分支纯函数;初始值 0;dispatch 发 { type: 'inc' }
  const [count, dispatch] = useReducer(
    (n: number, action: { type: 'inc' | 'dec' }) => (action.type === 'inc' ? n + 1 : n - 1),
    0
  );
  return <button onClick={() => dispatch({ type: 'inc' })}>{count}</button>;
}
```

对照上文 `streamReducer`：把 action 联合换成 Agent 事件、`number` 换成 `StreamState`，就是经典形态——reducer 的骨架从没有变过。


## 3. 客户端全局状态：Context 与 Zustand

### 3.1 Context：依赖注入，不是状态库

```tsx
interface SessionContextValue {
  sessionId: string;
  switchSession: (id: string) => void;
}

const SessionContext = createContext<SessionContextValue | null>(null);

export function SessionProvider({ children }: { children: React.ReactNode }) {
  const [sessionId, setSessionId] = useState(createSessionId());
  const value = useMemo(
    () => ({ sessionId, switchSession: setSessionId }),
    [sessionId]
  );
  return <SessionContext.Provider value={value}>{children}</SessionContext.Provider>;
}

// 消费端
function SessionTitle() {
  const ctx = useContext(SessionContext);
  if (!ctx) throw new Error('SessionProvider 缺失');
  return <h1>会话 {ctx.sessionId}</h1>;
}
```

**Context 的真相**：它是"避免 props 钻取的依赖注入机制"，类似 Spring 的 ApplicationContext（[教程 10-React前端与AgenticUI/00-React入门与现代前端工程 §1.1]）。但 **Context 的 value 变化会让所有消费组件重渲染**——即使它们只用 value 里的一部分。所以：

- ✅ 适合：低频变化的值（当前会话 ID、主题、登录用户、租户标识）
- ❌ 不适合：高频值（token 流——每 token 一次 context 更新 = 全应用重渲染）

**性能铁律**：流式状态永远不要进 Context。Context 只装"变更频率以秒/分钟计"的配置型状态。

**规格参考：createContext / useContext**（来源：[react.dev/reference/react/createContext](https://react.dev/reference/react/createContext)、[react.dev/reference/react/useContext](https://react.dev/reference/react/useContext)）

这张表回答：创建与消费 Context 的签名、`defaultValue` 的语义陷阱、以及 React 19 的形态变化？

| API | 签名 | 返回值 / 行为 |
|---|---|---|
| `createContext` | `createContext<T>(defaultValue)` | 返回 Context 对象；`defaultValue` 只在组件**上方没有任何 Provider** 时生效——上文用 `null` 做默认值 + 消费端判空抛错，正是把"忘了包 Provider"从静默降级变成显式错误 |
| `<Ctx.Provider value={...}>` | value 换新对象即广播 | 所有消费该 Context 的组件**全部重渲染**（"连坐渲染"的机制根源，也是上文用 `useMemo` 包 value 的原因） |
| `useContext` | `useContext(Ctx)` | 返回**最近的**上层 Provider 的 `value`；无 Provider 则返回 defaultValue |
| React 19 边界 | — | `<Ctx value={...}>` 可直接作为 Provider 渲染，不再必须写 `.Provider`（本文示例保留经典形态，两者等价） |

### 3.2 Zustand：轻量全局 store

当全局状态开始有复杂交互（多处读写、派生计算、中间件需求），Context + useMemo 的组合会变得繁琐。Zustand 是 2026 年 React 生态最主流的轻量状态库（约 1KB，无 Provider 包裹）：

```tsx
import { create } from 'zustand';

interface ChatStore {
  sessions: SessionMeta[];
  activeSessionId: string | null;
  createSession: () => void;
  setActiveSession: (id: string) => void;
  removeSession: (id: string) => void;
}

export const useChatStore = create<ChatStore>((set, get) => ({
  sessions: [],
  activeSessionId: null,

  createSession: () => {
    const session: SessionMeta = { id: crypto.randomUUID(), createdAt: Date.now(), title: '新会话' };
    set({ sessions: [...get().sessions, session], activeSessionId: session.id });
  },

  setActiveSession: id => set({ activeSessionId: id }),

  removeSession: id =>
    set({
      sessions: get().sessions.filter(s => s.id !== id),
      activeSessionId: get().activeSessionId === id ? null : get().activeSessionId,
    }),
}));

// 组件里按需订阅——selector 保证只有用到该字段的组件才重渲染
function SessionCount() {
  const count = useChatStore(s => s.sessions.length);  // 只订阅 length
  return <Badge>{count}</Badge>;
}
```

Zustand 的 **selector 订阅**解决了 Context 的"连坐渲染"问题：每个组件精确订阅自己需要的切片。这与后端"订阅分离"的响应式思想一致（[教程 03-WebFlux与响应式编程/01-Reactor核心 §6]——Cold publisher 各自独立订阅流，互不影响）。

**规格参考：zustand `create`**（第三方库，来源：[zustand 官方文档](https://docs.pmnd.rs/zustand/getting-started/introduction)）

这张表回答：`create` 的签名、`set`/`get` 的更新语义、以及 v5 下的 TS 形态注意？

| 项 | 形态 | 说明 |
|---|---|---|
| `create` | `create<T>()((set, get) => initialState)` | v5 + TypeScript 的标准形态是**柯里化双括号**（类型推断需要）；上文示例为直调形态，字段语义相同 |
| `set` | `set(partial)` / `set((state) => partial)` | **浅合并**进 store——只写列出的字段，其余保留（不是整体替换，这点与 reducer 的"返回完整新状态"不同） |
| `get` | `get()` | 读取当前完整 store——action 内基于旧值计算时用（上文 `removeSession` 的写法） |
| selector 订阅 | `useChatStore(s => s.sessions.length)` | 组件只在该切片 `Object.is` 判定变化时重渲染——与 Context 的"value 一变全广播"的本质区别 |

### 3.3 Context vs Zustand 选型决策

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TD
    A["需要全局共享的状态"] --> B{"更新频率高吗？<br/>(秒级以下)"}
    B -- 是 --> C["重新审视：它真的需要全局吗？<br/>考虑状态下沉到小组件"]
    B -- 否 --> D{"状态间交互复杂吗？<br/>(多处读写/派生/中间件)"}
    D -- 简单，只是注入 --> E["Context + useMemo"]
    D -- 复杂 --> F["Zustand + selector 订阅"]

    style C fill:#ffebee
    style E fill:#e8f5e9
    style F fill:#e3f2fd
```

**本体系的推荐**：Agent 控制台用 Zustand 管理会话列表/布局等客户端全局状态；Context 只用于主题与依赖注入；服务端数据全部交给 TanStack Query（§4）。

### 3.4 选型演进史：每一步都在解上一步的痛

上面三个工具不是并列的菜单，而是一条被真实痛点倒逼出来的演进链——理解每一环"解了什么痛、留下什么新代价"，比背结论更能帮你判断自己现在卡在哪一层：

| 演进阶段 | 它解的痛 | 留下的新代价 |
|---------|---------|-------------|
| prop drilling（props 逐层透传） | —— 起点 | 数据穿过 5 层不消费它的中间组件，中间层全变"搬运工"，重构动一处牵全身 |
| Context（React 16.3+ 官方给出 `createContext`） | 数据"空投"到树上任意深处，中间层零感知 | **Provider 的 value 一变，所有消费组件全部重渲染**——按 React 官方文档：[Passing Data Deeply with Context](https://react.dev/learn/passing-data-deeply-with-context)，"下一轮渲染传了不同的 value，React 会更新下方所有读它的组件"。低频值没问题，高频值是灾难（§3.1 性能铁律） |
| 轻量外部库（Zustand 为代表，§3.2；Redux Toolkit、Jotai 等同属"库管客户端状态"这一代） | Context 的连坐渲染 + 多处读写的编排繁琐——store 搬出组件树，selector 按切片精确订阅 | 只管**客户端状态**：服务端数据的手工同步问题（loading/重试/失效/竞态）原封不动 |
| 服务端状态库（TanStack Query，§4） | 把服务端数据的缓存、失效、重验证、乐观更新做成开箱即用 | 引入缓存心智成本：queryKey 设计、staleTime、失效粒度（§4.2） |

演进方向一句话：**订阅粒度越来越细，客户端与服务的职责越分越清**。注意每一代都没有"取代"上一代——Context 今天仍是依赖注入的正解（主题、租户标识），Zustand 管客户端全局，Query 管服务端缓存；它们在 §5 三层架构里各就各位，而不是互相替换。

把 §1.1 三层判据落到 Agent 控制台的具体状态上，得到这张决策表（新状态先查它，再动手）：

| 控制台里的状态 | 归属层 | 首选工具 | 判据回看 |
|---------------|--------|---------|---------|
| 输入框草稿、审批备注框 | ① 本地 | `useState` | 真相只在当前组件，随组件生灭 |
| 抽屉/弹窗展开态 | ① 本地 | `useState` | 单组件交互瞬时值 |
| 连接状态机（idle/connecting/streaming…） | ① 本地 | `useReducer`（§2.2） | 转换有穷尽语义，但只服务本会话面板 |
| 当前会话 ID | ② 共享 | Zustand | 前端生成的数据，多处读写、还要触发查询 |
| 主题/语言/租户标识 | ② 共享 | Context | 低频（分钟级以上），注入面广 |
| 会话列表、历史消息、配额 | ③ 服务端 | TanStack Query | 数据库的投影，需要缓存与失效语义 |
| token 流、工具执行中间态 | ① 本地（高频下沉） | 自定义 Hook + ref 缓冲（§4.3、[教程 10-React前端与AgenticUI/02-React与SSE流式UI §4]） | 高频值进共享层 = 连坐渲染 |

一问自查：演进链四步各自"解的痛"是什么？如果团队把"当前会话 ID"放进了 TanStack Query 的缓存（而不是 Zustand），会踩哪个语义坑？（提示：会话 ID 是前端生成还是服务端数据？）


## 4. 服务端状态：TanStack Query

### 4.1 为什么客户端状态库管不好服务端数据

会话列表、历史消息、用户配额——这些数据本质是"服务端数据在客户端的缓存"。用 Zustand/Redux 管理它们意味着你要手写：加载态、错误态、重试、缓存失效、窗口聚焦重新验证、乐观更新……TanStack Query 把这些做成开箱即用：

```tsx
import { useQuery, useMutation, useQueryClient } from '@tanstack/react-query';

// 查询：自动管理 loading/error/refetch/缓存
function SessionList() {
  const { data: sessions, isPending, error } = useQuery({
    queryKey: ['sessions', tenantId],
    queryFn: () => api.listSessions(tenantId),
    staleTime: 30_000,  // 30 秒内视为新鲜，不重复请求
  });

  if (isPending) return <Spinner />;
  if (error) return <ErrorBox error={error} />;
  return sessions.map(s => <SessionItem key={s.id} session={s} />);
}

// 变更 + 缓存失效
function DeleteSessionButton({ sessionId }: { sessionId: string }) {
  const queryClient = useQueryClient();
  const mutation = useMutation({
    mutationFn: (id: string) => api.deleteSession(id),
    onSuccess: () => {
      // 删除成功后让会话列表缓存失效，自动重新拉取
      queryClient.invalidateQueries({ queryKey: ['sessions'] });
    },
  });
  return <button onClick={() => mutation.mutate(sessionId)}>删除</button>;
}
```

**规格参考：useQuery / useMutation / useQueryClient**（TanStack Query v5，来源：[官方 useQuery 参考](https://tanstack.com/query/latest/docs/framework/react/reference/useQuery)）

这张表回答：三个核心 API 的签名、返回值字段与 v5 的关键约定？

| API | 签名（关键参数） | 返回值 / 行为 |
|---|---|---|
| `useQuery` | `{ queryKey, queryFn, staleTime? }` | 返回 `{ data, isPending, error, refetch, ... }`；`isPending` 是 v5 对旧 `isLoading` 的正名（首次无缓存的加载中）；`queryKey` 变化 = 换一条缓存条目，自动重新拉取 |
| `staleTime` | 毫秒数，默认 `0` | 数据被视为"新鲜"、不触发重新请求的时长；默认 0 = 挂载/聚焦即视为陈旧并重拉 |
| `useMutation` | `{ mutationFn, onSuccess? }` | 返回 `{ mutate, isPending }`；**不进缓存**——写操作没有 queryKey，成功后的缓存对齐靠 `onSuccess` 里手动失效 |
| `useQueryClient` | `useQueryClient()` | 返回全局 QueryClient；`invalidateQueries({ queryKey })` 按 key 前缀失效并自动重拉所有匹配查询 |

### 4.2 queryKey：缓存的维度设计

`queryKey` 是分层的缓存键，设计它就是在设计前端的"数据寻址方案"：

```tsx
queryKey: ['sessions', tenantId]              // 租户维度的会话列表
queryKey: ['session-messages', sessionId]     // 某会话的历史消息
queryKey: ['quota', tenantId, userId]         // 用户配额
```

层级化的 key 让失效粒度可控：`invalidateQueries({ queryKey: ['sessions'] })` 会失效所有租户的会话列表——与后端缓存键的分层设计（[教程 15-架构师进阶/01-语义缓存实现 §缓存键设计]）是同一种架构思维。

### 4.3 分界线：什么不进 TanStack Query

**流式数据不用 TanStack Query**。token 流是"持续推送"而非"请求-响应"，Query 的模型不匹配。流式状态的归宿是"下沉的自定义 Hook + ref 缓冲"（[教程 10-React前端与AgenticUI/02-React与SSE流式UI §4]）。这正呼应了开头的分类学：四类状态各归其位。


## 5. Agent 前端三层状态模型（综合架构）

把前三节整合成一张架构图——这是项目 04（React Agent 控制台）将采用的状态架构：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    subgraph Global["① 全局层（Zustand + Context）"]
        STORE["useChatStore<br/>会话列表 / 活跃会话 / 布局"]
        CTX["Context<br/>主题 / 租户标识 / 依赖注入"]
    end

    subgraph Server["② 服务端状态层（TanStack Query）"]
        Q1["queryKey: sessions"]
        Q2["queryKey: session-messages"]
        Q3["queryKey: quota"]
    end

    subgraph Local["③ 本地/流式层（组件内）"]
        R1["useReducer<br/>连接状态机"]
        R2["useChatStream<br/>token 缓冲"]
        R3["useState<br/>输入框/开关"]
    end

    subgraph Network["后端 WebFlux"]
        API["REST API"]
        SSE["SSE 事件流"]
    end

    STORE -. "切换会话" .-> Q2
    Q1 --> STORE
    API --> Q1 & Q2 & Q3
    SSE --> R1 & R2
    R2 -- "done 事件" --> Q2

    style Global fill:#fff9c4
    style Server fill:#e3f2fd
    style Local fill:#e8f5e9
    style Network fill:#f5f5f5
```

关键数据流：
1. 用户切换会话 → Zustand 更新 `activeSessionId` → 触发 TanStack Query 拉取该会话历史
2. 发送消息 → 本地 `useChatStream` 建立 SSE → token 进入 reducer 状态机渲染
3. 收到 `done` 事件 → `invalidateQueries(['session-messages'])` → 历史列表与服务端对齐
4. 租户标识（低频）放 Context，注入所有 API 调用与 SSE 连接参数

这一分层与后端的三层记忆架构（[教程 15-架构师进阶/13-高级记忆架构 §三层记忆]）形成有趣的镜像：前端也是"短期（流式缓冲）→ 中期（会话状态）→ 长期（服务端数据缓存）"，只是生命周期尺度不同。架构师的跨端抽象能力正体现在这种模式识别上。

### 5.1 工程落地：流事件写入 state 的两条纪律与一张性能核对表

三层模型落地的第一个真实战场是 SSE 流（[教程 10-React前端与AgenticUI/02-React与SSE流式UI]）。流连接的 `onmessage` 回调是一个**活得比任何一次渲染都久**的闭包——它不在任何组件的渲染期间执行，读不到"最新渲染"的 state。所以流事件写入 state 有两条铁纪律：

1. **回调里只写函数式更新**：`setMessages(prev => [...prev, event])`，而不是 `setMessages([...messages, event])`。后者闭包捕获的是建立连接那次渲染的 `messages`——流到第 100 个事件时，你还在往"第 0 版数组"的复制品里追加（这正是 [教程 10-React前端与AgenticUI/00-React入门与现代前端工程 §3.6] 坑一的 SSE 版）。函数式更新把"算新值"推迟到 React 排队时执行，`prev` 永远是最新值。
2. **函数式更新内部必须不可变**：`prev => { prev.push(event); return prev; }` 是错的——push 原地改、引用没变，React 判定无变化直接跳过渲染（同篇坑二）。正确姿势 `[...prev, event]`。注意两条纪律**正交**：函数式更新解决"读到最新旧值"，不可变更新解决"让 React 察觉变了"，缺一不可。

划清分工：本节管"每次 setState 都写对"；**少 setState**（50ms 批量缓冲、rAF 刷新）是渲染频率治理，见 [教程 10-React前端与AgenticUI/02-React与SSE流式UI §4]。

**重渲染性能维度表**——不背数字，给测量方法（以下全部来自 React DevTools 浏览器扩展，免费）：

| 维度 | 想知道什么 | 怎么测 | 看什么 |
|------|-----------|--------|--------|
| 重渲染范围 | 一次 setState 后哪些组件跟着渲染了 | React DevTools → Components 面板 → 齿轮勾选 "Highlight updates when components render"，再操作页面 | 高亮范围是否与预期一致：会话侧边栏跟着流式区一起闪 = 状态该下沉（00 篇 §5.3） |
| 重渲染次数与耗时 | 每个组件渲染了几次、各花多少毫秒 | Profiler 面板录制一段流式会话 → 火焰图按提交耗时排序 | 次数异常多（如历史消息列表每 token 渲染一次）→ memo / selector 缺位 |
| 渲染原因 | 组件**为什么**渲染（props 变了？自身 state？Context？） | Profiler 齿轮勾选 "Record why each component rendered while profiling"，火焰图点选组件看原因 | 函数 props 新引用导致的 memo 失效在这里现形 |
| 生产环境真实耗时 | 开发模式数字不算数（StrictMode 会双渲染，耗时虚高） | `npm run build` 后起 dist 产物再录 Profiler | 优化决策只认生产构建的数字 |

判据一句话：**先用 Highlight updates 定性（范围对不对），再用 Profiler 定量（次数与毫秒）**——顺序反了会被海量数据淹没。

### 5.2 架构深水：一条流事件到达后，它的三种归宿

Agentic 控制台里事件源源不断（完整事件协议见 [教程 10-React前端与AgenticUI/04-流式工具调用与事件协议 §2.1]）。架构师要给**每一类事件**预先裁定归宿，判据只有一问：**这条信息要不要被渲染、要"活"多久？**

| 归宿 | 判据 | 典型事件 | 为什么 |
|------|------|---------|--------|
| 进 state（触发渲染） | UI 要**持续展示**它，直到被后续事件替换 | token 增量、工具执行状态流转、审批请求到达（[教程 10-React前端与AgenticUI/03-Agentic-UI设计 §3.3]） | 界面上一直要显示，且要参与 DOM diff |
| 一次性通知（toast），不进 state | 只需"闪一下"，无需留存、无需参与任何渲染 | "已开始重连""配额不足""单条事件解析失败已跳过" | 进 state 就得管清理时机；toast 管理器自带消失语义——为 3 秒即逝的信息设计持久存储，是 §1.1 三层纪律的反面教材 |
| 进 ref（不触发渲染） | 渲染时**用不到**它，但回调逻辑要用 | 事件序号 / Last-Event-ID、去重用的已见 ID 集合、性能埋点缓冲、AbortController | 改 ref 不触发渲染（[教程 10-React前端与AgenticUI/00-React入门与现代前端工程 §3.3]）——高频写 ref 是零渲染成本的"旁路账本" |

误判的代价是双向的：该进 ref 的进了 state（如每条事件都 set 一个自增序号进 store）→ 白白多出一倍渲染；该进 state 的进了 ref（如工具执行结果）→ 数据变了 UI 不知道，出现"工具明明跑完了、卡片还在转圈"的灵异现场。

三个归宿不是并列菜单，而是**按信息生命周期分层**：toast 活 3 秒，state 活到被下一条流事件替换，ref 活到连接关闭。本节是前锚——[教程 10-React前端与AgenticUI/03-Agentic-UI设计] 的组件设计（思考块折叠、工具卡片生命周期）与 [教程 10-React前端与AgenticUI/04-流式工具调用与事件协议] 的协议落地，都要用到"每个事件映射到哪个归宿"这张裁定表；协议设计者若不提前裁定，前端就只剩"全进 state"一条路，那正是 §6 反模式表前两行的起点。

一问自查：协议里的 `ping` 保活帧、`token` 增量、`reconnect_scheduled` 通知，各该进哪种归宿？（提示：ping 什么都不用进；reconnect 要让用户看见但要自动消失。）

### 5.3 增量合并：流事件是"差量"，不是"快照"

§5.1 管"每次写对"，§5.2 管"写到哪"，本节管**多条事件怎么合并成一份状态**。SSE 事件大多是差量（token 增量、工具状态流转），不是完整快照；合并策略按事件类型分四档：

| 事件类型 | 合并语义 | 实现要点 | 典型翻车 |
|---|---|---|---|
| `token` 增量 | 追加到当前消息的文本尾部 | 先进 ref 缓冲、按帧合并成一次 `text + chunk`（[教程 10-React前端与AgenticUI/02-React与SSE流式UI §4]） | 每 token 复制整个消息数组/整个字符串；1000 token = 1000 次 O(n) 拷贝 |
| `tool_call` / `tool_result` | 按 `toolCallId` **upsert**（有则更新，无则插入） | 用 `Record<toolCallId, ToolCall>`（对象/Map）而不是每次 `array.map` 全扫 | 数组里 linear search；工具多时每个 token 事件都扫一遍 |
| `status` / `usage` / `done` | 整体替换（latest wins） | 直接覆盖字段；不必保留历史 | 把每次状态推送都 append 成数组，UI 读到的是旧状态 |

**归一化（normalization）是流式状态的默认形状**：消息按 `id` 存 map、顺序单独存 id 数组；工具调用按 `toolCallId` 存 map。这样"更新第 37 条消息的某个字段"只需 O(1) 定位；索引对象仍需浅拷贝（O(n)，但只复制引用），**不再重建每条消息对象**——这是 memo 能跳过历史消息的前提：

```tsx
interface ChatState {
  messagesById: Record<string, Message>;
  messageOrder: string[];           // 只存 id，顺序与内容解耦
  toolCallsById: Record<string, ToolCall>;
}

case 'TOKEN':   // 只替换目标消息对象，其余消息引用不变 → memo 的历史消息不受牵连
  return {
    ...state,
    messagesById: { ...state.messagesById,
      [action.messageId]: { ...state.messagesById[action.messageId],
        content: state.messagesById[action.messageId].content + action.content } },
  };
```

注意这仍然是一次浅拷贝（`messagesById` 是新对象），但**未变化的消息对象引用保持不变**——配合 `MessageBubble = memo(...)`，只有正在流式的那条消息重渲染。若历史消息也全部是新对象，memo 会集体失效，这正是"归一化 + 稳定引用"要一起做的原因。

最后一个坑：**流结束后用服务端快照对齐时，别把更新的本地状态覆盖回去**。`done` 事件之后拉一次完整消息做校准是常见做法，但要比较版本/事件 id，只接受比本地新的快照；否则"用户已经看到的新 token"会被旧快照回滚。

### 5.4 不可变更新与 memo 的取舍账

不可变更新是正确性要求（§5.1 纪律二），memo 是性能优化——两者不是同一件事，也不能互相替代。memo 的代价是**每次渲染都要做一次 props 浅比较**，并缓存上一棵子树；如果组件本身 render 很便宜、或者 props 每次都在变，memo 反而增加开销。判断顺序：**先测量**（用 §5.1 的 DevTools 表确认"高频重渲染且单次 render 贵"，没数据就是猜）→ **再看 props 稳定性**（父级每次传新对象/新函数，先 `useMemo`/`useCallback` 稳定引用，否则 memo 永远比较失败）→ **最后看收益**（memo 适合"重组件 + props 多数不变"，不适合轻组件）。

| 场景 | 推荐 | 理由 |
|---|---|---|
| 历史消息列表（几百条，内容不变） | 归一化 + `memo(MessageBubble)` | 流式时只有当前消息变，历史全部跳过 |
| 传给 memo 子组件的回调 | `useCallback`（依赖写对） | 函数每次新建会让 memo 失效 |

### 5.5 状态与 URL 的同步：把"可分享的真相"放进地址栏

URL 不只是导航——它是一个**天然可持久化、可分享、可回退的状态源**。浏览器刷新、复制链接、前进/后退，都是在读写 URL。Agent 控制台里最该进 URL 的是"当前会话"和"视图筛选"：

| 状态 | 进 URL？ | 理由 |
|---|---|---|
| 当前会话 ID（`/chat/:sessionId`） | 是 | 刷新恢复、链接分享、后退回上一个会话 |
| 历史搜索词、筛选条件（`?q=...&tool=...`） | 是 | 可分享"我看到的这一屏"；后退可撤销筛选 |
| 输入框草稿、hover、token 缓冲、弹窗展开 | 否 | 高频/瞬态/含隐私；进 URL 会污染历史、触发多余导航 |

实现纪律（路由以 react-router 8.x 为例，官方：[useSearchParams](https://reactrouter.com/api/hooks/useSearchParams)、[useNavigate](https://reactrouter.com/api/hooks/useNavigate)）：

- **单一真相**：能从 URL 读出来的，就不要再在 Zustand 里存一份可写的副本——两份状态必然要同步，同步就有循环和时序 bug。需要给无路由环境复用时，把 URL 当唯一入口，store 只做派生缓存。
- **高频写用 `replace`**：筛选词每敲一个字都 `push` 一条历史，用户按一次后退要按十次——用 `navigate(next, { replace: true })` 替换当前历史项。
- **敏感信息不进 URL**：Token、完整 prompt、租户密钥会进浏览器历史、日志与 Referer；URL 只放不敏感的标识符。


## 6. 常见误区与反模式

| 反模式 | 症状 | 纠正 |
|--------|------|------|
| 全局大 store | 所有状态塞一个 Zustand/Redux，改 token 全站重渲染 | 四分类；高频状态隔离 |
| Context 装高频值 | 每次流式更新全应用渲染 | 流式状态进组件本地 + selector |
| 手写服务端状态 | 自己管理 loading/error/重试/缓存 | TanStack Query |
| 状态过度上提 | 输入框内容放全局 | 就近原则：状态放使用的最小公共父组件 |
| 派生状态冗余存储 | 把"消息数 = messages.length"也存进 state | 派生值用 useMemo 计算或直接计算 |
| reducer 里做副作用 | reducer 中发起网络请求 | reducer 必须纯函数；副作用放事件处理器或 effect |
| 乐观更新不回滚 | 失败后 UI 与服务端永久不一致 | useOptimistic / onMutate 快照回滚 |
| queryKey 设计扁平 | 无法按维度失效 | 层级化 key 对齐数据实体维度 |


## 7. 适用场景与不适用场景

### 适用场景

- 多会话、多页签、流式 + 混合数据源的 Agent 控制台（三层模型直接适用）
- 需要精确控制重渲染范围的高频更新界面（selector 订阅）
- 前后端契约复杂、需要缓存/失效语义的服务端数据（TanStack Query）
- 状态转换有明确生命周期（连接、审批、任务）的前端状态机（useReducer + 与后端状态图对齐）

### 不适用场景

- 简单页面（一两个输入框）引入 Zustand/Query——过度工程，useState 足够
- 需要跨标签页实时同步的全局状态—— Zustand 原生单页签，需配合 storage 持久化或 BroadcastChannel（多页签同步见 [教程 11-企业级架构主干/05-多页面流式响应与会话管理] 后端方案）
- 离线优先应用——需要更重的本地数据库方案，Query 只是缓存层
- 极致简单的 SSR 场景——服务端状态的获取与注水需另行设计（本体系 SPA 架构不涉及）


## 8. 总结

| 概念 | 一句话 |
|------|--------|
| 状态四分类 | 本地 UI / 客户端全局 / 服务端 / 高频流式——先分类再选型 |
| useReducer | 状态转换机，与后端状态图同构 |
| Context | 依赖注入机制，只装低频值，防"连坐渲染" |
| Zustand + selector | 轻量全局 store，精确订阅切片 |
| TanStack Query | 服务端状态专用：缓存、失效、重验证、乐观更新 |
| queryKey 分层 | 前端的数据寻址方案，对齐后端缓存键思维 |
| 增量合并 | 流事件按类型合并：token 追加、工具按 id upsert、状态 latest-wins；归一化 + 稳定引用让 memo 生效 |
| URL 同步 | 可分享/可回退的真相进 URL；高频写用 `replace`，敏感信息不进 URL |
| 三层状态模型 | 全局层 / 服务端层 / 本地流式层——Agent 控制台的标准架构 |

## 9. 合上书自测

先别翻回去——下面 6 问凭记忆作答，再对照前文核查：

1. `useReducer` 的 `dispatch` 引用在多次渲染之间稳定吗？这个性质让它能放心用在什么场景？
2. reducer 里能发网络请求吗？React 开发模式为什么要故意双调用 reducer？
3. Context 的 `value` 换新对象时哪些组件会重渲染？为什么说流式 token 进 Context 是架构事故？
4. `staleTime: 30_000` 意味着什么行为？`queryKey` 里放 `tenantId` 是为了解决什么失效粒度问题？
5. 四类状态各归哪里？哪一类明确不该进 TanStack Query、也不该进 Context/Zustand？
6. 会话级状态为什么通常要以 `sessionId` 为键？哪类状态应该进 URL、哪类绝不能进？

**下一篇**：[02-React与SSE流式UI.md](02-React与SSE流式UI.md) — 把状态模型接到真实的 SSE 流上：fetch + ReadableStream、事件解析、断线重连与 token 批量渲染。
