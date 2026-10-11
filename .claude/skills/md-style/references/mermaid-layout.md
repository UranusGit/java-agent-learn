# Mermaid 布局：方向语法矩阵与控宽参数

> skill `md-style` §6 图表层的支撑数据。来源（2026-10-11）：mermaid.js.org 官方各图型文档逐节核实、Typora 官方文档与版本日志、GitHub issues、本仓库 docs 751 张 flowchart 的实证统计（竖版 TB+TD 471 / 横版 LR 279、91 处子图内 direction TB 用法）。

## 1. 方向语法矩阵（图型 × 方向支持）

| 图型 | 方向语法 | 支持值 | 备注 |
|---|---|---|---|
| flowchart / graph | 图头声明 `flowchart LR` | TB/TD（同义）、BT、RL、LR | 全版本支持；子图可 `direction` 覆写，见 §3 铁则 |
| stateDiagram-v2 | 首行 `direction LR` | LR/TB 等 | 复合状态内可再写 `state B { direction LR … }` |
| classDiagram | 首行 `direction LR/RL` | 同上 | — |
| erDiagram | 首行 `direction LR` | TB/BT/RL/LR | 子图需 mermaid 11.17.0+ |
| timeline | `timeline LR`（默认） | LR 默认；TD 需 11.14.0+ | 时段左→右、事件纵向堆叠，天然横版 |
| gitGraph | `gitGraph LR:`（默认） | LR 默认；TB 需 10.3.0+；BT 需 11.0.0+ | — |
| sequenceDiagram | **无方向语句** | — | 参与者横排、时间向下流，方向固定；"横向时序"是多年未实现的 feature request（issue #2050） |
| mindmap | 无方向语句 | — | 径向布局（中心向四周） |
| gantt | 无方向语句 | — | 甘特条天然从左到右 |
| journey / quadrantChart / pie | 无方向语句 | — | 固定布局 |

**结论**：作者可自由选横竖的只有 flowchart、stateDiagram-v2、classDiagram、erDiagram 四类——md-style §6 的横版默认只对这四类生效。

## 2. 横版 vs 竖版的选择判据

- **LR 适合"读一条链"**：流程链、管道、数据流、步骤序、架构主链——横向铺开像时间线/流水线。
- **TB 适合"往下钻"**：层级树、分类、组织架构、复杂分支决策——纵向展开像目录树。
- **横版清晰红利的前提**：主链 ≤7 节点、单标签尽量 ≤12 字。反例证据：有面向 AI 的绘制规范明确建议"复杂图优先 TB——LR 横向铺开会让标签挤、重叠"。
- **节点 >8 的直链 LR 是溢出高危区**：宽度 ≈ 列数 ×（节点宽+间隙），超预算即触发 Typora 整图缩小。
- **混排是主流打法**："横向管道 + 每站纵向细节"——整体 LR，支线装子图 TB 堆叠（官方文档与社区案例的示范形态）。

## 3. 子图 direction 铁则（"写了不生效"的第一大原因）

官方 Limitation（flowchart 文档原文）：

1. **子图内任一节点与子图外部连线 → 子图 direction 被静默忽略**，继承父图方向。
2. **把线连到子图 id 本身（`outside --> sub1`）→ 子图内部 direction 保留**。要竖排的组，把所有跨组连线接到子图上。
3. **子图内写 `TB` 不写 `TD`**：部分版本 `direction TD` 直接解析报错（issue #6338）。
4. 混合方向自 2017 年（issue #591）求到 2025 年仍属受限能力；mermaid 12 默认换 ELK 引擎后行为又有差异——**验收以 Typora 实渲染为准**。

## 4. 控宽参数详解（init 指令）

```
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}", "flowchart": {"curve": "natural", "wrappingWidth": 320, "nodeSpacing": 14, "rankSpacing": 20}}}%%
```

（本仓库 docs 已统一的范式，14+ 篇在用，可直接作为起点。）

| 参数 | 作用 | 实操要点 |
|---|---|---|
| `wrappingWidth` | markdown 字符串（反引号标签）自动换行的宽度阈值，默认约 200 | 横版节点取 300 上下；**中文压太低（如 100）只会挤成细长条**（中文无空格按字符断行效果差） |
| `rankSpacing` | LR 下 = **列间横向距离**（撑宽元凶）；TB 下 = 层间纵向距离 | 想压宽就调小它。注意：官方 schema 文字表述与实践语义相反，以实测为准 |
| `nodeSpacing` | LR 下 = 列内纵向距离 | 加大它只增面积不降宽 |
| `curve` | 连线曲率 | `natural`/`basis` 均为曲线；**禁止 `linear`/`step`**（用户裁定连接线一律曲线，见 memory mermaid-curved-edges） |
| `themeCSS` labelBkg 白底 | 连线标签底色修正 | 直接写 `edgeLabelBackground:"transparent"` 会解析成半透明黑（越改越黑），用 themeCSS 才是正解 |

标签层兜底：普通引号标签只能手工插 `<br/>`（断在 ` · `、`；，、：`、`→` 等自然边界）；markdown 字符串（反引号标签）配合 wrappingWidth 自动换行，但**中文自动断行不可靠，关键处手工 `<br/>` 兜底**。

结构层兜底：隐形链接 `~~~`（官方定位就是"改变节点默认位置的工具"）——LR 主链不变，把互不相连的支线节点串成纵向列。

## 5. Typora 渲染行为与版本坑

- **超宽图 = 整图等比缩小、字变小，没有滚动条**（mermaid 默认 `useMaxWidth: true`，SVG 按容器宽度缩放）。Typora 无内置图缩放/平移；想看大图右键另存 SVG/PNG（官方功能）。
- Typora 内置 mermaid 随版本走、无法单独升级：1.13 ≈ mermaid **11.13.0（Dagre 引擎）**。mermaid 12 的 ELK 布局在 Typora 不可用——mermaid.live 上调好的宽图到 Typora 可能变形，**验收以 Typora 实渲染为准**。
- 子图 direction、markdown 字符串自动换行等特性都需要较新内置版；老 Typora 上静默失效或整图报错，新写法先在 Typora 里跑最小用例自验。
- 导出：图随 HTML/PDF 导出；导纯 Markdown 时图退回源码；全局 mermaid CSS 变量在"换主题导出"时不生效——重要交付前在目标主题下目检。

## 6. 实战案例索引

- Mermaid 官方 flowchart 文档正文示例几乎全用 LR，含三层混排（`flowchart LR` → `subgraph direction TB` → `subgraph direction RL`）。
- Typora 官方 Draw Diagrams 页的决策流示例用 `graph LR`（短链决策流横排是官方背书形态）。
- mermaid-js discussion #7277（UART 管道）：整体 LR 串多级阶段、每级 subgraph TB 堆叠收发细节——"横管道+纵细节"完整可抄案例。
