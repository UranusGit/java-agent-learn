'use strict';

/* ============================================================
 * demo04 前端 · 完整对话联调
 * 后端契约（demo.demo04）：
 *   GET  /demo04/sessions                     -> 会话列表
 *   POST /demo04/sessions {title}             -> 新建会话（返回 sessionId）
 *   GET  /demo04/history?sessionId=           -> 历史记录
 *   POST /demo04/chat {sessionId, content}    -> 发起对话（返回 runId）
 *   GET  /demo04/chat/stream?sessionId=&runId= -> SSE 流式响应
 *
 * 核心状态机：
 *   idle（可发送）--POST /chat--> streaming --流关闭--> idle
 *   点击会话时若 status=running 且有 runId：先拉历史，再自动接流（断线重连）
 * ========================================================= */

const state = {
  sessions: [],
  currentId: null,
  streaming: false,      // 是否有打开的 SSE 流
  currentRunId: null,
  streamAbort: null,     // AbortController：切换会话时中断旧流
  streamBubble: null,    // 当前流式气泡 DOM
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

/* 输入区启用/禁用：未选会话或流式进行中不可发送 */
function setSendingEnabled(enabled) {
  document.getElementById('input-textarea').disabled = !enabled;
  document.getElementById('btn-send').disabled = !enabled;
}

/* ---------- 渲染 ---------- */

/* 侧栏列表：running 会话带呼吸绿点 */
function renderSessions() {
  const list = document.getElementById('session-list');
  if (state.sessions.length === 0) {
    list.innerHTML = '<div class="session-empty">还没有会话<br>点上方「新建会话」开始</div>';
    return;
  }
  list.innerHTML = state.sessions.map((s) => (
    '<button class="session-item' + (s.id === state.currentId ? ' active' : '') + '" '
    + 'data-id="' + escapeHtml(s.id) + '" type="button">'
    + '<span class="session-title">'
    + (s.status === 'running' && s.runId ? '<span class="live-dot"></span>' : '')
    + escapeHtml(s.title || '未命名会话')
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

/* 历史记录渲染：user 右侧气泡 / assistant 左侧全文 */
function renderMessages(histories) {
  const body = document.getElementById('chat-body');
  const list = document.getElementById('message-list');
  if (!histories.length) {
    renderEmptyState('这个会话还没有消息', '发送第一条消息开始对话。');
    return;
  }
  document.getElementById('empty-state').hidden = true;
  list.hidden = false;
  list.innerHTML = histories.map((h) => {
    const isUser = h.role === 'user';
    const label = isUser ? '用户' : (h.role === 'assistant' ? '助手' : String(h.role || '助手'));
    return '<div class="msg ' + (isUser ? 'user' : 'assistant') + '">'
      + '<div class="msg-meta">' + label + ' · ' + escapeHtml(formatTime(h.createTime)) + '</div>'
      + '<div class="bubble">' + escapeHtml(h.content) + '</div>'
      + '</div>';
  }).join('');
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
  const div = document.createElement('div');
  div.className = 'msg user';
  div.innerHTML = '<div class="msg-meta">用户 · 刚刚</div>'
    + '<div class="bubble"></div>';
  div.querySelector('.bubble').textContent = content;
  list.appendChild(div);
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

/* 顶栏状态徽标 */
function setHeaderStatus(s) {
  const el = document.getElementById('chat-status');
  const status = s ? (s.status || '') : '';
  el.hidden = !status;
  el.textContent = status;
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
  setSendingEnabled(false);
  updateSessionLive(sessionId, runId);
  const bubble = createStreamBubble();
  state.streamBubble = bubble;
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
        /* 新契约：data 为 AgentEvent JSON（{content, type}），JSON 序列化保证单行 */
        try {
          const event = JSON.parse(data);
          appendChunk(bubble, event.content ?? '');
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

/* 流结束（正常关闭）：本地置为已完成，恢复输入，不重拉历史 */
function finishStream(sessionId) {
  removeCursor();
  state.streaming = false;
  state.currentRunId = null;
  state.streamAbort = null;
  state.streamBubble = null;
  const s = state.sessions.find((x) => x.id === sessionId);
  if (s) {
    s.status = 'compile';
    s.runId = '';
  }
  if (state.currentId === sessionId) {
    setHeaderStatus({ status: 'compile' });
    setSendingEnabled(true);
  }
  renderSessions();
}

/* 切会话/重开流前，中断进行中的流 */
function stopStream() {
  if (state.streamAbort) {
    state.streamAbort.abort();
    state.streamAbort = null;
  }
  removeCursor();
  state.streaming = false;
  state.streamBubble = null;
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

  /* 侧栏点击（事件委托） */
  document.getElementById('session-list').addEventListener('click', (e) => {
    const item = e.target.closest('.session-item');
    if (item) selectSession(item.dataset.id);
  });

  /* 发送：按钮 + Enter（Shift+Enter 换行） */
  document.getElementById('btn-send').addEventListener('click', sendMessage);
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
