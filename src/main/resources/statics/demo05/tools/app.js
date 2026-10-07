/**
 * 工具仓库页逻辑（平台工具目录 + 运维白名单 + 调用审计，页内三 tab）。
 * 接口契约唯一锚点在 shared/api.js 头部注释块；数据源开关（MOCK）也在那里。
 * 数据骨架 = apiTools() 全量目录；白名单 tab 是"全量目录 × 当前白名单"的勾选交集，
 * 勾选先落草稿、点保存才提交；审计按 robotId 过滤独立拉取。
 * Schema / 试运行弹窗动态创建，点 mask 空白关闭。
 */

// ---------- state（单一来源，渲染函数只读这里） ----------
const state = {
  tools: [],            // 平台全量工具 [{name, description, inputSchema, health}]
  whitelist: [],        // 已保存的运维白名单（工具名数组）
  wlChecked: new Set(), // 白名单页勾选草稿：改动先落这里，保存后才转正（防误点立即生效）
  auditFilter: '',      // 审计过滤 robotId（'' = 查全部）
};

const $ = (id) => document.getElementById(id);

// ---------- tab 切换 ----------
// tab 按钮的 data-tab 与面板 id（#tab-xxx）一一对应；切换只动 hidden，不销毁重建
function switchTab(name) {
  for (const btn of document.querySelectorAll('.tab')) {
    btn.classList.toggle('active', btn.dataset.tab === name);
  }
  for (const panel of document.querySelectorAll('.tab-panel')) {
    panel.classList.toggle('hidden', panel.id !== 'tab-' + name);
  }
}

// ---------- 小工具 ----------
function linkBtn(text, onClick) {
  const b = document.createElement('button');
  b.className = 'btn-link';
  b.textContent = text;
  b.onclick = onClick;
  return b;
}

function cell(text, mono) {
  const td = document.createElement('td');
  if (mono) td.className = 'mono';
  td.textContent = text ?? '';
  return td;
}

// 入参列：超长 JSON 在单元格内省略，悬浮靠 title 看全文（不弹窗，代价最小的查看方式）
function clipCell(text) {
  const td = document.createElement('td');
  td.className = 'mono';
  const span = document.createElement('span');
  span.className = 'cell-clip';
  span.textContent = text ?? '';
  if (text) span.title = text;
  td.appendChild(span);
  return td;
}

function tookCell(ms) {
  const td = document.createElement('td');
  td.className = 'took';
  td.textContent = `${ms} ms`;
  return td;
}

// 轻提示：一闪而过的操作反馈（区别于 alert 的阻塞式打断）
let toastTimer = null;
function toast(text) {
  const old = document.querySelector('.toast');
  if (old) old.remove();   // 连续触发时替换旧条，不叠罗汉
  const el = document.createElement('div');
  el.className = 'toast';
  el.textContent = text;
  document.body.appendChild(el);
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => el.remove(), 2200);
}

// ---------- tab1：工具目录 ----------
function renderTools() {
  const tbody = $('tool-tbody');
  tbody.innerHTML = '';
  for (const t of state.tools) {
    const tr = document.createElement('tr');

    const tdName = document.createElement('td');
    tdName.className = 'tool-name';
    tdName.textContent = t.name;

    const tdDesc = document.createElement('td');
    tdDesc.textContent = t.description;

    const tdHealth = document.createElement('td');
    // UP/DOWN 两档直接映射主题语义色；DOWN 不是错误态，只是"暂不可试运行"
    const badge = document.createElement('span');
    badge.className = 'badge ' + (t.health === 'UP' ? 'badge-ok' : 'badge-danger');
    badge.textContent = t.health;
    tdHealth.appendChild(badge);

    const tdOp = document.createElement('td');
    tdOp.appendChild(linkBtn('Schema', () => openSchemaModal(t)));
    const execBtn = linkBtn('试运行', () => openExecModal(t));
    if (t.health !== 'UP') {
      execBtn.disabled = true;    // 健康检查失败的工具不允许试运行
      execBtn.title = '健康检查失败';
    }
    tdOp.appendChild(execBtn);

    tr.append(tdName, tdDesc, tdHealth, tdOp);
    tbody.appendChild(tr);
  }
}

// ---------- 弹窗（动态创建，点 mask 空白关闭） ----------
// 内容节点由调用方拼好塞进来；mask 只负责遮罩与"点空白关"
function openModal(content) {
  const mask = document.createElement('div');
  mask.className = 'modal-mask';
  const modal = document.createElement('div');
  modal.className = 'modal';
  modal.appendChild(content);
  mask.appendChild(modal);
  // 点在 mask 自身才算空白；点到弹窗内部的冒泡不关
  mask.onclick = (e) => { if (e.target === mask) mask.remove(); };
  $('modal-root').appendChild(mask);
  return mask;
}

// Schema 弹窗：inputSchema 本来就是 JSON Schema 字符串，原样展示（不重排美化，避免解析失败时无内容可看）
function openSchemaModal(tool) {
  const box = document.createElement('div');
  const h = document.createElement('h3');
  h.textContent = `Schema · ${tool.name}`;
  const pre = document.createElement('pre');
  pre.className = 'schema-pre';
  pre.textContent = tool.inputSchema;
  box.append(h, pre);
  openModal(box);
}

// 试运行弹窗：填 arguments → 执行 → 下方显示返回 result；执行中按钮禁用防重复提交
function openExecModal(tool) {
  const box = document.createElement('div');
  const h = document.createElement('h3');
  h.textContent = `试运行 · ${tool.name}`;

  const input = document.createElement('input');
  input.className = 'input';
  input.placeholder = 'JSON 对象，如 {"city":"北京"}';

  const btn = document.createElement('button');
  btn.className = 'btn btn-primary';
  btn.textContent = '执行';

  const actions = document.createElement('div');
  actions.className = 'form-actions';
  actions.appendChild(btn);

  // 结果区拿到响应才出现：避免空框先杵着误导"已有结果"
  const resultWrap = document.createElement('div');
  resultWrap.className = 'hidden';
  const resultTitle = document.createElement('div');
  resultTitle.className = 'exec-result-title';
  resultTitle.textContent = '返回结果';
  const result = document.createElement('div');
  result.className = 'exec-result';
  resultWrap.append(resultTitle, result);

  btn.onclick = async () => {
    btn.disabled = true;
    btn.textContent = '执行中…';
    try {
      const resp = await apiToolExecute(tool.name, input.value.trim());
      result.classList.remove('exec-error');
      result.textContent = resp.result;
      resultWrap.classList.remove('hidden');
    } catch (err) {
      result.classList.add('exec-error');   // 失败时结果区标红，成功/失败共用一个出口
      result.textContent = `执行失败：${err.message}`;
      resultWrap.classList.remove('hidden');
    } finally {
      btn.disabled = false;
      btn.textContent = '执行';
    }
  };

  box.append(h, input, actions, resultWrap);
  openModal(box);
  input.focus();
}

// ---------- tab2：白名单 ----------
function renderWhitelist() {
  const list = $('wl-list');
  list.innerHTML = '';
  // 列表骨架 = apiTools 全量目录（含未开放的工具，勾掉即下架）；勾选状态对照已保存白名单
  for (const t of state.tools) {
    const row = document.createElement('label');
    row.className = 'wl-item';

    const cb = document.createElement('input');
    cb.type = 'checkbox';
    cb.checked = state.wlChecked.has(t.name);
    // 勾选只进草稿集合，点「保存白名单」才真正提交
    cb.onchange = () => {
      if (cb.checked) state.wlChecked.add(t.name);
      else state.wlChecked.delete(t.name);
    };

    const name = document.createElement('span');
    name.className = 'tool-name';
    name.textContent = t.name;

    const desc = document.createElement('span');
    desc.className = 'wl-desc';
    desc.textContent = t.description;

    row.append(cb, name, desc);
    list.appendChild(row);
  }
}

async function saveWhitelist() {
  const btn = $('btn-save-wl');
  btn.disabled = true;
  try {
    await apiSaveWhitelist([...state.wlChecked]);
    state.whitelist = [...state.wlChecked];   // 草稿转正：内存与服务端保持一致
    toast('白名单已保存，下一轮对话生效');
  } catch (err) {
    toast(`保存失败：${err.message}`);
  } finally {
    btn.disabled = false;
  }
}

// ---------- tab3：审计 ----------
function renderAudit(items) {
  const tbody = $('audit-tbody');
  tbody.innerHTML = '';
  if (!items || items.length === 0) {
    // 空态占一整行，colSpan 与表头列数对齐
    const tr = document.createElement('tr');
    const td = document.createElement('td');
    td.colSpan = 6;
    td.className = 'empty';
    td.textContent = state.auditFilter ? `robotId「${state.auditFilter}」暂无调用记录` : '暂无调用记录';
    tr.appendChild(td);
    tbody.appendChild(tr);
    return;
  }
  for (const a of items) {
    const tr = document.createElement('tr');
    // at 是 ISO 串，把 T 换成空格即可读；其余字段原样展示
    tr.append(
      cell((a.at || '').replace('T', ' ')),
      cell(a.robotId),
      cell(a.tool, true),
      clipCell(a.arguments),
      cell(a.result),
      tookCell(a.tookMs),
    );
    tbody.appendChild(tr);
  }
}

async function loadAudit() {
  try {
    const resp = await apiToolAudit(state.auditFilter);
    renderAudit(resp.items || []);
  } catch (err) {
    console.warn('[demo05] 拉取工具审计失败：', err.message);
  }
}

async function queryAudit() {
  state.auditFilter = $('audit-robot').value.trim();
  await loadAudit();
}

// ---------- 事件绑定与初始化 ----------
function bindEvents() {
  for (const btn of document.querySelectorAll('.tab')) {
    btn.onclick = () => switchTab(btn.dataset.tab);
  }
  $('btn-save-wl').onclick = saveWhitelist;
  $('btn-audit-query').onclick = queryAudit;
}

async function init() {
  bindEvents();
  try {
    // 目录与白名单并行拉：渲染互不依赖，先到先用
    const [tools, whitelist] = await Promise.all([apiTools(), apiWhitelist()]);
    state.tools = tools;
    state.whitelist = whitelist;
    state.wlChecked = new Set(whitelist);   // 草稿初始值 = 已保存白名单
    renderTools();
    renderWhitelist();
    await loadAudit();   // 审计默认查全部
  } catch (err) {
    console.warn('[demo05] 工具数据拉取失败：', err.message);
  }
}

init();
