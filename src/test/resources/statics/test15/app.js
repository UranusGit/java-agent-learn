/* ============================================================
   客服SaaS平台 · test15 前台（对话平台）逻辑
   形态定版（v18，用户裁定）：前台/后台分离——本页只承载用户面对话；
   租户治理/审批/成本等管理运营在 admin.html（侧栏底部入口）。
   布局 = DeepSeek 形态：侧栏一列（身份+新会话+会话列表），空态居中输入框。
   结构：契约注释块 → state → 导航数据 → api 层 → 渲染 → 事件
   ============================================================ */

/* ===== 后端契约（唯一锚点，后端变化先 diff 这里） =====
 * 后端：src/test/java/test/test15/（Boot 4.2.0 WebFlux，端口 8082，同源无跨域）
 *
 * 架构角色（前端镜像产品架构——端点 ≠ 页面）
 * 契约以用户实码为准（2026-12-06 型 B 适配 diff）：
 * - [用户面]   GET /test15/chat?tenantId=<租户>&message=<文本>
 *              ★ 用户实码参数名 = message；迭代 4 契约升级：新增 sessionId（缺省 default）
 *              chunked 纯文本流（text/plain，非 SSE）——前台不再直调（连发测试归后台），
 *              函数保留备将来低频用途
 *              被拒时单帧哨兵 RATE_LIMIT_MSG（半角逗号）——整条回复 === 哨兵 = 系统拦截
 * - [内部管线] GET /test15/ticket/classify?message=<文本>
 *              JSON {"category","priority","summary"} ——回答完整才自动触发，
 *              被拒/中断的消息不成单；失败静默降级
 * - [身份]     GET /test15/tenant/list → JSON 数组——前台身份下拉进页实时拉取
 *              （身份是收件箱的根；治理表格在后台 admin.html）
 * - [会话域]   GET /test15/session/open?tenantId&sessionId[&ttlSeconds=1800]
 *              纯文本确认行「会话 s-101 open,TTL=1800s」（stub/真实现逐字同形）
 *              GET /test15/session/get?tenantId&sessionId → 纯文本状态行
 *              （open / closed / 「会话 x 不存在」——stub 阶段永远 open 是 stub 预期）
 *              GET /test15/session/sweep → 补偿扫描运维口（curl 验证，前端不开界面）
 * - [流式会话] GET /test15/stream?tenantId&sessionId&question
 *              ★ 迭代 4 起对话页提问主入口（SSE 帧协议）：
 *              content 帧 ×N（id 单调序号）→ done 帧 data:[DONE] 收口
 *              限流帧 = content 单帧「【限流】本租户当前窗口配额已用完,请稍后再试」
 *              治理帧 = content 单帧「【治理】…」（后端链内异常唯一翻译点）
 *              GET /test15/stream/listen?tenantId&sessionId
 *              旁听端常驻 SSE（PubSub 频道广播分流）：本轮结束收口帧文本
 *              「【系统】收到本轮回答结束标记」（后端已翻译，前端原样显示）
 * - [运维面]   GET /test15/status/ping → "PONG(TTL= N s)"，侧栏健康灯 30s 巡检
 *
 * ============================================================ */

const RATE_LIMIT_MSG = '当前租户请求过于频繁,请稍后再试';       // /chat 哨兵（逐字一致）
const STREAM_LIMIT_PREFIX = '【限流】';                        // /stream 限流帧前缀（content 单帧）
const STREAM_GOV_PREFIX = '【治理】';                          // /stream 链内异常翻译帧前缀
const LISTEN_DONE = '【系统】收到本轮回答结束标记';             // 旁听收口帧原文（后端翻译 [DONE] 后的文本）

const state = {
  currentTenant: 'acme',
  currentSession: 's-101',   // 迭代 4：会话号（上下文/多端同步/生命周期的寻址键）
  tenants: [],               // 实时租户清单（init 时拉 /tenant/list——身份下拉的数据源）
  listenMode: false,         // 旁听模式：URL ?listen=1 进入，只收不发
  listenAbort: null,         // 旁听常驻连接中断器
  streamAbort: null,   // 进行中的流式中断器
  busy: false,
};

const els = {
  tenantSelect: document.getElementById('tenantSelect'),
  convList: document.getElementById('convList'),
  newSessionBtn: document.getElementById('newSessionBtn'),
  nav: document.getElementById('nav'),
  adminEntry: document.getElementById('adminEntry'),
  sideFoot: document.getElementById('sideFoot'),
  chatPane: document.getElementById('chatPane'),
  listenBar: document.getElementById('listenBar'),
  listenCtx: document.getElementById('listenCtx'),
  exitListenBtn: document.getElementById('exitListenBtn'),
  heroSession: document.getElementById('heroSession'),
  listenBtn: document.getElementById('listenBtn'),
  composerHint: document.getElementById('composerHint'),
  input: document.getElementById('input'),
  sendBtn: document.getElementById('sendBtn'),
  chatScroll: document.getElementById('chatScroll'),
  chatFlow: document.getElementById('chatFlow'),
  healthDot: document.getElementById('healthDot'),
  healthText: document.getElementById('healthText'),
  healthLine: document.getElementById('healthLine'),
  healthDetail: document.getElementById('healthDetail'),
};

/* ===== 导航即数据（前台只剩用户面：对话 + 未实现域灰置预告） =====
 * 管理面（租户治理/审批/成本）整体在后台 admin.html——前台/后台分离（用户 v18 裁定）。 */
const NAV_ITEMS = [
  { id: 'chat', label: '对话', ready: true },
  { id: 'history', label: '会话历史', ready: false, milestone: '迭代 5' },
  { id: 'tickets', label: '工单', ready: false, milestone: '迭代 8' },
];

const HINTS = {
  chat: s => `回答 → 建单卡 · 连打测试在管理后台`,
};

/* ===== api 层：每个端点一个函数（前端永真——直接调后端接口，无 mock 层） =====
 * 契约事实源 = 后端实码（用户手写为准，文档只是参考）。
 * 后端未实现的端点在这里如实报错——红灯 = 后端未跟上，绿灯 = 完成（预期流程）。 */

/** SSE 帧解析共用：把一个已按空行切出的帧文本解析成 {id, event, data}。
 *  id 单调序号（断线重连锚）、event 分 content/done 两类（旁听端为裸 data 无 event）。 */
function parseSseFrame(block) {
  const frame = { id: null, event: null, data: '' };
  const dataLines = [];
  for (const line of block.split('\n')) {
    if (line.startsWith('id:')) frame.id = line.slice(3).trim();
    else if (line.startsWith('event:')) frame.event = line.slice(6).trim();
    else if (line.startsWith('data:')) dataLines.push(line.slice(5).replace(/^ /, ''));
  }
  frame.data = dataLines.join('\n');
  return frame;
}

/**
 * SSE 流读取共用：逐帧回调 onFrame({id,event,data})，流结束正常返回。
 * 帧间以空行分隔；\r\n 统一归一为 \n 后解析（SSE 规范允许两种行尾，手写解析必须兼容）。
 * 显式带 Accept: text/event-stream——缺了会吃 406（04 篇排查表立过这条）。
 */
async function readSse(resp, onFrame) {
  const reader = resp.body.getReader();
  const decoder = new TextDecoder();
  let buf = '';
  const push = chunk => {
    buf += chunk.replace(/\r\n/g, '\n');
    let idx;
    while ((idx = buf.indexOf('\n\n')) >= 0) {
      const block = buf.slice(0, idx);
      buf = buf.slice(idx + 2);
      if (block.trim()) onFrame(parseSseFrame(block));
    }
  };
  for (;;) {
    const { done, value } = await reader.read();
    if (done) break;
    push(decoder.decode(value, { stream: true }));
  }
  push(decoder.decode());                         // flush：补齐分包截断的多字节字符
  if (buf.trim()) onFrame(parseSseFrame(buf));    // 流关闭时残留未收尾的帧按一帧处理
}

/** 流式会话提问端（迭代 4 起对话页主入口）：content 帧 ×N → done 帧收口 */
async function apiStreamChat(tenantId, sessionId, question, onFrame, signal) {
  const qs = `tenantId=${encodeURIComponent(tenantId)}&sessionId=${encodeURIComponent(sessionId)}&question=${encodeURIComponent(question)}`;
  const resp = await fetch(`/test15/stream?${qs}`, { signal, headers: { Accept: 'text/event-stream' } });
  if (!resp.ok || !resp.body) throw new Error(`流式接口 HTTP ${resp.status}`);
  await readSse(resp, onFrame);
}

/** 旁听端（常驻订阅）：逐帧同收本会话广播，收口帧 LISTEN_DONE 文本由后端翻译好，原样显示 */
async function apiSessionListen(tenantId, sessionId, onFrame, signal) {
  const qs = `tenantId=${encodeURIComponent(tenantId)}&sessionId=${encodeURIComponent(sessionId)}`;
  const resp = await fetch(`/test15/stream/listen?${qs}`, { signal, headers: { Accept: 'text/event-stream' } });
  if (!resp.ok || !resp.body) throw new Error(`旁听接口 HTTP ${resp.status}`);
  await readSse(resp, onFrame);
}

/** 建会话（open）：返回确认文本「会话 s-101 open,TTL=1800s」；ttlSeconds 不传走后端默认 1800 */
async function apiSessionOpen(tenantId, sessionId, ttlSeconds) {
  let qs = `tenantId=${encodeURIComponent(tenantId)}&sessionId=${encodeURIComponent(sessionId)}`;
  if (ttlSeconds) qs += `&ttlSeconds=${ttlSeconds}`;
  const resp = await fetch(`/test15/session/open?${qs}`);
  if (!resp.ok) throw new Error(`建档 HTTP ${resp.status}`);
  return await resp.text();
}

/** 查会话状态（get）：纯文本状态行（open / closed / 「会话 x 不存在」） */
async function apiSessionGet(tenantId, sessionId) {
  const qs = `tenantId=${encodeURIComponent(tenantId)}&sessionId=${encodeURIComponent(sessionId)}`;
  const resp = await fetch(`/test15/session/get?${qs}`);
  if (!resp.ok) throw new Error(`查询 HTTP ${resp.status}`);
  return await resp.text();
}

/** 工单分类（内部管线）：返回 {category, priority, summary} */
async function apiTicketClassify(message) {
  const resp = await fetch(`/test15/ticket/classify?message=${encodeURIComponent(message)}`);
  if (!resp.ok) throw new Error(`分类 HTTP ${resp.status}`);
  return await resp.json();
}

/** 全量租户清单（前台身份下拉的数据源——数据以后端为准，进页实时拉） */
async function apiTenantList() {
  const resp = await fetch('/test15/tenant/list');
  if (!resp.ok) throw new Error(`清单 HTTP ${resp.status}`);
  return await resp.json();
}

/** 健康探针（运维面）：返回纯文本 "PONG(TTL= N s)" */
async function apiStatusPing() {
  const resp = await fetch('/test15/status/ping');
  if (!resp.ok) throw new Error(`探针 HTTP ${resp.status}`);
  return await resp.text();
}

/* --- 会话号簿（localStorage） ---
 * 后端只有 open/get/sweep 三个口、没有 /session/list——会话清单是前台侧的会话号簿，
 * 按租户分桶存；会话档案本身在 Redis（30 分钟闲置终结），号簿只是入口。
 * 真实会话列表归迭代 5 历史持久化。 */
const SESSION_STORE_KEY = 'test15.sessions';   // { [tenantId]: ['s-101', 's-102', ...] }

function loadSessions(tenant) {
  try {
    const all = JSON.parse(localStorage.getItem(SESSION_STORE_KEY) || '{}');
    const list = Array.isArray(all[tenant]) ? all[tenant].filter(s => /^s-\d+$/.test(s)) : [];
    return list.length ? list : ['s-101'];   // 首次/清空后回落到文档示例会话号 s-101
  } catch (e) {
    return ['s-101'];   // 存储不可用（隐私模式等）时退化为内存态默认值
  }
}

function saveSessions(tenant, list) {
  try {
    const all = JSON.parse(localStorage.getItem(SESSION_STORE_KEY) || '{}');
    all[tenant] = list;
    localStorage.setItem(SESSION_STORE_KEY, JSON.stringify(all));
  } catch (e) { /* 写不进去就只在内存里活着——不阻塞会话功能本身 */ }
}

/** 下一个会话号：s-{最大编号+1}（s-101 起步，贴文档示例编号） */
function nextSessionId(list) {
  let max = 100;
  for (const s of list) {
    const n = parseInt(s.slice(2), 10);
    if (Number.isFinite(n) && n > max) max = n;
  }
  return `s-${max + 1}`;
}

/* ===== 渲染层：只操作 DOM，业务判断在事件层 ===== */

/* --- Markdown 渲染（助手消息专属） ---
 * marked 负责解析，DOMPurify 负责消毒——LLM 输出属于不可信输入，innerHTML 前必须消毒
 * （防止提示注入诱导模型输出脚本标签落地成 XSS）。
 * 用户消息不进这条管线：纯 textContent，既不被当 Markdown 解释，也不构成注入面。 */
function renderMarkdown(text) {
  return DOMPurify.sanitize(marked.parse(text));
}

function el(tag, className, text) {
  const node = document.createElement(tag);
  if (className) node.className = className;
  if (text !== undefined) node.textContent = text;
  return node;
}

function scrollToBottom() {
  els.chatScroll.scrollTop = 1e9;
}

function appendChatMessage(role, tenant, text) {
  els.chatPane.classList.remove('empty-mode');   // 开聊即退出空态（问候让位、输入框落底）
  const wrap = el('div', `msg msg-${role}`);
  wrap.appendChild(el('div', 'msg-label', role === 'user' ? `你 · ${tenant}` : '助手'));
  const bubble = el('div', 'msg-bubble', text);
  wrap.appendChild(bubble);
  els.chatFlow.appendChild(wrap);
  scrollToBottom();
  return wrap;
}

/** 系统动作卡（内部管线可见形态）：先插「创建中」骨架，回填结果/降级 */
function appendSysCard() {
  const card = el('div', 'sys-card');
  card.appendChild(el('div', 'sys-title', '⚙ 系统动作 · 正在为此消息创建工单'));
  const body = el('div', 'sys-body', '分类中…');
  card.appendChild(body);
  els.chatFlow.appendChild(card);
  scrollToBottom();
  return { card, body };
}

const PRIORITY_BADGE = { P0: 'p0', P1: 'p1', P2: 'p2' };

function fillSysCard(body, result) {
  body.textContent = '';
  const row = el('div', 'sys-row');
  row.appendChild(el('span', 'badge', result.category ?? '—'));
  row.appendChild(el('span', `badge ${PRIORITY_BADGE[result.priority] || ''}`, result.priority ?? '—'));
  row.appendChild(el('span', 'sys-summary', result.summary ?? '—'));
  body.appendChild(row);
}

function degradeSysCard(body, message) {
  body.textContent = `工单建档未完成（内部环节降级：${message}）`;
  body.closest('.sys-card').classList.add('sys-degraded');
}

function appendErrorBar(message) {
  els.chatFlow.appendChild(el('div', 'error-bar', `出错：${message}`));
  scrollToBottom();
}

/* --- 会话域渲染（收件箱列表 / 身份下拉 / 状态缓存） --- */

// 会话状态缓存（key = tenant:session → open/closed/none）：session/get 是逐会话查询，
// 列表项共用这份缓存，避免列表渲染时批量发请求
const sessionStatusCache = {};

/** 系统行：会话域动作的可见形态（建档确认行/状态原文/旁听提示）——中性色胶囊，区别于错误红条 */
function appendSysLine(text) {
  const last = els.chatFlow.lastElementChild;
  // 连续同文本去重：连点新建/重复失败不堆叠同一条提示
  if (last && last.classList.contains('sys-line') && last.textContent === text) return;
  els.chatFlow.appendChild(el('div', 'sys-line', text));
  scrollToBottom();
}

/** 对话流重置（切租户/切会话）：清空消息 + 回到空态模式（问候居中）；迭代 4 无历史持久化 */
function resetChatFlow() {
  els.chatFlow.textContent = '';
  els.heroSession.textContent = state.currentSession;
  els.chatPane.classList.add('empty-mode');
}

/** 体验身份下拉渲染：清单 = 实时租户列表（init 时拉 /tenant/list）；当前身份不在清单则回落第一个 */
function renderTenantSelect() {
  const ids = state.tenants.length ? state.tenants : [state.currentTenant];
  if (!ids.includes(state.currentTenant)) state.currentTenant = ids[0];
  els.tenantSelect.textContent = '';
  for (const id of ids) {
    const opt = el('option', null, id);
    opt.value = id;
    if (id === state.currentTenant) opt.selected = true;
    els.tenantSelect.appendChild(opt);
  }
}

/** 实时拉取租户清单（进入页面即拉——身份下拉是收件箱的根，数据必须以后端为准）：
 *  后端未起时静默兜底当前身份（console.warn，对话页不打红噪音） */
async function initTenantIdentity() {
  try {
    const rows = await apiTenantList();
    state.tenants = rows.map(p => p.tenantId);
  } catch (err) {
    console.warn('[身份] 租户清单暂不可用，先用当前身份兜底（后端就绪后刷新即实时）：', err.message);
  }
  if (state.tenants.length && !state.tenants.includes(state.currentTenant)) {
    state.currentTenant = state.tenants[0];
    state.currentSession = loadSessions(state.currentTenant).at(-1);
    renderConvList();
    resetChatFlow();
    refreshSessionStatus(false);
    els.composerHint.textContent = HINTS.chat(state.currentSession);
  }
  renderTenantSelect();
}

/** 会话列表渲染（侧栏列表项 = 会话号 + 状态 chip；当前项白底高亮）：
 *  「进行中」分组标签为迭代 5 预留——历史持久化解锁后原地长出「历史」分组 */
function renderConvList() {
  const sessions = loadSessions(state.currentTenant);
  if (!sessions.includes(state.currentSession)) {
    state.currentSession = sessions[sessions.length - 1];
  }
  els.convList.textContent = '';
  els.convList.appendChild(el('div', 'conv-group', '进行中'));
  for (const s of sessions) {
    const item = el('div', `conv-item ${s === state.currentSession ? 'active' : ''}`);
    item.dataset.session = s;
    item.appendChild(el('span', 'conv-item-id', s));
    const st = sessionStatusCache[`${state.currentTenant}:${s}`];
    const chip = el('span', 'session-chip', st === 'open' ? 'open' : st === 'closed' ? 'closed' : '—');
    if (st === 'open') chip.classList.add('ok');
    if (st === 'closed') chip.classList.add('err');
    item.appendChild(chip);
    els.convList.appendChild(item);
  }
  els.heroSession.textContent = state.currentSession;
}

/** 会话状态刷新：get 原文判定（open/closed/不存在）→ 缓存 + 列表重渲染；
 *  showLine=true 时状态原文以系统行插进对话流 */
async function refreshSessionStatus(showLine) {
  let chipCls = '';
  let chipText = '—';
  let line;
  try {
    line = await apiSessionGet(state.currentTenant, state.currentSession);
    if (line.includes('状态 = open')) { chipCls = 'ok'; chipText = 'open'; }
    else if (line.includes('状态 = closed')) { chipCls = 'err'; chipText = 'closed'; }
    else { chipText = '—'; }   // 「会话 x 不存在」：还没 open 过（提问 touch 会自动建档）
    sessionStatusCache[`${state.currentTenant}:${state.currentSession}`] =
      chipText === 'open' ? 'open' : chipText === 'closed' ? 'closed' : 'none';
  } catch (err) {
    line = `会话状态查询失败：${err.message}（后端未跟上 = 预期红灯，按 04 篇步骤 1 接 stub 后刷新即绿）`;
    chipCls = 'err';
    chipText = '?';
  }
  renderConvList();
  if (showLine) appendSysLine(line);
}

/** 切会话（收件箱点选）：换对话流 + 状态原文插流（文档场景「会话区看状态条」） */
function switchSession(sid) {
  if (state.listenMode || sid === state.currentSession) return;
  state.currentSession = sid;
  renderConvList();
  resetChatFlow();
  refreshSessionStatus(true);
}

/** 切租户（身份下拉）：换租户 = 换会话号簿（各租户会话清单独立） */
function switchTenant(tenantId) {
  if (state.listenMode || tenantId === state.currentTenant) return;
  state.currentTenant = tenantId;
  state.currentSession = loadSessions(tenantId).at(-1);   // 取该租户最新会话
  renderTenantSelect();
  renderConvList();
  resetChatFlow();
  refreshSessionStatus(false);   // 状态 chip 就位；状态原文等切换会话动作时再插行
}

/* --- 旁听模式（双端同步窗）：URL ?listen=1&tenant=&session= 进入，只收不发 --- */

function initFromUrl() {
  const p = new URLSearchParams(location.search);
  if (p.get('listen') === '1') {
    state.listenMode = true;
    if (p.get('tenant')) state.currentTenant = p.get('tenant');
    if (p.get('session')) state.currentSession = p.get('session');
  }
}

/** 旁听常驻订阅：逐帧累积为助手气泡（md 渲染同提问端口径），收口帧结束本轮、下一帧新开气泡 */
async function startListen() {
  appendSysLine(`已挂旁听：${state.currentTenant} / ${state.currentSession} · 本标签只收不发，去原标签提问看实时同步`);
  refreshSessionStatus(true);   // 旁听者第一眼该看到会话档案在不在、开没开
  const ctrl = new AbortController();
  state.listenAbort = ctrl;
  let bubble = null;            // 当前一轮的回答气泡（收口后置 null）
  let acc = '';
  const onFrame = frame => {
    if (frame.data === LISTEN_DONE) {
      if (bubble) { bubble.classList.remove('streaming-cursor'); bubble = null; acc = ''; }
      appendSysLine(LISTEN_DONE);   // 后端已把 [DONE] 翻译成这行人话，原样显示即收口
      return;
    }
    if (!frame.data) return;
    if (!bubble) {
      const wrap = appendChatMessage('assistant', `${state.currentTenant} · 旁听`, '');
      bubble = wrap.querySelector('.msg-bubble');
      bubble.classList.add('streaming-cursor', 'md');
      acc = '';
    }
    acc += frame.data;
    bubble.innerHTML = renderMarkdown(acc);   // 每帧全量 re-parse（与提问端同一管线）
    scrollToBottom();
  };
  try {
    await apiSessionListen(state.currentTenant, state.currentSession, onFrame, ctrl.signal);
    if (bubble) bubble.classList.remove('streaming-cursor');
    // 流关闭 = 后端收口或连接断开（PubSub 即发即失，断线期间的帧不补）——提示刷新重挂
    appendSysLine('旁听连接已断开——刷新本标签重新挂上（PubSub 只送达发布时刻在场的订阅者）');
  } catch (err) {
    if (err.name === 'AbortError') return;
    appendSysLine(`旁听失败：${err.message}（后端未跟上 = 预期红灯，按 04 篇步骤 1 接 stub 后刷新即绿）`);
  } finally {
    if (state.listenAbort === ctrl) state.listenAbort = null;
  }
}

/** 进入旁听模式：横幅标识 + 收件箱与输入区禁用（只读形态）+ 挂常驻订阅 */
function enterListenMode() {
  els.listenCtx.textContent = `${state.currentTenant} / ${state.currentSession}`;
  els.listenBar.hidden = false;
  els.listenBtn.disabled = true;
  els.tenantSelect.disabled = true;
  els.newSessionBtn.disabled = true;
  els.convList.classList.add('listen-readonly');
  els.input.disabled = true;
  els.input.placeholder = '旁听模式：只看不发（提问请回原标签）';
  els.sendBtn.disabled = true;
  els.composerHint.textContent = `收到的帧 = 提问端每帧的实时同步（PubSub 广播）`;
  startListen();
}

/** 退出旁听：去掉 URL 参数即回提问端形态 */
function exitListen() {
  location.href = location.pathname;
}

/** 侧栏导航渲染（数据驱动：灰置项带里程碑、点击无效） */
function renderNav() {
  els.nav.textContent = '';
  for (const item of NAV_ITEMS) {
    if (item.ready) {
      const btn = el('button', `nav-item active`, item.label);
      btn.dataset.view = item.id;
      els.nav.appendChild(btn);
    } else {
      const locked = el('div', 'nav-item locked', item.label);
      locked.title = `将在${item.milestone}解锁`;
      locked.appendChild(el('span', 'nav-milestone', item.milestone));
      els.nav.appendChild(locked);
    }
  }
}

/* --- 健康灯（运维面：侧栏底部常驻） --- */

function renderHealth(ok, detail) {
  els.healthDot.classList.toggle('ok', ok);
  els.healthDot.classList.toggle('err', !ok);
  els.healthText.textContent = ok ? '服务正常' : '依赖异常';
  els.healthLine.title = ok ? 'Redis 依赖巡检通过' : 'Redis 依赖巡检失败';
  els.healthDetail.textContent = detail;
  els.healthDetail.className = `health-detail ${ok ? 'ok' : 'err'}`;
}

async function patrolHealth() {
  try {
    renderHealth(true, `${new Date().toLocaleTimeString()}  ${await apiStatusPing()}`);
  } catch (err) {
    renderHealth(false, `${new Date().toLocaleTimeString()}  ${err.message}`);
  }
}

/* ===== 事件层：业务分发 ===== */

/** 发送（对话视图）：迭代 4 起走 /test15/stream（SSE 帧协议）——提问即会话续期（后端 touch），
 *  每帧同时进 PubSub 频道（旁听标签各收一份）；拦截条渲染为红条且不成单 */
async function dispatchSend() {
  const message = els.input.value.trim();
  if (!message || state.busy || state.listenMode) return;
  const tenant = state.currentTenant;
  const session = state.currentSession;
  els.input.value = '';
  appendChatMessage('user', tenant, message);
  const reply = appendChatMessage('assistant', tenant, '');
  const bubble = reply.querySelector('.msg-bubble');
  bubble.classList.add('streaming-cursor', 'md');   // md：助手消息按 Markdown 渲染（CSS 关闭 pre-wrap，由真实标签排版）
  if (state.streamAbort) state.streamAbort.abort();
  const ctrl = new AbortController();
  state.streamAbort = ctrl;
  let answered = false;
  let acc = '';   // 流式全文累积：Markdown 是块级结构，必须全量重渲染（增量切片会撕裂标签）
  try {
    await apiStreamChat(tenant, session, message, frame => {
      if (frame.event === 'done') return;   // 收口帧无正文（data=[DONE]）——流将自然结束，不渲染
      acc += frame.data;
      bubble.innerHTML = renderMarkdown(acc);   // 每帧全量 re-parse——marked 毫秒级，长回复无压力
      scrollToBottom();
    }, ctrl.signal);
    // 哨兵判定换前缀口径：限流帧「【限流】…」/ 治理帧「【治理】…」都是 content 单帧全文
    if (acc.startsWith(STREAM_LIMIT_PREFIX) || acc.startsWith(STREAM_GOV_PREFIX)) {
      bubble.classList.add('deny');   // 拦截条形态：不是助手回答，是系统拦截
    } else {
      answered = true;
    }
  } catch (err) {
    if (err.name === 'AbortError') {
      bubble.insertAdjacentHTML('beforeend', '（已中断）');   // innerHTML 模式下 textContent += 会把已渲染的标签转义回纯文本
    } else {
      appendErrorBar(err.message);
    }
  } finally {
    if (state.streamAbort === ctrl) state.streamAbort = null;
    bubble.classList.remove('streaming-cursor');
  }
  // 内部管线自动流转：完整回答才建档（拦截/中断的消息不成单）
  if (answered) {
    const { body } = appendSysCard();
    try {
      fillSysCard(body, await apiTicketClassify(message));
    } catch (err) {
      degradeSysCard(body, err.message);
    }
  }
}

/* ===== 事件绑定 ===== */

els.sendBtn.addEventListener('click', dispatchSend);

els.input.addEventListener('keydown', e => {
  if (e.key === 'Enter' && !e.isComposing) dispatchSend();
});

els.tenantSelect.addEventListener('change', () => switchTenant(els.tenantSelect.value));

// 收件箱列表点选切会话（事件委托；旁听模式列表只读——锁定当前会话）
els.convList.addEventListener('click', e => {
  const item = e.target.closest('.conv-item');
  if (item && item.dataset.session) switchSession(item.dataset.session);
});

// 新建会话：自动编号 → open 建档 → 确认行插流（文档场景「会话区新建会话 → 确认行」）
els.newSessionBtn.addEventListener('click', async () => {
  if (state.listenMode) return;
  const sessions = loadSessions(state.currentTenant);
  const id = nextSessionId(sessions);
  els.newSessionBtn.disabled = true;
  try {
    const line = await apiSessionOpen(state.currentTenant, id);
    sessions.push(id);
    saveSessions(state.currentTenant, sessions);
    state.currentSession = id;
    sessionStatusCache[`${state.currentTenant}:${id}`] = 'open';   // 建档成功即 open，列表立即亮绿
    renderConvList();
    resetChatFlow();
    appendSysLine(line);            // 后端确认行原文：「会话 s-102 open,TTL=1800s」
    refreshSessionStatus(false);    // 列表 chip 同步（确认行已插，不重复插行）
  } catch (err) {
    appendSysLine(`新建会话失败：${err.message}（后端未跟上 = 预期红灯，按 04 篇步骤 1 接 stub 后重试即绿）`);
  } finally {
    els.newSessionBtn.disabled = false;
  }
});

// 旁听 chip：新开标签挂本会话的常驻订阅（双端同步窗——原标签继续提问，互不影响）
els.listenBtn.addEventListener('click', () => {
  const p = new URLSearchParams({ listen: '1', tenant: state.currentTenant, session: state.currentSession });
  window.open(`${location.pathname}?${p}`);
});

els.exitListenBtn.addEventListener('click', exitListen);

els.adminEntry.addEventListener('click', () => window.open('admin.html'));

els.nav.addEventListener('click', e => {
  const btn = e.target.closest('.nav-item');
  if (btn && btn.dataset.view === 'chat') return;   // 已在对话页
  // 灰置项无 dataset.view，点击无效
});

els.healthLine.addEventListener('click', () => {
  els.healthDetail.hidden = !els.healthDetail.hidden;
});

/* 初始化 */
renderNav();
initFromUrl();          // ?listen=1 → 旁听模式（先于一切 UI 装配判定）
renderTenantSelect();   // 身份下拉先按当前身份兜底渲染
renderConvList();       // 会话列表先按本地号簿渲染
patrolHealth();
setInterval(patrolHealth, 30000);
initTenantIdentity();   // ★ 实时拉租户清单刷新身份下拉（后端未起时静默兜底，不打红噪音）
refreshSessionStatus(false);   // 当前会话状态 chip 就位（原文行等会话动作时再插）
if (state.listenMode) enterListenMode();
