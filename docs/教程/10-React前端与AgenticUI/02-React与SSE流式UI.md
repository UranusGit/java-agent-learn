# React 与 SSE 流式 UI
> **定位**：本文是前后端衔接的实战核心篇——React 前端如何消费 WebFlux 后端的 SSE 流式响应：连接管理、事件解析、断线重连、token 批量渲染、取消与清理。读者画像：已掌握 [教程 10-React前端与AgenticUI/00-React入门与现代前端工程 组件/Hook]、[教程 10-React前端与AgenticUI/01-React状态管理 状态分层] 的开发者。前置阅读：[教程 05-SpringAI核心机制/08-SSE流式通信]（后端视角）、[教程 10-React前端与AgenticUI/01-React状态管理 §5 三层状态模型]。
>
> **与教程 03-WebFlux与响应式编程/00-WebFlux从零入门 的分工**：教程 03-WebFlux与响应式编程/00-WebFlux从零入门 讲后端如何"产出"SSE 流（WebFlux Controller、Flux、心跳、代理配置）；本篇讲前端如何"消费"它。两端在"事件协议"处会合（协议设计深化见 [教程 10-React前端与AgenticUI/03-Agentic-UI设计]、[教程 10-React前端与AgenticUI/04-流式工具调用与事件协议]）。


## 1. 前端消费 SSE 的两条路

### 1.1 EventSource：简单但有硬伤

浏览器原生 `EventSource` API：

```ts
const es = new EventSource('/api/chat/stream?message=你好');
es.onmessage = e => append(JSON.parse(e.data));
es.onerror = () => { /* 浏览器会自动重连 */ };
```

| 能力 | EventSource | fetch + ReadableStream |
|------|-------------|----------------------|
| 自动重连 | ✅（且带 Last-Event-ID） | ❌ 需手写 |
| POST 请求体 | ❌ 只支持 GET，参数只能拼 URL | ✅ |
| 自定义 Header（Authorization） | ❌ | ✅ |
| 主动取消 | ✅ `close()` | ✅ AbortController |
| 读取事件类型/id 字段 | ✅ | 需手动解析 |
| 二进制 | ❌ | ✅ |

Agent 场景的对话请求几乎必然是 POST（携带长 prompt、上下文、会话 ID、租户头），且企业级系统要求 Authorization 头——**所以 Agent 前端的事实标准是 fetch + ReadableStream**。EventSource 仅适合"无需鉴权的简单通知流"。

**规格参考：EventSource**（浏览器接口，来源：[MDN EventSource](https://developer.mozilla.org/en-US/docs/Web/API/EventSource)）

这张表回答：EventSource 的构造参数、readyState 取值、自动重连行为、以及上面对比表里那些"❌"的边界细节？

| 项 | 形态 | 说明 |
|---|---|---|
| 构造 | `new EventSource(url, options?)` | `options` 仅一个成员 `{ withCredentials?: boolean }`——跨域时带 cookie/凭证，服务端须回对应 CORS 凭证头 |
| `readyState` | `0 CONNECTING` / `1 OPEN` / `2 CLOSED` | 连接中 / 已建立 / 已关闭；`onerror` 触发时先看它——仍是 `CONNECTING` 说明浏览器在自动重连，不是致命失败 |
| 事件接收 | `onmessage` / `addEventListener(自定义 type, ...)` | `MessageEvent` 上取 `e.data`（字符串）与 `e.lastEventId`（服务端 `id:` 字段） |
| 自动重连 | 内建 | 断开后按服务端 `retry:` 间隔自动重连，并携带 `Last-Event-ID` 请求头（断点续传的"免费"能力，§3 的 fetch 方案要手写） |
| 硬边界 | — | **只支持 GET**、不能设任何自定义请求头（Authorization 无门）、参数只能拼 URL、不支持二进制；调用 `close()` 后不再重连 |

### 1.2 fetch + ReadableStream：完整骨架

```ts
async function streamChat(
  request: ChatRequest,
  handlers: {
    onEvent: (event: AgentEvent) => void;
    onDone: () => void;
    onError: (error: Error) => void;
  },
  signal: AbortSignal
): Promise<void> {
  const response = await fetch('/api/chat', {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      'Authorization': `Bearer ${getAccessToken()}`,
      'Accept': 'text/event-stream',
    },
    body: JSON.stringify(request),
    signal,
  });

  if (!response.ok || !response.body) {
    throw new Error(`HTTP ${response.status}`);
  }

  const reader = response.body.getReader();
  const decoder = new TextDecoder('utf-8');
  let buffer = '';

  while (true) {
    const { done, value } = await reader.read();
    if (done) break;

    buffer += decoder.decode(value, { stream: true });  // stream:true 处理跨 chunk 的多字节中文
    const events = parseSSE(buffer);
    buffer = events.remainder;                          // 半条事件留到下一个 chunk

    for (const event of events.parsed) {
      handlers.onEvent(event);
    }
  }
  handlers.onDone();
}
```

三个关键细节：

1. **跨 chunk 拆分**：TCP 分块不保证对齐 SSE 事件边界，一个 `"data: {\"type\":\"to"` 可能断在 JSON 中间——必须用 buffer 暂存，凑齐完整事件再解析。
2. **多字节字符**：中文 UTF-8 一个字符 3 字节，chunk 可能截断在字节中间——`TextDecoder` 的 `{ stream: true }` 专门解决这个问题，漏掉会产生乱码。
3. **AbortController**：用户切换会话/关闭页签时调用 `controller.abort()`，同时后端 `Flux.doOnCancel()` 会感知断开（[教程 05-SpringAI核心机制/08-SSE流式通信 §5.5 取消传播]）。

**规格参考：fetch / ReadableStream / TextDecoder**（浏览器接口，来源：[MDN fetch](https://developer.mozilla.org/en-US/docs/Web/API/Window/fetch)、[MDN ReadableStream.getReader](https://developer.mozilla.org/en-US/docs/Web/API/ReadableStream/getReader)、[MDN TextDecoder.decode](https://developer.mozilla.org/en-US/docs/Web/API/TextDecoder/decode)）

这张表回答：骨架代码里三个浏览器对象的签名、返回值与失败形态？

| 对象 | 签名 / 关键成员 | 返回值与行为 |
|---|---|---|
| `fetch` | `fetch(url, init?)`，init 关键字段 `method` / `headers` / `body` / `signal` | `Promise<Response>`；**4xx/5xx 不 reject**——必须自查 `response.ok`（200-299）与 `response.status`（骨架里的 `if (!response.ok)` 正是为此） |
| `Response.body` | `ReadableStream \| null` | 主体字节流；`getReader()` 取 reader，`read()` 返回 `Promise<{ done, value }>`，`value` 是 `Uint8Array` 原始字节（还不是字符串） |
| `TextDecoder` | `new TextDecoder('utf-8')`；`decode(bytes, { stream: true })` | 字节 → 字符串；`stream: true` 表示"后面还有续包"，暂存不完整的跨 chunk 多字节序列；流结束时再调一次无参 `decode()` 做收尾冲洗 |
| 失败形态 | — | 网络失败 / CORS 拦截 → `TypeError`；被 abort → `DOMException` 且 `name === 'AbortError'`（§2 按此分流，规格见下） |

**基础案例**（最小可跑，先看懂 reader 循环的形态）：

```ts
const res = await fetch('/api/heartbeat');
const reader = res.body!.getReader();   // 示意最简;生产代码先判 response.ok 与 body 非空(见 §1.2)
while (true) {
  const { done, value } = await reader.read();
  if (done) break;
  console.log(new TextDecoder().decode(value));
}
```

上文 `streamChat` 是它的经典形态：在骨架之上加鉴权头、abort 信号、跨 chunk 缓冲与 SSE 帧解析。

### 1.3 SSE 帧解析器

```ts
interface ParsedEvents { parsed: AgentEvent[]; remainder: string; }

function parseSSE(buffer: string): ParsedEvents {
  const parsed: AgentEvent[] = [];
  // SSE 协议：事件以空行分隔；每行 field: value 格式
  const frames = buffer.split('\n\n');
  const remainder = frames.pop() ?? '';  // 最后一段可能不完整，留待下个 chunk

  for (const frame of frames) {
    let eventName = 'message';
    let data = '';
    for (const line of frame.split('\n')) {
      if (line.startsWith(':')) continue;            // 注释行：心跳（见教程 03-WebFlux与响应式编程/00-WebFlux从零入门 §10.3）
      if (line.startsWith('event:')) eventName = line.slice(6).trim();
      if (line.startsWith('data:')) data += line.slice(5).trim();
    }
    if (data) {
      try {
        parsed.push({ __type: eventName, ...JSON.parse(data) } as AgentEvent);
      } catch {
        // 心跳/非 JSON 数据忽略——流不能因一帧坏数据整体崩溃
      }
    }
  }
  return { parsed, remainder };
}
```

注释行（`: keep-alive`）就是后端的心跳（[教程 05-SpringAI核心机制/08-SSE流式通信 §10.3 心跳保活]）——前端解析时静默跳过，但它的存在维持了代理不掐断连接。

### 1.4 SSE 帧解析的协议边界：上面的简化解析器会在哪坏

§1.3 的 `parseSSE` 是教学简化版，够跑通"后端自己发的、格式规整的事件"；但 SSE 是有正式规范的（WHATWG HTML Living Standard 的 [Server-sent events](https://html.spec.whatwg.org/multipage/server-sent-events.html) 一节），生产解析器要覆盖下面这些边界，否则会出现在"本地全绿、线上偶发丢帧"的幽灵 bug：

| 规范点 | 简化版的写法 | 会怎么坏 | 正确做法 |
|---|---|---|---|
| 行结束符可以是 `\r\n`、`\r` 或 `\n` | `buffer.split('\n\n')` | 某些代理/服务端发 `\r\n\r\n` 时永远切不出帧，事件全积在 buffer 里 | 解析前统一行尾（注意跨 chunk 的半截 `\r`），或按三种分隔符切 |
| 一个事件可有多行 `data:` | `data += line.slice(5).trim()` | 多行 data 被无分隔地拼在一起，JSON/文本粘连 | 每行 `data:` 的值用 `\n` 连接；只剥冒号后的**一个**前导空格 |
| 字段名后有可选空格 | `line.slice(6).trim()` 去掉所有空白 | 值里有意义的首尾空格被误删（代码/缩进类内容） | 只剥一个前导空格，其余保留 |
| `id:` 字段维护 Last-Event-ID | 完全忽略 | 断线重连拿不到游标，无法续传（§3.2） | 解析 `id:` 并写入 `lastEventIdRef`；空 `id:` 表示重置 |
| `retry:` 字段指定重连间隔 | 忽略 | 自建重连只能用固定退避，失去服务端调控能力 | 解析 `retry:`（毫秒），作为退避下限/上限的输入 |
| 空 `data:` 也构成事件 | `if (data)` 直接跳过 | 服务端用空 data 做"信号"时被吞 | 按"是否收到 `data:` 字段"判断，而不是按字符串非空 |

生产解析器的字段处理骨架（帧切分沿用 §1.3 的 remainder 思路）：

```ts
interface SseFrame { event: string; data: string; id?: string; retry?: number; }

function parseFrame(raw: string): SseFrame | null {
  let event = 'message', data = '', hasData = false, id: string | undefined, retry: number | undefined;
  for (const line of raw.split('\n')) {
    if (line === '' || line.startsWith(':')) continue;       // 空行/注释（心跳）
    const colon = line.indexOf(':');
    const field = colon === -1 ? line : line.slice(0, colon);
    let value = colon === -1 ? '' : line.slice(colon + 1);
    if (value.startsWith(' ')) value = value.slice(1);       // 只剥一个前导空格
    if (field === 'event') event = value;
    else if (field === 'data') { data += (hasData ? '\n' : '') + value; hasData = true; }
    else if (field === 'id') id = value;
    else if (field === 'retry' && /^\d+$/.test(value)) retry = Number(value);
  }
  return hasData ? { event, data, id, retry } : null;
}
```

配套一条：**后端必须回 `Content-Type: text/event-stream` 并禁用缓冲**（`X-Accel-Buffering: no` 或等价配置）——前端解析再正确，代理把整段响应攒起来一次性下发，流式也就名存实亡（后端侧见 [教程 05-SpringAI核心机制/08-SSE流式通信 §10.1]）。


## 2. 封装为自定义 Hook：useChatStream

把 §1 的底层机制封装成 Hook，组件只面对语义化状态（[教程 10-React前端与AgenticUI/00-React入门与现代前端工程 §3.4 自定义 Hook 是前端的领域服务层]）：

```tsx
// hooks/useChatStream.ts
import { useReducer, useRef, useCallback } from 'react';

type StreamPhase = 'idle' | 'connecting' | 'streaming' | 'awaiting_tool' | 'done' | 'error';

interface StreamState {
  phase: StreamPhase;
  text: string;
  toolCalls: ToolCallInfo[];
}

function reducer(state: StreamState, action: StreamAction): StreamState {
  switch (action.type) {
    case 'TOKEN':   return { ...state, phase: 'streaming', text: state.text + action.content };
    case 'TOOL_START': return { ...state, phase: 'awaiting_tool',
                                toolCalls: [...state.toolCalls, { id: action.toolCallId, name: action.name, status: 'running' }] };
    case 'TOOL_END':   return { ...state, phase: 'streaming',
                                toolCalls: state.toolCalls.map(t =>
                                  t.id === action.toolCallId ? { ...t, status: 'done', durationMs: action.durationMs } : t) };
    case 'FINISH':  return { ...state, phase: 'done' };
    case 'FAIL':    return { ...state, phase: 'error' };
    case 'RESET':   return initialState;
  }
}

export function useChatStream(sessionId: string) {
  const [state, dispatch] = useReducer(reducer, initialState);
  const abortRef = useRef<AbortController | null>(null);  // ref：不触发渲染的可变引用

  const send = useCallback(async (message: string) => {
    abortRef.current?.abort();          // 掐掉上一次未完成的流
    const controller = new AbortController();
    abortRef.current = controller;

    dispatch({ type: 'RESET' });
    try {
      await streamChat(
        { sessionId, message },
        {
          onEvent: event => {
            switch (event.__type) {
              case 'token':       dispatch({ type: 'TOKEN', content: event.content }); break;
              case 'tool_call':   dispatch({ type: 'TOOL_START', toolCallId: event.toolCallId, name: event.name }); break;
              case 'tool_result': dispatch({ type: 'TOOL_END', toolCallId: event.toolCallId, durationMs: event.durationMs }); break;
              case 'done':        dispatch({ type: 'FINISH' }); break;
              case 'error':       dispatch({ type: 'FAIL', message: event.message }); break;
            }
          },
          onDone: () => dispatch({ type: 'FINISH' }),
          onError: (e) => {
            if (e.name === 'AbortError') return;  // 主动取消不是错误
            dispatch({ type: 'FAIL', message: e.message });
          },
        },
        controller.signal
      );
    } finally {
      if (abortRef.current === controller) abortRef.current = null;
    }
  }, [sessionId]);

  // 组件卸载时确保连接关闭——避免"离开页面后流还在跑"
  useEffect(() => () => abortRef.current?.abort(), []);

  return { ...state, send, cancel: () => abortRef.current?.abort() };
}
```

要点：
- **AbortController 放 useRef** 而非 state——它变了不需要重渲染（[教程 10-React前端与AgenticUI/00-React入门与现代前端工程 §3.3]）
- **依赖数组只有 sessionId**——send 的重建只随会话切换，输入内容变化不会导致 send 重建（对应 [教程 10-React前端与AgenticUI/00-React入门与现代前端工程 §3.2 的 SSE 依赖坑]）
- **主动取消与失败分流**——AbortError 是正常操作路径，不进错误态
- **取消只停"前端消费"，不等于"服务端已停"**——abort 断开连接后，后端靠取消传播停止上游生成（[教程 05-SpringAI核心机制/08-SSE流式通信 §5.5]），但已经产生的 token 不会回滚；UI 应保留已显示内容并标记"已停止"
- **读循环要收尾**：`read()` 因 abort reject 后，在 `finally` 里 `reader.releaseLock()`；只 abort 不释放 reader，锁会一直挂在 response body 上

**规格参考：AbortController / AbortSignal**（浏览器接口，来源：[MDN AbortController](https://developer.mozilla.org/en-US/docs/Web/API/AbortController)）

这张表回答：取消机制的两个对象各管什么、fetch 侧怎么感知、abort 之后的异常形态？

| 对象 | 签名 / 关键成员 | 说明 |
|---|---|---|
| `AbortController` | `new AbortController()` | 一次取消的**控制端**：`.signal` 是只读信号对象，`.abort(reason?)` 触发取消 |
| `AbortSignal` | `.aborted` / `.onabort` / `.throwIfAborted()` | **观察端**：布尔位 + 事件；fetch 的 init 里传入 signal 后，`abort()` 即令请求中断 |
| fetch 侧感知 | 请求以 `DOMException` reject | `name === 'AbortError'`（若 `abort(reason)` 带了 reason 则直接 reject 该 reason）——按 `e.name` 分流正是上文"主动取消不进错误态"的实现依据 |
| 边界 / 惯用法 | — | signal 不可复用（abort 后永久 aborted）；每次请求配一个新 controller，用 ref 持有（上文 `abortRef` 模式）；一行超时取消可用 `AbortSignal.timeout(ms)` |


## 3. 断线重连与 Last-Event-ID

网络抖动、Nginx 超时（[教程 05-SpringAI核心机制/08-SSE流式通信 §10.1 代理和超时]）、后端滚动发布，都会掐断连接。企业级前端必须有重连策略：

### 3.1 重连状态机

```mermaid
stateDiagram-v2
    [*] --> Connecting: send()
    Connecting --> Streaming: 首个事件到达
    Streaming --> AwaitingTool: tool_call 事件
    AwaitingTool --> Streaming: tool_result 事件
    Streaming --> Done: done 事件
    AwaitingTool --> Done: done 事件
    Streaming --> Reconnecting: 网络错误(可重试)
    AwaitingTool --> Reconnecting: 网络错误(可重试)
    Connecting --> Error: 4xx/不可重试
    Reconnecting --> Streaming: 重连成功 + 恢复
    Reconnecting --> Error: 重试耗尽
    Done --> [*]
    Error --> Connecting: 用户手动重试

    note right of Reconnecting
        指数退避: 1s → 2s → 4s → 8s
        上限 30s，最多 5 次
        每次携带 Last-Event-ID
    end note
```

### 3.2 断点恢复的实现

后端在每条事件上带递增序号 `id:` 字段（[教程 05-SpringAI核心机制/08-SSE流式通信 §2.2 SSE 的数据格式]、[教程 05-SpringAI核心机制/08-SSE流式通信 §7 断点续传]）。前端记录最新 id，重连时带上：

```ts
async function connectWithRecovery(sessionId: string, lastEventId: number) {
  return fetch('/api/chat', {
    // …headers 同 §1.2…
    // 方式一：标准头（需要后端支持）
    headers: { 'Last-Event-ID': String(lastEventId) },
    // 方式二：请求体字段（fetch 方案常用，更直观）
    body: JSON.stringify({ sessionId, message, resumeFromEventId: lastEventId }),
  });
}
```

后端从 Redis/内存缓冲区重放 `lastEventId` 之后的事件（缓冲区设计见 [教程 05-SpringAI核心机制/08-SSE流式通信 §7.2]，多实例下经 Redis Stream 广播见 [教程 11-企业级架构主干/05-多页面流式响应与会话管理 §4.2]）。**前端恢复后要做去重**：丢弃 `event.id <= lastEventId` 的重放事件，从 `lastEventId + 1` 开始应用。

```ts
function handleRecoveredEvent(event: AgentEvent & { id: number }) {
  if (event.id <= lastEventIdRef.current) return;  // 去重
  lastEventIdRef.current = event.id;
  // 补发一个 SSE 事件进 reducer(状态机消费)
  dispatch({ type: 'agent_event', payload: event });
}
```

### 3.3 EventSource 自动重连的语义陷阱

§1.1 对比表把"自动重连（且带 Last-Event-ID）"列为 EventSource 的免费能力——这句对通知流成立，对对话流是陷阱。关键在自动重连的**语义**：浏览器重连时做的事是"把上一次 GET 请求原样再发一遍"（附上 Last-Event-ID 头）。

- 对**幂等 GET 流**（通知推送、行情 feed）：重发 = 重新订阅，服务端从断点续播，无害且自愈——这是 EventSource 的设计初衷。
- 对**带副作用的对话流**（哪怕把消息塞进 URL 参数用 GET 发）：重发 = **重新执行一次生成**——服务端收到的是一条一模一样的"新消息"，从头再生成一遍。用户看到两段重复回答，账单翻倍，而 UI 上 `readyState` 一直是 `CONNECTING`，"看起来一切正常"。

所以 POST 型 SSE 必须**自建重连**（§3.1 的状态机 + §3.4 的续传协议），不只是"EventSource 不支持 POST"的能力问题，更是语义问题——自动重连这个"免费能力"对副作用流本身就是错的：

```ts
const es = new EventSource(`/api/notify/${sessionId}`);
es.onerror = () => {
  // 通知流(幂等 GET):浏览器自动重连 = 重新订阅,放行即可
  if (es.readyState === EventSource.CONNECTING) return;
  // 走到 CLOSED:连浏览器自己都放弃重连了——只有这种情形才需要人工接管
  es.close();
  scheduleNotifyReconnect();   // 自建退避重连
};
// 对照:如果这个流有副作用(URL 里带了消息内容),
// 第一行就该 es.close()——CONNECTING 阶段的"自愈"正在重复执行副作用
```

**判据**：自动重连能不能放行，看"重发上一次请求"是否幂等——幂等（订阅/查询）交给浏览器；非幂等（生成/提交）必须 `close()` 后自己接管。

### 3.4 续传协议的三种结局：先问服务端"还能给什么"

§3.2 的 `resumeFromEventId` 只是续传请求的一半；续传能否成立，取决于服务端的**事件缓冲窗口**——服务端只为每个会话保留最近 N 条（或最近 T 秒）事件的环形缓冲（设计见 [教程 05-SpringAI核心机制/08-SSE流式通信 §7.2]），断线太久、事件太多，`lastEventId` 之前的部分就被挤出窗口了。前端必须把三种结局都当一等公民处理：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    A["重连请求<br/>Last-Event-ID: 47"] --> B{"事件 47 仍在服务端<br/>事件缓冲窗口内?"}
    B -->|"命中"| C["从 48 起重放事件<br/>前端按 §3.2 去重后续播"]
    B -->|"窗口滑走"| D{"会话仍在生成中?"}
    D -->|"仍在生成"| E["服务端合成 resume_rejected<br/>UI 给出 续写 / 重新生成 二选一(§3.5)"]
    D -->|"已终结或过期"| F["终止退避循环(重试无意义)<br/>展示半截答案 + 中断标记"]
```

（`resume_rejected` 为协议语义示意，具体事件名以正本 [教程 10-React前端与AgenticUI/04-流式工具调用与事件协议] 为准。）

| 结局 | 服务端典型表态 | 前端动作 | UI 语义 |
|------|--------------|---------|--------|
| 窗口命中 | 事件流从 `lastEventId + 1` 续起 | 去重后正常续播（§3.2），退避计数清零 | 无缝恢复，用户无感 |
| 窗口滑走 | 合成 `resume_rejected` 事件 / 410 | 二选一：接受**有损接续**（跳到实时尾部、UI 标记缺口），或整段**重新生成** | 半截答案 + "中间缺了一段"的显式标记 |
| 会话已终结 | 404 / 410 Gone | **终止退避循环**——这不是网络问题，§3.1 的 5 次重试对它没有意义 | 明确报错，保留已有内容 |

**判据**：续传是前端与服务端之间的**协议约定**，不是一个 fetch 参数——重连逻辑必须先解析服务端的表态再决定 UI 姿态，禁止假设"任何时刻断开都能无损恢复"。窗口容量与过期时长由服务端定（[教程 05-SpringAI核心机制/08-SSE流式通信 §7.2]），前端只消费语义。

### 3.5 重连后的 UI 状态恢复：半截答案的两种出路

§3.1 状态机里 `Reconnecting --> Streaming` 是连接层的恢复；UI 层还欠一笔账——**屏幕上已经渲染出来的半截答案怎么办**。出路只有两条，选择权在判据：

| 出路 | 做法 | 适用判据 |
|------|------|---------|
| **续写** | 保留已渲染文本，带 `resumeFromEventId` 重连，重放事件接着流入 | 缓冲窗口命中（§3.4）；回答已生成大半——丢弃重来的等待成本高于标记成本；纯文本生成中（续播语义清晰） |
| **重新生成** | 丢弃半截文本，RESET 后原样重发消息 | 窗口滑走/会话丢失；回答很短（重来成本低）；**中断发生在工具调用半途**——部分工具副作用已发生，续写的状态语义不清，重新生成更可控 |

无论选哪条，中断的消息**永远不能假装完整**——`done` 没到过，它就不是完成的消息：

```tsx
// 在 §2 的 Hook 定义上增量扩展(带 ★ 的为新增,其余与 §2 逐字一致)
type StreamPhase = 'idle' | 'connecting' | 'streaming' | 'awaiting_tool' | 'done' | 'error'
                 | 'interrupted';   // ★ 中断挂起态:重连耗尽(或窗口滑走)后停在这里等用户裁决

// reducer 追加:
case 'INTERRUPT': return { ...state, phase: 'interrupted' };
// 续写成功 → 后续 TOKEN 事件把 phase 拉回 'streaming',文本无缝续上
// 用户选重新生成 → dispatch RESET 后重发原消息

// UI:中断标记行 + 两个出路按钮
{phase === 'interrupted' && (
  <div className="interrupt-banner">
    <span>⏸ 生成中断 · 已接收 {text.length} 字,内容不完整</span>
    <button onClick={resume}>继续生成</button>      {/* resumeFromEventId 重连,§3.4 窗口命中路径 */}
    <button onClick={regenerate}>重新生成</button>   {/* RESET + send(原消息),§3.4 窗口滑走路径 */}
  </div>
)}
```

"已接收 N 字，内容不完整"这半句是刻意设计的诚实呈现——与 [教程 22-前沿专题/08-边缘Agent与端云协同部署] 的"显式告知降级"纪律同源：**用户可以容忍降级，不能容忍被骗**。§4.5 把这条纪律扩展到全部错误形态。


## 4. 渲染性能：token 批量缓冲

### 4.1 问题：每 token 一次 setState

LLM 输出约 20-80 token/秒。每个 token 触发一次 dispatch → 一次重渲染 → React diff 整个消息区。长回答（2000 token）= 2000 次渲染，主线程被吃满，滚动和交互开始掉帧。

### 4.2 方案：requestAnimationFrame 批量刷新

把"收 token"与"渲染 token"解耦——token 先积攒在 ref 缓冲区（不触发渲染），每帧只 flush 一次：

```tsx
export function useChatStream(sessionId: string) {
  const [state, dispatch] = useReducer(reducer, initialState);
  const pendingTokensRef = useRef<string[]>([]);   // 缓冲区：不触发渲染
  const rafRef = useRef<number | null>(null);

  const scheduleFlush = useCallback(() => {
    if (rafRef.current !== null) return;           // 已有调度，不重复
    rafRef.current = requestAnimationFrame(() => {
      rafRef.current = null;
      const chunk = pendingTokensRef.current.join('');
      pendingTokensRef.current = [];
      if (chunk) dispatch({ type: 'TOKEN', content: chunk });  // 每帧最多一次渲染
    });
  }, []);

  const handleToken = useCallback((content: string) => {
    pendingTokensRef.current.push(content);
    scheduleFlush();
  }, [scheduleFlush]);

  // 流结束时强制 flush，保证不丢尾部 token
  const flushNow = useCallback(() => {
    if (rafRef.current !== null) cancelAnimationFrame(rafRef.current);
    rafRef.current = null;
    const chunk = pendingTokensRef.current.join('');
    pendingTokensRef.current = [];
    if (chunk) dispatch({ type: 'TOKEN', content: chunk });
  }, []);

  useEffect(() => () => {
    if (rafRef.current !== null) cancelAnimationFrame(rafRef.current);
  }, []);

  /* …send/事件接线：token 事件 → handleToken，done/error → flushNow… */
}
```

效果：渲染频率从"每 token 一次"降到"每帧一次"（60Hz 屏幕上 ≤ 60 次/秒），且视觉上 token 是成组出现的——反而更接近人类打字的自然节奏。这是"流式 UI 的背压"——与后端 Reactor 的 buffer/bample 缓冲操作符（[教程 03-WebFlux与响应式编程/02-背压与流量控制 §缓冲策略]）是同一个问题在两端的解法。

**规格参考：requestAnimationFrame / cancelAnimationFrame**（浏览器接口，来源：[MDN requestAnimationFrame](https://developer.mozilla.org/en-US/docs/Web/API/Window/requestAnimationFrame)）

这张表回答：rAF 的回调时机、返回值、以及页面隐藏时它的行为（§5.3 "hidden 时可停刷新"纪律的机制依据）？

| 项 | 形态 | 说明 |
|---|---|---|
| 签名 | `requestAnimationFrame(callback)` | 返回长整数句柄；`callback(timestamp)` 在浏览器**下次重绘前**执行——天然与渲染节拍对齐，每帧最多跑一次 |
| 取消 | `cancelAnimationFrame(handle)` | 取消尚未执行的回调（上文 `flushNow` 流结束时的强制收尾） |
| 隐藏页签 | 浏览器暂停 rAF | 后台页签不重绘，回调挂起——刷新自动"免费暂停"，但连接不必断（§5.3 的纪律依据） |
| 边界 | — | 回调要循环就必须在其中重新登记下一轮；句柄用 ref 持有才能取消（上文 `rafRef` 模式） |

### 4.2.1 背压的第二层：缓冲上界与丢弃策略

rAF 批量把"渲染频率"压到每帧一次，但没有回答另一个问题：**如果主线程被一次重渲染卡住 2 秒，`pendingTokensRef` 或底层流队列里积了 200 个 token，怎么办？** 缓冲区本身是内存，没有上界；而 `reader.read()` 的消费速度一旦长期落后于服务端生产速度，前端就是在用内存换时间。背压要分两层看：

- **第一层（已做）**：把高频写入合并成低频渲染——rAF 批量。
- **第二层（本节）**：给缓冲设上界，并按事件类型决定"满了丢谁"。**丢弃不是纯工程问题，是产品语义问题**——丢错类型，用户复制到的就是残缺答案。

先按"丢了会不会伤害用户"把事件分三档：

| 事件档 | 典型事件 | 缓冲满了怎么办 | 用户可见后果 |
|---|---|---|---|
| **不可丢** | 正文 `token`、`tool_result`、`done`、`error` | 不丢；改为**强制同步 flush**（把缓冲一次性 dispatch 出去）或暂停 `reader.read()` 让 TCP 窗口反压 | 无（最坏是一次长帧卡顿） |
| **可合并** | 进度百分比、流式光标位置、重复的状态推送 | 只保留最新值（latest-wins），旧值直接覆盖 | 无（用户只关心最新状态） |
| **可丢** | 纯装饰性动画帧、已过期的 toast、非关键埋点 | 直接丢，丢弃计数进 ref | 无；但丢弃要可观测（别静默） |

**上界怎么定**：按"一次 flush 的最大可接受耗时"反推，而不是拍一个条数。举例：目标是单帧 render ≤ 16.7ms（60Hz），若你的 Profiler 实测是每 1KB 文本的 Markdown 渲染约 1ms，那么单次 flush 的正文上限约 16KB；超过就分帧 flush 或先渲染纯文本、空闲时再补格式。阈值写进配置并加指标（`stream_buffer_bytes`、`stream_dropped_events_total`），不要散落在魔法数里。

**能不能靠"不读"给服务端反压？** Web Streams 的 `reader.read()` 不调用，浏览器会逐渐填满 TCP 接收窗口，服务端最终会感到写阻塞——但这条链路的每一跳（代理、SSE 框架）都可能有自己的缓冲，不能假设反压一定传得回去。因此**前端不要把"暂停读取"当唯一手段**：超过上界仍无缓解时，正确动作是 abort 连接、把已收到的内容按"不完整"呈现（§4.5），让用户决定重试还是继续。这和服务端 Reactor 的 `onBackpressureBuffer` 有界缓冲是同一个思路：**缓冲必须有界，溢出必须有明确策略**（[教程 03-WebFlux与响应式编程/02-背压与流量控制 §缓冲策略]）。

多流并行时再加一条：**全页共享一个 rAF 节拍**，而不是每个流各注册一个 rAF。一个回调里遍历所有活跃流的缓冲、按优先级 flush（前台会话每帧、后台会话降频），既省调度开销，也让"哪个会话该先渲染"成为显式策略（多流形态见 §5.4）。

### 4.3 配套：状态下沉 + memo

批量缓冲解决"频率"，还要解决"范围"（[教程 10-React前端与AgenticUI/00-React入门与现代前端工程 §5.3 状态下沉]、[教程 10-React前端与AgenticUI/00-React入门与现代前端工程 §5.2 三层防御]）：

```tsx
// 只有流式输出区订阅高频状态；侧边栏/历史列表不参与 token 渲染
function ChatMain({ sessionId }: { sessionId: string }) {
  return (
    <>
      <SessionSidebar />                     {/* 订阅 Zustand 切片，与流式无关 */}
      <MessageHistory sessionId={sessionId} /> {/* TanStack Query 数据 */}
      <LiveStreamArea sessionId={sessionId} />  {/* 唯一的高频渲染区 */}
    </>
  );
}

const LiveStreamArea = React.memo(function LiveStreamArea({ sessionId }: { sessionId: string }) {
  const { phase, text, toolCalls, cancel } = useChatStream(sessionId);
  return (
    <div>
      {toolCalls.map(t => <ToolCallBadge key={t.id} tool={t} />)}
      <div className="streaming-text">{text}</div>
      {phase === 'streaming' && <StopButton onClick={cancel} />}
    </div>
  );
});
```


### 4.4 流式输出的 UX 细节清单

性能之外，流式输出还有几个直接影响体感的呈现细节，逐条核对：

| 细节 | 做法 | 原因 |
|------|------|------|
| 首 token 延迟 | 连接建立后、首个 token 到达前显示"正在思考..."动画 | 缓解等待焦虑——LLM 首 token 可能耗时数秒，白屏比慢更让人不安 |
| 打字速度 | 跟随 LLM 实际输出速度，不要人为限速 | 保持真实感；§4.2 的 rAF 批量 flush 已让 token 成组出现、接近自然节奏，再人为放慢只会更假 |
| 光标样式 | 流式未结束时在文本尾部渲染闪烁的块状光标 | 标识"还在输入"，流结束后移除 |
| Markdown 实时渲染 | 流式过程中实时渲染已完整的片段 | 用户能边看边理解结构，而不是等全部结束才看到格式 |
| 代码块处理 | 代码块未完整接收前显示"代码生成中..."占位 | 避免半个代码块反复重排的闪烁 |

"停止生成"按钮（`phase === 'streaming'` 时渲染的 `StopButton`，§4.3）同样是 UX 必需项而非装饰——用户发现回答跑偏时可以及时止损，不必等整段生成完。配套细节：取消时 rAF 缓冲区不必 flush（abort 后缓冲内容直接丢弃，§4.2 的 `flushNow` 只在正常 done 路径调用）。

### 4.5 错误与降级的 UI 语义：让用户知道"发生了什么、接下来怎么办"

§3 处理了断线的**恢复机制**；这一节回答它的 UI 半面：不同类的失败，用户应该看到**不同**的东西。流式中途的错误至少分三类，混为一谈是流式 UI 最常见的体验事故：

| 错误类 | 感知途径 | UI 应该呈现 | 为什么不能混 |
|--------|---------|------------|-------------|
| **流中断**（网络抖动/代理掐断，§3） | `reader.read()` reject（TypeError）或心跳停了 | 消息区一条安静的状态条："连接中断，自动重连中(第 2/5 次)…"，输入框保持可用 | 可自愈——别把可恢复的抖动渲染成灾难，也别锁死输入 |
| **服务端停滞**（连接活着但没事件） | 应用层看门狗：N 秒无任何事件（含心跳）即视为停滞 | 同"流中断"：主动 abort 进重连，状态条注明"服务端响应停滞" | TCP 没断 ≠ 服务端活着，纯等 fetch 报错永远等不来 |
| **协议错误帧 / 致命 HTTP 状态** | `error` 事件（协议正本：[教程 10-React前端与AgenticUI/04-流式工具调用与事件协议]）；`response.ok === false` | 明确报错并区分出路：401 引导登录 / 429 提示稍后 / 500 给手动重试按钮——**不再自动重连** | 后端已明确表态，自动重连是把已知的失败再执行一遍——§6"重连无退避"的变体 |

**判据一句话：自动重连只属于"连接的失败"；凡是"对话的失败"（协议错误帧、语义明确的 4xx），一律显式上报、把出路交给用户。** 连接失败自愈不打扰，对话失败诚实示警——两种 UI 姿态必须可区分，用户扫一眼就该知道"在等"还是"得动手"。

服务端停滞需要前端看门狗——fetch 对"活着但沉默"的连接永远不会报错：

```ts
// 停滞看门狗:每收到一个 chunk(哪怕只是心跳)就续期;超时带原因 abort,交给 §3.1 重连状态机
const STALL_MS = 15_000;   // 阈值取心跳间隔的 2~3 倍:心跳 10s 就设 15~30s

let watchdog = 0;
const arm = () => {
  clearTimeout(watchdog);
  watchdog = setTimeout(
    () => controller.abort(new Error('STALL')),   // 带原因 abort:catch 里据此与"用户停止"分流
    STALL_MS
  );
};
// read() 循环里每收到 chunk 调 arm();streamChat 收尾时 clearTimeout(watchdog)
// catch 分流:e.message === 'STALL' → 进重连;e.name === 'AbortError'(用户主动停止)→ 静默
```

最后一层是**半完成态的诚实呈现**（§3.5 中断标记的全量版）。流中断且重连失败、或收到错误帧时，已渲染的半截文本要守住三条纪律：

1. **视觉降级**：中断标记行（⏸ 生成中断 · 已接收 N 字）+ 文本区半透明/斜体，一眼可辨"这不是完整的回答"；
2. **文案显式说"不完整"**：禁止用一句含糊的"出错了"盖在一段看起来完整的文本上——用户复制出去的是残缺内容，这是最坏形态；
3. **衍生操作带警示**：对未完成消息禁用或警示"复制/保存/引用"——残缺答案被引用进下游，错误就扩散了。

这三条与 [教程 22-前沿专题/08-边缘Agent与端云协同部署] 的"显式告知降级"纪律同源：**降级可以接受，隐瞒不可以**——用户基于真实状态做的决定（重试/放弃/改问）才是有效决定。

### 4.6 长对话的 DOM 增长治理：虚拟列表的引入判据

§4.2 解决的是**频率账**（每帧最多一次渲染），还有一笔**规模账**：60fps 下每帧预算只有 16.7ms（1000ms ÷ 60），rAF 把渲染次数压下来了，单次渲染的成本却随 DOM 规模线性涨——一次会话几百条消息、每条又是 Markdown 富结构（代码块/表格/列表，单条几十上百个 DOM 节点），到某个规模后，哪怕每帧只 flush 一次，单次 diff + 布局也会撞破 16.7ms 预算，掉帧回归。

治理手段是**虚拟列表**（只渲染视口内的消息，视口外用占位高度撑起滚动条），但它是最后手段而非默认配置——有真实代价（动态高度测量、滚动位置锚定、Ctrl+F 查找失效）。**引入判据（1+3 或 2+3 同时满足才上）**：

| # | 判据 | 阈值参考 |
|---|------|---------|
| 1 | 消息数量级 | 单会话 > 200 条，或产品形态就是"永不清空的长期工作台" |
| 2 | 单条消息的 DOM 重量 | Markdown 富结构为主（代码块/表格），单条 > 50 个 DOM 节点 |
| 3 | 实测症状 | DevTools Performance 面板看到 token flush 帧超 16.7ms、滚动抖动——**有测量才算数** |

形态上有一条关键分工：**历史区虚拟化，流式实时区豁免**——

```tsx
// 历史区:@tanstack/react-virtual 只渲染视口附近的消息
import { useVirtualizer } from '@tanstack/react-virtual';   // 需 npm 安装该依赖

const virtualizer = useVirtualizer({
  count: history.length,
  estimateSize: () => 120,        // 每条消息的预估高度,真实高度由 measureElement 动态校正
  getScrollElement: () => scrollRef.current,
  overscan: 5,                    // 视口外多渲染 5 条,快速滚动不露白
});

// 流式区(LiveStreamArea,§4.3)不进虚拟列表:它的高度每帧都在变,
// 且天然只有一条消息——虚拟化它只有成本没有收益
```

这正好是 §4.3 状态下沉的自然延伸：高频流式区本来就独立于历史区，边界是现成的。**反模式预警**：把整页（历史 + 流式）塞进一个虚拟列表、或在没有实测掉帧的情况下"预防性"引入——两者都是负优化。

## 5. 多会话与页面生命周期

### 5.1 会话切换的清理纪律

```tsx
function ChatPage({ sessionId }: { sessionId: string }) {
  // useChatStream 内部的 useEffect/useRef 清理保证了：
  // 1. sessionId 变化 → 旧流 abort、状态 RESET
  // 2. 组件卸载 → abort + 取消 rAF
  const stream = useChatStream(sessionId);
  return <LiveStreamArea {...stream} sessionId={sessionId} />;
}
```

组件/Hook 的清理函数（[教程 10-React前端与AgenticUI/00-React入门与现代前端工程 §3.2 useEffect 清理]）是 React 版的 try-with-resources。**每一条会"逃逸"的资源（连接、rAF、定时器、订阅）都必须有配对的清理**，否则会出现"后台还在收上一个会话的 token"这类诡异 bug。

### 5.2 与后端多页面会话管理对齐

多页签同时打开同一会话时，后端用会话级 Sink fan-out 把一条流推给所有连接（[教程 11-企业级架构主干/05-多页面流式响应与会话管理 §5 多端同步]）。前端侧的配合点：
- 每个页签独立建立 SSE 连接，携带同一 sessionId
- 各页签独立渲染，不跨页签同步 UI（同步由服务端广播保证）
- 页签关闭只断自己的连接；会话流的生命周期由服务端管理

### 5.3 页面可见性与生产环境

- `document.visibilityState === 'hidden'` 时可以停止 rAF 刷新（浏览器本来也会节流），但**不要 abort 连接**——回到页签要能立即恢复渲染
- 开发环境的 React StrictMode 会双执行 effect——SSE 连接会建立两次。这是**故意的**：用来暴露"清理函数缺失"的 bug。正确姿势是确保清理配对，而不是关掉 StrictMode

### 5.4 多会话并行：连接预算与后台唤醒

§5.2 是"同一会话开多个页签"（服务端 fan-out 到多连接）；这里是另一维：**一个页面里多个不同会话同时流着**——左侧栏三个会话各在生成，用户在它们之间跳着看。每条 SSE 都是**长连接**，先撞上的是连接预算：

- **浏览器侧**：HTTP/1.1 下每域名并发连接约 6 条（Chrome 系）——流式对话一条就占住一条不放，4 个并行会话再叠加图片/普通请求就会排队卡顿。HTTP/2 多路复用（单连接承载多流）解除该限制，但企业部署里 Nginx 到前端可能仍是 HTTP/1.1——核对部署清单是架构动作，不是前端细节。
- **服务端侧**：每条 SSE 挂着一个不释放的连接与会话 Sink，数百并发会话是服务端治理问题（连接上限/队列，[教程 11-企业级架构主干/05-多页面流式响应与会话管理]）。

| 并行会话规模 | 前端形态 |
|------------|---------|
| ≤ 3 个活跃 | 各会话独立 SSE——最简单，连接预算内，默认形态 |
| 4 ~ 6 | 分优先级：前台活跃会话保持连接；切走的会话 abort 连接、元数据（lastEventId）留存，跳回时按 §3.2 续传接上——"看不见的会话不必连着"（前提：生成与连接解耦、断开不中止生成，服务端形态见 §5.2 与 [教程 11-企业级架构主干/05-多页面流式响应与会话管理]） |
| 更多 / HTTP1.1 部署 | 聚合流：前端只开一条 SSE，服务端把多会话事件复用其上（事件带 sessionId 字段，前端按它分发到各会话自己的 reducer）——连接数 O(1)，代价是事件协议与前端分发逻辑变复杂 |

**判据**：连接数是预算内的资源，不是免费品——在并行规模上去之前，就要预留"分优先级 → 聚合流"这两级降级路径，而不是等连接耗尽了再想。

后台会话还有**唤醒**问题：用户切走页签/最小化时，流在服务端继续跑（rAF 被浏览器暂停——§4.2/§5.3 的机制依据——连接不断、渲染自动停），完成时用户毫不知情。Notifications API 补上最后一跳：

```ts
// 后台会话完成唤醒:只在 hidden 时打扰——前台用户自己看得见,别抢戏
async function notifyIfHidden(title: string, preview: string) {
  if (document.visibilityState !== 'hidden') return;
  if (Notification.permission !== 'granted') {
    // 未授权:静默降级为页签角标(改 title),绝不就地弹窗索权
    document.title = `(1) ${title}`;
    return;
  }
  new Notification(`回答完成:${title}`, { body: preview });
}
// 授权申请时机:用户第一次打开"后台完成提醒"设置项时(一次点击手势内)调
// Notification.requestPermission();页面加载即索权会被浏览器抑制,且体验恶劣
```

两条纪律：**授权必须在用户手势内申请**（点击设置开关时）——页面加载即索权既会被浏览器抑制又是骚扰；**未授权时静默降级**为页签角标（`document.title` 计数）——提醒是增强，不是依赖。


## 6. 常见误区与反模式

| 反模式 | 症状 | 纠正 |
|--------|------|------|
| EventSource 发对话 | 无法 POST/带鉴权头，长 prompt 拼 URL | fetch + ReadableStream |
| 不处理跨 chunk 边界 | 偶发 JSON 解析失败/中文乱码 | buffer + parseSSE remainder；TextDecoder stream:true |
| 每 token setState | 长回答时 UI 卡顿 | ref 缓冲 + rAF 批量 flush |
| AbortError 当故障 | 用户取消显示"出错了" | 按异常类型分流 |
| 无清理的连接 | 切会话后旧流仍在写入 | abortRef + useEffect 清理配对 |
| 重连无退避 | 服务端故障时被重连风暴打爆 | 指数退避 + 上限 + 重试次数 |
| 重放不去重 | 断线恢复后内容重复 | 记录 lastEventId，过滤 ≤id 的事件 |
| 流式状态上提全局 | token 更新连坐全站渲染 | 高频状态隔离在流式组件（[教程 03-WebFlux与响应式编程/06-线程模型与调度器 §5]） |


## 7. 适用场景与不适用场景

### 适用场景

- Agent 对话流式输出（token 打字机 + 工具调用中间态）——本篇方案的标准场景
- 长任务进度推送（构建进度、批量处理）——事件模型换成任务进度语义即可
- 需要鉴权、POST 请求体、精确取消的企业级前端
- 弱网环境需要断点恢复的移动端/跨国场景（配合 Last-Event-ID）

### 不适用场景

- 双向高频通信（协同编辑、多人游戏）——用 WebSocket
- 客户端只发不收（表单提交）——普通 fetch
- 秒级完成的短请求——流式的复杂度不值得，直接 await JSON
- 需要服务端主动建连的场景（SSE 本质还是客户端发起的 HTTP）——WebPush 或消息通道


## 8. 总结

| 概念 | 一句话 |
|------|--------|
| fetch + ReadableStream | Agent 前端消费 SSE 的事实标准（POST/鉴权/取消） |
| parseSSE + buffer | 跨 chunk 边界安全解析，remainder 留待下个数据块 |
| useChatStream | 连接管理 + 状态机 + 清理纪律的领域 Hook |
| AbortController + ref | 主动取消的正确通道；AbortError 不是故障 |
| Last-Event-ID + 去重 | 断线重连与断点恢复，重放事件按 id 过滤 |
| rAF 批量缓冲 | 流式 UI 的前端背压：每帧最多一次渲染 |
| 清理配对 | 每条逃逸资源（连接/rAF/订阅）都要有 finally 清理 |
| 状态隔离 | 高频流式状态只存在于流式组件内部 |
| 重连语义 | EventSource 自动重连 = 原样重发上一次 GET——副作用流必须 close() 后自建重连（§3.3） |
| 续传三结局 | 窗口命中无缝续播 / 窗口滑走有损接续 / 会话终结终止退避——先问服务端还能给什么（§3.4） |
| 中断呈现 | 半截答案带"不完整"标记，续写 vs 重新生成把裁决权交给用户（§3.5） |
| 错误三分类 | 连接的失败自动重连，对话的失败显式报错；停滞靠看门狗发现（§4.5） |
| 虚拟列表判据 | 先 memo 后虚拟化：数量级 + DOM 重量 + 实测掉帧；历史区虚拟化、流式区豁免（§4.6） |
| 背压两层 | rAF 降频 + 缓冲有界；正文不可丢、快照可合并、装饰可丢；溢出走 abort + 不完整呈现（§4.2.1） |
| 多会话并行 | 连接是预算不是免费品：分优先级 → 聚合流两级降级；后台完成用 Notification 唤醒（§5.4） |

## 9. 合上书自测

先别翻回去——下面 10 问凭记忆作答，再对照前文核查：

1. `EventSource` 的 `readyState` 有哪三种取值？它的默认 GET 请求能带自定义 Authorization 头吗？
2. `TextDecoder.decode` 的 `{ stream: true }` 解决什么问题？不加它，中文流式输出会遇到什么症状？
3. 用户点"停止"后 `fetch` 抛出的异常叫什么名字？为什么必须按异常名分流而不是一律进错误态？
4. token 为什么先攒进 ref 缓冲区再由 rAF flush，而不是每 token 直接 `dispatch`？
5. 断线重连后为什么要丢弃 `event.id <= lastEventId` 的重放事件？这个 id 的单调性由谁保证（后端哪个部件）？
6. EventSource 的自动重连对幂等 GET 流和对带副作用的对话流分别意味着什么？POST 型 SSE 为什么必须自建重连？
7. 断点续传请求有哪三种结局？"续写"与"重新生成"各依据什么判据选择？
8. 哪类失败允许自动重连、哪类必须显式报错？半完成的消息要守住哪三条诚实呈现纪律？
9. 虚拟列表的引入判据是哪三条、为什么流式实时区要豁免在外？并行会话超出连接预算时的两级降级形态是什么？
10. rAF 批量之后还剩什么背压问题？正文 token、状态快照、装饰性事件三档各自的丢弃策略是什么？

**下一篇**：[03-Agentic-UI设计.md](03-Agentic-UI设计.md) — 从"消费文本流"到"渲染 Agent 的思考与行动"：事件协议设计、工具透明化、生成式 UI 与 HITL 交互。
