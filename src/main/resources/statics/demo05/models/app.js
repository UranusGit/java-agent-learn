/**
 * 模型册子页逻辑（demo05 平台子页：LLM 网关可用模型注册表）。
 * 接口契约唯一锚点在 shared/api.js 头部注释块；模型册子为文档 04 篇契约、后端未实现，走 mock 轨。
 * 页面只做一件事：运维维护这张注册表——上新 / 改上游指向 / 停售复售 / 下架。
 * 语义：在售（enabled=true）才会被网关路由选中；停售不删档案，只是被路由过滤。
 */

// ---------- state（单一来源，渲染函数只读这里） ----------
const state = {
  models: [],     // 册子全量 [{id, chatUrl, upstreamModel, enabled}]
  view: 'list',   // 'list'=注册表表格 | 'form'=新建/编辑表单
  editing: null,  // 表单正在编辑的行（副本）；view='form' 且为 null 表示新建
  saving: false,  // 保存请求在途标志，防双击重复提交
};

const $ = (id) => document.getElementById(id);

// ---------- 渲染层（只读 state；一律 createElement + textContent，不拼 HTML 字符串） ----------
function render() {
  if (state.view === 'form') renderForm();
  else renderList();
}

// 列表视图：注册表表格
function renderList() {
  $('btn-add').classList.remove('hidden');   // 表单视图期间隐藏「上新」，回列表恢复
  $('view-box').classList.add('hidden');
  const box = $('list-box');
  box.classList.remove('hidden');
  box.innerHTML = '';

  if (state.models.length === 0) {
    const empty = document.createElement('div');
    empty.className = 'empty';
    empty.textContent = '册子还是空的——点右上角「＋ 上新模型」登记第一条可用模型';
    box.appendChild(empty);
    return;
  }

  const table = document.createElement('table');
  table.className = 'table models-table';

  const thead = document.createElement('thead');
  const headRow = document.createElement('tr');
  for (const text of ['声明名', '上游地址', '上游模型', '在售', '操作']) {
    const th = document.createElement('th');
    th.textContent = text;
    headRow.appendChild(th);
  }
  thead.appendChild(headRow);
  table.appendChild(thead);

  const tbody = document.createElement('tbody');
  for (const m of state.models) tbody.appendChild(modelRow(m));
  table.appendChild(tbody);

  box.appendChild(table);
}

// 一行模型。m 是 state.models 里的行对象（开关/按钮回调都闭包引用它）
function modelRow(m) {
  const tr = document.createElement('tr');
  if (!m.enabled) tr.className = 'off';   // 停售行整行淡化：还在册但已被路由过滤

  // 声明名：主键，机器人按它引用模型
  const tdId = document.createElement('td');
  tdId.className = 'mono id-cell';
  tdId.textContent = m.id;
  tr.appendChild(tdId);

  // 上游地址 / 上游模型：网关转发时真正打过去的两个值
  const tdUrl = document.createElement('td');
  tdUrl.className = 'mono';
  tdUrl.textContent = m.chatUrl;
  tr.appendChild(tdUrl);

  const tdUp = document.createElement('td');
  tdUp.className = 'mono';
  tdUp.textContent = m.upstreamModel;
  tr.appendChild(tdUp);

  // 在售开关：拨动即保存——停售/复售是运维高频轻动作，不值得先进表单再保存
  const tdSw = document.createElement('td');
  tdSw.appendChild(buildSwitch(!!m.enabled, (input) => toggleEnabled(m, input)));
  tr.appendChild(tdSw);

  // 操作列：编辑进表单；删除带风险确认（见 removeModel）
  const tdOp = document.createElement('td');
  const op = document.createElement('div');
  op.className = 'table-op';
  op.appendChild(linkBtn('编辑', () => openForm(m)));
  op.appendChild(linkBtn('删除', () => removeModel(m)));
  tdOp.appendChild(op);
  tr.appendChild(tdOp);

  return tr;
}

// 开关控件：.switch 结构照 theme.css（label > input + slider）
function buildSwitch(checked, onChange, inputId) {
  const label = document.createElement('label');
  label.className = 'switch';
  const input = document.createElement('input');
  input.type = 'checkbox';
  input.checked = checked;
  input.onchange = () => onChange(input);
  const slider = document.createElement('span');
  slider.className = 'slider';
  label.appendChild(input);
  label.appendChild(slider);
  if (inputId) input.id = inputId;
  return label;
}

// 操作列的文字按钮
function linkBtn(text, onClick) {
  const b = document.createElement('button');
  b.className = 'btn-link';
  b.textContent = text;
  b.onclick = onClick;
  return b;
}

// ---------- 表单视图（新建/编辑共用一个渲染，差异只在 editing 是否为 null） ----------
function renderForm() {
  $('btn-add').classList.add('hidden');
  $('list-box').classList.add('hidden');
  const box = $('view-box');
  box.classList.remove('hidden');
  box.innerHTML = '';

  const m = state.editing;

  // 返回条
  const back = document.createElement('button');
  back.className = 'btn-back';
  back.textContent = '← 返回册子';
  back.onclick = showList;
  box.appendChild(back);

  // 声明名：主键。编辑态禁改——机器人按它引用模型，改声明名等于整台换模型
  box.appendChild(field('声明名', textInput('f-id', m ? m.id : '', {disabled: !!m}),
    '平台内部模型名，机器人在「机器人」页按它选模型；创建后不可改'));

  // 上游地址：网关实际转发的 chat/completions 端点
  box.appendChild(field('上游地址', textInput('f-url', m ? m.chatUrl : '',
    {placeholder: 'https://api.deepseek.com/chat/completions'})));

  // 上游模型：转发请求体里的真实 model 参数，可与声明名不同
  box.appendChild(field('上游模型', textInput('f-upstream', m ? m.upstreamModel : '',
    {placeholder: 'deepseek-v4-flash'}),
    '发给上游 API 的真实 model 参数，可与声明名不同'));

  // 在售：新模型默认在售——「上新即生效」是本页默认语义
  const sw = buildSwitch(m ? !!m.enabled : true, () => {}, 'f-enabled');
  box.appendChild(field('在售', sw, m ? null : '停售的模型会被网关路由过滤，不接上新流量'));

  // 错误行 + 动作条
  const err = document.createElement('div');
  err.id = 'form-error';
  err.className = 'form-error hidden';
  box.appendChild(err);

  const actions = document.createElement('div');
  actions.className = 'form-actions';
  const btnCancel = document.createElement('button');
  btnCancel.className = 'btn';
  btnCancel.textContent = '取消';
  btnCancel.onclick = showList;
  const btnSave = document.createElement('button');
  btnSave.id = 'btn-save';
  btnSave.className = 'btn btn-primary';
  btnSave.textContent = '保存';
  btnSave.onclick = saveForm;
  actions.appendChild(btnCancel);
  actions.appendChild(btnSave);
  box.appendChild(actions);
}

// .field 一行：左 label（点击聚焦控件）+ 右 field-body（控件 + 可选 hint）
function field(labelText, control, hint) {
  const wrap = document.createElement('div');
  wrap.className = 'field';
  const label = document.createElement('label');
  label.textContent = labelText;
  if (control.id) label.htmlFor = control.id;   // 点标签聚焦输入框
  wrap.appendChild(label);
  const body = document.createElement('div');
  body.className = 'field-body';
  body.appendChild(control);
  if (hint) {
    const h = document.createElement('div');
    h.className = 'field-hint';
    h.textContent = hint;
    body.appendChild(h);
  }
  wrap.appendChild(body);
  return wrap;
}

function textInput(id, value, {placeholder = '', disabled = false} = {}) {
  const el = document.createElement('input');
  el.id = id;
  el.className = 'input';
  el.value = value;
  el.placeholder = placeholder;
  el.disabled = disabled;
  return el;
}

// ---------- 业务动作 ----------
// 在售开关：先保存、成功才更新 state 并重渲染；失败把开关拨回去（界面不能和数据源说两套话）
async function toggleEnabled(m, input) {
  const next = {...m, enabled: input.checked};
  try {
    await apiSaveModel(next, false);   // 整行更新（isNew=false），声明名不变
    const i = state.models.findIndex(x => x.id === m.id);
    if (i >= 0) state.models[i] = next;
    renderList();   // 重渲染以套用停售行的淡化态
  } catch (err) {
    input.checked = !input.checked;    // 保存失败把开关拨回去
    alert(`保存失败：${err.message}`);
  }
}

// 下架：册子里删行；绑定了机器人的先在确认框把风险说在前头
async function removeModel(m) {
  const using = robotsUsingModel(m.id);
  const tip = using.length > 0
    ? `下架模型「${m.id}」？可能有机器人正在使用该模型（${using.map(r => r.name).join('、')}），删除后这些机器人将无法路由。`
    : `下架模型「${m.id}」？删除后机器人将无法再按这个名字引用它。`;
  if (!confirm(tip)) return;
  try {
    await apiDeleteModel(m.id);
    await refreshModels();   // 删完回拉全量，让数据源当唯一真相
    renderList();
  } catch (err) {
    alert(`删除失败：${err.message}`);
  }
}

// 查还有哪些机器人绑定该模型：mock 轨直接读 mock.robots（绑定字段是 model）；接真实轨后换成对应查询接口
function robotsUsingModel(modelId) {
  if (typeof mock === 'undefined' || !Array.isArray(mock.robots)) return [];
  return mock.robots.filter(r => r.model === modelId);
}

function openForm(m) {
  state.editing = m ? {...m} : null;   // 副本进表单：取消时不会碰到列表行
  state.view = 'form';
  renderForm();
}

function showList() {
  state.view = 'list';
  renderList();
}

async function saveForm() {
  if (state.saving) return;
  const err = $('form-error');
  err.textContent = '';
  err.classList.add('hidden');

  // 表单值在 DOM 里，提交时收进普通对象——mock/真实轨的 apiSaveModel 都吃这个形态
  const m = {
    id: $('f-id').value.trim(),
    chatUrl: $('f-url').value.trim(),
    upstreamModel: $('f-upstream').value.trim(),
    enabled: $('f-enabled').checked,
  };

  // 校验：声明名是主键、会拼进 URL、被机器人引用——必填且不许空白字符
  if (!m.id) return showFormError('声明名必填');
  if (/\s/.test(m.id)) return showFormError('声明名不能包含空格');
  if (!state.editing && state.models.some(x => x.id === m.id)) {
    return showFormError(`声明名「${m.id}」已在册，换一个`);   // 新建撞主键当场拦，不等保存报错
  }

  state.saving = true;
  $('btn-save').disabled = true;
  try {
    await apiSaveModel(m, !state.editing);
    await refreshModels();
    showList();   // 回列表（refreshModels 已拉到最新全量）
  } catch (e) {
    showFormError(`保存失败：${e.message}`);
  } finally {
    state.saving = false;
    $('btn-save').disabled = false;
  }
}

function showFormError(msg) {
  const err = $('form-error');
  err.textContent = msg;
  err.classList.remove('hidden');
  return undefined;   // 让 saveForm 里可以 return showFormError(...) 提前退出
}

// 拉全量进 state（不渲染；渲染由调用方按当前视图决定）
async function refreshModels() {
  try {
    state.models = (await apiModels()) || [];
  } catch (err) {
    console.warn('[demo05] 拉取模型册子失败：', err.message);
  }
}

// ---------- 事件绑定与初始化 ----------
function bindEvents() {
  $('btn-add').onclick = () => openForm(null);
}

async function init() {
  bindEvents();
  await refreshModels();
  render();
}

init();
