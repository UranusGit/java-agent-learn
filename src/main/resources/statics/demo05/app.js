/**
 * ============================ 后端契约 ============================
 * 后端包：demo.demo05.platform（单工程，端口 8081，全部端点前缀 /demo05/platform）
 *
 * POST /chat                       body: {robotId, sessionId, message}
 *   -> 响应体是纯文本 runId（Mono<String>，无 JSON 包装）
 *   -> 后端立即返回 runId 并在后台订阅 LLM 流式输出，chunk 逐条写 Redis Stream
 *
 * GET /stream?robotId&sessionId&runId&afterId   （SSE）
 *   -> Flux<ServerSentEvent<AgentEvent>>，每帧：event: <type> + data: {"id","type","data"}
 *      - id     = Redis Stream 条目 ID（用作断线重连的 afterId 游标）
 *      - type   = user | assistant | tool | tool_call | notify（后端枚举 TypeContent）
 *      - data   = chunk 文本本身（不是 JSON）；notify 帧的 data == "##END##" 为结束哨兵
 *   -> 结束哨兵在服务端被 takeUntil 过滤，前端看到的就是「流自然关闭」
 *   -> afterId 传流内最近一帧的 id 可断点续读；首次连接传空串（ReadOffset.from("0")）
 *   -> key 10 分钟过期，重连超时后端无流可读 = 挂起（当前后端无超时帧，属已知待完善点）
 *
 * GET /robots      -> {robots: [{id, name, createTime}]}   （RobotService 尚未实现，返回 null）
 * GET /robot?robotId           -> {id, name, prompt, createTime}（同上未实现）
 * GET /models      -> {models: ["id", ...] 或 [{id, name}]}（模型下拉选项，尚未实现，前端本地兜底）
 * GET /sessions?robotId        -> {sessions: [{id, title, createTime}]}（SessionService 尚未实现，返回 null）
 * GET /session?robotId&sessionId -> SessionDetail（空类，尚未实现）
 *
 * 状态机/特殊情况：
 *  - 没有会话创建端点：sessionId 由前端生成（crypto.randomUUID），会话列表暂存前端 state，
 *    待 SessionService 落地后改为 GET /sessions 拉取
 *  - robots 未实现：机器人下拉兜底为内置项「test」（ChatService.getSystem 有该分支，喵语气）
 *  - user 消息不进流（只有 assistant chunk 入 Redis），用户气泡由前端本地渲染
 *  - 流异常关闭（非 END）时显示错误条；同一轮内禁止重复发送
 * ================================================================
 */

// ---------- state（单一来源，渲染函数只读这里） ----------
const state = {
  robotId: 'test',
  robots: [],                 // [{id, name, prompt?, createTime}]，后端未实现时为本地兜底列表
  sessions: [],               // [{id, title, createTime, messages: [{role, text}]}]
  activeSessionId: null,
  generating: false,          // 当前是否正在接收流
  abortCtrl: null,            // 中断当前 SSE 流用
  autoScroll: true,           // 常规设置：回复时自动滚动
  modelOptions: [],           // 模型下拉选项，来自外部接口 /models（未实现时本地兜底）
};

// ---------- 本地持久化（机器人管理接口未落地前，配置暂存 localStorage） ----------
const LS_ROBOTS = 'demo05.robots';
const LS_SESSIONS = 'demo05.sessions';
const LS_AUTOSCROLL = 'demo05.autoscroll';

function saveLocal() {
  // 只持久化本地新建/编辑过的机器人（带 local 标记）；后端列表落地后不回写
  const localRobots = state.robots.filter(r => r.local);
  localStorage.setItem(LS_ROBOTS, JSON.stringify(localRobots));
  localStorage.setItem(LS_SESSIONS, JSON.stringify(state.sessions));
  localStorage.setItem(LS_AUTOSCROLL, JSON.stringify(state.autoScroll));
}

function loadLocal() {
  try { state.sessions = JSON.parse(localStorage.getItem(LS_SESSIONS)) || []; } catch { state.sessions = []; }
  try { state.autoScroll = JSON.parse(localStorage.getItem(LS_AUTOSCROLL)) !== false; } catch { state.autoScroll = true; }
  let localRobots = [];
  try { localRobots = JSON.parse(localStorage.getItem(LS_ROBOTS)) || []; } catch { localRobots = []; }
  return localRobots;
}

// ---------- api 层（每个端点一个函数） ----------
const API_BASE = '/demo05/platform';

async function apiRobots() {
  return fetchJson(`${API_BASE}/robots`);
}

async function apiSessions(robotId) {
  return fetchJson(`${API_BASE}/sessions?robotId=${encodeURIComponent(robotId)}`);
}

// 响应体是纯文本 runId，不走 fetchJson
async function apiChat(robotId, sessionId, message) {  const resp = await fetch(`${API_BASE}/chat`, {
    method: 'POST',
    headers: {'Content-Type': 'application/json'},
    body: JSON.stringify({robotId, sessionId, message}),
  });
  if (!resp.ok) throw new Error(`chat ${resp.status}`);
  return (await resp.text()).trim();
}

// SSE 用 fetch + ReadableStream 手动解析（不用 EventSource：要带参、要可 abort）
async function apiStream(robotId, sessionId, runId, {onChunk, onNotify, onClose}) {
  const ctrl = new AbortController();
  state.abortCtrl = ctrl;
  const url = `${API_BASE}/stream?robotId=${encodeURIComponent(robotId)}`
    + `&sessionId=${encodeURIComponent(sessionId)}`
    + `&runId=${encodeURIComponent(runId)}&afterId=`;
  const resp = await fetch(url, {signal: ctrl.signal});
  if (!resp.ok || !resp.body) throw new Error(`stream ${resp.status}`);

  const reader = resp.body.getReader();
  const decoder = new TextDecoder();
  let buf = '';
  // 后端经 Redis Stream 转发，帧边界可能被网络分包打散，必须攒够 \n\n 再切
  while (true) {
    const {done, value} = await reader.read();
    if (done) break;
    buf += decoder.decode(value, {stream: true});
    let idx;
    while ((idx = buf.indexOf('\n\n')) !== -1) {
      const frame = buf.slice(0, idx);
      buf = buf.slice(idx + 2);
      const parsed = parseSseFrame(frame);
      if (!parsed) continue;
      if (parsed.data === '##END##') {  // 结束哨兵（理论上已被服务端过滤，双保险）
        onClose();
        ctrl.abort();
        return;
      }
      if (parsed.event === 'notify') onNotify(parsed.data);
      else onChunk(parsed.event, parsed.data, parsed.id);
    }
  }
  onClose();
}

// 解析单帧：剥 "data: " 前缀 + JSON.parse（AgentEvent record 序列化后是 {"id","type","data"}）
function parseSseFrame(frame) {
  let event = 'message';
  let dataLine = '';
  for (const line of frame.split('\n')) {
    if (line.startsWith('event:')) event = line.slice(6).trim();
    else if (line.startsWith('data:')) dataLine = line.slice(5).trim();
  }
  if (!dataLine) return null;
  try {
    const obj = JSON.parse(dataLine);
    return {event: event === 'message' ? obj.type : event, data: obj.data, id: obj.id};
  } catch {
    return null;
  }
}

async function fetchJson(url) {
  const resp = await fetch(url);
  if (!resp.ok) throw new Error(`${url} ${resp.status}`);
  return resp.json();
}

// 模型列表走外部接口；响应体预期 {models: [{id, name}]} 或 {models: ["id", ...]}
// 端点尚未实现时静默兜底为本地默认列表
async function apiModels() {
  return fetchJson(`${API_BASE}/models`);
}

// ---------- 渲染层（只读 state） ----------
const $ = (id) => document.getElementById(id);

function renderSidebar() {
  // 机器人下拉
  const sel = $('robot-select');
  sel.innerHTML = '';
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
        <p class="welcome-sub">选择左侧机器人，输入消息开始对话</p>
      </div>`;
    return;
  }
  for (const m of session.messages) {
    if (m.role === 'user') appendUserBubble(m.text);
    else if (m.role === 'assistant') appendAssistantBubble(m.text, false);
    else if (m.role === 'notify') appendNotifyBar(m.text);
    else if (m.role === 'error') appendErrorBar(m.text);
  }
  scrollBottom();
}

function appendUserBubble(text) {
  $('chat-list').appendChild(bubble('msg-user', text));
}

// 流式气泡：streaming=true 时带光标；持续追加 text 用 el.textContent +=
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

async function sendMessage() {
  const input = $('chat-input');
  const text = input.value.trim();
  if (!text || state.generating) return;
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
  const bubbleEl = appendAssistantBubble('', true);
  let acc = '';

  try {
    // ① 先拿 runId，再 ② 开 SSE 消费 Redis 里积累的 chunk
    const runId = await apiChat(state.robotId, session.id, text);
    await apiStream(state.robotId, session.id, runId, {
      onChunk(type, data) {
        if (type !== 'assistant') {  // tool/tool_call 帧暂以通知条呈现
          appendNotifyBar(`[${type}] ${data}`);
          return;
        }
        acc += data;
        bubbleEl.textContent = acc;
        scrollBottom();
      },
      onNotify(data) {
        session.messages.push({role: 'notify', text: data});
        appendNotifyBar(data);
      },
      onClose() {
        bubbleEl.classList.remove('streaming');
        session.messages.push({role: 'assistant', text: acc});
      },
    });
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

// ---------- 设置弹窗（数据驱动：加配置/加分组只改下面两个数组） ----------
// 弹窗左侧导航的分组清单；新增分组 = 加一项 + 在 index.html 加对应 tab-<key> 面板
const SETTINGS_SECTIONS = [
  {key: 'general', label: '常规设置'},
  {key: 'robots',  label: '机器人管理'},
  // 后续扩展示例：{key: 'model', label: '模型与生成'},
];

// 机器人卡片的字段清单（编辑页表单）；新增机器人配置项 = 加一项
const ROBOT_FIELDS = [
  {key: 'name',    label: '名称',       type: 'text',     placeholder: '机器人名称'},
  {key: 'model',   label: '模型',       type: 'select',   placeholder: '选择模型'},          // 选项来自外部接口（见 apiModels）
  {key: 'enabled', label: '是否启用',   type: 'boolean'},
  {key: 'prompt',  label: '系统提示词',  type: 'textarea', placeholder: 'System Prompt，留空则使用通用助手'},
  // 后续扩展示例：{key: 'temperature', label: '温度', type: 'number', placeholder: '0.7'},
];

// 机器人列表（表格）的列定义：表头 + 取值函数（后续加列只改这里）
const ROBOT_TABLE_COLS = [
  {label: 'ID',     get: r => r.id},
  {label: '名称',   get: r => r.name},
  {label: '模型',   get: r => r.model || '-'},
  {label: '是否启用', get: r => (r.enabled === false ? '否' : '是')},
  {label: '创建时间', get: r => formatTime(r.createTime)},
];

// 机器人管理面板的视图状态：list（表格）| edit（编辑页）| detail（详情页）
const robotView = {mode: 'list', robotId: null};

// 表格分页：可选每页条数（默认 10）与当前页
const robotPage = {size: 10, page: 1, sizeOptions: [10, 20, 50, 100]};

function openSettings() {
  $('settings-mask').classList.remove('hidden');
  renderSettingsNav();
  $('setting-autoscroll').checked = state.autoScroll;
}

function closeSettings() {
  $('settings-mask').classList.add('hidden');
}

// 左侧导航：按 SETTINGS_SECTIONS 生成页签，默认进第一组
function renderSettingsNav() {
  const nav = $('settings-nav');
  nav.querySelectorAll('.settings-tab').forEach(t => t.remove());
  for (const sec of SETTINGS_SECTIONS) {
    const btn = document.createElement('button');
    btn.className = 'settings-tab';
    btn.dataset.tab = sec.key;
    btn.textContent = sec.label;
    btn.onclick = () => switchSection(sec.key);
    nav.insertBefore(btn, $('btn-settings-close'));
  }
  switchSection(SETTINGS_SECTIONS[0].key);
}

function switchSection(key) {
  document.querySelectorAll('.settings-tab').forEach(t => t.classList.toggle('active', t.dataset.tab === key));
  for (const sec of SETTINGS_SECTIONS) {
    $(`tab-${sec.key}`).classList.toggle('hidden', sec.key !== key);
  }
  if (key === 'robots') renderRobotManage();
}

// 机器人管理面板：三视图调度（表格列表 / 编辑页 / 详情页）
function renderRobotManage() {
  const list = $('robot-manage-list');
  list.innerHTML = '';
  const isList = robotView.mode === 'list';
  $('btn-robot-add').classList.toggle('hidden', !isList);
  $('robot-note').classList.toggle('hidden', !isList);
  if (robotView.mode === 'edit') return renderRobotEdit(list);
  if (robotView.mode === 'detail') return renderRobotDetail(list);
  renderRobotTable(list);
}

// 视图一：普通表格（ID/名称/模型/配置版本/时间/操作），行内「详情」「编辑」进对应页面；带分页（默认每页 10 条）
function renderRobotTable(list) {
  // 分页切片；切换条数/删数据后页码越界时回退
  const total = state.robots.length;
  const pages = Math.max(1, Math.ceil(total / robotPage.size));
  if (robotPage.page > pages) robotPage.page = pages;
  const start = (robotPage.page - 1) * robotPage.size;
  const rows = state.robots.slice(start, start + robotPage.size);

  const table = document.createElement('table');
  table.className = 'robot-table';

  const thead = document.createElement('thead');
  const hrow = document.createElement('tr');
  for (const col of ROBOT_TABLE_COLS) {
    const th = document.createElement('th');
    th.textContent = col.label;
    hrow.appendChild(th);
  }
  const thOp = document.createElement('th');
  thOp.textContent = '操作';
  hrow.appendChild(thOp);
  thead.appendChild(hrow);
  table.appendChild(thead);

  const tbody = document.createElement('tbody');
  for (const r of rows) {
    const tr = document.createElement('tr');
    for (const col of ROBOT_TABLE_COLS) {
      const td = document.createElement('td');
      td.textContent = col.get(r) || '-';
      tr.appendChild(td);
    }
    const tdOp = document.createElement('td');
    tdOp.className = 'robot-table-op';
    const detail = document.createElement('button');
    detail.textContent = '详情';
    detail.onclick = () => { robotView.mode = 'detail'; robotView.robotId = r.id; renderRobotManage(); };
    const edit = document.createElement('button');
    edit.textContent = '编辑';
    edit.onclick = () => { robotView.mode = 'edit'; robotView.robotId = r.id; renderRobotManage(); };
    const del = document.createElement('button');
    del.className = 'btn-del';
    del.textContent = '删除';
    del.onclick = () => {
      if (state.robots.length <= 1) return;   // 至少保留一个机器人
      if (!confirm(`删除机器人「${r.name}」？其本地会话记录将一并清除`)) return;
      state.robots = state.robots.filter(x => x.id !== r.id);
      state.sessions = state.sessions.filter(s => s.robotId !== r.id);
      if (state.robotId === r.id) {
        state.robotId = state.robots[0].id;
        state.activeSessionId = null;
        renderChat();
      }
      saveLocal();
      renderSidebar();
      renderRobotManage();
    };
    tdOp.appendChild(detail);
    tdOp.appendChild(edit);
    tdOp.appendChild(del);
    tr.appendChild(tdOp);
    tbody.appendChild(tr);
  }
  table.appendChild(tbody);
  list.appendChild(table);

  // 分页条：共 N 条 · 每页条数(10/20/50/100) · 上一页/页码/下一页
  const foot = document.createElement('div');
  foot.className = 'robot-table-foot';

  const totalEl = document.createElement('span');
  totalEl.className = 'robot-page-total';
  totalEl.textContent = `共 ${total} 条`;
  foot.appendChild(totalEl);

  const sizeWrap = document.createElement('label');
  sizeWrap.className = 'robot-page-size';
  sizeWrap.textContent = '每页';
  const sizeSel = document.createElement('select');
  for (const n of robotPage.sizeOptions) {
    const opt = document.createElement('option');
    opt.value = n;
    opt.textContent = n;
    if (n === robotPage.size) opt.selected = true;
    sizeSel.appendChild(opt);
  }
  sizeSel.onchange = () => { robotPage.size = Number(sizeSel.value); robotPage.page = 1; renderRobotManage(); };
  sizeWrap.appendChild(sizeSel);
  sizeWrap.appendChild(document.createTextNode('条'));
  foot.appendChild(sizeWrap);

  const pager = document.createElement('div');
  pager.className = 'robot-pager';
  const prev = document.createElement('button');
  prev.textContent = '‹';
  prev.disabled = robotPage.page <= 1;
  prev.onclick = () => { robotPage.page--; renderRobotManage(); };
  pager.appendChild(prev);
  for (let p = 1; p <= pages; p++) {
    const pg = document.createElement('button');
    pg.textContent = p;
    if (p === robotPage.page) pg.className = 'active';
    pg.onclick = () => { robotPage.page = p; renderRobotManage(); };
    pager.appendChild(pg);
  }
  const next = document.createElement('button');
  next.textContent = '›';
  next.disabled = robotPage.page >= pages;
  next.onclick = () => { robotPage.page++; renderRobotManage(); };
  pager.appendChild(next);
  foot.appendChild(pager);

  list.appendChild(foot);
}

// 编辑页/详情页共用的返回条
function backBar(list, title) {
  const bar = document.createElement('div');
  bar.className = 'robot-view-bar';
  const back = document.createElement('button');
  back.className = 'btn-back';
  back.textContent = '← 返回列表';
  back.onclick = () => { robotView.mode = 'list'; robotView.robotId = null; renderRobotManage(); };
  const titleEl = document.createElement('span');
  titleEl.className = 'robot-view-title';
  titleEl.textContent = title;
  bar.appendChild(back);
  bar.appendChild(titleEl);
  list.appendChild(bar);
}

// 视图二：编辑页——按 ROBOT_FIELDS 渲染表单，保存回 state + localStorage
function renderRobotEdit(list) {
  $('btn-robot-add').classList.add('hidden');
  const r = state.robots.find(x => x.id === robotView.robotId);
  if (!r) { robotView.mode = 'list'; return renderRobotManage(); }
  backBar(list, `编辑机器人 · ${r.name}`);

  const card = document.createElement('div');
  card.className = 'robot-manage-item';
  const inputs = {};
  for (const f of ROBOT_FIELDS) {
    const row = document.createElement('div');
    row.className = 'robot-field-row';
    const label = document.createElement('span');
    label.className = 'robot-field-label';
    label.textContent = f.label;
    row.appendChild(label);

    if (f.type === 'textarea') {
      const ta = document.createElement('textarea');
      ta.className = 'robot-prompt';
      ta.value = r[f.key] || '';
      ta.placeholder = f.placeholder;
      inputs[f.key] = ta;
      row.appendChild(ta);
    } else if (f.type === 'select') {
      // 下拉：选项来自外部接口拉到的 state.modelOptions
      const sel = document.createElement('select');
      sel.className = 'robot-field';
      for (const m of state.modelOptions) {
        const opt = document.createElement('option');
        opt.value = m;
        opt.textContent = m;
        if (r[f.key] === m) opt.selected = true;
        sel.appendChild(opt);
      }
      inputs[f.key] = sel;
      row.appendChild(sel);
    } else if (f.type === 'boolean') {
      // 开关：checkbox（勾 = 启用）
      const cb = document.createElement('input');
      cb.type = 'checkbox';
      cb.className = 'robot-switch';
      cb.checked = r[f.key] !== false;
      inputs[f.key] = cb;
      row.appendChild(cb);
    } else {
      const input = document.createElement('input');
      input.className = 'robot-field';
      input.type = f.type;
      input.value = r[f.key] ?? '';
      input.placeholder = f.placeholder;
      inputs[f.key] = input;
      row.appendChild(input);
    }
    card.appendChild(row);
  }

  const actions = document.createElement('div');
  actions.className = 'robot-actions';
  const save = document.createElement('button');
  save.textContent = '保存';
  save.onclick = () => {
    // ★ 适配：本地编辑持久化；后端机器人 CRUD 落地后改为调接口
    for (const f of ROBOT_FIELDS) {
      const v = inputs[f.key].value;
      if (f.type === 'boolean') r[f.key] = inputs[f.key].checked;
      else if (f.type === 'number') r[f.key] = Number(v);
      else r[f.key] = (v.trim ? v.trim() : v);
    }
    if (!r.name) r.name = '未命名机器人';
    r.local = true;
    saveLocal();
    renderSidebar();
    if (r.id === state.robotId) $('header-robot-name').textContent = r.name;
    robotView.mode = 'list';   // 保存后回表格
    renderRobotManage();
  };
  actions.appendChild(save);
  card.appendChild(actions);
  list.appendChild(card);
}

// 视图三：详情页——全字段只读展示
function renderRobotDetail(list) {
  $('btn-robot-add').classList.add('hidden');
  const r = state.robots.find(x => x.id === robotView.robotId);
  if (!r) { robotView.mode = 'list'; return renderRobotManage(); }
  backBar(list, `机器人详情 · ${r.name}`);

  const card = document.createElement('div');
  card.className = 'robot-manage-item';
  for (const f of ROBOT_FIELDS) {
    const row = document.createElement('div');
    row.className = 'robot-field-row';
    const label = document.createElement('span');
    label.className = 'robot-field-label';
    label.textContent = f.label;
    const val = document.createElement('span');
    val.className = 'robot-field-value';
    val.textContent = f.type === 'boolean' ? (r[f.key] === false ? '否' : '是') : (r[f.key] || '-');
    row.appendChild(label);
    row.appendChild(val);
    card.appendChild(row);
  }
  list.appendChild(card);
}

function addRobot() {
  const id = 'robot-' + crypto.randomUUID().slice(0, 8);
  // 新机器人按 ROBOT_FIELDS 初始化空值，后续加字段自动带上
  const robot = {model: state.modelOptions[0] || '', enabled: true, createTime: new Date().toISOString(), local: true};
  for (const f of ROBOT_FIELDS) if (robot[f.key] === undefined) robot[f.key] = f.type === 'number' ? null : (f.type === 'boolean' ? true : '');
  robot.name = '新机器人';
  // 新建后直接进编辑页，填完保存回表格
  state.robots.push(robot);
  saveLocal();
  renderSidebar();
  robotView.mode = 'edit';
  robotView.robotId = id;
  renderRobotManage();
}

function bindSettings() {
  $('btn-settings').onclick = openSettings;
  $('btn-settings-close').onclick = closeSettings;
  // 点遮罩空白处关闭（点弹窗本体不关）；页签切换由 renderSettingsNav 动态绑定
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
    if (!confirm('清空本地缓存的会话与机器人配置？')) return;
    localStorage.removeItem(LS_ROBOTS);
    localStorage.removeItem(LS_SESSIONS);
    localStorage.removeItem(LS_AUTOSCROLL);
    location.reload();
  };

  $('btn-robot-add').onclick = addRobot;
}

// ---------- 事件绑定与初始化 ----------
function autosize(ta) {
  ta.style.height = 'auto';
  ta.style.height = Math.min(ta.scrollHeight, 160) + 'px';
}

function bindEvents() {
  bindSettings();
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
}

async function init() {
  bindEvents();
  loadLocal();

  // robots 端点尚未实现（返回 null）——兜底内置项 + 本地新建的机器人；落地后自动换成真实列表
  state.robots = [{id: 'test', name: 'test（喵语气）'}];
  try {
    const resp = await apiRobots();
    if (resp?.robots?.length) state.robots = resp.robots;
  } catch { /* 未实现端点静默兜底 */ }
  state.robots.push(...loadLocal().filter(r => !state.robots.some(x => x.id === r.id)));
  state.robotId = state.robots[0].id;

  // 模型下拉选项：外部接口 /models，未实现时本地兜底
  state.modelOptions = ['deepseek-v4-flash'];
  try {
    const resp = await apiModels();
    if (Array.isArray(resp?.models) && resp.models.length) {
      // 兼容 [{id,name}] 与 ["id"] 两种形态
      state.modelOptions = resp.models.map(m => typeof m === 'string' ? m : m.id);
    }
  } catch { /* /models 未实现，静默兜底 */ }

  // sessions 端点尚未实现——用本地兜底；落地后改由 apiSessions 拉取
  try {
    const resp = await apiSessions(state.robotId);
    if (resp?.sessions?.length) {
      state.sessions = resp.sessions.map(s => ({...s, robotId: state.robotId, messages: []}));
    }
  } catch { /* 同上 */ }

  renderSidebar();
  renderChat();
}

init();
