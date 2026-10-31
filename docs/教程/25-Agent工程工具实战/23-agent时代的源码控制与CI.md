# 教程 25-Agent工程工具实战：Agent 工程工具实战 — 23-agent时代的源码控制与CI

> **定位**：前沿章第二篇，视角从"任务"拉到"基建"。当 agent 把代码产出量推高一个数量级，最先垮的不是写码的人，而是**为人类节奏设计的工程基建**——源码控制、构建、CI。本篇两块内容：① Anthropic 五个月全量迁移自研版本控制系统 **Scion** 的完整案例（日合并量从 2,500 涨到 30,000+ 之后，git 的哪些设计假设失效了、他们用什么换）；② 测试影响分析（TIA）服务被 25 倍 CI 负载逼着三次打补丁、最终重设计的全过程与**你现在就能抄的四条原则**。与 16 篇的分工：16 篇已收过这篇 CI 文章的"教训视角"（三次补丁存活期、always plan for the exponential），本篇收**技术细节视角**——架构长什么样、你的仓库怎么落地。
>
> **口径**：来源逐节标注，数字忠实原文；Scion 为 Anthropic 内部系统（官方明说不适合通用替代 git），学习价值在**设计推理**而非系统本身。
> **读者前置**：[教程 25-Agent工程工具实战/16-Anthropic内部工程实践案例集 §2]（CI 三补丁的教训视角）；[教程 25-Agent工程工具实战/14-大型代码库与长青项目实战]（仓库级配置——本篇是它的时间维度续篇：仓库在 agent 高吞吐下的演化）。

## 1. 瓶颈转移：数字先说话

2026 年的 Anthropic 内部，"写代码"这个环节发生了量级变化，官方给出了一组可以逐个记住的数字：

| 维度 | 数字 | 出处 |
|------|------|------|
| 日均合并变更 | 2026-05 约 **2,500** → 2026-09 **30,000+**（12 倍） | Scion 文章 |
| 人均代码产出 | 平均 **8 倍**于 2021-2025 基线（按季度） | CI 文章 |
| 其中 Claude 写的占比 | **80%**（且大量参与评审与批准 PR） | CI 文章 |
| monorepo 体量 | main 分支历史近 **100 GB**、压缩工作副本 **25 GB+** | Scion 文章 |
| 日均代码 checkout | 约 **2,500 万次**（仅 CI，不含开发环境/agent 沙箱/研究作业） | Scion 文章 |
| naive fetch 流量 | 若不优化，相当于每天 **600 PB+** 的 git 流量 | Scion 文章 |
| 测试数量增长 | **10 倍**（工程师只增加了名义数量） | CI 文章 |
| CI job 增长 | 六个月 **25 倍** | CI 文章 |

官方对瓶颈转移的判断句值得记：**"coding is no longer the bottleneck to building systems or doing research. The bottleneck, now, is all of the developer infrastructure built for human scale: source control, builds, and CI."**（写码不再是瓶颈；瓶颈变成了所有为人类规模修建的开发基建。）而且这条曲线有自我加速性——官方原话："latent demand for merging code is practically infinite, and every bottleneck we remove immediately leads to a further increase in the amount of code we produce"（合并代码的潜在需求近乎无限，每移除一个瓶颈，产出立即再涨一截）。

压力传导链条画出来：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    A["agent 产出代码<br/>8x/季度·80% Claude 写"] --> B["PR 评审提速<br/>（agent 互评+人审 intent）"]
    B --> C["合并量暴涨<br/>2,500 → 30,000+/天"]
    C --> D["CI 压力<br/>job 六个月 25x"]
    D --> E["源码控制压力<br/>checkout 2500 万次/天<br/>naive = 600PB/天"]
    E --> F["基建重设计<br/>Scion + TIA 重写"]
```

这张图要得出的结论：压力是**顺着交付流水线向后传导**的——写码提速后，下一个卡点依次是评审、合并、CI、版本控制；你不需要今天就有 30,000 合并/天，但你该知道自己沿着这条链走到了哪一环（§6 的自查表）。

> **来源**：Redesigning source control at Anthropic（2026-10-13，https://www.anthropic.com/engineering/redesigning-source-control ；知识库 `02_knowledge_corpus/claude_com/article/article-anthropic-engineering-redesigning-source-control.md`）；Agentic coding is straining CI（2026-09-14，Sachin Malhotra，https://claude.com/resources/articles/agentic-coding-is-straining-ci-heres-how-we-scaled-test-impact-analysis-at-anthropic）。

> **自查一问**：上面这张传导链里，你的仓库现在卡在哪一环？（多数个人/小团队还在第一环——瓶颈仍是"人或 agent 的产出"，基建压力尚未出现；这不是坏事，但值得知道下一环长什么样。）

## 2. Scion 的六原则：哪些 git 假设失效了

Scion 不是"git 慢了所以重写一个快的"——官方的推理起点是一个**使用形态的根本变化**：

> 我们像多数公司一样把 git **当中心化系统用**（一个权威副本），但我们的客户端几乎全是 **agent 与 CI 作业——它们天然永远在线**。git 为"分布式、离线工作"设计的那些优秀特性（每个 clone 是完整自足仓库），正在**主动破坏**我们扩展的能力。

从这个观察出发，Scion 确立了六条设计原则。每条都值得对照 git 的对应假设读一遍——**这不是 git 不好，是工作负载换了**：

| # | Scion 原则 | git 的对应假设 | 一句话原理 |
|---|-----------|---------------|-----------|
| ① | 客户端永远在线 | 每个 clone 离线自足 | 客户端与协议围绕"服务器永远可达"设计，数据按需取 |
| ② | 客户端-服务器不对称 | 每个客户端都是完整服务器 | 服务器答历史/blame/diff/合并/rebase；客户端只维护**有界本地缓存**+磁盘文件布局+文件系统监控——自己几乎不算什么，换来本地数据极少 |
| ③ | 源码控制服务化驱动新应用 | 工具要问仓库问题得自备本地副本 | 客户端用的全部查询都经 API 暴露——自动 bisect/revert 管线这类内部工具**没有廉价编程式访问就不可能在规模上成立** |
| ④ | 一切水平可扩展 | 靠 mirror 集群顶（他们峰值跑过**数百个 git mirror**） | 数据分布式存储，**任何地方都没有全量物化副本**（服务器上也没有）；无 packfile，**无仓库维护**这一概念 |
| ⑤ | commit 廉价、增量、无锁 | 本地 commit 再 push | 一切 commit/rebase/merge 都在服务器上发生（没有 push 这个动作）；成本随**变更大小**而非仓库大小伸缩；**refs（分支/标签）被刻意抑制**——全局一致状态是扩展隐患，只留 main 与发布分支 |
| ⑥ | 工作副本可选且稀疏 | checkout 是工作的前提 | 协议以 sparse checkout（只含要的目录）与 virtualized checkout（文件按读取物化）为中心；CI 问"这个 commit 和合并基的 diff"直接问服务器，**跳过 checkout 本身** |

原则③值得单独展开一句：它把源码控制从"文件存储"升格为"**可编程的问题解答服务**"——这一步是后面 superfan 运维（§4）、自动化 bisect/revert 这些新玩法的共同前提。原理⑤的"抑制 refs"最反直觉但推理最硬：分支本质上是一个"所有服务器必须达成一致的全球状态"，在每秒多次合并的负载下，每加一个需要全局同步的指针都是扩展负债。

前置技术诚实标注：官方明说巨大 monorepo 的源码控制有先行者——Google 的 Piper、Meta 的 Sapling（服务端 Mononoke，其 Bonsai 数据模型被 Scion 沿用）——Scion 的贡献是**按 agent 负载重新取舍**这些经验。

> **来源**：同 §1（§Principles for agent-scale source control 六原则与全部推理忠实转述）。

> **自查一问**：六原则里哪几条**只有 agent 负载才需要**、人类负载下纯属过度设计？（③⑥在人类小团队基本用不上；①②的取舍取决于你的客户端构成——如果你的"客户端"也开始变成 agent 和 CI 作业，权重就变了。）

## 3. Scion 怎么工作：changeset、derived data 与三层缓存

### 3.1 数据结构：changeset 与 derived data

Scion 的工作单元是 **changeset**——一条 write-ahead log 里的记录。与 git commit 的关键差异：commit 存"指向树的指针"，changeset 存"**相对第一父级的变更文件清单** + 指向 blob 存储中压缩文件内容的 content-addressed 指针"。changeset 在**服务器端创建、即刻全局可见**（没有本地 commit 再 push 的两段式）。这个结构直接换来高吞吐：没有 packfile 要接收、没有锁与跨服务器协调、没有 refs 要移动（技术上支持 refs，但移动一个 ref 只是对 Spanner 单行的 compare-and-swap，与创建 changeset 完全解耦）。

changeset 只记录"变了什么"，所以它本身答不了"这行最后谁改的"——这类问题由 **derived data**（派生数据）回答：file blame、path history、commit graph 的 skip list 等。派生数据的设计三妙处：① 每种派生数据**递归定义**（某 changeset 的值由其父级的值算出）；② 每种可独立选择**急算或懒算**（不物化不需要的）；③ 客户端永远看不到内部结构——**优化派生数据不用改客户端**。官方说他们随系统长大"很多次"新增派生数据类型（如抄检测、按路径文件搜索的新索引）。

### 3.2 checkout 架构与收益

拉取协议也重新设计了：Scion 的协商（negotiation）**不告诉服务器客户端已有什么**，而是直接从客户端想要的根树出发递归请求缺失的树与 blob——每个请求针对一个**永不变化**的 content-addressed 对象，所以任何缓存都能作答，架构天然是分层缓存；没有单次数 GB 的 packfile 响应，过程高效且可续传；sparse/virtualized checkout 不需要特殊支持——客户端不想要的树根本不请求。

部署形态是严格分层的三级缓存（客户端经 socket 连本节点的 **scion-daemon** → 区域 **scion-cache**（内存流式吐对象，不计算不压缩）→ 权威 **scion-server**（读 Spanner/云存储））：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    C["scn 客户端<br/>（agent/CI/人）"] --> D["scion-daemon<br/>节点级对象缓存<br/>定期从快照刷新"]
    D -->|缓存未命中| CA["scion-cache<br/>区域缓存·内存直吐<br/>不算 delta 不压缩"]
    CA -->|缓存未命中| S["scion-server<br/>权威层<br/>Spanner + 云存储"]
    D -.->|同构 RPC·严格分层<br/>隔离故障域| S
```

这张图要得出的结论：三层响应**同一套 RPC**、客户端不需要知道缓存拓扑，但**严格禁止跨层直连**——为了隔离故障域（防止一个区域缓存故障冲垮权威层拖垮全局）。每层缓存命中率 **>99%**、无长命状态，所以伸缩只是加机器。

收益数字（官方原文）：基建足迹比 git mirror 时代**小 200 倍**（CPU+内存）；checkout 快**两个数量级**（分钟级 → 秒级）；仅 CI 一项就实现 **25% CPU 容量收益**；客户端与缓存都不再需要仓库维护。

### 3.3 Claude 造 Scion：一个值得单独记住的数字

Scion 与 Claude Mythos Preview、Claude Tag 内部可用几乎同时——官方说这两个发布**同时放大了对 Scion 的需求、并实质加速了它的建造**。最 striking 的例子：年初手写的 git→Scion ingestion 管线原型，团队本来觉得不错；拿到 Mythos Preview 内部快照后让 Claude **不带任何附加指令**整体重写——产出省 **20 倍内存、快 4 倍**，同时保住了 ingestion 顺序与数据结构的全部隐式不变量。团队规模与速度：**7 个人**，五个月建成 Scion + Antique（代码评审工具）+ 半打相关系统并完成全量迁移，期间日合并量还涨了 10 倍。

> **来源**：同 §1（§How Scion works / §What we learned 忠实转述）。

> **自查一问**："derived data 递归定义 + 按类型急算/懒算"这个设计，解决的问题本质是什么？（把"回答问题的成本"从写入路径挪走——写入永远便宜，查询成本按需支付。这个取舍思路在代价敏感的系统里到处可用。）

## 4. 五条教训：agent 规模软件的建造方式

官方从这次建造中提炼的教训，每条对"你接下来两年的工作方式"都有直接含义：

1. **小团队快速大迁移会成为常态**。7 人 × 5 个月 = 自研版本控制系统 + 评审系统 + 全量迁移，放在过去是"数年、数十工程师"的工程。写码不再是瓶颈后，**重写整个服务的成本降到了零头**（16 篇已收的教训，这里是它的最强例证）；
2. **工程师的价值不变，但工作在变**。所有参与工程师如今都承认 Claude 写码比他们强，但他们供给的是**系统间组件的高层理解与设计级取舍**。官方的两句原话必须抄："Very often, we found that the role of the engineers was to tell Claude 'no.'"（工程师的角色常常是对 Claude 说 no。）——agent 有时会为满足一个本不该存在的模式而违反核心系统约束（例：多个系统为查"变更何时合入 main"去**线性读 commit log**，而不是问评审工具的 API）；对抗式评审"极其有效但也短视"，会把系统往过度防御、过度工程的方向推（例：一个评审让 Claude 对信任另一个内部服务过度防御，堆出一堆多余校验）。**人的评审对象也变了**：现在仍逐个审变更请求，但审的是 **intent**，不再逐行读代码；
3. **优化与质量水位实质抬升**。靠 Claude 的产出速度，Scion 成为他们"测试与防御最完备的代码库"——每个非平凡交互都有 hermetic 仿真、fuzzing、精细限流；Claude 还"顺手"发现了 ancestry 查询漏掉一个索引的算法级优化——"would have taken an expert days or weeks of analysis and tuning… and then did it all again the next day"（专家几天的活，然后第二天又来了一次）；
4. **monorepo 安全新形态**：仓库级 rich access control + **目录级权限**（保护最敏感代码又不放弃 monorepo）+ 评审工具表达**语义审批约束**（区分"纯注释变更"与"敏感逻辑变更"，让人审聚焦高后果变更）；
5. **运维新境界：superfans**。团队为每个组件配一个专属 Claude（scion-daemon superfan、scion-cache superfan、Antique merge queue superfan……），给它 telemetry 与日志、Slack 频道驻扎、任务书写明"对一个组件的健康**痴迷专注**"——官方描述它们"像一个闲得没事、只会刷图表找异常的资深工程师"。传统 alert 照旧有，但 superfan 能发现 alert 觉察不到的**微妙新问题**——"make these alerts seem one-dimensional by comparison"。这是"给 Claude 装眼睛"（CI 文章 §6 的 instrumentation 原则）在运维域的完整形态；
6. **重思先验：merge queue 失效了**。这是全篇最发人深省的一条：人类时代的 merge queue（全局仓库锁、测试过了才合并）在 agent 规模失去意义——**测试还在跑的时候，成百上千个变更已经合并了**，全局锁复刻不出来。Anthropic 的对策是**投资合并后（post-merge）与部署前（pre-deploy）自动化测试**：并发变更可以冲突，但"Claude 修冲突比人类识别冲突还快"。

> **来源**：同 §1（§What we learned building Scion 五小节忠实转述；教训 6 含 merge queue 段）。

> **自查一问**：教训 2 里"审 intent 不审逐行"——你现在审 agent 产出的方式离这个形态差几步？你有没有一个能对 Claude 说 no 的**系统约束清单**（哪些模式永不允许），还是每次都靠临时判断？

## 5. CI 侧：TIA 服务的三次补丁与重设计（技术细节版）

16 篇已收过这篇的教训视角（三次补丁存活期 70 天/29 天/不到一天、"always plan for the exponential"）。本节收**架构与落地视角**——你的仓库哪天 CI 吃紧了，抄的是这一节。

### 5.1 TIA 是什么、为什么 agent 时代必须有

测试影响分析（test impact analysis）：按"历史表现 + 包关联"决定每个变更跑哪些测试的**确定性**服务。两个组件保持同步：**listener**（记录每次 CI 跑的测试结果）+ **selector**（读历史决定每个 PR 跑哪些测试）。为什么 agent 时代更需要它，官方给了两条：

- 每个 PR 全量跑所有测试的模式终将不可扩展——CI gate 越来越长、越来越贵、越来越**不可信**；
- **人类擅长判断"哪些测试失败与我无关"，agent 需要更多上下文与指引**——给它一份精确的有效测试集，它的自验证与迭代效率高得多（这句在 16 篇出现过，这里是它支撑架构决策的完整语境）。

### 5.2 单写者瓶颈与三次补丁的架构真相

v0 为什么是单进程？因为"每个测试的历史记录需要一个**单一写者**来保证顺序"——这个正确性约束**锁死了水平分片**。负载上来后 listener lag 开始累积，而 **AI 原生 SDLC 里小 lag 有大后果**：20 分钟 lag = 数万条测试更新没应用到 selector。后果链三条（官方原文枚举）：坏变更合入 → 一个测试对所有人变红 → 多起无谓排查；依赖开始 flaky → flaky 红阻塞所有人合并；测试修复/新增没被记录 → 回归风险。值得注意的诚实澄清（Patch 3 阶段）：lag 只意味着 **selector 用陈旧数据决定跑什么**——不是"CI 没跑"也不是"未测代码上了生产"，实际后果多是"跑了一堆已知 flaky/全面失败的测试"。

三次补丁的架构内容：**Patch 1** = 双核（买机器）；**Patch 2** = 分片，突破口是重述约束——"listener 需要的不是全局单写者，而是**每包单写者**"（每个包的测试结果只需在包内有序），Claude 生成按包分片、每片独立 worker 的代码；**Patch 3** = 每日重启（内存午后到限；只找到 4 个 bug、换 allocator 无效——优化 GC 不是解、不敢对高负载 singleton 做 memory profiling）。有一个细节单独拎出来，因为它是**长会话监控的真实用例**：作者在 Patch 2 期间开了一个**长会话 Claude Tag 专门盯这个服务**——listener lag 超过 50,000 jobs 就 ping 他、接着上次的对话继续商量对策，**持续数月**，"不用反复向它提醒过去的努力与上下文"；Claude 屡次主张彻底重做，团队通常折中于再打一个补丁。（"长会话专盯一个服务"＝ 06 篇长任务协议 + 本篇 superfan 思想的最小个人版。）

### 5.3 重设计：状态出进程

最终重设计只有一招：**给服务一个数据库（精确说是内存数据存储）**，把 singleton 里那坨内存处理卸载掉。新架构：任何 listener worker 可处理任何结果 → append 到存储里的 **journal** → 不持任何内存（**无状态 → 水平可扩展**）；一个小型独立 consumer 进程每隔几秒把 journal 滚动聚合为 per-test 历史；selector 查询这份历史。效果：切流调优后积压从"每日堆积、逐周增长"变**平坦**；**单个工程师三周完成**（一年前约一个季度）；此后服务保持稳定。

listener/selector 重设计前后的数据流对照，先看 v0（单进程单写者）：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    J0["全部 CI 结果"] --> L0["listener 单例<br/>单写者保序·内存持态"] --> H0["per-test 历史"]
    L0 -.->|"单写者约束<br/>锁死水平分片"| X["扩展性天花板"]
```

这张图要得出的结论：v0 的全部问题藏在一个正确性约束里——"每个测试的历史需要一个单一写者来保证顺序"，为了保序把状态和顺序职责都塞进了进程内存，于是**正确性买断了扩展性**。

再看重设计后（无状态 worker + journal）：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    J1["任意 CI 结果"] --> W["任意 listener worker<br/>处理即 append·不持内存"]
    W --> JR["journal（内存存储）"]
    JR -->|"每几秒滚动聚合"| CO["小型 consumer"]
    CO --> H1["per-test 历史<br/>selector 快速查询"]
```

两张图对照要得出的结论：重设计的全部智慧在**把"保序"从进程内存挪到 append-only journal + 按需聚合**——写入方无状态化后水平扩展成为默认，正确性由 journal 的顺序性兜底。

### 5.4 四条 would-do-differently（你现在就能抄）

作者给"回到 2025 年 10 月的自己"的四条建议，也是给所有读者的落地清单：

1. **计入 AI 指数**：假设你的架构**两个季度内会到 25 倍负载**。"过度工程"这个概念正在淡去，或者说门槛大幅上移——预算允许时，**v0 就按感知规模的 10-20 倍设计**。另一个形态观察：Claude 偏好更小更粒度的 PR → 单日 CI job 更多；agent 夜间周末也干活 → 活动**地板抬高但仍突发**（人还在驱动审批）；
2. **把服务装备成 Claude 的眼睛与耳朵**：instrumentation 做足，Claude 才能比人工更快地 hill-climb 增量修复。**最具体的一条：保证进入的 CI job 数 = 出去的 job 数**（进出对账，lag 立刻可见）；
3. **状态从一开始就别放进进程**：可水平扩展的前提是无状态，而 agent 时代的负载增长快到"先单例后改造"来不及；
4. **关键服务不做单实例**——除非你能测量它、并对变更做金丝雀。"CI 演进快到不允许其他做法。"

> **来源**：同 §1 CI 文章（§The test impact analysis architecture / §The bumpy road / §The redesign / §What I would do differently 忠实转述；16 篇已收部分本篇只作锚点引用）。

> **自查一问**：你的 CI 现在是"每个变更跑全部测试"吗？如果明天的 PR 量变成 10 倍，先疼的是 gate 时长、费用还是 flaky 信任度？（三者的对策顺序是 §5.4 的 2→3→4。）

## 6. 落地裁剪：不同体量仓库的对照动作（扩展样例，本教程设计）

Scion 与 TIA 重设计都是超大规模产物，官方也明说"Scion 绝不是 git 的通用替代"。按仓库体量给对照动作表——**学推理，不学系统**：

| 你的仓库体量 | 现在该做的 | 不该做的 |
|-------------|-----------|---------|
| 个人/小仓（本仓量级） | ① 让 Claude 偏好的**小 PR 习惯**落地（每次迭代一提交，14 篇已裁剪过）；② CI/校验命令**写在子目录级**（14 篇第③招）；③ 关键校验（结构自检/mermaid 审计）已有确定性脚本——这就是你的"listener 进出对账" | 焦虑性上重型 CI 基建；为"未来 25 倍负载"提前拆服务 |
| 中型团队 | ① 测试按包/模块选择性跑（TIA 思想的朴素版：子目录测试命令 + 按变更路径过滤）；② 关键服务去单例、状态出进程（§5.4 第 3/4 条是纯架构决策，不依赖规模）；③ 给 CI 装**进出对账**仪表 | 每测试×每 PR 的全量 gate；没有 instrumentation 就让 agent 自主修 CI |
| 大型/agent 高吞吐 | ① 认真评估"合并后+部署前测试"替代 merge queue（§4 教训 6）；② 评审转向 **intent 审查 + 语义审批约束**（§4 教训 2/4）；③ 关注 git 平台侧的服务端扩展进展（官方明确表态愿与 GitHub/GitLab/OSS 社区合作把 Scion 的经验带回 git 生态——服务端架构可以不同于客户端协议） | 自建版本控制系统（官方自己都劝退）；数百 mirror 的老路 |

提炼一条总判断：这三篇文章（Scion/CI/14 篇大库配置）合起来给的信号是——**agent 时代的基建演进方向 = 确定性部分下沉给系统（缓存、journal、对账、选择性测试），判断性部分上浮给 agent（intent 评审、冲突修复、异常察觉），人在两端之间做取舍与说 no**。

> **扩展样例性质声明**：本节裁剪基于本仓 2026-10-31 实盘 + §5.4 官方原则，属应用示范。

## 适用场景与不适用场景

**适用**：你的团队 PR 量/CI 时长出现持续上爬（先跑 §1 自查定位卡在哪环）；要为"agent 高吞吐"做基建规划（§5.4 四条是起点清单）；想理解"为什么大厂在重写版本控制系统"的推理（§2 六原则是完整的决策记录）；评估自家 CI 是否该上测试选择（§5.1-5.2）。**不适用**：把 Scion 当成可引入的系统（官方明说不外发、不适合通用替代 git）；小团队照搬 25 倍负载设计（§6 的按体量裁剪优先）；把"agent 修冲突比人快"当成可以放弃合并前测试的理由（Anthropic 用的是 post-merge + pre-deploy **双保险**自动化测试，不是不测）。

## 总结

- 瓶颈已从"写码"转移到"为人类规模建的基建"（源码控制/构建/CI），且移除瓶颈会立即引来更多产出——**压力链沿交付流水线向后传导**；
- Scion 六原则全部源于一个观察：客户端从"离线的人"变成"永远在线的 agent/作业"——**设计假设要跟着工作负载换**；changeset + 递归 derived data + 三层 >99% 命中缓存 = 基建足迹小 200 倍、checkout 快两个数量级；
- 建造方式本身是信号：7 人 5 个月完成过去数年的工程；工程师的角色常是**对 Claude 说 no**（审 intent 不审逐行）；superfans = 每组件一个痴迷的常驻 Claude 盯盘；
- merge queue 在 agent 规模失效（测试在跑时变更已合并），对策是 **post-merge + pre-deploy 自动化测试**——"Claude 修冲突比人识别冲突还快"；
- CI 侧的落地清单四条：**计入 AI 指数（v0 按 10-20 倍设计）/ 装备成 Claude 的眼睛（进出对账）/ 状态别进进程 / 关键服务去单例**；TIA 重设计的架构智慧 = 保序从进程内存挪到 append-only journal；
- 学习姿态：**学推理，不学系统**——Scion 不可引入，但"设计假设跟工作负载换"的推理、以及"确定性下沉、判断性上浮"的演进方向完全可迁移。

### 合上书自测

1. 压力传导链是哪五环？你的仓库现在卡在哪环、下一环的疼点会是什么？
2. 六原则里"抑制 refs"的推理是什么？这和"全局一致状态是扩展隐患"如何呼应？
3. derived data 的"递归定义 + 急算/懒算 + 客户端不可见"三妙处分别买到了什么？
4. "工程师的角色是对 Claude 说 no"——文中两个 agent 违反系统约束的例子是什么？你的仓库有没有成文的"永不允许模式"清单？
5. merge queue 为什么在 agent 规模失效？Anthropic 的替代方案是"不测"吗？
6. TIA 的 v0 为什么无法水平分片？重设计是怎么解开这个约束的？
7. 四条 would-do-differently 里，哪条不依赖规模、今天就能做？

下一步：24 篇回到使用侧收官——多 agent 的口径演进（2026-10 官方开始劝你"把子代理折叠回主循环"）、人-agent 团队的组织方法，与全年的趋势地图。
