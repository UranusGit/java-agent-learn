# test15 前端手册

> 维护纪律：本文件由 frontend-gen skill 读写。教训**添加即归并**：写入前先与既有条目比对，同类合并、可提炼的提炼、过时的删除。

## 1. 怎么跑

- **流程定版（2026-12-06 用户裁定：前端永真，无 mock）**：api 层直接 fetch 后端接口；mock 层已拆除（mockState/mockRl 删除）。新接口 = 后端 stub（静态 JSON）→ 前端接入 → 后端实现替换；改契约 = 前端先行，后端未跟上时报错是**预期红灯**。契约事实源 = `docs/临时文档/企业级客服SaaS平台-test15-api.md`（端点总表，含状态图例 ✅/🟡/🔴）。当前状态：chat 新契约（tenantId+question）与 tenant 三端点均为 🔴（等 stub，按 03 篇 §3.2 写）；ticket/status ✅。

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

**总纲 = [界面架构基调文档](../../../docs/临时文档/企业级客服SaaS平台-test15-界面架构基调.md)（2026-12-06 立调，先读它再动任何页面）**。布局骨架：侧栏（品牌 + **NAV_GROUPS 数据驱动导航**，工作台/平台管理两组，未实现域灰置带里程碑徽标）+ 顶栏（唯一全局件：页面名 + 健康灯下拉详情）+ **视图自治**（每视图自带完整布局：chat = 身份条 + 对话流 + 输入区三段专属；tenant = 页头 + 表格，无输入区）。**导航即数据**：解锁新导航项 = 改 app.js `NAV_GROUPS` 一行。**租户上下文裁定**：数据隔离语义，身份 = 登录态（学习态由对话页身份条模拟），不是全局切换器；管理员视角天然看全量租户（用户 2026-12-06 裁定，见基调文档 §2/§5）。

## 3. 经验与教训（追加式日志）

### 2026-12-06（迭代 3 mock 态）
- **⑤ 迭代 3 契约变化（型 B 切真必读）**：chat 参数从 `message` **改名 `question`** 且新增 `tenantId` 必传（文档 03 篇 §3.3 ChatController）；被拒时流返回单帧哨兵文本 `当前租户请求过于频繁,请稍后再试`（半角逗号，无模型调用）——前端按哨兵逐字匹配识别为「系统拦截」渲染红条，生产态应由后端给结构化信号（学习态先这样）；管理面「应用」= 调 tenant/init upsert 覆盖档案，这就是学习态的算法热切通道（文档演示用 SQL UPDATE，两者效果一致）。三端点（init/get/chat-tenantId 行为）当前走内存 mock，ping/classify 是真接口；mock 三算法行为模拟在 app.js `mockRl`。
- **① 契约形态实证（推翻首版认知）**：`/test15/chat` 是 **chunked 纯文本流**（controller `Flux<String>` 未指定 produces → WebFlux 按 text/plain 直出；文档 01 篇口径「chunked 文本流」），**不是 SSE**——首版按 `data:` 帧解析导致页面「没反应」。解析器按响应 content-type 分流（event-stream 帧解析 / 纯文本 chunk 直追加）；chunked 分支 decoder 必须 `stream:true` + 结束后 flush（中文 UTF-8 分包截断）。（迭代 3 mock 态解析器暂收在 mock 层，切真时恢复真实流式 apiChatStream。）
- **② 架构形态裁定（用户 2026-12-06，永远生效）**：**端点 ≠ 页面——前端镜像产品架构，不镜像后端目录**。三分法：用户面 = 对话流主体；内部管线（工单分类等）= 系统动作卡随消息自动呈现，用户不直接调用；运维面（ping/健康检查等）= 侧栏健康灯自动巡检；管理面（租户治理等运营能力）= 侧栏导航独立视图。每个新增迭代能力先问「**真实产品里它以什么形态呈现给谁**」再画，禁止按端点糊页面。mock 定位 = **功能原型草图**（用户裁定：随手占位、形态优先），字段对齐交给切真/适配步骤；但 mock 必须收在 api 函数层（TODO(切真) 标注），渲染层从第一天按真实形态写。流程与两型提示词 = docs/临时文档/企业级客服SaaS平台-test15-前端先行联调提示词集.md。
- **③ 自动分类代价**：每次问答流完整结束后前端自动调 `/ticket/classify`，多一次 LLM 调用（deepseek-flash）；中断/被拦截的消息不成单。
- **④ 中文输入法坑**：Enter 分发须判 `e.isComposing`，否则拼音组合期回车误发送（app.js keydown 已处理）。
