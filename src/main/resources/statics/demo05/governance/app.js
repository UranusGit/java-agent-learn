/**
 * 机器人治理页逻辑（运维平台：启停 + Token 配额管控 + 按机器人归因用量统计）。
 * 接口契约唯一锚点在 shared/api.js 头部注释块；治理域后端未实现，当前恒为 mock 轨。
 * 消费口径（文档 04 篇）：默认档兜底、按台覆盖，对话入口处由网关消费这些策略。
 */

// ---------- state（单一来源，渲染函数只读这里） ----------
const state = {
  defaultPolicy: { enabled: true, quotaLimit: 0 },  // 默认档（apiPolicies().default）
  overrides: [],        // [{robotId, enabled, quotaLimit}] 按台覆盖
  robots: [],           // [{id, name}] 机器人名映射来源（init 时拉一次）
  stats: [],            // [{robotId, requests, tokens}] 用量统计
  quotaResult: null,    // {robotId, limit, used, remaining} 配额账本查询结果；null=尚未查询
};

const $ = (id) => document.getElementById(id);

// robotId → 机器人名：映射不到（已删除/超出第一页）时回退显示 robotId 本身
function robotName(robotId) {
  const r = state.robots.find(x => x.id === robotId);
  return r ? r.name : robotId;
}

// ---------- 数据装载 ----------
// 每次增删改后整体重拉：治理数据相互联动（覆盖变了 → 顶部统计卡条数/账本/添加行候选都要跟着变），
// mock 轨延迟很低，整页重拉比局部缝补更不易漏改。
async function loadData() {
  const [policies, stats] = await Promise.all([apiPolicies(), apiStats()]);
  state.defaultPolicy = policies.default;
  state.overrides = policies.overrides;
  state.stats = stats;
  // 已查询过账本时跟随刷新：撤销覆盖/改配额后 limit 会变，陈旧数字会误导
  if (state.quotaResult) {
    // robotId 补记原因同 queryQuota：QuotaView 响应里没有这个字段
    try { state.quotaResult = {...await apiQuota(state.quotaResult.robotId), robotId: state.quotaResult.robotId}; }
    catch { state.quotaResult = null; }
  }
  renderAll();
}

// ---------- 渲染层 ----------
function renderAll() {
  renderStats();
  renderDefault();
  renderOverrides();
  renderQuotaSelect();
  renderQuota();
  renderUsage();
}

// 顶部统计卡：三个数字都由现有数据汇总得出
function renderStats() {
  const requests = state.stats.reduce((s, x) => s + x.requests, 0);
  const tokens = state.stats.reduce((s, x) => s + x.tokens, 0);
  $('stat-requests').textContent = requests.toLocaleString();
  $('stat-tokens').textContent = tokens.toLocaleString();
  $('stat-overrides').textContent = state.overrides.length;
}

// 默认档表单：只在装载时回填 DOM 值；保存动作直接读 DOM（用户刚输入的就是最新值）
function renderDefault() {
  $('default-enabled').checked = state.defaultPolicy.enabled;
  $('default-quota').value = state.defaultPolicy.quotaLimit;
}

// 覆盖表 + 底部添加行
function renderOverrides() {
  const tbody = $('override-tbody');
  tbody.innerHTML = '';

  for (const ov of state.overrides) {
    const tr = document.createElement('tr');

    // 配额输入先建：开关的保存动作要读它的当前值（一行两个控件共享「整条保存」）
    const quotaInput = document.createElement('input');
    quotaInput.type = 'number';
    quotaInput.className = 'input quota-input';
    quotaInput.min = '0';
    quotaInput.value = ov.quotaLimit;

    const sw = buildSwitch(ov.enabled);

    // 一行内统一出口：无论动开关还是改配额，都按「开关新值 + 输入当前值」整条保存，
    // 避免只传一半字段把另一项冲回旧值
    const saveFromRow = (enabled) => {
      const v = Number(quotaInput.value);
      if (!Number.isInteger(v) || v < 0) {
        alert('配额上限需为非负整数');
        loadData();   // 回滚 DOM：把非法输入冲回 state 里的合法值
        return;
      }
      saveOverride(ov.robotId, {enabled, quotaLimit: v});
    };
    sw.querySelector('input').onchange = (e) => saveFromRow(e.target.checked);
    quotaInput.onchange = () => saveFromRow(sw.querySelector('input').checked);

    const tdName = document.createElement('td');
    tdName.textContent = robotName(ov.robotId);
    tdName.title = ov.robotId;   // 名字可能是映射回退的原始 id，title 里留底便于排查
    const tdSwitch = document.createElement('td');
    tdSwitch.appendChild(sw);
    const tdQuota = document.createElement('td');
    tdQuota.appendChild(quotaInput);
    const tdOp = document.createElement('td');
    const del = document.createElement('button');
    del.className = 'btn-link';
    del.textContent = '撤销覆盖';
    del.onclick = async () => {
      // 撤销语义：删除覆盖条目，该机器人回落默认档（额度与启停都回到兜底值）
      if (!confirm(`撤销「${robotName(ov.robotId)}」的覆盖？撤销后将回落默认档`)) return;
      try {
        await apiDeletePolicyOverride(ov.robotId);
        loadData();
      } catch (err) {
        alert(`撤销失败：${err.message}`);
      }
    };
    tdOp.appendChild(del);

    tr.append(tdName, tdSwitch, tdQuota, tdOp);
    tbody.appendChild(tr);
  }

  // 底部添加行：候选 = 尚未被覆盖的机器人；全部覆盖后隐藏整行
  const candidates = state.robots.filter(r => !state.overrides.some(o => o.robotId === r.id));
  $('override-add').classList.toggle('hidden', candidates.length === 0);
  const sel = $('add-robot');
  sel.innerHTML = '';
  for (const r of candidates) {
    const opt = document.createElement('option');
    opt.value = r.id;
    opt.textContent = r.name;
    sel.appendChild(opt);
  }
  // 每次渲染都按最新默认档预填，避免默认档改完后添加行还沿用旧值
  $('add-quota').value = state.defaultPolicy.quotaLimit;
}

// 配额查询下拉：全部机器人（未覆盖的也能查——limit 即默认档，正是验证兜底的入口）
function renderQuotaSelect() {
  const sel = $('quota-robot');
  sel.innerHTML = '';
  for (const r of state.robots) {
    const opt = document.createElement('option');
    opt.value = r.id;
    opt.textContent = r.name;
    sel.appendChild(opt);
  }
}

// 配额账本结果：limit/used/remaining 三张小卡；remaining=0 标红（.stat-value.danger）
function renderQuota() {
  const wrap = $('quota-stats');
  wrap.innerHTML = '';
  if (!state.quotaResult) return;   // 未查询时不渲染占位，等第一次点「查询」

  const q = state.quotaResult;
  const cap = document.createElement('div');
  cap.className = 'quota-caption';
  cap.textContent = `${robotName(q.robotId)}（${q.robotId}）`;
  wrap.appendChild(cap);

  const items = [
    {label: '配额上限 limit', value: q.limit},
    {label: '已用 used', value: q.used},
    {label: '剩余 remaining', value: q.remaining, danger: q.remaining === 0},
  ];
  for (const it of items) {
    const card = document.createElement('div');
    card.className = 'stat-card';
    const label = document.createElement('div');
    label.className = 'stat-label';
    label.textContent = it.label;
    const value = document.createElement('div');
    value.className = 'stat-value' + (it.danger ? ' danger' : '');
    value.textContent = it.value.toLocaleString();
    card.append(label, value);
    wrap.appendChild(card);
  }
}

// 用量统计：表 + 两张横向条形图
function renderUsage() {
  const tbody = $('usage-tbody');
  tbody.innerHTML = '';

  if (state.stats.length === 0) {
    const tr = document.createElement('tr');
    const td = document.createElement('td');
    td.colSpan = 3;
    td.className = 'empty';
    td.textContent = '暂无用量数据';
    tr.appendChild(td);
    tbody.appendChild(tr);
    $('chart-requests').innerHTML = '';
    $('chart-tokens').innerHTML = '';
    return;
  }

  for (const s of state.stats) {
    const tr = document.createElement('tr');
    const tdName = document.createElement('td');
    tdName.textContent = robotName(s.robotId);
    tdName.title = s.robotId;
    const tdReq = document.createElement('td');
    tdReq.textContent = s.requests.toLocaleString();
    const tdTok = document.createElement('td');
    tdTok.textContent = s.tokens.toLocaleString();
    tr.append(tdName, tdReq, tdTok);
    tbody.appendChild(tr);
  }

  // 两张图同源不同列：requests 赤陶橙、tokens 用 alt 换 info 蓝，视觉上区分口径
  barChart($('chart-requests'), state.stats.map(s => ({label: robotName(s.robotId), value: s.requests})), false);
  barChart($('chart-tokens'), state.stats.map(s => ({label: robotName(s.robotId), value: s.tokens})), true);
}

// 横向条形图（CSS 实现）：fill 宽度 = 占最大值的百分比；max 兜底 1，防全 0 时除零
function barChart(el, rows, alt) {
  el.innerHTML = '';
  const max = Math.max(...rows.map(r => r.value), 1);
  for (const r of rows) {
    const row = document.createElement('div');
    row.className = 'bar-row';
    const label = document.createElement('div');
    label.className = 'bar-label';
    label.textContent = r.label;
    const track = document.createElement('div');
    track.className = 'bar-track';
    const fill = document.createElement('div');
    fill.className = 'bar-fill' + (alt ? ' alt' : '');
    fill.style.width = (r.value / max * 100) + '%';
    const num = document.createElement('div');
    num.className = 'bar-num';
    num.textContent = r.value.toLocaleString();
    track.appendChild(fill);
    row.append(label, track, num);
    el.appendChild(row);
  }
}

// ---------- 业务动作 ----------
// 轻提示：按钮旁一行字，2 秒后消失（不用 alert，打断感太强）
function flashHint(el, text) {
  el.textContent = text;
  clearTimeout(flashHint._t);
  flashHint._t = setTimeout(() => { el.textContent = ''; }, 2000);
}

async function saveDefaultPolicy() {
  const enabled = $('default-enabled').checked;
  const v = Number($('default-quota').value);
  if (!Number.isInteger(v) || v < 0) {
    alert('配额上限需为非负整数');
    return;
  }
  try {
    await apiSavePolicyDefault({enabled, quotaLimit: v});
    flashHint($('default-hint'), '已保存');
    loadData();
  } catch (err) {
    alert(`保存失败：${err.message}`);
  }
}

// 按台覆盖统一入口：行内开关/配额/底部添加三条路都汇到这里，存完整页重拉
async function saveOverride(robotId, p) {
  try {
    await apiSavePolicyOverride(robotId, p);
    flashHint($('overrides-hint'), `已保存：${robotName(robotId)}`);
    loadData();
  } catch (err) {
    alert(`保存失败：${err.message}`);
  }
}

// 底部添加行：新覆盖默认启用，配额取输入框（renderOverrides 已按默认档预填）
async function addOverride() {
  const robotId = $('add-robot').value;
  if (!robotId) return;
  const v = Number($('add-quota').value);
  if (!Number.isInteger(v) || v < 0) {
    alert('配额上限需为非负整数');
    return;
  }
  await saveOverride(robotId, {enabled: true, quotaLimit: v});
}

async function queryQuota() {
  const robotId = $('quota-robot').value;
  if (!robotId) return;
  try {
    // apiQuota 响应（QuotaView）只有 limit/used/remaining，robotId 由页面自己补记供渲染标题
    state.quotaResult = {...await apiQuota(robotId), robotId};
    renderQuota();
  } catch (err) {
    alert(`查询失败：${err.message}`);
  }
}

// 开关公共件：theme 的 .switch 结构 = label.switch > input + span.slider
function buildSwitch(checked) {
  const label = document.createElement('label');
  label.className = 'switch';
  const input = document.createElement('input');
  input.type = 'checkbox';
  input.checked = checked;
  const slider = document.createElement('span');
  slider.className = 'slider';
  label.append(input, slider);
  return label;
}

// ---------- 事件绑定与初始化 ----------
function bindEvents() {
  $('btn-save-default').onclick = saveDefaultPolicy;
  $('btn-add-override').onclick = addOverride;
  $('btn-quota').onclick = queryQuota;
}

async function init() {
  bindEvents();
  // 机器人名映射走 apiRobots 第一页大页（100 条），与对话页同一口径，
  // 不直接摸 shared/mock.js——页面只经 api 层消费数据，切真实轨时这里不用改
  try {
    const resp = await apiRobots(1, 100);
    state.robots = (resp.robots || []).map(r => ({id: r.id, name: r.name}));
  } catch (err) {
    console.warn('[demo05] 拉取机器人列表失败：', err.message);   // 拉不到就回退显示 robotId，不挡治理数据
  }
  try {
    await loadData();
  } catch (err) {
    console.warn('[demo05] 治理数据加载失败：', err.message);
  }
}

init();
