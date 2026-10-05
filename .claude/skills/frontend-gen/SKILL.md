---
name: frontend-gen
description: SpringBoot 一体化项目的前端生成与适配 skill——为 demoXX 后端生成原生三件套前端（index.html/style.css/app.js），或根据后端逻辑/接口契约/响应体变化修改前端适配。仿 DeepSeek 简洁对话页结构（左栏会话列表 + 居中内容列 + 大圆角输入区），Claude 暖米配色。凡用户要求「生成前端」「做个页面」「前端适配我的后端」「改前端」「根据接口/响应体改页面」等，无论项目编号是几，一律先用本 skill。不写 React/npm，不碰后端 Java 源码。
---

# SpringBoot 一体化前端生成与适配

为 SpringBoot 单体工程生成或修改前端。核心信念：**前端是后端契约的镜像**——先摸清后端真实接口，再写页面；改前端前先确认契约哪里变了。

本 skill **自包含**：设计令牌（§2）、工程结构（§1）、SSE 实现要点（§5）全部内联，不依赖任何对话历史、其他 skill 或仓库里的既有前端。仓库中若存在先例前端（如 `src/main/resources/statics/<其他demo>/` 三件套），作为工程习惯参照优先对齐；没有也不影响——照本 skill 从零生成。文中示例统一用 `<demoXX>` 占位（XX = 两位项目编号，如 demo05），落地时替换为当前项目编号。

## 0. 硬边界

- **只写** `src/main/resources/statics/<demoXX>/` 下的前端三件套，**绝不碰**任何 `.java`、`pom.xml`、yaml（yaml 挂载配置缺失时给出片段让用户自己贴）。
- 前端验证只做**语法检查**（`node --check app.js`）；功能验证由用户刷新浏览器自己跑，不启动浏览器、不起服务。
- 接口契约**以后端 controller 真实代码为准**（读 `src/main/java/demo/demoXX/**`），禁止凭记忆或旧文档猜——响应体字段名猜错一个，前端就白写。
- 工程为 Boot 静态托管同源部署：前端所有请求写相对路径 `/demoXX/...`，无跨域、无代理、无构建。

## 1. 工程形态（每次生成都遵守）

三件套放 `src/main/resources/statics/<demoXX>/`：

```
src/main/resources/statics/<demoXX>/
├── index.html   # 骨架：侧栏 + 主区 + 输入区，不写样式不写逻辑
├── style.css    # 全部样式：开头 :root 设计令牌，注释分区
└── app.js       # 全部逻辑：头部「后端契约」注释块，之后 state -> api -> 渲染 -> 事件
```

挂载（`application-demoXX.yaml`，若用户还没配，给出片段提醒其粘贴，自己不改）：

```yaml
spring:
  web:
    resources:
      static-locations: classpath:/statics/<demoXX>/
```

用户访问 `http://localhost:8081/<demoXX>/`。

## 2. 设计系统（DeepSeek 结构 + Claude 配色，照抄即可）

布局 = DeepSeek 对话页三段式：**左侧栏**（约 248px，米灰底：品牌区 + 「新建」按钮 + 列表项 + 收起/展开）、**主区**（暖米白底、内容居中限宽列）、**输入区**（主区底部，大圆角胶囊输入框）。简洁大气 = 大留白、少边框、低饱和、圆角 12/16px、悬停用底色变化不用阴影。

`:root` 设计令牌（新项目直接复制，仓库先例如有则与先例一致）：

```css
:root {
  --bg-main: #FAF9F5;      /* 主区暖米白 */
  --bg-side: #F0EEE6;      /* 侧栏米灰 */
  --bg-hover: #E8E5DB;     /* 悬停 */
  --accent: #D97757;       /* 赤陶橙（主按钮/高亮/流式光标） */
  --accent-hover: #BE5D3F;
  --text: #1F1E1D;         /* 主文字近黑 */
  --text-2: #6E6B64;       /* 次要文字暖灰 */
  --border: #E3E1D8;       /* 分隔线 */
  --white: #FFFFFF;
  --radius-m: 12px;
  --radius-l: 16px;
  --serif: Georgia, 'Songti SC', 'SimSun', serif;
  --sans: -apple-system, BlinkMacSystemFont, 'PingFang SC', 'Microsoft YaHei', sans-serif;
}
```

页面标题/品牌字可用 serif；正文用 sans。消息气泡：用户消息右对齐浅底胶囊，助手消息左对齐近无框（只留间距），保持聊天产品的克制感。

## 3. 生成新前端（模式 A）

按顺序做，跳步会返工：

1. **通读后端**：找 `src/main/java/demo/demoXX/` 下全部 `*Controller`，逐端点记下：HTTP 方法、路径、入参（body/query 字段名）、响应体（record 字段名）、是否 SSE。SSE 端点要弄清：帧格式（`data:` JSON？）、每帧 `type` 取值及语义、结束哨兵（如 `##END##`）、异常时后端发什么。拿不准的字段就 curl 一次真实接口看原文。
2. **在 app.js 头部写契约注释块**：块首一行总述后端包名，然后逐端点列 `方法 路径 -> 响应说明`（含入参字段），SSE 端点每种帧 type 一行说明语义与载荷结构，再补一段「状态机/特殊情况」备忘（如停止生成、断线重连、空占位会话等本后端特有的坑）。这个块是后续一切适配的锚点——下次改前端时先对它 diff，就能立刻知道契约变了什么。
3. **写 index.html 骨架** → style.css（先贴 §2 令牌，再按区块写）→ app.js（state 对象 → api 函数层（每个端点一个函数）→ 渲染函数 → 事件绑定）。
4. **语法检查**：`node --check src/main/resources/statics/<demoXX>/app.js`，0 输出即过。告诉用户：重启/刷新后访问 `http://localhost:8081/<demoXX>/`。

## 4. 适配既有前端（模式 B）

用户的触发语通常是「后端加了 X」「响应体改成 Y 了」「页面上要能 Z」。步骤：

1. **先 diff 契约**：重读相关 controller，与 app.js 头部契约注释块对比，列出「变了什么」；前端其它部分**不动**。
2. **最小改动适配**：只改受影响的 api 函数、渲染分支、状态字段；HTML/CSS 只在确实需要新 UI 时才动。改动处加行内注释 `// ★ 适配：xxx`，说明对应的契约变化。
3. 契约注释块同步更新（它失真 = 下次适配的锚点失效）。
4. `node --check` 过关，报告改了哪些函数、用户该怎么验证（哪一步操作能看到新行为）。

## 5. 反复出现的实现要点

- **SSE 用 `fetch` + ReadableStream 手动解析**，不用 `EventSource`（后者只支持 GET、不能带 header、不能 abort 请求体）：按 `\n\n` 切帧、剥 `data: ` 前缀、`JSON.parse`、遇 END 哨兵关流。用 `AbortController` 支持切换会话/停止生成时中断旧流。
- **流式渲染**：为当前回复维护一个「流式气泡」DOM，正文帧往里追加；工具/状态类帧可能需要另起 UI（折叠条/状态行），此时把流式气泡引用置空，下一帧正文再开新气泡。
- **后端异常也是「正常关流」**时（END 帧收尾），前端无法从连接关闭方式区分结局——若后端提供会话/任务状态查询端点，流结束后调一次校准；没有就以后端最后的显式帧为准。
- **会话状态机**放 state 单一来源，渲染函数只读 state；禁止渲染函数里散落业务判断。
