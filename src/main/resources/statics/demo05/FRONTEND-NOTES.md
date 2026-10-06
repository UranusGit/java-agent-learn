# demo05 前端手册

> 维护纪律：本文件由 frontend-gen skill 读写。教训**添加即归并**：写入前先与既有条目比对，同类合并、可提炼的提炼、过时的删除。

## 1. 怎么跑
- 挂载配置：`application-demo05.yaml` 已配 `static-locations: classpath:/statics/demo05/`
- 访问：http://localhost:8081/demo05/ （改完前端刷新即生效）
- 完整接口契约：见 app.js 头部注释块（以那里为准，本节不重复）

## 2. 页面结构
单页三件套：左栏（机器人下拉 + 会话列表 + 新建会话）+ 主区（右上角 SVG 设置按钮 + 消息流）+ 底部胶囊输入区 + 设置弹窗（左侧导航分组 + 右侧面板）。**弹窗是数据驱动的**：导航分组看 app.js 顶部 `SETTINGS_SECTIONS`（加分组 = 加一项 + index.html 加 `tab-<key>` 面板），机器人管理是三视图（`robotView` 状态调度）：表格列表（原生 `<table>`，列看 `ROBOT_TABLE_COLS`）→ 点「编辑」进编辑页（表单字段看 `ROBOT_FIELDS`）→ 点「详情」进详情页（只读）。逻辑在 app.js：`state` 单一来源 → `apiXxx` 函数层 → `renderXxx` 渲染 → 设置弹窗（`renderSettingsNav`/`renderRobotManage`）→ 事件绑定 → `init`。机器人 CRUD 与会话暂存 localStorage（`demo05.robots/sessions/autoscroll`），后端接口落地后切换。

## 3. 经验与教训（归并式日志）
### 2026-10-05（首建）
- **契约现状**：`/chat` 返回纯文本 runId（非 JSON）；`/stream` 为 SSE，帧 data 是 JSON `{"id","type","data"}`、data 字段是 chunk 文本，`##END##` 哨兵已被服务端 takeUntil 过滤（前端只看到流自然关闭）。`robots`/`sessions`/`session` 的 service 返回 null——前端做了兜底（内置 test 机器人、sessionId 前端生成），后端落地后前端只需去掉 init 里的兜底分支。
- **坑：SSE 帧边界**：Redis Stream 转发经网络分包可能把一帧拆开，必须按 `\n\n` 攒缓冲再切帧，不能按行读——已在 `apiStream` 的 buf 循环体现。
