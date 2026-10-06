# demo05 前端手册

> 维护纪律：本文件由 frontend-gen skill 读写。教训**添加即归并**：写入前先与既有条目比对，同类合并、可提炼的提炼、过时的删除。

## 1. 怎么跑
- 挂载配置：`application-demo05.yaml` 已配 `static-locations: classpath:/statics/demo05/`
- 访问：http://localhost:8081/demo05/ （改完前端刷新即生效）
- 完整接口契约：见 app.js 头部注释块（以那里为准，本节不重复）

## 2. 页面结构
单页三件套：左栏（机器人下拉 + 会话列表 + 新建会话）+ 主区（右上角 SVG 设置按钮 + 消息流）+ 底部胶囊输入区 + 设置弹窗（左侧导航分组 + 右侧面板）。机器人管理是三视图（`robotView` 状态调度）：表格列表（服务端分页，列看 `ROBOT_TABLE_COLS`）→ 「＋新建机器人」进创建表单（`ROBOT_CREATE_FIELDS`，提交 POST /robot）→ 「详情」进详情页（实时拉 GET /robot，字段看 `ROBOT_DETAIL_FIELDS`）。机器人数据 = 服务端（侧栏下拉与表格共用当前页数据）；会话仍暂存 localStorage（`demo05.sessions/autoscroll`），待 SessionService 落地切换。

## 3. 经验与教训（归并式日志）
### 2026-10-06（robot 对接真实接口）
- **契约现状**：机器人三端点已对接——POST /robot（纯文本 robotId）、GET /robot?robotId（详情 {id,name,prompt,createTime}）、GET /robots?page&count（{robots,page,count,total}）。service 里 update/delete 未暴露 controller → 前端编辑/删除按钮已撤；enable 不在任何契约 → 撤；/models 无端点 → 模型下拉撤，创建表单用纯文本 modelId；modelId 在创建入参有、详情响应无 → 列表/详情不展示。会话端点 service 仍返回 null（200 空响应体，resp.json() 抛错被静默捕获）→ 本地会话兜底保留。后端补上端点/字段后，按 app.js 契约块「尚未实现」清单逐项加回 UI。
- **坑：GET + @RequestBody 浏览器发不了**：fetch 规范对 GET/HEAD 请求静默丢弃 body，后端 `@GetMapping + @RequestBody RobotsReq` 必收到空 body 报 400（XHR 同理，浏览器无解）。前端已按 query 参数调用；后端把 `robots(@RequestBody RobotsReq)` 改成 `robots(@RequestParam int page, @RequestParam int count)` 一行即通。后端改造前页面机器人列表恒空、console 有 warn，属预期现象。
- **设计取舍**：侧栏机器人下拉与管理表格共用 `state.robots`（当前页）单一数据源，未为下拉单独拉全量——机器人多了以后后端大概率要出全量/搜索端点，届时再拆。

### 2026-10-05（首建）
- **坑：SSE 帧边界**：Redis Stream 转发经网络分包可能把一帧拆开，必须按 `\n\n` 攒缓冲再切帧，不能按行读——已在 `apiStream` 的 buf 循环体现。`/chat` 返回纯文本 runId（非 JSON）；`/stream` 帧的 `##END##` 哨兵已被服务端 takeUntil 过滤（前端只看到流自然关闭）。user 消息不进流，用户气泡前端本地渲染。
