/**
 * ============================ 后端契约 ============================
 * 后端包：demo.demo05.platform（单工程，端口 8081，全部端点前缀 /demo05/platform）
 *
 * —— 机器人（2026-10-06 已对接真实接口）——
 * POST /robot    body: {name, modelId, prompt}
 *   -> 响应体是纯文本 robotId（无 JSON 包装）；后端落库固定 enable=false
 * GET /robots?page&count
 *   -> {robots:[{id,name,createTime}], page, count, total}（服务端分页，createTime desc）
 *   -> ⚠ 后端当前声明为 @GetMapping + @RequestBody RobotsReq：浏览器 fetch 对 GET 请求会
 *      静默丢弃 body（fetch 规范如此），后端收到空 body 报 400。前端按 query 参数调用，
 *      后端改为 robots(@RequestParam int page, @RequestParam int count) 后即通。
 * GET /robot?robotId -> {id, name, prompt, createTime}（详情，不含 modelId/enable）
 *
 * —— 对话（未变）——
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
 * —— 尚未实现（前端已撤下对应 UI，后端补端点/字段后加回）——
 * - 机器人 update/delete：service 有方法但 controller 未暴露 → 「编辑」「删除」按钮已撤
 * - enable（是否启用）：不在任何 req/resp 契约 → 表格列/开关已撤
 * - /models 模型清单端点：无 → 模型下拉与 apiModels 已撤，创建表单改纯文本 modelId 输入
 * - modelId：创建入参有、详情响应无 → 列表/详情均不展示
 * - GET /sessions?robotId / GET /session：SessionService 返回 null（空响应体，resp.json() 抛错被
 *   静默捕获）→ 会话继续暂存 localStorage
 *
 * 状态机/特殊情况：
 *  - 机器人列表是前端唯一的服务端数据源（侧栏下拉与管理表格共用当前页数据）；
 *    会话列表仍为 localStorage 本地数据
 *  - 没有会话创建端点：sessionId 由前端生成（crypto.randomUUID）
 *  - user 消息不进流（只有 assistant chunk 入 Redis），用户气泡由前端本地渲染
 *  - 流异常关闭（非 END）时显示错误条；同一轮内禁止重复发送
 * ================================================================
 */

// ---------- state（单一来源，渲染函数只读这里） ----------
const state = {
  robotId: null,              // 当前选中机器人（来自服务端列表，无机器人时为 null）
  robots: [],                 // 当前页机器人 [{id, name, createTime}]，来自 GET /robots
  robotTotal: 0,              // 服务端机器人总数（分页条用）
  sessions: [],               // [{id, robotId, title, createTime, messages: [{role, text}]}]，本地暂存
  activeSessionId: null,
  generating: false,          // 当前是否正在接收流
  abortCtrl: null,            // 中断当前 SSE 流用
  autoScroll: true,           // 常规设置：回复时自动滚动
};

// ---------- 本地持久化（会话端点落地前，会话暂存 localStorage；机器人已改服务端） ----------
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

// ---------- api 层（每个端点一个函数） ----------
const API_BASE = '/demo05/platform';

// ★ 适配：机器人列表已对接服务端，分页参数走 query（见契约块 ⚠：后端需把 @RequestBody 改 @RequestParam）
async function apiRobots(page, count) {
  return fetchJson(`${API_BASE}/robots?page=${page}&count=${count}`);
}

// ★ 适配：机器人详情对接 GET /robot?robotId
async function apiRobotDetail(robotId) {
  return fetchJson(`${API_BASE}/robot?robotId=${encodeURIComponent(robotId)}`);
}

// ★ 适配：新建机器人对接 POST /robot；响应体是纯文本 robotId，不走 fetchJson
async function apiCreateRobot(name, modelId, prompt) {
  const resp = await fetch(`${API_BASE}/robot`, {
    method: 'POST',
    headers: {'Content-Type': 'application/json'},
    body: JSON.stringify({name, modelId, prompt}),
  });
  if (!resp.ok) throw new Error(`create robot ${resp.status}`);
  return (await resp.text()).trim();
}

async function apiSessions(robotId) {
  return fetchJson(`${API_BASE}/sessions?robotId=${encodeURIComponent(robotId)}`);
}

// 响应体是纯文本 runId，不走 fetchJson
async function apiChat(robotId, sessionId, message) {
  const resp = await fetch(`${API_BASE}/chat`, {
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

// ---------- 机器人列表刷新与服务端分页 ----------
// ★ 适配：拉取指定页机器人并同步 state；失败时保留旧数据只打 warn（GET /robots 改造前必 400，见契约块）
async function refreshRobots(page = robotPage.page) {
  try {
    const resp = await apiRobots(page, robotPage.size);
    state.robots = resp.robots || [];
    state.robotTotal = resp.total ?? state.robots.length;
    robotPage.page = resp.page || page;
    // 当前选中机器人不在本页列表（翻页走了/后端没这条）时，回落到本页第一个
    if (!state.robots.some(r => r.id === state.robotId)) {
      state.robotId = state.robots[0]?.id || null;
      state.activeSessionId = null;
    }
    renderSidebar();
  } catch (err) {
    console.warn('[demo05] 拉取机器人列表失败：', err.message);
  }
}

// 翻页动作：改页码 → 拉数据 → 重渲染管理面板
async function gotoRobotPage(p) {
  robotPage.page = p;
  await refreshRobots(p);
  renderRobotManage();
}

// ---------- 渲染层（只读 state） ----------
const $ = (id) => document.getElementById(id);

function renderSidebar() {
  // 机器人下拉：数据即管理表格当前页（单一数据源，见契约块「特殊情况」）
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
        <p class="welcome-sub">在「设置 → 机器人管理」创建机器人并选择，输入消息开始对话</p>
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

async function sendMessage() {
  const input = $('chat-input');
  const text = input.value.trim();
  if (!text || state.generating) return;
  if (!state.robotId) {
    alert('请先在「设置 → 机器人管理」创建并选择机器人');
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

// 机器人列表（表格）的列定义：表头 + 取值函数（后续加列只改这里）
// ★ 适配：列只保留 GET /robots 响应里真实存在的字段（modelId/enable 后端未返回，撤）
const ROBOT_TABLE_COLS = [
  {label: 'ID',     get: r => r.id},
  {label: '名称',   get: r => r.name},
  {label: '创建时间', get: r => formatTime(r.createTime)},
];

// 详情页字段清单（GET /robot 响应的镜像）；后端加字段 = 加一项
const ROBOT_DETAIL_FIELDS = [
  {key: 'id',         label: 'ID'},
  {key: 'name',       label: '名称'},
  {key: 'prompt',     label: '系统提示词'},
  {key: 'createTime', label: '创建时间', fmt: formatTime},
];

// 创建表单字段清单（POST /robot 入参 CreateRobotReq 的镜像：name/modelId/prompt）
const ROBOT_CREATE_FIELDS = [
  {key: 'name',    label: '名称',       type: 'text',     placeholder: '机器人名称'},
  {key: 'modelId', label: '模型 ID',    type: 'text',     placeholder: '如 deepseek-v4-flash，留空用平台默认'},
  {key: 'prompt',  label: '系统提示词',  type: 'textarea', placeholder: 'System Prompt，留空则使用通用助手'},
];

// 机器人管理面板的视图状态：list（表格）| create（新建表单）| detail（详情页）
const robotView = {mode: 'list', robotId: null};

// 表格分页：服务端分页（page/count 发给 GET /robots，total 由响应带回）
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
  if (key === 'robots') {
    renderRobotManage();
    // 列表视图下顺手刷新服务端数据（编辑表单/详情页打开时不刷，避免清掉用户正在填的内容）
    if (robotView.mode === 'list') refreshRobots().then(renderRobotManage);
  }
}

// 机器人管理面板：视图调度（表格列表 / 新建表单 / 详情页）
function renderRobotManage() {
  const list = $('robot-manage-list');
  list.innerHTML = '';
  const isList = robotView.mode === 'list';
  $('btn-robot-add').classList.toggle('hidden', !isList);
  $('robot-note').classList.toggle('hidden', !isList);
  if (robotView.mode === 'create') return renderRobotCreate(list);
  if (robotView.mode === 'detail') return renderRobotDetail(list);
  renderRobotTable(list);
}

// 视图一：表格列表（ID/名称/创建时间/操作），行内「详情」进详情页；分页由服务端完成
function renderRobotTable(list) {
  const total = state.robotTotal;
  const pages = Math.max(1, Math.ceil(total / robotPage.size));
  if (robotPage.page > pages) robotPage.page = pages;
  const rows = state.robots;  // 当前页数据已由服务端切好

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
    // ★ 适配：「编辑」「删除」按钮随 update/delete 端点一起撤（后端补端点后加回）
    tdOp.appendChild(detail);
    tr.appendChild(tdOp);
    tbody.appendChild(tr);
  }
  table.appendChild(tbody);
  list.appendChild(table);

  // 分页条：共 N 条 · 每页条数(10/20/50/100) · 上一页/页码/下一页（点击即拉服务端对应页）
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
  sizeSel.onchange = () => { robotPage.size = Number(sizeSel.value); gotoRobotPage(1); };
  sizeWrap.appendChild(sizeSel);
  sizeWrap.appendChild(document.createTextNode('条'));
  foot.appendChild(sizeWrap);

  const pager = document.createElement('div');
  pager.className = 'robot-pager';
  const prev = document.createElement('button');
  prev.textContent = '‹';
  prev.disabled = robotPage.page <= 1;
  prev.onclick = () => gotoRobotPage(robotPage.page - 1);
  pager.appendChild(prev);
  for (let p = 1; p <= pages; p++) {
    const pg = document.createElement('button');
    pg.textContent = p;
    if (p === robotPage.page) pg.className = 'active';
    pg.onclick = () => gotoRobotPage(p);
    pager.appendChild(pg);
  }
  const next = document.createElement('button');
  next.textContent = '›';
  next.disabled = robotPage.page >= pages;
  next.onclick = () => gotoRobotPage(robotPage.page + 1);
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

// 视图二：详情页——数据实时拉 GET /robot（不复用表格行，保证与后端一致）
async function renderRobotDetail(list) {
  $('btn-robot-add').classList.add('hidden');
  const rid = robotView.robotId;
  let r = null;
  try {
    r = await apiRobotDetail(rid);
  } catch { /* 下方展示错误 */ }
  // 等待期间用户点了返回/换了详情，丢弃这次渲染
  if (robotView.mode !== 'detail' || robotView.robotId !== rid) return;
  if (!r) {
    const errBar = document.createElement('div');
    errBar.className = 'setting-note';
    errBar.textContent = '详情加载失败（确认该机器人存在于库中、GET /robot 可用）';
    list.appendChild(errBar);
    return;
  }
  backBar(list, `机器人详情 · ${r.name}`);

  const card = document.createElement('div');
  card.className = 'robot-manage-item';
  for (const f of ROBOT_DETAIL_FIELDS) {
    const row = document.createElement('div');
    row.className = 'robot-field-row';
    const label = document.createElement('span');
    label.className = 'robot-field-label';
    label.textContent = f.label;
    const val = document.createElement('span');
    val.className = 'robot-field-value';
    val.textContent = f.fmt ? f.fmt(r[f.key]) : (r[f.key] || '-');
    row.appendChild(label);
    row.appendChild(val);
    card.appendChild(row);
  }
  list.appendChild(card);
}

// 视图三：新建表单——按 ROBOT_CREATE_FIELDS 渲染，提交走 POST /robot（成功即入库）
function renderRobotCreate(list) {
  $('btn-robot-add').classList.add('hidden');
  backBar(list, '新建机器人');

  const card = document.createElement('div');
  card.className = 'robot-manage-item';
  const inputs = {};
  for (const f of ROBOT_CREATE_FIELDS) {
    const row = document.createElement('div');
    row.className = 'robot-field-row';
    const label = document.createElement('span');
    label.className = 'robot-field-label';
    label.textContent = f.label;
    row.appendChild(label);

    if (f.type === 'textarea') {
      const ta = document.createElement('textarea');
      ta.className = 'robot-prompt';
      ta.placeholder = f.placeholder;
      inputs[f.key] = ta;
      row.appendChild(ta);
    } else {
      const input = document.createElement('input');
      input.className = 'robot-field';
      input.type = f.type;
      input.placeholder = f.placeholder;
      inputs[f.key] = input;
      row.appendChild(input);
    }
    card.appendChild(row);
  }

  const errBar = document.createElement('div');
  errBar.className = 'robot-create-error hidden';
  card.appendChild(errBar);

  const actions = document.createElement('div');
  actions.className = 'robot-actions';
  const save = document.createElement('button');
  save.textContent = '创建';
  save.onclick = async () => {
    const name = inputs.name.value.trim();
    if (!name) {
      errBar.textContent = '名称不能为空';
      errBar.classList.remove('hidden');
      return;
    }
    errBar.classList.add('hidden');
    save.disabled = true;
    try {
      const robotId = await apiCreateRobot(name, inputs.modelId.value.trim(), inputs.prompt.value);
      robotView.mode = 'list';
      robotView.robotId = null;
      state.robotId = robotId;          // 创建后直接选中，可立刻去新建会话对话
      state.activeSessionId = null;
      await gotoRobotPage(1);           // 列表按 createTime desc，新机器人落第一页顶部
      renderChat();
    } catch (err) {
      errBar.textContent = `创建失败：${err.message}`;
      errBar.classList.remove('hidden');
    } finally {
      save.disabled = false;
    }
  };
  actions.appendChild(save);
  card.appendChild(actions);
  list.appendChild(card);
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

  // ★ 适配：机器人已是服务端数据，「清空本地缓存」只清本地会话与设置
  $('btn-clear-local').onclick = () => {
    if (!confirm('清空本地缓存的会话记录与设置？')) return;
    localStorage.removeItem(LS_SESSIONS);
    localStorage.removeItem(LS_AUTOSCROLL);
    location.reload();
  };

  $('btn-robot-add').onclick = () => { robotView.mode = 'create'; renderRobotManage(); };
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

  // ★ 适配：机器人列表改由服务端拉取（原先的本地兜底与内置 test 机器人已撤）
  await refreshRobots(1);

  // 会话端点尚未实现（service 返回 null）——继续本地暂存；落地后此分支自动切换
  try {
    const resp = await apiSessions(state.robotId);
    if (resp?.sessions?.length) {
      state.sessions = resp.sessions.map(s => ({...s, robotId: state.robotId, messages: []}));
    }
  } catch { /* /sessions 未实现，静默用本地会话 */ }

  renderSidebar();
  renderChat();
}

init();
