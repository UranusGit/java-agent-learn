/**
 * 机器人管理页逻辑（左侧导航「机器人」）。
 * 接口契约唯一锚点在 shared/api.js 头部注释块；数据源开关（MOCK）也在那里。
 * 本页三视图由 view 对象调度：list 表格分页 / form 创建+编辑共用 / detail 只读详情。
 */

// ---------- state（单一来源，渲染函数只读这里） ----------
const PAGE_SIZE = 10;   // 每页固定 10 条，服务端分页
const $ = (id) => document.getElementById(id);

const state = {
  page: 1,
  total: 0,
  rows: [],       // 当前页全字段行：列表接口窄字段，逐台拉详情补全（见 loadList）
  loading: true,  // 首屏拉列表中，避免先闪「还没有机器人」空态
  error: null,    // 列表加载失败信息（null=正常）
  models: [],     // 表单模型下拉选项：apiModels() 过滤 enabled=true
  tools: [],      // 表单工具多选项：apiTools() 全量，health 非 UP 禁用
  editBase: null, // 编辑视图的原始详情：保存是全量覆盖语义，靠它保住 createTime/preset
  detail: null,   // 详情视图数据
  saving: false,  // 保存按钮防连点
};

// 视图调度：mode ∈ list|form|detail；id 只在 form/detail 有意义（null=新建）
const view = {mode: 'list', id: null};

// ---------- 视图调度 ----------
function renderView() {
  const inList = view.mode === 'list';
  $('list-card').classList.toggle('hidden', !inList);
  const listBox = $('list-box');
  const viewBox = $('view-box');
  listBox.innerHTML = '';
  viewBox.innerHTML = '';
  if (inList) renderList(listBox);
  else if (view.mode === 'form') renderForm(viewBox);
  else if (view.mode === 'detail') renderDetail(viewBox);
}

// ---------- 列表视图 ----------
async function loadList() {
  state.loading = true;
  state.error = null;
  try {
    const resp = await apiRobots(state.page, PAGE_SIZE);
    // 删完当前页最后一条时往回退一页，避免停在空页上
    if (!resp.robots?.length && state.page > 1) {
      state.page -= 1;
      return loadList();
    }
    state.total = resp.total || 0;
    // 列表接口只回 {id,name,createTime}（真实契约窄字段），模型/启用/预置列需逐台补详情；
    // 真实轨详情也只回四个字段，缺失列按「—/关」渲染（契约差异见 api.js 契约块）
    state.rows = await Promise.all((resp.robots || []).map(async (r) => {
      const d = await apiRobotDetail(r.id);
      return d ? {...r, ...d} : r;   // 详情恰好查不到（刚被删）时保留列表行兜底
    }));
  } catch (err) {
    state.rows = [];
    state.total = 0;
    state.error = err.message;
  }
  state.loading = false;
  renderView();
}

function renderList(box) {
  if (state.loading) {
    box.appendChild(emptyLine('加载中…'));
    return;
  }
  if (state.error) {
    box.appendChild(emptyLine(`加载失败：${state.error}`));
    // 真实轨已知坑：后端 GET /robots 还在用 @RequestBody 时前端必收 400（见 api.js 契约块）
    const hint = document.createElement('div');
    hint.className = 'field-hint';
    hint.style.textAlign = 'center';
    hint.textContent = '若状态码为 400：后端 GET /robots 仍是 @RequestBody 写法，需改 @RequestParam（见 api.js 契约块）';
    box.appendChild(hint);
    return;
  }
  if (state.rows.length === 0) {
    box.appendChild(emptyLine('还没有机器人，点右上角创建'));
    return;
  }
  box.appendChild(buildTable());
  renderPager(box);
}

function buildTable() {
  const table = document.createElement('table');
  table.className = 'table';

  const thead = document.createElement('thead');
  const hrow = document.createElement('tr');
  for (const h of ['ID', '名称', '模型', '启用', '创建时间', '操作']) {
    const th = document.createElement('th');
    th.textContent = h;
    hrow.appendChild(th);
  }
  thead.appendChild(hrow);
  table.appendChild(thead);

  const tbody = document.createElement('tbody');
  for (const r of state.rows) {
    const tr = document.createElement('tr');

    // ID
    const tdId = document.createElement('td');
    tdId.className = 'mono';
    tdId.textContent = r.id;
    tr.appendChild(tdId);

    // 名称 + 「预置」徽标（预置机器人来自平台内置，徽标提醒来源）
    const tdName = document.createElement('td');
    const nameWrap = document.createElement('div');
    nameWrap.className = 'name-cell';
    const nameEl = document.createElement('span');
    nameEl.textContent = r.name;
    nameWrap.appendChild(nameEl);
    if (r.preset) {
      const badge = document.createElement('span');
      badge.className = 'badge badge-info';
      badge.textContent = '预置';
      nameWrap.appendChild(badge);
    }
    tdName.appendChild(nameWrap);
    tr.appendChild(tdName);

    // 模型（真实轨列表/详情都不回该字段，缺省显示 —）
    const tdModel = document.createElement('td');
    tdModel.textContent = r.model || '—';
    tr.appendChild(tdModel);

    // 启用开关：change 即全量保存（apiUpdateRobot），失败回弹
    const tdEnable = document.createElement('td');
    tdEnable.appendChild(buildSwitch(r));
    tr.appendChild(tdEnable);

    // 创建时间
    const tdTime = document.createElement('td');
    tdTime.textContent = fmtTime(r.createTime);
    tr.appendChild(tdTime);

    // 操作：对话 | 编辑 | 详情 | 删除
    const tdOp = document.createElement('td');
    const ops = document.createElement('div');
    ops.className = 'table-op';
    ops.appendChild(opLink('对话', () => { window.location.href = `../?robot=${r.id}`; }));
    ops.appendChild(opLink('编辑', () => openForm(r.id)));
    ops.appendChild(opLink('详情', () => openDetail(r.id)));
    ops.appendChild(opLink('删除', () => removeRobot(r)));
    tdOp.appendChild(ops);
    tr.appendChild(tdOp);

    tbody.appendChild(tr);
  }
  table.appendChild(tbody);
  return table;
}

function buildSwitch(r) {
  const label = document.createElement('label');
  label.className = 'switch';
  const input = document.createElement('input');
  input.type = 'checkbox';
  input.checked = !!r.enable;
  input.onchange = () => toggleEnable(r, input.checked, input);
  const slider = document.createElement('span');
  slider.className = 'slider';
  label.appendChild(input);
  label.appendChild(slider);
  return label;
}

function opLink(text, fn) {
  const b = document.createElement('button');
  b.className = 'btn-link';
  b.textContent = text;
  b.onclick = fn;
  return b;
}

async function toggleEnable(row, checked, inputEl) {
  try {
    // 全量覆盖语义：必须带上原对象全部字段，否则 mock 轨会把没带的字段抹掉
    await apiUpdateRobot({...row, enable: checked});
    row.enable = checked;
  } catch (err) {
    inputEl.checked = !checked;   // 保存失败把开关拨回去
    alert(`保存失败：${err.message}`);
  }
}

async function removeRobot(row) {
  if (!confirm(`删除机器人 ${row.name}？该操作不可恢复`)) return;
  try {
    await apiDeleteRobot(row.id);
    await loadList();
  } catch (err) {
    alert(`删除失败：${err.message}`);
  }
}

function renderPager(box) {
  const pages = Math.max(1, Math.ceil(state.total / PAGE_SIZE));
  const pager = document.createElement('div');
  pager.className = 'pager';

  const total = document.createElement('span');
  total.className = 'total';
  total.textContent = `共 ${state.total} 条 · 每页 ${PAGE_SIZE} 条`;
  pager.appendChild(total);

  const prev = document.createElement('button');
  prev.textContent = '上一页';
  prev.disabled = state.page <= 1;
  prev.onclick = () => { state.page -= 1; loadList(); };
  pager.appendChild(prev);

  for (let p = 1; p <= pages; p++) {
    const b = document.createElement('button');
    b.textContent = String(p);
    if (p === state.page) b.className = 'active';
    b.onclick = () => { state.page = p; loadList(); };
    pager.appendChild(b);
  }

  const next = document.createElement('button');
  next.textContent = '下一页';
  next.disabled = state.page >= pages;
  next.onclick = () => { state.page += 1; loadList(); };
  pager.appendChild(next);

  box.appendChild(pager);
}

// ---------- 表单视图（创建与编辑共用） ----------
// 进入表单：id=null 创建 / 其余编辑。表单依赖模型册子与工具目录，先拉齐再渲染。
async function openForm(id) {
  view.mode = 'form';
  view.id = id;
  state.saving = false;
  try {
    const [models, tools] = await Promise.all([apiModels(), apiTools()]);
    state.models = models.filter(m => m.enabled);   // 下拉只列启用中的模型
    state.tools = tools;
    state.editBase = null;
    if (id) {
      state.editBase = await apiRobotDetail(id);
      if (!state.editBase) { backToList(); return; }   // 机器人刚被删，别渲染空表单
    }
  } catch (err) {
    alert(`表单数据加载失败：${err.message}`);
    return;
  }
  renderView();
}

function renderForm(box) {
  const isEdit = !!view.id;
  const base = state.editBase;

  box.appendChild(buildBackBar());

  const card = document.createElement('div');
  card.className = 'card';

  const title = document.createElement('div');
  title.className = 'card-title';
  title.textContent = isEdit ? `编辑机器人：${base.name}` : '新建机器人';
  card.appendChild(title);

  card.appendChild(buildField('名称', buildInput('f-name', base?.name, '例如：周报整理员')));
  card.appendChild(buildField('描述', buildInput('f-desc', base?.description, '一句话介绍这台机器人做什么')));

  const ta = document.createElement('textarea');
  ta.id = 'f-prompt';
  ta.className = 'textarea';
  ta.value = base?.prompt || '';
  ta.placeholder = '写给机器人的系统提示词，例如：你是一位资深的旅行规划师…';
  card.appendChild(buildField('系统提示词', ta));

  // 模型下拉：value=id，展示也用 id（册子里的模型以 id 为业务标识）
  const sel = document.createElement('select');
  sel.id = 'f-model';
  sel.className = 'select';
  for (const m of state.models) {
    const opt = document.createElement('option');
    opt.value = m.id;
    opt.textContent = m.id;
    sel.appendChild(opt);
  }
  if (base?.model && !state.models.some(m => m.id === base.model)) {
    // 原模型已不在启用册子：补一个选项保住回显值，否则一保存就把模型改丢
    const opt = document.createElement('option');
    opt.value = base.model;
    opt.textContent = `${base.model}（已不在启用册子）`;
    sel.appendChild(opt);
  }
  if (base?.model) sel.value = base.model;
  const modelBody = document.createElement('div');
  modelBody.appendChild(sel);
  modelBody.appendChild(hintLine('下拉数据来自「模型」页的模型册子', '../models/', '去模型册子 →'));
  card.appendChild(buildField('模型', modelBody));

  // 工具多选：一行一个，health 非 UP 禁用（选了也不会被执行，直接不让勾）
  const toolBox = document.createElement('div');
  toolBox.id = 'f-tools';
  for (const t of state.tools) {
    const up = t.health === 'UP';
    const row = document.createElement('label');
    row.className = 'tool-row' + (up ? '' : ' tool-off');
    const cb = document.createElement('input');
    cb.type = 'checkbox';
    cb.value = t.name;
    cb.disabled = !up;
    cb.checked = (base?.tools || []).includes(t.name);
    const nameEl = document.createElement('span');
    nameEl.textContent = t.name;
    const descEl = document.createElement('span');
    descEl.className = 'tool-desc';
    descEl.textContent = t.description;
    row.appendChild(cb);
    row.appendChild(nameEl);
    row.appendChild(descEl);
    toolBox.appendChild(row);
  }
  const toolBody = document.createElement('div');
  toolBody.appendChild(toolBox);
  toolBody.appendChild(hintLine('生效集合 = 运维白名单 ∩ 此处勾选（见「工具」页）', '../tools/', '去工具仓库 →'));
  card.appendChild(buildField('工具', toolBody));

  // 启用开关：仅编辑视图显示——创建时后端固定落 enable=false（mock 轨同理）
  if (isEdit) {
    const sw = document.createElement('label');
    sw.className = 'switch';
    const cb = document.createElement('input');
    cb.id = 'f-enable';
    cb.type = 'checkbox';
    cb.checked = !!base.enable;
    const slider = document.createElement('span');
    slider.className = 'slider';
    sw.appendChild(cb);
    sw.appendChild(slider);
    card.appendChild(buildField('启用', sw));
  }

  const errLine = document.createElement('div');
  errLine.id = 'form-error';
  errLine.className = 'form-error hidden';
  card.appendChild(errLine);

  const actions = document.createElement('div');
  actions.className = 'form-actions';
  const saveBtn = document.createElement('button');
  saveBtn.id = 'btn-save';
  saveBtn.className = 'btn btn-primary';
  saveBtn.textContent = isEdit ? '保存' : '创建';
  saveBtn.onclick = saveForm;
  actions.appendChild(saveBtn);
  card.appendChild(actions);

  box.appendChild(card);
}

async function saveForm() {
  if (state.saving) return;
  const isEdit = !!view.id;   // 先捕获：backToList 会清掉 view.id，之后就没法区分了
  const name = $('f-name').value.trim();
  if (!name) { showFormError('名称必填'); return; }
  const fields = {
    name,
    description: $('f-desc').value.trim(),
    prompt: $('f-prompt').value,
    model: $('f-model').value,
    tools: [...document.querySelectorAll('#f-tools input:checked')].map(i => i.value),
  };

  state.saving = true;
  $('btn-save').disabled = true;
  try {
    if (isEdit) {
      // 编辑：以 editBase 打底整对象提交（全量覆盖语义），保住 id/createTime/preset 不被抹掉
      const robot = {...state.editBase, ...fields, enable: $('f-enable').checked};
      await apiUpdateRobot(robot);
    } else {
      // 创建不传 enable：后端固定落 false（mock 轨同样强制 false）
      await apiCreateRobot(fields);
    }
    backToList();
    if (!isEdit) state.page = 1;   // 新建后回第一页，让最新的机器人立刻可见；编辑留在原页
    await loadList();
  } catch (err) {
    showFormError(`保存失败：${err.message}`);
  } finally {
    state.saving = false;
    const btn = $('btn-save');      // 保存成功已切回列表，按钮可能不在 DOM 里了
    if (btn) btn.disabled = false;
  }
}

function showFormError(msg) {
  const el = $('form-error');
  el.textContent = msg;
  el.classList.remove('hidden');
}

// ---------- 详情视图 ----------
async function openDetail(id) {
  view.mode = 'detail';
  view.id = id;
  state.detail = null;
  renderView();   // 先出「加载中」占位，再等详情回来重渲
  try {
    state.detail = await apiRobotDetail(id);
  } catch (err) {
    state.detail = {error: err.message};
  }
  renderView();
}

function renderDetail(box) {
  box.appendChild(buildBackBar());

  const card = document.createElement('div');
  card.className = 'card';
  const title = document.createElement('div');
  title.className = 'card-title';
  title.textContent = '机器人详情';
  card.appendChild(title);

  const d = state.detail;
  if (!d) {
    card.appendChild(emptyLine('加载中…'));
    box.appendChild(card);
    return;
  }
  if (d.error) {
    card.appendChild(emptyLine(`加载失败：${d.error}`));
    box.appendChild(card);
    return;
  }

  kvRow(card, 'ID', d.id || '—', true);
  kvRow(card, '名称', d.name || '—');
  kvRow(card, '描述', d.description || '—');
  kvRow(card, '系统提示词', d.prompt || '—');   // .kv .v 自带 pre-wrap，多行提示词原样展示
  kvRow(card, '模型', d.model || '—');
  // 绑定工具：顿号连接名称列表（真实轨详情无 tools 字段，回 —）
  kvRow(card, '绑定工具', (d.tools || []).length ? d.tools.join('、') : '—');
  // 是否启用：badge（真实轨无 enable 字段，回 未知）
  const badge = document.createElement('span');
  badge.className = 'badge ' + (d.enable ? 'badge-ok' : 'badge-gray');
  badge.textContent = d.enable === undefined ? '未知' : d.enable ? '已启用' : '已停用';
  kvRow(card, '是否启用', badge);
  kvRow(card, '创建时间', fmtTime(d.createTime));
  kvRow(card, '类型', d.preset === undefined ? '—' : d.preset ? '预置' : '自建');

  box.appendChild(card);
}

// ---------- 通用小件 ----------
function kvRow(card, k, v, mono) {
  const row = document.createElement('div');
  row.className = 'kv';
  const ke = document.createElement('span');
  ke.className = 'k';
  ke.textContent = k;
  const ve = document.createElement('span');
  ve.className = 'v' + (mono ? ' mono' : '');
  if (v instanceof Node) ve.appendChild(v);
  else ve.textContent = v;
  row.appendChild(ke);
  row.appendChild(ve);
  card.appendChild(row);
}

function buildField(labelText, bodyEl) {
  const field = document.createElement('div');
  field.className = 'field';
  const label = document.createElement('label');
  label.textContent = labelText;
  field.appendChild(label);
  const body = document.createElement('div');
  body.className = 'field-body';
  body.appendChild(bodyEl);
  field.appendChild(body);
  return field;
}

function buildInput(id, value, placeholder) {
  const input = document.createElement('input');
  input.id = id;
  input.className = 'input';
  input.value = value || '';
  if (placeholder) input.placeholder = placeholder;
  return input;
}

function buildBackBar() {
  const bar = document.createElement('div');
  bar.className = 'back-bar';
  const btn = document.createElement('button');
  btn.className = 'btn';
  btn.textContent = '← 返回列表';
  btn.onclick = backToList;
  bar.appendChild(btn);
  return bar;
}

function emptyLine(text) {
  const el = document.createElement('div');
  el.className = 'empty';
  el.textContent = text;
  return el;
}

function hintLine(text, linkHref, linkText) {
  const el = document.createElement('div');
  el.className = 'field-hint';
  el.textContent = text;
  if (linkHref) {
    el.appendChild(document.createTextNode('　'));
    const a = document.createElement('a');
    a.href = linkHref;
    a.textContent = linkText;
    a.className = 'field-hint-link';
    el.appendChild(a);
  }
  return el;
}

function fmtTime(t) {
  if (!t) return '—';
  // mock/真实轨都给 ISO 形态（2026-10-06T09:30:00），直接裁字符串，不走 Date 免得时区漂移
  return String(t).replace('T', ' ').slice(0, 16);
}

function backToList() {
  view.mode = 'list';
  view.id = null;
  state.editBase = null;
  state.detail = null;
  renderView();
}

// ---------- 初始化 ----------
function bindEvents() {
  $('btn-add').onclick = () => openForm(null);
}

async function init() {
  bindEvents();
  await loadList();
}

init();
