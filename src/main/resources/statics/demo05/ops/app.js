/**
 * 高可用演练页逻辑（demo05 ops/）。
 * 接口契约唯一锚点在 shared/api.js 头部注释块；数据源开关（MOCK.ops）也在那里。
 * 本页三块：路由健康（熔断三态表）/ 故障注入演练台 / 演练剧本。
 * 真实链路 = GET /demo05/gateway/health/routes + POST/DELETE /demo05/ops/fault/{target}，当前 mock。
 */

// ---------- state（单一来源，渲染函数只读这里） ----------
const state = {
  routes: {},    // {模型名: 'closed'|'open'|'half_open'}，apiRouteHealth 的返回
  fault: null,   // 当前注入 {target, effect}；null = 无注入（apiGetFault(null) 的返回）
  params: null,  // 熔断参数三条 {window, threshold, halfOpen}（mock 数据集直读，仅作说明展示）
};

// 熔断三态 → 徽标样式/文案/说明列。三态语义：closed 放行、open 跳过走候选链、half_open 放一笔探测。
const STATE_BADGE = {
  closed: { cls: 'badge-ok', text: 'closed · 正常', desc: '放行全部请求' },
  open: { cls: 'badge-danger', text: 'open · 熔断', desc: '直接跳过，走候选链' },
  half_open: { cls: 'badge-warn', text: 'half_open · 半开探测', desc: '放一笔探测，成功即闭合' },
};

// 故障效果 → 「当前注入」区的说明文字。两种故障教的事不同：一个打熔断，一个只拖慢。
const EFFECT_NOTE = {
  FORCED_5XX: '5xx 会把主路由打熔断——滑窗内失败率过阈值后主路由 open，请求自动落候选链。',
  DELAY_2S: '延迟 2 秒只会拖慢请求，大概率不熔断——适合观察超时与长尾，不影响三态。',
};

// ---------- 渲染层（只读 state） ----------
const $ = (id) => document.getElementById(id);

function renderRoutes() {
  const tbody = $('route-tbody');
  tbody.innerHTML = '';
  const names = Object.keys(state.routes);
  if (names.length === 0) {
    // 空态也照渲染：拉取失败时看到的是「暂无数据」而不是白板，读者能分辨没加载和没数据
    const tr = document.createElement('tr');
    const td = document.createElement('td');
    td.colSpan = 3;
    td.className = 'empty';
    td.textContent = '暂无路由健康数据';
    tr.appendChild(td);
    tbody.appendChild(tr);
    return;
  }
  for (const name of names) {
    // 未知状态兜底成灰色徽标，后端加新状态时页面不炸
    const meta = STATE_BADGE[state.routes[name]] || { cls: 'badge-gray', text: state.routes[name], desc: '' };
    const tr = document.createElement('tr');

    // 路由名：.mono 等宽 + 加粗
    const tdName = document.createElement('td');
    const nameEl = document.createElement('span');
    nameEl.className = 'mono route-name';
    nameEl.textContent = name;
    tdName.appendChild(nameEl);
    tr.appendChild(tdName);

    // 熔断状态徽标
    const tdState = document.createElement('td');
    const badge = document.createElement('span');
    badge.className = 'badge ' + meta.cls;
    badge.textContent = meta.text;
    tdState.appendChild(badge);
    tr.appendChild(tdState);

    // 说明列
    const tdDesc = document.createElement('td');
    tdDesc.textContent = meta.desc;
    tr.appendChild(tdDesc);

    tbody.appendChild(tr);
  }
}

function renderParams() {
  // 参数三条按 window · threshold · halfOpen 顺序串成一行说明
  const p = state.params;
  $('params-line').textContent = p ? `${p.window} · ${p.threshold} · ${p.halfOpen}` : '';
}

// 目标模型下拉选项 = 路由健康表的模型名；刷新重建选项时保留用户已选值
function fillTargets() {
  const sel = $('fault-target');
  const prev = sel.value;
  sel.innerHTML = '';
  const names = Object.keys(state.routes);
  if (names.length === 0) {
    const opt = document.createElement('option');
    opt.textContent = '暂无路由';
    opt.disabled = true;
    opt.selected = true;
    sel.appendChild(opt);
    return;
  }
  for (const name of names) {
    const opt = document.createElement('option');
    opt.value = name;
    opt.textContent = name;
    sel.appendChild(opt);
  }
  if (prev && names.includes(prev)) sel.value = prev;   // 刷新后保住用户已选目标，不让下拉跳回第一项
}

function renderFault() {
  const badge = $('fault-badge');
  const note = $('fault-note');
  badge.innerHTML = '';
  const b = document.createElement('span');
  if (state.fault) {
    b.className = 'badge badge-danger';
    b.textContent = `${state.fault.target} · ${state.fault.effect}`;
    note.textContent = EFFECT_NOTE[state.fault.effect] || '';
    $('btn-clear').disabled = false;
  } else {
    b.className = 'badge badge-ok';
    b.textContent = '无注入';
    // 无注入时也说明一句，读者不用猜「没显示是不是坏了」
    note.textContent = '未注入任何故障，网关按主路由正常放行。';
    $('btn-clear').disabled = true;
  }
  badge.appendChild(b);
}

// ---------- 业务动作 ----------
async function refreshRoutes() {
  try {
    state.routes = await apiRouteHealth();
    renderRoutes();
    fillTargets();
  } catch (err) {
    console.warn('[demo05] 拉取路由健康失败：', err.message);
  }
}

// 页面加载时回显当前注入状态；注入/清除后也统一走「写后回读」，mock 轨与真实轨行为一致
async function refreshFault() {
  try {
    state.fault = await apiGetFault(null);
    renderFault();
  } catch (err) {
    console.warn('[demo05] 拉取当前注入失败：', err.message);
  }
}

async function injectFault() {
  const target = $('fault-target').value;
  const effect = $('fault-effect').value;
  if (!target) return;
  setBusy(true);
  try {
    await apiInjectFault(target, effect);
    await refreshFault();   // 不直接用注入返回值渲染：回读查询接口，两条轨同一条渲染路径
  } catch (err) {
    console.warn('[demo05] 注入故障失败：', err.message);
  } finally {
    setBusy(false);
  }
}

async function clearFault() {
  const f = state.fault;
  if (!f) return;
  setBusy(true);
  try {
    await apiClearFault(f.target);
    await refreshFault();
  } catch (err) {
    console.warn('[demo05] 清除注入失败：', err.message);
  } finally {
    setBusy(false);
  }
}

// 注入/清除进行中锁住三个按钮防双击重复写；清除按钮的「无注入置灰」由 renderFault 独立维护
function setBusy(busy) {
  $('btn-inject').disabled = busy;
  $('btn-refresh-routes').disabled = busy;
  $('btn-clear').disabled = busy || !state.fault;
}

// ---------- 演练剧本（五步走完 closed → open → half_open → closed 一轮循环） ----------
const PLAYBOOK = [
  { action: '对 deepseek-chat 注入 FORCED_5XX', watch: '去「观测」页看调用流水：主模型开始出现 5xx 失败记录。' },
  { action: '对话仍成功——网关把请求落到候选 deepseek-reasoner', watch: '看「观测」页调用流水的 status 变化：依旧 OK，但 model 列已换成候选模型。' },
  { action: '滑动窗口 10 笔内失败率 ≥50%，主路由 open', watch: '回本页点「刷新」：deepseek-chat 变 open；「观测」页流水里 5xx 已连成串。' },
  { action: '清除注入，等 20s', watch: '「观测」页流水不再新增失败；本页刷新后 deepseek-chat 变 half_open（半开探测中）。' },
  { action: '探测成功，路由回 closed', watch: '「观测」页调用流水 model 回到 deepseek-chat、status OK，链路完全恢复。' },
];

function renderPlaybook() {
  const ol = $('playbook');
  ol.innerHTML = '';
  for (const step of PLAYBOOK) {
    const li = document.createElement('li');
    const b = document.createElement('b');
    b.textContent = step.action;
    li.appendChild(b);
    li.appendChild(document.createTextNode('——'));
    // 「这时去观测页能看到什么」用次要色跟在动作后面，视觉上分清「做什么」和「看什么」
    const watch = document.createElement('span');
    watch.className = 'step-watch';
    watch.textContent = step.watch;
    li.appendChild(watch);
    ol.appendChild(li);
  }
}

function bindEvents() {
  $('btn-refresh-routes').onclick = refreshRoutes;
  $('btn-inject').onclick = injectFault;
  $('btn-clear').onclick = clearFault;
}

async function init() {
  bindEvents();
  // 熔断参数三条来自 mock 数据集（api 层没有参数端点，属页面说明性数据）
  state.params = (typeof mock !== 'undefined' && mock.ops && mock.ops.params) ? mock.ops.params : null;
  renderParams();
  renderPlaybook();
  // 路由健康与当前注入互不依赖，并行拉取加快首屏
  await Promise.all([refreshRoutes(), refreshFault()]);
}

init();
