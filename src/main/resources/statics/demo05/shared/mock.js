/**
 * demo05 mock 数据集（全站假数据唯一真源）
 *
 * 各页面经 shared/api.js 消费这里的数据；接真实后端时改 api.js 顶部的 MOCK 开关即可，
 * 本文件不需要动。字段口径对齐 docs/项目/05-对话机器人平台 各篇的契约（见 api.js 契约块）。
 * 预置机器人 / 模型 / 工具的名字取自文档场景（旅游助手 / 读书助手 / 通用助手）。
 */

const mock = {
  /* ---------- 机器人（文档 02 篇 Robot 全字段；真实后端详情只回 id/name/prompt/createTime） ---------- */
  robots: [
    {
      id: 'preset-travel', name: '旅游助手', preset: true,
      description: '行程规划与景点问答，可查天气与车次',
      prompt: '你是一位资深的旅行规划师，帮用户规划中国境内旅行行程，回答要给出具体的行程安排建议。',
      model: 'deepseek-chat', tools: ['time-query', 'weather-query', 'train-ticket'],
      enable: true, createTime: '2026-09-20T09:30:00',
    },
    {
      id: 'preset-reading', name: '读书助手', preset: true,
      description: '荐书、拆书与共读陪伴',
      prompt: '你是一位博览群书的领读人，按用户的口味推荐书目，并用通俗语言拆解书中核心观点。',
      model: 'deepseek-chat', tools: ['book-search'],
      enable: true, createTime: '2026-09-20T09:31:00',
    },
    {
      id: 'preset-general', name: '通用助手', preset: true,
      description: '日常问答兜底机器人',
      prompt: '你是一个乐于助人的通用助手，回答力求准确简洁。',
      model: 'deepseek-chat', tools: ['time-query'],
      enable: true, createTime: '2026-09-20T09:32:00',
    },
    {
      id: 'a3f8c2e1d4b54769', name: '周报整理员', preset: false,
      description: '把流水账整理成结构化周报',
      prompt: '你帮研发团队把每日流水账整理成「本周进展 / 风险 / 下周计划」三段式周报。',
      model: 'deepseek-reasoner', tools: [],
      enable: false, createTime: '2026-10-02T15:12:00',
    },
    {
      id: 'b7d1e9f0a2c34578', name: '面试教练', preset: false,
      description: 'Java 后端模拟面试官',
      prompt: '你是一名严格的 Java 后端面试官，围绕简历逐层追问，每次只问一个问题并给出点评。',
      model: 'deepseek-reasoner', tools: ['time-query'],
      enable: true, createTime: '2026-10-04T11:05:00',
    },
  ],

  /* ---------- 模型册子（文档 04 篇 controlplane/models：id/chatUrl/upstreamModel/enabled） ---------- */
  models: [
    { id: 'deepseek-chat', chatUrl: 'https://api.deepseek.com/chat/completions', upstreamModel: 'deepseek-v4-flash', enabled: true },
    { id: 'deepseek-reasoner', chatUrl: 'https://api.deepseek.com/chat/completions', upstreamModel: 'deepseek-v4-reasoner', enabled: true },
    { id: 'deepseek-v3-legacy', chatUrl: 'https://api.deepseek.com/chat/completions', upstreamModel: 'deepseek-v3', enabled: false },
  ],

  /* ---------- 机器人治理（文档 04 篇 controlplane/robot-policies） ---------- */
  policyDefault: { enabled: true, quotaLimit: 100000 },
  policyOverrides: [
    { robotId: 'a3f8c2e1d4b54769', enabled: false, quotaLimit: 50000 },
    { robotId: 'b7d1e9f0a2c34578', enabled: true, quotaLimit: 300000 },
  ],

  /* ---------- 用量统计（文档 04 篇 controlplane/stats：robotId/requests/tokens） ---------- */
  stats: [
    { robotId: 'preset-travel', requests: 342, tokens: 128400 },
    { robotId: 'preset-general', requests: 517, tokens: 96200 },
    { robotId: 'b7d1e9f0a2c34578', requests: 96, tokens: 87300 },
    { robotId: 'preset-reading', requests: 128, tokens: 43100 },
    { robotId: 'a3f8c2e1d4b54769', requests: 23, tokens: 15600 },
  ],

  /* ---------- 工具目录（文档 05 篇 ToolSpec：name/description/inputSchema/health） ---------- */
  tools: [
    {
      name: 'time-query', health: 'UP',
      description: '查询当前时间，支持传城市名返回该时区时间',
      inputSchema: '{"type":"object","properties":{"city":{"type":"string","description":"城市名，可空"}},"required":[]}',
    },
    {
      name: 'weather-query', health: 'UP',
      description: '查询中国境内城市未来三天天气',
      inputSchema: '{"type":"object","properties":{"city":{"type":"string","description":"城市名，必填"}},"required":["city"]}',
    },
    {
      name: 'train-ticket', health: 'UP',
      description: '查询两城市间火车余票',
      inputSchema: '{"type":"object","properties":{"from":{"type":"string"},"to":{"type":"string"},"date":{"type":"string"}},"required":["from","to"]}',
    },
    {
      name: 'book-search', health: 'UP',
      description: '按关键词搜索馆藏书目',
      inputSchema: '{"type":"object","properties":{"keyword":{"type":"string"}},"required":["keyword"]}',
    },
    { name: 'stock-quotes', health: 'DOWN', description: '（示例：已下线线路的工具，健康检查失败）股票行情查询', inputSchema: '{"type":"object","properties":{"code":{"type":"string"}},"required":["code"]}' },
  ],

  /* ---------- 工具白名单（文档 05 篇 controlplane/tool-whitelist：平台开放上限） ---------- */
  toolWhitelist: ['time-query', 'weather-query', 'train-ticket', 'book-search'],

  /* ---------- 工具审计（文档 06 篇 AuditEntry 五要素，环形 200 条取最新） ---------- */
  toolAudit: [
    { at: '2026-10-06T10:21:08', robotId: 'preset-travel', tool: 'weather-query', arguments: '{"city":"北京"}', result: '晴，12~24°C', tookMs: 143 },
    { at: '2026-10-06T10:20:52', robotId: 'preset-travel', tool: 'train-ticket', arguments: '{"from":"北京南","to":"西安北","date":"2026-10-08"}', result: 'G27 次二等座有票', tookMs: 210 },
    { at: '2026-10-06T10:18:31', robotId: 'preset-reading', tool: 'book-search', arguments: '{"keyword":"三体"}', result: '命中 3 条', tookMs: 87 },
    { at: '2026-10-06T09:55:14', robotId: 'preset-general', tool: 'time-query', arguments: '{}', result: '2026-10-06 09:55:14', tookMs: 3 },
    { at: '2026-10-06T09:42:02', robotId: 'b7d1e9f0a2c34578', tool: 'time-query', arguments: '{"city":"上海"}', result: '2026-10-06 09:42:02', tookMs: 4 },
  ],

  /* ---------- 网关观测（文档 07 篇：任务分档 / Key 池 / 长尾；无查询端点，纯 mock） ---------- */
  gateway: {
    tier: { cheap: 152, deep: 37 },        // llm.gateway.tier{tier} 两档计数（消息 ≤200 字符=cheap）
    longtail: 3,                            // llm.gateway.longtail 单次 token>8000 告警计数
    keys: [                                 // Key 池：轮换使用，429 冷却 10s
      { key: 'sk-****92041', status: '正常' },
      { key: 'sk-****a8c33', status: '冷却中', until: '10s 后恢复' },
      { key: 'sk-****f77b2', status: '正常' },
    ],
    fallbackChain: ['deepseek-chat', 'deepseek-reasoner'],  // 主模型 + 兜底候选（册子 enabled 项）
    // 调用流水（前端自拟展示维度，文档无对应端点；usage 来自网关转发响应尾帧）
    calls: [
      { at: '10:21:05', robot: '旅游助手', model: 'deepseek-chat', tier: 'cheap', prompt: 1832, completion: 456, tookMs: 2310, status: 'OK' },
      { at: '10:18:29', robot: '读书助手', model: 'deepseek-chat', tier: 'cheap', prompt: 921, completion: 388, tookMs: 1720, status: 'OK' },
      { at: '10:11:47', robot: '面试教练', model: 'deepseek-reasoner', tier: 'deep', prompt: 2410, completion: 8930, tookMs: 24800, status: 'OK' },
      { at: '10:05:12', robot: '面试教练', model: 'deepseek-reasoner', tier: 'deep', prompt: 2188, completion: 8412, tookMs: 22900, status: '长尾告警' },
      { at: '09:58:40', robot: '通用助手', model: 'deepseek-chat', tier: 'cheap', prompt: 322, completion: 97, tookMs: 640, status: 'OK' },
      { at: '09:52:18', robot: '通用助手', model: 'deepseek-chat', tier: 'cheap', prompt: 305, completion: 0, tookMs: 10230, status: '502 兜底穷尽' },
    ],
    // 一次调用的三跳链路（chat / gateway / toolhub 同 traceId 不同 spanId，文档 06 篇）
    trace: {
      traceId: '4bf92f3577b34da6a3ce929d0e0e4736',
      spans: [
        { span: 'chat  platform  ChatService#chat', tookMs: 2310, note: '收 runId，chunk 入 Redis Stream' },
        { span: 'gateway  CredentialService#chat', tookMs: 2244, note: 'JWT 验真 → 转发上游（SSE 透传）' },
        { span: 'toolhub  time-query 执行', tookMs: 3, note: '审计入环（AuditEntry）' },
      ],
    },
  },

  /* ---------- 高可用（文档 08 篇：熔断三态 + 故障注入） ---------- */
  ops: {
    routeHealth: { 'deepseek-chat': 'closed', 'deepseek-reasoner': 'half_open' },  // GET /demo05/gateway/health/routes
    fault: { target: 'deepseek-chat', effect: 'FORCED_5XX' },  // 当前注入；null=无注入
    params: { window: '滑动窗口 10 笔', threshold: '失败率 ≥50% 熔断', halfOpen: '断开 20s 后放一笔探测' },
  },
};

/* 深拷贝工具：mock 是"数据集"，页面改它之前先拷贝，避免污染真源 */
function mockClone(v) { return JSON.parse(JSON.stringify(v)); }
