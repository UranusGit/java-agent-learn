/**
 * ============================ 后端契约（全项目唯一锚点） ============================
 * 后端：demo.demo05 单工程（platform / gateway 两包），端口 8081。
 * api 层是「mock / 真实」双轨：MOCK.<域> = true 走 shared/mock.js 的假数据，
 * 改成 false 走真实 fetch。各域逐一说明真实接口现状：
 *
 * —— 已实现（后端代码真实存在，src/main/java/demo/demo05/）——
 * platform 包，前缀 /demo05/platform：
 * POST /chat   body {robotId, sessionId, message} -> 纯文本 runId（Mono<String>）
 *   后端立即返回 runId，chunk 异步写 Redis Stream（key 10 分钟过期）。
 * GET /stream?robotId&sessionId&runId&afterId  (SSE)
 *   Flux<ServerSentEvent<AgentEvent>>，帧 data: {"id","type","data"}
 *   type ∈ user|assistant|tool|tool_call|notify（TypeContent）；data 是 chunk 文本非 JSON。
 *   id = Redis Stream 条目 ID（断线续读游标）；结束哨兵 ##END## 已被服务端 takeUntil 过滤，
 *   前端表现为「流自然关闭」。
 * POST /robot   body {name, modelId, prompt} -> 纯文本 robotId（落库固定 enable=false）
 * GET /robots   ⚠ 后端声明 @GetMapping + @RequestBody RobotsReq{page,count}：浏览器 fetch 对
 *   GET 请求静默丢弃 body，后端必报 400。前端按 query 发（?page&count），
 *   待后端改为 @RequestParam 后即通。响应 {robots:[{id,name,createTime}],page,count,total}
 * GET /robot?id=xxx -> {id,name,prompt,createTime}   ⚠ 参数名是 id 不是 robotId
 * PUT /robot    body {id,name,modelId,prompt,isEnable} -> 纯文本 robotId（全量覆盖语义）
 * DELETE /robot?id=xxx -> 纯文本 robotId
 * GET /sessions?robotId -> {sessions:[{id,title,createTime}]}   ⚠ SessionService 当前返回 null
 *   （空响应体），前端 resp.json() 抛错需静默捕获回落本地。
 * gateway 包，前缀 /demo05/gateway：
 * POST /credential  body {robotId, sessionId} -> 纯文本 JWT（HS256，15 分钟有效）
 * POST /chat/completion  header Authorization: <JWT>，body 为 OpenAI 兼容体 {model,messages,stream}
 *   -> 上游 SSE 流原样透传（DataBuffer）；由 CredentialFilter 验 JWT。平台自环调模型走这里。
 *
 * —— 文档侧契约（docs/项目/05-对话机器人平台 04/05/06/07/08 篇描述，后端尚未实现，mock 中）——
 * GET/POST /demo05/controlplane/models ; DELETE /demo05/controlplane/models/{id}      模型册子
 * GET /demo05/controlplane/robot-policies(/default | /{robotId} | /{robotId}/quota)   机器人治理
 * PUT /demo05/controlplane/robot-policies/default | /{robotId} ; DELETE .../{robotId}
 * GET /demo05/controlplane/stats  -> [{robotId,requests,tokens}]                       用量统计
 * GET /demo05/toolhub/tools ; POST /demo05/toolhub/tools/execute {name,arguments}      工具目录
 * GET/PUT /demo05/controlplane/tool-whitelist {tools:[...]}                            工具白名单
 * GET /demo05/toolhub/audit?robotId= -> {items:[{at,robotId,tool,arguments,result,tookMs}]}  工具审计
 * GET /demo05/gateway/health/routes -> {"deepseek-chat":"closed",...}                  熔断三态
 * POST/GET/DELETE /demo05/ops/fault/{target} body {target,effect}                      故障注入
 * 观测页的「调用流水 / Key 池 / 调用链」文档无查询端点，纯 mock 展示。
 *
 * —— 契约差异备忘（mock 全字段 vs 真实接口窄字段）——
 * mock 机器人 = {id,name,description,prompt,model,tools,enable,createTime,preset}（文档 Robot 全字段）；
 * 真实轨：create 只发 {name,modelId,prompt}（字段名 modelId！）；update 发 {id,name,modelId,prompt,isEnable}
 * （字段名 isEnable！）；详情只回 {id,name,prompt,createTime}——切真实轨时列表/详情页相应字段会缺省。
 * ================================================================
 */

// ---------- mock 总开关：接真实后端时把对应域改成 false ----------
const MOCK = {
  chat: true,        // 对话流（真实轨 = POST /chat + GET /stream；mock 轨 = 本地假流式器，不依赖 Redis）
  robots: true,      // 机器人管理（真实轨已可用，含 GET /robots 的 GET+body 坑，见契约块）
  sessions: true,    // 会话列表（真实轨 service 返回 null，恒走本地 localStorage）
  models: true,      // 模型册子（后端未实现）
  governance: true,  // 机器人治理与用量（后端未实现）
  tools: true,       // 工具目录/白名单/审计（后端未实现）
  observe: true,     // 网关观测（无端点，恒为 mock）
  ops: true,         // 高可用演练（后端未实现）
};

// ---------- 通用 ----------
const PLATFORM = '/demo05/platform';

function delay(ms = 180) { return new Promise(r => setTimeout(r, ms)); }

async function fetchJson(url, opt) {
  const resp = await fetch(url, opt);
  if (!resp.ok) throw new Error(`${url} ${resp.status}`);
  const text = await resp.text();
  return text ? JSON.parse(text) : null;   // 空响应体（如 /sessions 返回 null）回 null 不抛错
}

// 纯文本响应（后端多个端点直接回 String，无 JSON 包装）
async function fetchText(url, opt) {
  const resp = await fetch(url, opt);
  if (!resp.ok) throw new Error(`${url} ${resp.status}`);
  return (await resp.text()).trim();
}

// ============================================================
// 对话域
// ============================================================

// 发起一轮对话 -> runId。mock 轨直接造一个假 runId。
async function apiChat(robotId, sessionId, message) {
  if (MOCK.chat) {
    await delay(260);
    return 'mock-run-' + Math.random().toString(36).slice(2, 10);
  }
  return fetchText(`${PLATFORM}/chat`, {
    method: 'POST',
    headers: {'Content-Type': 'application/json'},
    body: JSON.stringify({robotId, sessionId, message}),
  });
}

// 消费流。mock 轨用定时器模拟 assistant 逐字输出 + tool/notify 帧；真实轨走 SSE 解析。
// 返回带 abort() 的控制器，切会话/关页时中断。
function apiStream(robotId, sessionId, runId, {onChunk, onClose}) {
  if (MOCK.chat) return mockStream(onChunk, onClose);

  const ctrl = new AbortController();
  (async () => {
    const url = `${PLATFORM}/stream?robotId=${encodeURIComponent(robotId)}`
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
        if (parsed.data === '##END##') { ctrl.abort(); onClose(); return; }  // 双保险，理论上已被服务端过滤
        onChunk(parsed.event, parsed.data, parsed.id);
      }
    }
    onClose();
  })().catch(err => { if (err.name !== 'AbortError') onClose(err); });
  return ctrl;
}

// mock 假流式器：按"旅游助手"的口吻逐字回复，途中插一条 tool 帧展示通知条 UI
function mockStream(onChunk, onClose) {
  const full = '好的，我来帮你看看。' +
    '以北京故宫为例：建议早上 8:30 从午门进场，先沿中轴线走太和殿—中和殿—保和殿，' +
    '大约 2 小时；下午可以去珍宝馆和钟表馆，需要另购 10 元联票。' +
    '出神武门后过马路就是景山公园，登顶万春亭可以俯瞰故宫全景，是拍落日的最佳机位。';
  const ctrl = {aborted: false, abort() { this.aborted = true; clearInterval(timer); onClose(); }};
  let i = 0;
  let toolSent = false;
  const timer = setInterval(() => {
    if (ctrl.aborted) return;
    // 进行到三分之一处插一条 tool 帧，模拟工具调用通知（data 是原始内容，"调用"等动词由 UI 层加）
    if (!toolSent && i > full.length / 3) {
      toolSent = true;
      onChunk('tool_call', 'weather-query({"city":"北京"})', 'mock-t1');
      onChunk('tool', '晴，12~24°C', 'mock-t2');
    }
    // 每帧发"增量"片段（对齐真实 SSE 语义：前端按 chunk 追加，发全量前缀会滚雪球重复）
    const prev = i;
    i = Math.min(i + 2 + Math.floor(Math.random() * 3), full.length);
    onChunk('assistant', full.slice(prev, i), 'mock-' + i);
    if (i >= full.length) { ctrl.aborted = true; clearInterval(timer); onClose(); }
  }, 90);
  return ctrl;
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

// ============================================================
// 机器人域（真实轨已可用）
// ============================================================

// 列表（服务端分页）。mock 轨内存分页，按 createTime desc。
async function apiRobots(page, count) {
  if (MOCK.robots) {
    await delay();
    const sorted = [...mock.robots].sort((a, b) => b.createTime.localeCompare(a.createTime));
    const rows = sorted.slice((page - 1) * count, page * count)
      .map(r => ({id: r.id, name: r.name, createTime: r.createTime}));   // 真实接口只回这三个字段
    return {robots: rows, page, count, total: mock.robots.length};
  }
  // ⚠ 后端 @GetMapping+@RequestBody，前端只能 query 发参；后端改 @RequestParam 前这里必 400
  return fetchJson(`${PLATFORM}/robots?page=${page}&count=${count}`);
}

// 详情。⚠ 真实轨参数名是 id；详情只回 {id,name,prompt,createTime}，mock 轨回全字段。
async function apiRobotDetail(robotId) {
  if (MOCK.robots) {
    await delay();
    return mockClone(mock.robots.find(r => r.id === robotId) || null);
  }
  return fetchJson(`${PLATFORM}/robot?id=${encodeURIComponent(robotId)}`);
}

// 新建 -> robotId。真实轨 CreateRobotReq 只有 name/modelId/prompt 三字段。
async function apiCreateRobot(robot) {
  if (MOCK.robots) {
    await delay(300);
    const id = Math.random().toString(16).slice(2).padEnd(16, '0');
    mock.robots.push({...mockClone(robot), id, preset: false, enable: false,
      createTime: new Date().toISOString().slice(0, 19)});
    return id;
  }
  return fetchText(`${PLATFORM}/robot`, {
    method: 'POST',
    headers: {'Content-Type': 'application/json'},
    body: JSON.stringify({name: robot.name, modelId: robot.model, prompt: robot.prompt}),
  });
}

// 编辑（全量覆盖）。真实轨 UpdateRobotReq：{id,name,modelId,prompt,isEnable}。
async function apiUpdateRobot(robot) {
  if (MOCK.robots) {
    await delay();
    const i = mock.robots.findIndex(r => r.id === robot.id);
    if (i >= 0) mock.robots[i] = mockClone(robot);
    return robot.id;
  }
  return fetchText(`${PLATFORM}/robot`, {
    method: 'PUT',
    headers: {'Content-Type': 'application/json'},
    body: JSON.stringify({
      id: robot.id, name: robot.name, modelId: robot.model,
      prompt: robot.prompt, isEnable: robot.enable,
    }),
  });
}

// 删除 -> robotId
async function apiDeleteRobot(robotId) {
  if (MOCK.robots) {
    await delay();
    mock.robots = mock.robots.filter(r => r.id !== robotId);
    return robotId;
  }
  return fetchText(`${PLATFORM}/robot?id=${encodeURIComponent(robotId)}`, {method: 'DELETE'});
}

// ============================================================
// 会话域（真实轨 service 返回 null，前端恒走 localStorage，见各页本地实现）
// ============================================================
async function apiSessions(robotId) {
  if (MOCK.sessions) return null;   // mock 轨不做服务端会话，各页本地兜底
  return fetchJson(`${PLATFORM}/sessions?robotId=${encodeURIComponent(robotId)}`);
}

// ============================================================
// 模型册子（文档 04 篇契约，后端未实现，mock 内存增删改）
// ============================================================
async function apiModels() {
  if (MOCK.models) { await delay(); return mockClone(mock.models); }
  return fetchJson('/demo05/controlplane/models');
}
async function apiSaveModel(m, isNew) {
  if (MOCK.models) {
    await delay();
    if (isNew) mock.models.push(mockClone(m));
    else { const i = mock.models.findIndex(x => x.id === m.id); if (i >= 0) mock.models[i] = mockClone(m); }
    return m.id;
  }
  return isNew
    ? fetchText('/demo05/controlplane/models', {method: 'POST', headers: {'Content-Type': 'application/json'}, body: JSON.stringify(m)})
    : fetchText(`/demo05/controlplane/models/${encodeURIComponent(m.id)}`, {method: 'PUT', headers: {'Content-Type': 'application/json'}, body: JSON.stringify(m)});
}
async function apiDeleteModel(id) {
  if (MOCK.models) { await delay(); mock.models = mock.models.filter(m => m.id !== id); return id; }
  return fetchText(`/demo05/controlplane/models/${encodeURIComponent(id)}`, {method: 'DELETE'});
}

// ============================================================
// 治理域（文档 04 篇契约，后端未实现）
// ============================================================
async function apiPolicies() {
  if (MOCK.governance) {
    await delay();
    return {default: mockClone(mock.policyDefault), overrides: mockClone(mock.policyOverrides)};
  }
  return fetchJson('/demo05/controlplane/robot-policies');
}
async function apiSavePolicyDefault(p) {
  if (MOCK.governance) { await delay(); mock.policyDefault = mockClone(p); return true; }
  return fetchText('/demo05/controlplane/robot-policies/default', {method: 'PUT', headers: {'Content-Type': 'application/json'}, body: JSON.stringify(p)});
}
async function apiSavePolicyOverride(robotId, p) {
  if (MOCK.governance) {
    await delay();
    const i = mock.policyOverrides.findIndex(o => o.robotId === robotId);
    if (i >= 0) mock.policyOverrides[i] = {robotId, ...mockClone(p)};
    else mock.policyOverrides.push({robotId, ...mockClone(p)});
    return true;
  }
  return fetchText(`/demo05/controlplane/robot-policies/${encodeURIComponent(robotId)}`, {method: 'PUT', headers: {'Content-Type': 'application/json'}, body: JSON.stringify(p)});
}
async function apiDeletePolicyOverride(robotId) {
  if (MOCK.governance) { await delay(); mock.policyOverrides = mock.policyOverrides.filter(o => o.robotId !== robotId); return true; }
  return fetchText(`/demo05/controlplane/robot-policies/${encodeURIComponent(robotId)}`, {method: 'DELETE'});
}
// 配额账本三件套 {limit, used, remaining}
async function apiQuota(robotId) {
  if (MOCK.governance) {
    await delay();
    const ov = mock.policyOverrides.find(o => o.robotId === robotId);
    const limit = ov ? ov.quotaLimit : mock.policyDefault.quotaLimit;
    const st = mock.stats.find(s => s.robotId === robotId);
    const used = st ? st.tokens : 0;
    return {limit, used, remaining: Math.max(0, limit - used)};
  }
  return fetchJson(`/demo05/controlplane/robot-policies/${encodeURIComponent(robotId)}/quota`);
}
async function apiStats() {
  if (MOCK.governance) { await delay(); return mockClone(mock.stats); }
  return fetchJson('/demo05/controlplane/stats');
}

// ============================================================
// 工具域（文档 05/06 篇契约，后端未实现）
// ============================================================
async function apiTools() {
  if (MOCK.tools) { await delay(); return mockClone(mock.tools); }
  return fetchJson('/demo05/toolhub/tools');
}
// 试运行 {name, arguments} -> {result}
async function apiToolExecute(name, argsText) {
  if (MOCK.tools) {
    await delay(420);
    return {result: `（mock 试运行）${name}(${argsText || '{}'}) 执行成功，返回见工具描述示例`};
  }
  return fetchJson('/demo05/toolhub/tools/execute', {
    method: 'POST', headers: {'Content-Type': 'application/json'},
    body: JSON.stringify({name, arguments: argsText || '{}'}),
  });
}
async function apiWhitelist() {
  if (MOCK.tools) { await delay(); return [...mock.toolWhitelist]; }
  const resp = await fetchJson('/demo05/controlplane/tool-whitelist');
  return resp.tools || [];
}
async function apiSaveWhitelist(tools) {
  if (MOCK.tools) { await delay(); mock.toolWhitelist = [...tools]; return true; }
  return fetchText('/demo05/controlplane/tool-whitelist', {method: 'PUT', headers: {'Content-Type': 'application/json'}, body: JSON.stringify({tools})});
}
async function apiToolAudit(robotId) {
  if (MOCK.tools) {
    await delay();
    const items = robotId ? mock.toolAudit.filter(a => a.robotId === robotId) : mock.toolAudit;
    return {items: mockClone(items)};
  }
  const q = robotId ? `?robotId=${encodeURIComponent(robotId)}` : '';
  return fetchJson(`/demo05/toolhub/audit${q}`);
}

// ============================================================
// 观测域（文档 07 篇：无查询端点，恒为 mock）
// ============================================================
async function apiGatewayInsight() {
  await delay();
  return mockClone(mock.gateway);
}

// ============================================================
// 高可用域（文档 08 篇契约，后端未实现）
// ============================================================
async function apiRouteHealth() {
  if (MOCK.ops) { await delay(); return mockClone(mock.ops.routeHealth); }
  return fetchJson('/demo05/gateway/health/routes');
}
async function apiGetFault(target) {
  if (MOCK.ops) { await delay(); return mockClone(target ? (mock.ops.fault && mock.ops.fault.target === target ? mock.ops.fault : null) : mock.ops.fault); }
  return fetchJson(`/demo05/ops/fault/${encodeURIComponent(target)}`);
}
async function apiInjectFault(target, effect) {
  if (MOCK.ops) { await delay(300); mock.ops.fault = {target, effect}; return {target, effect}; }
  return fetchJson(`/demo05/ops/fault/${encodeURIComponent(target)}`, {
    method: 'POST', headers: {'Content-Type': 'application/json'},
    body: JSON.stringify({target, effect}),
  });
}
async function apiClearFault(target) {
  if (MOCK.ops) { await delay(); mock.ops.fault = null; return true; }
  return fetchText(`/demo05/ops/fault/${encodeURIComponent(target)}`, {method: 'DELETE'});
}
