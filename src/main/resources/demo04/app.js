'use strict';

/* ============================================================
 * demo04 前端逻辑 · 会话管理与历史记录
 * 后端契约（同源调用，对应 demo.demo04 的 controller）：
 *   GET  /demo04/sessions            -> {code, data: SessionResp[]}
 *   POST /demo04/sessions {title}    -> {code, data: "sessionId"}
 *   GET  /demo04/history?sessionId=  -> {code, data: {sessionId, histories}}
 * ========================================================= */

const state = { sessions: [], currentId: null };

/* ---------- 工具函数 ---------- */

/* 统一请求出口：HTTP 非 2xx 或业务 code !== 200 都抛错，由调用方 toast */
async function api(url, options = {}) {
  let resp;
  try {
    resp = await fetch(url, options);
  } catch (err) {
    throw new Error('无法连接后端：请确认应用已启动且静态资源配置生效');
  } 
  if (!resp.ok) throw new Error('请求失败：HTTP ' + resp.status);
  const body = await resp.json();
  if (body.code !== 200) throw new Error(body.message || ('业务错误 code=' + body.code));
  return body.data;
}

/* ISO 时间 "2026-09-26T13:05:34.571287" -> "09-26 13:05"；非法值返回空串 */
function formatTime(iso) {
  if (!iso) return '';
  const d = new Date(iso);
  if (Number.isNaN(d.getTime())) return '';
  const p = (n) => String(n).padStart(2, '0');
  return p(d.getMonth() + 1) + '-' + p(d.getDate()) + ' ' + p(d.getHours()) + ':' + p(d.getMinutes());
}

/* 渲染前转义，防止标题/消息内容中的 HTML 被当作标签执行（XSS 防护） */
function escapeHtml(text) {
  // 五个字符的实体转义，覆盖 & < > " '
  return String(text ?? '')
    .replaceAll('&', '&amp;')
    .replaceAll('<', '&lt;')
    .replaceAll('>', '&gt;')
    .replaceAll('"', '&quot;')
    .replaceAll("'", '&#39;');
}

/* 顶部 toast 提示，2.6 秒后自动消失 */
function toast(message) {
  const el = document.getElementById('toast');
  el.textContent = message;
  el.hidden = false;
  clearTimeout(toast._timer);
  toast._timer = setTimeout(() => { el.hidden = true; }, 2600);
}

/* ---------- 渲染 ---------- */

/* 侧栏会话列表：title 为 null 的历史数据兜底显示“未命名会话” */
function renderSessions() {
  const list = document.getElementById('session-list');
  if (state.sessions.length === 0) {
    list.innerHTML = '<div class="session-empty">还没有会话<br>点上方「新建会话」开始</div>';
    return;
  }
  list.innerHTML = state.sessions.map((s) => (
    '<button class="session-item' + (s.id === state.currentId ? ' active' : '') + '" '
    + 'data-id="' + escapeHtml(s.id) + '" type="button">'
    + '<span class="session-title">' + escapeHtml(s.title || '未命名会话') + '</span>'
    + '<span class="session-time">' + escapeHtml(formatTime(s.createTime) || '刚刚') + '</span>'
    + '</button>'
  )).join('');
}

/* 空态文案：区分“未选会话”和“会话内还没有消息” */
function renderEmptyState(greeting, hint) {
  document.getElementById('empty-state').hidden = false;
  document.getElementById('message-list').hidden = true;
  document.getElementById('empty-greeting').textContent = greeting;
  document.getElementById('empty-hint').textContent = hint;
}

/* 消息流：user 右侧浅色块，assistant 左侧全文，其他 role 值按助手样式兜底 */
function renderMessages(histories) {
  const body = document.getElementById('chat-body');
  const list = document.getElementById('message-list');
  if (!histories.length) {
    renderEmptyState('这个会话还没有消息', '对话能力接入后，这里将展示完整的对话历史。');
    return;
  }
  document.getElementById('empty-state').hidden = true;
  list.hidden = false;
  list.innerHTML = histories.map((h) => {
    const isUser = h.role === 'user';
    const roleLabel = isUser ? '用户' : (h.role === 'assistant' ? '助手' : String(h.role || '助手'));
    return '<div class="msg ' + (isUser ? 'user' : 'assistant') + '">'
      + '<div class="msg-meta">' + roleLabel + ' · ' + escapeHtml(formatTime(h.createTime)) + '</div>'
      + '<div class="bubble">' + escapeHtml(h.content) + '</div>'
      + '</div>';
  }).join('');
  body.scrollTop = 0;
}

/* ---------- 会话选择 ---------- */

/* 点选会话：更新头部标题与状态徽标，再拉取并渲染历史消息 */
async function selectSession(id) {
  state.currentId = id;
  renderSessions();
  const session = state.sessions.find((s) => s.id === id);
  document.getElementById('chat-title').textContent = session ? (session.title || '未命名会话') : '未命名会话';
  const statusEl = document.getElementById('chat-status');
  statusEl.hidden = !session || !session.status;
  statusEl.textContent = session ? (session.status || '') : '';
  statusEl.dataset.status = session ? (session.status || '') : '';
  try {
    const data = await api('/demo04/history?sessionId=' + encodeURIComponent(id));
    renderMessages((data && data.histories) || []);
  } catch (err) {
    renderMessages([]);
    toast(err.message);
  }
}

/* ---------- 新建会话（模态） ---------- */

function openModal() {
  document.getElementById('modal-mask').hidden = false;
  const input = document.getElementById('modal-input');
  input.value = '';
  input.focus();
}

function closeModal() {
  document.getElementById('modal-mask').hidden = true;
}

/* 创建：POST 只返回 sessionId，本地补全对象插入列表头部并选中 */
async function createSession() {
  const input = document.getElementById('modal-input');
  const title = input.value.trim();
  if (!title) {
    toast('请先输入会话名称');
    return;
  }
  try {
    const id = await api('/demo04/sessions', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ title: title }),
    });
    state.sessions.unshift({ id: id, title: title, status: 'running', createTime: null });
    closeModal();
    renderSessions();
    await selectSession(id);
    toast('会话已创建');
  } catch (err) {
    toast(err.message);
  }
}

/* ---------- 事件绑定与启动 ---------- */

function bindEvents() {
  document.getElementById('btn-new-session').addEventListener('click', openModal);

  document.getElementById('btn-toggle').addEventListener('click', () => {
    document.querySelector('.app').classList.toggle('side-collapsed');
  });

  /* 事件委托：列表项由 innerHTML 生成，统一在容器上接点击 */
  document.getElementById('session-list').addEventListener('click', (e) => {
    const item = e.target.closest('.session-item');
    if (item) selectSession(item.dataset.id);
  });

  /* 模态：确认 / 取消 / 遮罩点击 / Esc 关闭 */
  document.getElementById('modal-confirm').addEventListener('click', createSession);
  document.getElementById('modal-cancel').addEventListener('click', closeModal);
  document.getElementById('modal-mask').addEventListener('click', (e) => {
    if (e.target === e.currentTarget) closeModal();
  });
  document.addEventListener('keydown', (e) => {
    if (e.key === 'Escape' && !document.getElementById('modal-mask').hidden) closeModal();
  });

  /* 模态输入框回车 = 创建 */
  document.getElementById('modal-input').addEventListener('keydown', (e) => {
    if (e.key === 'Enter') createSession();
  });
}

async function init() {
  bindEvents();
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
