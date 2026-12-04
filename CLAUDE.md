# CLAUDE.md — Java Agent 架构师文档体系

> **⚠️ 给模型的第一指令——先路由再读细则,别把全文当平权规则逐条背**。要办下面某类事时,只读右侧指到的**必读**块;拿不准(或首次进入)先读「项目概述 + §质量标准」再定。全文件的「API真实性铁律/技术栈表/各铁律」等仍按任务需要检索命中,不用每次扫全。
>
> | 本次要做的 | 必读(先按次序) | 需要时再检索 |
> |---|---|---|
> | **新增文档/新内容落位**（新篇/新夹/新知识点补充——先于一切写作动作） | §目录结构与命名规范「★新增内容归置判据」（先归入既有 → 确属新内容才新建 → 新建必守学习序） | 落位定后再按内容类型走下方对应行 |
> | 给教程补充「**企业级应用场景**」（某夹场景批量补充/单篇场景加节） | §质量标准「★企业级场景补充与 testNN 基础 demo 律」（归置/形态/demo 形态/隔离纪律全在此条） | §目录结构与命名规范「★新增内容归置判据」（节号顺移与引用同步） |
> | 写/改 docs 任何篇的**行文/叙述层**（生动化改版） | 仓库根 `WRITING-STYLE.md`（§1 篇型结构模板 + 快读六律叠加声明 + §2 条文 S01-S30 + §3 操作序列 + §4 自检 25 项） | §质量标准「★生动教学型行文规范」+「★长文本结构化呈现律」 |
> | 写/改 `docs/项目/` 某篇(32 项目整改) | §企业级项目演进规范(归档口径) → 铁律八「★三态判据」→ 铁律五/六/六之二/七/九 → §编写顺序vs学习顺序 | §技术栈表 / §API真实性铁律(只用到的类先 javap) |
> | 给项目篇配/改**全景三图**（接口时序图 + 数据流转因果图 + 单次请求全流程数据图） | §质量标准「★全景三图规范」（节点粒度/降宽手段/三条技术铁律/图③ 规格） | 样板见项目 05 的 `01-最小Demo搭建.md §1.4` |
> | 写/改 `docs/教程`（教材·下钻专篇·实践课内容层） | §质量标准「★教材元素律」（六层元素清单+挂接判据）→ **实践课篇另加 §质量标准「★实践课·可见输出铁律」（JUnit testNN 形态 + 每步可见输出）** | §API真实性铁律(规格表每个参数先 javap) |
> | 写/改 `docs/教程/24-开源代码深度分析` | §开源代码深度分析规范 | 同上 |
> | 只查 API 真值(签名/配置键/类) | §API真实性铁律「铁律 0」+ §技术栈表 | — 一律先本地 javap/jar 实证,禁止凭记忆 |
> | 通用工程回合排错 | §工作流偏好「运行时排错方法论 + 先实证后结论」 | — |
> | 其它/不确定 | §项目概述 → §质量标准 | 逐块判断 |

## 项目概述

**用户目标：成为一名非常厉害的 Java Agent 架构师。文档体系的一切内容都为这个目标服务。**

本项目目标是产出一套**企业级 Java Agent 架构师技术文档**，基于 Spring Boot 4.1 + Spring AI 2.1 + WebFlux + Java 21 技术栈。文档读者画像 = **初学者起步的 Java 开发者**（2026-10-15 用户裁定，见质量标准「读者画像裁定」），从基础概念逐步推进到生产级架构。**核心技术聚焦 Spring AI 2.1（2026-12-01 用户裁定自 2.0.0 统一升 2.1.0）**。

**"架构师级"的定义**：不只是会用 API——能从零设计生产级 Agent 架构（管控分离/微服务拆分/多租户/高可用）；每种选型能说出为什么、不适用场景与替代方案；全链路可观测设计；成本/安全合规/灰度的架构决策；懂 LLM 底层原理但不偏离 Java 工程实践主线。

**当前阶段：项目 05 已按「用户自定义机器人平台」场景整体重写收官（2026-10-05，14 篇；2026-10-08 双改造后 ADR 总账 22 条；不做用户管理与多租户，匿名开放管理——完整裁定见 PLAN.md「项目05大改造」卡片）**。`docs/项目/` 其余 30 个项目（00-04、07-31）仍待归档口径返工（归档口径样板 = git 历史旧版 05，场景重写参照 = 新版 05；32-38 为新立项按现行规范直写不在返工之列），进度与续做入口见 PLAN.md。**2026-10-14 板块合并：附录 27 夹 176 篇整体并入教程（26 夹重排，物理序=学习序），docs 顶层现为 教程/项目/前沿 三板块**。教程 28 个分类夹、前沿 17 篇均已成体系并过「教材元素律」整改。**2026-10-14 新增教程 26 夹「AgentScopeJava框架」（26 篇：基础 15 + 企业级工业级进阶 5 + 源码深读 6）**：阿里停更 Spring AI Alibaba 转向 AgentScope 后，用户立项的框架全面学习教程（实证基线 = 本地仓库 agentscope-core/harness 等扩展 2.0.3 jar javap + sources jar 2026-10-15 补拉，PLAN.md 有专属卡；源码深读 20-25 篇 = ReActAgent 主循环/工具管线/中间件与钩子/状态管线/记忆压缩/架构模式手册，含 reset_equipped_tools 实名等实证修订）。**2026-10-14 新增教程 27 夹「LangChain4j框架」（21 篇：基础 16 + 企业级进阶 5——16 管控分离与模型网关 / 17 多租户与配额 / 18 安全纵深 / 19 可观测高可用 / 20 灰度评估飞轮，2026-10-15 当日续收官）**：Java 生态供应商中立最大 LLM/Agent 框架的全面学习教程（实证基线 = 本地仓库 langchain4j 稳定线 1.22.0 / beta 线 1.22.0-beta32 jar javap + 官方 129 篇文档 + sources jar，PLAN.md 有专属卡）。**2026-10-17 新增教程 28 夹「HttpExchange声明式客户端」（7 篇：00 全景/01 手工装配/02 注解参数/03 返回类型与适配器/04 错误处理/05 Boot 分组自动装配/06 企业级实战收官）**：Spring 官方声明式 HTTP 客户端从零到企业级的系统教程（实证基线 = 本地 spring-web/webflux 7.0.8 + Boot 4.1.0 jar javap + sources + /tmp 端到端实测，PLAN.md 有专属卡含实证 ground truth 14 条——含 4.1.0 按组超时被全局 connector 覆盖的实测陷阱与对策），与「跨包 HTTP 通信范式」条文配套。**2026-10-18 教程全夹审计整理收官**：28 夹 335 篇内容级审计（重复/顺序/交叉引用）——15 夹 11/12 顺序交换（性能优化正本在前、批量推理展开篇在后）、02 夹重排（Record/Sealed 语法在前、虚拟线程并发在后，对齐初学者画像）、20 夹重排（vLLM 集成→调优容量→GPU/K8s 主题聚类）、26/27 夹「架构师收官」更名「基础篇收官」（实为基础批次收官，后面还有进阶批次）、5 处跨夹重复瘦身（03/05 背压、12/01 注入案例、11/03 观测机制代码、11/04 工具属性表按 03 §4.4 javap 实证修正——旧表含实证不存在的键、11/08 路由实现）、6 处点状补强（03/00 选型跳读指引、07/05 参数表分界句、14/06 硬前置强化、26/14 检查单回指 19、01/00 补标准定位块、README 标注 05/09 推断口径）、全库（教程+README+前沿+项目）死链 455 处全量修复 + 引用序号/旧编号 260 处修正 + 旧篇名引用 38 处按语义映射修正 + H1 旧序号 135 篇 + 冗余链接路径 109 处；夹内顺序经逐夹审计全部合理（README 路线认可的有意编排均成立），全库教程文字引用与链接经脚本全量校验清零。**2026-10-31 教程 25 夹「Agent工程工具实战」官方知识库扩容（11 篇 → 19 篇）**：以本地 Claude 官方知识库（/Volumes/data/software/codex/常用会话/CLAUDE_KNOWLEDGE_BASE，1085 篇正文+226 篇 Best Practices）为源全面萃取 Claude Code 工具使用方法论——新建 11-18 八篇续章（11 指令七机制与harness组件全景 / 12 Skills完整构建指南 / 13 评估evals实操 / 14 大型代码库与长青项目实战 / 15 代码迁移与现代化实战 / 16 Anthropic内部工程实践案例集 / 17 行业落地案例集 / 18 Academy课程学习路径），01/02/09 篇各增官方增补节（§4.8/§6.8，含口径张力显式裁决），03-08/10 篇定位块加官方增补锚点，00 篇立续章说明与 19 篇知识地图；既有篇不重排（"新建只挂尾部"裁定），双口径分工 = 本机经验（00-10）vs 官方实践（11-18），冲突以本仓实测定律优先。**2026-10-31 同日第二批次「实操案例与实操方法论」（19 篇 → 21 篇）**：用户反馈"重点是使用案例与实操案例、实操方法论与经验，要分析补充而非只提炼"——新建 19 高频开发任务实操集（六任务包 = 官方 prompt 样板 + 扩展样例〔本教程设计，标注「扩展」〕 + 知识点展开 + 常见错误四件套）与 20 官方直播实操演示集（Applied AI 团队两场 webinar 180KB 逐字稿深读：四大心智模型/嵌套 CLAUDE.md 三句话/MCP ROI 三排除线一触发线/一心三用演示逐步复盘/btw 与 test author 等新武器），确立续章教程展开度标准（官方样例+扩展样例+知识点+常见错误）；11-18 篇的展开度回补登记 PLAN.md 批次三待办。**同日批次四「实操时序手册」（21 篇 → 22 篇）**：用户点名时序图形式——新建 21 高频场景实操时序手册，六场景（修bug/新功能/长任务续做/会话自救/skill+hook 闭环/提交前评审）各一张完整交互时序图为主体（参与者=你/Claude Code/子代理/hook，消息具体到 prompt），配可照抄操作序列与翻车点；批次三 11-15 篇扩展走查同步完成（curl-gen 连续教学线 + 真实仓库两轮审计）。**同日批次五「前沿方法论」（22 篇 → 25 篇）**：用户追加"前沿的方法论调研补充"——新建 22-24 前沿章（22 动态工作流与自写harness〔dynamic workflows 三原语/六模式库/quarantine 分诊/effort 四档法则/GAN 式 generator-evaluator 设计法/承重分析，含与 19 篇 effort 缓存键口径裁决〕、23 agent时代的源码控制与CI〔Scion 六原则与五条教训/merge queue 失效→post-merge 测试/TIA 架构与四条落地清单，与 16 篇教训视角分工〕、24 多agent口径演进与人agent团队〔2026-01 拆 vs 2026-10 合的口径裁决/验证子代理 early victory 四对策/迁移五步/人-agent 团队四课/Asana 三机制/趋势八条，含与 09 篇 §6.8 口径衔接〕）；轻量补节三处（webinar 口径：01 篇 CLAUDE.md ≤200 行删留判据 / 03 篇 MCP 三不该用场景 / 09 篇 subagent vs team 口诀）。**同日批次六「任务分解与人机分步协作」（25 篇 → 26 篇）**：用户点名"最难的就是人怎么分解任务、第一步先做什么第二步再做什么"——既有覆盖分析结论 = 执行轨道密集（五拍/五剧本/六任务包/六时序图/长程分解/人机分工表）但**分解前置层稀疏**（路由/分解方法总纲/排序原理/承载形态四点），新建 25-任务分解与人机分步协作（先路由两裁剪律〔"先当单 Agent 试不可靠才拆"+默认 sequential〕、分解四法〔TDD 切步·prompt 链·artifact 闸门链 intent→spec→plan·计划先行四问〕、排序三律〔依赖律/风险前置律/闸门收益律——把散落各篇"先X再Y"立成总纲〕、人机分步全景时序图〔人出现在步骤交界不出现在步骤执行〕、承载形态规模对应表）；五篇官方源文首次萃取（scaling-agentic-coding/prompt-engineering/ai-native-sdlc-playbook/coderabbit-orchestration/common-workflow-patterns），与 09 篇五模式立层位裁决（workflow 层 vs multi-agent 层）。**同日批次七「学习序重排」（26 篇内部重排，总数不变）**：用户指令"学习顺序很重要，重新调整这个文件夹中相应知识点的学习顺序"——诊断结论 = 全夹唯一学习序倒置是分解篇（批次六按"新建只挂尾部"权宜挂 25 位，但教学上是方法论章早期知识），重排 = **分解篇移至 04 位**（配置 01-03 之后、任务轨道 05+ 之前——认识工具→配好工具→想清楚怎么切任务→逐类任务照轨道走→装配收官），原 04-24 共 21 篇顺移 +1（现为 00-03 配置三层 / 04 分解 / 05-11 运行态与收官〔11=vibe〕/ 12-19 官方续章 / 20-22 实操三连 / 23-25 前沿章）；同步面 = 22 篇 git mv 改名 + 各篇 H1 编号 + 全量交叉引用（篇名全串含 H1 空格版 + "NN 篇/NN §"短编号单遍映射）+ 区间引用 8 处手工语义修正 + 尾导航链修正（03 下一步改指 04 分解等）+ 00 篇四处结构图表重写 + 04 分解篇定位块改"预告型引用"声明 + 11 篇定位块零件列表/19 篇完整地图段/21-22 篇收官文案 + README 目录树与篇目表 + 26 夹 15 篇跨夹引用；本记录中批次六的"25-任务分解"等编号为**重排前历史编号**，现行编号以 00 篇知识地图为准。**2026-10-31 新增项目 32-37「两框架项目系列」（用户指令"补充 AgentScopeJava 和 LangChain4j 的项目，个数多来几个，向架构师前进"——解除"32 项目已饱和"限制）**：AgentScope Java 2.0.3×3（32 电商运营多Agent平台=多智能体编排与管控分离 / 33 研发知识管家=状态持久化+记忆压缩+工作区 / 34 Agent治理与运行时中台=中间件五阶段+钩子+权限HITL）+ LangChain4j 1.22.0×3（35 合同智能审阅=声明式AiService+结构化输出+多模型交叉 / 36 跨境电商内容中台=多租户+ChatMemory持久化+RAG管线 / 37 企业模型网关=低层ChatModel手动装配+路由降级+出口计量），每项目 10 篇（00 地基 / 01-07 七个迭代 / 08 复盘 / 09 ADR）；本轮立项批次交付 00+01 共 12 篇（双自检+parse 全绿）。**两框架项目的技术基线口径**：AgentScope 线显式 `OpenAIChatModel.builder()` 装配 + 自定义配置键（官方 Spring starter 不在本地仓库，铁律 0 之下不可用）；LangChain4j 线 `langchain4j-bom:1.22.0` 双轨锁版（35/36 用 boot4 starter 属性装配、37 网关形态低层手动装配不用 starter）；模型三要素一律 DeepSeek 兼容端点 `${MODEL_API_KEY}`。续做进度与入口见 PLAN.md「两框架新项目立项批次」卡。**2026-10-31 同日追加项目 38「客服SaaS托管平台」+ 两框架切换路线（用户职业裁定：学习效果与未来发展优先——跨框架"同题重做"是架构认知校准与选型话语权的关键动作，只深耕单一框架分不清"懂架构"与"懂框架"；学习序 = 主线深潜→同题重做→选型期）**：38 = AgentScope 第 4 站（多租户隔离+配额熔断+租户级灰度，ADR 3801 起，00+01 篇已立项双自检全绿），同题对照 Spring AI 线 07 的多租户主题；**切换闸门 = Spring AI 主线 05→06→07 手写代码收官 + 闭卷自测五问通过**（新场景白板画：①服务拆分图 ②租户隔离维度 ③灰度切流方案 ④HITL 审批缝位置 ⑤每个决策的替代方案——答不上那条即架构层的洞，回补后再切，禁止用换框架逃避），不通过不切换；切换后学习序 = 38（AgentScope 同题站）→ 32（AgentScope 编排站）→ 36（LangChain4j 站）→ 33/34/37+Spring AI 08-13 选做（目标市场偏外企则两站对调）；每站产出三段式对照笔记（Spring AI 做法→新框架等价→差异说明了什么权衡）。完整路线见 PLAN.md「两框架切换路线卡」。**2026-11-10 教程企业级应用场景批次（03 夹先行）**：教程 03-WebFlux与响应式编程 9 篇各新增「企业级应用场景」节（速查总表约 109 行行业场景 + 34 个重点场景 × testNN 自包含基础 demo，工程号 test31-39，curl/控制台预期输出），双自检 0 发现；规则沉淀 = 质量标准「★企业级场景补充与 testNN 基础 demo 律」+ 头部路由表行。**同日第二夹 04-Reactor响应式实操 14 篇收官**（用户指令「开始04文件夹」）——JUnit 实践课夹的口径适配：场景 demo = 各篇 `TestNN` 类追加 `@Test` 方法（14 篇共用 test25 统一实验工程，**零新占 test 号段**；教材型夹才用 03 夹的逐篇独立工程口径），插入点统一为新最后一个编号节（零节号顺移），42 个 demo 的预期控制台输出全部 /tmp jshell + 仓库 classpath 实跑取证，顺带实证修复 12/13 篇伪上游 fixture 编译错误（HttpHandler 只声明 IOException）；完整口径见 PLAN.md 04 夹卡——后续实践课夹（06/08/09）照此口径。**同日第三夹 05-SpringAI核心机制 17 篇收官（2026-11-10 用户指令「继续整改05文件夹」）**——教材型夹照 03 夹口径：17 篇各新增「企业级应用场景」节（速查表 10-12 行业 + 3-4 重点场景 × 自包含 testNN demo，工程号 test40-56 逐篇分配并登记 PLAN.md 夹卡），demo 依赖真实 LLM 的预期输出**分两档口径**（确定性场景 → 原文 + /tmp 建工程实跑取证；LLM 调用场景 → 结构形态 + 「以实际返回为准」，禁止编造模型回复——05 夹立此口径，后续 LLM 强依赖夹照此），全部 demo /tmp 编译验证 + 确定性输出实跑取证；顺带实证沉淀：**spring-ai-rag 2.0.0 jar 补拉实证**（本地原无，dependency:get 后 12 篇场景 API 全量 javap+sources 复核）、08 篇两处既有口径修正（取消传播按 09 篇 §3.2 实证正本对齐「到 ChatModel 桥即止、LLM 继续生成计费到自然完成」+ SSE 报文字段冒号后无空格按 `ServerSentEvent.format()` sources 实证）、07 篇实测 2 条（工具 description 写「高危」诱导模型先确认不发起调用；自定义 ToolCallingManager Bean 触发 @ConditionalOnMissingBean 让位）、13 篇铁律 0 沉淀（EMBED 嵌入文本实为 docType+docId 模板、SimpleVectorStore `>=` 判据）、16 篇实证坑（中文 HTTP 请求头 ISO-8859-1 乱码致审核静默失效）；遗留候选（项目 02 夹预存死锚 2 处）登记 PLAN.md。**第四夹 06-RedisReactive技术 17 篇收官（2026-11-11 用户指令「开始 06 文件夹文档的整改，不要受到 src/test/java 中代码的影响」+ 多轮裁定「只改文档/源码分析锚定/场景越多越好/知识点只能多不能少/可补知识点」）**——JUnit 实践课夹照 04 夹口径但三处 06 夹特化：① demo 追加位置与方法号一律以**文档内** TestNN 类为准、不看盘上 src/test/java 用户实码；② 场景量放开「越多越好」= 每篇 5-8 个重点场景 + 14-15 行业速查表（全批 115 场景）；③ 场景需要的支撑知识点直接补入（铁律 0 实证 + 首现一行规格）。确定性输出全部 /tmp 单文件 Java/jshell + 本地 Redis 实跑取证；插入点逐篇按外部引用面裁决（多篇因收尾节被外部引用改插尾部新节——00§7/01§12/03§12/08§15/09§13/10§9/11§12/12§12/14§6/15§7/16§7，其余插回归验证前，被引用节零重编号破坏）。**实证沉淀总账**：4.1.0 API 边界五条（getExpire→Mono<Duration>/setPassword 仅 RedisPassword/delete 无 Collection 重载/getConfig(String)→Mono<Properties> 且单 pattern/scriptLoad 仅 ByteBuffer）+ reactor-core 3.8.6 Flux 无 block() + 既有编译缺陷顺带修复 7 处（03 Metric.KILOMETERS、09 Range 泛型、10 import 包路径+sweep() 链、13 getConfig 签名、15 poolConfig 泛型+scriptLoad、08 §12.1 泛型）+ 实测新知十余条（SET 带 TTL 附带发 expire 事件/ZADD XX+CH 协议事实/SLOWLOG 无响应式 API/池耗尽真身 NoSuchElementException 等）+ 引用错位修正 4 处（16 篇 §8→§9 三处、15 篇主题一表述一处）。批次中断一次（15 篇首代理 watchdog 卡死零落盘 → 重发完成）；用户中途自提交 5dfe8e6 已带上 00/02/03/04 篇。下一夹待用户点名（实践课夹 08/09 照 04 夹口径，教材型夹照 03 夹口径）。**第五夹 07-Kafka事件骨干 10 篇收官（2026-11-12 用户指令「开始整改07子文件夹」，跨日 2026-11-13 完结）**——教材型夹照 03 夹口径 + Kafka 五特化（完整口径见 PLAN.md 07 夹卡）：① 验证三出口（curl REST / 控制台 / `docker exec kafka` CLI——broker = Docker 容器 `kafka`，cp-kafka:7.7.1，KRaft 单节点 localhost:9092）；② 预期输出两档（结构性确定写原文，offset/partition/时序给样本值+「以实测为准」）；③ 环境不具备组件（Connect/Debezium/SASL/KRaft 多节点）降级「CLI 管理出口+形态标注」或概念演示；④ 版本基线 = kafka-clients 4.2.1 / spring-kafka 4.1.0 / spring-boot-kafka 4.1.0 / reactor-kafka 1.3.23（groupId io.projectreactor.kafka）+ kafka-streams/connect-api 4.2.1 全入库带 sources；⑤ 实证旗标纪律延续。每篇 5-8 重点场景（全批 72 个）+ 13-15 行业速查表，全部 /tmp Boot 真工程 + CLI 实跑取证。**实证沉淀总账**：Boot 4 自动装配拆模块（spring-boot-kafka 必须单列，只引 spring-kafka 无 KafkaTemplate bean）/ Boot 4.1 JSON 栈 = Jackson 3（tools.jackson.databind，import Jackson 2 编译不过）/ min.insync.replicas 3.7+ 封顶语义（effectiveMinIsr=min(配置值,副本数)，RF=1 配 minisr=2 acks=all 静默失效）/ @BackOff 宿主迁回 spring-kafka 4.x（spring-retry 已移出依赖树）/ TimeWindows.ofSize() 4.2.1 已删（顺手修 06 篇 §5 既有编译错误）/ offsetsForTimes 复数形 / CLI reset-offsets 对 active 组拒绝且退出码 0 / fencing 在首次 broker 裁决 send 兑现 / 预热纪律（describeTopics≠数据面 leader 就绪）/ retry 主题命名实测单档 -retry-retry 无数字。顺带修正：00 篇 4 处预存错锚（04 篇 §3→§2 ×2、§5→§4；07 篇 §5→§3）+ 09 篇「BOM 已管理 reactor-kafka」表述 + 多篇既有版本基线 4.1.x→4.2.1。四检全绿：结构 0 / mermaid 48 块 0 阻断 / 夹内节号引用全过 / 全库外部引用 20 处锚全过。**第六夹 25-Agent工程工具实战 17 篇收官（2026-11-13 用户指令「开始整理25号文件夹」；26 篇按篇型裁剪 17 做 9 跳——案例集/场景手册/导览/前沿章等 9 篇正文已是场景形态或无本篇机制可锚）**：Claude Code 方法论夹的口径特化（PLAN.md 25 夹卡有全量裁定）——demo = **Claude Code 工件**（CLAUDE.md 规则节/settings.json 分层/hook 配置+脚本/SKILL.md/剧本 prompt/CLI 序列，**零占用 test 号段**），两档口径 = 结构性确定写原文 + 模型行为形态描述「以实际运行为准」，实跑 = 工件 /tmp 副本验证（hook 脚本喂样例 stdin JSON 实跑三路〔命中/不命中/异常〕真实 stdout+exit code、JSON/frontmatter 解析、bash -n、git scratch 仓真跑、jq/yaml 消费逻辑 fixture 实跑）+ **claude 运行时出口一律形态描述档**（本机 CLI npm 安装损坏实证：2026-11-11 更新后 postinstall 失败 native binary 缺失）；92 个重点场景 + 每篇 15 行组织形态速查表（按组织形态/研发职能分组，非业务行业分组）；**hook 脚本实跑范式成立**为夹级沉淀（03 篇六脚本/12 篇 force-push 7 路/10 篇质量门三态/14 篇回归闸三退出路径，12 篇实跑还抓出 sys 未导入真 bug 修复重验）；顺带修正既有死锚 19 处 + 重排前旧编号残留 8 处（全部逐条读目标篇验证语义后改，非盲信映射）+ check-md-structure.py 修 `\|` 转义竖线计列缺陷（05 篇 §3 表格 3 处系脚本误报非文档缺陷）；四检全绿：结构 0 / mermaid 63 块 0 阻断 / 夹内引用死锚 0 / 全库外部引用 0；批次教训沉淀 PLAN.md 夹卡（429 限流并发上限 4-6 / 派发结果以 task-id+报告内容为准 / 死代理 SendMessage 唤醒零损失恢复）。**2026-11-14/15 企业级应用场景批次续两夹连收（03-07-25 之后）：11 夹「企业级架构主干」22 篇（test109-130，2026-11-14 收官已提交）+ 12 夹「Agent安全深度」9 篇（test131-139，2026-11-15 用户指令「整改 12-Agent安全深度 这个文件夹，注意只能使用一个 master agent 和一个 sub agent，一个文档整改完成之后再启动下一个文档的顺序方式整改」，2026-11-16 收官）**：12 夹批次确立**串行执行模式**（主会话同一时刻仅 1 个 sub agent、一篇核验收官再派下一篇，取代 5 并发流水线）；夹级四检全绿（结构自检 9 篇 0 发现 / mermaid 74 块 0 阻断 / 全库对 12 夹 66 处数值锚脚本核验零越界 / 8081 零配置残留）；安全夹特化口径沉淀 = 攻击「得手效果」是 LLM 行为写形态档、检测/防御/脱敏/加密/统计逻辑确定性实跑写原文、本机无 IdP 用进程内模拟授权服务器（06 篇 PKCE 实跑复现 RFC 7636 附录 B 标准测试向量）、攻击载荷只写脱敏中性化形态（08 篇红队）；实证新知 = Advisor 链尾 getOrder() 写 Ordered.LOWEST_PRECEDENCE 与终结者同序整链静默不执行（用 LOWEST_PRECEDENCE-1，00 篇发现 01/03/05 复用）、ToolDefinition.Builder.metadata 整表替换（引用接管）非合并、Map.copyOf 丢迭代序两度复踩；跨篇锚顺移修正 2 处（00→07 篇 §8→§9、01→08 篇 §8→§9）+ 预存死链修正 2 处（15 夹 08 篇「05-用户身份联邦」篇名错→06 篇）；06 篇 429 中断一次，续做代理核验+补变更史收官零重写（验证双落盘后中断可无损续做）。PLAN.md 有专属卡。**13 夹「架构师进阶」20 篇收官（2026-11-16 用户指令「整改15号文件夹」→ 2026-11-18 续做收尾）**：教材型夹照 03/05 口径，每篇 13-15 行行业速查表 + 5-6 场景 × testNN 自包含工程（test140-159）+ 结构自检 + mermaid parse + 代码/输出与 /tmp 工程逐字节对账 + 篇尾补建变更史；前一会话做到 09 篇（另一工具配额耗尽中断），2026-11-18 新会话续做 10-19 共 10 篇收官并补做 13/14 两篇（test150-159 共 10 个工程，13=test153、14=test154 篇在续做核验时发现 PLAN 卡要求 20 篇全做而补做，至此 00-19 全部 ✅；两条新沉淀：**「先检索后过滤」的对照路径若边取边过滤，与下推版结果无差异——必须先把 Top-K 名额占满再过滤，才能演示召回池被别租户挤占**；**死循环窗口层必须判「动作对」（前一步动作 + 当前动作合计）而非单个动作，A/B 交替各 3 次都不过线**）：自我反思评估/性能优化/批量推理/数据飞轮/响应式错误/治理合规/多模型供应/反模式）。**本轮跨篇实证沉淀（后续夹可复用）**：① JIT 会消除「同一无副作用 getter 的重复调用」——校验逻辑（如哈希链比对）必须先把值取到局部变量再比较，禁止依赖同一表达式多次求值一致；② `Map.of` 键序未定义、跨冷启动漂移（三度复踩）——输出 Map 一律 `LinkedHashMap`；③ 正则字符类「\u4e00-\u9fa5」后接定长字面量在本机 JDK 21.0.11 匹配失败，脱敏规则先 /tmp 最小验证；④ WebFlux 事件循环上 `block()`/`toStream()` 直接被拒（IllegalStateException），链原样返回 Mono、同步计算走 `Mono.fromCallable(...).subscribeOn(boundedElastic)`；⑤ `mvn spring-boot:run` 旧进程残留导致「改代码不生效」，重编前按 `pgrep -f test.testNN` 杀净；⑥ 逐字节对账时以文档代码回写磁盘再实跑，避免「文档/磁盘双向改」串味。完整记录见 **2026-11-18 夹级全量质量审计（编译级，本夹收尾动作）**：20 篇全部 java 代码块按 package 声明落盘 + 本地仓库全量 classpath（Boot 4.1 + Spring AI 2.0.0 全家族 42 jar + Reactor）整体 javac，每篇 0 错误；修 3 处预存缺陷（04 篇 ImageStore 未定义 → 组件内声明最小接口；07 篇跨包消费私有嵌套 RerankResult → 改 public + 块内自带最小接口；13 篇两个 public 顶层类型同块 → 拆两文件）。**口径沉淀：java 代码块的验收判据不止「与 /tmp 工程逐字节一致」——非 demo 章节的模式讲解块没有盘上工程兜底，必须整体 javac 才抓得出缺陷；逐块单文件 javac 只报「包不存在」，是假阴性。**PLAN.md 15 夹卡。**13 夹「Observation可观测」13 篇收官（2026-11-21 用户指令「开始整改 13号子文件夹」→ 2026-11-22 收官）**：教材型夹照 03/05/11/12/15 口径，每篇 15 行行业速查表 + 6 场景 × testNN 自包含工程（test160-172）+ 逐字节 diff 全 MATCH + 多次冷启动一致 + 三形态引用同步 + 篇尾补建变更史；夹级四检全绿（结构 0——11 篇 L174 预存项裁决为真缺陷修复清零 / mermaid 55 块 0 阻断 / 全库数值锚总扫 0 越界 / 批次 demo 零 8081）；5h 429 中断四次均「核盘分型→SendMessage 唤醒」零损失恢复。**实证沉淀总账**：裸 Registry 不挂 Handler 即 Noop 总线（isNoop 判据）；裸 Registry 声明 @Bean 使 Boot 观测自动装配整体退位；ToolCallingObservationConvention 不继承 GlobalObservationConvention（Boot 收不到，换装走 `ToolCallingManager.setObservationConvention`）；probability=0 是 noop span 仍在（消失的是上报面非号面）；@Tool record 参数按名 miss 成 null（工具方法收简单参数）；publishPercentileHistogram 分桶挂独立 `<timer>.histogram` meter；EmptyUsage 默认在场（无用量轮次照样注册恒 0 序列，`meters.counter()` 单发读数自造孤立序列）；DefaultToolCallingObservationConvention 三高基数键无条件发（合规审计别只盯九开关）；`dimensions()` 探针偷偷发一次嵌入调用；ChatModel.stream(Prompt) default 抛 UOE（流式桩必须覆写）；裸实现 Convention 不继承 Default → 观测名 null → 内置 Handler 建表 NPE；Handler 构造器注入 Registry 成循环依赖；Boot 4.1+brave 默认织 W3C traceparent；中文 curl 裸 UTF-8 被 reactor-netty 拒 400；micrometer-observation-test 1.17.0 jar 补拉升格实证。**顺带实证修正**：各篇预存口径 10+ 处（§6.3 currentSpan 采样行、§7.2 duration 观测名 404、§9.4 内置 Handler「高基数标签」表述、§11.2 getDimensions() 不存在、§11.6.6 isStreaming→isStream 等）+ 夹级预存错位锚 12 处（前沿/03 ×3、前沿/04、前沿/05、项目/01、项目/24 ×2、15 夹 18 篇、11 夹 12 篇——显示文字与 href/语义错位的合并重排遗留，逐处读语义改正本）+ README 13 夹计数「14 篇」→「13 篇」。PLAN.md 13 夹卡。**14 夹「TraceId全链路追踪」11 篇收官（2026-11-28 用户指令「给我整改 14 文件夹中的文档」→ 当日收官；**首次全程 multi agent 并行模式**——用户指令放开加速，5 并发滚动派发取代 12/13 夹串行：各篇文件互不相交 + 跨篇引用预研零受累使并行无文件冲突，并行防写冲突调整 = 新棒不自勾 PLAN.md、master 统一勾行，全程零 429 中断）**：教材型夹照 03/05/13 口径，每篇 15 行行业速查表 + 5-6 场景 × testNN 自包含工程（test173-183，全部 /tmp 实跑取证零 src/ 触碰）+ 篇尾补建变更史；**14 夹特化三口径**：①随机值口径（traceId/spanId 运行时随机 32/16 hex → 样本值+「以实测为准」，多次冷启动比对 = 结构字段逐字节 + ID hex 形态，不追 ID 值逐字）；②插入点特化（00-09 篇关卡式无「适用场景」节 → 场景节插「本关交付与下一关」前、10 篇照惯例插 §10.8 前——11 篇全部只顺移 1-3 节且零跨篇引用受累）；③架构篇降级口径（07 篇单工程三角色真回环 HTTP、08 篇进程内 SpanHandler 替身 + 内存宽表查询机器判定）。夹级四检全绿（结构 0 / mermaid 50 块 0 阻断 / parse 50/50 / 全库对 14 夹 § 锚 20 处终扫全有效零死锚）。**夹级实证新知总账（跨夹可复用）**：Tracer.nextSpan(Span) 参数是 Span 非 TraceContext；B3 单头注入四段含父 spanId；NoopTracer currentSpan() 返 NOOP span 非 null（traceId 空串）；**baggage 出门双形态 = W3C 单头 `baggage` + 字段名独立头（无 `baggage-<字段名>` 前缀形态——05 篇四处预存口径 master 裁决修正，`收到baggage = plant-b` 无实证预期值改 `(无)` + 指路 03 关）**；baggage 作用域 close 恢复旧值语义（try-with-resources「return 即关」下订阅期读点全读空，须 doFinally 收口）；WebFlux filter 里 createBaggageInScope 的 try-with-resources 形态值到不了业务层（filter 组装与订阅间异步缝隙，写入点须挪链路内执行点）；tag-fields 转印时机 = 写入瞬间对当时在场 span；500 的 error 标签只落 server span（client span isError=false，「无感失败」只有存储 error 标签能证明）；帧到达序 = 段闭合序（与业务序张力如实书写给前端翻译判读）；Mono.delay().thenReturn(表达式) 组装期求值恒 0 须 .map；port 0 下 ${local.server.port} Bean 构造期不可解析须注入 WebServerApplicationContext；YAML 列表形态 getProperty 读 null 须走 Binder.bind；@RequestParam 实测只绑查询串；Map.of 键序四度复踩（LinkedHashMap）；Hooks 下 boundedElastic 线程 span 随 Reactor Context 传播、关联段照常带号。**夹级预存错位锚 15 处修正**（项目 26/27/29/30 共 15 篇定位块「显示文字=14 夹篇名 §N、href 指 22 夹前沿/15 夹飞轮」——合并重排遗留，逐处语义裁决 href 对显示文字错，统一改「[教程 目标夹/篇名]」全篇级，git diff 终验 15 文件各 1 行）。PLAN.md 14 夹卡。**2026-11-30 教程 11 夹融合 06 夹 Redis 知识批次收官（用户指令「直接开始 11 文件夹学习，06 的知识和企业级场景实践融合到 11 的企业级场景实践中，知识点可适度重复但一个都不能少」+「如果没有的，你需要给我整改 11 子文件夹」）**：17 篇（00-13/15/18/19）「企业级应用场景」节末尾追加融合子节 **14885 行纯增 0 删**——每个 06 源篇一个「### Redis 融合底座（源：教程 06 夹 NN-篇名）」教学知识子节 + 「### 融合重点场景（Redis 落地）」testNN demo（test184-217，curl+redis-cli 双出口），06 夹 17 篇知识全量落位（映射表 = PLAN.md 卡 17 行验收表；14/16/17/20/21 五篇无自然落点不强加）；多 agent 滚动波次（5 并发 × 4 波），每篇带「06 每节 → 落点行」知识点对账表，master 逐篇独立验收（全夹终态：结构 0 发现 / mermaid 244 块 0 阻断 / 全批 javac 0 错误 + 文档与实盘逐字节对账；06 夹引用 0→196 处）；多仓 demo 真机实跑取证（kill Redis 降级帧/PEL 现场演练/容灾演练容器 RPO 双路径/6 万成员大 key 实验）。**批次实证裁决两处 06 夹既有缺陷**（① 11 篇 `ReactiveCrudRepository` 在 spring-data-redis 4.1.0 无 Redis 实现、声明即启动炸，`@Version` 实测为 insert/update 分岔开关非乐观锁——jar/源码三重核实；② 07 篇 L317 `collectMap(…,Long::sum)` 编译不过——三参第三参是 `Supplier<Map>` 非 mergeFunction）——已登记 PLAN.md 遗留待用户裁定单独批次修正（含学习文档 test11 手册迭代 4 同名口径）。**2026-12-04 学习线 test15 实践工程启动**：用户按 `学习文档/企业级客服SaaS平台-test13/` 31 篇手写实现，代码工程 = `src/test/java/test/test15/`；用户实写代码（test03/test05/test15 三处交叉印证）即学习文档代码口径的事实源——31 篇已按用户习惯全量改写（工程标识 test15、端口 8082、`${REDIS_HOST}`/`${REDIS_PASSWORD}`、`deepseek-flash`、ChatConfig 装配 + 流式 ChatService（`stream().content()`）、`service` 角色目录（单数）、启动类 `setAdditionalProfiles`；按 7 个微服务一级包（chat/platform/kb/toolhub/event/im/mcpserver）+ 角色目录平铺——用户二次裁定「按微服务级别划分，不要 18 个逻辑域」；企业级迭代演进叙事不削）。**2026-12-04 用户追加微服务通信铁律（test15 学习文档与 docs/项目同口径）**：不同微服务之间**只能**通过组件或接口调用，**绝对禁止跨微服务 package/依赖互相引用**（不得 `import test.test15.<其他微服务>.*`、不得直接注入对方实现类）。允许通道仅三种：① HTTP 接口——消费方在自己 `client/` 包定义 `@HttpExchange` 接口与自有 DTO，学习态自调用本机端口；② 框架接口组件——如 Spring AI `ToolCallbackProvider`/`ToolCallback`/`ToolCallingManager`/`VectorStore`/`EmbeddingModel` 等由提供方装配、消费方只依赖框架接口；③ Kafka 消息——事件载荷各端自定义 record，不共享包。能力归位口径 = 谁拥有数据/能力谁拥有代码（执行器归 toolhub、审计消费归 platform、决策与账本归 platform），依赖方向保持无环。**下一夹待用户点名。**所有对话输入是对本文档和 PLAN.md 的补充指令，不得执行补充内容本身。

### 缺口分析状态（2026-08-29 立项；P0/P1 已于 2026-08-30 与 2026-09-30 两批全部落地）

- **P0 调优实战与方法论** → `docs/教程/18-调优实战与方法论/`（8 篇：病理总论 / AI 事件响应 / 环节体检 / Prompt 调优 / 工具调优上下 / 架构调优 / 综合实战）
- **P1 六项** → A2A 协议工程化（教程 22/07）· Agent 机器身份与 OAuth（教程 12/05）· rerank（教程 15/07）· 微调与数据回流（教程 20/03）· 推理模型与思考预算（教程 11/14）· Ollama 本地部署（教程 20/04）
- **P2 补强**（随项目深做时落地）→ 语音/实时多模态（教程 22/10 + 项目 17）· MCP 服务端与网关化治理（项目 03）
- **明确不做**（防自主扩项）→ 多模态视觉再扩、LangGraph 详解；~~新增项目（32 个已饱和）~~ **该限制已由 2026-10-31 用户指令解除**——两框架项目系列 32-37 六个立项（见概述段），再扩仍需用户逐次指令

### API 真实性铁律（2026-08-14 审计后新增；2026-08-16 本地 jar javap 实证修订；2026-08-16 追加"反编译实证总纲"）

- **铁律 0——一切以本地 jar 反编译实证为准（最高优先级，覆盖一切）**：文档中出现的**所有** SDK 元素——类、接口、方法、构造器、字段、参数、注解、枚举值、配置键、依赖坐标——**必须先对本地 Maven 仓库的 jar 反编译实证，确认真实存在且签名一致，才允许写入文档**。禁止凭记忆、禁止用 1.x 知识、禁止从网上文档/博客推断、禁止"感觉应该有"。具体：
  - **唯一实证来源**：本地仓库 `/Volumes/data/software/maven/repository/org/springframework/ai/<artifact>/<pom声明版本>/`（Spring AI/Boot/Reactor/Micrometer/MCP SDK 等同理），**版本一律以 pom.xml 声明为准（Spring AI 2.1.0 / Boot 4.1.0；2026-12-01 用户裁定版本口径统一 2.1.0，本地仓库 2.1.0 jar 已在位）**
  - **实证工具**：`javap -classpath <jar路径> <全限定类名>` 看真实签名（含方法参数、返回类型、是否 default/abstract）；`javap -c` 可看字节码确认行为；`jar tf <jar> | grep <关键词>` 确认类所在 jar 与包路径；不确定的类先 `jar tf` 全仓搜索定位
  - **流程**：先实证 → 签名核对 → 才写入；**任何未实证/无法实证的元素禁止写入文档**，只能标注「概念代码」或「需引入依赖后 javap 实证」（如 BOM 声明但本机未下载的模块）
  - **版本锁定**：同名的 1.x/2.x 签名可能完全不同（如 `ChatClientRequest`、`ChatMemory.get`），一律以本地 pom 声明版本（Spring AI 2.1.0）jar 实测为准；`scripts/api-baseline-spring-ai-2.0.0.md` 是 2.0.0 jar 的历史实证基线（大量 API 2.1.0 未变，可作参考）——**2.1.0 起新增/变更的 API 主张，必须先 javap 2.1.0 jar 复核才落笔，禁止直接沿用 2.0.0 基线结论**

- **Advisor 唯一基准**：主接口 `CallAdvisor.adviseCall(ChatClientRequest, CallAdvisorChain)` / `StreamAdvisor.adviseStream(ChatClientRequest, StreamAdvisorChain)`（2.0 式，`org.springframework.ai.chat.client.advisor.api`）。**注意：`BaseAdvisor.before(ChatClientRequest, AdvisorChain)/after(ChatClientResponse, AdvisorChain)` 在 2.0.0 真实存在**（javap 实证，双参）；需要 before/after 语义时可继承 BaseAdvisor，也可直接实现 CallAdvisor/StreamAdvisor。**禁止** `adviseRequest`、`chain.next()`、单参 before/after、`AdvisedRequest`。**自定义 Advisor 编译最低要求（2026-11-08 二轮实证，16 个案例曾集体缺漏）**：`getName()`（Advisor 抽象）与 `getOrder()`（Ordered 抽象）**必须覆写**；类上 `@Order` 注解**不参与** advisor 链排序（链用 OrderComparator 读 getOrder() 返回值）——注解与覆写并存时以覆写为准。**order 语义易反**：数字越小越靠外层先执行；SafeGuardAdvisor 默认 order=0 在记忆（HP+200）**内层**，`MessageChatMemoryAdvisor.before` 即写入用户消息、`BaseAdvisor.adviseCall` 默认三段无短路——内层拦截**不会**阻止外层已写入的记忆（教程 05/02 Demo 3 已按显式 `order(HP+100)` 修正）
- **注解唯一基准**：`@Tool` / `@ToolParam`；禁止 `@ToolMethod`；`@ToolParam` 无 `value()` 属性（只有 `required()`/`description()`）
- **MCP 真实坐标（2026-10-08 javap 实证修订，推翻旧条）**：`spring-ai-starter-mcp-client` 与 `spring-ai-starter-mcp-client-webflux` **都真实存在**（BOM 2.0.0 收录，webflux 变体连带 `mcp-spring-webflux`，jar 已在本地仓库）；MCP SDK 2.0.0 拆 `mcp-core`/`mcp`/`mcp-json-jackson3` 三 jar，客户端类型 `io.modelcontextprotocol.client.McpSyncClient` 在 **mcp-core**（**非** `org.springframework.ai.mcp.McpClient`）；自动装配 `McpClientAutoConfiguration.mcpSyncClients` 产生 `List<McpSyncClient>` Bean（`McpToolCallbackAutoConfiguration` 另产 `SyncMcpToolCallbackProvider` Bean）；连接配置键 `spring.ai.mcp.client.streamable-http.connections.<name>.url`（CONFIG_PREFIX 实证 = `spring.ai.mcp.client.streamable-http`）；工具回调 `org.springframework.ai.mcp.SyncMcpToolCallback implements ToolCallback`（构造器 `(McpSyncClient, McpSchema$Tool)`，`call(String)` 返回 String）；`McpSchema` 嵌套类型在 `io.modelcontextprotocol.spec`；`SyncMcpToolCallbackProvider(List<McpSyncClient>)` 批量取回调；多 server 重名工具默认消解为 `alt_<N>_<名>`（2026-11-04 端到端实测：**冲突才加前缀、全局计数**，非连接名命名空间——连接名只出现在 customizer 回调与 McpToolsChangedEvent，`noPrefix()` 可关，教程 05/10 §7.3/§3.7.5）
- **MCP 客户端真实基线（2026-11-04 端到端实测：WebFlux 服务端 18081 + `spring-ai-starter-mcp-client` 客户端双连接跑通全链路，详见教程 05/10 §3.7）**：自动装配 Bean 面 = `List<McpSyncClient>`（`McpClientAutoConfiguration.mcpSyncClients`）+ `ToolCallbackProvider`（实际 `SyncMcpToolCallbackProvider`，`McpToolCallbackAutoConfiguration.mcpToolCallbacks` 经 `ObjectProvider<McpToolFilter>/McpToolNamePrefixGenerator/ToolContextToMcpMetaConverter` 收拢）；失败语义实测 = `initialized: true`（默认）装配期握手、服务端不在线**启动失败**（mcpSyncClients Bean 创建抛 `Client failed to initialize by explicit API call`），`initialized: false` 启动成功但未握手、**首次协议调用自动补握手**（在线时 listTools 首调直接成功）、服务端恢复后重试调用或手动 `initialize()` 即自愈无需重启；`McpToolFilter extends BiPredicate<McpConnectionInfo, McpSchema$Tool>` 声明一个 Bean 即生效，过滤发生在 **Provider 层（模型可见清单）**——实测全拒后协议层 `listTools()` 照常返回、Provider 层回调数组为空；`McpConnectionInfo` record 访问器 `clientCapabilities()/clientInfo()/initializeResult()`，**无连接名访问器**（区分连接靠 `initializeResult().serverInfo()`）；动态变更事件链 = `McpSyncToolsChangeEventEmmiter`（自动装配 Bean，implements `McpClientCustomizer<SyncSpec>`）→ `McpToolsChangedEvent(String connectionName, List<Tool>)` → `SyncMcpToolCallbackProvider`（ApplicationListener）`invalidateCache()`；定制钩子 = `McpClientCustomizer<B>.customize(String connectionName, B)`（`McpSyncClientConfigurer` 链式收拢；`SyncSpec` 有 `requestTimeout/initializationTimeout(Duration)`）；配置键与默认值（configuration-metadata 实证）= `spring.ai.mcp.client.initialized=true`、`request-timeout=20s`、`toolcallback.enabled=true`、`enabled=true`
- **MCP 服务端真实基线（2026-11-04 Maven Central 补拉 + 本地 jar 全量 javap 实证；MCP 全家族 jar 已入库 ~/softwore 仓库）**：服务端 starter 四件套 `spring-ai-starter-mcp-server`（stdio，无 web 容器）/`-server-webflux`/`-server-webmvc`/`-client-webflux` 全部真实存在——**webmvc starter 真实存在且自带 `spring-boot-starter-web`**（旧"webmvc 构件不存在"结论作废；webmvc/webflux 各三套自动装配 Sse/StreamableHttp/Stateless）；服务端裸 SDK：`McpServer` 六静态入口按 transport 接口分三对（返回 `SingleSessionSyncSpecification` 等具体子类型），`toolCall(Tool, handler)` 为 2.0.0 唯一工具注册式（旧式 `tool(...)` 已删），`strictToolNameValidation/validateToolInputs` 2.0.0 新增；completion 只能建时注册（`McpSyncServer` 无 `addCompletion`）；keepAlive 只在**服务端** transport Builder（客户端 spec/transport 均无，客户端保活自建调度 ping）；`@McpPrompt/@McpResource/@McpComplete` 注解族在 `spring-ai-mcp-annotations` 真实存在（`@McpComplete` 的 `prompt()`/`uri()` 语义互斥）；JSON mapper 工厂 = `McpJsonDefaults.getMapper()`（ServiceLoader 发现 jackson3 绑定）。实测口径（教程 05/10 §2.5/§7.6 + 05/11 §3.4/§3.5）：通知回 HTTP 202；工具入参 schema 校验失败走 `isError=true` 工具级错误（非协议 error，-32601/-32602 只归 method/tool 不存在）；DELETE 后会话实测仍可用（LB 会话清理以空闲超时为准）；stdio 默认 stdout 被日志污染，干净配方 = banner-mode off + logging.file.name + console pattern 置空
- **ChatMemory**：`ChatMemory.get(String)` 单参；`CONVERSATION_ID` 常量宿主是 `ChatMemory` 接口（`DEFAULT_CONVERSATION_ID` 已删除，会话号必须调用时 `.advisors(a -> a.param(ChatMemory.CONVERSATION_ID, id))` 传，内存 Advisor 无构造期默认会话号）。**JDBC 官方仓库模块已实证可用（2026-11-08 拉 jar javap+sources，三构件 model/autoconfigure/starter 入库）**：`JdbcChatMemoryRepository`（builder 四方法 jdbcTemplate/dialect/dataSource/transactionManager；方言 7 类 8 库，MariaDB 归 Mysql 方言、未知库兜底 Postgres；`jdbcTemplate()` 必须携带 DataSource 否则 build() 抛 IAE；配置键 `spring.ai.chat.memory.repository.jdbc.{initialize-schema,platform,schema,continue-on-error}`；**官方红线：不支持工具消息，save 时静默过滤**）——官方模块形态教学样板 = 教程 05 夹 05 篇 §4.5；**Redis/Cassandra/MongoDB/Neo4j 仍 jar 未拉取未实证**，文档口径为自研 `implements ChatMemoryRepository` 并标注未实证，引入前必须先拉包 javap。ground truth 全量见 `scripts/api-baseline-spring-ai-2.0.0.md`
- **HITL 正确落点（2026-11-08 官方 2.0 形态修订：三落点）**：① `ToolCallingManager` 装饰器（Bean 替换）；② `ToolCallback` 包装层；③ **自定义 ToolAdvisor 放进工具循环**（继承 `ToolCallingAdvisor` 覆写钩子——五对 protected 钩子 `doInitializeLoop/doBeforeCall/doAfterCall/doFinalizeLoop ±Stream + doGetNextInstructionsForToolCall` 2.0.0 全部 javap 实证存在；order > `ToolCallingAdvisor.DEFAULT_ORDER` 即进循环内，官方 tools.adoc 的 Approval gate 推荐形态）——三落点对照样板 = 教程 11 夹 09 篇 §4.4。**单 ToolAdvisor 不变量**：链上恰好一个 `ToolAdvisor`（marker 接口），两个显式抛 IllegalStateException；链上已有 ToolAdvisor 时自动注册让位。手动循环（`.advisors(AdvisorParams.toolCallingAdvisorAutoRegister(false))` + ToolCallingManager while 循环）是「完全自管」第四形态——官方明示它会丢观测与 advisor 组合，仅在需要完全接管时用
- **2.0.1+ 版本边界（2026-11-08 官方 upgrade-notes + 本地 2.0.0 jar 双实证；这些能力本地 2.0.0 没有，文档提及必须标版本，禁止写成 2.0.0 可用）**：Tool Call Limits（`DefaultToolCallingManager` 40/tool、150 总量 + `spring.ai.tools.limits.*`）· 工具解析 fallback 默认关（`spring.ai.tools.resolution.fallback.enabled`）· `@McpTool` 异常处理对齐 `@Tool` · `UsageAccumulator`/`accumulateResponseUsage`（2.0.0 用 `UsageCalculator.getCumulativeUsage(Usage, ChatResponse)`，org.springframework.ai.support 实证）· `Media.Builder.data(byte[]/String/URL)` 类型化重载（2.0.0 仅 Object/Resource/URI 三重载）· `BaseAdvisor.HIGHEST_PRECEDENCE` 常量（未声明但经继承链可解析——文档推荐写 `Ordered.HIGHEST_PRECEDENCE` 数字形态）· `ToolSearchToolCallingAdvisor`/`spring.ai.chat.client.tool-search-advisor.*`（spring-ai-client-chat 2.0.0 全量检索 toolsearch 零命中；BOM 收录 tool-search 五构件）· `spring.ai.chat.memory.repository.redis.*` 键（2.0.1 改名自 `spring.ai.chat.memory.redis.*`）· `JsonSchemaUtils.getJsonSchema(Type, boolean)` 双参重载
- **WebFlux 铁律**：禁止 ThreadLocal 传递请求上下文（用 Reactor Context）；禁止在 EventLoop 上 block/Thread.sleep；Redis 用 ReactiveRedisTemplate
- **二轮案例级纠偏补充实证（2026-11-08，12 主题域走读 + 216 条整改沉淀；全量见基准 §3.4 二轮实证表）**：① `VectorStore.delete(String)` 是**过滤表达式字符串删除**非按 ID 删（sources javadoc 实证；按 ID 删用 `delete(List.of(id))`）；② `TokenCountBatchingStrategy` 第三参 reservePercentage ∈ [0,1) 传 1.0 构造即 IAE（语义=保留比例，预算=max×(1−reserve)）；③ `McpSchema.PromptMessage` 唯一构造器 `(Role, Content)`；④ OpenAI TTS `stream()`=伪流式（`Flux.just(call(prompt))`，帧级流需第三方/自研）；⑤ **`@Component + @Tool` 无 Boot 自动收集**（autoconfigure sources 检索 MethodToolCallbackProvider 零命中），必须显式 `MethodToolCallbackProvider` Bean；⑥ `ToolDefinition.Builder` 对 inputSchema 有 Assert.state 非空校验，缺 `.inputSchema(...)` 构建即 IllegalStateException；⑦ `CallResponseSpec.content()` 与 `chatResponse()` **各自重跑完整 Advisor 链**（同链两次取用=双倍模型调用）；⑧ `StructuredOutputValidationAdvisor`/validateSchema() 2.0.0 内置（形状级校验+自纠重试默认 3 次，流式 adviseStream 抛 UOE）——"自动重试是虚构"的旧口径作废；⑨ `spring-ai-rag`/pgvector 等构件本地未拉取——相关文档实证旗标已降级为「官方文档形态书写，引入先 javap」，新增此类内容禁止声称 javap 实证；⑩ FilterExpressionParseException 为 **RuntimeException 非 checked**；⑪ `KeywordMetadataEnricher/SummaryMetadataEnricher` 2.0.0 已迁包 spring-ai-model `org.springframework.ai.model.transformer`（基准 23/04 附录有规格表）
- **配置键基准**：`spring.ai.chat.observations.log-prompt|log-completion|include-error-logging`（无 `include-prompt-content`）；`spring.ai.tools.observations.include-content`；`spring.ai.mcp.client.streamable-http.connections.<name>.url`；无 `spring.ai.tool-calling.*`
- **Observation 基准（2026-11-08 二轮补观测名真值，全表见基准 §2.9）**：领域上下文是 `ToolCallingObservationContext`（非 `ToolObservationContext`）；`Observation.Context` 无 `getDuration()/getTraceId()`（时长用 `ctx.put/get(Object)` 计时，TraceId 用 `Tracer.currentSpan()`）。**观测名真值**：ChatClient=`spring.ai.chat.client` / ChatModel+Embedding+Image=`gen_ai.client.operation` / Tool=`spring.ai.tool` / VectorStore=`db.vector.client.operation`（属性键族 `db.collection.name` 等）——`gen_ai.chat.client`/`gen_ai.chat.model`/`spring.ai.vectorstore`/`gen_ai.embedding` 是虚构名；工具属性键 `gen_ai.operation.name`/`gen_ai.system`（非 type/provider）；`gen_ai.response.finish_reasons` 复数；`gen_ai.client.token.usage` 是**指标名非 span 属性**且注册类型为 **Counter**（sources 实证 ModelUsageMetricsGenerator，INPUT/OUTPUT tag 累加）；ChatClient/Tool/VectorStore 层**无框架显式指标**（Boot 4.1 经 DefaultMeterObservationHandler 自动 Timer 名=观测名）；`log-prompt/log-completion` 门控**日志**出口（内容不进 span，`gen_ai.prompt`/`gen_ai.completion` 属性键 2.0.0 零命中）
- **工具命名规范（2026-09-06 400 实证）**：自定义工具名会原样作为 `tools[].function.name` 发给 OpenAI 兼容 API，各供应商普遍校验 `^[a-zA-Z0-9_-]+$`——**禁止点号**（`sql-query` 直接 400），层级分隔一律用中划线（`sql-query`/`final-review`）。Micrometer 指标名（`gateway.llm.requests`）与能力市场 capabilityId 不受此限
- **结构化输出**：`entity(Class, Consumer<EntityParamSpec>)` + `useProviderStructuredOutput()/validateSchema()` 是真实 API
- **OpenAI 模块 2.0.0 真实形态（2026-10-07 javap+端到端实证，2026-11-08 二轮补三条，全量见 scripts/api-baseline-spring-ai-2.0.0.md §3.4）**：无 `OpenAiApi`——包装官方 SDK（openai-java，OkHttp）；连接三要素 `baseUrl/apiKey/timeout` 放 `OpenAiChatOptions` 但**默认仅 `build()` 固化**（单例 ChatClient 换不了 apiKey）；动态凭证走官方钩子 `.credential(BearerTokenCredential.create(Supplier))`（每请求求值，端到端实测）——滚动凭证用钩子，禁止每请求重建模型、**`apiKey(...)` 是连接级字段非 per-call 生效（轮换语义必须走 credential 钩子）**；每请求生效的是 body 字段（model/user/metadata…）与 `customHeaders`（per-call merged options → `putAdditionalHeader`，附在每次请求的参数构建器上）；`prompt().options()` 收 **Builder** 不收成品（泛型 `<B extends ChatOptions.Builder<?>>`，带 `.build()` 编译不过）；**流式 usage 2.0.0 默认开**（源码 else 分支硬编码 `include_usage(true)`，显式传 streamOptions 才按用户值走——"默认不开"论断已证伪）；**配置键嵌套层语义不对称**：chat 的嵌套 `options.*` **采样字段 setter 委托平铺字段仍生效**（仅 @Deprecated forRemoval，"绑了不消费"说法错误——真死键是嵌套**连接字段** baseUrl/apiKey 等），embedding 嵌套全委托生效——规范写法一律扁平键；**base-url 必须自带 `/v1`**（SDK 默认 `https://api.openai.com/v1`，配裸域名透传后 404）；流式走 `openAiClientAsync`（不占 EventLoop）；chat 路径 SDK 硬编码相对段 `chat/completions`（无 /v1，前缀全由 base-url 承载）。声明式 HTTP 客户端装配 Spring 7.0.8 起为 `WebClientAdapter.create(webClient)`（旧名 `forClient` 已不存在，javap 实证）
- **非官方/示意代码必须显式标注**："概念代码"或"伪代码，真实 API 见教程/23-SpringAI2-API基准"
- **多态/抽象 SDK 对象不可 JSON 直接序列化（2026-08-22 教训）**：Spring AI 的 `Message` 及子类（`UserMessage`/`AssistantMessage`…）字段 `private final`、无 `@JsonCreator`/`@JsonProperty`——Jackson 无 property-based Creator，**任何 `GenericJacksonJsonRedisSerializer` 直接持久化 `Message` 都会在读取时失败（读回 `LinkedHashMap` 或 `no property-based Creator`）**。正确范式 = 存可序列化的 `Map`（type/content/metadata）+ 读取时按 `MessageType` 用 `.builder()` 重建（详见教程/23-SpringAI2-API基准/00-Advisor与ChatMemory §2.3）。写"能否序列化某对象"方案前，必须对该**真实对象**做 round-trip，不能只 javap 看接口
- **官方 docs/main 分支 ≠ 本地锁版本，禁止超前照抄（2026-11-08 口径精化）**：Spring 官方文档（含 GitHub `main` 分支与 2.0.x 线文档）可能描述**更高版本**的 API（如 2.1 的 spring-ai-session、2.0.1+ 的 Tool Search/Tool Call Limits）——**裁决顺序 = 本地 2.0.0 jar javap/sources（铁律 0）> 官方 2.0.x 分支文档（124 页已抓 /tmp/spring-ai-official-docs）> 官方样例仓库 main（2.1-SNAPSHOT，/tmp/spring-ai-examples，只参考形态）**；官方形态手册 = `scripts/official-patterns-spring-ai-2.0.md`（1376 行，含官方样例工程形态 12 条）。设计前先 `jar tf/javap` 本地仓库确认该类/模块是否有对应 2.0.0 版本，再决定"照抄官方"还是"自研并标注明确"。**MCP group 边界**：MCP SDK 本体三构件 `mcp`/`mcp-core`/`mcp-json-jackson3` 的 group 是 `io.modelcontextprotocol.sdk`（本地 pom 实证，合法）；仅 `mcp-spring-webflux`/`mcp-spring-webmvc` 两个 Spring transport 构件归 `org.springframework.ai` group（BOM 管理）

### 技术栈与依赖清单

| 组件 | 版本 | 用途 |
|------|------|------|
| Spring Boot | 4.1.0 | 主框架（parent POM） |
| Spring AI BOM | 2.1.0 | AI 能力依赖管理 |
| spring-boot-starter-webflux | 4.1.0 | 响应式 Web 框架（非 MVC） |
| spring-ai-starter-model-openai | 2.1.0 | OpenAI 模型集成（含 DeepSeek 兼容） |
| Lombok | 随 Boot 版本 | 简化样板代码 |
| Java | 21 | 编译目标 |
| React | 19 | Agent 前端（教程 03-React前端与AgenticUI + 项目 04；仅文档讲解，不生成前端源码文件） |
| Vite + TypeScript | 最新稳定 | React 项目工程化 |

**额外依赖使用规则**：文档中引入 pom.xml 未声明的新依赖（如 Redis、PgVector、Micrometer Prometheus 等）时，必须标注「需在 pom.xml 中添加依赖」并给出完整 `<dependency>` 片段，但不实际修改 pom.xml。

## 目录结构与命名规范

```
docs/
├── 教程/                    # 教材主线 + 下钻专篇 + 实践课 + 框架教程（原附录已并入；28 夹，物理序=学习序）
│   ├── 00-主题A/               # 分类子夹，篇目从 00 计数
│   │   ├── 00-XXX.md
│   │   └── 01-XXX.md
│   ├── 01-主题B/
│   │   └── ...
│   └── 24-开源代码深度分析/     # 唯一允许子夹的特例（4 个对象子夹，专属规范管辖）
├── 项目/                    # 多个互相独立的企业级项目
│   ├── 00-项目A/               # 每个子文件夹是一个完整独立项目
│   │   ├── 00-XXX.md              # 项目内部从 00 开始，含自己的演进迭代
│   │   ├── 01-XXX.md
│   │   └── ...
│   ├── 01-项目B/               # 另一个完全独立的项目
│   │   └── ...
│   └── ...
└── 前沿/                    # 可选，前沿调研补充
    ├── 00-XXX.md
    └── ...
```

> **学习顺序第一优先级（2026-08-15 用户确认；2026-10-14 板块合并修订）：docs 顶层只有 教程/项目/前沿 三个子文件夹（附录已整体并入教程，27 夹按学习顺序重排，物理序=学习序）；同一文件夹下的文件和子文件夹一律从 00 开始计数，序号即学习顺序。跨夹的穿插时机（何时从基础切进阶、何时下钻主题夹）由 docs/README.md 的「推荐学习路线」说明，不通过目录物理结构表达。**

### 命名规则

- **所有文件和子文件夹**命名格式：`XX-名称`，XX 为两位数字，从 `00` 开始
- 示例：`00-Agent核心概念.md`、`01-Spring-AI入门.md`
- 子文件夹同样从 `00` 开始编号：`00-基础架构/`、`01-通信协议/`
- 数字保证阅读顺序，不可跳号；**同一文件夹内序号即学习顺序**（新增文档插入时若打乱学习顺序，需重排该文件夹编号并同步全量交叉引用）
- **铁律：文件名一律 `XX-主题.md`，禁止任何序号冗余前缀**——禁止 `XX-迭代N-xxx.md`（迭代码）、禁止 `XX-进阶N-xxx.md`（进阶N 序号）。物理编号 `XX` 已表达顺序，"迭代一/进阶三"等中文序数是冗余且会随插入造成整批重命名。**只允许在 `XX` 之后紧接主题名**（如 `03-租户配额与限流.md`、`08-轨迹级评估与模拟沙箱.md`）。主题名内的"高级/进阶"作为正常词（如 `35-高级RAG`、`14-进阶代码讲解`）不受此限，仅禁止"序数 N 紧跟迭代码/进阶N倒前缀"。2026-08-21 全体系已清理：`迭代N-`/`进阶N-` 前缀文件清零。

### ★ 新增内容归置判据（2026-10-18 用户裁定，全 docs 生效；头部路由表首行有专属路由）

补充任何新内容（新知识点/新文档/新主题）前，先按**整体目录结构**做归置决策再动笔——判据三步，前一步满足就不走到后一步：

1. **优先归入既有**：内容与某既有篇目同主题、或是其补充/扩展/修订 → 补进对应文件夹的对应文档（新增小节/扩写章节），不新建文件；内容跨多篇相关时落语义主家、他篇只留锚点引用，禁止同主题散落多处各自成篇
2. **确属新内容才新建**：既有夹/篇全部承载不了的，才新建文档或新主题夹——新建是最后手段，不是默认动作；新建前先确认它不是某既有篇的局部扩展
3. **新建必守学习序**：落位由学习顺序决定（同夹序号即学习顺序）——插入中间必须重排该夹编号并同步全量交叉引用（含 docs/README.md 索引与「推荐学习路线」）；新主题夹须核对其与相邻夹的前后递进关系成立，不成立则调整落点

**执行闸门**：归置决策先于一切篇型内容规范——落位（归入哪篇/是否新建/落哪个序位）没定论前不进任何写作动作；新增教程/项目/前沿任何篇目，一律先过本判据再走各内容层规范（教材元素律/铁律六步骤流等）。

### 四大板块定位

| 板块 | 定位 | 特征 |
|------|------|------|
| **教程** | 教材，讲透每个知识点 | 全面、系统、不遗漏；各种情况都写清楚；含原理、代码示例、Mermaid 图 |
| **项目** | 多个**互相独立**的企业级项目 | 每个子文件夹（`00-项目A/`、`01-项目B/`...）是一个完整独立的项目，内部有自己的演进迭代（从最小 demo 起步，按需求迭代增强）；**项目之间互不依赖、互不引用、互不为前置**；一个项目结束就结束，不在项目间穿插；不生成代码文件，只生成项目文档（需求分析、架构设计、迭代说明、代码片段讲解）；代码由用户手写 |
| **教程（下钻与实践课）** | 主线的下钻专篇 + 参考基准 + 实践课 | 原附录 27 夹已并入（2026-10-14）：主题夹承载深度下钻（安全/Redis/Security/评估/治理/Infra 等），`23-SpringAI2-API基准` 为全仓 javap ground truth，`24-开源代码深度分析` 承载 GitHub 开源项目全量代码分析（唯一子夹特例），`04/06/08/09` 为 JUnit 实践课夹，`26-AgentScopeJava框架` 为生产级多智能体框架教材主线（阿里主攻方向），`27-LangChain4j框架` 为供应商中立 LLM/Agent 框架教材主线（Java 生态最大社区，PLAN.md 各有专属卡） |
| **前沿** | 可选，前沿技术调研 | 根据概念自行调研补充新技术、新趋势、新论文 |

### 开源代码深度分析规范（教程 24 夹适用）

`docs/教程/24-开源代码深度分析/` 承载对 GitHub 开源项目的全量代码分析（四子夹：`00-deepseek-harness`、`01-codex-harness`、`02-claude-code源码架构`、`03-三大Harness综合对比`，各对象内部篇目从 00 计数；**教程内唯一允许子夹的特例**）。除通用教程规范外，还必须：

- **每篇 ≥ 6000 字符**，含 `file:line` 代码引用、真实签名/事件名/常量（不得编造 API）；未证实处显式标注；含多张 Mermaid 图并过 `check-mermaid-audit.py` 零发现
- **每篇含「转译到 Spring AI / Java 生态」对照小节**——分析对象虽多为非 Java 技术栈，但结论必须服务于「Java Agent 架构师」目标；每篇标注教程主线锚点
- **每夹收官须含两篇合成篇**：一篇纵向合成篇（设计哲学 Why + 架构模式 How + 一条消息的完整旅程 What）、一篇 Java 全量取经手册（把全部核心知识点逐条映射 Java/Spring AI 落地）

### 企业级项目演进规范（docs/项目 全 39 项目（00-38）适用；05-13 为大型项目主载体）

大型企业级项目（`05-对话机器人平台/`、`06-金融风控Agent系统/`、`07-跨国多租户SaaS-Agent平台/`、`08-Agent供应链安全网关/`、`09-智能运维AIOps平台/`、`10-数据智能分析平台/`、`11-工业质检与预测性维护/`、`12-研发效能DevOps平台/`、`13-事件溯源Agent运行时平台/`）除遵守上述通用规范外，还必须：

- **实践项目整改规范（2026-09-05 用户规则汇总，全 docs/项目 39 项目（00-38）适用并持续演进）**：下列「统一代码形态」「归档终版口径（双层结构/四层判定/语义主域）」「铁律九 tree 语法」等条文是 00-38 **全部项目**的通用规则。项目 05 已按归档口径封板为样板，其余 30 个旧项目（00-04、07-31——旧 ✅ 只代表更早口径，不代表已合归档口径；32-38 为 2026-10 新立项按现行规范直写，不在返工之列）均待按此重做，进度与续做入口见 PLAN.md「全项目步骤流整改」进度表；角色域目录树演进 + tree 语法样板 = `05-对话机器人平台/02、03 篇`。

  **一、统一代码形态（单工程学习态）**：多服务架构的代码实践 = **单一 Spring Boot 工程 + 包级模块**——包根 `demo.demoXX`（XX=项目编号，如 05→`demo.demo05`）、启动类命名 `ApplicationDemoXX` 放包根（组件扫描覆盖全部子包）、单应用、端口 8081、单 profile `demoXX`（`application-demoXX.yaml`，profile 名必须与配置文件名逐字自洽）。
  **★ 用户实写代码 = 文档代码口径的事实源（2026-09-13 项目 04 实证裁定，全 docs/项目 适用）**：用户手写代码后，`src/main/java/demo/demoXX/` 的真实代码即该项目文档的**编程习惯基线**——后续改/生成该项目文档时，先通读盘上代码提炼习惯（命名/装配形态/import 风格/方法组织），文档代码块向其对齐（★ 标注基线也锚定盘上真实文件，不是文档虚构链）；盘上与文档的分歧先分类——**习惯性分歧跟随用户**（如 ChatConfig 集中装配、private record 内嵌、通配 import、事件契约一次建满），**缺陷性分歧给出对齐清单让用户改**（路由/字段拼写 typo、并发容器误用等），禁止默认让用户迁就文档旧口径。涉及推翻既有裁定的分歧（如契约"增量长出"→"一次建满"）必须显式问询用户后落 ADR 修订史。
  **★ 前端分工铁律（2026-09-13 立法，2026-10-05 更新生成方式，全体系生效）**：**用户只手写后端**；前端源码不由用户手抄——由大模型结合用户已手写的后端逻辑**随时生成/迭代**（生成、按接口契约/响应体变化适配均随时进行），由项目级 skill **`frontend-gen`**（`.claude/skills/frontend-gen/`）驱动，工程与风格样板 = demo04 三件套（DeepSeek 布局 + Claude 暖米配色，可移植任意 demoXX）。前端运行形态 = **原生三件套 + Boot 静态托管**：`src/main/resources/statics/<demoXX>/` 下 `index.html`/`style.css`/`app.js`（无 npm、无构建），挂载 `spring.web.resources.static-locations: classpath:/statics/<demoXX>/`，访问 `http://localhost:8081/<demoXX>/`。项目文档各篇**零前端内容**（不给前端结构树/代码块/步骤/验收；架构讲解与 ADR 纯前端条目废止式一行带过；旧"收官篇统一生成提示词"机制已废止）。**后端即时反馈铁律（配套）**：后端每步 `✅ 立即验证` 必须让用户立刻看到代码表现——curl 完整命令 + 预期输出原文（SSE 逐帧/JSON 字段/指标数字），禁止"仅编译通过/仅启动成功"式验证；验证一律 curl 打接口（铁律六之一）。
  不同"微服务" = 不同一级子包（gateway/controlplane/toolhub/ops 等）；**包内组织 = 功能目录一级平铺**（2026-09-06 用户裁定，取代早先"包内再分业务域子包"的三层写法，全体系生效；项目 05 的 00/01 篇为样板）——**包内禁止再嵌业务域子包**（`platform/chat/controller`、`assistant/travel/controller` 这类三层均违规），目录直接是 `controller/`（对外 REST，只做参数转换并引用 service，**类名一律 `XxxController`——挂 `@RestController` 的类不得叫其他名字**）、`service/`（业务实现，**单实现直接写真实业务类，禁止为"规范"建 interface+impl**，类名一律 `XxxService`）、`config/`（装配/配置类，类名一律 `XxxConfig`），**其他功能目录按需平铺增加**（`mapper/` 等持久化目录在引入存储的迭代才出现，零提前）。
  **★ 功能目录归档终版口径（2026-09-06 用户五轮裁定整合，02/03 篇为样板）**：
>
> **一、双层结构**：
> - **第一层｜固定后缀词表（严格）**：凡符合 Java 业界惯例的角色后缀（`Controller`/`Service`/`Config`/`Event`/`Mapper`/`Filter`/`Handler`/`Util`/`Tool`/`DTO`/`Entity`/`Repository`/`Registry`/`Client`/`Resolver`/`Exception`/`Policy`…**开放集，遇到未列举的按业界惯例自行判定**）——**类名结尾必须与所在功能目录名逐字对应**；`service/` 只放 `Service` 结尾的编排主类，任何目录不许有与目录名不呼应的结尾。归档口诀：**看文件名结尾就知道它在哪个目录，看目录名就知道里面所有文件长什么样**
> - **第二层｜聚合角色目录（语义域）**：同一关注点的多个角色类可同住一个目录（如 `auth/` 放 CredentialVerifier+CredentialIssuer），命名公式=**业务+角色**；**硬约束：聚合目录里的类名禁止携带第一层固定后缀词**（`auth/` 不许出现 `XxxService`）；record 载荷嵌套进唯一生产者/仓储类体（嵌套类型不受目录约束）
>
> **二、四层判定顺序（归档就按此序判定，不认死理）**：① 有惯例后缀自然归位的 → 同名目录（`XxxResolver`→`resolver/`）；② **多域共用的公共组件**（错误体/通用响应/全局常量）→ 公共角色目录（`GatewayError`→`error/`），禁止塞进任何业务域聚合目录；③ 同一域**聚集多个类**的 → 聚合目录（`auth/`/`route/`）；④ **单个动词型角色**（Refresher/Watcher/Runner…）→ **优先改名挂靠惯例目录**（`PolicyRouteRefresher`→`PolicyRouteRefreshService` 进 `service/`），新建目录是最后手段，禁止为单个类建一次性小目录。**域归属判定补充（2026-09-06 样板沉淀）**：类归属哪个域，看**语义主域、不看消费方数量**——被多域消费但字段/职责语义集中于单一域的类（如 `GatewayContext` 全是归因标签）留语义主域目录；"公共组件"专指无单一语义归属的类（如错误响应体）
>
> **三、命名顺序纪律**：命名与归档是同一个决策——写新类先问角色 → 角色定类名后缀 → 后缀/域定目录；改类名必须同步搬目录；禁止先写代码再随手起名；**业务域包名按项目场景命名**（对话机器人平台=`assistant/`，其余项目多为 `business/`；结构纪律全体系一致），业务域包内多条业务线**用类名前缀区分、平铺不建子包**（如 `TrToolController`/`GeToolController`/`RdToolController` 同层并列），路由仍带线名；**REST 路由统一前缀 `/demoXX/**`**（平台能力 `/demoXX/<能力>`、业务线 `/demoXX/<业务域包>/<线>/**`）；**跨"微服务"包通信一律走 HTTP**——包间**零 Java 依赖**（禁止 import 别包任何类），互相借力只能调对方 **controller 暴露的 HTTP 端点**（学习态单进程走 `localhost:8081` 自调用，与真实微服务唯一区别是部署形态）；**service 包纯业务，不对外暴露任何 Java 接口**，单实现直接写类不建 interface+impl；需要调别包能力时，HTTP 客户端**一律用声明式 HTTP 接口（`@HttpExchange`）**——消费方定义带 `@HttpExchange`/`@GetExchange`/`@PostExchange` 注解的接口（`org.springframework.web.service.annotation.HttpExchange`，spring-web 7.0.8 javap 实证存在），经 `HttpServiceProxyFactory.builderFor(...).build().createClient(接口.class)` 生成代理 Bean（`config/` 装配），禁止把方法引用/别包 Service 直接注入当调用通道；接口放消费方自己的包内（如 `client/`），URL 指向对方 controller 端点（本范式系统学习 = 教程 28 夹「HttpExchange声明式客户端」——含 4.1.0 分组自动装配与按组超时覆盖陷阱）；业务线角色=工具提供方（暴露 tools 清单+execute 端点，启动时 HTTP 自注册到平台注册端点；平台侧用实现 `ToolCallback` 的远程回调经 HTTP 执行工具）；**每个"微服务"包的配置类放各自包内 `config/`，禁止根级统一组装根**；重依赖（MySQL/Redis/OTel/MQ/容器编排）**能晚则晚**，内存实现先行，真实组件完整知识放各篇「生产态升级」小节并标注「需在 pom.xml 添加依赖」。生产态蓝图（多进程/端口/部署物）保留为讲解，不落地为学习态代码。

  **二、写作硬标准（三问 + 四铁律）**：
  1. **三问先行**：每个类/依赖/配置首次出现前，必须回答三问——①它是干什么的（架构角色）；②为什么此刻（本迭代/本步骤）需要、不引入会怎样；③为什么这么写（设计意图、初学者易错点）。禁止"直接甩 import + 代码"。
  2. **铁律五·零提前**：一个类、一个字段、一个依赖，**什么时候被用到什么时候才出现**；后续需要时对已有类做**增量演化**（加字段/加方法，显式标注"本步新增"），禁止为"结构完整"提前写出后续才消费的代码。
  3. **铁律六·步骤流**：每篇正文组织为步骤 1、步骤 2…，每步 ≤50 行代码 + `✅ 立即验证`（完整 curl 命令 + **预期输出原文** + 一行失败排查，内联在本步，禁止"材料见 §x.x"跳转）。抄完一步、跑一步、看到效果。
  3.1 **铁律六之二·特性驱动排序（全 docs/项目 步骤流新写与整改适用）**：铁律六管"每步多长、怎么验"，铁律五管"何时出现"，本条管**步骤之间怎么排序、场景步内代码块怎么呈现**。步骤流动笔前先分析：① 特性入口点在哪（REST 端点/编排方法/事件/CLI 由分析决定）；② 从入口点的调用链——真人写代码怎么逐步推进、基础件在哪个环节被推着需要；③ 据此切步（**按可独立验证的场景切，不按组件类型切**）。**核心逻辑开步**：每个特性场景以特性核心逻辑开步——REST 即 controller→service→mapper→entity 从入口依次被推出；事件/消息/定时/CLI 等入口从各自触发器顺链；依赖/建表/配置等**基建块挂在被推出的支撑件旁，禁止独立成场景开篇步**——读者第一块看到"无关紧要的准备工作"就不知道要干什么。编译依赖挡路时用"骨架先行（入口/服务空实现先活）→ 后续步整类替换闭环"；场景中段补基建步由"前有缺口声明、后有闭环收益"夹着，不算开篇铺底。**判据唯一**：读者照抄时能否看见"特性从入口挂上去、基础件被推着出现"的真人节奏——先铺建表→entity→mapper→枚举→DTO、最后才写业务方法的组件分层铺法不合格（那是给模型看的组件视角），基建块作场景第一步同样不合格。**边界**：绿地项目地基先行由 agent 自行判断；用户实码已裁定"契约一次建满"的项目契约域仍一次给全（实码裁定优先于本条）。**整改既有文档**：技术层零回退（代码块/★标注/curl/预期输出/ADR/四问逐字保留，只动步骤切分/步内顺序/引导文字/步骤号引用），重排后必跑结构自检并同步跨篇步骤号引用；跨片段多的重排走「大批量整改方法论」（质量标准节）。**首发样板**：`docs/项目/04-React-Agent控制台/02-会话模型记忆与落库观测.md`。
  4. **铁律六之一·接口验证（用户硬规则，全体系生效）**：验证一律通过接口——三出口：① curl 打 HTTP 端点（业务/管理/actuator）；② grep 应用日志结构化行；③ 查 `/actuator/metrics` 指标。**JUnit/Mockito/ArchUnit 等单元测试不作为验证手段**（不写 mvn test 验证步骤）；"内部状态看不到"的能力先给接口可观察出口（查询端点/日志行/指标）再验证；依赖规则等静态纪律放验收清单作人工核对项。
  5. **铁律八·代码定位与改动点标注（全体系生效）**：**每个代码块前必须标注该代码归属的完整文件路径**（如 `demo/demo05/platform/service/ChatService.java`）；**增量修改一律给"整方法/整类"完整代码整段替换**（≤50 行禁碎片插入式写法）；替换块内**每个改动点加行内注释**——新增行标 `// ★ 本步新增：...`、修改行标 `// ★ 本步修改：原为 xxx`、删除的行在方法 javadoc 或块前文字说明。仅当超 50 行才允许「改前→改后」对照，且必须引用真实存在的相邻代码行做定位锚——**禁止用省略号/位置描述指代代码**（如"`chat(...)` 内、`.system(...)` 之后插一行"式写法）。
      **★ 三态判据（标注口径）**：凡相对读者落盘基线**行为发生变化**的代码行即改动点——"基线" = 读者当前盘上、本篇该代码块**上一步**已落地的形态，只看相对上一步的差，不看作项目级 full-history diff。改动点无论 import/字段/构造参数，还是**方法体内的语句**（验签对象迁移、计数标签更换、既有类增量新方法），都标 `★ 本步新增/修改`。**豁免（窄）**：只有本步才首次登场的**绿地类**整体免标（整块皆新，"为什么造"由三问承担）；反复重印的**逐字不变**骨架行、纯搬迁字节不变的逻辑不标。**判定海拔要落到方法体内**，不止 import/字段/签名。
      **★ 标注覆盖面铁律**：改动点标注是读者抄代码的唯一导航，本步相对上一步变化的代码行**必须逐行带 ★，一个不许省**——省一处 = 读者照抄改错/漏改一处。**四类必须标全**：① import 行（每个新增单独带 ★，不许共用一句注释）；② 字段与构造参数（含为容纳新依赖而变的构造器签名）；③ 方法体内语句；④ **既有类上增量追加的新方法/整段分支**（最常漏）。★ 只管"改哪儿"不承担"为什么"——带 ★ 的行照样需要教学注释，两者同行并存；绿地类免标 ≠ 免注释。
  5.1 **★ 代码注释充实铁律（全体系生效）**：学习文档的代码注释**一定不能少**——读者靠注释理解代码，不是反推意图。与 ★ 标注分工：★ 管"改哪儿"，本条管"为什么"，并存互不替代，不许因标 ★ 就省解释。
      **密度**：每个 java 代码块注释行（`//` 行注释 + javadoc）占比 **≥25%**（理想 30% 上下）。**注释什么（拦得住初学者提问的四类）**：① 业务/语义（"为什么返回这一页而不是全部"）；② WebFlux/Reactor 反直觉点（`Mono.defer` 为什么必要、`subscribeOn(boundedElastic)` 为什么不加会阻塞 EventLoop、类型见证为什么非写不可）；③ 框架机制（advisor 为什么必须显式挂、`@JsonTypeInfo` 的 type 字段从哪来）；④ 取舍与替代（"此处用 ConcurrentHashMap 而非 HashMap，因为…"）。
      **风格纪律**：写为什么，不写是什么（`// 递增计数` 是噪音，`// 会话级计数：断线恢复的重放坐标靠它跨轮连续` 才合格）；密集处优先行尾对齐注释；javadoc 只写语义与约定不复述方法名。**豁免**：`package`/`import` 区不注释；逐字不变骨架行只在首次出现处注释；yaml/pom 每一行同样按"为什么这么配"给注释。
  6. **铁律五执行强化（2026-09-05 用户要求）**："提前创建"（代码/类出现在被使用之前，哪怕在本篇后文）同视为违反铁律五——读者顺序阅读时遇到暂不消费的代码即被打断；整改时逐篇按阅读顺序核对每个新类"本步是否立即被消费"。
  7. **铁律九·目录说明（全体系生效）**：每次展示目录/包结构，**每个目录必须带一句话用途说明**，禁止光秃秃目录树。目录树下必须列出该目录涉及的真实 java 类名（`#` 注释带出），判据：树上每个文件都须在正文真实出现（本步/前文已有，或注明未来步纲要）。首选**模块终态目录树**（一模块一棵）：目录行注释 = 层级（第一层固定后缀/第二层语义域/公共目录）+ 一句话角色；文件行注释 = 引入步骤 + 演化轨迹 + 一句话职责（如 `LlmGatewayService.java  步骤 2 骨架 → 3/4/6/7 增量演化（整方法替换）`）。**tree 树形语法**：标准 `tree` 命令缩进（`├──`/`└──` 连序正确），同一节点独立占一行、同级并列，行尾 `#` 注释。**三类写法明令禁止**：① 目录末 `/` + 文件全路径压成单行走格；② 目录行注释里内联塞多个类名当文件清单——文件必须脱出为独立行；③ 用 `/` 表示无层级的"目录·文件"黏连。
  8. **禁止代码中出现任何手写 JSON 字符串（2026-09-05 用户裁定，全体系生效，无例外）**：JSON Schema、工具入参、返回值、配置载荷、错误/提示文案等一律**record 实体 + Jackson（ObjectMapper）序列化/反序列化**；文案中需要说明 JSON 形态时用**文字描述字段结构**（或引用 GET /tools 的 inputSchema），不写 JSON 字面量；跨包/跨进程的**线格式字段**（如 `ToolSpec.inputSchema`、`ToolDefinition.inputSchema()`）仍由 record 序列化产出字符串——线格式不变，生成方式变；curl 测试命令中的 JSON 字面量不是代码，不受此限。
  8.1 **★ Java 可见性与文件布局铁律（全体系生效）**：跨包被消费的契约/实体类，**每个 public 顶层类型一个文件**——Java 硬规则：一个 `.java` 最多一个 public 顶层类型且文件名逐字同名。**禁止**"sealed 接口 + 若干 public record 同文件收口"（编译不过，读者照抄必卡）；record 降包私有能编译但**跨包不可见**（消费方报"找不到符号"，像包不存在实为可见性）。sealed 契约标准形态 = **接口一个文件（只放 `@JsonTypeInfo`/`@JsonSubTypes` + `permits` + 公共字段方法）+ 每个实现 record 一个文件**；扩员 = 新建 record 文件 + permits 加名 + `@JsonSubTypes` 加行。同理适用于任何跨包共享 DTO/实体；单文件收口唯一出路是 public 静态工厂门面，但默认不选（每加类型要补工厂方法，同步成本更高）。**文档纪律**：跨包消费的类**逐类标注所在文件路径**，首次出现处说明"为什么它自己一个文件"（读者最易在此卡住且 IDE 报错有误导性）。
  9. **铁律七·跨篇账本**：每项目 00 篇维护「代码引入时间表」（类/能力在哪篇哪步引入、哪里使用、哪里验证）；任何篇不得提前引入后续篇目的类；改任何一篇前先对表。
      **★ 重印上游类的逐行比对纪律**：凡本篇代码块出现**上游篇已建过的类**（整类替换块重印/复盘节选/跨篇引用），必须逐个方法比对**上游篇终态**（实伤例：重印丢 `.system(PRETRIAL_SYSTEM)` 行、`validate` 被误改 private——前者红线提示词静默消失，后者上游端点照抄编译不过）。**判据**：差异要么是**有意的增量**（带 ★ 标注并说明为什么），要么是**缺陷**（当场修正——"技术层零回退"保护内容不丢，不保护错误不改）。

  **三、全文件夹视角**：整改/写作任何一篇前，先看该项目整体目录与前后篇衔接（前篇终态 = 本篇前置条件）；跨篇锚点随重排同步更新，禁止悬空引用。

  **四、断点续做协议（会话经常中断，必须可恢复）**：任务进度只记在 **PLAN.md「全项目步骤流整改」进度表**（项目级状态 + 篇级清单 + 续做入口）；**git 提交遵守「★ 批量提交律」（质量标准节，禁止每篇一提）**；新会话恢复任务时，先读 PLAN.md 进度表找到首个未完成项，再读该项目 00 篇与 01 篇（样板），即可无缝接续——不依赖对话历史。

  **样板**：`docs/项目/05-对话机器人平台/`（00 §3.1/§8 账本 + 01 篇步骤流样板 + 02-12 步骤流终态）。整改任何项目前先通读 05 的 00 篇 §8 与 01 篇。

- **按企业真实演进节奏迭代**：单体 → 模块化 → 服务拆分 → 控制面建设 → 治理能力 → 高可用，每个迭代篇必须回答四问——新增了什么需求、影响了哪些模块、架构如何演进、上一版本的痛点是什么
- **每个迭代篇含量化验收标准**：性能指标、可靠性指标、成本指标或安全指标中至少一项可度量
- **企业级架构能力必须作为迭代里程碑落地**（不是文末展望）：微服务拆分、管控分离、多租户、灰度发布、HITL、可观测、成本治理中至少 3 项在迭代中真正实现，并标注对应教程锚点
- **每个项目绑定 1 个主架构主题**：对话机器人平台=拆分+管控分离、金融=HITL+合规审计、SaaS=多租户+灰度+驻留、安全网关=供应链+零信任、AIOps=可观测+HITL+长任务、数据平台=数据权限+成本+SQL安全、工业=边缘+多模态+时序、研发效能=多Agent+工作流+评估、事件溯源运行时=事件溯源会话日志+能力缝+工具管线+管控分离——九个大型项目合起来覆盖全部企业级与进阶主题
- **含"演进决策记录"**：每次架构演进以 ADR 风格记录决策上下文、备选方案、取舍理由（方法论见教程 21-架构决策与工程方法论）

### 编写顺序 vs 学习顺序（两者相反，不可混淆）

**编写顺序**：教程（主线+下钻专篇）→ 项目（覆盖教程知识点）→ 前沿（扩展）
**学习顺序**：项目（实践先行）→ 教程（遇到阻塞点查对应教材；下钻专篇按主题夹深入）

这意味着：
- 项目文档中必须在关键位置标注 `[教程 XX-XXX]` 引用，指向读者实践受阻时该看的教材篇目
- 教程主线文档中必须在相关位置标注 `[教程 主题夹/篇名]` 引用，指向读者深入受阻时该看的下钻专篇（原附录篇目已并入主题夹）
- 主题夹是主线的"下钻层"，不是独立知识体系——下钻篇必须有对应的主线篇锚点（如 15-架构师进阶的下钻篇锚定其主线篇）

## 质量标准

- **★ 最高优先级（2026-09-13 用户指令）**：本体系一切工作的准绳是**读者的学习体验**——读者能否以合适的节奏读懂文档、合理地学到对应知识点，优先级高于"把文档写完/把项目做完"。凡与完稿效率冲突时，以读者为准：用到什么引入什么（铁律五同样适用于契约与讲解）、每步立即看到表现、不预铺不被消费的内容、不让任何主题打断当前学习主线。
- **★ 读者画像裁定（2026-10-15 用户指令）：文档读者是初学者，措辞与结构按初学者节奏组织**："面向中高级开发者"旧口径由本条取代——目标深度不变（架构师水位），路径从 0 铺起。执行判据：① 术语首现必带白话同位语或一句白话定义（S01 术语律全量执行）；② 概念引入顺序 = 先"是什么/像什么"再"怎么做"再"为什么"（思路先行）；③ 每个大节末一问自查（S16）、✅ 验证块前场景句（S09）；④ 类比密度 ≥2 处/篇并登记 WRITING-STYLE §5。改版只动叙述层、技术层零回退（对齐生动教学规范）。
- **★ 样例先行律（2026-11-07 用户裁定，教程/教材型文档生效；条文真源 = WRITING-STYLE.md S30）**：组织顺序 = **代码样例/真实现象先走，知识点从样例中引出**——读者先看到"做了什么、看到什么"，再学"为什么/规格/边界"。用户原话："教学文档是通过 demo 实践然后代入知识点的，通过对 demo 的不断深入不断深入知识点……你这上来就是知识点，你让读者怎么理解"。执行要点：
  - **贯穿 demo 主线**：大主题用 demo 层层加深组织全篇，知识点跟着 demo 阶梯上升，一个 demo 只做一件事、demo 与 demo 边界清晰
  - **概念铺垫最小化**：压缩为"看懂 demo 的最小集"，且在 demo 语境里引入（角色/名词标明"在 demo 里是谁"）；禁止无 demo 语境的纯概念铺陈开篇
  - **判据**：逐大节首屏检查——出现纯讲解段即违规，必须是"可动手的东西"（代码/配置/命令 + 预期现象）；协议/规范类内容可拿真实交互当样例（如握手报文逐字段走读）
  - **demo 代码零省略（2026-11-07 用户裁定）**：demo/样例代码块逐行完整可编译——import 齐、类/方法完整闭合、无 `...`/"省略"/"其余同上"式占位；篇幅超限时拆步给（每步仍完整），不靠省略压篇幅；引用读者自有业务类时，注释用文字给最小形态说明（样板修正案例：10-MCP协议 §4.4 的 ErrorSemanticsTools 曾缺类闭合括号与 refundService 字段声明，照抄不可编译，已补全）
  - **首个 demo = 空项目起步包（2026-11-07 用户裁定加严）**：每篇教程的最基础 demo 按"读者手里只有一个空目录"给全——pom.xml 全文（parent/BOM/依赖/build 逐行带注释）、启动类全文（package/import/main 一个不缺）、application.yml 全文、目录结构树，一行都不准省略；后续 demo 才走增量演化（样板 = 10-MCP协议 §2.1 的 mcp-client-demo 三文件空项目包）
  - **知识点零损失**：重排只动组织层，规格表/实证结论/代码/图全保留
  - **样板** = 教程 05 夹 10-MCP协议 2026-11-07 重写版（四 demo 主线：第一次连接 → 接入 ChatClient → 自建 Server → 企业级对接）
  - **边界**：项目篇铁律六步骤流本身即样例驱动的工程化形态，不受本条重排；WRITING-STYLE S26 管开篇章可开工性，本条管全篇知识单元的样例/知识点顺序
- **★ 企业级场景补充与 testNN 基础 demo 律（2026-11-10 用户裁定，教程各夹补充"企业级应用场景"时生效；样板 = 教程 03 夹 9 篇 2026-11-10 批次，规则要点全录以便任何人拉取后照此续做）**：
  - **归置**：场景是既有篇的补充 → 逐篇补进正文，禁止新建文件；节名「企业级应用场景」，插在该篇「总结」或「适用/不适用场景」节之前；插入必顺移后续节号并同步**全部**节号引用（含跨篇）——插入点先查外部引用面：被外部引用的节不得重编号，插到它之后
  - **形态**：场景速查总表（按行业分组，枚举→表格，每行 = 现场/卡点/落点）+ 3-4 个重点场景展开（业务现场/痛点/落点/设计要点）+ 大节末一问自查；与本篇「适用/不适用场景」节分工——那边是选型判断题，本节是行业现场题
  - **demo 形态（用户原话"就像是 test06 这种的"）**：每个重点场景配一个**自包含基础 demo**——`test.testNN` 小工程（包根 `test.testNN` / 启动类 `ApplicationTestNN` + `setAdditionalProfiles` / 路由前缀 `/testNN/**` / profile 与 `application-testNN.yaml` 逐字自洽），**不是项目级复杂代码**，curl/控制台给预期输出原文；yaml 全文给出——本仓全家桶 pom 必须带 `autoconfigure.exclude` 清单关掉无关自动配置（唯一例外：demo 本身用 Redis 等组件时对应自动配置不排除），**端口一律写 `server.port: 0` 由系统随机分配（2026-11-14 用户裁决：测试脚本/ demo 工程禁止使用 8081）**，启动日志 `Netty started on port <端口>` 取实际端口，curl 里用该数字并在正文说明怎么取——同一台机器可同时跑多个 demo 工程互不抢端口；工程号逐夹顺延分配（03 夹 = test31-39）并登记 PLAN.md，用户可改、自洽不能破
  - **隔离与增减纪律（用户裁定，四条都硬）**：① 知识点只增不减——改写场景段时既有判据/锚点/一问自查逐项保留；② demo 与文档互相隔离——禁止引用读者仓库已有文件（如"照抄你 xxx.yaml"）、禁止"已在 xx 文档/代码中""此处省略"式表述，每个 demo 照抄即可独立运行；③ 验证可走控制台时用 ApplicationRunner/常驻订阅，多端语义（Sinks 广播等）用双终端 curl；④ 场景锚定本篇已讲过的技术点（**零新 API 主张**），确需本篇未覆盖的操作符/方法先对本地仓库 jar javap 实证并在首次出现处给一行规格
- **★ 图主文辅规范（2026-10-31 用户裁定并三次澄清，25 夹推开中）**：教程知识点用 **mermaid 图或表格结合样例**说明——**验收目标 = 只通过对应的核心呈现（图或表）就能完全掌握该知识点**；文档构成 = **核心呈现为知识点的主体**（样例原文写进图节点或表格单元格）、**文字只是补充**。三条形态判据：① **形态跟随知识点结构走，禁止硬凑 mermaid**——枚举/对照/规格/清单 → 表格；纯序列 → 编号列表；② **时序图是最优形态**——知识点有过程性（决策、交互、生命周期、往返）一律优先时序化（alt/opt 片段表达分支），**流程图只用于说明结构**（分层/组成/依赖，与「Mermaid 图型选择总则」业务流程优先时序图同源）；③ **知识点密度不减**——图/表是呈现升级不是内容删减，整改前后知识点清单必须对账（类比/反例/边界/官方口径逐项保留）。教学辅助层（定位块/规格来源/验证清单/自测）保留。执行判据：每张核心图表闭卷自问"只看它，能否说出这个知识点是什么、怎么做、错在哪"。样板 = 教程 25 夹 01 篇（2026-10-31 批次八；终版 5 图全时序 + 5 表）；**其余篇推开以用户验收 01 样板为前提**。
- **★ 生动教学型行文规范（2026-09-27 用户裁定，全 docs 生效；条文真源 = 仓库根 `WRITING-STYLE.md`（S01-S30 + 篇型模板 + 自检 25 项），行文任务按头部路由表读它）**：针对两大痛点——叙述冰冷初学者难学会、注意力断掉草草结束（认知科学依据见 WRITING-STYLE §6.4）。改版**只动叙述层、技术层零回退**（代码块/curl/★标注/注释密度/ADR 卡/量化验收原样）。豁免：默写手册/ADR 决策卡/验收表等工程工件零撒糖仅保留术语律。**冲突声明：与任何技术铁律冲突时铁律优先；与完稿效率冲突时读者体验优先（对齐最高优先级指令）。**
- **★ 长文本结构化呈现律（2026-10-31 用户裁定，全 docs + 仓库根临时学习文档生效）**：用户原话——"一般高亮、mermaid 图、table、有序表和无序表这些格式化的文本，让用户看起来更容易理解"；"大批量没有任何 md 格式的文本是禁止的"。**为什么**：连续无格式文字读者跳读、关键判据被埋没——内容再对，读者拿不到就等于没写。**判据**（三者同时满足即须改写，缺一可保留）：① **成段叙述**：一个段落块承载 ≥2 个并列要点或一条"条件→后果"链；② **内部有结构却被写成散文**：对照关系、字段清单、判据/症状/对策、多条经验并列；③ **超过扫读长度**：无格式正文块单块 >260 字（制图/制表优于拆段）。**改写阶梯**（按顺序取第一个成立的）：并列对照/多字段 → **表格**；有先后/多步 → **有序列表**；并列要点/禁忌项 → **无序列表**（加粗首词作锚点）；多角色交互 → **Mermaid 时序图**（走图规范）；单条判据/红线 → **加粗关键词**（句内强调用 `**`，一个段落 ≤2 处；`==高亮==` 需 Typora 开高亮支持，仅在用户点名时用）；纯流水叙述且不可拆 → 拆成 2-3 个短段，每段首句加粗作主题句。**高亮≠装饰**：只标"读者必须记住的判据"，不标过渡词、不复述标题。**边界**：① 工程工件（代码块/curl 输出/验收清单/ADR 卡）按原形态，表格与列表**不替代**代码块与预期输出原文；② 列表 ≤7 项未分组、表格 ≤5 列、标题最深 h4（排版配额向 `md-style` skill 对齐）；③ 拆成结构化时**只动呈现层、技术层零回退**——术语、命令、出处引用、★标注、步骤号逐字保留；④ 不做为格式化而格式化：一句话说清的关系不拆表、单步流程不画图（对齐 Mermaid 硬闸门）。**执行**：新建内容落笔即按此律组织；整改既有篇时以本律扫描长段块，与结构自检同批跑。
- **★ 文档结构完整性自检铁律（2026-09-13 立；2026-10-03 补第 ⑤ 判据与锚点纪律）**：任何对文档的大改（尤其**批量删除/替换/插入整段内容**）后，必须跑结构自检，且**删除必须按围栏成对**——只删代码块内容、留下孤立 ` ``` ` 是"最难肉眼发现"的损坏（Markdown 照常渲染，只是渲染结果错位，如后续标题被吞进代码块）。自检五判据：① 每篇 ` ``` ` 围栏配对（奇数即未闭合）；② 代码块内不得出现 Markdown 结构（`##` 标题/独立 `**加粗**`/表格行/`> ` 引用——块内 `#` 注释属正常，不算）；③ 表格列数逐行一致；④ 步骤编号连续无跳号；⑤ **Setext 误伤**——正文行紧邻 `---`/`===`（中间无空行）会被 Markdown 解析成**一级/二级标题**，读者看到的是大号粗体（`**加粗行**` 同样会被吃掉，判据不能因它以 `*` 开头就放过）。脚本：`python3 scripts/check-md-structure.py --dir docs/项目/<项目目录>`，0 发现才交付（与 mermaid audit 并列的必跑项；注：`scripts/` 目录受 .gitignore 约定不入库，脚本按现有 `check-mermaid-audit.py` 同规格落盘于本地工作副本）。
  - **★ 插入内容的锚点纪律（2026-10-03 实伤沉淀，01 篇插图误伤 4 处）**：往既有文档**插入**整块内容时，锚点若取 `\n---\n### 标题`，`doc[:i]` 会**吃掉正文行与 `---` 之间的空行**，把插入点前那一行（如"失败排查：…"）变成 Setext 标题——症状是**整行变大号粗体**。**正确做法**：插入块自带前导空行（`'\n---\n…'`），或把空行一并纳入锚点（`doc.index('\n\n---\n…')`）；插入后必跑结构自检。
  - **★ 排查教训**：用户报"某几个字显示得特别大"时，要检查它与相邻结构的关系（如与 `---` 的邻接），不要只盯字面标记——只改字面会连改几轮不中。
- **★ 批量提交律（2026-11-07 用户裁定，全 docs 任务生效）**：**禁止频繁提交 git**——不要每完成一篇/一小批就 commit；**大量文档做完后统一一次提交**（或按用户指定的批次节点提交）。进度恢复不依赖提交粒度，靠 PLAN.md 进度表（见断点续做协议）。commit message 仍按既有前缀规范（如 `项目XX步骤流：`），描述该批次整体范围。

- **★ 大批量整改方法论（临时文档替换制，2026-09-28 用户指令；整段位移/代码块跨步挪动/结构性重排类大批量整改适用）**：禁止在原文档上逐处 Edit 做结构性重排——中途会留下格式裂缝（围栏不配对/标题错位/衔接断层），且中途失败后原文档处于半新半旧的损坏状态。一律三步：① 整改后的完整内容写**临时文档**（原文档不动作兜底）；② 核对临时文档无误后整体替换原文档（删旧+改名，或直接覆盖）；③ 替换后跑结构自检 0 发现。**判据**：整改跨越片段多于零星几处（结构性重排而非局部修补）→ 走临时文档替换；零星几处 → 直接 Edit。与上面结构自检铁律配套（替换后自检是第 ③ 步）。

- **★ 实践课·可见输出铁律（2026-10-03 用户裁定，原"附录实践篇"；2026-10-14 板块合并后口径 = 教程内实践课夹适用：04-Reactor响应式实操 / 06-RedisReactive技术 / 08-SpringSecurity工程 / 09-SpringBoot-SDK开发 及后续新增的 JUnit 形态夹；样板 = `教程/08-SpringSecurity工程/`（用户实码 `test/test20/` 为形态参考））**：用户要求：每一步都看到结果才能继续学下去。实践课篇（"技术专题"型）的代码**不写成独立 `main` 程序、也不写成 Spring Boot 工程 + curl**，一律写成 **`src/test/java/test/testNN/` 下的 JUnit 测试类**——用户点绿三角即跑、控制台即见结果。
  - **形态基线（照抄 `test/test20/`）**：类上 `@SpringBootTest` + `@ActiveProfiles("testNN")` + `@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)`；**构造器注入**依赖（不用 `@Autowired` 字段）；启动类 `ApplicationTestNN.java` 放 `test.testNN` 包根；profiles 配置 `src/test/resources/application-testNN.yaml`（照 `application-test20/26.yaml` 的 `autoconfigure.exclude` 写法——关掉 DataSource 等与本专题无关的自动配置，否则上下文起不来）。
  - **"看到结果"的三条硬要求**：① **每个知识点一个 `@Test` 方法**，方法名 `test01`/`test02`… 与正文步骤一一对应；② **每步必须给"跑哪个方法 + 预期控制台输出原文"**（照抄级：输出是文档给的原文，不是"大概会打印…"）；③ **打印要打在信息上，不打对象哈希**——`System.out.println(key)` 打出 `SecretKeySpec@fa7757e6` 是无信息噪音，必须打成 `密钥长度 = 30 字节` / `密钥的 hex = 6d79...` 这类**能直接看懂的值**。
  - **与铁律六之一的分工（不冲突，别搞混）**：**项目篇**验证走接口（curl / 日志 / actuator，禁 JUnit）——因为项目篇学的是"真实服务怎么对外表现"；**实践课篇**验证走 JUnit 控制台——因为实践课学的是"这门技术本身怎么工作"。**判据**：读者要看的若是"HTTP 表现"（状态码/响应体/SSE 帧）→ 接口验证；若是"这段 API 返回什么、这个参数改了会怎样"→ JUnit 直看返回值。
  - **例外（须显式声明）**：篇内核心是"过滤器链是否拦截""HTTP 状态码"时（如安全链 401/403、JWKS 拉取），用 `WebTestClient` 写 @Test 打印响应状态与 body（仍是 JUnit、仍有可见输出）；无法在 JUnit 内表达时才退回"起服务 + curl"，并在篇首说明为何切换。
  - **写作副作用（必须一并做）**：凡改用 JUnit 形态的篇，**正文的命令行演示若只是"看效果"可保留（如 00 篇的 base64/HMAC 手工体验），但凡涉及代码的都改 testNN 跑法**；篇首"怎么看到结果"块须说明跑法（IDE 绿三角 / `mvn test -Dtest='test.testNN.test.TestNN#test01'`）与看输出的位置。

- **★ 教材元素律（2026-09-29 用户裁定："你懂什么是教材吗——这个东西是什么，参数有哪些，参数是什么意思，参数类型是哪些，有什么作用，基础案例和经典案例……所有的场景，一个教材该有的元素很多很多"——原一句抽象要求不可执行，升级为可检验元素清单）**：教程篇 = 教科书形态（Diátaxis 三象限合一：tutorial 学案例 + explanation 讲解 + reference 规格参考），每个知识点配齐**六层元素**。**执行判据 = 挂接制，禁止每篇机械堆满**——篇内出现了什么，什么就配齐：
  1. **概念定义层**："X 是什么"一句话定义 + 解决什么问题（动机）+ 易混概念辨析（X 不是什么 / 与相邻概念的边界）
  2. **规格参考层（最大缺口，用户点名"参数有哪些/什么意思/什么类型/有什么作用"）**：凡正文使用某 API 方法/注解/配置键，**首次出现处必须给完整规格**——① 完整签名（含重载变体清单与差异）；② 参数表（参数名/类型/必填性/默认值/含义/约束，逐参数一行表格）；③ 返回值（类型+语义+空值情况）；④ 异常与错误（抛什么/何时触发/怎么处理）；⑤ 注解**全部属性**（禁止只讲常用属性——如 `@ToolParam` 只有 `required()`/`description()` 两个就必须两个都上表，`@Tool` 的 `name()` 不许漏）；⑥ 配置键表（键/类型/默认值/作用）。**规格表全部以铁律 0 javap 本地实证为准——参数表恰是铁律 0 最易被"凭记忆补参数"绕过处，违者按铁律 0 论处**
  3. **案例阶梯层（用户点名"基础案例和经典案例"）**：核心知识点至少两级——**基础案例**（最小可独立运行，紧跟概念给，先建立直觉）→ **经典案例**（企业级真实形态：异常处理/边界条件/组件配合）；常用参数组合与用法变体用案例覆盖到"所有场景"；禁止只有"完整示例"单档
  4. **原理机制层**：底层怎么实现 + 生命周期/执行时序
  5. **场景边界层**：适用/不适用（既有铁律 100% 已达标）+ 常见误区与反模式 + 最佳实践+ 为什么不选替代方案（与 WRITING-STYLE S28 决策三问同点合并写，不重复两套）+ 版本差异（同名 API 跨版本演变）
  6. **学习辅助层**：篇末小结 + 合上书自测 3-5 问（S16/S17 已有条文，本律收口）
  - **分档**：教程主线篇六层全适用（规格层按挂接判据）；**参考基准夹（教程 23-SpringAI2-API基准）规格层升格为主形态**（凡讲 API/类必先有完整规格表，概念解释按需）；项目篇已有铁律六步骤流**不受本律重排**，但引入新 API 同样挂接规格参考
  - **分工**：本律管内容完整性（该有什么元素）；WRITING-STYLE.md **S29 教材元素呈现律**管呈现（放哪/什么形态/怎么与节拍共存）；冲突时本律优先
- **项目——企业级演进**：从最小可运行 demo 起步，按企业真实需求迭代。每次迭代明确说明：新增了什么需求、影响了哪些模块、架构如何演进、之前版本的痛点是什么。**禁止一上来就给最终版代码**
- **项目——代码不落地**：项目文档中讲解代码设计、架构决策、关键代码片段，但**不生成 .java 文件**。用户需要手写代码来学习
- **演进结构**：教程按知识体系线性编号；**每个项目内部**按迭代版本递进（00-最小demo → 01-第一次迭代 → 02-第二次迭代...），但项目之间完全独立
- **Mermaid 图表（强制）**：所有图表必须使用 Mermaid 语法——架构图、流程图、时序图、状态机、ER 图、甘特图等。**绝对禁止使用任何形式的文本流程图、ASCII 字符画、箭头拼图**（如 `┌──→`、`|==>`、`[XXX]-->` 等）。只要内容需要可视化表达，就必须用 Mermaid。篇内图量按「★图主文辅规范」的形态判据执行（时序图最优/流程图仅结构/枚举对照用表）——**不再机械要求每篇 2 图**：枚举清单型知识点用表格承载即为合规呈现，禁止为凑图量硬画（2026-10-31 用户裁定，25 夹已全夹按此收官）
- **Mermaid 图型选择总则（强制，2026-10-28 用户裁定，全体系生效）**：**业务流程优先时序图，结构表达才用流程图**——判据是读者要看"过程"还是"结构"：内容为一次调用/请求怎么走（组件/角色间有调用、往返、先后因果——谁调谁、传什么、回什么）→ 首选 `sequenceDiagram`（时间纵向、参与者横向排开，跨角色流程比把时间压进箭头的 flowchart 可读）；内容为系统/模块长什么结构（分层、组件依赖、组成关系、非时间性分支决策、数据管道）→ 才用 `flowchart`。纯单主体无交互的步骤序列不在此限，仍按「流程图硬闸门」走编号列表/表格。
- **流程图硬闸门（强制）**：禁止"光杆子链"——一条线串到底、无分支无对比的 flowchart = "列表换个框"，零信息增益。选中 flowchart 前强制检查：纯先后顺序 → 编号列表/表格；节点是"状态" → stateDiagram-v2；多角色交互 → sequenceDiagram；只有 `{ }` 判断 / ≥2 平行支路 / 分层 subgraph / 数据管道（异构节点+产物流边）才允许 flowchart。**★ timeline 图全面禁用（2026-10-15 用户指令：用户阅读工具解析不了 timeline）——版本演进路线（V1→VN）用表格/编号列表/带阶段分层的 flowchart，不画 timeline**
- **Mermaid 禁单线图（强制，2026-10-25 用户裁定，全体系生效）**：**禁止"一条线"的 mermaid 图**——单线图信息密度几乎为零。判据：一张 flowchart/graph 里每个节点出度 ≤1 且入度 ≤1（没有分叉、没有汇聚、没有回边），即判为单线图；只有两个节点的 `A→B` 更是零信息。处置：纯先后顺序一律改编号列表/表格/文字；需要展示流程时用多参与者时序图（时序图不受本限）；确属数据管道且边上承载"产物形态"等真实信息才可保留，并在图下说明为什么不用表格。存量文档逐步整改，新写文档一律遵守
- **Mermaid 子图与标签语法（强制）**：子图标题用方括号 `subgraph id["标题"]`，**禁止** `subgraph id{"标题"}`（菱形，Mermaid 11.13.0 解析失败）；标签引号必须成对闭合、定界符匹配（禁止 `A("[x]"]` 这种开头 `(` 结尾 `]` 的不匹配写法）
- **Mermaid 单图单子图（强制，2026-10-25 用户裁定，全体系生效；2026-10-26 用户二次澄清细化；2026-10-28 升格"一框一图"总口径）**：**一个 ```mermaid 代码块 = 一张图**——禁止在一个代码框里放多张图：两张图连写、或把多段独立业务流程/多张时序图/多个流程图拼进同一块，时序图与流程图同限；**块内也禁止出现多个 `subgraph`**——同一块里出现第二个子图即违规。需要表达多个分组/对照/阶段时，拆成多个独立代码块按语义顺序展示（对比类先讲"没有它"、再讲"有了它"），**每个图下面必须跟一句或几句说明**（这张图讲什么、看完应得出什么结论），禁止拆完只剩图没有文字。判据：一个块里 subgraph 出现次数 ≥ 2 即不合格。本规则覆盖全部图型与场景（含全景三图），存量文档逐步整改，新写文档一律遵守。**★ 2026-10-26 用户二次澄清（推翻"合并分色"式整改，返工口径）**："拆分" = **每个组一个独立的 mermaid 代码块**（组内结构自足成图；组间关系用锚点节点在相邻块重复出现、或写进说明文字衔接）——**禁止把多个 subgraph 的内容合并/平铺成一张用颜色区分分组的大图**（合并大图又宽又挤、字号变小，违背"宽度固定、字要大"的降宽初衷）；分层架构图同样按层拆块，层间调用关系写进各块说明。
- **Mermaid 连接线一律曲线（强制，2026-10-11 用户裁定；同日实测修订）**：所有 Mermaid 图的连接线渲染一律为曲线，禁止折线——不得在任何图的 init/配置中设置 `"flowchart": {"curve": "linear"}` / `step` 等折线样式；**2026-10-11 实测：依赖「默认即为曲线」曾渲染出折线，凡 flowchart 图块必须在图的第一行显式声明 `%%{init: {"flowchart": {"curve": "basis"}}}%%`**。flowchart / sequenceDiagram / stateDiagram 等全部图型、全景三图同样适用。
- **Mermaid 流程图方向优先 LR（2026-10-25 用户裁定）**：能用 `graph LR` / `flowchart LR` 就不写 `graph TB` / `flowchart TB`——纵向图需要滚动才能看全。节点多导致 LR 变成超宽横条时，优先拆成多张 LR 图；只有"自顶向下的分层/因果链"语义强、且 LR 明显更差时，才保留 TB（全景三图的数据流转因果图属此例外）。改动按图判断，禁止盲目全库替换方向。
- **Mermaid 校验禁用浏览器（2026-10-25 用户裁定）**：不准用浏览器/Playwright 渲染校验 Mermaid（太慢、太耗 token）。校验一律用 `scripts/check-mermaid-audit.py` + 本地 mermaid 11.13.0 的 `mermaid.parse`（`/tmp/mermaid-check/validate.mjs`）；宽度靠减少同层节点数/拆图控制，不靠浏览器量尺寸。
- **★ 全景三图规范（强制，2026-10-02 用户多轮裁定 + 逐轮实测沉淀；2026-10-03 项目 05 01–12 篇图③ 全量落地后由"双图"升格为"三图"；样板 = 项目 05 的 `01-最小Demo搭建.md §1.4`，02-14 篇沿用此口径）**：项目篇每篇必须配三张全景图，答读者开工前最想先知道的三件事，且**放在开篇定位节**（后文全在填这三张图）——**① 接口时序图**（`sequenceDiagram`：本文全部接口、入参、出参、与哪些组件交互、什么顺序）；**② 数据流转因果图**（`flowchart TB`：数据在服务内部与服务之间怎么流转、每一跳传什么）；**③ 单次请求全流程数据图**（拿**一条真实 curl** 走完全程——从入口 controller 进去、一个个方法下来，每个方法进去什么、出来什么全用同一次请求的真实值，直到终端逐帧打印；**上段装配期**（浅灰大框，启动时一次性）+ **下段运行期**；起点/终点用圆角节点写**终端原文**（curl 原文 / 屏幕上的 data 行）；**节点五条写法**：`站号 标记 类名`首行 + 方法签名另起一行、去回共用一根 `<-->` 边写「去 ⟶ … 回 ⟵ …」、链式调用一行一个方法、`~~~` 只串**同层且互不连接**的最短链、节点内不留"回："（回的内容一律回边标签）；**标记**：✍ 你要手写 / 🔌 你接线 / ⚙ 框架内部；**底色**：🟩 手写类 · 🟦 框架类 · 🟪 数据契约 · 🟨 跨进程供应商（或"当前篇主角包"改用一档暖色，同图内不得与供应商撞色）· ⬜ 框架内部与终端 · 浅绿 = 观测/运维出口。**全项目总览版**（复盘篇用）：一条 curl 撞上全部迭代，每跳标 `【N】` = 该能力引入于第 N 篇；**无"一次请求穿过组件"这件事的篇型**（立项篇 / ADR 总集 / 前沿展望）不配。
  - **节点粒度 = 调用粒度**（节点只需要服务名、方法名、入参和返回值；连接线=调用与数据的先后因果）：节点只写 `服务名（类名）<br/>方法名(入参) → 返回值`，HTTP 端点写 `方法 + 路径`；**不写**步骤号、文件路径、注解参数（`@Tool(name=…)`）、配置键值、教学性括注——那些归正文。**每个签名必须回本文代码块逐条核对，禁止凭记忆**。箭头标签同样只写「传什么 · 回什么」。
  - **★ 降宽的物理定律与唯一有效手段**（用户核心诉求是"宽度固定、字要大"）：渲染字号由图固有宽度决定，长宽比只管"要不要滚动"；**撑宽整图的是同一层并排的节点数，不是单个节点的宽度**。故：
    - **主力 = `~~~` 隐形链把「同层且互不连接」的节点竖排成列**（判据：必须同层且互不连接；盲目跨簇串必变宽，只能逐个实测）。
    - **次选 = 改因果边的落点**：节点被"错的邻居"拽偏时，改边指向比硬串 `~~~` 有效。
    - **行宽断行只在自然边界**：` · ` / `；，、：` / 链式 `.`（仅当前一字符是 `)`）/ ` + ` / `（` / `→`；**绝不在标识符、方法签名、文件路径内部断**。`flowchart.wrappingWidth` 提到 300 上下——中文没有空格，自动折行对中文长段无效，压到 100 只会把节点挤成细长条。
    - **无效路径（别再试）**：单纯断行降宽 <5% 且拉高图；加大 `rankSpacing`/`nodeSpacing` 只增面积不降宽；`wrappingWidth:100` 不可用。收益衰减到 ~4% 即停。
  - **★ 三条技术铁律（实测踩坑，违反必错）**：① **Java 泛型 `<>` 一律写数学尖括号 `⟨ ⟩`（U+27E8/27E9）**——`&lt;` 会被当 HTML 标签吞掉（`Map&lt;String&gt;` 渲染成 `Map>`），`&amp;lt;` 在 Markdown 路径下又**多转义一层**（页面原样显示 `&amp;lt;`）。② **连线标签底色**：`edgeLabelBackground:"transparent"` 被 mermaid 解析成 `rgba(0,0,0,0.5)`（越改越黑），正解是 `%%{init:{"themeCSS":".labelBkg{background-color:#ffffff !important;}"}}%%`。③ 标签反复相碰消不掉时，把该边改成**无标签线**（`-.->`）。
  - **★ 适用边界与篇型裁剪（2026-10-03 项目 05 全量落地后补）**：本规范针对**开工篇**——读者要照着写代码、篇内有对外接口与运行时数据流的迭代篇（项目 05 的 01-08、10-12）。**收官/复盘/决策/展望类篇目按篇型裁剪，禁止为配图而编造接口**：① **复盘篇**（09-核心代码讲解）取"**全项目总览**"口径——三张图是前八篇图叠起来的样子（总时序图标出每跳属哪篇、总因果图画全六包、总览版图③ 每跳标 `【N】` 篇号），并额外给全项目端点汇总表；② **决策总集篇**（13-ADR）与**前沿展望篇**（14）**无运行时接口，不配这三张图**——其可视需求由既有图型承担（演进路线表格或阶段分层 flowchart（timeline 已禁用）、`stateDiagram-v2` 决策状态机、总索引图、方向对照表）。判据一句话：**篇内有没有"一次请求穿过组件"这件事**——有则配，无则换成该篇型的图。
- **（已挂起）随步骤生长的接口图**——原规范 = 开工篇每步开头一张「该接口此刻长什么样」的图（图随步骤一版版长、橙色区域块只标本步改动）。2026-10-03 用户「暂时不需要」→ 项目 05 01 篇六张已整体移除，**本条挂起**；用户要求恢复时按原样挂回各步骤开头，完整条文见 git 提交 `4bdad3d`。
- **代码示例**：所有代码基于本项目技术栈（Spring Boot 4.1 / Spring AI 2.0 / WebFlux / Java 21），可编译，有完整 import 语句
- **交叉引用（两层引导）**：
  - 项目 → 教程：项目文档中在关键知识点处标注 `「遇到阻塞？→ [教程 XX-主题夹/篇名 §X]」`，引导读者去查教材
  - 教程主线 → 下钻专篇：教程文档中在需要深入处标注 `「想深入？→ [教程 主题夹/篇名 §X]」`（原附录锚已全数并入教程，格式不变）
  - 引用格式统一为 `[板块 XX-主题夹/篇名 §X]`，如 `[教程 00-Agent基础与核心/03-工具调用 §2]`、`[教程 02-Java21语言基座/02-虚拟线程 §1]`
- **★ 仓库根临时学习/总结文档规范（2026-10-11 用户裁定）**：为用户生成的**仓库根级临时总结/学习类文档**（如 `Demo05-对话机器人平台-架构学习笔记.md`）遵循两条：① **章节标题一律纯数字点分编号**（`1.` / `1.1` / `1.1.1` 按需加深，禁止「一、二、」等中文序数——数字编号便于大纲跳转与文内引用）；② **默认落仓库根**（用户直接取用，不落 /tmp）。此类文档不进 `docs/` 三板块（不属于教程/项目/前沿任何一篇）；Mermaid 全部规范（曲线/子图语法/硬闸门）与「先实证后结论」照常适用。
- **每篇文档结构**：开头 `> **定位**：本文讲什么、读者画像、前置阅读` 引用块 → 正文 → 总结
- **字数要求**：教程每篇 ≥ 3000 字（不含代码），核心架构篇 ≥ 5000 字；项目每次迭代文档 ≥ 2000 字
- **企业级架构深度**：教程和项目必须覆盖以下企业级场景，不能只讲 demo 级用法：
  - 管控分离：Control Plane（配置/治理/编排/策略）与 Data Plane（推理/执行/检索）的架构分离
  - 多微服务拆分：Agent 服务、工具服务、LLM 网关、检索服务独立部署与通信
  - 工具执行可观测：Spring AI 原生 `spring.ai.tool` Observation、Tool Call 链路追踪、参数与结果记录
  - Trace 全链路追踪：ChatClient → ChatModel → Tool → VectorStore 全链路 Span、OpenTelemetry 集成、gen_ai 语义约定
  - 多页面流式响应：跨页面/跨会话的 SSE 连接管理、断线重连、流式中断恢复
  - 历史记录持久化：会话归档、审计日志、对话回放、合规留存
  - 多租户隔离：会话隔离、资源配额、数据隔离、工具权限分级
  - 成本治理：Token 计量（`gen_ai.client.token.usage`）、模型路由降级、预算上限、按租户/用户成本归因
  - Human-in-the-Loop：人工审批触发、危险操作确认、升级机制
  - 灰度发布与版本管理：Prompt 版本控制、模型 A/B 测试、流量切分
- **架构师进阶深度**：除企业级架构外，必须覆盖以下 2026 年架构师必备的进阶能力：
  - 上下文工程：五层拼接策略（System Prompt→工具 Schema→记忆摘要→RAG→用户输入）、上下文压缩、Token 预算分配、KV/Prompt Cache、语义缓存
  - 高级 RAG：GraphRAG（知识图谱多跳推理）、Agentic RAG（Agent 自主决策检索）、混合检索+重排、自适应检索深度
  - Agent 工作流编排：DAG 图编排、条件分支与循环、状态机 vs 工作流选型、Spring AI Alibaba Graph / Koog 集成
  - 自我反思与评估：Reflection 模式、Agent 效果量化评估、在线监控+离线评估闭环
  - 性能优化：批量请求合并、并行工具调用、流式+缓存组合、Token 效率优化
  - 高级记忆架构：三层记忆（短期→长期→外部 RAG）、语义记忆 vs 情景记忆、记忆演化与衰减
  - Agent 安全深度：Prompt 注入分类（直接/间接）、Tool Poisoning、数据泄露防护（DLP）
- **架构师进阶深度 II**（2026 年生产级 Agent 必备）：
  - 长任务持久化与恢复：检查点（Checkpoint）、崩溃后断点恢复、幂等重试、预算控制（最大轮次/Token/时长）、死循环防护
  - 数据飞轮与持续改进：用户反馈采集 → 在线/离线评估 → Prompt/RAG/模型优化 → 灰度发布 → 闭环飞轮；何时微调 vs 优化 Prompt vs 改进 RAG
  - 响应式错误处理：WebFlux 异常传播链（onErrorResume/onErrorMap/retryWhen）、流式中断后的部分结果处理、背压实战、响应式上下文传递
  - Agent 治理与合规：AI 治理框架（NIST AI RMF / EU AI Act）、模型卡片与数据卡片、数据隐私（GDPR / 个人信息保护法）、偏见检测与缓解、行为审计与可解释性
  - 多模型协作与供应策略：模型编排（不同任务用不同模型）、多供应商冗余、API Key 池管理、自建 vs 商用决策框架、边缘部署（Ollama/vLLM 混合编排）

## 硬性规则

1. **限制已解除**（2026-08-13）。允许编写 `docs/` 下的实际文档。用户会在需要时重新开启限制
2. **IMPORTANT** 用户每次补充后，同步更新 CLAUDE.md（行为约束变化）和 PLAN.md（任务/范围变化），保持两者一致
3. **IMPORTANT** docs 顶层只有 `教程/`、`项目/`、`前沿/` 三个子文件夹（2026-10-14 附录 27 夹 176 篇整体并入教程后撤销该板块；教程、项目均可有分类子文件夹，教程 24 夹允许子夹是唯一特例），不按 architecture/patterns/protocol 等主题分目录；同一文件夹下的子文件夹与文件各自从 `00` 计数、序号即学习顺序
4. **IMPORTANT** 所有文件和子文件夹命名格式为 `XX-名称`，XX 两位数字从 `00` 开始，不跳号
5. **IMPORTANT** 项目文档不生成代码文件（.java），只生成 Markdown 文档讲解架构和设计；用户需要手写代码
6. **IMPORTANT** 项目演进从最小 demo 起步，按需求迭代逐步增强——禁止一上来就给最终版架构
7. **IMPORTANT** `docs/项目/` 下的每个子文件夹是一个**互相独立**的完整项目。项目之间严禁交叉引用、严禁互为前置条件、严禁在项目 A 中引用项目 B 的内容。一个项目子文件夹结束，该项目就彻底结束
8. **IMPORTANT** 所有代码示例必须与 pom.xml 声明的依赖一致——Spring Boot 4.1.0、Spring AI 2.0.0、WebFlux（非 MVC）、Java 21
9. **禁止**在文档中硬编码密钥、Token、连接字符串；使用 `${ENV_VAR}` 占位符
10. **禁止**生成与 pom 声明的 Spring AI 版本（2.1.0）不兼容的代码；引用 API 时标注版本 `// Spring AI 2.1.0`
11. 每篇教程必须包含"适用场景"和"不适用场景"两个段落
12. **IMPORTANT** 所有图表必须使用 Mermaid 语法。禁止任何形式的文本流程图、ASCII 字符画、箭头拼图。需要可视化时一律用 Mermaid
13. **IMPORTANT** 禁止光杆子 flowchart（纯先后顺序、版本演进路线无分支一律用表格/列表；**timeline 全禁用**）；子图标题必须用方括号 `subgraph id["标题"]`，禁止菱形 `{}`。批量生成后用 `scripts/check-mermaid-audit.py` 自检，0 发现才交付
14. 所有外部引用（论文/规范/文档）必须标注来源链接
15. **IMPORTANT（2026-10-25 用户写死，任何时候都遵守）** **Mermaid 图禁止使用浏览器/Playwright 校验或渲染**（含截图、量尺寸）——太慢、太耗 token。校验只用 `scripts/check-mermaid-audit.py` + 本地 mermaid 11.13.0 的 `mermaid.parse`（`/tmp/mermaid-check/validate.mjs`）。
16. **IMPORTANT（2026-10-25 用户写死，任何时候都遵守）** **Mermaid 流程图优先 `graph LR` / `flowchart LR`**，能用 LR 就不用 `graph TB` / `flowchart TB`；节点多导致 LR 超宽时拆成多张 LR 图；仅自顶向下分层/因果链语义强、且 LR 明显更差时才用 TB（全景三图的数据流转因果图属例外）。

## 工作流偏好

- 用户补充新需求时：先更新 PLAN.md 的任务列表，再判断是否需要更新 CLAUDE.md 的约束规则
- 多方案选择时：列出 2-3 个方案的优劣对比，给出推荐，由用户决定
- 文档生成顺序：按 PLAN.md 中的 Phase 顺序推进，不跳跃
- **运行时排错方法论（跨项目通用，不绑定任何具体工程）**：
  - 下"某文件当前内容 / 是否已被修改"结论前，先重新 Read，禁用旧快照断言——文件变更在高频，几轮前的 Read 结果可能已失效
  - 下"编译是否通过 / 是否成功"结论前，先 `mvn clean` 再验证——Maven 增量编译会吃 `target/` 里的历史 class，让它"看似通过"实为假象
  - 报错排查优先"复现用户那一条命令 + 逐变量消去"，用 curl、javap、jar 等取真值，而不是罗列可能原因
  - 用户质疑结论时，视为命令去重新查证，不要复述旧结论兜圈子
  - 涉及源码/依赖/配置文件的改动仍需遵守「禁止触碰」与用户授权；但一切读取、编译、运行、实证随时可做
  - **持久化/序列化 bug 必须"读写两端都验证"，警惕"第一次成功、第二次失败"**：写入成功 ≠ 能读回。读回只在已有数据时触发（故首次请求无历史读空不炸、第二次读旧数据才炸）。对"对象→存储"这类多态反序列化，用独立最小可运行程序（复制到 /tmp）做 serialize→deserialize 的 round-trip，打印返回真实类型，别只看"能写"或"编译过"
- **硬规则「先实证，后结论」**：任何给用户的**结论/方案/报错原因**，在落笔前必须已经用实证验证过；给结论与实证之间是一条硬闸门——**没有先跑过（编译 / 运行 / round-trip / 对真实依赖验证）就不许给出最终结论**。落在纸上的每一句话都要能回答"我怎么验证的"。不给"先试这个不行再试那个"，不给未经实证的猜测式结论。
- **条文编写与自主补充纪律（2026-09-28 用户指令，适用于 CLAUDE.md/PLAN.md/WRITING-STYLE.md 及 agent 自主补充的任何条文）**：条文只写"为什么 + 判据 + 边界"，不写"具体怎么做"——固定调用链顺序/固定步骤数/固定动作清单等**能由模型当场分析得出的一律不入条文**，避免规则文件写成保姆手册；规则文件高频进上下文，每段冗余条文都是 token 成本且稀释关键规则注意力——补条文前先问"这条能否由模型自己分析得出"，能则不写，不能（项目特定约束/反复出错的教训）才写，长度以"够判断方向"为准、不以"穷尽所有情况"为准。**自主补充**：执行整改时发现既有条文未覆盖、但同样影响"读者照抄节奏"的排序/呈现问题（跨步骤前后呼应/代码块与验证块穿插时机/契约类与业务类先后等），agent 主动分析并按同样纪律补条文，不等用户逐条指出。

## 禁止触碰

- **不得生成**任何 .java 代码文件或项目源码文件
- **不得修改** `.claude/` 目录下的任何文件——**例外（2026-10-05 用户授权）**：项目级 skill `.claude/skills/frontend-gen/` 允许创建与维护；**例外（2026-10-11 用户授权）**：项目级 skill `.claude/skills/learning-scaffold/`（学习框架草稿生成，用户授权创建并将持续迭代修改）允许创建与维护；**例外（2026-10-11 用户授权）**：项目级 skill `.claude/skills/md-style/`（Markdown 排版格式规范，面向 Typora + Vue 主题阅读场景，经四路调研生成，允许创建与持续迭代修改）允许创建与维护
- **绝对禁止触碰 `src/` 下的源码，一行都不许改、不许新增、不许删除**（含新建任何 `.java` 文件到 `src/`）。需要编译/运行实证时，一律复制到 `/tmp` 下的临时副本做验证，严禁直接改动 `src/` 内文件或 `pom.xml`
- **不得修改** `.env`、`.gitignore`
