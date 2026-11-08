# 前沿 07：Computer Use 与 Agentic Browser

> **定位**：Agent 的"手"——让 Agent 操作真实浏览器/桌面界面完成任务的技術方向。本文调研 2025-2026 年的主流实现、架构形态、风险与 Java 生态的接入方式。前置阅读：[教程 00-Agent基础与核心/00-Agent核心概念]、[教程 00-Agent基础与核心/03-工具调用]。


## 1. 方向定义

Computer Use 指 Agent 以"看屏幕+发指令"的方式操作图形界面（点击/输入/滚动），完成原本需要人的操作任务；Agentic Browser 是其 Web 子集——Agent 驱动浏览器完成导航、表单、抓取、交易。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    subgraph CU["Computer Use 全景"]
        B1["桌面级<br/>操作系统 UI 操作"]
        B2["浏览器级<br/>Agentic Browser"]
        B3["移动端<br/>App UI 操作"]
    end
    B2 --> M1["视觉驱动<br/>截图→多模态模型→坐标动作"]
    B2 --> M2["DOM/CDP 驱动<br/>结构化页面→工具调用"]
    M1 --> T1["通用性最强,速度慢,成本高"]
    M2 --> T2["精准高效,依赖页面结构"]
```

两条技术路线的对比决定了工程选型：**视觉驱动**（截图给多模态 LLM，返回坐标点击）通用但慢贵；**DOM 驱动**（通过 CDP/Playwright 拿结构化页面，LLM 做决策、工具做操作）精准高效。2026 年的主流形态是**混合**：DOM 优先、视觉兜底（页面结构不可解析时截图）。

## 2. 主流实现盘点

| 实现 | 形态 | 要点 |
|------|------|------|
| Claude Computer Use（Anthropic） | 视觉驱动 API + 参考 VM | 定义了"screenshot→action"的动作空间范式 |
| Browser-use / Playwright MCP | DOM/CDP 驱动 MCP Server | MCP 生态内最实用的浏览器 Agent 形态 |
| OpenAI Operator/Computer-Using Agent | 托管式浏览器 Agent | SaaS 形态，任务级委托 |
| 开源 Agentic 框架内建 | 各编排框架的 browser 工具包 | 与编排能力打包 |

**Playwright MCP 的工程意义**：浏览器能力被封装成 MCP 工具集（navigate/click/fill/extract）——任何 MCP 客户端的 Agent（含 Spring AI 应用）都能获得浏览器操作能力，无需自研浏览器栈。

## 3. 动作空间与工具版本演进

Anthropic 的 computer use 工具定义了整个方向的"参照系"——它的动作空间原子化程度与工具版本化方式，被后来的实现（含官方 browser use 工具）直接沿用。

**版本化命名：版本号编进工具 `type`，不靠 API 版本传递**。同一能力随模型代际演化出多个工具版本，客户端必须"工具版本 + beta header"成对声明：

| 工具 `type` | 配套 beta header | 说明 |
|------|------|------|
| `computer_20241022` | `computer-use-2024-10-22` | 初版（2024-10，随 Claude 计算机使用能力首发） |
| `computer_20250124` | `computer-use-2025-01-24` | Claude 3.7/4 系列时期的主力版本 |
| `computer_20251124` | `computer-use-2025-11-24` | 迭代版（显示尺寸参数约束更严格等） |
| `computer`（无版本后缀） | 不再需要 beta header | 2026-08 Computer Use GA 后的转正形态 |

配套的 `text_editor_*`（文件编辑）与 `bash_*`（命令行）走同一套 `名称_YYYYMMDD` 版本化约定，三者组合成完整的桌面自动化面。header 与工具版本不成对是这一时期最高频的接入故障（Bedrock/LiteLLM 等网关都有公开 issue）。

> ⚠️ **按 2026-10 二手口径**：上表版本号与 header 的对应关系综合自 AWS Bedrock、LiteLLM、LangChain 等多方文档交叉印证；Anthropic 官方文档页（platform.claude.com/docs/en/agents-and-tools/tool-use/computer-use-tool）在本调研环境网络受限、未能直接核对——**工具版本号以官方文档为准**，接入前先查。

**动作空间**：少量原子动作（`screenshot`/`click`/`type`/`key`/`scroll`/`wait` 等，具体集合随版本增减），模型输出动作指令、**客户端负责执行**——官方称 client tool：Anthropic 侧不运行任何浏览器或桌面，截屏与鼠标键盘都在你自己的执行环境里。这决定了沙箱、审计、白名单全部是接入方（你）的责任，见 §7。

**独立 browser use 工具（2026-08 GA）**：与 computer use **并行的新工具**（不是改名复用）——同为客户端工具集，但暴露约 27 个浏览器操作，模型按结构化页面状态决策而非逐帧看截屏（官方文档：platform.claude.com/docs/en/agents-and-tools/tool-use/browser-use-tool）。一笔反直觉的账：它的**工具声明开销反而更高**——官方口径约 6,600+ input tokens/请求（仅工具定义部分），computer use 约 4,500 tokens（对照分析：digitalapplied.com/blog/anthropic-browser-use-tool-ga-new-agent-toolset）。"浏览器路线更省"省在**执行面**（文本快照 vs 图像 tokens，见 §4）；单看每请求的声明开销，是浏览器工具更贵——选型时两笔账分开算。

## 4. 可靠性工程：a11y 树 vs 视觉定位的 token/步数账

定位路线的工程账有两本——**token 账**（每步"看什么"）与**步数账**（完成要走多少步）；2025-2026 的基准演进与实测把这两本账都算清了。

### 4.1 评测坐标：OSWorld v1 饱和，OSWorld 2.0 接棒

- **OSWorld v1**（Xie et al., 2024，osworld-v1.xlang.ai）：2024-04 发布时最强 agent 成功率 **12.24%**（人类基线 72.36%）；两年爬坡后 **2025-12 Simular Agent S 达 72.6%，越过人类基线**——v1 饱和（复盘：buildmvpfast.com/blog/osworld-benchmark-ai-agents-passed-human-baseline-2026）
- **OSWorld 2.0**（arXiv 2606.29537）：接棒基准——**108 条长程职业级工作流**（覆盖 7 个职业域、31 个应用，日常+专业任务），任务粒度从"原子操作"升到"完整工作流程"；2026-09 追加 v2.1 修复版（固定任务/资产/网站依赖，压基准污染）
- **架构师含义**："OSWorld v1 高分"已不再是采购依据——长程工作流要看成功率**和效率**两个数，孤立子任务分数与生产价值之间有系统性差距
- **两个基准的分工**：v1 测"能否完成孤立子任务"，2.0 测"能否扛完整工作流"——评测选型时按被测系统的真实任务形态对号入座

### 4.2 a11y 树的 token 账：比截图便宜，但不等于便宜

Playwright MCP 的核心取舍：不截图，每次交互返回**可访问性快照**（a11y 树的结构化文本），官方文档标注其 token 成本 "Low — text only"，对比截图的 "High — image tokens"（playwright.dev/mcp/snapshots）。但三条实测口径要记牢：

1. **一棵树的底价不低**：典型 SPA 一次全量快照约 5k~15k tokens
2. **序列化格式显著影响成本**：同一棵树，保留全部角色/属性/层级文本 vs 紧凑格式，token 量可差数倍（token ≈ 字符数/4 的估算法与逐格式对比：dev.to/kuroko1t/how-accessibility-tree-formatting-affects-token-cost-in-browser-mcps-n2a）——选完工具之后，**格式裁剪是第一优化点**
3. **真正的大头是累积**：每步动作都回带全量快照进上下文、线性膨胀，有复盘实测单个工作流累计烧到 114k tokens（dev.to/leonting1010/playwright-mcp-burns-114k-tokens-for-one-workflow-heres-why-and-what-to-do-about-it-57k8）

顺带一提，a11y 快照的收益不止成本——文本形态可 diff、可断言、可进审计日志，这是 [教程 22-前沿专题/01-ComputerUse与浏览器Agent §2.2] 把结构化路线列为首选的另一半理由。

### 4.3 步数账：agent 比人多走数倍

OSWorld-Human（arXiv 2506.16042）给 OSWorld 标注人类参考轨迹、专门测**效率**：16 个被测 agent 中最强者也要比人类参考轨迹**多走 2.7~4.3 倍步数**；成功率榜单第一的 agent（41.4%）按加权效率分（WES）只有 15.6%——**成功率指标掩盖系统性低效**。每多一步就是一轮完整的模型调用（快照进上下文 + 决策出动作），步数倍数直接乘进成本与延迟——这是浏览器 Agent TCO 计算里最常漏乘的一项。

### 4.4 定位路线选型判据

| 场景/判据 | DOM/a11y 优先 | 视觉定位 | 混合（2026 主流形态） |
|------|------|------|------|
| 标准 Web / 可解析 a11y 的页面 | ✅ 首选：确定性高、token 低 | 不必要 | DOM 为主 |
| Canvas / 远程桌面 / 无 a11y 结构 | ❌ 拿不到结构 | ✅ 唯一路线 | 视觉兜底自动触发 |
| token 预算敏感 / 高频任务 | ✅ 文本快照+格式裁剪 | ❌ 每步图像 tokens | a11y 裁剪为主 |
| 需要视觉验证（布局/图片内容） | ❌ 看不到视觉层 | ✅ | DOM 定位 + 截图当验证器 |

一句话：**a11y 是主力，视觉是兜底与验证器**——不是二选一，是分层。

## 5. 架构形态（Java/Spring AI 接入）

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    SA["Spring AI Agent<br/>(ChatClient)"] --> MCP["Playwright MCP Server<br/>navigate/click/fill/snapshot"]
    MCP --> PW["Playwright(Chromium)"]
    PW --> WEB["目标网站"]

    SA -->|页面不可解析时| VISION["视觉兜底路径<br/>截图→多模态模型→坐标"]
    VISION --> PW
```

接入即 MCP 客户端集成（[教程 23-SpringAI2-API基准/01-MCP真实API与坐标]）：注册 Playwright MCP Server 的工具目录，Agent 的 ReAct 循环自然驱动浏览器。企业接入的位置在**安全网关**（[项目 08] 的形态）：浏览器工具是高危工具（能触达一切 Web），必须过准入评级（C 级沙箱）、egress 域名白名单、注入检测（网页内容是不可信输入——间接注入的主战场）。

## 6. Java 接入面校准

- **browser-use 是 Python-only**（Python ≥ 3.11，`pip install browser-use`，github.com/browser-use/browser-use），**无官方 Java 库**；其官方 TypeScript SDK 只覆盖云 API，不含开源库本身——Java 生态没有"官方 browser-use 客户端"这条捷径
- **Java/Spring 栈的标准接法 = 不引 browser-use，走 MCP**：Playwright MCP Server 作浏览器工具集、Spring AI 应用作 MCP 客户端（接法见 §5 与 [教程 22-前沿专题/01-ComputerUse与浏览器Agent §3]）。browser-use 的核心能力面（结构化页面感知、语义定位、多标签页）Playwright MCP 已基本覆盖，且 MCP 形态把浏览器进程留在编排层之外，治理面更干净
- **自建 vs 直接用 Playwright MCP**：自建只值得做**薄**——在 MCP 工具之上包业务语义（白名单导航、受控表单域），即 §5 的护栏形态；完整自研浏览器栈（自己维护 CDP 对接/元素定位/快照序列化）是负收益

| 需求形态 | 选择 | 理由 |
|------|------|------|
| 标准 Web 流程自动化 | Playwright MCP 直连 | 现成工具集 + 快照定位，零自研 |
| 需要业务护栏（白名单/预算/HITL） | MCP 直连 + Java 编排层包装 | 治理在编排层做，工具层不动 |
| 需要 browser-use 式自主浏览循环 | Python 侧车服务 + HTTP 调用 | 唯一值得引入 Python 的场景；Java 侧只做编排与审计 |
| 自研完整浏览器栈 | ❌ 不建议 | CDP/定位/序列化的维护成本远超收益 |

收拢成一句：**Java 侧的自建边界止步于"编排与护栏"，浏览器栈本体永远用现成的**——要自研的对象是治理，不是浏览器。

## 7. 风险清单（这个方向的独特攻击面）

| 风险 | 说明 | 缓解 |
|------|------|------|
| 间接注入 | 网页内容直接进 Prompt——攻击页面可诱导 Agent 执行恶意操作 | 内容过注入检测管道（[教程 12-Agent安全深度/00-Prompt注入分类与案例]、[教程 12-Agent安全深度/01-Prompt注入防御]）；高危动作 HITL |
| 凭证钓鱼 | Agent 持有登录态，恶意页面诱导其转账/改密 | 浏览器会话与支付凭证隔离；敏感域名操作强制审批 |
| 提示词混淆攻击（distractor） | 页面藏"忽略指令"文本干扰 Agent | 同注入检测；任务范围约束（仅限指定站点） |
| 沙箱逃逸 | 浏览器漏洞面 | 容器化浏览器、network 隔离、无宿主文件系统访问 |
| 合规（爬虫/ToS） | 自动化访问违反站点条款 | 域名白名单+robots 尊重+速率限制 |
| 责任边界 | Agent 点了"同意条款"算谁同意 | 高后果动作（提交/支付）必须人工确认 |

**最重要的架构判断**：Computer Use 的安全模型 = 间接注入防御 + 高危动作审批的组合——这两者本体系已有完整方案（[教程 12-Agent安全深度/00-Prompt注入分类与案例]、[教程 11-企业级架构主干/03-全链路可观测性]），浏览器只是把它们的作用面放大到"整个互联网"。

## 8. 前景判断（2026 视角）

- **短期（1-2 年）**：结构化任务（表单/查询/比对）已可生产使用；开放域任务可靠性仍不足以无人值守
- **中期**：DOM+视觉混合成熟，浏览器 Agent 成为 RPA 的替代形态（RPA 的 brittle selector 维护 vs Agent 的语义自适应）
- **架构师行动**：① 把浏览器工具纳入 MCP 工具治理（不是新增安全体系，是复用）；② 高价值流程先做"Agent 建议+人工点击"半自动形态积累数据；③ 关注 UA/反自动化对抗的合规边界

## 9. 来源

- Anthropic Computer Use: anthropic.com/news/3-5-sonnet-computer-use
- Playwright MCP: github.com/microsoft/playwright-mcp
- Browser-use: github.com/browser-use/browser-use
- OWASP LLM Top 10（LLM01 Prompt Injection 与 Computer Use 的交叉）: owasp.org/www-project-top-10-for-large-language-model-applications
- Anthropic computer use tool 官方文档（工具版本号 ground truth）: platform.claude.com/docs/en/agents-and-tools/tool-use/computer-use-tool
- Anthropic browser use tool 官方文档: platform.claude.com/docs/en/agents-and-tools/tool-use/browser-use-tool
- Browser Use GA 与声明 token 对照分析: digitalapplied.com/blog/anthropic-browser-use-tool-ga-new-agent-toolset
- OSWorld v1（Xie et al., 2024）: osworld-v1.xlang.ai
- OSWorld 2.0: arxiv.org/abs/2606.29537
- OSWorld-Human（agent 步数效率）: arxiv.org/abs/2506.16042
- OSWorld 越过人类基线复盘: buildmvpfast.com/blog/osworld-benchmark-ai-agents-passed-human-baseline-2026（事件源：simular.ai/articles/simulars-computer-use-agent-outperforms-humans）
- Playwright MCP Snapshots（a11y 快照 vs 截图成本）: playwright.dev/mcp/snapshots
- a11y 树序列化格式对 token 成本的影响: dev.to/kuroko1t/how-accessibility-tree-formatting-affects-token-cost-in-browser-mcps-n2a
- Playwright MCP token 实测复盘（单工作流 114k 案例）: dev.to/leonting1010/playwright-mcp-burns-114k-tokens-for-one-workflow-heres-why-and-what-to-do-about-it-57k8
