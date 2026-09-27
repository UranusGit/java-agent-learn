'use strict';

/* ============================================================
 * demo04 前端 · 完整对话联调
 * 后端契约（demo.demo04）：
 *   GET  /demo04/sessions                      -> 会话列表
 *   POST /demo04/sessions {title}              -> 新建会话（返回 sessionId）
 *   POST /demo04/sessions/rename {id, title}   -> 重命名会话
 *   GET  /demo04/history?sessionId=            -> 历史记录（5 种 role）
 *   POST /demo04/chat {sessionId, content}     -> 发起对话（返回 runId）
 *   GET  /demo04/chat/stream?sessionId=&runId= -> SSE 流式响应
 *   GET  /demo04/chat/stop?sessionId=&runId=   -> 停止生成（后端 dispose 生成流，
 *                                                 置会话状态 stop，写 END 帧关流）
 *   GET  /demo04/sessions/status?sessionId=   -> 查会话真实状态 {id,status,runId}
 *
 * SSE 帧 data 为 AgentEvent JSON {content, type}，type 取值（RoleContent）：
 *   assistant  正文分片 -> 追加到当前流式气泡
 *   event      状态事件（如"开始调用工具"）-> 居中状态行
 *   tool_call  工具调用意图（JSON 数组）-> 工具折叠条
 *   tool       工具返回结果（JSON 数组）-> 工具折叠条
 *   （user 与 ##END## 帧不会出现在流中：END 被后端 takeUntil 过滤）
 *
 * 核心状态机（SessionStatus）：
 *   running（生成中）--自然完成--> compile（已完成）
 *   running --点停止 /stop--> stop（已停止：dispose 生成流，END 帧随后关掉 SSE）
 *   running --后端异常--> error（出错：同样经 END 帧正常关流）
 *   注意：stop/error 时 SSE 也是"正常关闭"（END 帧 -> takeUntil 完成），
 *   前端无法从连接关闭方式区分结局，故流结束后用 /sessions/status 校准。
 *   点击会话时若 status=running 且有 runId：先拉历史，再自动接流（断线重连）
 * ========================================================= */

const state = {
  sessions: [],
  currentId: null,
  streaming: false,      // 是否有打开的 SSE 流
  currentRunId: null,
  streamAbort: null,     // AbortController：切换会话时中断旧流
  streamBubble: null,    // 当前流式正文气泡 DOM（工具/状态帧会置空，正文帧再开新气泡）
  stopRequested: false,  // 已点停止且后端已受理：流关闭时按 stop（而非 compile）收尾
  renameId: null,        // 重命名模态当前操作的会话 id
};

/* 会话状态（SessionStatus）-> 顶栏徽标中文文案 */
const STATUS_LABEL = {
  running: '生成中',
  compile: '已完成',
  stop: '已停止',
  error: '出错',
};

/* ---------- 工具函数 ---------- */

/* 统一请求出口：HTTP 非 2xx 或业务 code !== 200 都抛错 */
async function api(url, options = {}) {
  let resp;
  try {
    resp = await fetch(url, options);
  } catch (err) {
    throw new Error('无法连接后端：请确认应用已启动');
  } 
  if (!resp.ok) throw new Error('请求失败：HTTP ' + resp.status);
  const body = await resp.json();
  if (body.code !== 200) throw new Error(body.message || ('业务错误 code=' + body.code));
  return body.data;
}

/* ISO 时间 -> "09-26 13:05"；非法值返回空串 */
function formatTime(iso) {
  if (!iso) return '';
  const d = new Date(iso);
  if (Number.isNaN(d.getTime())) return '';
  const p = (n) => String(n).padStart(2, '0');
  return p(d.getMonth() + 1) + '-' + p(d.getDate()) + ' ' + p(d.getHours()) + ':' + p(d.getMinutes());
}

/* 渲染前转义（XSS 防护） */
function escapeHtml(text) {
  return String(text ?? '')
    .replaceAll('&', '&amp;')
    .replaceAll('<', '&lt;')
    .replaceAll('>', '&gt;')
    .replaceAll('"', '&quot;')
    .replaceAll("'", '&#39;');
}

/* 顶部 toast，2.6 秒自动消失 */
function toast(message) {
  const el = document.getElementById('toast');
  el.textContent = message;
  el.hidden = false;
  clearTimeout(toast._timer);
  toast._timer = setTimeout(() => { el.hidden = true; }, 2600);
}

/* 输入区启用/禁用：未选会话或流式进行中不可再提问。
 * 只管 textarea 和"发送态"的按钮——流式态的按钮已变成"停止"，始终可点 */
function setSendingEnabled(enabled) {
  document.getElementById('input-textarea').disabled = !enabled;
  if (!state.streaming) {
    document.getElementById('btn-send').disabled = !enabled;
  }
}

/* 发送按钮两态：idle=↑ 发送（随输入区联动禁用）；
 * streaming=■ 停止生成（ChatGPT 式同位切换，必须保持可点） */
function setStreamUI(streaming) {
  const btn = document.getElementById('btn-send');
  btn.classList.toggle('stopping', streaming);
  btn.textContent = streaming ? '■' : '↑';
  btn.title = streaming ? '停止生成' : '发送';
  if (streaming) {
    btn.disabled = false;
  } else {
    /* 恢复发送态时跟随 textarea 的可用性（running 会话仍禁发） */
    btn.disabled = document.getElementById('input-textarea').disabled;
  }
}

/* ---------- 渲染 ---------- */

/* 侧栏列表：running 会话带呼吸绿点；悬停出现重命名按钮 */
function renderSessions() {
  const list = document.getElementById('session-list');
  if (state.sessions.length === 0) {
    list.innerHTML = '<div class="session-empty">还没有会话<br>点上方「新对话」开始</div>';
    return;
  }
  list.innerHTML = state.sessions.map((s) => (
    '<button class="session-item' + (s.id === state.currentId ? ' active' : '') + '" '
    + 'data-id="' + escapeHtml(s.id) + '" type="button">'
    + '<span class="session-row">'
    + '<span class="session-title">'
    + (s.status === 'running' && s.runId ? '<span class="live-dot"></span>' : '')
    + escapeHtml(s.title || '未命名会话')
    + '</span>'
    + '<span class="btn-rename" data-rename="' + escapeHtml(s.id) + '" title="重命名">✎</span>'
    + '</span>'
    + '<span class="session-time">' + escapeHtml(formatTime(s.createTime) || '刚刚') + '</span>'
    + '</button>'
  )).join('');
}

/* 空态文案切换 */
function renderEmptyState(greeting, hint) {
  document.getElementById('empty-state').hidden = false;
  document.getElementById('message-list').hidden = true;
  document.getElementById('empty-greeting').textContent = greeting;
  document.getElementById('empty-hint').textContent = hint;
}

/* 单条 user 气泡（历史与本地发送共用；timeText 传空显示"刚刚"） */
function buildUserBubble(content, timeText) {
  const div = document.createElement('div');
  div.className = 'msg user';
  const meta = timeText ? ('用户 · ' + escapeHtml(timeText)) : '用户 · 刚刚';
  div.innerHTML = '<div class="msg-meta">' + meta + '</div><div class="bubble"></div>';
  div.querySelector('.bubble').textContent = content;
  return div;
}

/* 单条 assistant 全文（历史用；流式气泡另由 createStreamBubble 构建） */
function buildAssistantBubble(content, timeText) {
  const div = document.createElement('div');
  div.className = 'msg assistant';
  const meta = timeText ? ('助手 · ' + escapeHtml(timeText)) : '助手';
  div.innerHTML = '<div class="msg-meta">' + meta + '</div><div class="bubble"></div>';
  div.querySelector('.bubble').textContent = content;
  return div;
}

/* 状态事件行（event）：居中小字，不打断对话主线 */
function buildEventLine(text) {
  const div = document.createElement('div');
  div.className = 'event-line';
  div.textContent = text;
  return div;
}

/* 工具折叠条（tool_call=调用意图 / tool=返回结果）：
 * 标题取 JSON 里的工具名，展开为格式化 JSON；content 非 JSON 时原样展示 */
function buildToolCard(kind, content) {
  const isCall = kind === 'call';
  let name = '';
  let pretty = content;
  try {
    const arr = JSON.parse(content);
    if (Array.isArray(arr) && arr.length) {
      name = String(arr[0].name || '');
      pretty = JSON.stringify(arr, null, 2);
    }
  } catch (err) { /* content 非 JSON：保留原文 */ }
  const title = (isCall ? '调用工具' : '工具返回') + (name ? '：' + name : '');
  const details = document.createElement('details');
  details.className = 'tool-card';
  details.innerHTML = '<summary><span class="tool-icon">' + (isCall ? '⚙' : '✓')
    + '</span><span class="tool-name">' + escapeHtml(title) + '</span>'
    + '<span class="tool-toggle">详情</span></summary>'
    + '<pre class="tool-payload"></pre>';
  details.querySelector('.tool-payload').textContent = pretty;
  return details;
}

/* 历史记录渲染：按 role 分发（user/assistant 照旧；event=状态行；tool_call/tool=工具折叠条） */
function renderMessages(histories) {
  const list = document.getElementById('message-list');
  if (!histories.length) {
    renderEmptyState('这个会话还没有消息', '发送第一条消息开始对话。');
    return;
  }
  document.getElementById('empty-state').hidden = true;
  list.hidden = false;
  list.innerHTML = '';
  histories.forEach((h) => list.appendChild(renderHistoryItem(h)));
  scrollBottom();
}

/* 单条历史按 role 分发（与流式帧共用同一套形态） */
function renderHistoryItem(h) {
  const time = formatTime(h.createTime);
  if (h.role === 'user') return buildUserBubble(h.content, time);
  if (h.role === 'event') return buildEventLine(h.content);
  if (h.role === 'tool_call') return buildToolCard('call', h.content);
  if (h.role === 'tool') return buildToolCard('result', h.content);
  return buildAssistantBubble(h.content, time);   // assistant 及未知 role 兜底
}

/* 滚动到底部 */
function scrollBottom() {
  const body = document.getElementById('chat-body');
  body.scrollTop = body.scrollHeight;
}

/* 本地追加一条 user 消息（发送后立即显示，不等后端） */
function appendLocalUser(content) {
  const list = document.getElementById('message-list');
  document.getElementById('empty-state').hidden = true;
  list.hidden = false;
  list.appendChild(buildUserBubble(content, ''));
  scrollBottom();
}

/* ---------- 会话选择 ---------- */

/* 点选会话：拉历史渲染；若该会话有进行中的流则自动接上（断线重连） */
async function selectSession(id) {
  if (state.streaming && state.currentId === id) return;   // 防重入
  stopStream();
  state.currentId = id;
  renderSessions();
  const s = state.sessions.find((x) => x.id === id);
  document.getElementById('chat-title').textContent = s ? (s.title || '未命名会话') : '未命名会话';
  setHeaderStatus(s);
  /* 按目标会话状态重置输入区：仅 running 禁止提问，compile/stop/error/空 均可发 */
  setSendingEnabled(!(s && s.status === 'running'));
  try {
    const data = await api('/demo04/history?sessionId=' + encodeURIComponent(id));
    renderMessages((data && data.histories) || []);
  } catch (err) {
    renderMessages([]);
    toast(err.message);
  }
  /* 断线重连：对话仍在进行（后端 stream 的 fromStart 会重放整段） */
  if (s && s.status === 'running' && s.runId) {
    openStream(id, s.runId);
  }
}

/* 顶栏状态徽标：中文文案 + data-status 供配色（running 绿 / stop 琥珀 / error 红） */
function setHeaderStatus(s) {
  const el = document.getElementById('chat-status');
  const status = s ? (s.status || '') : '';
  el.hidden = !status;
  el.textContent = STATUS_LABEL[status] || status;
  el.dataset.status = status;
}

/* ---------- 发送与流式 ---------- */

/* 取消息前 25 个字符作为会话标题（按码点截断，中文/emoji 不截半） */
function deriveTitle(content) {
  return Array.from(content.trim()).slice(0, 25).join('');
}

/* 发送：无会话时先自动建会话（title=前25字）-> 本地渲染 user 气泡 -> POST /chat 拿 runId -> 开流 */
async function sendMessage() {
  const input = document.getElementById('input-textarea');
  const content = input.value.trim();
  if (!content) return;
  const s = state.sessions.find((x) => x.id === state.currentId);
  if (s && s.status === 'running') {
    toast('当前会话对话进行中，请等待完成后继续');
    return;
  }
  input.value = '';
  appendLocalUser(content);
  try {
    let sessionId = state.currentId;
    if (!sessionId) {
      /* 草稿态：第一条消息触发自动创建，标题取消息前 25 字 */
      const title = deriveTitle(content);
      sessionId = await api('/demo04/sessions', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ title: title }),
      });
      state.currentId = sessionId;
      state.sessions.unshift({ id: sessionId, title: title, status: '', runId: '', createTime: null });
      renderSessions();
      document.getElementById('chat-title').textContent = title;
    }
    const runId = await api('/demo04/chat', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ sessionId: sessionId, content: content }),
    });
    openStream(sessionId, runId);
  } catch (err) {
    toast('发起对话失败：' + err.message);
  }
}

/* 打开 SSE 流：fetch 手动解析（不用 EventSource——它在服务端关流后会自动重连，造成死循环） */
async function openStream(sessionId, runId) {
  stopStream();
  state.streaming = true;
  state.currentRunId = runId;
  state.stopRequested = false;
  setStreamUI(true);        // 按钮切为"停止生成"
  setSendingEnabled(false); // 生成中不允许继续提问
  updateSessionLive(sessionId, runId);
  /* 正文气泡由帧驱动创建：首帧 assistant 时才建，工具/状态帧会置空换新 */
  state.streamBubble = null;
  const abort = new AbortController();
  state.streamAbort = abort;

  try {
    const resp = await fetch('/demo04/chat/stream?sessionId=' + encodeURIComponent(sessionId)
      + '&runId=' + encodeURIComponent(runId), { signal: abort.signal });
    if (!resp.ok || !resp.body) throw new Error('HTTP ' + resp.status);

    /* SSE 解析：按空行分事件，多个 data: 行按 SSE 规范用 \n 合并（chunk 含换行时正确还原） */
    const reader = resp.body.getReader();
    const decoder = new TextDecoder();
    let buf = '';
    for (;;) {
      const { value, done } = await reader.read();
      if (done) break;
      buf += decoder.decode(value, { stream: true });
      let idx;
      while ((idx = buf.indexOf('\n\n')) >= 0) {
        const raw = buf.slice(0,  idx);
        buf = buf.slice(idx + 2);
        const data = raw.split('\n')
          .filter((line) => line.startsWith('data:'))
          .map((line) => line.replace(/^data:\s?/, ''))
          .join('\n');
        if (!data) continue;
        /* data 为 AgentEvent JSON（{content, type}），按 type 分流渲染 */
        try {
          handleStreamEvent(JSON.parse(data));
        } catch (err) {
          toast('收到无法解析的数据帧');
        }
      }
    }
    /* reader.done：服务器关流 = 对话结束（END 帧被后端过滤，关闭即结束信号） */
    finishStream(sessionId);
  } catch (err) {
    if (err.name === 'AbortError') return;   // 切会话主动中断，不置结束态
    toast('流式连接失败：' + err.message);
    finishStream(sessionId);
  }
}

/* 向流式气泡追加内容（textContent 累加，天然防 XSS） */
function appendChunk(bubble, text) {
  const cursor = bubble.querySelector('.cursor');
  if (cursor) cursor.remove();
  bubble.append(document.createTextNode(text));
  const span = document.createElement('span');
  span.className = 'cursor';
  bubble.appendChild(span);
  scrollBottom();
}

/* 流式帧分发：assistant=正文追加到当前气泡；
 * event/tool_call/tool=插入独立节点并断开当前气泡（移除光标），
 * 下一帧 assistant 到来时再开新气泡（工具调用后的新一轮正文） */
function handleStreamEvent(evt) {
  const type = evt.type || 'assistant';
  if (type === 'assistant') {
    if (!state.streamBubble) state.streamBubble = createStreamBubble();
    appendChunk(state.streamBubble, evt.content ?? '');
    return;
  }
  removeCursor();
  state.streamBubble = null;
  const list = document.getElementById('message-list');
  document.getElementById('empty-state').hidden = true;
  list.hidden = false;
  if (type === 'event') {
    list.appendChild(buildEventLine(evt.content ?? ''));
  } else if (type === 'tool_call') {
    list.appendChild(buildToolCard('call', evt.content ?? ''));
  } else if (type === 'tool') {
    list.appendChild(buildToolCard('result', evt.content ?? ''));
  } else {
    return;   // 未知 type：不渲染（留待后端扩展）
  }
  scrollBottom();
}

/* 创建流式 assistant 气泡（带闪烁光标） */
function createStreamBubble() {
  const list = document.getElementById('message-list');
  document.getElementById('empty-state').hidden = true;
  list.hidden = false;
  const div = document.createElement('div');
  div.className = 'msg assistant';
  div.innerHTML = '<div class="msg-meta">助手 · 流式生成中</div>'
    + '<div class="bubble"><span class="cursor"></span></div>';
  list.appendChild(div);
  scrollBottom();
  return div.querySelector('.bubble');
}

/* 移除流式气泡末尾的闪烁光标（流结束/中断时调用） */
function removeCursor() {
  if (state.streamBubble) {
    const c = state.streamBubble.querySelector('.cursor');
    if (c) c.remove();
  }
}

/* 流结束（END 帧触发后端关流，前端表现为 reader.done）：
 * reason='stopped'（主动停止）乐观置 stop，否则置 compile；
 * 随后重拉历史 + 用 /sessions/status 校准真实状态——后端 error 也走
 * END 帧正常关流，前端无法从关闭方式区分，只能靠状态接口纠正 */
function finishStream(sessionId, reason) {
  const stopped = reason === 'stopped';
  removeCursor();
  state.streaming = false;
  state.currentRunId = null;
  state.streamAbort = null;
  state.streamBubble = null;
  state.stopRequested = false;
  const s = state.sessions.find((x) => x.id === sessionId);
  if (s) {
    s.status = stopped ? 'stop' : 'compile';
    s.runId = '';
  }
  if (state.currentId === sessionId) {
    setHeaderStatus({ status: stopped ? 'stop' : 'compile' });
    setStreamUI(false);
    setSendingEnabled(true);
    /* assistant 全文与工具轨迹此刻已在库中，重渲染消除流式期间的临时形态
     * （及断线重连时 fromStart 重放产生的重复条目） */
    refreshHistory(sessionId);
    refreshSessionStatus(sessionId);
  }
  renderSessions();
}

/* 停止生成：GET /chat/stop 让后端 dispose 生成流（会话置 stop、写 END 帧关 SSE）。
 * 停止后 HistoryAdvisor 会把已生成的部分内容存入历史，故收尾时同样重拉历史 */
async function stopGeneration() {
  const sessionId = state.currentId;
  const runId = state.currentRunId;
  if (!sessionId || !runId || !state.streaming || state.stopRequested) return;
  state.stopRequested = true;
  document.getElementById('btn-send').disabled = true;   // 防重复点击，等流关闭
  try {
    await api('/demo04/chat/stop?sessionId=' + encodeURIComponent(sessionId)
      + '&runId=' + encodeURIComponent(runId));
  } catch (err) {
    state.stopRequested = false;
    document.getElementById('btn-send').disabled = false;
    toast('停止失败：' + err.message);
    return;
  }
  /* 指令已受理：SSE 流会随后端写 END 帧正常关闭，finishStream('stopped')
   * 在 reader.done 处自然触发。兜底：3 秒仍未关（pub/sub 异常等）本地强制收尾 */
  setTimeout(() => {
    if (!state.stopRequested || state.currentRunId !== runId) return;   // 已正常收尾
    state.stopRequested = false;
    const s = state.sessions.find((x) => x.id === sessionId);
    if (s && s.status === 'running') { s.status = 'stop'; s.runId = ''; }
    if (state.streaming && state.currentId === sessionId) {
      finishStream(sessionId, 'stopped');
    } else {
      renderSessions();   // 用户已切走（流被 abort）：只落定侧栏状态
    }
  }, 3000);
}

/* 流结束后向 /sessions/status 校准会话真实状态（compile/stop/error 以后端为准） */
async function refreshSessionStatus(sessionId) {
  try {
    const st = await api('/demo04/sessions/status?sessionId=' + encodeURIComponent(sessionId));
    if (!st) return;
    const s = state.sessions.find((x) => x.id === sessionId);
    if (!s) return;
    s.status = st.status || s.status;
    s.runId = st.status === 'running' ? (st.runId || '') : '';
    if (state.currentId === sessionId) setHeaderStatus(s);
    renderSessions();
  } catch (err) { /* 校准失败保留乐观状态 */ }
}

/* 重新拉取并渲染会话历史（流结束后对齐最终态；静默失败，保留流式渲染结果兜底） */
async function refreshHistory(sessionId) {
  try {
    const data = await api('/demo04/history?sessionId=' + encodeURIComponent(sessionId));
    /* 等待响应期间用户可能已切走或开了新流，此时放弃渲染，避免串会话 */
    if (state.currentId !== sessionId || state.streaming) return;
    renderMessages((data && data.histories) || []);
  } catch (err) { /* 保留本地流式渲染 */ }
}

/* 切会话/重开流前，中断进行中的流（仅断开本地 SSE 显示；后端生成流不受影响） */
function stopStream() {
  if (state.streamAbort) {
    state.streamAbort.abort();
    state.streamAbort = null;
  }
  removeCursor();
  state.streaming = false;
  state.streamBubble = null;
  setStreamUI(false);   // 按钮从"停止"恢复为"发送"
}

/* 更新本地会话为进行中并刷新侧栏 */
function updateSessionLive(sessionId, runId) {
  const s = state.sessions.find((x) => x.id === sessionId);
  if (s) {
    s.status = 'running';
    s.runId = runId;
  }
  renderSessions();
}

/* ---------- 会话重命名 ---------- */

/* 打开重命名模态：预填当前标题并全选，方便直接输入覆盖 */
function openRenameModal(id) {
  const s = state.sessions.find((x) => x.id === id);
  if (!s) return;
  state.renameId = id;
  const input = document.getElementById('rename-input');
  input.value = s.title || '';
  document.getElementById('rename-mask').hidden = false;
  input.focus();
  input.select();
}

function closeRenameModal() {
  document.getElementById('rename-mask').hidden = true;
  state.renameId = null;
}

/* 提交重命名：POST /demo04/sessions/rename，成功后同步本地列表与顶栏标题 */
async function submitRename() {
  const input = document.getElementById('rename-input');
  const title = input.value.trim();
  if (!title) {
    toast('会话名称不能为空');
    return;
  }
  const id = state.renameId;
  if (!id) return;
  try {
    await api('/demo04/sessions/rename', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ id: id, title: title }),
    });
    const s = state.sessions.find((x) => x.id === id);
    if (s) s.title = title;
    renderSessions();
    if (state.currentId === id) {
      document.getElementById('chat-title').textContent = title;
    }
    closeRenameModal();
  } catch (err) {
    toast('重命名失败：' + err.message);
  }
}

/* ---------- 新对话（草稿态） ---------- */

/* 进入草稿态：不创建任何会话，用户直接打字，发送第一条消息时才自动创建 */
function startNewDraft() {
  stopStream();
  state.currentId = null;
  renderSessions();
  document.getElementById('chat-title').textContent = '新对话';
  setHeaderStatus(null);
  renderEmptyState('有什么可以帮忙的？', '直接输入问题开始对话。');
  setSendingEnabled(true);
  document.getElementById('input-textarea').focus();
}

/* ---------- 事件绑定与启动 ---------- */

function bindEvents() {
  document.getElementById('btn-new-session').addEventListener('click', startNewDraft);

  document.getElementById('btn-toggle').addEventListener('click', () => {
    document.querySelector('.app').classList.toggle('side-collapsed');
  });

  /* 侧栏点击（事件委托）：先判重命名按钮，再判会话项 */
  document.getElementById('session-list').addEventListener('click', (e) => {
    const ren = e.target.closest('.btn-rename');
    if (ren) {
      openRenameModal(ren.dataset.rename);
      return;
    }
    const item = e.target.closest('.session-item');
    if (item) selectSession(item.dataset.id);
  });

  /* 重命名模态 */
  document.getElementById('btn-rename-ok').addEventListener('click', submitRename);
  document.getElementById('btn-rename-cancel').addEventListener('click', closeRenameModal);
  document.getElementById('rename-mask').addEventListener('click', (e) => {
    if (e.target === e.currentTarget) closeRenameModal();   // 点遮罩空白处关闭
  });
  document.getElementById('rename-input').addEventListener('keydown', (e) => {
    if (e.key === 'Enter') submitRename();
    if (e.key === 'Escape') closeRenameModal();
  });

  /* 发送/停止同位按钮：流式进行中点击 = 停止生成，否则 = 发送。
   * Enter 键仅触发发送——生成中输入框已禁用，键盘不会误触停止 */
  document.getElementById('btn-send').addEventListener('click', () => {
    if (state.streaming) {
      stopGeneration();
      return;
    }
    sendMessage();
  });
  document.getElementById('input-textarea').addEventListener('keydown', (e) => {
    if (e.key === 'Enter' && !e.shiftKey) {
      e.preventDefault();
      sendMessage();
    }
  });
}

async function init() {
  bindEvents();
  setSendingEnabled(true);   // 草稿态（未选会话）即可直接输入，发送时自动创建会话
  try {
    const data = await api('/demo04/sessions');
    state.sessions = data || [];
  } catch (err) {
    state.sessions = [];
    toast(err.message);
  }
  renderSessions();
}

init();
