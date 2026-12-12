/* ============================================================
   客服SaaS平台 · test15 管理后台逻辑（admin.html 专属）
   前台/后台分离（v18 用户裁定）：管理运营能力全部在此——
   租户治理（控制面单一事实源：配额/算法热切/连发测试）+ 迭代灰置预告。
   与前台 app.js 各自独立演进，api 层各自维护（学习态两页不共享脚本）。
   结构：契约注释块 → 导航数据 → api 层 → 渲染 → 事件
   ============================================================ */

/* ===== 后端契约（管理面，唯一锚点） =====
 * - [管理面]   POST /test15/tenant/init?tenantId&plan&rpm&rateAlgo（四参必传）
 *              纯文本确认；重复建档按后端实态呈现（冲突报错即如实显示）
 *              GET    /test15/tenant/get?tenantId → JSON 七字段（未建档空 body）
 *              GET    /test15/tenant/list → JSON 数组（表格数据源）
 *              DELETE /test15/tenant/delete?tenantId → 返回租户 ID 本身（前端补「已删除：」前缀）
 *              GET    /test15/tenant/quota/acquire → {allowed:...}——限流闸的探测口
 *              状态值 = TenantProfileStatus.ACTIVATE.name()（拼写 ACTIVATE，非 ACTIVE）
 * - [用户面]   GET /test15/chat?tenantId&message —— 连发测试通道（chunked 纯文本流）；
 *              被拒时单帧哨兵 RATE_LIMIT_MSG（半角逗号）——整条回复 === 哨兵 = 拦截
 * - [运维面]   GET /test15/status/ping → "PONG(TTL= N s)"，侧栏健康灯 30s 巡检
 * ============================================================ */

const RATE_LIMIT_MSG = '当前租户请求过于频繁,请稍后再试'; // 与后端逐字一致（半角逗号）

/* ===== 导航即数据（后台 = 运营能力；未实现域灰置预告） ===== */
const ADMIN_NAV_ITEMS = [
  { id: 'tenant', label: '租户治理', ready: true },
  { id: 'approval', label: '审批中心', ready: false, milestone: '迭代 8' },
  { id: 'cost', label: '成本与用量', ready: false, milestone: '迭代 9' },
];

const els = {
  nav: document.getElementById('adminNav'),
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
  chatEntry: document.getElementById('chatEntry'),
  healthDot: document.getElementById('healthDot'),
  healthText: document.getElementById('healthText'),
  healthLine: document.getElementById('healthLine'),
  healthDetail: document.getElementById('healthDetail'),
};

/* ===== api 层（管理面端点） ===== */

/** 租户建档（管理面；覆盖 = 学习态的热切/调配额通道）。返回确认文本 */
async function apiTenantInit(tenantId, plan, rpm, rateAlgo) {
  // 后端契约 @PostMapping——query 传参照常（@RequestParam 双通道），method 必须是 POST
  const resp = await fetch(`/test15/tenant/init?tenantId=${encodeURIComponent(tenantId)}&plan=${encodeURIComponent(plan)}&rpm=${rpm}&rateAlgo=${encodeURIComponent(rateAlgo)}`, { method: 'POST' });
  if (!resp.ok) throw new Error(`建档 HTTP ${resp.status}`);
  return await resp.text();
}

/** 全量租户清单（管理面表格的正解数据源——数据必须以后端为准） */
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

/**
 * 对话流式（chunked 纯文本）：连发测试通道。返回 {rejected}——整条回复与限流哨兵一致 = 拦截。
 * 兼容分支：content-type 为 text/event-stream 时走 data: 帧解析（后端契约升级后自动适配）。
 */
async function apiChatStream(tenantId, question, signal) {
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
    if (text) { full += text; }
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
      full += decoded;                             // chunked 纯文本：片段即正文
    }
  }
  const tail = decoder.decode();                   // flush：补齐分包截断的多字节字符
  if (isSse) {
    if (buf) emitSseFrame(buf);
  } else {
    full += tail;
  }
  return { rejected: full === RATE_LIMIT_MSG };    // 整条回复 = 哨兵 → 系统拦截（不烧模型）
}

/** 健康探针（运维面）：返回纯文本 "PONG(TTL= N s)" */
async function apiStatusPing() {
  const resp = await fetch('/test15/status/ping');
  if (!resp.ok) throw new Error(`探针 HTTP ${resp.status}`);
  return await resp.text();
}

/* ===== 渲染层 ===== */

function el(tag, className, text) {
  const node = document.createElement(tag);
  if (className) node.className = className;
  if (text !== undefined) node.textContent = text;
  return node;
}

// 算法货架与后端档案同步（2026-12-06 用户裁定：令牌桶删档——与固定窗口行为等价的形态不留货架）
const ALGOS = ['fixed', 'sliding'];
// 列对齐契约（TenantProfileView 七字段，无建档时间——契约没的字段不画）
const TABLE_HEADS = ['租户', '档位', '状态', '每分钟上限 rpm', '限流算法', '预算线', '操作'];

/** 新增租户（弹窗确认）：建档走 /tenant/init，成功后关窗刷新表格 */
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
    els.tenantCards.appendChild(el('div', 'error-bar', `租户清单加载失败：${err.message}（后端未就绪 = 预期红灯，起服务后刷新即绿）`));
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
  // 操作列：应用（重新建档覆盖）+ 连发测试 + 删除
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
      const r = await apiChatStream(tenantId, '平台SLA是什么（连发测试）', new AbortController().signal);
      chip = r.rejected ? `${i} ⛔拒` : `${i} ✓`;
    } catch (err) {
      chip = `${i} ✗${err.message.slice(0, 12)}`;
    }
    chips.push(chip);
    showRowResult(tenantTr, `连发测试：${chips.join(' · ')}`);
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

/** 侧栏导航渲染（数据驱动：ready 项 active、灰置项带里程碑、点击无效） */
function renderNav() {
  els.nav.textContent = '';
  for (const item of ADMIN_NAV_ITEMS) {
    if (item.ready) {
      const btn = el('button', 'nav-item active', item.label);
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

/* ===== 事件绑定 ===== */

els.openAddTenant.addEventListener('click', openTenantModal);
els.cancelAddTenant.addEventListener('click', closeTenantModal);
els.tenantModal.addEventListener('click', e => {
  if (e.target === els.tenantModal) closeTenantModal(); // 点遮罩关闭
});
els.addTenantBtn.addEventListener('click', addTenant);

els.newTenantId.addEventListener('keydown', e => {
  if (e.key === 'Enter' && !e.isComposing) addTenant(); // 弹窗内回车即确定
});

els.chatEntry.addEventListener('click', () => window.open('index.html'));

els.healthLine.addEventListener('click', () => {
  els.healthDetail.hidden = !els.healthDetail.hidden;
});

els.nav.addEventListener('click', e => {
  const btn = e.target.closest('.nav-item');
  if (btn && btn.dataset.view === 'tenant') return;   // 已在本页
  // 灰置项无 dataset.view，点击无效
});

/* 初始化 */
renderNav();
patrolHealth();
setInterval(patrolHealth, 30000);
loadTenantTable();   // 管理台唯一视图：进页即拉（与前台懒加载纪律不同——后台就是为看数据而来）
