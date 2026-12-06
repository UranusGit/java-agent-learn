/* ============================================================
   客服SaaS平台 · test15 前端逻辑
   结构：契约注释块 → state → 导航数据 → api 层 → 渲染 → 事件
   ============================================================ */

/* ===== 后端契约（唯一锚点，后端变化先 diff 这里） =====
 * 后端：src/test/java/test/test15/（Boot 4.2.0 WebFlux，端口 8082，同源无跨域）
 *
 * 架构角色（前端镜像产品架构——端点 ≠ 页面）
 * 契约以用户实码为准（2026-12-06 型 B 适配 diff）：
 * - [用户面]   GET /test15/chat?tenantId=<租户>&message=<文本>
 *              ★ 用户实码参数名 = message（tenantId 收下不消费——限流闸步骤 3 接上后启用）
 *              chunked 纯文本流（text/plain，非 SSE）：chunk 即正文，直接追加
 *              被拒时单帧哨兵 RATE_LIMIT_MSG（半角逗号）——前端整条回复 === 哨兵
 *              识别为「系统拦截」渲染红条（闸接真后生效）
 * - [内部管线] GET /test15/ticket/classify?message=<文本>
 *              JSON {"category","priority","summary"} ——回答完整才自动触发，
 *              被拒/中断的消息不成单；失败静默降级
 * - [管理面]   POST /test15/tenant/init?tenantId&plan&rpm&rateAlgo（四参必传）
 *              纯文本确认（String.format 全角括号版）；insert 非 upsert——
 *              重复建档主键冲突报 500（前端如实呈现，NOTES 有记）
 *              GET    /test15/tenant/get?tenantId → JSON 七字段（未建档空 body）
 *              GET    /test15/tenant/list → JSON 数组（全量档案，表格/身份条的正解数据源）
 *              DELETE /test15/tenant/delete?tenantId → 返回租户 ID 本身（前端补「已删除：」前缀）
 *              GET    /test15/tenant/quota/acquire → {allowed:true}——当前仍是 stub（永远放行），
 *              连发测试全 ✓ 是现状如实呈现；闸接真后第 4 次起 ⛔
 *              状态值 = TenantProfileStatus.ACTIVATE.name()（拼写 ACTIVATE，非 ACTIVE）
 * - [运维面]   GET /test15/status/ping → "PONG(TTL= N s)"，顶栏健康灯 30s 巡检
 *
 * ============================================================ */

const RATE_LIMIT_MSG = '当前租户请求过于频繁,请稍后再试'; // 与后端逐字一致（半角逗号）

const state = {
  view: 'chat',
  currentTenant: 'acme',
  streamAbort: null,   // 进行中的流式中断器
  busy: false,
};

const els = {
  nav: document.getElementById('nav'),
  topbarTitle: document.getElementById('topbarTitle'),
  tenantSwitch: document.getElementById('tenantSwitch'),
  emptyTenant: document.getElementById('emptyTenant'),
  composerHint: document.getElementById('composerHint'),
  input: document.getElementById('input'),
  sendBtn: document.getElementById('sendBtn'),
  chatScroll: document.getElementById('chatScroll'),
  chatFlow: document.getElementById('chatFlow'),
  tenantCards: document.getElementById('tenantCards'),
  openAddTenant: document.getElementById('openAddTenant'),
  tenantModal: document.getElementById('tenantModal'),
  cancelAddTenant: document.getElementById('cancelAddTenant'),
  newTenantId: document.getElementById('newTenantId'),   // 弹窗内字段（常驻 DOM，hidden 切换）
  newPlan: document.getElementById('newPlan'),
  newRpm: document.getElementById('newRpm'),
  newAlgo: document.getElementById('newAlgo'),
  addTenantBtn: document.getElementById('addTenantBtn'),
  addNotice: document.getElementById('addNotice'),
  healthDot: document.getElementById('healthDot'),
  healthText: document.getElementById('healthText'),
  healthLine: document.getElementById('healthLine'),
  healthDetail: document.getElementById('healthDetail'),
};

/* ===== 导航即数据（界面架构三分法：端点 ≠ 页面，前端镜像产品架构不镜像后端目录） =====
 * 新迭代解锁导航项 = 这里改一行数据，渲染层零改动。
 * ready=true 才有页面；未实现的域灰置预告（带里程碑），点击无效——禁止为端点开页面。 */
const NAV_GROUPS = [
  {
    label: '工作台',
    items: [
      { id: 'chat', label: '对话', ready: true },
      { id: 'history', label: '会话历史', ready: false, milestone: '迭代 5' },
      { id: 'tickets', label: '工单', ready: false, milestone: '迭代 8' },
    ],
  },
  {
    label: '平台管理',
    items: [
      { id: 'tenant', label: '租户治理', ready: true },
      { id: 'approval', label: '审批中心', ready: false, milestone: '迭代 8' },
      { id: 'cost', label: '成本与用量', ready: false, milestone: '迭代 9' },
    ],
  },
];

const VIEW_TITLES = { chat: '对话', tenant: '租户治理' };

const HINTS = {
  chat: t => `当前身份 ${t} · 提问即联调：回答 → 建单卡 · 连打 4 次看拦截条`,
};

/* ===== api 层：每个端点一个函数（前端永真——直接调后端接口，无 mock 层） =====
 * 契约事实源 = 后端实码（用户手写为准，文档只是参考）。
 * 后端未实现的端点在这里如实报错——红灯 = 后端未跟上，绿灯 = 完成（预期流程）。 */

/**
 * 对话流式（chunked 纯文本）：onChunk 收到每个正文片段。
 * 返回 {rejected}：整条回复与限流哨兵逐字一致 = 系统拦截（无模型调用）。
 * 兼容分支：content-type 为 text/event-stream 时走 data: 帧解析（未来契约升级用）。
 */
async function apiChatStream(tenantId, question, onChunk, signal) {
  const resp = await fetch(`/test15/chat?tenantId=${encodeURIComponent(tenantId)}&message=${encodeURIComponent(question)}`, { signal });
  if (!resp.ok || !resp.body) throw new Error(`对话接口 HTTP ${resp.status}`);
  const isSse = (resp.headers.get('content-type') || '').includes('text/event-stream');
  const reader = resp.body.getReader();
  const decoder = new TextDecoder();
  let buf = '';
  let full = '';
  const emitSseFrame = frame => {
    const text = frame.split('\n')
      .filter(line => line.startsWith('data:'))
      .map(line => line.slice(5).replace(/^ /, ''))
      .join('\n');
    if (text) { full += text; onChunk(text); }
  };
  for (;;) {
    const { done, value } = await reader.read();
    if (done) break;
    const decoded = decoder.decode(value, { stream: true });
    if (isSse) {
      buf += decoded;
      let idx;
      while ((idx = buf.indexOf('\n\n')) >= 0) {   // SSE 以空行分帧
        emitSseFrame(buf.slice(0, idx));
        buf = buf.slice(idx + 2);
      }
    } else {
      full += decoded;
      onChunk(decoded);                            // chunked 纯文本：片段即正文
    }
  }
  const tail = decoder.decode();                   // flush：补齐分包截断的多字节字符
  if (isSse) {
    if (buf) emitSseFrame(buf);
  } else if (tail) {
    full += tail;
    onChunk(tail);
  }
  return { rejected: full === RATE_LIMIT_MSG };    // 整条回复 = 哨兵 → 系统拦截（不烧模型）
}

/** 工单分类（内部管线）：返回 {category, priority, summary} */
async function apiTicketClassify(message) {
  const resp = await fetch(`/test15/ticket/classify?message=${encodeURIComponent(message)}`);
  if (!resp.ok) throw new Error(`分类 HTTP ${resp.status}`);
  return await resp.json();
}

/** 租户建档（管理面；upsert 覆盖 = 学习态的热切/调配额通道）。返回确认文本 */
async function apiTenantInit(tenantId, plan, rpm, rateAlgo) {
  // 后端契约 @PostMapping——query 传参照常（@RequestParam 双通道），method 必须是 POST
  const resp = await fetch(`/test15/tenant/init?tenantId=${encodeURIComponent(tenantId)}&plan=${encodeURIComponent(plan)}&rpm=${rpm}&rateAlgo=${encodeURIComponent(rateAlgo)}`, { method: 'POST' });
  if (!resp.ok) throw new Error(`建档 HTTP ${resp.status}`);
  return await resp.text();
}

/** 租户档案查询。未建档（空 body）resolve(null) */
async function apiTenantGet(tenantId) {
  const resp = await fetch(`/test15/tenant/get?tenantId=${encodeURIComponent(tenantId)}`);
  if (!resp.ok) throw new Error(`档案 HTTP ${resp.status}`);
  const text = await resp.text();
  return text ? JSON.parse(text) : null;
}

/** 全量租户清单（管理面表格/身份条的正解数据源——数据必须以后端为准） */
async function apiTenantList() {
  const resp = await fetch('/test15/tenant/list');
  if (!resp.ok) throw new Error(`清单 HTTP ${resp.status}`);
  return await resp.json();
}

/** 删除租户（学习态硬删除）。返回后端确认文案 */
async function apiTenantDelete(tenantId) {
  // 后端契约 @DeleteMapping；返回文案就是租户 ID（thenReturn(tenantId)），前端补语义前缀
  const resp = await fetch(`/test15/tenant/delete?tenantId=${encodeURIComponent(tenantId)}`, { method: 'DELETE' });
  if (!resp.ok) throw new Error(`删除 HTTP ${resp.status}`);
  return `已删除：${await resp.text()}`;
}

/** 健康探针（运维面）：返回纯文本 "PONG(TTL= N s)" */
async function apiStatusPing() {
  const resp = await fetch('/test15/status/ping');
  if (!resp.ok) throw new Error(`探针 HTTP ${resp.status}`);
  return await resp.text();
}

/* ===== 渲染层：只操作 DOM，业务判断在事件层 ===== */

/* --- Markdown 渲染（助手消息专属） ---
 * LLM 回复是 Markdown 文本，textContent 直出会把粗体/标题/代码块等显示成原始符号。
 * marked 负责解析，DOMPurify 负责消毒——LLM 输出属于不可信输入，innerHTML 前必须消毒
 * （防止提示注入诱导模型输出 <script>/<img onerror> 落地成 XSS）。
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
  const empty = els.chatFlow.querySelector('.chat-empty');
  if (empty) empty.remove();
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

/* --- 租户治理视图渲染（管理面：表格形态，行=租户） --- */

// 算法货架与后端档案同步（2026-12-06 用户裁定：令牌桶删档——与固定窗口行为等价的形态不留货架）
const ALGOS = ['fixed', 'sliding'];
// 列对齐 API 文档契约（TenantProfileView 七字段，无建档时间——契约没的字段不画）
const TABLE_HEADS = ['租户', '档位', '状态', '每分钟上限 rpm', '限流算法', '预算线', '操作'];
/* 租户清单/身份条数据源 = 后端 /tenant/list（数据以后端为准，前端不再自维护本地清单——用户裁定）。
 * 身份条随 list 动态生成；体验身份被删除时自动回落到第一个租户。 */

/** 新增租户（弹窗确认）：建档走 /tenant/init upsert，成功后关窗刷新（表格与身份条都来自 list） */
async function addTenant() {
  const tenantId = els.newTenantId.value.trim();
  // 空输入不静默返回——弹窗内给提示（点击无反应的三秒排查成本比一行提示贵）
  if (!tenantId) {
    els.addNotice.textContent = '请先填写新租户 ID';
    return;
  }
  els.addTenantBtn.disabled = true;
  try {
    await apiTenantInit(tenantId, els.newPlan.value, Math.max(1, parseInt(els.newRpm.value, 10) || 3), els.newAlgo.value);
    closeTenantModal();
    loadTenantTable();
  } catch (err) {
    els.addNotice.textContent = `建档失败：${err.message}`;
    els.addTenantBtn.disabled = false;
  }
}

function openTenantModal() {
  els.addNotice.textContent = '';
  els.addTenantBtn.disabled = false;
  els.tenantModal.hidden = false;
  els.newTenantId.focus();
}

function closeTenantModal() {
  els.tenantModal.hidden = true;
  els.newTenantId.value = '';
}

/** 加载并渲染租户表格：数据源 = /tenant/list（后端全量），失败如实呈现（预期红灯） */
async function loadTenantTable() {
  els.tenantCards.textContent = '';
  els.tenantCards.appendChild(el('div', 'table-loading', '加载租户档案…'));
  let rows;
  try {
    rows = await apiTenantList();
  } catch (err) {
    els.tenantCards.textContent = '';
    const bar = el('div', 'error-bar', `租户清单加载失败：${err.message}（后端未就绪 = 预期红灯，补 /list 端点后刷新即绿——补丁见对话）`);
    els.tenantCards.appendChild(bar);
    return;
  }
  const table = el('table', 'tenant-table');
  const headRow = el('tr');
  for (const h of TABLE_HEADS) headRow.appendChild(el('th', null, h));
  const thead = el('thead');
  thead.appendChild(headRow);
  const tbody = el('tbody');
  for (const profile of rows) tbody.appendChild(buildTenantRow(profile));
  table.appendChild(thead);
  table.appendChild(tbody);
  els.tenantCards.textContent = '';
  els.tenantCards.appendChild(table);
  renderTenantSwitch(rows.map(p => p.tenantId));
}

/** 身份条动态化：随 list 生成；当前体验身份被删则自动回落到第一个租户 */
function renderTenantSwitch(ids) {
  if (!ids.includes(state.currentTenant)) {
    state.currentTenant = ids[0] ?? state.currentTenant;
    els.emptyTenant.textContent = state.currentTenant;
    els.composerHint.textContent = HINTS.chat(state.currentTenant);
  }
  els.tenantSwitch.textContent = '';
  for (const id of ids) {
    const btn = el('button', `tenant-opt ${id === state.currentTenant ? 'active' : ''}`, id);
    btn.dataset.tenant = id;
    els.tenantSwitch.appendChild(btn);
  }
}

function buildTenantRow(p) {
  const tr = el('tr');   // 行容器：一个租户档案一行
  tr.appendChild(el('td', 'td-tenant', p.tenantId));
  const tdPlan = el('td');
  tdPlan.appendChild(el('span', `plan-badge ${p.plan === 'PRO' ? 'pro' : 'free'}`, p.plan));
  tr.appendChild(tdPlan);
  const tdStatus = el('td');
  // 用户枚举拼写 = ACTIVATE（TenantProfileStatus），green chip 按它判定
  tdStatus.appendChild(el('span', `status-chip ${p.status === 'ACTIVATE' ? 'ok' : 'err'}`, p.status));
  tr.appendChild(tdStatus);
  // rpm 行内编辑
  const tdRpm = el('td');
  const rpmInput = el('input', 'cell-input');
  rpmInput.type = 'number';
  rpmInput.min = '1';
  rpmInput.max = '600';
  rpmInput.value = p.rpm;
  tdRpm.appendChild(rpmInput);
  tr.appendChild(tdRpm);
  // 算法行内下拉（热切）
  const tdAlgo = el('td');
  const algoSelect = el('select', 'cell-select');
  for (const a of ALGOS) {
    const opt = el('option', null, a);
    opt.value = a;
    if (a === p.rateAlgo) opt.selected = true;
    algoSelect.appendChild(opt);
  }
  tdAlgo.appendChild(algoSelect);
  tr.appendChild(tdAlgo);
  tr.appendChild(el('td', 'td-meta', `¥${p.budgetLine}/月`));
  // 操作列：应用（重新建档覆盖）+ 连发测试
  const tdOps = el('td', 'td-ops');
  const applyBtn = el('button', 'btn-primary btn-sm', '应用');
  applyBtn.addEventListener('click', async () => {
    const rpm = Math.max(1, parseInt(rpmInput.value, 10) || 3);
    applyBtn.disabled = true;
    try {
      await apiTenantInit(p.tenantId, p.plan, rpm, algoSelect.value);
      loadTenantTable(); // 档案已覆盖，整表重载即生效确认
    } catch (err) {
      showRowResult(tr, `应用失败：${err.message}`);
    } finally {
      applyBtn.disabled = false;
    }
  });
  tdOps.appendChild(applyBtn);
  const burstBtn = el('button', 'btn-ghost btn-sm', '连发 4 次');
  burstBtn.addEventListener('click', () => runBurst(p.tenantId, tr));
  tdOps.appendChild(burstBtn);
  const deleteBtn = el('button', 'btn-danger btn-sm', '删除');
  deleteBtn.addEventListener('click', async () => {
    deleteBtn.disabled = true;
    try {
      showRowResult(tr, await apiTenantDelete(p.tenantId));
      setTimeout(loadTenantTable, 600); // 让确认文案可见后再整表重载
    } catch (err) {
      showRowResult(tr, `删除失败：${err.message}`);
      deleteBtn.disabled = false;
    }
  });
  tdOps.appendChild(deleteBtn);
  tr.appendChild(tdOps);
  return tr;
}

/** 结果行：插在租户行下方（连发逐次更新） */
function showRowResult(tenantTr, text) {
  let resultTr = tenantTr.nextElementSibling;
  if (!resultTr || !resultTr.classList.contains('row-result')) {
    resultTr = el('tr', 'row-result');
    const td = el('td');
    td.colSpan = TABLE_HEADS.length;
    resultTr.appendChild(td);
    tenantTr.after(resultTr);
  }
  resultTr.firstChild.textContent = text;
}

/** 连发 4 次：逐次显示放行/拒绝，一键看到限流实感 */
async function runBurst(tenantId, tenantTr) {
  showRowResult(tenantTr, '连发中…');
  const chips = [];
  for (let i = 1; i <= 4; i++) {
    let chip;
    try {
      const r = await apiChatStream(tenantId, '平台SLA是什么（连发测试）', () => {}, new AbortController().signal);
      chip = r.rejected ? `${i} ⛔拒` : `${i} ✓`;
    } catch (err) {
      chip = `${i} ✗${err.message.slice(0, 12)}`;
    }
    chips.push(chip);
    showRowResult(tenantTr, `连发测试：${chips.join(' · ')}`);
  }
}

/* --- 健康灯（运维面） --- */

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

/** 发送（对话视图）：带当前租户身份；拦截条渲染为红条且不成单 */
async function dispatchSend() {
  const message = els.input.value.trim();
  if (!message || state.busy) return;
  const tenant = state.currentTenant;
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
    const result = await apiChatStream(tenant, message, chunk => {
      acc += chunk;
      bubble.innerHTML = renderMarkdown(acc);   // 每帧全量 re-parse——marked 毫秒级，长回复无压力
      scrollToBottom();
    }, ctrl.signal);
    if (result.rejected) {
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

/** 侧栏导航渲染（数据驱动：组标签 + 项，灰置项带里程碑、点击无效） */
function renderNav() {
  els.nav.textContent = '';
  for (const group of NAV_GROUPS) {
    els.nav.appendChild(el('div', 'nav-group-label', group.label));
    for (const item of group.items) {
      if (item.ready) {
        const btn = el('button', `nav-item ${state.view === item.id ? 'active' : ''}`, item.label);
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
}

/** 视图切换（每个视图自带完整布局；输入区属对话页，管理页无输入区） */
function switchView(view) {
  closeTenantModal();  // 弹窗是 body 级遮罩——切视图必须关闭，否则会「漂」到别的视图上
  state.view = view;
  els.topbarTitle.textContent = VIEW_TITLES[view] ?? view;
  renderNav(); // active 态随数据重渲染
  document.querySelectorAll('#views .view').forEach(v =>
    v.classList.toggle('active', v.id === `view-${view}`));
  els.composerHint.textContent = HINTS.chat(state.currentTenant);
  // 视图数据懒加载：进入哪个视图才拉哪个视图的数据（启动时不发不相关请求）
  if (view === 'tenant') loadTenantTable();
}

/** 租户身份切换（用户面）：影响 chat 请求与气泡标签 */
function switchTenant(tenantId) {
  state.currentTenant = tenantId;
  els.tenantSwitch.querySelectorAll('.tenant-opt').forEach(btn =>
    btn.classList.toggle('active', btn.dataset.tenant === tenantId));
  els.emptyTenant.textContent = tenantId;
  els.composerHint.textContent = HINTS[state.view](tenantId);
}

els.nav.addEventListener('click', e => {
  const btn = e.target.closest('.nav-item');
  if (btn && btn.dataset.view) switchView(btn.dataset.view); // 灰置项无 dataset.view，点击无效
});

els.tenantSwitch.addEventListener('click', e => {
  const btn = e.target.closest('.tenant-opt');
  if (btn) switchTenant(btn.dataset.tenant);
});

els.sendBtn.addEventListener('click', dispatchSend);

els.input.addEventListener('keydown', e => {
  if (e.key === 'Enter' && !e.isComposing) dispatchSend();
});

els.healthLine.addEventListener('click', () => {
  els.healthDetail.hidden = !els.healthDetail.hidden;
});

els.openAddTenant.addEventListener('click', openTenantModal);
els.cancelAddTenant.addEventListener('click', closeTenantModal);
els.tenantModal.addEventListener('click', e => {
  if (e.target === els.tenantModal) closeTenantModal(); // 点遮罩关闭
});
els.addTenantBtn.addEventListener('click', addTenant);

els.newTenantId.addEventListener('keydown', e => {
  if (e.key === 'Enter' && !e.isComposing) addTenant(); // 弹窗内回车即确定
});

/* 初始化 */
renderNav();
patrolHealth();  // 治理数据不在此处拉——switchView('tenant') 懒加载（首次点进治理页才发 list）
setInterval(patrolHealth, 30000);
