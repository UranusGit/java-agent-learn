# test15 前端手册

> 维护纪律：本文件由 frontend-gen skill 读写。教训**添加即归并**：写入前先与既有条目比对，同类合并、可提炼的提炼、过时的删除。

## 1. 怎么跑

- **流程定版（2026-12-06 用户裁定：前端永真，无 mock）**：api 层直接 fetch 后端接口；mock 层已拆除（mockState/mockRl 删除）。新接口 = 后端 stub（静态 JSON）→ 前端接入 → 后端实现替换；改契约 = 前端先行，后端未跟上时报错是**预期红灯**。**契约事实源 = 后端实码（2026-12-06 用户裁定：代码是一点点手写的、是事实源，文档只是参考——手册与实码分叉时以实码为准，不做全量文档整改）**。当前状态：chat（tenantId+message）与 tenant 五端点全部真态 ✅；quota/acquire 仍 stub（永远放行，等限流闸接真）。**迭代 4（v16）前端先行已接新契约**：提问主入口切 `/test15/stream`（SSE）、会话三口（open/get）、旁听 `/stream/listen`——**后端 04 篇步骤 1 的 stub 写上之前，页面提问/会话区操作会报「HTTP 404」红字，这正是前端先行的预期红灯，照手册步骤 1 落 stub 后刷新即绿**。

- **落点与授权（2026-12-06）**：前端三件套在 `src/test/resources/statics/test15/`——用户挪入的「SpringBoot 一体化」形态，**用户已授权 frontend-gen 直接维护该目录**（CLAUDE.md 红线例外已登记）；`src/` 其余一切照旧禁触。
- **挂载（2026-12-06 用户裁定：保持纯 classpath，不加 file:）**：`application-test15.yaml` 现状 `static-locations: classpath:/statics/test15` 可用；推荐补一行缓存控制（javap 实证 `WebProperties$Resources$Cache$Cachecontrol.noCache` → 配置键 `spring.web.resources.cache.cachecontrol.no-cache`）：

  ```yaml
  spring:
    web:
      resources:
        cache:
          cachecontrol:
            no-cache: true
  ```

  效果 = 响应带 `Cache-Control: no-cache`：浏览器每次用前重新验证（没变 304 秒回、变了拿新的），根治启发式缓存。
- **前端改完「没生效」的三层排查（⑥，2026-12-06 双坑实锤，按序走）**：
  1. **浏览器启发式缓存**（最常见）：无 Cache-Control 头时浏览器按 Last-Modified×10% 自作主张缓存——**Cmd+Shift+R 硬刷新**；治本 = 上面那行 no-cache 配置。
  2. **IDEA 增量构建漏同步**（同轮多文件写入时 watch 丢失，实锤过一次：4 个文件只同步 2 个）：`diff target/test-classes/statics/test15/<文件> src/test/resources/statics/test15/<文件>`，不同则 `cp src/.../test15/<文件> target/test-classes/statics/test15/`。注意 test 资源编译输出在 **test-classes** 不是 classes。
  3. **服务器侧验证兜底**：`curl -s http://127.0.0.1:8082/style.css | grep <新类名>` ——命中即服务器已是新版，问题必在浏览器。
- **访问**：`http://localhost:8082/index.html`（static-locations 是「URL 根 → 该目录」的映射，`/index.html` 直接命中；端口 8082 不是 8081）。
- **缓存失效纪律（2026-12-06 立，v4 起生效）**：index.html 里 css/js 引用带版本参数 `?v=N`——**每次改过 style.css/app.js 必须递增 N**（HTML 引用变了 → 浏览器视为新 URL 强制拉新文件），否则浏览器启发式缓存继续喂旧文件（已三次实咬：SSE 误判、页面乱、视图切不动）。配套的治本项（可选）：yaml 加 `spring.web.resources.cache.cachecontrol.no-cache: true`（配置键已 javap 实证）。
- **⑦ 选择器与 HTML 结构对账（2026-12-06，v4 修复）**：JS 选择器 `#views` vs HTML `class="views"`（无 id）——视图切换静默空转（标题更新、内容不切，中段选择器命中零个元素不报错）。**症状识别**：「上半段生效、下半段静默无效」= 选择器空转或中段异常；改前端时 JS 里的 DOM 选择器与 HTML 的 id/class 逐一对照。
- **⑧ 浏览器验证禁令（用户 2026-12-06 裁定，永远生效）**：未经用户明确同意，绝对不准用 playwright/浏览器打开或验证页面（已写死 CLAUDE.md 硬规则 17）——交付验证只做 `node --check` 静态检查，页面功能由用户自己刷新验证。此前用 playwright 抓 #views bug 的做法未获授权，不再发生。
- 配置键实证链：`WebProperties @ConfigurationProperties("spring.web")`（spring-boot-autoconfigure）→ `WebFluxAutoConfiguration$WebFluxConfig` 注入 `WebProperties$Resources` 注册静态资源——`spring.web.resources.static-locations` 对 WebFlux 同样生效。
- 完整接口契约：见 app.js 头部注释块（以那里为准，本节不重复）。

## 2. 页面结构

**总纲 = 界面架构三分法 + 前后台分离（用户 2026-12-06 裁定，v18 定版；原基调文档已清理，要点全保留在本条：端点 ≠ 页面，前端镜像产品架构不镜像后端目录）**。**两个平台**：前台 `index.html` = 对话平台（用户面：对话 + 会话收件箱 + 旁听；DeepSeek 形态两栏，布局详见教训 ⑰）；后台 `admin.html` = 管理平台（运营面：租户治理表格/新增弹窗/连发测试 + 审批/成本灰置预告），两页侧栏底部互通入口。**导航即数据**：前台 NAV_ITEMS / 后台 ADMIN_NAV_ITEMS 数组——解锁新导航项 = 各改一处数据。**租户上下文裁定**：数据隔离语义，身份 = 登录态（学习态由前台侧栏「体验身份」下拉模拟，进页实时拉 /tenant/list），不是全局切换器；管理员视角天然看全量租户（后台表格）。**会话上下文（v16 起）**：会话号 = 记忆/多端同步/生命周期的寻址键——会话号簿按租户分桶记 localStorage `test15.sessions`（后端无 /session/list 的桥接，真实会话列表归迭代 5 历史持久化）；sweep 是运维口 curl 验证，**前端不开界面**（端点 ≠ 页面）。

## 3. 经验与教训（追加式日志）

### 2026-12-06（迭代 3 mock 态）
- **⑤ 迭代 3 契约变化（型 B 切真必读）**：chat 参数从 `message` **改名 `question`** 且新增 `tenantId` 必传（01/02 篇已按「契约一步到位」整改，03 篇 §3.2 同口径）；被拒时流返回单帧哨兵文本 `当前租户请求过于频繁,请稍后再试`（半角逗号，无模型调用）——前端按整条回复 === 哨兵识别为「系统拦截」渲染红条，生产态应由后端给结构化信号（学习态先这样）；管理面「应用」= 调 tenant/init upsert 覆盖档案，这就是学习态的算法热切通道（文档演示用 SQL UPDATE，两者效果一致）。
- **① 契约形态实证（推翻首版认知）**：`/test15/chat` 是 **chunked 纯文本流**（controller `Flux<String>` 未指定 produces → WebFlux 按 text/plain 直出；文档 01 篇口径「chunked 文本流」），**不是 SSE**——首版按 `data:` 帧解析导致页面「没反应」。解析器按响应 content-type 分流（event-stream 帧解析 / 纯文本 chunk 直追加）；chunked 分支 decoder 必须 `stream:true` + 结束后 flush（中文 UTF-8 分包截断）。（迭代 3 mock 态解析器暂收在 mock 层，切真时恢复真实流式 apiChatStream。）
- **② 架构形态裁定（用户 2026-12-06，永远生效）**：**端点 ≠ 页面——前端镜像产品架构，不镜像后端目录**。三分法：用户面 = 对话流主体；内部管线（工单分类等）= 系统动作卡随消息自动呈现，用户不直接调用；运维面（ping/健康检查等）= 侧栏健康灯自动巡检；管理面（租户治理等运营能力）= 侧栏导航独立视图。每个新增迭代能力先问「**真实产品里它以什么形态呈现给谁**」再画，禁止按端点糊页面。mock 定位 = **功能原型草图**（用户裁定：随手占位、形态优先），字段对齐交给切真/适配步骤；但 mock 必须收在 api 函数层（TODO(切真) 标注），渲染层从第一天按真实形态写。
- **③ 自动分类代价**：每次问答流完整结束后前端自动调 `/ticket/classify`，多一次 LLM 调用（deepseek-flash）；中断/被拦截的消息不成单。
- **④ 中文输入法坑**：Enter 分发须判 `e.isComposing`，否则拼音组合期回车误发送（app.js keydown 已处理）。
- **⑨ hidden 被 CSS display 覆盖（v10 实锤）**：给元素写了 `display: flex/grid` 等样式后，HTML `hidden` 属性失效（UA 的 display:none 被 CSS 显式值盖掉）——全局兜底 `[hidden] { display: none !important; }` 已入 style.css 头部；凡是 JS 用 `hidden` 属性控制显隐的组件都要有这条兜底。
- **⑪ `node --check` 只查语法不查变量声明（v13 实锤）**：`buildTenantRow` 丢了 `const tr = el('tr')` 声明行，语法检查通过但运行时 `ReferenceError: tr is not defined`——症状 = **接口 200 + 数据正常 + 渲染卡死在加载中**（与 ⑦「选择器空转」同族：上半段正常、下半段静默无效）。判别捷径：数据到了页面没动，**先看 Console 红字再看 Network**。对策：渲染函数改完用 node 最小 DOM stub 实跑一遍（/tmp 脚本 fakeEl + eval，能抓出 ReferenceError/undefined 这类运行时错误），不能只依赖 `node --check`。
- **⑫ Markdown 渲染管线（v14）**：助手消息 = `renderMarkdown()`（marked 解析 + DOMPurify 消毒）→ innerHTML，流式每帧全量 re-parse（acc 累积；增量切片会撕裂标签）。**选型**：本地托管 marked v15 + DOMPurify 3.5 双库单文件（无构建形态不能 npm，CDN 引用会离线翻车——库文件不带 ?v= 参数，业务文件照旧递增）；**LLM 输出 = 不可信输入**，innerHTML 前必须消毒（提示注入诱导模型输出 script/img onerror → 落地成 XSS）；**用户消息不进 md 管线**（纯 textContent——不被当 Markdown 解释，也不构成注入面）；`.md` 类关 pre-wrap（真实标签接管排版），用户消息保留 pre-wrap；中断提示改 insertAdjacentHTML（innerHTML 模式下 `textContent +=` 会把已渲染标签转义回纯文本）。
- **⑬ 注释里的 `*/` 陷阱（v14 实锤）**：块注释内容里出现 `*/` 序列（如想写「原始 `**`/`#`/``` 符号」）会**提前终止注释**，后面的文字变成裸代码——`node --check` 能抓到（SyntaxError），眼审抓不到。写注释举 Markdown 符号例时用文字描述（"粗体/标题/代码块符号"），不贴符号原文。
- **⑩ 型 B 适配：用户实码与文档契约的五处分叉（2026-12-06 v11，全部按「实码=事实源」跟随用户）**：① chat 参数名用户实码 = `message`（文档 01/02/03 篇写的是 question——**已裁定：代码为准、文档是参考，手册不整改**，实践以实码为准）；② init = `@PostMapping`（四参必传，query 传参兼容）；③ delete = `@DeleteMapping`，返回文案就是租户 ID（前端补「已删除：」前缀）；④ 状态值 = `TenantProfileStatus.ACTIVATE.name()`（拼写 ACTIVATE 非 ACTIVE，status chip 按它判定）；⑤ initProfile 用 `insert` 非 upsert——重复建档主键冲突 500（前端如实呈现；「应用」按钮对已建档租户会报错）。quota/acquire 仍是 stub（永远放行）。
- **⑥二 视图数据懒加载 + 弹窗随视图关闭（用户 2026-12-06 裁定，v9 起，永远生效）**：数据请求跟随视图进入（`switchView` 里拉取，每次进入都是最新），**启动时禁止全量拉取**——首页不该发不相关请求（如 list 404 红噪音出现在对话页）；body 级弹窗/遮罩在**切换视图时必须关闭**，否则会「漂」到别的视图上（v8 实锤：治理页开的弹窗漂到对话页）。

### 2026-12-06（迭代 4 前端先行，v16→v18）
- **⑰ 布局形态定版（v18 最终版，用户三轮裁定收敛）**：**前台/后台分离的多平台形态**（用户裁定「对话平台给用户、管理平台给管理员」——行业佐证：Intercom Inbox/Dashboard、Zendesk Support/Admin Center 都是分离应用）。**前台 index.html = DeepSeek 形态两栏**：侧栏一列（品牌 → 体验身份下拉 → ＋新会话 → 会话列表〔「进行中」分组〕→ 页面导航〔对话+灰置〕→ 底部〔健康灯 + 管理后台入口〕）+ 主区对话（**空态居中问候+居中输入框，首条消息后输入框落底**——empty-mode class 切换）；**「旁听」做成输入框内左侧的小 chip 按钮**（DeepSeek 深度思考同位）；无 topbar；旁听模式 = 顶部细横幅（红「旁听中 · 租户 / 会话 · 只收不发」+ 退出）+ 全局只读锁定。**后台 admin.html = 独立页面**：侧栏导航（租户治理 ● / 审批中心 灰 / 成本与用量 灰）+ 租户治理表格全宽（新增弹窗/行内热切/连发测试/删除）+ 底部「↩ 对话平台」互通入口；两页共用 style.css 设计令牌，JS 各自独立（app.js 前台 / admin.js 后台，api 层不共享——学习态两页独立演进）。**演进史**：v16 身份条+会话下拉（身份条挤爆）→ v17 收件箱三栏（用户：「三列丑」）→ v18 前后台分离+DeepSeek 两栏（定版）。**简洁纪律（用户裁定）**：没必要显示的不显示——配置类一律进后台/弹窗、未知状态 chip「—」、原文转述进对话流系统行。
- **⑱ 身份清单实时化（v17 起定版，用户裁定「进页就要实时获取」）**：init 时即拉 `/tenant/list` 刷新身份下拉（不再静态骨架写死）——身份下拉是收件箱的根，对对话页是**相关请求**，不违反「启动禁止不相关请求」纪律（那条禁的是治理页数据）；后端未起时**静默兜底当前身份 + console.warn**（对话页不打红噪音，红灯交给核心链路动作时如实报）。后台 admin.js 进页即拉表格（后台就是为看数据而来，不受前台懒加载纪律约束）。当前身份被删自动回落第一个租户并联动换会话号簿。会话号簿 localStorage 按租户分桶（后端无 /session/list，真实会话列表归迭代 5）。
- **⑭ 迭代 4 契约与前端形态**：04 篇「会话与多端流式」——① 提问主入口 `/chat` → **`/test15/stream`（SSE 帧协议）**：content 帧 ×N（id 单调序号）+ done 帧（data:[DONE]）收口，done 帧不渲染；限流/治理是 content 单帧，**哨兵判定从「整文 ===」换成前缀 startsWith「【限流】/【治理】」双口径**（/chat 旧哨兵仍供后台连发测试）。② 会话收件箱三动作：切会话（点侧栏列表项 → 换对话流 + 状态原文系统行插流）、＋新会话（自动编号 s-1xx → open 建档 → 确认行原文插流 + 列表立即亮绿）、状态 chip（session/get 原文判定 open 绿/closed 红/未知灰）。③ **旁听模式** = 双端同步窗：`?listen=1&tenant=&session=` 进入，禁用 + 常驻订阅 `/stream/listen`；帧逐条累积为助手气泡（md 管线同提问端），**收口帧「【系统】收到本轮回答结束标记」= 后端翻译好的 [DONE]，原样显示并结束本轮，下一帧新开气泡**。④ sweep 是运维口 curl 验证，不上前端（端点 ≠ 页面）。
- **⑮ SSE 手写解析的三道坎（v16）**：① **\r\n 归一**——SSE 规范允许 CRLF 行尾，手写解析先 `replace(/\r\n/g,'\n')` 再按空行分帧，否则 Netty 变体输出会分不出帧；② **帧尾残留兜底**——流关闭时缓冲区里可能剩最后一个没以空行收尾的帧，flush 后按一帧处理；③ **Accept 头显式带** `text/event-stream`——fetch 手写不带会吃 406（04 篇排查表同款）。解析共用函数 `parseSseFrame`/`readSse`（app.js 与 admin.js 各持一份）。
- **⑱ 身份清单实时化（v17，用户裁定「进页就要实时获取」）**：init 时即拉 `/tenant/list` 刷新身份下拉（不再是 HTML 静态骨架 acme/globex）——身份下拉是收件箱的根，对对话页是**相关请求**，不违反「启动禁止不相关请求」纪律（那条禁的是治理页数据）；后端未起时**静默兜底当前身份 + console.warn**（对话页不打红噪音，红灯交给核心链路动作时如实报）。治理页操作后 renderTenantSwitch 同步同一份清单；当前身份被删自动回落第一个租户并联动换会话号簿。会话号簿仍 localStorage 按租户分桶（后端无 /session/list，真实会话列表归迭代 5）。
- **⑯ stub 验证脚手架的三个坑（v16/v17 实锤，/tmp/test15-it4-verify.mjs）**：① **indirect eval 里 `const` 不进全局**——function 声明会，但 `const state`/常量不会，断言取不到；解法 = eval 时拼接一句 `globalThis.__app = { state, ... }` 导出。② **stub 的 textContent 赋值必须清空 children、className 赋值必须同步 classList 集合**——真实 DOM 语义如此，stub 不做同形则「清空重建」「contains 判定」类逻辑全测不准（「下拉 3 项」「去重失效」两处误报即此因）。③ 断言期望值要先推演被测行为再写——「回落到清单第一项」这类联动改状态后，后续断言的旧值假设全部失效。
- **⑯二 会话原文进流的呈现纪律（v16 定）**：后端纯文本行（open 确认/get 状态）**原样以系统行（.sys-line 中性胶囊）插进对话流，前端不翻译不改写**——与租户治理 row-result 同思路：契约是文本行就按文本行展示，前端只做判定（chip 颜色）不做转述；错误也走系统行并带「后端未跟上 = 预期红灯」指路（区别于 error-bar 红——那留给请求层异常）；**连续同文本去重**（连点新建失败不堆叠同一条提示）。
