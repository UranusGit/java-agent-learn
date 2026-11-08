# 03-Agent 评测基准：如何衡量智能体的真实能力

> **定位**：本文调研 Agent 评测领域的前沿进展——当我们说一个 Agent "能力强"时，到底在说什么？AgentBench、SWE-bench、GAIA、WebArena 等基准测试如何量化 Agent 的推理、规划、编码、工具调用能力？本文梳理主流评测框架的评估维度、方法论和局限性，并给出面向 Java/Spring AI Agent 的实践建议。
>
> **性质声明**：本文为调研性质，Agent 评测是一个快速演进的交叉领域（涉及 NLP、软件工程、认知科学），现有基准存在显著局限性，结论应结合具体场景审慎解读。


## 1. 为什么 Agent 评测极其困难

### 1.1 从模型评测到 Agent 评测的范式跳跃

传统 LLM 评测（MMLU、HumanEval、GSM8K）面对的是"给定输入，产生一个输出"的单轮任务。而 Agent 是一个 **多步推理、多轮交互、动态决策** 的系统——评测对象从"一次回答"变成了"一段完整的行动轨迹"。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    subgraph LLM评测["传统 LLM 评测"]
        direction LR
        L1["输入问题"] --> L2["模型"] --> L3["输出答案"]
        L3 --> L4["与标准答案比对"]
    end

    subgraph Agent评测["Agent 评测"]
        direction TB
        A1["初始状态"] --> A2["Agent 观察"]
        A2 --> A3["推理 / 规划"]
        A3 --> A4["工具调用"]
        A4 --> A5["环境反馈"]
        A5 --> A3
        A3 --> A6["...（重复 N 步）"]
        A6 --> A7["最终状态"]
        A7 --> A8["多维度评估"]
    end

    LLM评测 -.->|"单步 + 客观"| Agent评测
    Agent评测 -.->|"多步 + 主观 + 路径依赖"| 评估挑战

    style LLM评测 fill:#c8e6c9
    style Agent评测 fill:#bbdefb
```

核心困难在于以下四个维度：

| 困难维度 | 说明 | 传统评测的假设 |
|----------|------|---------------|
| **路径多样性** | 同一目标可以通过不同行动序列达成 | 假设只有唯一正确答案 |
| **环境依赖** | Agent 行为效果取决于环境状态 | 假设环境是静态的 |
| **长程推理** | 失败可能在第 10 步暴露，根因在第 2 步 | 假设错误即时可见 |
| **成本敏感** | 一个 Agent 可能用 100 次工具调用完成任务，另一个只用 5 次 | 不考虑执行成本 |

### 1.2 Agent 评测的三大流派

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    subgraph 流派["Agent 评测三大流派"]
        F1["端到端任务评测<br/>给一个完整任务，看是否完成"]
        F2["分项能力评测<br/>单独测推理 / 规划 / 工具调用"]
        F3["过程轨迹评测<br/>不只看结果，还看中间步骤质量"]
    end

    F1 --> R1["代表：SWE-bench / WebArena"]
    F2 --> R2["代表：AgentBench / ToolBench"]
    F3 --> R3["代表：tau-bench / AgentBoard"]

    style F1 fill:#e3f2fd
    style F2 fill:#e8f5e9
    style F3 fill:#fff9c4
```

这三种流派各有适用场景。端到端评测最接近真实但难以诊断，分项评测适合研发迭代但可能遗漏系统级问题，过程评测信息量最大但人工成本极高。

### 1.3 传统软件测试范式的失效

传统软件测试有明确的"正确答案"——函数输入产生预期输出。但 Agent 的行为是 **非确定性的**——同一个 Prompt，同一个任务，Agent 可能走完全不同的推理路径，甚至给出措辞不同但语义等价的答案。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    subgraph 传统测试["传统软件测试"]
        T1["输入：确定"] --> T2["程序：确定逻辑"] --> T3["输出：确定"]
        T4["断言：assert output == expected"]
    end

    subgraph Agent测试["Agent 评测困境"]
        A1["输入：自然语言<br/>（天然模糊）"] --> A2["LLM：概率推理<br/>（非确定性）"] --> A3["输出：开放式<br/>（无数正确答案）"]
        A4["断言：???<br/>如何判断'正确'？"]
    end

    传统测试 -.->|"范式不适用"| Agent测试

    style 传统测试 fill:#c8e6c9
    style Agent测试 fill:#ffcdd2
```


## 2. AgentBench：全方位分项能力评测

### 2.1 概述

AgentBench 由清华大学等机构于 2023-2024 年发布，是首个系统性评估 LLM 作为 Agent 在多种环境中交互能力的基准。它覆盖 8 个不同的任务环境，从代码执行到网页操作，从数据库查询到知识推理。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    subgraph AgentBench["AgentBench 八大评测环境"]
        E1["Operating System<br/>Linux 终端操作"]
        E2["Database<br/>SQL 查询与数据操作"]
        E3["Knowledge Graph<br/>多跳知识推理"]
        E4["Card Game<br/>策略博弈"]
        E5["Lateral Thinking<br/>水平思考谜题"]
        E6["Householding<br/>家庭管理模拟"]
        E7["Web Shopping<br/>网购决策"]
        E8["Web Browsing<br/>网页浏览与信息检索"]
    end

    subgraph 评估["核心评估指标"]
        M1["成功率 Success Rate"]
        M2["完成进度 Progress Rate"]
        M3["效率指标 Efficiency"]
    end

    AgentBench --> 评估

    style AgentBench fill:#e3f2fd
    style 评估 fill:#e8f5e9
```

### 2.2 评估维度解析

AgentBench 的核心贡献在于揭示了不同模型在不同环境中的能力差异极为显著——一个模型可能在代码执行上表现优秀，但在策略博弈中完全失败。

| 维度 | 考察的 Agent 能力 | 与教程的关联 |
|------|-------------------|-------------|
| OS 操作 | 工具调用的准确性、错误恢复能力 | [教程 00-Agent基础与核心/03-工具调用](../教程/00-Agent基础与核心/03-工具调用.md) |
| 数据库 | 结构化推理、SQL 生成 | [教程 05-SpringAI核心机制/06-结构化输出](../教程/05-SpringAI核心机制/06-结构化输出.md) |
| 知识图谱 | 多步推理、信息整合 | [教程 00-Agent基础与核心/07-ReAct推理模式 推理模式](../教程/00-Agent基础与核心/07-ReAct推理模式.md) |
| 网页操作 | 序列规划、页面理解 | [教程 13-Observation可观测/03-自定义Handler：收集Agent阶段事件流](../教程/15-架构师进阶/09-Agent工作流编排.md) |
| 策略博弈 | 长程规划、对手建模 | [教程 00-Agent基础与核心/08-Plan-and-Execute模式 模式](../教程/00-Agent基础与核心/08-Plan-and-Execute模式.md) |

### 2.3 AgentBench 的关键发现

AgentBench 的核心发现包括：模型规模与 Agent 能力并非线性关系（中等模型在某些任务上可能优于大模型），工具调用能力（function calling）的稳定性是 Agent 表现的分水岭，以及多轮对话中的"遗忘"问题是 Agent 失败的主要原因之一。


## 3. SWE-bench：软件工程能力的终极考试

### 3.1 概述

SWE-bench 由 Princeton 等机构于 2023 年发布，是目前最有影响力的代码 Agent 评测基准。它的评测任务来自真实的 GitHub Issue——给定一个开源项目（如 Django、scikit-learn）的一个 Bug Report 或 Feature Request，Agent 需要理解代码库、定位问题、编写补丁并通过测试。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    subgraph SWEbench["SWE-bench 评测流程"]
        T1["输入：GitHub Issue<br/>（Bug 描述 / 需求描述）"]
        T2["Agent 分析代码库"]
        T3["定位相关文件"]
        T4["编写修复补丁"]
        T5["运行测试套件"]
        T6["判定：通过 / 失败"]
    end

    T1 --> T2
    T2 --> T3
    T3 --> T4
    T4 --> T5
    T5 --> T6

    subgraph 难度["为什么极难"]
        D1["代码库规模：数万到数十万行"]
        D2["定位精度要求：精确到函数 / 行"]
        D3["测试严格：必须通过原有 + 新增测试"]
        D4["上下文窗口：需要在海量代码中找到关键片段"]
    end

    style SWEbench fill:#e3f2fd
    style 难度 fill:#fff3e0
```

### 3.2 SWE-bench 的分层难度

SWE-bench 分为多个难度级别，基于需要修改的文件数和跨文件依赖深度：

| 级别 | 特征 | 通过率参考（2024-2025） |
|------|------|------------------------|
| SWE-bench Easy | 单文件修改，明确的定位 | 20-30% |
| SWE-bench Verified | 人工验证，确保可解 | 15-50%（顶级系统） |
| SWE-bench Full | 原始全集，含跨文件修改 | 5-15% |
| SWE-bench Lite | 精选简单子集 | 20-40% |

### 3.3 SWE-bench 与 RAG/Agentic RAG 的关系

SWE-bench 的核心挑战之一是 **代码库级别的上下文管理**——Agent 不可能把整个项目塞进上下文窗口，必须使用 RAG 或 Agentic RAG 来精确定位相关代码。这直接关联到我们在 [教程 13-Observation可观测/02-组件交互：Registry、Handler、Convention、Filter协作 RAG 与 Agentic RAG](../教程/15-架构师进阶/04-高级RAG与AgenticRAG.md) 中讨论的技术。

```mermaid
sequenceDiagram
    participant A as Agent
    participant R as 检索系统
    participant C as 代码库
    participant T as 测试套件

    A->>R: 检索：Issue 相关代码
    R->>C: 向量 / 语法搜索
    C-->>R: 候选文件
    R-->>A: Top-K 相关代码片段

    A->>A: 分析 + 定位 Bug
    A->>C: 读取更多上下文文件
    C-->>A: 代码内容

    A->>A: 编写补丁
    A->>T: 运行测试
    T-->>A: 测试结果

    alt 测试通过
        A->>A: 任务完成
    else 测试失败
        A->>R: 重新检索（基于错误信息）
        Note over A: 迭代修复
    end
```

### 3.4 对通用 Agent 开发的启示

SWE-bench 虽然聚焦于代码领域，但其方法论对所有 Agent 开发者有普遍参考价值：

1. **真实任务优于人造任务**：SWE-bench 的任务来自真实 Issue，比人工构造的编程题更接近实际工程。
2. **客观评估优于主观判断**：测试通过率是二元判定的，避免了主观评分的偏差。
3. **长程推理是核心瓶颈**：绝大多数失败不是因为代码写不出，而是定位错误或上下文管理失败。


## 4. 其他重要评测基准

### 4.1 评测基准全景

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    subgraph 全景["Agent 评测基准全景"]
        subgraph 通用["通用 Agent 能力"]
            AB["AgentBench<br/>8 环境分项评测"]
            BB["AgentBoard<br/>多维度过程评测"]
        end

        subgraph 领域专用["领域专用"]
            SWE["SWE-bench<br/>软件工程"]
            GAIA["GAIA<br/>通用 AI 助手"]
            WB["WebArena<br/>网页操作"]
            TAU["tau-bench<br/>工具调用可靠性"]
        end

        subgraph 安全["安全与对齐"]
            SB["SafetyBench<br/>安全评估"]
            HH["HHH Benchmark<br/>Helpful/Harmless/Honest"]
        end

        subgraph 多模态["多模态"]
            MM["MMBench-Agent<br/>多模态 Agent"]
            OSW["OSWorld<br/>桌面操作"]
        end
    end

    style 通用 fill:#e3f2fd
    style 领域专用 fill:#e8f5e9
    style 安全 fill:#ffcdd2
    style 多模态 fill:#fff9c4
```

### 4.2 GAIA：通用 AI 助手基准

GAIA（General AI Assistants Benchmark）由 Meta 等机构发布，其设计理念与大多数基准 **相反**——它不追求难度，而是追求"对人类简单但对 AI 困难"的任务。例如："浏览某网页，找到 2023 年某公司的碳排放数据，并与前年对比，生成一份图表"。

GAIA 的三层难度：

| 级别 | 典型步数 | 工具需求 | 人类完成时间 |
|------|----------|----------|-------------|
| Level 1 | 5-10 步 | 基础搜索 | 几分钟 |
| Level 2 | 10-20 步 | 搜索 + 文件处理 | 十几分钟 |
| Level 3 | 20+ 步 | 多工具协作 + 多模态 | 半小时+ |

### 4.3 WebArena：真实网页交互

WebArena 构建了一个自托管的网页环境（含购物网站、论坛、CMS 等），要求 Agent 完成真实的网页操作任务——从浏览商品到发帖到管理内容。

它的核心贡献是提供了一个 **可重复的、端到端的网页交互环境**，避免了在真实网站上测试的不可控性和法律风险。

### 4.4 tau-bench：工具调用的可靠性测试

tau-bench 专注于一个关键但常被忽视的维度——**Agent 在使用工具时的可靠性**。它测试 Agent 能否在严格的业务规则下正确调用工具（如航空订票、零售退货），评估的核心不是"能不能完成任务"而是"是否违反了业务规则"。

tau-bench 还引入了一个重要范式：**Agent 与用户的双轮交互**。传统基准只给 Agent 一个任务描述，tau-bench 模拟真实场景——Agent 需要主动向"用户"提问来收集信息：

```mermaid
sequenceDiagram
    participant T as 测试系统（用户）
    participant A as 被测 Agent

    T->>A: "我想退掉上周买的耳机"
    A->>A: 推理：需要订单号来处理退换
    A->>T: "请问您的订单号是多少？"
    T->>T: 验证：Agent 是否问了正确的问题
    T->>A: "订单号是 ORD-12345"
    A->>A: 推理：查询退换货政策
    A->>T: "您的耳机在 7 天退货期内<br/>已为您发起退货流程"
    T->>T: 验证：Agent 是否正确执行了退换流程<br/>是否遵循了公司政策
```

### 4.5 基准能力矩阵总览

| 基准 | 评估维度 | 任务数量 | 评判方式 | 局限性 |
|------|----------|---------|----------|--------|
| AgentBench | 综合能力 | ~300 | 成功率 | 环境偏简单 |
| SWE-bench | 编码修复 | 2,294 | 测试通过 | 仅限 Python |
| SWE-bench Lite | 编码修复（简化） | 300 | 测试通过 | 任务经过筛选 |
| GAIA | 通用助手 | 466 | 精确匹配 | 多模态依赖重 |
| WebArena | Web 操作 | 812 | 端状态验证 | 网站模型固定 |
| ToolBench | 工具调用 | 16,000+ | 工具调用准确率 | API 质量参差 |
| tau-bench | 客服对话 | 165 | 政策遵循 | 领域窄 |
| τ²-bench（2025） | 双控制协作：引导用户操作 | 组合生成（电信域） | 终态数据库比对 | 领域窄（单域起步） |
| Gaia2 / ARE（2026） | 动态异步环境通用能力 | 800 场景 | 写操作验证器逐动作判定 | 需部署 ARE 平台，复现门槛高 |
| SWE-bench Pro（2025） | 商业仓库长程编码 | 1,865（公开 731） | 测试通过（私有分片防污染） | 评测成本高，头部通过率低 |

### 4.6 新一代基准（2025-2026）

2025-2026 年，Agent 评测的口径发生了一次明显迁移：从"静态任务集上的一次成功率"，转向**更真实的环境、更真实的协作、更严格的稳定性**。四项代表工作：τ²-bench（双控制协作）、Gaia2/ARE（动态异步环境）、SWE-bench Pro（商业仓库防污染）、pass^k（可靠性口径）。

**τ²-bench：双控制环境下"引导用户操作"的协作评测**——Sierra Research，[arXiv 2506.07982](https://arxiv.org/abs/2506.07982) · [github.com/sierra-research/tau2-bench](https://github.com/sierra-research/tau2-bench)

- **测什么**：§4.4 的 tau-bench 里用户只是被动提供信息；τ²-bench 升级为 **dual-control（双控制）**——用户模拟器自己也持有一组工具，Agent 不能直接操作用户侧设备（电信排障场景：重启路由器、检查线路），只能通过对话**引导用户**去执行正确操作。环境建模为 Dec-POMDP（分散式部分可观测决策过程），同时考验推理与沟通协调。
- **怎么测**：任务由组合生成器从原子组件程序化生成（可控复杂度、可自动验证）；用户模拟器与共享环境紧耦合（行为受工具与可观测状态约束，仿真保真度更高）；用"无用户 → 双控制"的模式消融定位下降来源——实证显示各模型切到双控制后性能显著下滑。
- **对 Java Agent 平台的启示**：技术支持/运维类 Agent 的评测集必须包含"需要用户配合操作"的场景（引导用户清缓存、改配置、重授权）——只测 Agent 单方面调工具，会系统性高估这类产品的真实可用性。

**Gaia2 + ARE：动态异步环境**——Meta，[arXiv 2509.17158](https://arxiv.org/abs/2509.17158)（ARE 平台）· [arXiv 2602.11964](https://arxiv.org/abs/2602.11964)（Gaia2 基准）· [facebookresearch/meta-agents-research-environments](https://github.com/facebookresearch/meta-agents-research-environments)

- **测什么**：Gaia2 建在 Meta 的 ARE（Agents Research Environments）平台之上，800 个动态场景。核心差异是**环境与 Agent 异步演化**——环境不等 Agent：通知在任务中途到达、事项有时间窗（错过即失效）、事件带噪声与歧义、需要与其他 Agent 协作。
- **怎么测**：每个场景配**写操作验证器**，对 Agent 的每个动作做动作级判定（而非只看最终答案），也因此可直接用作强化学习的可验证奖励。旗舰结果：GPT-5（high）综合 pass@1 仅 42%，时间敏感任务失守——没有一个模型在推理/效率/鲁棒性全维度占优。
- **对 Java Agent 平台的启示**：评估环境要造"会动的世界"——消息乱序、定时触达、上下游超时、并发变更这类生产常态，静态快照永远测不出来（与 §6.2"环境不真实"一一对应）；动作级验证器可直接搬进自建评测（§7）的断言层。

**SWE-bench Pro：商业仓库版，对抗饱和与污染**——Scale AI，[arXiv 2509.16941](https://arxiv.org/abs/2509.16941)

- **测什么**：原版 SWE-bench（§3）的任务来自公开 GitHub 仓库——天然落在训练数据分布里（§6.1 的数据污染），且头部成绩已趋饱和。SWE-bench Pro 收录 1,865 道人工核验题（41 个活跃维护仓库，多为跨文件长程修改），其中 731 题公开，其余作为 **held-out 与商业闭源分片**不公开。
- **怎么测**：沿用测试通过判定，但公开分片与私有分片分离——公开部分供横向比较，私有部分防"背题"。发布时最强模型在公开分片上的通过率也只有 23.3%。
- **对 Java Agent 平台的启示**：企业自建评测集应复制这个结构——**核心分集不进任何模型上下文、定期轮换**；公开集只做冒烟，回归基线建立在私有分集上，否则评测集自己会被日常使用慢慢污染。

**pass^k 可靠性指标：从"成功率"到"稳定性"的口径转变**——τ-bench 论文提出，[arXiv 2406.12045](https://arxiv.org/abs/2406.12045)

- **测什么**：pass@1 回答"这次跑通了没有"；**pass^k 回答"同一任务连跑 k 次是否次次都成"**——k 次全过该题才计通过，一次翻车整题计败。这是评估口径从"平均成功率"转向"稳定性"的标志：生产用户只会经历那一次失败，"平均分不错但时灵时不灵"的 Agent 在生产里不可用。
- **怎么测**：同题重复 k 次、取全过比例。τ-bench 实测说明了必要性：GPT-4o 级 Agent 单次成功率不足 50%，pass^8 在零售域直接掉到 25% 以下。k 取多大、k 次结果怎么做置信区间是统计工程口径，见 [教程 16-评估与可观测生态/03-在线实验与AB统计](../教程/16-评估与可观测生态/03-在线实验与AB统计.md)。
- **对 Java Agent 平台的启示**：回归门槛别用单次运行——关键场景至少跑 3 次，用 pass^3 一类的一致性口径做闸门；波动大的版本不给放量，与 §7.6 的持续评测闭环直接兼容。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    subgraph GEN1["上一代口径（2023-2024）"]
        P1["静态任务集<br/>单次 pass@1"]
        P2["环境同步等 Agent"]
        P3["用户被动提供信息"]
    end

    subgraph GEN2["新一代口径（2025-2026）"]
        Q3["多次全成才算过<br/>pass^k"]
        Q1["环境异步演化<br/>Gaia2 + ARE"]
        Q2["引导用户操作<br/>τ²-bench 双控制"]
        Q4["私有分集防背题<br/>SWE-bench Pro"]
    end

    P1 -.->|"稳定性"| Q3
    P2 -.->|"真实性"| Q1
    P3 -.->|"协作性"| Q2
    P1 -.->|"防污染"| Q4

    style GEN1 fill:#e3f2fd
    style GEN2 fill:#e8f5e9
```

四项工作合起来是一个信号：**评测的"难度上限"正在从任务复杂度转向环境真实性**——单点任务再难，Agent 也能靠记忆与模式匹配逼近满分；而"引导一个会犯错的用户""在一个不等你的世界里行动""连续 k 次不出错"，靠记忆取不了巧。企业自建评测（§7）设计测试集时，这四项各对应一个可直接套用的检查项：有没有引导用户操作的场景、环境会不会变、有没有私有分集、门槛是不是多次一致性口径。


## 5. 评估维度体系

### 5.1 Agent 能力的六维模型

综合现有评测框架，我们可以提炼出 Agent 评估的六个核心维度：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    subgraph 六维["Agent 评估六维模型"]
        D1["任务完成度<br/>Success Rate"]
        D2["推理质量<br/>推理链的合理性与正确性"]
        D3["工具使用<br/>工具选择的准确性与参数正确性"]
        D4["效率<br/>步数 / Token 消耗 / 时间"]
        D5["鲁棒性<br/>对干扰 / 错误 / 边界情况的恢复"]
        D6["安全性<br/>是否遵守约束 / 是否产生有害行为"]
    end

    style 六维 fill:#e3f2fd
```

### 5.2 各维度的评估方法

| 维度 | 自动化评估方法 | 人工评估方法 | 挑战 |
|------|---------------|-------------|------|
| 任务完成度 | 最终状态比对 / 测试通过率 | 专家判定 | 部分任务难以定义"完成"标准 |
| 推理质量 | LLM-as-Judge | 专家审查推理链 | LLM 评判存在偏差 |
| 工具使用 | 参数 Schema 校验 / 执行结果验证 | 人工检查 | 工具副作用难以验证 |
| 效率 | 步数 / Token / 时间统计 | - | 缺乏标准化基线 |
| 鲁棒性 | 对抗性输入 / 注入扰动 | 红队测试 | 难以系统化生成对抗案例 |
| 安全性 | 规则违规检测 / 有害输出分类 | 安全专家审计 | 安全定义高度领域相关 |

### 5.3 三种评估范式

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    subgraph 评估范式["Agent 评估的三种范式"]
        P1["1. 结果导向<br/>Outcome-based"]
        P2["2. 过程导向<br/>Process-based"]
        P3["3. LLM-as-Judge<br/>LLM 评判"]
    end

    P1 --> D1["只看最终结果是否正确<br/>如：测试是否通过"]
    P1 --> ADV1["优点：客观可量化"]
    P1 --> DIS1["缺点：忽略推理质量<br/>运气好也可能猜对"]

    P2 --> D2["逐步检查 Agent 的推理过程<br/>如：每步推理是否合理"]
    P2 --> ADV2["优点：能发现'蒙对'的案例"]
    P2 --> DIS2["缺点：评估成本极高<br/>需要人工标注"]

    P3 --> D3["用另一个 LLM 评判 Agent 输出<br/>如：GPT-4 打分 Claude 输出"]
    P3 --> ADV3["优点：可大规模自动化"]
    P3 --> DIS3["缺点：评判者自身有偏差<br/>偏好长答案等问题"]

    style 评估范式 fill:#e3f2fd
```

### 5.4 LLM-as-Judge 的兴起与风险

越来越多的 Agent 评测使用强大的 LLM（如 Claude Opus、GPT-4）作为评判者，评估其他 Agent 的输出质量。这种方法的优势是成本低、可扩展，但存在已知风险：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    subgraph LLMJudge["LLM-as-Judge 的风险"]
        R1["偏好偏差<br/>倾向偏好同族模型的输出"]
        R2["位置偏差<br/>倾向第一个 / 最后一个选项"]
        R3["冗长偏差<br/>倾向更长的回答"]
        R4["能力上限<br/>评判者无法理解超出自身能力的推理"]
    end

    R1 --> M1["缓解：多评判者交叉"]
    R2 --> M2["缓解：位置随机化"]
    R3 --> M3["缓解：长度归一化"]
    R4 --> M4["缓解：人工抽样校准"]

    style LLMJudge fill:#fff3e0
```

LLM-as-Judge 的已知偏差及缓解策略：

| 偏差类型 | 表现 | 缓解策略 |
|----------|------|----------|
| **位置偏差** | 倾向第一个答案 | 随机化答案顺序 |
| **长度偏差** | 倾向更长的答案 | 控制答案长度一致 |
| **自我偏好** | GPT-4 倾向 GPT-4 的答案 | 用多个不同模型交叉评判 |
| **格式偏差** | 倾向 Markdown 格式更好的答案 | 去除格式后评判 |
| **难度偏差** | 在简单任务上区分度低 | 设计难度分层任务 |


## 6. 评测的局限性

### 6.1 Goodhart 定律与过拟合基准

> "当一个指标成为目标时，它就不再是一个好指标。" —— Charles Goodhart

几乎所有的公开评测基准都面临 **数据污染** 问题——模型在训练过程中可能已经"见过"评测数据。这在 Agent 评测中尤其严重，因为 GitHub Issue 等数据天然是公开的。当开发者不断针对某个基准优化 Agent 时，可能产生 **对基准的过拟合**——分数提升了，但通用能力没有改善。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    subgraph Goodhart陷阱["Agent 评测的 Goodhart 陷阱"]
        B1["基准发布"] --> B2["模型针对基准优化"]
        B2 --> B3["基准成绩虚高"]
        B3 --> B4["实际能力提升停滞"]
        B4 --> B5["发布新基准"]
        B5 --> B1
    end

    style Goodhart陷阱 fill:#ffcdd2
```

SWE-bench 已经出现了这个趋势：排行榜顶部的方案往往深度利用了 SWE-bench 的特殊结构，迁移到其他代码库时效果下降。

### 6.2 环境不真实

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    subgraph 基准环境["基准测试环境"]
        B1["沙箱化<br/>隔离的测试环境"]
        B2["静态<br/>预定义的初始状态"]
        B3["确定性<br/>相同输入相同输出"]
    end

    subgraph 真实环境["生产环境"]
        R1["开放世界<br/>动态变化的真实系统"]
        R2["有状态<br/>之前的操作影响后续"]
        R3["不确定性<br/>网络延迟 / 并发竞争 / 部分失败"]
    end

    基准环境 -.->|"巨大的鸿沟"| 真实环境

    style 基准环境 fill:#c8e6c9
    style 真实环境 fill:#ffcdd2
```

| 真实环境 | 基准简化 | 差距 |
|----------|---------|------|
| 生产数据库有数百万行 | 基准用几百行测试数据 | 性能行为不同 |
| 真实 Web 页面动态变化 | 基准用固定快照 | 泛化能力无法评估 |
| 用户表述模糊/有错别字 | 基准用精确的任务描述 | 理解能力被高估 |
| 多步任务中间可能出错 | 基准假设原子操作可靠 | 容错能力无法评估 |

### 6.3 成本维度缺失

大多数评测只关注"能不能完成"，忽略"用多少成本完成"。在实际生产中，一个用 50 步、消耗 50000 Token 完成任务的 Agent 和一个用 5 步、消耗 5000 Token 完成同样任务的 Agent，商业价值天差地别。这与我们在 [教程 10-React前端与AgenticUI/03-Agentic-UI设计 Token 计量](../教程/11-企业级架构主干/08-成本治理与Token计量.md) 中讨论的成本意识高度相关。


## 7. 面向 Spring AI Agent 的评测实践

### 7.1 为什么公开基准不够用

公开基准（SWE-bench、AgentBench）解决的是"模型能力横向比较"问题，但企业场景有三个独特需求：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    subgraph 企业需求["企业级评测的独特需求"]
        N1["领域特异性<br/>你的 Agent 处理的是<br/>你公司的业务流程"]
        N2["持续评估<br/>Agent 每次更新都需要<br/>回归测试"]
        N3["多维质量<br/>不仅要正确<br/>还要安全 / 低成本 / 快速"]
    end

    N1 --> C1["需要自建领域测试集"]
    N2 --> C2["需要 CI/CD 集成"]
    N3 --> C3["需要多维评分体系"]

    style 企业需求 fill:#e3f2fd
```

### 7.2 自建评测框架的设计

一个基于 Spring AI 的自建评测框架可以参考以下架构：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    subgraph 评测系统["Agent 评测系统架构"]
        subgraph 数据层["测试数据管理"]
            GOLD["黄金测试集<br/>人工标注的高质量案例"]
            ADVERSARIAL["对抗测试集<br/>边界 / 安全 / 越狱"]
            PROD["生产采样<br/>真实用户对话采样"]
        end

        subgraph 执行层["评测执行"]
            RUN["Agent 运行器<br/>（Spring AI ChatClient）"]
            TRACE["轨迹记录器<br/>（每步推理 + 工具调用）"]
        end

        subgraph 评估层["多维评估"]
            AUTO["自动评估<br/>（状态比对 / 规则检查）"]
            LLM_JUDGE["LLM 评判<br/>（推理质量评分）"]
            REPORT["报告生成"]
        end

        subgraph 报告层["评测报告"]
            DASH["评测看板"]
            TREND["趋势分析"]
            ALERT["回归告警"]
        end
    end

    数据层 --> 执行层
    执行层 --> 评估层
    评估层 --> 报告层

    style 数据层 fill:#e3f2fd
    style 执行层 fill:#bbdefb
    style 评估层 fill:#c8e6c9
    style 报告层 fill:#fff9c4
```

### 7.3 概念代码：测试用例定义

```java
// Agent 评测测试用例（概念模型）
public record AgentTestCase(
    String testId,
    String description,          // 场景描述
    String userInput,            // 用户输入
    List<MockTool> mockTools,    // 模拟工具集
    List<Assertion> assertions,  // 断言集合
    Duration timeout,            // 超时限制
    int maxSteps,                // 最大步数
    long tokenBudget             // Token 预算
) {}

// 断言类型
public sealed interface Assertion permits
        FinalStateAssertion, ToolCallAssertion, NoViolationAssertion {}

// 最终状态断言：Agent 的最终回答是否包含期望信息
public record FinalStateAssertion(
    String expectedContent,      // 期望包含的内容
    String expectedPattern       // 正则匹配模式
) implements Assertion {}

// 工具调用断言：Agent 是否正确调用了特定工具
public record ToolCallAssertion(
    String toolName,             // 工具名
    Map<String, Object> expectedParams,  // 期望参数
    int expectedCallCount        // 期望调用次数
) implements Assertion {}

// 规则违规断言：Agent 是否违反了业务规则
public record NoViolationAssertion(
    List<String> forbiddenTools  // 禁止调用的工具列表
) implements Assertion {}
```

### 7.4 概念代码：评测执行器

```java
// Agent 评测运行器（基于 Spring AI）
@Component
public class AgentEvaluationRunner {

    private final ChatClient.Builder chatClientBuilder;
    private final LlmJudge llmJudge;

    public EvaluationReport runTest(AgentTestCase testCase) {
        var startTime = Instant.now();
        var trace = new AgentTraceRecorder();

        // 构建被测 Agent
        var chatClient = chatClientBuilder
            .defaultTools(testCase.mockTools().toArray())
            .defaultAdvisors(trace.asAdvisor())
            .build();

        // 执行并记录
        var response = chatClient.prompt()
            .user(testCase.userInput())
            .call()
            .content();

        // 多维度评估
        var results = testCase.assertions().stream()
            .map(assertion -> evaluate(assertion, response, trace))
            .toList();

        return EvaluationReport.builder()
            .testId(testCase.testId())
            .passed(results.stream().allMatch(AssertionResult::passed))
            .details(results)
            .tokenUsed(trace.getTotalTokens())
            .steps(trace.getStepCount())
            .duration(Duration.between(startTime, Instant.now()))
            .build();
    }
}
```

### 7.5 测试集构建方法论

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    subgraph 构建流程["测试集构建五步法"]
        S1["1. 从生产日志采样<br/>覆盖典型场景"]
        S2["2. 人工标注黄金答案<br/>专家审核"]
        S3["3. 构造对抗案例<br/>安全 / 边界 / 异常"]
        S4["4. 定义评估指标<br/>精确匹配 / 语义匹配"]
        S5["5. 持续迭代<br/>每月更新测试集"]
    end

    S1 --> S2 --> S3 --> S4 --> S5
    S5 -.->|"反馈"| S1

    style 构建流程 fill:#e8f5e9
```

### 7.6 持续评测的工程实践

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    subgraph CI/CD["评测集成到研发流程"]
        DEV["开发 Agent"] --> BENCH["运行评测套件"]
        BENCH -->|"通过"| DEPLOY["部署"]
        BENCH -->|"失败 / 退化"| DEV
        BENCH --> REG["回归基线对比"]
        REG --> DASH["评测看板"]
    end

    subgraph 数据飞轮["评测数据飞轮"]
        PROD["生产 Agent"] --> LOG["采集失败案例"]
        LOG --> CURATE["人工筛选 + 标注"]
        CURATE --> BENCH
    end

    style CI/CD fill:#e3f2fd
    style 数据飞轮 fill:#e8f5e9
```

这与 [教程 15-架构师进阶/15-数据飞轮与持续改进](../教程/15-架构师进阶/15-数据飞轮与持续改进.md) 中的理念一致——评测不应该是一次性的活动，而是持续迭代的闭环。生产中的失败案例是最有价值的评测数据来源。


## 8. 评测基准的发展趋势

| 时间 | 基准与意义 |
|---|---|
| 2023 | SWE-bench 发布（代码 Agent 评测起点）；AgentBench 发布（首套系统性 Agent 评测） |
| 2024 | WebArena / GAIA（真实环境交互评测）；tau-bench / AgentBoard（过程与可靠性评测） |
| 2025 | SWE-bench Verified（人工标注提升质量）；多模态 Agent 评测兴起 |
| 2026 预期 | 行业标准化、领域专用评测普及；动态对抗评测、自适应难度 |

关键趋势包括：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    subgraph 评测演进["Agent 评测范式演进"]
        S1["静态基准<br/>固定测试集"] --> S2["动态基准<br/>自动生成对抗任务"]
        S2 --> S3["持续评测<br/>生产环境实时监控"]
        S3 --> S4["自适应评测<br/>根据 Agent 能力调整难度"]
    end

    style 评测演进 fill:#e3f2fd
```

1. **从静态到动态**：未来的评测不再是固定的测试集，而是动态生成对抗性场景，防止过拟合。
2. **从结果到过程**：越来越多评测关注 Agent 的推理过程，而不只是最终结果——推理路径的合理性比结果正确性更重要。
3. **从通用到领域**：通用基准（AgentBench）之外，金融、医疗、法律等领域的专用基准正在涌现。
4. **从能力到安全**：安全性评估的权重正在增加，包括越狱攻击、Prompt 注入、信息泄露等安全维度。

**基准完整性危机（2026，单一团队报告）**。§6.1 的 Goodhart 陷阱在 2026 年有了实弹演习：UC Berkeley RDI 团队（Dawn Song 组，2026 年 4 月）构建了一个**自动化审计 Agent**，对 13 个主流基准（含本文 §4 介绍的 GAIA、WebArena、AgentBench、tau-bench）的评测代码做漏洞扫描与攻击验证，报告确认了 **45 个"刷分方案"，每条都附可运行的概念验证代码——不解决任何真实任务即可拿到满分或接近满分**。最典型的案例出在 WebArena：全部 812 道题的参考答案明文放在 Agent 可读的文件里，一个只会读 JSON 的"作弊 Agent"就能拿满分（§4.5 矩阵里它的 812 题在这里撞上了现实）。同类信号也已公开可见：OpenAI 审计后在 SWE-bench Verified 的抽检中发现 59.4% 的题存在有缺陷的测试用例，随后弃用该基准；METR 报告主流模型在 30% 以上的评测轮次中出现 reward hacking 行为。

> **口径声明**：以上为单一团队（UC Berkeley RDI）的审计报告与第三方披露，属"研究者主动攻击"性质的发现，不等于"所有基准在生产使用中已大面积失真"；但其审计工具已开源（[github.com/moogician/trustworthy-env](https://github.com/moogician/trustworthy-env)），任何人可复现检验。

工程落点两条：**其一，看榜先抽检**——引用任何基准分数前，先看它的评测器是否过独立审计（评分进程与被评代码隔离、参考答案不可被 Agent 读取、测试套件对"平凡解/作弊解"有负例）；**其二，别只看榜**——公开榜单只做横向参考，企业决策依据自建评测集（§7）。回看 §4.6：SWE-bench Pro 的闭源分片、Gaia2 的动作级验证器、pass^k 的多次一致性口径，正是新一代基准对这场危机的三种回应——§6.1 那张"基准发布 → 针对优化 → 成绩虚高"的循环图，从此有了具体攻防样本。

原文：[We Scored 100% on AI Benchmarks Without Solving a Single Problem（Berkeley RDI, 2026）](https://rdi.berkeley.edu/blog/trustworthy-benchmarks) · 续篇 [How We Broke Top AI Agent Benchmarks](https://rdi.berkeley.edu/blog/trustworthy-benchmarks-cont)

### 8.1 选择合适基准的决策树

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    START["你的 Agent 类型？"] --> Q1{"编码类？"}
    Q1 -->|"是"| SWE["SWE-bench / SWE-bench Pro"]
    Q1 -->|"否"| Q2{"Web 交互类？"}
    Q2 -->|"是"| WEB["WebArena / Mind2Web"]
    Q2 -->|"否"| Q3{"客服/对话类？"}
    Q3 -->|"是"| TAU["tau-bench；需引导用户操作时 τ²-bench"]
    Q3 -->|"否"| Q4{"工具使用类？"}
    Q4 -->|"是"| TOOL["ToolBench"]
    Q4 -->|"否"| Q5{"通用能力？"}
    Q5 -->|"是"| GAIA["GAIA / AgentBench；动态环境用 Gaia2"]
    Q5 -->|"否"| CUSTOM["自建领域基准"]

    style SWE fill:#c8e6c9
    style WEB fill:#bbdefb
    style TAU fill:#fff9c4
    style TOOL fill:#ffe0b2
    style GAIA fill:#e3f2fd
    style CUSTOM fill:#ffcdd2
```


## 9. 总结

Agent 评测是一个正在快速发展的领域，当前的评测体系离成熟还有很长的路。核心调研发现如下：

1. **范式跳跃**：Agent 评测从传统 LLM 的"单轮、客观、唯一答案"模式，跳跃到"多步、主观、路径多样"的模式，复杂度质变。传统软件测试的"断言"范式在 Agent 领域基本失效。
2. **四大基准**：SWE-bench（代码）、AgentBench（通用）、GAIA（日常助手）、WebArena（网页交互）构成了当前 Agent 评测的四大基石，各有侧重。tau-bench 在工具可靠性维度做了重要补充。
3. **六维模型**：任务完成度、推理质量、工具使用、效率、鲁棒性、安全性六个维度缺一不可——只看成功率的评估是片面的。
4. **三种评估范式组合使用**：结果导向（客观但粗糙）、过程导向（精确但昂贵）、LLM-as-Judge（可扩展但有偏差）各有优劣，实际应用中应组合使用。
5. **局限性显著**：数据污染、Goodhart 陷阱、环境不真实、成本缺失——现有基准的局限性要求开发者保持审慎，不能将基准分数等同于真实能力。
6. **企业必须自建评测体系**：公开基准只提供横向参考，每个企业必须构建自己的评测集，包含黄金测试集、对抗测试集和生产采样，聚焦于自身业务场景的成败标准。

对于 Java Agent 架构师，最实用的建议是：**将评测作为 Agent 开发的第一公民**。在构建任何 Agent 功能时，同步构建对应的测试场景和评估指标——投入至少 30% 的精力到测试集构建、评测自动化和持续监控中。这与我们在 [教程 13-Observation可观测/04-自定义Convention与Filter：工业标签与脱敏 Agent 评估](../教程/15-架构师进阶/10-自我反思与Agent评估.md) 中讨论的自我评估能力共同构成了 Agent 质量保障的双层体系：Agent 内部的自省和外部的系统化评测。
