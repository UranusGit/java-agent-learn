# demo05 前端手册

> 维护纪律：本文件由 frontend-gen skill 读写。教训**添加即归并**：写入前先与既有条目比对，同类合并、可提炼的提炼、过时的删除。

## 1. 怎么跑
- 挂载配置：`application-demo05.yaml` 已配 `static-locations: classpath:/statics/demo05/`
- 访问（Boot 下 URL = 相对路径的根）：对话页 `http://localhost:8081/`，其余 `robots/ models/ governance/ tools/ observe/ ops/` 各目录；本地纯静态预览用 `python3 -m http.server`（以 `statics/` 为根）访问 `/demo05/`
- 数据源：**全站默认 mock**——`shared/api.js` 顶部 `MOCK` 对象按域开关（chat/robots/models/governance/tools/observe/ops），某域接真实后端就把该项改 false；mock 轨不依赖 Redis/PG/后端，刷新即看
- 完整接口契约：见 shared/api.js 头部注释块（全项目唯一锚点，含「已实现 / 文档侧未实现」分区与字段名差异），本节不重复

## 2. 页面结构（形态二·多页）
根三件套 = 对话页（rail 导航 + 机器人下拉 + 会话列表 localStorage + mock 假流式对话；设置弹窗只剩常规项）。`shared/` = theme.css（令牌+rail+公共控件）/ mock.js（数据真源，mockClone 后再改）/ api.js（mock·真实双轨）。六个子页各一目录三件套：robots/（三视图 list/form/detail，列表窄字段逐台详情 hydration）、models/（模型册子 CRUD）、governance/（默认档+按台覆盖+配额账本+用量条形图）、tools/（目录·白名单·审计三 tab）、observe/（分档/Key池/降级链/流水/调用链，纯 mock）、ops/（熔断三态+故障注入演练台）。新增子页 = 复制根 index.html 的 rail 段、href 加 `../`、标本页 active。

## 3. 经验与教训（归并式日志）
### 2026-10-07
- **坑：flex 子项默认 grow=0，不显式 `flex: 1` 就不撑满**：对话页 `.layout` 漏了 `flex: 1`，主区只按内容宽（约 1000px）停住、右侧全剩背景色。凡"占满剩余宽度"的层必须显式 grow——子页 `.page-main` 本来就有所以没暴露。修复=style.css `.layout` 加 `flex: 1`，浏览器实测 1600 视口下 layout 右缘贴到视口右缘、消息列/输入框 760px 居中不破。
### 2026-10-06（平台化 7 页收官 + 全站 mock 化）
- **契约现状**：机器人五端点全可用——POST /robot（纯文本 robotId）、GET /robots?page&count（行只回 id/name/createTime）、GET /robot?id（mock 全字段/真实轨只回 4 字段）、PUT /robot（全量覆盖，字段名 modelId/isEnable！）、DELETE /robot?id。robots/ 列表靠逐台 apiRobotDetail 补全（hydration）；编辑保存以 editBase 打底整对象提交，否则全量覆盖抹掉 createTime/preset。GET /sessions 与 SessionService 仍返回 null → 会话继续 localStorage（`demo05.sessions/autoscroll`）。
- **坑：GET + @RequestBody 浏览器发不了**：fetch 对 GET/HEAD 静默丢 body，后端 `@GetMapping+@RequestBody RobotsReq` 必 400。前端按 query 发；后端改 `@RequestParam` 一行即通（改造前管理页列表显示「加载失败：400」属预期）。
- **坑：mock 流式器必须发「增量」**：前端 onChunk 按 `acc += data` 追加（对齐真实 SSE 逐 chunk 语义）；mockStream 曾发 `full.slice(0, i)` 全量前缀 → 页面文字滚雪球重复。切片发增量（`slice(prev, i)`）。
- **坑：tool 帧后必须另起气泡**：通知条 append 在气泡之后，若后续正文继续写旧气泡，视觉流序错乱（文字"回到"通知条上方）。tool/tool_call 帧处理：先落账旧 acc、再 `appendAssistantBubble('', true)` 重开。
- **坑：QuotaView 响应没有 robotId**：`{limit,used,remaining}`（文档 04 篇口径），页面展示"查的是谁"需在查询时自己补记 `{...resp, robotId}`——不为此改 api 层契约。
- **坑：浏览器缓存旧 JS**：改完 api.js/app.js 刷新页面仍跑旧版（memory cache）。调试时先 `fetch(url, {cache:'reload'})` 再 `location.reload()`。
- **坑：SSE 帧边界**：Redis Stream 转发经网络分包可能拆帧，必须按 `\n\n` 攒缓冲再切——已在 apiStream 的 buf 循环体现。`/chat` 返回纯文本 runId；`##END##` 已被服务端 takeUntil 过滤（前端只见流自然关闭）；user 消息不进流，前端本地渲染。
- **坑：长内容 Write 落盘可能损坏**（本日 3 个 agent + 主会话共 6+ 次命中）：垃圾 token 插进文件中部/内容截断/路径写歪，Write 成功回执 ≠ 落盘正确。对策：写完必回读全文逐行核对；损坏反复时改用 bash heredoc 写。
- **设计取舍**：对话页下拉与 robots/ 分页各自拉数据不共享 state（跨页靠 URL `?robot=` 传参）；治理页改策略一律「api 存 → 整页重拉」（数据相互联动不易漏）；robots 表单 hint 带可点跨页链接（模型/工具数据来源页）。
