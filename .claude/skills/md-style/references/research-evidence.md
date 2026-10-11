# md-style 规范的调研依据

> 本文档沉淀 2026-10-11 的四路并行调研结论与来源，供修订条文或向用户解释"为什么"时查证。规范条文本身在 SKILL.md；本文只回答"这条凭什么"。

## 0. 调研范围

四路并行：① Markdown 风格指南（Google/阮一峰/中文文案排版指北/CommonMark/markdownlint 60 条规则全集）；② Typora 与 Vue 主题特性（官方文档 + 主题仓库源码 + 本地 vue.css 逐行实证）；③ 优秀文档案例与排版实践（Vue 官方写作指南/Diátaxis/GitHub alerts/awesome-readme/中文社区高赞帖）；④ 可读性科学（行宽/扫读/组块化/强调效应的论文证据）。

## 1. 可读性科学证据（带效应量）

| 规范条目 | 证据 | 等级 |
|---|---|---|
| 行宽 50-75 字符 | Dyson & Haselgrove (2001)：55 cpl 阅读最快且理解优于 100 cpl；Baymard Institute (2022) 大规模可用性测试同结论 | 高 |
| 中文行长 30-45 字、上限 48 | W3C《中文排版需求》clreq §7.1.1.5（理想区间 17-40 字，横排上限 48） | 高 |
| 扫读是主导模式 | Nielsen "How Users Read on the Web" (1997)：79% 用户扫读新页面，仅 16% 逐字读；NN/g 湾区 20 年 300+ 人眼动数据集确认 | 高 |
| 结构化改写提升可用性 +124% | **Morkes & Nielsen (1997)**：简洁 +58%、可扫读布局 +47%、客观语言 +27%，合并 +124%；第二轮 +159% | 高（1997 年小样本，方向性结论） |
| F 型模式 | Nielsen (2006) 眼动；**2017 更新版澄清：F 型是差结构页面的症状**——正确用法是把关键信息前置，不是把内容摆成 F 形 | 高 |
| 列表 3-7 项、一层一个焦点 | Miller (1956) 7±2；Cowan (2001) 修正为约 4 组块；Bower et al. (1969) 层级组织使回忆率 73% vs 19%（3-4 倍）；Rey et al. (2019) 分块效应元分析（小-中效应量） | 高 |
| 标题改善理解与回忆 | Lorch (1989) 综述、Lorch (2001) 概要任务实验 | 高 |
| 加粗只利被加粗词 | Cashen & Leicht (1970) 隔离效应：加粗词回忆显著提升，**周边未加粗文本不受益甚至受损** → 满屏加粗 = 没有加粗 | 高 |
| 变化维持注意力（错落有致） | Berlyne (1958) 新异刺激触发朝向反应；Yamaguchi et al. (2004) 新异效应随重复快速习惯化 → 变化须节制 | 机制推演（无文档场景直接实验） |
| 字号行距 | Rello, Pielot & Marcos (2016, CHI)：文本密集内容 ≥18px；过紧行距诱发跳读与回读 | 高（Typora 主题已定 16px/1.6，无需用户操心） |
| 中文正文内词间空格有害 | Bai et al. (2008) / Inhoff et al. (1997) 眼动实证。**注意边界**：这只否定"中文词与词之间加空格"，不否定中英文之间的盘古之白（后者是印刷惯例 + 社区规范，无决定性实验，等级：中） | 高 / 中 |

### 误传证伪（写条文时别引错）

- **"Cushman & King 行宽研究"不存在**。Cushman (1986) 真实存在但主题是三种媒介疲劳比较，不是行宽。行宽依据引 Dyson & Haselgrove (2001)。
- **"Dillon 124% 论文"是误传**。+124% 的真实出处是 Morkes & Nielsen (1997, Sun Microsystems)。

## 2. 风格指南条目来源

| 规范 | 来源 |
|---|---|
| 一篇一个 H1 / 禁跳级 | markdownlint MD025/MD001；Google 开发者风格指南 headings 节 |
| 标题命名（动词原形/名词短语、不放编号与链接） | Google 风格指南；阮一峰《中文技术文档的写作风格指南》title 章 |
| 段落四原则（空行分隔/一段一主题/中心句段首/段首不留空白） | 阮一峰 paragraph 章；Markdown Guide |
| 中文长句 ≤20 字宜 / 40 字上限、避免一逗到底 | 阮一峰 text 章 |
| 列表定界符统一 `-` 和 `1.`（混用拆列表） | CommonMark Spec 0.31.2 §Lists（Example 301/302 实证） |
| 列表内代码块缩进对齐父项内容列 | CommonMark Example 286-289（差 1 格从列表项变代码块）；Markdown Guide |
| 表格 3-5 列、对齐声明、单元格只放行内格式 | Markdown Guide extended-syntax；Google 风格指南 Tables 节 |
| 中英空格/全角标点/专名大小写/标点不连用 | 《中文文案排版指北》(sparanoid)；阮一峰 marks 章；markdownlint MD044 |
| 简体横排默认弯引号 | GB/T 15834-2011《标点符号用法》（直角引号是竖排/港台习惯，属团队审美选择非国标） |
| 代码块围栏 + 语言标注、嵌围栏用更长围栏 | CommonMark §Fenced code blocks；markdownlint MD040/MD048 |
| 禁裸 URL/空链接/图片无 alt/重复标题 | markdownlint MD034/MD042/MD045/MD024 |
| 禁粗体段冒充标题 | markdownlint MD036 |
| 行尾两空格 = 硬换行陷阱 | GitHub 官方文档；markdownlint MD009 |

## 3. 节制成原则出处（callout/emoji/强调的配额依据）

- **Google 开发者风格指南 Notices**：notice 会被读者跳过，用量最小化；不确定该不该用就先写正文；**不允许两个 notice 连排**——连排说明内容组织有问题。
- **Vue 官方文档写作指南**（github.com/vuejs/docs writing-guide.md）：特殊块每页 ≤2 个，超了集中成"注意事项"小节；任何情况下两个 alert 不相邻；禁 emoji（分散注意且跨文化不稳）；禁 easy/just/obviously 这类否定读者努力的词；一次只引入一个新概念。
- **GitHub 官方 alerts 文档**：alerts 只在真正关键处用，每篇限 1-2 个。
- **awesome-readme 与无障碍共识**：emoji 只做章节锚点与状态标记、正文零 emoji、结构不能依赖视觉元素仍成立。
- **Diátaxis**（diataxis.fr）：教程/操作/解释/参考四象限分离；教程要"早且频繁给可见结果"；参考类内容朴素统一不需要行文花样；分隔线只在大块之间。
- **Ant Design 文档**：API 规格表四列式（名称/类型/默认值/说明）已成为中文技术文档通用参考形态。

## 4. callout 实现方式对比（SKILL.md §4.1 的依据）

| 方案 | Vue 主题下表现 | 结论 |
|---|---|---|
| 纯 blockquote | 绿竖线+浅绿底，无语义引导 | 可用但读者不知是提示还是引用 |
| **粗体首词 blockquote** | 同上 + 首词给语义；全渲染器一致 | **主推方案** |
| GitHub alerts `> [!NOTE]` | Typora 1.8+ 识别但**主题无专属样式**（grep 零命中），渲染=普通引用块 | 不推荐（无视觉增益、兼容面窄） |
| VitePress `::: tip` | 完全不渲染 | 排除 |
| HTML details 折叠 | 浏览器默认样式，Typora 编辑体验差；alerts 在其内不渲染 | 尽量不用 |

跨工具事实：Hugo 官方确认 `[!NOTE]` 语法在 GitHub/Obsidian/Typora 间互通，是跨工具兼容最好的带色 callout——但那是"有 alerts 样式的主题"；Vue 主题恰好没有。

## 5. 完整来源清单

**官方规范**：CommonMark Spec 0.31.2（spec.commonmark.org）；GFM（docs.github.com 写作语法）；markdownlint Rules.md（DavidAnson/markdownlint，60 条）；Typora 官方（support.typora.io：Markdown Reference / Draw Diagrams / Code Fences / About Themes / What's New in 1.8）；W3C clreq（w3.org/TR/clreq）；GB/T 15834-2011。

**风格指南**：Google 开发者文档风格指南（developers.google.com/style：headings/lists/tables/notices）；Google 文档最佳实践（google.github.io/styleguide/docguide）；阮一峰《中文技术文档的写作风格指南》（github.com/ruanyf/document-style-guide）；《中文文案排版指北》（github.com/sparanoid/chinese-copywriting-guidelines）；carwin/markdown-styleguide；SemBr（sembr.org）；Derek Sivers《Writing one sentence per line》（sive.rs/1s）。

**案例与框架**：Vue 官方文档写作指南（vuejs/docs writing-guide.md）；Diátaxis（diataxis.fr）；awesome-readme（matiassingers）；Ant Design 文档；GitHub Blog alerts 公告（2023-12-14）；VitePress markdown 文档。

**论文（可读性）**：Dyson & Haselgrove 2001 (IJHCS)；Rello et al. 2016 (CHI)；Morkes & Nielsen 1997/1998；Nielsen 1997/2006/2017 (NN/g)；Miller 1956；Cowan 2001；Bower et al. 1969；Sweller 1988；Rey et al. 2019 元分析 (Educational Psychology Review)；Berlyne 1958；Cashen & Leicht 1970；Bai et al. 2008；Inhoff et al. 1997。

**中文社区**：掘金 Markdown 速查与坑（2026-02）；frank-lam《开发者如何编写优雅的技术文档》；peterjxl《Markdown 排版规范》（cnblogs）；少数派排版分享（sspai.com/post/36468）；kalasearch《给程序员的中文写作指北》。

**主题**：blinkfox/typora-vue-theme（现役）；MamoruDS/typora-vue-dark-theme；Marx/typora-vue-theme（已 404）；本地 `vue.css`/`vue-dark.css` 逐行实证（2026-10-11）。

## 6. 第二轮调研来源（2026-10-11 补充：章节规划 + Mermaid 横版）

**章节规划与内容编排**：
- 金字塔原理（Minto Pyramid，untools.co/minto-pyramid；SCQA 框架）；MECE（Wikipedia/麦肯锡源头）；渐进式披露与层级上限（NN/g progressive-disclosure 专文）
- 章节切分轴（DITA concept/task/reference/troubleshooting；用户旅程切分，VTEX/Pronovix 开发者门户实证）
- Google 设计文档实践（industrialempathy.com/posts/design-docs-at-google，Malte Ubl：章节序、10-20 页甜点区、Alternatives 后置）；ADR Nygard 格式（一页内）；Amazon 6-pager（六段叙事、每段 3-4 句）；Standard Readme（RichardLitt/standard-readme）
- Diátaxis 教程律（diataxis.fr/tutorials：成品预告禁"你将学到"、每步可见结果、解释外移、反模式清单）
- 康奈尔笔记法（Cornell LSC 官方 5R）；费曼式一句话总结
- 中文写作经验：微信工程师写作 Tips（腾讯云社区）；掘金《手把手教你写好技术文章》《程序员如何写出技术好文》（目录即论证路线）；中文章节编号国标依据（科技类 1/1.1 点分 vs 公文类"一、（一）"，GB/T 9704-2012 与学位论文规范交叉证实）
- "三次点击规则"被证伪（NN/g 2019）；TOC ≤3 级实务标准（Microsoft Learn/学术规范）
- 顶层组块 4-9 取低端：Miller 1956 + Cowan 2001（与 §1 列表依据同源）

**Mermaid 横版**：
- 方向语法矩阵：mermaid.js.org 官方各图型文档逐节核实（flowchart/stateDiagram/classDiagram/erDiagram/timeline/gitGraph/sequence/mindmap/gantt/journey/quadrantChart/pie）
- 子图 direction 限制（官方 Limitation 节 + issue #6438/#6338/#591/#2050）；`useMaxWidth` 行为（Base Diagram Config schema）
- Typora 版本线（What's New：1.13 内置 mermaid 11.13.0、Dagre 引擎；无横向滚动条的历史请求 typora-issues 2018）
- 横竖版选择经验（mermaidviewer.net/mdview.io 方向指南、SegmentFault/博客园中文教程、"复杂图优先 TB"的 AI 绘制规范）
- 实战案例：官方文档 LR 示范、Typora 官方 `graph LR` 决策流、mermaid-js discussion #7277（横管道+纵细节）
- 本仓库实证：docs 全库 751 张 flowchart 方向统计、91 处子图内 direction TB 用法、统一 init 范式（14 处同款配置）
