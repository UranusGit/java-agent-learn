# Vue 主题与 Typora 渲染实证数据

> 本文档是 skill `md-style` 的实证数据层。来源：① 用户本地主题文件 `~/Library/Application Support/abnerworks.Typora/themes/vue.css`（485 行）与 `vue-dark.css`（819 行）逐行分析（2026-10-11）；② Typora 官方文档（support.typora.io）与现役主题仓库 blinkfox/typora-vue-theme 的调研核实。所有"渲染成什么样子"的判断以本文件为准，不凭想象。

## 1. 主题来源说明

- 原版仓库 `Marx/typora-vue-theme` 已 404；现役、被 Typora 官方主题商店收录的是 **blinkfox/typora-vue-theme**（979 星），`vue-dark.css` 来自 MamoruDS/typora-vue-dark-theme。
- 用户本地版本与线上版有差异（如内容列宽度：本地 `max-width: 1750px`，线上版 860px）——**以用户本地文件为准**。
- 字体：正文 Ubuntu / Source Sans Pro（中文字形回退系统字体），等宽 Fira Code / Roboto Mono。主题自带 `vue/fonts.css`，只拷 CSS 不拷 `vue/` 文件夹会静默回退系统字体。

## 2. 配色体系

| 角色 | 色值 | 出现位置 |
|---|---|---|
| 主色（Vue 绿） | `#42b983` | 链接文字、引用块左边框（4px）、高亮底色的同系色 |
| 正文色 | `#34495e`（深灰蓝） | 正文、h1-h5 标题（**标题不是绿色**） |
| 行内代码/脚注 | `#e96900`（橙红）+ 底 `#f8f8f8` | `code`/`tt`/`.md-footnote`——全文对比度最强的颜色 |
| 代码块内链接/字符串 | `#22a2c9`（青蓝） | `.cm-link`/`.cm-string` |
| 语言标签 | `#b4654d` | `.md-lang` |
| 高亮底 | `#EBFFEB`（浅绿）+ 字 `#222` + 加粗 | `mark`（`==xx==`），与主题绿同系 |
| 分隔线 | `#e7e7e7`（2px） | `hr` |
| 表格线/表头 | 边框 `#dfe2e5`、表头 `#f2f2f2`、斑马纹 `#fafafa` | table 系 |

协调色板（如需 HTML 内联着色，从此取色不违和）：绿 `#42b983` / 文 `#34495e` / 橙 `#e96900` / 青蓝 `#22a2c9`。

## 3. 元素样式详表（本地 vue.css 实证）

| 元素 | 关键样式 | 排版推论 |
|---|---|---|
| h1 | 2.2rem，无装饰，padding-bottom .4rem | 一篇一个，是文档门面 |
| h2 | 1.75rem + **border-bottom: 1px solid #ddd** + margin 35px 0 15px | 大节骨架线，层级分隔主力 |
| h3 | 1.4rem，无装饰 | 小节 |
| h4 | 1.2rem | 子话题，正文最深层级 |
| h5 / h6 | 均为 1rem；h6 额外变灰 `#777` | 与正文无区分度，写作不用 |
| blockquote | border-left 4px `#42b983` + 底 rgba(66,185,131,.1) + 字 `#777` + padding 10px 15px | 教科书级 callout 底子 |
| 行内 code | `#e96900` + 底 `#f8f8f8` + 圆角 2px + 0.92rem | 最跳颜色，只给机器物 |
| mark | 底 `#EBFFEB` + 字 `#222` + 加粗 500 + 圆角 | 核心关键词专用 |
| 代码块 .md-fences | 底 `#F8F8F8` + 1px `#F4F4F4` 边框 + 圆角 2px + 0.85rem | 浅色风（非深底） |
| 语法高亮 | 几乎走 Typora 内置 CodeMirror 主题（主题只覆盖 link/string 两类 token） | 换语言高亮效果 ≈ Typora 默认 GitHub 风 |
| 表格 | 全边框 + 斑马纹 + 表头 `#f2f2f2` 加粗 + 左对齐 + padding 6px 13px；打印时防跨页断裂 | 无横向滚动优化——≤5 列 |
| hr | 2px `#e7e7e7` | 大块分隔用 |
| 脚注上标 | 橙字灰底（同行内代码色系） | 次要信息去处，悬停可预览 |
| YAML front matter | 灰底块 `#f7f7f7`、85% 字号、圆角 | 支持，低调元信息卡 |
| [toc] | 仅上下 20px 边距，无专门设计 | 可用，朴素 |
| 任务列表 | 仅一行 checkbox 位置修正 | 可用，朴素 |
| kbd / 上下标 / details 折叠 | **无主题样式**（grep 零命中），走浏览器默认 | 慎用；核心内容别塞 details（Typora 所见即所得下编辑体验差） |

## 4. vue-dark.css 差异要点

- 底 `#1f1f1f`、正文 `#eeeeee`；行内代码变橙字 `#f3b37f` + 半透明黑底 + **加粗**。
- **mark 高亮未做暗色适配**：仍是浅绿底 `#EBFFEB` + 深字 `#222`——夜间模式下是刺眼亮斑。夜间重度使用应少用高亮或自行覆盖样式。
- 代码块才是深底（`hsl(0,0%,10%)`）；h2 分隔线 2px 深灰；更多元素用 Vue 绿。

## 5. Typora 语法支持清单

### 默认可用

标题（自动生成锚点 id，Cmd+点击跳转）、引用、有序/无序列表、任务列表（可点击切换）、围栏代码块、数学块 `$$…$$`、GFM 表格（`:` 定对齐）、脚注（悬停上标预览）、水平线、YAML front matter（`typora-root-url` 可给本地图片加路径前缀）、`[toc]`、删除线 `~~`、emoji `:smile:`、行内/引用式链接、图片、HTML（`<u>`、`<span style>`、`<iframe>`、`<video>`）。

### 需在 偏好设置 → Markdown 手动开启（默认关闭）

- **高亮 `==xx==`**（渲染为 `<mark>`）
- **上标 `X^2^` / 下标 `H~2~O`**
- **行内公式 `$…$`**
- **Callouts / GitHub Style Alerts**（Typora 1.8+）
- **Diagrams**（Mermaid 总开关）

> 后果：读者 Typora 未开启对应设置时，`==xx==`、`X^2^`、`$…$` 按字面显示。写作前确认自己环境已开启；给别人的文档慎用这些扩展。

### Mermaid

支持 sequenceDiagram、flowchart、gantt、classDiagram、stateDiagram、pie、requirementDiagram、gitGraph、C4、mindmap、timeline、quadrantChart、sankey、zenuml、xychart。全局选项走自定义 CSS 变量（`--mermaid-theme: forest` 与 Vue 绿最协调、`--mermaid-flowchart-curve` 等）；图内首行 `%%{init: …}%%` 内联配置同样有效。图的语法规范见 skill `mermaid-typora`；**方向选择与控宽见 `mermaid-layout.md`**（Typora 内置 mermaid 版本线：1.13 ≈ 11.13.0，Dagre 引擎）。

导出坑：导出纯 Markdown 时图退回源码；导出 HTML/PDF 换主题时 mermaid 全局变量不生效——重要交付前在目标主题下目检。

## 6. GitHub Alerts 在 Vue 主题下的真实情况

`vue.css` / `vue-dark.css` 中 grep `alert|callout|admonition` **零命中**（实证）：

- Typora 1.8+ 开启偏好后，`> [!NOTE]` 等五种语法能被识别（不报错），但渲染结果 = 普通绿引用块，无图标、无五色区分。
- 语法写错（类型小写、`[!` 后有空格）则连引用块语义都不对。
- **结论**：在本主题下需要 callout 语义时，用「粗体首词引用块」`> **⚠️ 注意：**…`——视觉效果完全一致且语义更显式，跨渲染器（GitHub/Obsidian/VS Code）表现一致。

## 7. 主题自定义入口（用户侧微调）

- 小改不必 fork 主题：在主题目录新建 `base.user.css`（全局生效）或在 `vue.css` 末尾追加覆盖规则。
- 调试：视图 → 开发者工具（macOS 也可从 Safari Develop 菜单连入）检查元素选择器。
- 常见微调：`#write { max-width: … }` 改版心宽度；`#write mark { … }` 调高亮色；`--mermaid-theme` 调图配色。
