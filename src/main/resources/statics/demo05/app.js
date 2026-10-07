/**
 * 对话页逻辑（demo05 平台首页）。
 * 接口契约唯一锚点在 shared/api.js 头部注释块；数据源开关（MOCK）也在那里。
 * 机器人管理在独立页 robots/（左侧导航「机器人」）；本页只负责：选机器人 → 会话 → 流式对话。
 */

// ---------- state（单一来源，渲染函数只读这里） ----------
const state = {
  robotId: null,              // 当前选中机器人（来自服务端列表，无机器人时为 null）
  robots: [],                 // 侧栏下拉数据 [{id, name, createTime}]（GET /robots 响应形态）
  sessions: [],               // [{id, robotId, title, createTime, messages: [...]}]，本地暂存
  activeSessionId: null,
  generating: false,          // 当前是否正在接收流
  abortCtrl: null,            // 中断当前流用（apiStream 返回值）
  autoScroll: true,           // 常规设置：回复时自动滚动
};

// ---------- 本地持久化（会话端点未实现，会话暂存 localStorage） ----------
const LS_SESSIONS = 'demo05.sessions';
const LS_AUTOSCROLL = 'demo05.autoscroll';

function saveLocal() {
  localStorage.setItem(LS_SESSIONS, JSON.stringify(state.sessions));
  localStorage.setItem(LS_AUTOSCROLL, JSON.stringify(state.autoScroll));
}

function loadLocal() {
  try { state.sessions = JSON.parse(localStorage.getItem(LS_SESSIONS)) || []; } catch { state.sessions = []; }
  try { state.autoScroll = JSON.parse(localStorage.getItem(LS_AUTOSCROLL)) !== false; } catch { state.autoScroll = true; }
}

// ---------- 渲染层（只读 state） ----------
const $ = (id) => document.getElementById(id);

function renderSidebar() {
  // 机器人下拉：来自 GET /robots（服务端分页接口，这里拉第一页大页供下拉用）
  const sel = $('robot-select');
  sel.innerHTML = '';
  if (state.robots.length === 0) {
    const opt = document.createElement('option');
    opt.textContent = '暂无机器人';
    opt.disabled = true;
    opt.selected = true;
    sel.appendChild(opt);
  }
  for (const r of state.robots) {
    const opt = document.createElement('option');
    opt.value = r.id;
    opt.textContent = r.name;
    if (r.id === state.robotId) opt.selected = true;
    sel.appendChild(opt);
  }

  // 头部显示当前机器人名
  const current = state.robots.find(r => r.id === state.robotId);
  $('header-robot-name').textContent = current ? current.name : '';

  // 会话列表
  const list = $('session-list');
  list.innerHTML = '';
  const sessions = state.sessions.filter(s => s.robotId === state.robotId);
  if (sessions.length === 0) {
    const empty = document.createElement('div');
    empty.className = 'session-empty';
    empty.textContent = '暂无会话';
    list.appendChild(empty);
    return;
  }
  for (const s of sessions) {
    const item = document.createElement('div');
    item.className = 'session-item' + (s.id === state.activeSessionId ? ' active' : '');
    item.textContent = s.title;
    const time = document.createElement('span');
    time.className = 'session-time';
    time.textContent = formatTime(s.createTime);
    item.appendChild(time);
    item.onclick = () => switchSession(s.id);
    list.appendChild(item);
  }
}

function renderChat() {
  const list = $('chat-list');
  list.innerHTML = '';
  const session = activeSession();
  if (!session || session.messages.length === 0) {
    list.innerHTML = `
      <div class="welcome">
        <h1 class="welcome-title">有什么可以帮你？</h1>
        <p class="welcome-sub">在左侧选一台机器人开始对话；没有合适的？去「机器人」页创建一台</p>
      </div>`;
    return;
  }
  for (const m of session.messages) {
    if (m.role === 'user') appendUserBubble(m.text);
    else if (m.role === 'assistant') appendAssistantBubble(m.text, false);
    else if (m.role === 'notify') appendNotifyBar(m.text);
    else if (m.role === 'error') appendErrorBar(m.text);
    else if (m.role === 'tool') appendNotifyBar(`🔧 ${m.text}`);
  }
  scrollBottom();
}

function appendUserBubble(text) {
  $('chat-list').appendChild(bubble('msg-user', text));
}

// 流式气泡：streaming=true 时带光标；持续追加用 el.textContent +=
function appendAssistantBubble(text, streaming) {
  const el = bubble('msg-assistant', text);
  if (streaming) el.classList.add('streaming');
  $('chat-list').appendChild(el);
  scrollBottom();
  return el.querySelector('.msg-bubble');
}

function appendNotifyBar(text) {
  const el = document.createElement('div');
  el.className = 'msg-notify';
  el.textContent = text;
  $('chat-list').appendChild(el);
  scrollBottom();
}

function appendErrorBar(text) {
  const el = document.createElement('div');
  el.className = 'msg-error';
  el.textContent = text;
  $('chat-list').appendChild(el);
  scrollBottom();
}

function bubble(roleClass, text) {
  const wrap = document.createElement('div');
  wrap.className = 'msg ' + roleClass;
  const body = document.createElement('div');
  body.className = 'msg-bubble';
  body.textContent = text;
  wrap.appendChild(body);
  return wrap;
}

function scrollBottom() {
  if (!state.autoScroll) return;  // 常规设置可关自动滚动
  const sc = $('chat-scroll');
  sc.scrollTop = sc.scrollHeight;
}

function formatTime(t) {
  if (!t) return '';
  const d = new Date(t);
  if (isNaN(d)) return '';
  return `${d.getMonth() + 1}/${d.getDate()} ${String(d.getHours()).padStart(2, '0')}:${String(d.getMinutes()).padStart(2, '0')}`;
}

// ---------- 业务动作 ----------
function activeSession() {
  return state.sessions.find(s => s.id === state.activeSessionId) || null;
}

function switchSession(id) {
  if (state.generating) state.abortCtrl?.abort();  // 切会话前先断开旧流
  state.activeSessionId = id;
  state.generating = false;
  renderSidebar();
  renderChat();
}

function newSession() {
  if (!state.robotId) return;                      // 没有机器人不建会话
  if (state.generating) state.abortCtrl?.abort();
  const session = {
    id: crypto.randomUUID(),          // 后端无创建端点，前端生成
    robotId: state.robotId,
    title: '新会话',
    createTime: new Date().toISOString(),
    messages: [],
  };
  state.sessions.unshift(session);
  state.activeSessionId = session.id;
  state.generating = false;
  saveLocal();
  renderSidebar();
  renderChat();
  $('chat-input').focus();
}

// 拉机器人列表（下拉用）：拉第一页 100 条，够侧栏展示；分页管理在 robots/ 页
async function refreshRobots() {
  try {
    const resp = await apiRobots(1, 100);
    state.robots = resp.robots || [];
    // 当前选中机器人不在列表（被删/翻页）时回落到第一台
    if (!state.robots.some(r => r.id === state.robotId)) {
      state.robotId = state.robots[0]?.id || null;
      state.activeSessionId = null;
    }
    renderSidebar();
  } catch (err) {
    console.warn('[demo05] 拉取机器人列表失败：', err.message);
  }
}

async function sendMessage() {
  const input = $('chat-input');
  const text = input.value.trim();
  if (!text || state.generating) return;
  if (!state.robotId) {
    alert('请先在左侧选择机器人；还没有机器人？去左侧导航「机器人」页创建');
    return;
  }
  if (!state.activeSessionId) newSession();

  const session = activeSession();
  input.value = '';
  autosize(input);

  // 首条消息作会话标题
  if (session.messages.length === 0) session.title = text.slice(0, 20);

  // 用户消息本地渲染（后端流里没有 user 帧）
  session.messages.push({role: 'user', text});
  appendUserBubble(text);
  scrollBottom();
  renderSidebar();

  state.generating = true;
  setSendDisabled(true);
  let bubbleEl = appendAssistantBubble('', true);
  let acc = '';

  try {
    // ① 先拿 runId，再 ② 开流消费回复（mock 轨 apiStream 内部是假流式器）
    const runId = await apiChat(state.robotId, session.id, text);
    const ctrl = apiStream(state.robotId, session.id, runId, {
      onChunk(type, data) {
        if (type === 'assistant') {
          acc += data;
          bubbleEl.textContent = acc;
          scrollBottom();
        } else if (type === 'tool' || type === 'tool_call') {
          // 工具帧以通知条呈现；通知条插在当前气泡之后，正文必须另起新气泡——
          // 否则后续文本继续长进通知条上方的旧气泡，视觉流序错乱
          appendNotifyBar(`🔧 ${type === 'tool_call' ? '调用 ' : ''}${data}`);
          if (acc) session.messages.push({role: 'assistant', text: acc});
          acc = '';
          bubbleEl = appendAssistantBubble('', true);
        } else {
          appendNotifyBar(data);
        }
      },
      onClose(err) {
        bubbleEl.classList.remove('streaming');
        if (acc) session.messages.push({role: 'assistant', text: acc});
        if (err) {
          const msg = `连接中断：${err.message}`;
          session.messages.push({role: 'error', text: msg});
          appendErrorBar(msg);
        }
      },
    });
    state.abortCtrl = ctrl;
  } catch (err) {
    if (err.name !== 'AbortError') {
      bubbleEl.classList.remove('streaming');
      const msg = `请求失败：${err.message}`;
      session.messages.push({role: 'error', text: msg});
      appendErrorBar(msg);
    }
  } finally {
    state.generating = false;
    setSendDisabled(false);
  }
}

function setSendDisabled(disabled) {
  $('btn-send').disabled = disabled;
}

// ---------- 事件绑定与初始化 ----------
function autosize(ta) {
  ta.style.height = 'auto';
  ta.style.height = Math.min(ta.scrollHeight, 160) + 'px';
}

function bindEvents() {
  $('btn-send').onclick = sendMessage;
  $('btn-new-session').onclick = newSession;
  $('robot-select').onchange = (e) => {
    state.robotId = e.target.value;
    state.activeSessionId = null;   // 切机器人回到空屏，等选/建会话
    renderSidebar();
    renderChat();
  };
  const input = $('chat-input');
  input.addEventListener('keydown', (e) => {
    if (e.key === 'Enter' && !e.shiftKey) {
      e.preventDefault();
      sendMessage();
    }
  });
  input.addEventListener('input', () => autosize(input));

  // 设置弹窗（只剩常规设置）
  $('btn-settings').onclick = openSettings;
  $('btn-settings-close').onclick = closeSettings;
  $('settings-mask').onclick = (e) => { if (e.target === $('settings-mask')) closeSettings(); };
  $('setting-autoscroll').onchange = (e) => { state.autoScroll = e.target.checked; saveLocal(); };
  $('btn-clear-session').onclick = () => {
    const s = activeSession();
    if (!s) return;
    if (!confirm('清空当前会话的全部消息？')) return;
    s.messages = [];
    s.title = '新会话';
    saveLocal();
    renderChat();
    renderSidebar();
  };
  $('btn-clear-local').onclick = () => {
    if (!confirm('清空本地缓存的会话记录与设置？')) return;
    localStorage.removeItem(LS_SESSIONS);
    localStorage.removeItem(LS_AUTOSCROLL);
    location.reload();
  };
}

function openSettings() {
  $('settings-mask').classList.remove('hidden');
  $('setting-autoscroll').checked = state.autoScroll;
}

function closeSettings() {
  $('settings-mask').classList.add('hidden');
}

async function init() {
  bindEvents();
  loadLocal();

  // 机器人列表（mock 轨来自 shared/mock.js；真实轨走 GET /robots，见 api.js 契约块）
  await refreshRobots();

  // 机器人管理页「对话」按钮带 ?robot=<id> 跳入：优先选中它（列表里没有就忽略）
  const urlRobot = new URLSearchParams(location.search).get('robot');
  if (urlRobot && state.robots.some(r => r.id === urlRobot)) {
    state.robotId = urlRobot;
    state.activeSessionId = null;
  }

  // 会话端点（真实轨 service 返回 null）——继续本地暂存，落地后 apiSessions 返回数据自动切换
  try {
    const resp = await apiSessions(state.robotId);
    if (resp?.sessions?.length) {
      state.sessions = resp.sessions.map(s => ({...s, robotId: state.robotId, messages: []}));
    }
  } catch { /* 会话端点不可用，静默用本地会话 */ }

  renderSidebar();
  renderChat();
}

init();
