/**
 * 观测与成本页逻辑（demo05 子页 observe/）。
 * 数据一律来自 apiGatewayInsight()——观测域没有真实端点（见 shared/api.js 契约块），
 * 恒为 mock；本页只做一件事：把网关的内部决策（分档 / Key 池 / 降级链）与流水、链路画出来。
 */

// ---------- state（单一来源，渲染函数只读这里） ----------
const state = {
  insight: null,   // apiGatewayInsight() 的完整返回 {tier, longtail, keys, fallbackChain, calls, trace}
};

const $ = (id) => document.getElementById(id);

// 状态文案 -> 徽标类（映射表只列本页会出现的状态，未命中的回落 badge-gray）
const CALL_STATUS_BADGE = {
  'OK': 'badge-ok',
  '长尾告警': 'badge-warn',
  '502 兜底穷尽': 'badge-danger',
};
const KEY_STATUS_BADGE = {
  '正常': 'badge-ok',
  '冷却中': 'badge-warn',
};

// ---------- 渲染层（只读 state） ----------

// 顶部四张统计卡：数字是网关自环调用的口径，不是机器人业务调用量
function renderStats() {
  const { tier, longtail, keys } = state.insight;
  const row = $('stat-row');
  row.innerHTML = '';
  row.appendChild(statCard('cheap 档调用', tier.cheap, '次'));
  row.appendChild(statCard('deep 档调用', tier.deep, '次'));
  row.appendChild(statCard('长尾告警（单次 token > 8000）', longtail, '次'));
  row.appendChild(statCard('Key 池', keys.length, '把', '429 冷却 10s 轮换'));
}

function statCard(label, value, unit, extra) {
  const card = document.createElement('div');
  card.className = 'stat-card';
  const l = document.createElement('div');
  l.className = 'stat-label';
  l.textContent = label;
  const v = document.createElement('div');
  v.className = 'stat-value';
  v.textContent = value;
  const u = document.createElement('span');
  u.className = 'unit';
  u.textContent = unit;
  v.appendChild(u);
  card.appendChild(l);
  card.appendChild(v);
  if (extra) {
    const e = document.createElement('div');
    e.className = 'stat-extra';
    e.textContent = extra;
    card.appendChild(e);
  }
  return card;
}

// 任务分档条形图：宽度 = 各档占两档最大值的百分比，对比才直观
function renderTierChart() {
  const { cheap, deep } = state.insight.tier;
  const max = Math.max(cheap, deep) || 1;   // 防除零：两档都为 0 时按 1 算比例
  const chart = $('tier-chart');
  chart.innerHTML = '';
  chart.appendChild(barRow('cheap 档', cheap, max, false));
  chart.appendChild(barRow('deep 档', deep, max, true));
}

function barRow(label, value, max, alt) {
  const row = document.createElement('div');
  row.className = 'bar-row';
  const l = document.createElement('div');
  l.className = 'bar-label';
  l.textContent = label;
  const track = document.createElement('div');
  track.className = 'bar-track';
  const fill = document.createElement('div');
  fill.className = 'bar-fill' + (alt ? ' alt' : '');
  fill.style.width = (value / max * 100) + '%';
  const num = document.createElement('div');
  num.className = 'bar-num';
  num.textContent = value + ' 次';
  track.appendChild(fill);
  row.appendChild(l);
  row.appendChild(track);
  row.appendChild(num);
  return row;
}

// Key 池表：打码 Key + 轮换状态；until 只有冷却中的 Key 才有，正常 Key 显示 -
function renderKeys() {
  const tbody = $('key-tbody');
  tbody.innerHTML = '';
  for (const k of state.insight.keys) {
    const tr = document.createElement('tr');
    tr.appendChild(td(k.key, 'mono'));
    const st = document.createElement('td');
    st.appendChild(badge(k.status, KEY_STATUS_BADGE[k.status] || 'badge-gray'));
    tr.appendChild(st);
    tr.appendChild(td(k.until || '-'));
    tbody.appendChild(tr);
  }
}

// 降级候选链：候选顺序来自数据（fallbackChain），链尾固定是穷尽出口
function renderChain() {
  const box = $('fallback-chain');
  box.innerHTML = '';
  state.insight.fallbackChain.forEach((model, i) => {
    if (i > 0) box.appendChild(chainArrow());
    box.appendChild(chainNode(model, false));
  });
  // 「502 兜底穷尽」不是候选之一，是候选全挂后的固定出口，所以不进数据、写死在链尾
  box.appendChild(chainArrow());
  box.appendChild(chainNode('502 兜底穷尽', true));
}

function chainNode(text, tail) {
  const el = document.createElement('span');
  el.className = 'chain-node' + (tail ? ' chain-node-tail' : '');
  el.textContent = text;
  return el;
}

function chainArrow() {
  const el = document.createElement('span');
  el.className = 'chain-arrow';
  el.textContent = '→';
  return el;
}

// 调用流水表：状态列按文案映射徽标色（OK 绿 / 长尾黄 / 穷尽红）
function renderCalls() {
  const tbody = $('call-tbody');
  tbody.innerHTML = '';
  for (const c of state.insight.calls) {
    const tr = document.createElement('tr');
    tr.appendChild(td(c.at));
    tr.appendChild(td(c.robot));
    tr.appendChild(td(c.model, 'mono'));
    const tierCell = document.createElement('td');
    tierCell.appendChild(badge(c.tier, c.tier === 'cheap' ? 'badge-gray' : 'badge-info'));
    tr.appendChild(tierCell);
    tr.appendChild(td(c.prompt));
    tr.appendChild(td(c.completion));
    tr.appendChild(td(c.tookMs + ' ms'));
    const stCell = document.createElement('td');
    stCell.appendChild(badge(c.status, CALL_STATUS_BADGE[c.status] || 'badge-gray'));
    tr.appendChild(stCell);
    tbody.appendChild(tr);
  }
}

// 链路卡：第一行 traceId（三跳共用），下面每跳一行 span（名称 / 耗时 / 说明）
function renderTrace() {
  const { traceId, spans } = state.insight.trace;
  const box = $('trace-box');
  box.innerHTML = '';
  const kv = document.createElement('div');
  kv.className = 'kv';
  const k = document.createElement('span');
  k.className = 'k';
  k.textContent = 'traceId';
  const v = document.createElement('span');
  v.className = 'v mono';
  v.textContent = traceId;
  kv.appendChild(k);
  kv.appendChild(v);
  box.appendChild(kv);
  for (const s of spans) {
    const row = document.createElement('div');
    row.className = 'span-row';
    const name = document.createElement('span');
    name.className = 'span-name';
    name.textContent = s.span;
    const took = document.createElement('span');
    took.className = 'span-took';
    took.textContent = s.tookMs + ' ms';
    const note = document.createElement('span');
    note.className = 'span-note';
    note.textContent = s.note;
    row.appendChild(name);
    row.appendChild(took);
    row.appendChild(note);
    box.appendChild(row);
  }
}

// ---------- 小工具 ----------

function td(text, cls) {
  const el = document.createElement('td');
  if (cls) el.className = cls;
  el.textContent = text;
  return el;
}

function badge(text, cls) {
  const el = document.createElement('span');
  el.className = 'badge ' + cls;
  el.textContent = text;
  return el;
}

// ---------- 初始化 ----------

async function init() {
  // 无真实端点可降级（api.js 观测域恒 mock），失败只可能是脚本环境异常，记 console 即可
  try {
    state.insight = await apiGatewayInsight();
    renderStats();
    renderTierChart();
    renderKeys();
    renderChain();
    renderCalls();
    renderTrace();
  } catch (err) {
    console.warn('[demo05/observe] 观测数据加载失败：', err.message);
  }
}

init();
