# PLAN.md — Java Agent 架构师文档执行轨道

> **⚠️ 当前状态（2026-10-15）**：**AgentScope 26 夹初学者适配批次当日收官（全 26 篇叙述层重构 + timeline 全替换为 0）**；LangChain4j 27 夹 21 篇及其适配亦收官；demo05 边开发边迭代任务挂起可随时恢复。
> **★ timeline 禁用（2026-10-15 用户指令，全体系生效）**：用户阅读工具解析不了 Mermaid `timeline` 图——**全部替换**为 flowchart/表格/编号列表；CLAUDE.md Mermaid 硬闸门已同步修订（原"版本演进路线一律用 timeline"废止）。**全体系存量已于 2026-10-16 清零（F6 卡），审计脚本 T1 阻断项永久闸门**。
> **初学者适配模式（样板 = 27 夹 16 篇，git 9a65786）**：叙述层五件套——① 定位块读者画像降门槛 + 全篇路线预告；② 每节"本节做什么"开头句 + 问题/场景开场替代概念砸脸；③ 术语首次出现给白话解释 + 军事题材类比（用户偏好题材）+ **类比失效边界**必须写；④ 每大节末 ❓ 一问自查（自问自答一行）；⑤ 验证步骤场景化（写清"你做什么→看到什么"）。**技术层零回退**：代码块/签名/规格表/curl/mermaid 结构（timeline 除外）/★标注/锚点全部不动。

# ★ 教程全体系学习体验优化·长程迭代（2026-10-18 用户指令「全面分析教程找补充点并完成修改，至少迭代8次」）

> **方法**：13 个并行审查代理分片审 28 夹 335 篇（知识覆盖面/教材元素律六层/初学者可学性）→ 主会话按报告逐迭代动手修改，每迭代一 git 提交 + 双自检（check-md-structure + check-mermaid-audit）。
> **迭代账本（2026-10-19 收官：25 轮全部完成，明细以 git log 为准）**：
> - [x] 迭代1 导航清障（be405dc）：旧编号引用 64 处清零 + 16 夹 11 处语义错位死锚 + 17 夹 gradle→Maven + 18/07 口径矛盾 + 17/00、19/00、21/00 错位母篇锚
> - [x] 迭代2 代码硬伤（9216acb）：12 处「照抄必炸」级（15/14 lambda 重赋值 / 01/03 两段 Mono 链 javap 实证 / 01/04 ST4 条件实测 / 02/00 四处 / 02/01 速览块 / 26 夹四处 / 27/16 占位符与 SPI 误名）
> - [x] 迭代3 断链修复II（4acd765）：地基三夹指针断链 + 首跑三步 + 自测题对齐 + Haynes→Liu2023 + 旧夹名方括号引用 21 处 + 08 夹死链 4 处 + 12/05/06 编号漂移 + 14/00 破碎句
> - [x] 迭代4 图表曲线（ab1e1aa）：全教程 781 处 flowchart 补 init curve:basis + 05 夹 2 处 ⟨⟩ 泛型
> - [x] 迭代5 知识缺口（0634ac8）：07/02 位移重置节 / 00/08 CompletableFuture 速览 / 02/00 文本块小节 / 26/14 决策树 LangChain4j 分支 / 26/02 Msg↔Message 桥 / 27 夹三处 / 17/02 三线分工 / 19/02 PIPL / 21/00 ADR 总集 / 11 夹四处（sealed 契约重构+双写警告） / 06 夹热 key+hash tag / 09 夹截断+状态矛盾
> - [x] 迭代6 SpringAI 铁律0（509d35e）：05/01 adviseCall 真实形态 + 1.x 架构警示 + 工具循环归属修正 + 05/03 八处 + A4 事实断言修正（官方记忆仓库 BOM 已收录非 2.1+，CLAUDE.md 铁律同步）+ A2 内置 Advisor 全览表 10 行
> - [x] 迭代7 15 夹收束（731c52c）：89 处旧编号清零 + 19 篇定位与夹内反模式速查表 + 五篇下一篇链 + 06 篇白话原理（HNSW 楼层直觉+分层图+标定案例）+ 09 篇 Reactor 对照
> - [x] 迭代8 10 夹错位引用（fae0d34）：16 处批量改名误伤按节号对齐证据重锚 + Node 环境准备节 + 画像口径
> - [x] 迭代9 03 夹结构（82c5e71）：四篇 H2 编号对调 + 悬空引用落实名 + SSE 帧原文 + 03→04 三篇反向锚点（修复单向断路）
> - [x] 迭代10 04 夹可见输出（c34c229）：test06-08 补验证块 + test01 并入 + H1 对齐 + 14 篇适用/不适用段
> - [x] 迭代11 08 夹 CORS（836b745）：01 篇新 §2.4（全教程唯一 CORS 覆盖——预检 401 根因+槽位 3 装配+javap 实证 API+WebTestClient 验证）
> - [x] 迭代12 08 夹编号统一（bb44040）：包名 test.test00→test.test26 共 59 处（三数字并存清零）
> - [x] 迭代13 12 夹适配 I（9f27b9a）：00 篇夹级路线图 + 05 篇过时实证声明精确化（oauth2-client 是唯一缺口）+ 02 篇 94% 归因对齐来源
> - [x] 迭代14 13/14 夹（ea7d47d）：13/07 内置指标规格表（gen_ai.client.token.usage javap 实证）+ 13/05 包迁移说明 + 综合实战双向承接 + 14/02 自相矛盾修正 + 输出原文补齐
> - [x] 迭代15 11 夹导航（8279b54）：12 篇尾导航补齐/修正（含 12 篇指错）+ 00 篇四段行军地图 + 15 篇读法指引 + README 呼应如实化
> - [x] 迭代16 05 夹 ChatModel 层（22f1fe0）：00 篇新 §6.5（OpenAI 模块真实形态+动态凭证钩子+三条纪律）+ §11.4 内置重试七键 + 三条阅读路径导读
> - [x] 迭代17 16 夹与机械层（395e7a9）：19/00 编号顺延 + 16/00 增厚（Langfuse 四对象模型）+ 16/02 补图 + 18/06 标点 106 行 + 18/02 父级总纲
> - [x] 迭代18 28 夹鉴权注入（e0afedb）：06 篇新 §3.5 三档判据（default-header/WebClient filter/customArgumentResolver）+ version 三点口径 + 速查表 11 条
> - [x] 迭代19 09/24/28 夹收尾（a744d53）：09/03 临时 main 与双模块 pom 蓝本 + 24 夹 AgentScope 指针与 Java 落地索引 + 28 夹枚举值与文件上传案例
> - [x] 迭代20 26 夹主线回指（4b05aeb）：05/00、11/00、12/01、13/11 四处主线锚点（双向断链修复）+ 26 夹三小项 + 26/25 迁回主线落点表
> - [x] 迭代21 引用闸门（6707472）：新 scripts/check-ref-health.py 固化 6 类模式为永久闸门（阴性对照全命中）+ 首跑抓出 2 处漏网 + 项目/前沿板块 53 处附录引用清零
> - [x] 迭代22 06 夹自测（0492910）：00-08 九篇补合上书自测（学习辅助层批次不一致清零）
> - [x] 迭代23 01/02 夹硬规则 11（7ec4545）：七篇补全篇适用场景段
> - [x] 迭代24 27 夹双写合并（c0949c7）：基础批次 12 篇独立适用节删除、增量句并入场景边界节（全夹口径一致化）
> - [x] 迭代25 收官（本卡）：账本收尾 + 全库四检
> **遗留候选（未做，按需再立项）**：07 夹叙述层初学者化改版（类比 0 密度，大工作量行文改版）；27 夹基础批次 00-14 行文层生动化（大工作量）；05 夹 9 篇读者画像措辞统一；24 夹 7 篇画像口径；12 夹 00-03 篇一问自查铺开；11 夹 00/02/05 量化验收表收拢；14/08 OTel Collector 实测后补最小可跑（需拉 jar）。

# ★ 教程知识补充·长程迭代（2026-10-21 用户裁定：迭代 = 已有知识点进阶深化 + 调研新方向新技术补充；格式校验/修 bug 不再作为迭代主体，只顺手做。落位口径 = 已有夹/篇直接补充进去、确属承载不了才新建——新建只挂已有夹尾部不打乱学习序）

> **缺口清单（2026-10-21 grep 全教程核实）与逐轮落位**：
> - [x] 迭代27 CodeAct与代码执行环境（教程 0 覆盖）→ 22-前沿专题/11 新建挂尾（JShell/ProcessBuilder 为 JDK 21 自带，jrt javap 实证；GraalJS 本地无 jar 标注概念代码需引依赖后实证；JShell 非沙箱口径 + Docker 七参数安全表 + 异常回灌修复循环 + 执行器 MCP 化）
> - [x] 迭代28 多模态RAG深化 → 15/04 新 §3.5 子节（三路线对比：解析增强/统一嵌入/ColPali；路线 A 落地代码 Media.builder()+UserMessage.builder().media() javap 实证含「无带 media 公开构造器」陷阱；调优要点四条——回应用户「调优」指令的首处落地）
> - [x] 迭代29 推理参数与采样控制（用户「所有涉及调优的地方都需要补充」指令的正本缺口）→ 01-LLM基础与Prompt工程/05 新建挂尾（八旋钮规格+症状+判据四段表；Agent 场景三条纪律；调优闭环 mermaid + 症状速查表；与 05/00 §6 挂载篇分工互锚；新篇引用锚脚本校验全存活）
> - [x] 迭代30 时间感知知识图谱记忆 → 15/13 新 §4.7 子节（冲突消解的完整答案：双时间线+失效不删除+两视图检索；纯 JDK 最小引擎 MemoryEdge/TemporalMemoryGraph 可抄；抽取与冲突判定的 LLM 参与+判定 prompt 调优闭环锚）
> - [x] 迭代31 Agent Skills 能力包架构 → 22 夹/12 新建挂尾（三层渐进披露+与工具/MCP 语义边界+SkillRegistry/SkillInjectionAdvisor 两块可抄代码——CallAdvisor 三方法/Builder.context 双参/Prompt.augmentSystemMessage 三处 javap 实证含「context 单参不存在」陷阱；description 调优四判据；15/00 §3 补预算视角锚双向引用）
> - [x] 迭代32 运行时接地校验与引用强制 → 语义主域修正为 11/16 新 §5.3（护栏正本而非评估篇；A 引用强制/B 声明级 NLI/C 约束解码三档+GroundedAnswerValidator 完整代码+调优三要点含拦截样本双向回流闭环）
> - [x] 迭代33 主动触发型 Agent → 11/02 新 §9（三类触发源表+四条触发纪律：幂等闸/去抖窗口/队列削峰/反馈回路熔断+最小落地 DailyReportTrigger SETNX 幂等代码+成本模型调优要点；原 §9 总结顺延 §10，文内零 §9 引用已核）
> - [x] 迭代34 调优双落点（用户「所有涉及调优的地方都需要补充」第二批）：15/11 新 §5.4 TTFT 分解与四个优化位（排队/prefill/解码首步三段表+前缀稳定纪律·输入瘦身·排队治理·暖机按投产比排序+症状速查）+ 15/03 新 §8 命中率诊断排查学（先分段再总命中率+五大死因表+排查决策树 mermaid+三级健康水位判据+三线联合告警；原 §8-11 顺延 §9-12 文内零高节号引用已核）
> - [x] 迭代35 调优专项 38 条判据全补（用户「所有涉及调优的地方都需要补充」的系统性收官）：4 个并行审查代理分片审全教程（15夹/05-07夹/11-14夹/基础+infra六夹）产出 38 条「参数无调优/机制无性能特征/指标无水位」缺口 → 5 个并行修改代理逐条补判据——34 文件 +190 行 0 删除纯增量（含 vLLM 启动参数/RAG 三指标水位/记忆衰减半衰期换算/SSE 合帧窗口/Key 池 Retry-After/审批超时定档/熔断窗口反推/openai-java 流式读超时语义 sources jar 实证等）；全教程三检全绿
> - [x] 迭代36 对照用户外部调研报告（AI应用工程师岗位调研，Python生态）覆盖度核验：22 个疑点 grep 逐项验证→真缺口 2 个补齐——05/12 §10.3 切块策略选型（固定/递归/结构感知/父子四策略表+Parent-Child 小块检索大块生成落地与代价判据）+ 20/03 指令数据集两格式（Alpaca/ShareGPT 字段结构+单轮/多轮选择判据）；报告其余知识体系 98% 已覆盖（薪资/资源清单/题库形态属求职指南定位不纳入）
> - [x] 迭代37 工具创造与技能自组织（2026 范式，教程 0 覆盖）→ 22 夹/13 新建挂尾：与 CodeAct/Skills 能力栈分工三辨析 + 生成-沙箱验证-注册-复用-淘汰闭环 mermaid + GeneratedTool/ToolVerifier/GeneratedToolRegistrar 三组件可抄代码（ToolCallback 双抽象方法/ToolDefinition.builder javap 实证，注册出口复用 05/07 §8 DynamicToolRegistry 正本，验证器复用 22/11 Docker 执行器）+ 双重风险四道闸治理 + 间接注入诱导创造恶意工具的新攻击面
> - [x] 迭代38 多模态注入（安全盲区，教程 0 覆盖）→ 语义主家 12/00 新 §3.4：四攻击形态表（图片直书/视觉隐写/图文分裂/间接多模态）+ 文本审查闸失效根因（图片不经文本审查链直达视觉编码器且与用户输入同权）+ 防线迁移四条（降权原则/OCR 预检降维回文本闸/权限隔离封顶/红队用例扩充）；22/13 篇尾预告锚改指正本
> - [x] 迭代39 PII 可逆脱敏与回填 → 15/17 §4.4 尾展开（既有"极其谨慎"一句警示的完整工程）：占位符替换+受控映射表+条件回填三件套、回填前双闸（租户鉴权防注入诱导跨租户/目的地校验）、映射表生命周期（不进 Prompt 不进日志审计不记真值）、判据"回填是内部系统的需求不是用户的需求"
> - [x] 迭代40 第四轮缺口分析（子技术级 13 候选验证）结论：易挖缺口已基本清零——仅 2 轻补：15/04 §4.4 开头补 Self-RAG/CRAG 学术命名对照（Self-RAG 省检索/CRAG 兜底升级——"已在做的工程有个学术名字"）+ 15/07 §2.4 补第 6 条蒸馏/轻量化路线（0.5B 级 10ms 换 1-3 点精度、增益 ≥基线 80% 才值得换）；复核撤销 4 假缺口：AgentCard 在 22/07 §2（连写漏检）/MCP Sampling 在 05/10 §3.6/推理模型工具调用在 11/14 §5.4/沙箱逃逸在 12/04 §1.2 四类攻击面
> - [x] 迭代41 22 夹早期篇工程化增厚第一批（第五批方向：22/00-10 调研态→工程正本态）：22/08 边缘 Agent 四处增厚——§3 量化档位判据（Q8 格式敏感/Q4 容错生成+金标准实测）+ §4 恢复对账（stateDiagram 降级状态机+幂等键重放三纪律+时间戳保序过期废弃+恢复限速+切换防抖 N=3/M=30s）+ §5 更新风暴量化公式（1000节点×4GB/24h≈38MB/s）+ 模型/Prompt/Schema 三件套部署单元纪律（只滚模型不滚Prompt是头号事故）+ §6 上下文分歧问题（端云权威源切换与断网状态机同一驱动，冲突合并锚 15/13 §4.6）
> - [x] 迭代42 第五批主体：15/04 新 §4.6 Deep Research 任务级编排（查询级反思的上一级形态：子问题拆解→并行多源检索→交叉验证降孤证→结构化报告+引用置信→出口接地闸，五阶段管线图+四工程要点：拆解prompt第一调优点/断点续跑锚15/14/查询级vs任务级成本判据/研究策略沉淀锚22/12）+ 22 夹三篇并行增厚（3 代理各+237/241/253 行纯插入）——22/05 路由表 8.6K→26K（热更新快照切换+阈值标定两量化公式 gap=类内P10−类间P99·margin=top1−top2+回流五步管线）22/09 可解释 10.4K→31.3K（四类可解释信号采集点位+思考内容三条纪律含"不是归因证据"+citations 固化闭环+置信三法选型+决策档案与监管报告+档位权衡表）22/03 经济支付 +253 行（两段式额度闸 Redis Lua 原子脚本+计费四模式+BillingUsageHandler 计量管道 Usage javap 实证+幂等键三层防线 stateDiagram+Money record 结构化金额红线）
> - [x] 迭代43 第六/七批（用户纠偏「不只前沿，全 28 夹都要持续深化——锚定架构师级深水区」）：主线夹深化三篇（3 代理）——20/00 vLLM 集成 +129 行（五能力支持度矩阵+工具调用 parser 头号根因+extraBody guided_json 正道实证+多实例双 Bean 装配+事故反查+升级五步清单，源码行号级实证）14/03 Baggage 12K→32K +230 行（多租户归因实战 TenantLatencyFilter+基数红线三通道表+五个丢失点决策树+恶意构造三防线 W3C 规范背书+容量三本账）15/06 索引 11K→27K +129 行（三维选型定档+先滤后搜 vs 先搜后滤留存率三档+运维三件套双索引灰度+事故反查+每百万向量成本账）；主会话三处——15/04 §4.6 Deep Research 任务级编排（五阶段管线）+ 22/00 夹首补能力表达路线导航（收编 11-13 新篇）+ 16/00 评估生态两处深化（Langfuse 采样成本三旋钮+Ragas 落地三质疑含"通用尺不出验收结论"）；22 夹第二批三篇（3 代理）——22/06 超长任务 +220（持久化恢复调度+租约脑裂 fencing+HITL 一等状态+卡死三分诊）22/04 意图路由 +228（三层方案分界+多意图拆分与漂移+换路由归因判据与环防护+标注集回归门禁，与 05 篇互指零重复）22/10 语音实时 +198（三通道承载判据+ASR 澄清/TTS 三级降级/断线重连+误打断三闸门+音频原生输入 Media 实证）；合计 8 文件 +1155 行纯插入，三检与锚点终验全绿
> - [x] 迭代44 第八批（深化继续，全 28 夹视角）：21/01 平台工程 +90 行（LLM 特有三类采纳阻力+可审计量化口径与反指标 Goodhart+四阶段演进含降级回退边+三种典型死法反查）+ 14/02 Tracer +143 行（span 属性设计规范与敏感数据红线+Reactor 链断号三层修复与 MQ 跨进程恢复+span 粒度判据与洪水 4.32 亿/天量化账+头尾采样治理含负反馈 100% 保留——补拉 micrometer-tracing 1.7.0/brave 6.3.1 全量 javap 实证）+ 22/02 多模态 Agent 14K→31.6K（大文件三形态 base64 内存账+多图顺序即配对语义+视觉任务三路判据+小金标 Judge 放大五协议+生成图 URL 生命周期与附件协议——Media/seed/ImagePrompt 全 javap 实证）+ 主会话 14/01 两处深化（traceparent 版本前向兼容透传约定与自研网关丢头反面+traceId 对外暴露双命名空间防线/双 traceId 孤树）；4 文件 +427 行，三检与锚点终验全绿
> - [x] 迭代45 第九批（治理/测试/评估三域深化）：19/01 模型卡片 +146 行（卡片=带 Schema 数据资产与制品哈希绑定+生命周期状态机与过期两信号+机器消费点三处路由先于成本+部署流水线校验器）+ 17/01 集成测试 +207 行（真模型 vs Mock 六行分界判据+Mock 保真度四维表含格式漂移 stub+录播回放双层与契约快照+隔离串扰四态+断言三档阶梯含 20 次稳定性准入+CI 三级门禁表——ChatModel/ChatResponse.hasToolCalls 全 javap 实证）+ 16/02 评估数据集 +54 行（构成配比三维表 60-85% 期望通过率+五集族谱与回归优先级+生产回流污染探测 embedding 0.75-0.90 失真带+金标老化四级仲裁链+质量体检三指标歧义率/IAA/区分度）+ 主会话 16/03 AB 统计两处（互斥域与正交分层流量会计+Agent 场景四种污染源表——共享缓存/限流池/检索缓存/会话跨组漂移，判据"共享可变资源都是污染通道"）；4 文件 +429 行，三检与锚点终验全绿
> - [x] 迭代46 第十批（26/27 框架夹架构师视角深化，含 429 限流中断后按用户「再试一次」重派）：26/12 计划模式 10K→19.6K（什么任务值得先规划五维判据+重规划三段边界+任务状态内置 vs 外置+与 Spring AI 主线六行对照迁移表——agentscope 2.0.3 jar 全实证）+ 26/16 多租户 +110 行（RuntimeContext 租户随行包传播链与丢失点+实例池 vs 共享池取舍+三层记忆租户边界+故障域四步兜底——「框架无租户级熔断」全 jar 检索零命中后落笔）+ 27/09 供应商矩阵 +48 行（抽象泄漏清单四漏点+双框架对照表泄漏换位置判据+能力矩阵维护元纪律验收集快照——langchain4j 全 javap 实证，并意外修复迭代 24 遗留的历史损坏：§7 表末行截断拼接按 git 原文还原）+ 主会话 27/06 结构化输出两处（解析失败三病因分诊表重试预算默认 1 次+Schema 演进「加字段是破坏性变更删字段是兼容」反直觉判据）；4 文件 +242 行，三检与锚点终验全绿
> - [x] 迭代47 第十一批（流式与安全与前端三线）：05/09 流式链源码 +93 行（中途 onError 半截答案三受害者连锁「链内只记账不翻译」+ ★实证修正既有推论：2.0.0 OpenAI 桥 Flux.create 无 onDispose——客户端 cancel 不释放上游连接，LLM 继续生成计费至自然完成（sources jar 行号级实证）+ 流式三观测盲区 usage 蹲末块/工具观测父链挂 ReactiveContextHolder/filter 整轮滤除）+ 12/01 注入防御 +123 行（6 防线×5 攻击矩阵竖读零分格量化依据+指令层级模型级 vs 应用级差距 MessageType 无信任字段实证+注入用例集三级来源与回归门禁——IH-Challenge 联网核实）+ 10/02 前端流式 26K→42.4K（EventSource 自动重连陷阱 POST 型自建+续传三结局+半截答案续写 vs 重生成判据+错误三分类 UI 语义+虚拟列表 16.7ms 帧预算+多会话连接预算三级形态）；3 文件 +411 行，三检与锚点终验全绿
> - [x] 迭代48 第十二批（观测/缓存/响应式三线）：13/08 流式观测 +151 行（流式 usage 捕获工程含"显式配置整体接管非合并"新坑点 L826 null→false+span 闭合 ON_COMPLETE/ON_ERROR/CANCEL 三值分桶指标+取消桶残缺 span 三件套补记不许伪造+孤儿 span 检测 Handler 与基线校准判据 setContext 全框架仅流式一处——与 05/09 §5.1 分工"那边讲数据在哪这边讲怎么补"）+ 06/07 缓存三防 +66 行（穿透三分类 sentinel TTL 判据公式+抖动 W 两个反推下界+序列化器选型 Boot 自动装配 JDK 序列化字节码实证+响应式栈无 multi/exec 互斥重建判据+大 value 拆分三判据）+ 03/05 WebFlux 进阶 +198 行（POST+SSE 返回类型判据 event/data/id 三维+doOnCancel 清理与"关页面≠停止计费"取消边界+responseTimeout 帧间读空闲实证修正+ProblemDetail 统一错误体与异常卫生四条）；3 文件 +415 行，三检与锚点终验全绿
> - [x] 迭代49 第十三批（基础正本三篇：正本准确性加固+进阶衔接地图+新手第一坑，初学者画像不越位）：00/05 RAG +50 行（新手坑两块——阈值 0.0 静默不滤/过滤 key 没进库静默空结果，SimpleVectorStore 端到端实测背书；★实证修正任务假设：TokenTextSplitter 会复制父文档 metadata 进 chunk 不丢失；下钻地图五线；一致性核对零修正——补拉 vector-store jar 逐项 javap 吻合）+ 00/07 ReAct +89 行（新手三坑带类比与代码+下钻地图五线；一致性核对零不一致 @Tool/@ToolParam 与 javap 逐格一致）+ 01/02 上下文与 Token +85 行（★一致性核对抓到三处真实错误全实证修正：JTokkitTokenCounter 不存在→JTokkitTokenCountEstimator/TokenUsage→Usage/ChatMessage→Message.getText()；中文估算翻车/隐藏窗口构成/多轮平方账三坑+下钻地图）+ 顺手修 01/02 §4 重复标题遗留（4.1 与 4.5 同名合并为连续 §4.4）；3 文件 +225/-10，三检与锚点终验全绿
> - [x] 迭代50 第十四批（00 夹基础正本收尾三篇）：00/03 工具调用 +80/-4（★核心正本加固：原断言「抛异常会中断整个调用链」被 javap+sources 实证证伪——2.0.0 默认 DefaultToolCallingManager 回填异常消息给 LLM 循环继续，仅受检异常/Error 中断，spring.ai.tools.throw-exception-on-error 可反转，三处 ★ 修正；"private 反射扫不到"实证证伪未误写入；新手三坑①忘传 .tools() 静默失踪②return null 字面 "null"/void "Done"③重名 fail-fast 启动报错；衔接地图七行）+ 00/04 记忆会话 +33 行（源码级异常形态补充实证 Assert.notNull 原文+新手三坑含双无痕窗口自测法+衔接地图六条；一致性全项通过）+ 00/09 多 Agent 协作 +105 行（三坑：消息无 schema 契约化/共享记忆污染串台机理 sources 实证/无终止条件循环；★修正 2 处编译硬伤缺 @Component/@Slf4j import 与 final 字段无构造器；衔接地图五线）；3 文件 +218/-4，三检与锚点终验全绿
> - [x] 迭代51 第十五批（基础正本深化续三篇）：00/02 ChatClient +71 行（三坑源码铁证：content() 返回 String 非 Mono/双链 Advisor instanceof 过滤/system 替换非叠加——8 张规格卡实证零不一致，正确拒绝正本已讲的 options Builder 坑不重复）+ 00/08 Plan-and-Execute +202 行（计划 JSON 解析失败三层防御/依赖声明错误 PlanValidator 四类校验/replan 触发判据两不触发；★三处一致性修正——悬空自引用补生产态提示块/Plan-and-Solve 论文锚错指 Transformer 篇改 arxiv 直链/Advisor 锚错指 Sinks 篇改 05/02）+ 03/06 线程模型 +70 行（publishOn/subscribeOn 一句话判据/EventLoop 排障三板斧与 BlockHound 判据/LLM 线程三问 LoopResources=max(核数,4) sources 实证）；3 文件 +343/-4，三检与锚点终验全绿
> - [x] 迭代52 第十六批（基础正本扫尾三篇）：00/06 向量库选型 +67 行（新手坑三连换嵌入模型忘重建索引 flowchart+normalize×度量搭配 pgvector 算子实证+库侧 schema 声明 Redis MetadataField 实证+衔接地图五线；★修正实证口径声明与盘面不符处+补 similarityThresholdAll——pgvector/redis-store jar 从 Central 拉取实证）+ 01/01 Embedding +7561 字符（★三处实伤修正：yaml 键 1.x 残留 options 层静默忽略/代码首参 openAiApi 与自述矛盾/总结标题重复+新手三坑双模型空间不通/分数跨模型不可比/预处理不一致+衔接地图）+ 02/00 Record +86 行（三坑全 /tmp javac 实测：数组组件 equals 引用比较/紧凑构造器赋值即组件终值/sealed 加 default 关穷举检查；现有正文零错误）；3 文件 +222/-7，三检与锚点终验全绿
> - [x] 迭代53 第十七批（原理篇与实践课三篇）：01/00 Transformer +50 行（★原理修正一处：RoPE「外推性强」口径与业界共识不符按 PI/YaRN 论文收窄三来源+新手三坑窗口不是记忆/幻觉是训练目标产物/temperature 不属于模型+进阶衔接地图 8 行）+ 13/00 最小闭环 +74 行（println 对比第一问+「跑了没输出」三层排查 no-op registry 字节码实证 getIfUnique→NOOP+观测文本阅读姿势三步法+13 夹学习路线；一致性全项吻合）+ 09/06 可观测自测 +108 行（SDK 观测三件套含 README 可发现性+TestObservationRegistry 断言形态概念代码+三坑 registry 孤岛/高基数 tag/吞异常断链——observe() 异常路径字节码双版本实证；★留观发现 13/10 的「1.17.0 实证」声明与盘面不符 test jar 未下载，本篇按铁律 0 概念代码口径落地待后续核查）；3 文件 +232/-1，三检与锚点终验全绿
> - [x] 迭代54 第十八批（基础正本三篇，03/01 为本战役最大单篇战果）：03/01 Reactor 核心 +168/-26（★七处实伤实证修正——content() 返回 String 导致的 4 处编译不过代码重写为 fromCallable 桥接/take(long,boolean) 第二参 limitRequest 误读 sources javadoc 实证/reactivestreams 规范编号不存在改真名/2 处旧编号引用板块合并路径；三坑 EventLoop block fail-fast 报错原文与 NonBlocking 判据/try-catch 吞异常 onError 通道截断/框架不订阅死角——全部 /tmp 运行复现背书+衔接地图五线）+ 00/01 框架入门 +58 行（★新发现实证坑 chat.options.model 老键 2.0.0 无绑定目标嵌套 Options 只收连接字段 ignoreUnknownFields=true 静默回落——OpenAiChatProperties 字节码实证+两处补全 Builder clone 与链式 toolContext/mutate 漏列+新手三坑 BOM/starter/前缀+衔接地图七行；一致性零事实错误）+ 06/02 五种数据类型 +61 行（三坑 key 命名撞名/JDK 序列化/忘记 TTL 五结构能力矩阵 stateDiagram+★三处签名松写法 get(K)→get(Object) 静默空 Mono+衔接地图四站；留观 06 夹 test 路径系列口径）；3 文件 +287/-26，三检与锚点终验全绿
> - [x] 迭代55 第十九批（分布式/消息/前端三线）：06/06 分布式锁与并发安全 +76/-2（★两处一致性修正：Operations 方法计数 58→55 javap 精确复数、Redisson 4.2.0 jar 实际已在本地旧口径「需引依赖」过时改精确实证 RLock/RLockReactive；新手坑 A 异常路径锁泄漏因果链 mermaid+坑 B 响应式 Mono 链三种错法与全链正确形态+衔接地图三向双向成立）+ 07/03 投递语义 +62/-6（★五处一致性修正：版本基准 4.1.x→4.2.1 BOM 实证+三处节号错锚 08 篇与 09 篇与 07-Connect；★重要诚实发现——本地全盘无 kafka jar 既有 javap 实证声明无法复核如实补记，新增 spring-kafka API 按铁律 0 标「需引依赖后复核」；任务候选锚「11/06 §6.2 Outbox」验证失败按纪律弃用改 §3 对话回放锚；新手坑手动 ack 忘提交位移重放风暴/事务前缀裸发被拒/死信主题没建静默丢失+衔接地图三向；留观 02 篇 §6.3 交叉锚应为 §5）+ 10/03 Agentic-UI +74/-1（思考展示三档尺度与选档决策图/长会话导航三件套含虚拟列表交界坑/置信标注三档视觉语言分档不标伪精确百分比/澄清求助四形态与审批默认按钮语义相反判据）；3 文件 +212/-8，三检与锚点终验全绿
> - [x] 迭代56 第二十批（三留观清账 + 基础正本五篇深化，51 文件）：**主会话三留观全部实证清账**——① 06 夹 test 路径系列口径（16 篇 test20/controller/→test20/test/，TestNN 归 test/ 子夹、config/entity/repository helper 功能子夹与 08 夹正本一致保留）+ 04 夹 14 篇同型修正（test25）共 31 文件 65 处统一到盘面/样板形态；03/03 demo.test20 四处为独立演示工程真实 Controller 核实不动；② `[教程 篇名] §N]` 残缺锚形系 07 夹系列性写法共 56 处（14 文件含前沿 10、20/01、22/02、22/03）脚本修为规范形 + 07/02:316 语义错锚实证修正（CDC→向量库重嵌入误指 07-Connect §5 MirrorMaker2，实为 §3 知识库自动同步管道——§3 第 3 点即顺序按 docId 分区）；③ 13/10 实证口径如实修订（micrometer-observation-test jar 本地未下载、主 jar 1.17.0 jar tf 双验不含 tck 包，四处「1.17.0 jar javap 实证」改官方 TCK 文档口径+引入后复核，spring-ai 侧夹具表不受影响）。**代理深化五篇 +651 行**——03/00 WebFlux 从零入门 +150（新手三坑阻塞混入 EventLoop 饥饿不报错/Mono 惰性/手动 subscribe 黑洞全 /tmp 实跑复现含请求 B 卡 2018ms 原文；★四处实伤：Mono.subscribeOn 双参重载不存在 javap+sources 4033/4605 行实证、block() fail-fast 非次次 MonoJust/MonoCallable/MonoSupplier 字节码短路三路径 /tmp 实测静默成功、${ENV} 写 Java 字符串字面量不解析 PropertyResolver 唯一入口、04 §1.2 EventLoop 核数×2 证伪改 max(4,核数) LoopResources clinit 字节码实证）+ 03/04 WebFlux-vs-MVC +105（阻塞依赖盘点决策法 mvn dependency:tree 三档判据 HikariCP/jedis/lettuce/pg 实证+迷思拆解+演进路径+量化维度表 tomcat.threads.busy 等四指标常量池实证+事故反查×3 线程池劫持/EventLoop 冻结/双 starter 静默退化+分工互锚；MVC 200 线程存疑 tomcat jar 未下载如实标注）+ 10/00 React 入门 +119（三坑标本室过期闭包/直接变更/依赖数组——React 19.3.1 jsdom 实跑报错原文含死循环 3 秒 76,710 轮；★JSX.Element React 19 类型体系移除 tsc 实测 TS2503 改 React.JSX.Element）+ 10/01 状态管理 +85（三层状态模型按真相住在哪归层/选型演进四代决策表/流事件三归宿裁定表进 state 或 toast 或 ref——全官方文档口径）+ 13/01 读懂输出 289→381 行（事故反查 6 条孤儿 span/无时长/双记/缺 usage/traceId 查不到/基数爆炸+量化账 /tmp 微基准 start+stop 35ns 带 scope 56ns+采样决策 Sampler.isSampled javap「仅 ERROR 头部做不到」硬推论+生命周期边角跨线程父子三连实测 Boot4.1 ReactorAutoConfiguration 自动网字节码+observe() 序列漏 openScope sources 实证补正）；三检与锚点终验全绿
> - [x] 迭代57 第二十一批（Security 夹开荒+正本深化六篇，6 文件 +558 纯新增）：08/01 过滤器链 +81（新手三坑真实 HTTP 取证 sec-probe——permitAll 照样被 CSRF 槽位拦 403/链顺序决定 200 或 401/过滤器读 body 致 Controller 拿空 400）+ 08/06 多租户隔离 +137（fail-closed/fail-open 双向代价判据+Reactor 租户上下文传播丢失点——reactor-probe 实测 cache() 焊死首订阅者 Context 跨租户污染铁证/contextWrite 写读取点上游白写+事故反查×4+解析器信任链+量化账维度表）+ 03/03 Sinks +60（Sinks vs Processor 废弃三动因 3.8.6 四 Processor 全 @Deprecated 实证+replay 六档内存代价选型表；并发 emit 实测 40% 竞争失败率/busyLooping 归零/unsafe 静默交错零报错）+ 06/09 限流器 +91（突发容忍形状×实现成本第二层选型+计数器竞态 check-then-act 单命令/Lua 出路+精度延迟可用性三角三拓扑+fail-open 决策树与事故反查）+ 06/04 Stream 事件流 +120（新手三坑+PEL 积压治理+Stream vs Kafka 消费组分工对照；★实证修正 spring-data-redis 4.1.0 无 XAUTOCLAIM API——jar tf 零命中 claim() 实为 XCLAIM 两步走认领配方+ReadOffset 三工厂×两路径差异）+ 10/04 流式事件协议 +69（协议版本演化纪律+帧粒度三方拉扯+SSE 穿 Nginx/CDN 缓冲陷阱事故反查+16.7ms 帧预算量化账）；三检与锚点终验全绿。**同期知识波启动（2026-10-22 用户方向重申后首批：只补知识不纠错）**——两个调研代理产出八主题落地方案：安全协议侧（Guardrail 模型层级联/MCP 2025-11-25+2026-07-28 两版演进/A2A v1.0 生产化/OTel GenAI semconv 上游对照）与推理服务侧（受限解码机制/推测解码选型/KV 分层卸载与跨实例共享/量化 2026 增量 FP4+KV 量化+LLM Compressor 产线），六个写作代理分两波落地（含新建 20/05 KVCache 分层卸载与跨实例共享篇）
> - [x] 迭代58 知识波首批（两侧八主题调研→落地，14 文件 +约930 行，含新建 20/05 篇——方向重申后第一个纯知识批次）：**安全协议侧**——11/16 输入输出护栏新增 §7 独立安全模型层 +204（规则/Moderation API 双盲区论证导出第三层+2026-10 开源 Guard 模型版图五模型对比表+级联决策图与 P99 预算分配表+内联/旁路取舍+自托管模型包装 ModerationModel 概念代码——ModerationModel 族 javap 全实证）+12/01 回链；05/10 MCP 新增 §7.5 版本演进 +93（2025-11-25 Tasks/授权/Extensions+MCP Apps 工具回交互 UI+2026-07-28 无状态协议核心；jar 实证钉死 SDK 边界——ProtocolVersions 四常量无 2026 值/mcp-core 2.0.0 零 Task 类，并辨析 McpStateless* 是部署模式非协议级无状态；§2.4② 会话可降级版本框注）+23/01+前沿/04 各补版本边界；前沿/00 A2A 新增 §9 +75（LF 治理 150+ 组织/v1.0 三传输绑定升格+AgentCard v1.0 六块 schema+JWS 签名；a2a-java 坐标从 langchain4j-agentic-a2a pom 挖出、jar 未下载标概念代码）+22/07 对齐指引+13/11 新增 §11.5.1 semconv 上游对照 +44（独立仓库 Development 状态/chat 稳 agent span 易变+三栏对照表+「同名字不同仪器」Histogram vs Counter 警示）+项目28/13 一行落实；**推理服务侧**——20/00 新增 §3.2 受限解码机制 +72（guided_*→structured_outputs 演进线+xgrammar/guidance 后端选型+编译击穿缓存与 prefix cache 冲突生产风险判据表；extraBody 通道 sources 行号级实证）；20/01 推测解码 §2.3+量化增量 §3.5 +112/-6（--speculative-config 与 ngram/eagle3/mtp 选型+EAGLE-3 batch64 增益 1.38× 实证高并发收窄+Agent 在线流量反甜点区判据+FP4 表行+KV cache 量化容量翻倍杠杆+LLM Compressor 产线图+档位决策 2026 口径）；**新建 20/05 KVCache 分层卸载与跨实例共享 316 行约 1.13 万字 4 图**（HBM 容量墙算例+L0-L4 档位表+LMCache 八参数实战+Mooncake 换版不归零根治 20/02 痛点+PD 分离双通路对照+Spring AI 零专属 API 与双杠杆 javap 实证+六误区；README 同步）；三检与锚点终验全绿
> - [x] 迭代59 知识波第二批（RAG/多模态/评估 + 运行时/交互两侧六主题调研→落地，15 文件 +约560 行净增——两调研代理产出后六写作代理落地，写作中实证修正调研简报五处口径错误）：**RAG/多模态/评估侧**——15/06 新增 §2 multi-vector 索引与 late interaction 存储工程 +90（存储乘法算式单页 512KB vs 3KB 约 170×+三成本维度+池化/二值量化/两段式三手段叠乘至 4KB/页+十亿页级 Vespa 可行性+家族骨干地图与三判据选型+SearchRequest/Document javap 实证 Spring AI 单向量语义——§2-§6 顺延重编号并连带修复 4 文件 6 处外部锚）+15/04 路线C 2026 现状速览与路线A ADR 锚两处轻量；前沿/03 新增 §4.6 新一代基准 +66（τ²-bench 双控制环境/Gaia2+ARE 动态异步写操作验证器/SWE-bench Pro 防污染分片/pass^k 可靠性指标——GPT-4o pass^8 零售域 <25%+能力矩阵补行+§8 基准完整性危机段 Berkeley RDI 45 刷分 PoC 标单一团队报告）+16/01 自偏好偏差行补齐 +12（GPT-4 自偏好分 0.520 根因困惑度异构消不掉+校准三档阶梯）；项目01/07 新增 ADR-07-04 文档解析 VLM 升级 +39（不推翻 07-03 继承三决定+五模型品类对比+四维选型判据+OmniDocBench 饱和自抽检警示+tess4j 降级备选）+22/02 第三路 2026 指涉补段；**运行时/交互侧**——前沿/07 扩写 +81（Anthropic 工具版本化命名 computer_20241022→GA 无后缀与 beta header 成对声明——官方域名被拦按二手口径多方交叉印证+OSWorld v1 饱和与 2.0 接棒+a11y 树 token 三口径与步数倍数 TCO 漏乘项+Java 接入四场景判据）+22/01 一行互链；22-06 新增 §4.1 引擎层坐标 +71（journal+replay 回放代码 vs 自研回放数据+引擎挂代码位置 vs 自研挂任务行 await 语义+Java SDK 现状表——实证修正调研口径三处：Temporal 实为 1.40.0 线/Replay 2026 Serverless Workers 系 Python pre-release 非 GA/DBOS Java 已 1.0 production-ready；铁律 0 零 API 签名）；前沿/05 新增 §10 记忆产品层图谱 +119（Mem0 两阶段管线+Mem0g 图记忆与 15/13 原理对应表互链——兑现 15/13 §4.7 失兑引用+Zep 三层子图增量+Letta 2026 四层模型+三分法选型表+HttpExchange 概念接入+厂商自报纪律引争议双方）；三检与锚点终验全绿（项目01 唯一发现为 01-最小Demo heredoc 示例存量误伤非本批引入）
> - [x] 迭代60 知识波第三批（网关/沙箱/测试时算力 + 嵌入代际/语音五主题调研→落地，13 文件 +约470 行净增——写作中实证修正调研简报多处口径）：15/18 新增 §7.4 产品级 LLM 网关能力图谱 +73（LiteLLM/Higress/Kong 七行能力对照——开源/企业版收费边界逐一引 pricing 页核实如 Kong ai-semantic-cache 明示企业版+自研与产品网关互补非替代叠加形态图+两级语义缓存）+11/13 路由下沉判断 +15/01 网关级 vs 应用级语义缓存四维对照；22/11 新增 §3.1 托管沙箱档位 +60（E2B=Firecracker+快照层宣称值读数方法论+Java 三条接入路径 REST/AgentScope E2bFilesystemSpec jar 实证出处/自建 infra+自建 vs 托管四输入决策表）+12/04 矩阵第 8 列与决策树不自建分支 +26/11 互链；11/14 新增 §3.3 测试时算力 +97（三供应商思考预算旋钮语义差异表——**Anthropic effort 控制全部响应 token 不只思考深度同名档位非同义**+best-of-N 验证器三档 Java 骨架含全不达标升级复核分支+三层级对照成本乘积放大逐层硬顶+流式 UI 不适用；PRM 标研究指向）+前沿/12 工程落点指针；15/07 Reranker 代际 +27（bge 分类头→Qwen3-Reranker 生成式 yes/no logits 打分+指令感知不带约损 1-5% 新旋钮新坑+vLLM --task score 转 /v1/rerank 换模型名零改码）+05/14 新增 §9 2026 候选模型地图 +39（Qwen3 三档/gte-multilingual/jina-v4/**BGE-M3 无直接后继防找 BGE-M4**+榜单当初筛金标准 POC 终审漏斗+Spring AI 无 Qwen3 专用模块走 OpenAI 兼容端点不虚构支持）+01/01 Matryoshka 通识 +24（MRL 原理+只截 MRL 模型红线普通模型截断静默毁质量+两段式检索）+15/06 截断降本口径 +3；22/10 Realtime 代际快照与三通道接入面 +53（GA→1.5→2.1 打断行为进代际清单与 §5 barge-in 对表+WebSocket/WebRTC/SIP 三分通道+Java 三层分工自持 WS 客户端/媒体面外包/工具调用归模型侧——Spring AI 无 Realtime 支持 issue #1464 未落+既有 WebRTC 过重判断按 2026 证据 ★ 核对块细化按客户端分通道）+05/16 两句一致性补；三检与锚点终验全绿
> - [x] 迭代61 第二十二批（Security续开荒+观测/Redis深化六篇，6文件+575行纯增；429中断后用户「再试一次」恢复续做）：08/04 JWT凭证+100（新手三坑全 /tmp 单文件实跑——时钟偏移真实行为曲线过期30秒仍放行90秒拒附Jwt expired错误原文与nbf对称坑/HS256共享密钥实签roles=[ADMIN]任意身份伪造成功校验端无法区分+HS256→RS256三档部署形态分界判据表/载荷膨胀318→2855字符实测与手机号Base64明文可见python一行解码+claims白名单纪律+下钻地图七站）+08/09 安全审计与攻击面+105（审计事件必记四类分级门口=认证失败授权拒绝屋里=敏感操作配置变更+AuditEvent结构化record九字段与traceId贯通无traceId审计行是孤证+对外端点六面攻击面清单可数可勾可复测+事故反查×4凭证进日志止血靠吊销不靠删日志/PathPattern变体矩阵真机实测/Admin与//admin拦而/admin//ping放行层间解释不一致/审计埋点挂业务路径401失败链天然失明/审计与业务同库可删）+08/10 四条身份链路+103（信任边界终点×最常见错配×一票否决判据+API Key租户归属三模型计费归因/配额隔离/泄漏半径/合规归属四本账+凭据生命周期签发轮换撤销审计四维账最先失守几乎总是审计+事故反查×3收口全断在链路接缝而非链路内部）+06/13 大key诊断196→339行+143（MEMORY USAGE SAMPLES默认5取平均估计值口径+UNLINK判据表先双活新Key再删旧顺序纪律+大key字节维度vs热key QPS维度四象限处置优先级=单次成本×频次+KEYS*死循环图带正道出口+诊断五环节闭环发现归因分级处置回收+三工具盲区总表fork-AOF换页延迟不进慢日志LATENCY HISTORY补位+ReactiveRedisTemplate.unlink javap实证4.1.0无Boolean单key变体如实标注）+06/03 Bitmap/HLL/GEO+124（三坑全引官方命令文档原文PFCOUNT技术上是写命令缓存副作用多key现场合并不该滥用/SETBIT位偏移10000001位≈1.2MB上限512MB与BITCOUNT字节索引单位翻面/GEO官方明文unsorted须ASC+COUNT+WITHDIST显式组合——如实修正任务书默认字典序误判+BYBOX新test07+30秒选型路由图五分支）+13/09 RAG观测+124（离线金标准集HitRate/MRR/NDCG与在线代理指标rerank后top1置信度p50下沉=退化前兆+归因决策图命中=0入口层不相关排序层相关答错生成层+观测自身开销账docId高基数红线案例+事故反查×3检索全空链路全绿/top_k调大指标反降Lost in the Middle/Embedding换版分数漂移没告警）；三检与锚点终验全绿（06/03自测题1%与正文0.81%存量不一致标注留待顺手）
> - [x] 迭代62 第二十三批（Security夹开荒收尾+观测夹续开荒六篇，6文件+685行纯增）：08/02 路径授权+119（无兜底规则默认行为真实 HTTP 实测为拒绝匿名401/已认证403——钉死「拒绝是框架内置兜底给的不是你配的」与兜底仍必写三理由实现行为非规范承诺/语义自己声明/真静默坑在兜底写宽+宽窄顺序反了实测 ROLE_USER 拿管理员接口200静默提权调序对照403+reactive/servlet 两套API词表四组符号对照+与09篇路径变体矩阵分工互锚）+08/03 自定义鉴权+132（异常三岔源码级真相——AuthorizationServiceException extends AccessDeniedException 被 onErrorResume 一并接住伪装成403/401一般异常无人接变500+三岔flowchart+匿名请求也进管理器实测；每请求一次鉴权查询放大账计数实测5请求5次零缓存+TTL公式撤权生效上界≈TTL+失效传播+失效联动陷阱四条；事故反查×3鉴权bug伪装500/deny-by-default漏网四形态/双层规则AND语义实测路径放行的ADMIN被方法层USER否决双层取严想放宽两层同改）+08/05 密钥治理969→1086行+117（泄漏应急「先上新后删旧」双活六时刻表T0-T5三个被低估事实与10篇纪律互锚；JWKS缓存七场景实验D1-D7——响应式永久缓存+仅kid未命中整表重拉+无内置限流+Servlet Nimbus默认TTL 5分钟可插拔+**失败重拉无条件替换缓存把正确新集合打回旧集合**D4→D5实测+第一动作curl JWKS比对kid；IdP故障降级分级表「IdP是签发依赖不是验证依赖」架构判据轮换窗口唯一双受损期+密钥管理四维矩阵五问检查+事故反查×3）+08/07 方法级安全702→850行+148（双层并用优先级路径级先拦方法级后拦AND关系重叠不危险冗余才审；自调用陷阱实测this不经代理注解失效不报错且proxyTargetClass=false变体同样绕——与代理类型无关修法三选；SpEL注入实验拼接后解析不报错T()在StandardEvaluationContext任意静态方法可执行求值出user.home/SimpleEvaluationContext拒EL1005E正解参数走#param逻辑走Bean；**hasRole('ROLE_ADMIN') 7.1.0实测放行**前缀剥离——老口诀ROLE_ROLE_ADMIN永403已过时真坑是hasAuthority('ADMIN')+响应式与Servlet共用同根类+七行下钻地图）+13/02 组件交互240→311行+71（Handler名单创建那一刻快照晚挂连onStop都收不到supportsContext快照在未start的Context上只能按类型认领+同名标签互相覆盖ConcurrentHashMap后写覆盖+stop()开头Convention重放把Handler改动盖回去六阶段写入时间线+Filter单程注册正序vs Handler栈式onStop逆序+四组件全链时序图+**全链异常矩阵7行表裸Registry对回调异常零兜底**「观测不伤业务」靠Handler体内自吞兑现）+13/04 Convention与Filter 227→325行+98（低基数四问检查单+userId/docId四路分流表+脱敏双向代价脱过头排障断链vs脱不够PII进管道+开关管辖边界DefaultToolCallingManager恒set Handler直读字段绕过层0开关层1Filter唯一收口+事故反查×3标签基数爆炸打爆TSDB止血走7.5断根在本篇/脱敏误伤与漏脱同一张测试两面/Convention未生效三条静默路径接口类型不对ObjectProvider注入不到/全局通道死通道createNotStarted非空短路/chat管不到tool instanceof supportsContext+构造器日志判别第一动作；**口径发现：13/10「Registry会吞Handler异常静默失效」与实证相反notify零catch异常上抛打挂请求**——代理按范围纪律未动13/10已在13/02以顺带校准措辞对表，13/10留待后续顺手修订）；三检与锚点终验全绿
> - [x] 迭代63 第二十四批（Security夹收官+观测/Redis续深化八文件含两处顺手修订，6深化篇+575行净增）：08/08 安全上下文+128（contextWrite写错链四形态实测认证链与业务链两条订阅Context只附着写它的链+判据「contextWrite所包裹的链里有没有chain.filter(exchange)」+principal类型契约三链路三类型+@AuthenticationPrincipal前置坑jar tf负向实证Boot4.1无自动注册点需手动注册ArgumentResolver+登出三层落空实证SecurityContextServerLogoutHandler.logout源码即save(exchange,null) NoOp仓库下空操作无状态JWT登出语义靠令牌撤销三层正解互锚05/10篇+认证成功全链数据流图含Bearer converter真名修正ServerBearerTokenAuthenticationConverter老名已不存在+下钻地图七站）+08/11 生产部署+126（多实例安全状态七项清单状态三类判据事实类共享/计数类共享且原子/验证类自持——登录失败计数不共享则锁定永不触发/JWKS缓存不外置的例外与反例互锚05篇七场景；滚动发布双key验证窗口T1完成精确定义=最后一台kid入集+配置灰度排序纪律放宽先行收紧按TTL窗口三段法+readiness挂kid比对；事故反查×3单实例时钟漂移全401同角色只因钟不同/粘性会话失效反复登出/单实例旧JWKS告警刷屏「单机还是全站」二分第一刀）+08/12 测试排错459→595行+136（测试绿真机401——测试上下文跑的链不是生产那条同路径双场景实测无profile→Boot默认链401带profile→工程链200+@WebFluxTest已迁spring-boot-webflux-test jar tf实证按铁律0标注+正解@SpringBootTest(RANDOM_PORT)+bindToServer打真实端口；CSRF默认闸POST无token 403四连实测测试关法profile分离生产判据回锚02篇；三色分诊决策图401/403/500+13行排错速查总表症状→第一查→哪篇哪节汇总本夹十篇深化只锚不重讲）+13/03 自定义Handler 436→519行+83（事件顺序≠业务顺序onStop落账内层先停外层后停实测+ChatClient观测observe(()→advisorChain.nextCall)包整条链sources实证；Handler慢IO拖垮请求onStop sleep300ms→stop耗时310ms在调用线程；Handler单例实例字段串台状态三放位判据表Context/分组key并发容器/只读计数；事件收集三形态内存List无界OOM/环形缓冲丢最旧/Sink策略显式+Sink五API丢失语义表unicast/multicast/directAllOrNothing一个慢全体丢/directBestEffort慢的丢自己/replay().limit(N) reactor-core javap+sources实证+FAIL_FAST vs busyLooping判据+选型决策图）+06/05 PubSub+85（消息不持久官方fire-and-forget原文+重订阅纪律sources实证listenTo每次订阅新建容器doFinally→destroyLater订阅流终止即销毁框架不重订Lettuce重连≠重订阅Mono.defer+listenToChannelLater+retryWhen骨架与叠订分界+publish返回0也算成功官方返回值口径集群只计同节点返回值当告警信号不当投递凭证+SCAN四条保证与MATCH是出口检票不是性能开关服务端仍遍历全库+三问定档收窄判据广播热更新/配置失效通知白名单+分片PubSub spring-data-redis 4.1.0无API实证）+06/10 键空间通知+90（默认全关第一动作查配置位K/E至少其一CONFIG SET重启失效集群事件节点私有；过期事件不踩点惰性+定期抽样两条删除路径significant delay原文短TTL高频写重灾区；expired无value影子key模式TTL错开+60s缓冲；通知驱动替代定时器三向偏差丢/重/迟补偿判据表+四档分工总账+三向偏差flowchart）；**顺手修订两处（范围精确限定非纠错轮）**：13/10「Registry吞Handler异常静默失效」按实证口径修订5处+2个校准块——Registry不兜底异常直接上抛打挂请求sources实证notify零catch与13/02§2.11机制矩阵互锚测试定位升级为拦会打挂生产请求的观测bug的闸门；06/03自测题1%→0.81%单数字；三检与锚点终验全绿
> - [x] 迭代64 第二十五批（13夹收官+06/09夹开荒六篇+1处顺手修订，7文件+694行净增）：06/11 对象映射+112（无参构造缺失 MappingInstantiationException/双@Id 启动抛 MappingException 源码278行/@Id 缺席 setId 静默跳过 converter 源码438-441 实证+索引与实体两条数据链「查得到id映不出对象」根因配对索引维护寄生在转换器上源码256-261 实证+TTL 三层来源 @TimeToLive supersedes > @RedisHash(timeToLive) > 不过期两条 javadoc 原文+每次 save=DEL→HMSET→EXPIRE 重设读不续命源码231-238+save 完整落库六步账含 PHANTOM_KEY_TTL=300 常量真值幽灵 key+300s/IndexWriter 源码226-262 逐行+索引写放大算术式 N 字段每保存1+N条+基数判据 flowchart+仓储抽象该破六症状判据表破而不弃双注入）+06/12 批量管道+100（Flux.concat 是排队不是管道三档往返账 concat=50×RTT/flatMap≈波数×RTT/multiGet=1条命令+真批量自查三问+编链混 block 两种后果 EventLoop 抛 IllegalStateException/漏检线程把复用连接卡成单行道+10万元素一次 pipeline 双账客户端出站缓冲/服务端全库排队尾延迟+分批判据三要素+**响应式栈无事务 API javap 负向实证** ReactiveRedisOperations 与 ReactiveRedisConnection 双双 multi/exec 0命中事务格划掉原子组合只剩 Lua+pipeline/事务/Lua 五维矩阵 MULTI 盲排队软肋+四种源形态配刀表 partition+concatMap/bufferTimeout/window/flatMap(fn,concurrency)+批量大小即背压窗口大小）+13/05 前端展示+101（推送三档全量/增量/快照+delta+断线续传两层模型协议层 Last-Event-ID+数据层保留窗口+指出现有端点一帧 id 都没配精确续传第一步是配单调 id+replay().limit(int) 条数窗口循环新闻屏 vs limit(Duration) 时长窗口牛奶保质期及重连空洞根源 /tmp 实测 limit(3) 旧事件照回放 limit(200ms) 过窗即空+事件取舍四档表+bufferTimeout 容量/窗口谁先到谁触发 /tmp 实测+16.7ms 三本账互锚+事故反查×3 大屏拖垮业务背压缺失三失守点/敏感参数泄露脱敏收口错层/重连重复或空洞）+13/12 综合实战+87（**上线自检 12 问**本夹深水区总索引验收单每问带正本锚点异常自吞/名单快照/onStop 慢IO/丢失语义/标签四问/脱敏收口/usage 中断对账/终止三值分桶/孤儿基线/检索归因/开销实测/落账序续传+观测栈开销账单次巡检≈8观测四出口分账内存网络存储三向测量法不编数字+单机到多实例状态搬迁清单借 08/11 三类判据盘 6 项状态搬事实不搬计数不碰自持）+09/00 SDK形态152→239行+87（starter 与裸依赖混引版本漂移 BOM 一把锁 starter pom 无 version 实证+把裸库当框架用 Bean 只有组件扫描/自动配置两条来源 jar tf 一分钟判定法+parent 不是唯一 BOM 入口 scope=import 入赘vs抄目录类比本仓 pom 双轨活例+SDK 形态四象限总览表判据「new 的活最后归谁」）+09/01 自动配置机制236→443行+207（SPI 文件两种静默死法三次 /tmp 实跑全 0 退出码查无此类+4.1.0 jar spring.factories 仍在但无 EnableAutoConfiguration 键机制史+@ConditionalOnMissingBean 写进用户配置类=时序赌局双注册实跑对照源码链 REGISTER_BEAN 逐方法求值+deferredImportSelectorHandler+@ConditionalOnClass name 拼错整段静默蒸发两条防线+--debug 报告读法四段台账短类名vs全限定键名+#方法名形态+排除三层注解与属性合并不覆盖实跑三项同单+**反直觉发现 exclude 类路径不存在类名静默接受** isPresent=false 连无效判定都轮不到只有存在但非自动配置类才抛 handleInvalidExcludes 字节码闭环）；顺手修订（主会话，单句范围）：09/01 §5 与定位块两处「快速失败」旧表述按实证修订并加 ★ 口径校准块；三检与锚点终验全绿
> - [x] 迭代65 第二十六批（06夹收官+09夹续开荒六篇，6文件+639行净增）：06/00 总览235→336行+101（**全夹17篇知识地图**——一句话学什么+卡住跳哪+各篇深水区节号落点逐篇通读后落表+学习态持久化坑 redis 镜像默认只开 RDB AOF 默认关 docker restart 与 rm 数据结局分叉图学习态三口径+模板泛型与序列化不对称坑两把模板两套翻译官 JDK 序列化 \xac\xed 魔数指纹跨模板读安静返回 null 判据一个 key 域一把模板）+06/01 整合底座208→313行+105（惰性建连 sources 逐行 afterPropertiesSet→start() 只造零件不拨号 SharedConnection.getConnection() 锁内 if(null) 建连——起服务快≠连得上 health 探活=真网络往返判据先 curl health；序列化器配错两面 key 级混搭静默 null/value 级跨模板反序列化炸；共享原生连接 shareNativeConnection 默认共享一条泄漏侧每请求 new 工厂 SmartLifecycle 无人回收与独占侧订阅专用连接互锚 05 篇容器销毁实证；**Lettuce 唯一响应式正本 javap 实证** JedisConnectionFactory 只实现同步接口全仓 JedisReactive* 零命中 Jedis 未死只是同步栈存量选项；连接工厂定制点三维度含新发现 spring.data.redis.lettuce.read-from 真实键 sources 行号+ReadFrom 五常量 javap+Boot4.1 三钩子签名）+06/08 线程模型204→354行+150（EventLoopGroup 共享与独占——ClientResources 机房底座默认各 max(2,cores) 条 RedisClient.create() 无参各起一套多工厂=重复线程组资源浪费源+Boot 自动装配 ClientResources 注入代码+publishOn 挂载位置判据单元素后处理>毫秒级才挂；超时三档 Lettuce 真身建连 SocketOptions 默认 10s/命令 RedisURI 默认 60s+**TimeoutOptions.DEFAULT_TIMEOUT_COMMANDS=false 纯 Lettuce 响应式路径传输层不强制超时 Boot 源码替你开 enabled()自建工厂手写 ClientOptions 该保险不自动带**/断连收尾 Boot 默认 100ms quiet period 无 yaml 键；熔断降级三层落点 DisconnectedBehavior.REJECT_COMMANDS 断连第 0 毫秒 fail-fast/Mono.defer 熔断闸门概念代码 Resilience4j 标需引依赖/fail-open-closed 语义层互锚 09 篇；事故反查×3 连接池打满共享模型下多为误诊/订阅连接独占毛刺/command 超时配错当重试用=全体罚时钉死 P99）+06/16 上生产最小集326→403行+77（**上生产自检 20 问**全夹深化判据收拢 UNLINK 分级/诊断闭环/TTL 纪律/锁泄漏指纹看门狗/PEL 回收/重订阅/三向偏差/背压窗口/索引写放大/线程组共享/三档超时/fail-open-closed 每问带正本锚点专科检查单vs入院总检表分工+内存三类隐形常驻账 keyspace 注册表/索引 Set/幽灵 key 收拢自 11 篇六步账含增长曲线巡检判据+多实例拓扑红线汇总表 PubSub 同节点/Stream 同槽/GEO 单 key/大 key 集群不解决/db 非隔离/连接数公式）+09/03 自定义Starter+93（命名错位官方保留 spring-boot-starter- 前缀错戴帽子三笔账冒充官方/撞名/检索污染；滥加 @ComponentScan 绕过 imports 候选名单与 MissingBean 让路契约 /tmp 正反实跑反面 3 Bean 硬碰硬 NoUniqueBeanDefinitionException 正道正确让位互锚 01 篇时序赌局；属性元数据缺失两路 processor 与 additional json+ignoreUnknownFields 默认 true javap 键拼错静默回落；分层解剖官方 starter 空壳 jar 实测 jar tf 零 class 拆两层换回三样自由+**Maven 托管版本高于一切实测定律** BOM 6.2.17 静默覆盖手写 7.0.8 报错原文入文推论三连 starter 内不写版本/消费者 BOM 必覆盖/真漂移面在 BOM 不管辖坐标 langchain4j starter pom 钉死 3.5.13 反面教材）+09/04 条件装配与启动加速+113（条件叠太多 AND 一票否决报告逐行对账 /tmp 一过一败双条件原文+排查动线决策图；@Bean 方法内 if-else 手工分支三笔代价报告不可见/不可排除/不省解析 /tmp 实测条件版缺席有登记 vs 手工版 Unconditional 零痕迹；matchIfMissing 默认 false 静默分叉同一 jar 差一个属性两次启动实测+设值决策表总开关 true/增量特性 false+附赠实测 @Lazy 用户 Bean 定义仍被 MissingBean 看到双注册担心不成立；启动加速真实杠杆——lazy-initialization 同应用对照实测 refresh 1007→815ms 实例化步 317→142 条件报告照常评估+耗时测量法 BufferingApplicationStartup/StartupStep/TimelineEvent 全家桶 javap+/actuator/startup 只认 BufferingApplicationStartup 字节码实证+AOT×条件评估实证到 AotDetector/SpringApplicationAotProcessor/ConditionEvaluationReportLoggingProcessor 深层行为链标注工作假设未端到端实测诚实声明+spring-boot-autoconfigure-processor 专用 APT langchain4j pom 在用 jar 未下载显式标注）；三检与锚点终验全绿
> - [x] 迭代66 第二十七批（06夹与09夹双双收官六篇，6文件+696行纯增；末代理安全分类器限流复核跳过由主会话加强验证后收官）：06/14 综合实战+113（实战代码过自检与16篇分工声明那边=入院总检表这边=取舍说明书+7条已体现判据与8条学习态故意省略清单显式交代省了什么生产态在哪篇补+状态key无会话隔离前缀多用户互踩三段式判据含Cluster {} 同槽提醒+并发写覆盖last-write-wins四级手段表条件写Lua→版本号乐观锁→分布式锁→排队按冲突频率选级+演进差距六维雷达七行差距表锚项目13事件溯源与21 ADR方法论）+06/15 深化专题+215（CommandListener命令级观测钩子行车记录仪——接口三default方法与事件载荷全签名注册路径实证ClientResources.Builder无入口唯一入口AbstractRedisClient.addListener+spring-data桥getRequiredNativeClient+时序纪律监听器在连接创建时被捕获晚注册不生效源码实证+与观测体系三层分工+钩子拿不到Observation Context边界；Lua返回类型映射全表三站快递类比+DefaultReactiveScriptExecutor#eval三关键行源码注释EVALSHA先行/NOSCRIPT沿异常链降级/returnsRawValue跳过再加工+六行映射表+**Lua false经BooleanOutput落成Boolean.FALSE非空流**状态机nil→safeSet(null)→FALSE源码链与Lua数值截断三个实战后果+Test15Script可跑对照；ZADD XX续租影响行数=失锁探测停车补缴类比+Redlock论战一句话不引入仲裁+选读判据三条工程信号谁现在跳何时必须回来）+09/02 ConfigurationProperties+83（环境变量映射边界SPRING_AI_OPENAI_BASE_URL规范形态是BASEURL去中划线带下划线BASE_URL靠LEGACY兼容形态也能绑定SystemEnvironmentPropertyMapper产出4候选名sources源码级实证yaml四形态全绑base.url点号拆层不绑——宽松的是书写形态不是键名结构+@DefaultValue三层语义实测未配→默认值配空→空串配null→空串非null非默认OriginTrackedYamlLoader源码实证并修正本篇三条旧口径无参@DefaultValue在4.1.0任何类型上启动失败/record与setter缺配均静默取类型默认值String→null int→0+record vs setter取舍账+additional json hint机制双源合成管线Boot自家jar双实证processor不为enum生成hints实证）+09/05 配置校验+103（两个静默开关无@Validated静默绑定+有@Validated但validation四件套不在classpath同样静默三组合/tmp实测；校验失败真实形态完整报错原文Property/Value/Origin/Reason四行一组Origin精确到文件行列多违规一次列完+异常链三件javap实证；单位绑定Duration裸数字按毫秒9→PT0.009S/DataSize按字节@DurationUnit压不住ISO-8601七行实测表；优先级全景六来源让位链实测命令行>SPRING_APPLICATION_JSON>-D>环境变量>yaml>代码默认+profile专属压基础实测；热生效边界Boot4.1两jar grep refresh=0实证核心无@RefreshScope属spring-cloud-context如实声明+/actuator/env只读体检镜）+09/07 SDK化收官+85（三归置收拢对照表全教程SpringAI用法逐条归置starter/直接依赖/内部门面判据配置面应用级+决策动线flowchart；Advisor全局单例共用会话状态污染SDK化放大危害半径每请求状态正规通道ChatClientRequest.context()/mutate() javap原文+SDK侧三条纪律；版本升级观察清单javap拦得住签名破坏拦不住行为漂移五项清单；三家@Tool同名不同命对照表三框架包路径与属性集全实证→core零注解+每框架薄适配+门面先行）+09/08 发布与多项目复用+93（发布不可变纪律重发版本=裂脑缓存机器旧字节vs干净CI新字节+resolver release缓存即终态+_remote.repositories记账实证+私服策略四维度发错→补丁+enforcer拉黑而非删坐标；BOM发布策略锁家族全量/放Boot BOM已管的不重复锁否则import顺序成隐式仲裁/成员发版当天升BOM；三种复用形态五维对比表git subtree/monorepo多模块/私服构件三条结构性判据+选型决策flowchart；事故反查×3 SNAPSHOT进生产updatePolicy轮询穿透dependency:tree取证/私服断网全员卡死先分错误类别mvn -o应急治本HA+proxy缓存+本地仓库是缓存不是备份/semver区间静默穿透[1.2,2.0)取最高LATEST已废弃effective-pom现形——收束句三种不可复现根治都是把确定性写进坐标；spring-ai-bom pom实测163构件登记）；三检与锚点终验全绿。**06 夹 17/17 与 09 夹 9/9 深化完毕**
> **续做协议**：每轮 = 缺口分析 → 铁律 0 javap 实证 → 写作（教材元素律六层 + ≥3000 字 + ≥2 Mermaid）→ 双自检（check-md-structure + check-mermaid-audit）→ git 提交（前缀「教程知识补充·迭代N：」）；中断后读本卡找首个 `[ ]` 继续。**批次主体裁定（2026-10-22 用户两度重申）**：每轮交付物 = 已有文档的新知识点小节 + 新文档（新技术/新方向调研落地），汇报以新增知识点开头；路径/锚点/实证口径等纠错类仅顺手附带、不进批次主题与提交消息头条、禁止专门组织纠错轮次。


# ✅ 教程 28-HttpExchange声明式客户端（2026-10-17 用户立项"从零开始系统学习 HttpExchange，不断进阶到企业级真实可用"并当日收官；7 篇全 ✅，明细以 git log「HttpExchange教程：」系列提交为准）

> **场景**：读者此前没学过声明式 HTTP 客户端；教程从零起步（是什么/为什么/第一个能跑的客户端）→ 系统 API 全量（注解/参数/返回类型/适配器）→ 错误处理 → Boot 4.1 分组自动装配 → 企业级实战（弹性/可观测/微服务通信）。贯穿示例 = user-api 用户服务（与 /tmp/httpx-demo 实证工程同构）。
> **写作规范**：教程篇适用「教材元素律」六层 + WRITING-STYLE §1.5 教程篇档 + 初学者适配模式（PLAN 头部五件套）；每篇 ≥3000 字 + ≥2 Mermaid（首行 init curve basis、LR 优先）；API 规格表全部以本地 jar javap 实证（spring-web/webflux 7.0.8 + Boot 4.1.0）；代码标注 `// Spring Framework 7.0.8` / `// Spring Boot 4.1.0`。
> **续做协议**：读本卡实证清单 → 写作中随时 javap（jar 在 `/Volumes/data/software/maven/repository/org/springframework/`）+ 回查 `/tmp/httpx-src/`（已解 sources：spring-web annotation/invoker/registry + Boot service 包 + HttpClientsProperties 等）+ `/tmp/httpx-demo/`（实证工程：pom=starter-webflux+spring-boot-webclient+spring-boot-http-client；server=UserApiController 18081；WhiteBox/WhiteBox2/PropsProbe 为排查实验）。每完成一篇 git 提交（前缀 `HttpExchange教程：`）；全部收官后同步 docs/README.md（目录树+索引+篇数）与 CLAUDE.md（教程 28 夹计数+跨包通信条文锚点回填）。
>
> **实证 ground truth（javap/源码/端到端实测，写作时逐条引用）**：
> 1. `@HttpExchange`（TYPE+METHOD，since 6.0）属性：`value`(↔url 别名)/`url`/`method`/`contentType`/`accept`/`headers`(6.2)/`version`(7.0)；类型级表达公共属性方法级继承；接口可被 @Controller 实现做服务端（双端契约）
> 2. 方法注解属性不对称（易错）：`@GetExchange`=value/url/accept/version（无 contentType/headers）；`@PostExchange/@PutExchange/@DeleteExchange/@PatchExchange`=value/url/contentType/accept/headers/version
> 3. 参数九路（HttpExchange javadoc 权威表）：URI/UriBuilderFactory/HttpMethod/@RequestHeader/@PathVariable/@RequestBody/@RequestParam/@RequestPart/@CookieValue ↔ invoker 包同名 *ArgumentResolver
> 4. 返回类型两族：阻塞（HttpExchangeAdapter：void/T/HttpHeaders/ResponseEntity<Void>/ResponseEntity<T>，均可 Optional 包装——HttpServiceMethod asOptionalIfNecessary）；响应式（ReactorHttpExchangeAdapter：Mono<Void>/Mono<T>/Flux<T>/Mono<HttpHeaders>/Mono<ResponseEntity<Void>>/Mono<ResponseEntity<T>>/Mono<ResponseEntity<Flux<T>>>）；分支判据 `adapter instanceof ReactorHttpExchangeAdapter`（HttpServiceMethod:98）——**阻塞适配器+Mono 返回=运行期当 body 反序列化失败（坑）**；无 CompletableFuture 支持
> 5. `HttpServiceProxyFactory`：`builderFor(HttpExchangeAdapter)`（主线）/`builder()`（空）；Builder 链：exchangeAdapter/exchangeAdapterDecorator/customArgumentResolver/conversionService/httpRequestValuesProcessor/embeddedValueResolver/proxyFactoryCustomizer→build；`createClient(Class)`；旧名 forClient 已不存在
> 6. 适配器三件套：`WebClientAdapter.create(WebClient)`（响应式，spring-webflux）/`RestClientAdapter.create(RestClient)`（阻塞，spring-web）/`RestTemplateAdapter.create(RestTemplate)`（阻塞）；装饰器基类 HttpExchangeAdapterDecorator + 官方 NotFoundRestClientAdapterDecorator（404→null/404 entity）
> 7. 异常两族（同构）：RestClientResponseException（getStatusCode/getResponseBodyAs(Class)/getResponseBodyAsString）←HttpClientErrorException（13 嵌套子类 BadRequest/NotFound/…）+HttpServerErrorException（5 子类）+UnknownHttpStatusCodeException；响应式 WebClientResponseException 同构（BadRequest 等嵌套子类实测存在）
> 8. registry（Spring 7.0 新，`org.springframework.web.service.registry`）：`@ImportHttpServices`（repeatable，放 @Configuration；value↔types 别名；`group()` 默认 DEFAULT_GROUP_NAME="default"；basePackages/basePackageClasses 扫描；`clientType()` 三态 REST_CLIENT/WEB_CLIENT/UNSPECIFIED，默认 UNSPECIFIED→RestClient）；HttpServiceProxyRegistry.getClient(Class)/getClient(group,Class)/getGroupNames；代理直接注册为 Bean
> 9. Boot 4.1 自动配置（since 4.0.0）：`spring-boot-webclient` 模块 ReactiveHttpServiceClientAutoConfiguration（@ConditionalOnClass(WebClientAdapter)+@ConditionalOnBean(HttpServiceProxyRegistry)）→ Properties*Configurer(order=HIGHEST_PRECEDENCE，先) + Customizer*Configurer(order=0，后)；`spring-boot-restclient` 模块阻塞侧同构（RestClientCustomizer order=0）；模块含在 spring-boot-webclient/restclient artifact，**starter-webflux 不带，需显式加依赖**
> 10. 按组配置前缀 = **`spring.http.serviceclient.<group>.*`**（HttpServiceClientProperties bind 源码实证；bind 的 map value=HttpClientProperties：继承 HttpClientSettingsProperties[connectTimeout/readTimeout/redirects/cookieHandling/ssl] + baseUrl/defaultHeader/apiversion）。**注意 ≠ 网传 spring.http.service.client**（属性漂移防坑）
> 11. ★ 按组超时覆盖陷阱（端到端实测 4.1.0）：Customizer*Configurer(order=0) 会把**全局 ClientHttpConnector Bean**（ReactiveHttpClientAutoConfiguration @Lazy 产出，经 WebClientAutoConfiguration 的 @Order(0) lambda customizer）重新 `builder.clientConnector(...)` 装回组 WebClient——**按组 connect-timeout/read-timeout 被覆盖失效，base-url/default-header/apiversion 不受影响**（lambda 只动 connector）；全局配置正确前缀 = **`spring.http.clients`（复数，HttpClientsProperties @since 4.0.0）**。**对策（实测生效）**：自定义 `WebClientHttpServiceGroupConfigurer` order>0（排 Customizer* 之后）按组重建 connector（ClientHttpConnectorBuilder.reactor().build(HttpClientSettings)）
> 12. 白盒实证：`ClientHttpConnectorBuilder.reactor().build(settings readTimeout=500ms)` → 请求 2s 接口 631ms 抛 WebClientRequestException（cause=io.netty.handler.timeout.ReadTimeoutException）——connector 层机制正常，陷阱纯在装配层
> 13. 版本史（官方 Release Notes 为证，链接 https://github.com/spring-projects/spring-framework/wiki/Spring-Framework-7.0-Release-Notes）：6.0 引入 @HttpExchange+手工装配 → 6.1 加 RestClient/RestClientAdapter/@EnableHttpClients → 7.0 @EnableHttpClients 移除换 @ImportHttpServices 分组制 + version() API 版本化
> 14. 实测冒烟输出（/tmp/httpx-demo run2）：get(1)→UserDto[id=1, name=xiaobai…]；404→WebClientResponseException.NotFound(status=404, body 可读)；500→InternalServerError；base-url 从 yaml 生效调通
>
> **篇目（7 篇）**：
> - [x] 00-开篇：声明式HTTP客户端全景——接口即契约
> - [x] 01-第一个声明式客户端：手工装配跑通
> - [x] 02-契约注解与参数绑定全解
> - [x] 03-返回类型矩阵与适配器选型
> - [x] 04-错误处理与状态码工程
> - [x] 05-Boot自动装配：分组注册与按组配置
> - [x] 06-企业级实战：弹性、可观测与微服务通信

# ✅ 图表选型体检与 timeline 全体系清零（2026-10-16 用户立项"选择合适的图讲解明白对应的知识点"并当日收官；登记 = F6）


> **收官结果**：全仓 mermaid timeline 图块 **92→0**（教程 17 / 项目 69 / 前沿 6 / README 1，26/27 夹此前已清）；冲突文字 70+ 处全部同步改写（验收清单指称改"演进路线表"等，21 夹与禁令相反的验收条目反转）；教程夹 8 张"多角色交互误画流程图"改时序图（171→182 张）。顺带清零**全项目板块存量 B1 光杆子链 27 处 + 6 处真实表格列数缺陷**（28/30 夹迭代路线表缺行号列、01 夹黏连行、30 夹裸竖线；全部经 HEAD 对照实证为既有问题后修复）。终检：全仓 audit 阻断 0（T1 含内）、教程/前沿/README 结构自检 0、项目结构自检余量 15 条均为 HEAD 既有启发式误报（04/08 夹跨节"步骤 N"重号、01 夹 bash 输出块内 `##`），未动。
> **改判留档**：15 夹批量合并图保留 flowchart（数据管道豁免）；27 夹管控分离图保留 flowchart（分层即本篇教学主体）；疑似档 4 张（00/09:1198 管控分层、08/10:640 四链分类、05/10:63 三层拓扑、11/02:14 已随对图转时序）复核后处置。

> **体检结论（2026-10-16 全仓实测）**：① 教程 913 张 flowchart 体检 = 9 张明显"多角色交互误画流程图" + 4 张疑似，光杆子链 0；② timeline 存量 92 处（教程 17 / 项目 69 / 前沿 6；26/27 夹已清）——**全部为线性演进，无一需要 flowchart，一律表格/编号列表化**（个别消息往返型换时序图）；③ 冲突文字 70 处（项目 67 + 教程 3，验收清单以 timeline 为对象须同步改写）。
> **选型判据（不新增 CLAUDE.md 条文，硬闸门已覆盖）**：交互流程→时序图；数据管道/分支→flowchart；状态迁移→stateDiagram-v2；纯线性步骤→表格/编号列表；架构分层→flowchart+subgraph。**审计脚本已加 T1 阻断项**（timeline = 阻断发现），B1 提示语已去掉 timeline 推荐。
> **批次清单**：
> - [x] 批次 0：T1 闸门 + F6 登记 + 本卡（2026-10-16）
> - [x] 批次 1：教程夹 17 张 timeline（按内容表格/列表/时序图化）+ 3 处冲突文字（commit d960119；双零验收过）
> - [x] 批次 2：教程夹 8 张交互流程图改时序图（171→182）；2 张明显档改判保留（15 夹批量合并=数据管道豁免、27 夹管控分离=分层豁免）+ 4 张疑似档复核全保留（架构/分类图）（commit 0f2d396；双零验收过）
> - [x] 批次 3：项目夹 69 张 timeline 表格化 + 67 处验收文字同步（5 代理并行 + 主会话收尾清扫，commit dd1307b … 04639b6 共 6 个）
> - [x] 批次 4：前沿夹 6 张 timeline 表格化（commit 4cdc22d；双零验收过）
> - 批次 5（可选项，未立项不做）：graph 旧语法统一 flowchart 774 处 / W1 曲线 init 回填 1435 处
> **验收（每批必跑）**：`python3 scripts/check-mermaid-audit.py <目录>` 0 阻断（T1 含内）+ `python3 scripts/check-md-structure.py --dir <目录>` 0 发现 + `grep -rnE '^[[:space:]]*timeline' <目录>` 归零；每批 git 提交（前缀 `图表选型：`）。

# ✅ AgentScope Java 框架教程夹·初学者适配批次（2026-10-15 用户指令"读者是初学者 + 不准 timeline 图"当日收官；全 26 篇全 ✅）

> **结果**：26 篇叙述层全量重构——① 定位块读者画像降门槛 + 全篇路线预告（源码深读 6 篇为"何时来读"指引型、25 篇为检索型用法）；② 术语首现白话（Mono/Flux/订阅/Builder/SPI/CAS/快照/正交/二分/frontmatter/webhook/starter/Bean/懒加载/SIGTERM 等 40+ 处）；③ 题材类比 ≥2 处/篇（30+ 条，已登记 WRITING-STYLE §5 B 区 26 夹分区）+ 失效边界随文；④ 每大节 ❓ 一问自查（全夹 50 处，自问自答一行）；⑤ 验证场景化。**timeline 全替换**：00 篇演进 timeline → 版本表（时间/版本/事件/学习意义四列）、19 篇五阶段 timeline → 验收门 flowchart（含不过门的止损/迭代支路）——全夹 grep 零残留。
> **顺带修复**：13 篇 §5 代码围栏与正文黏连缺陷；12 篇自查括号缺失；08 篇 §1 锚点 §7→§6；07 篇"物質"繁体字。
> **终检**：26 篇结构自检 0 发现 + 逐篇 mermaid 审计 0 发现 + 每篇 ≥2 图（54 张）+ timeline 0 残留。
> **适配模式沉淀**（并行会话同日写入 CLAUDE.md「读者画像裁定」，本批为其在全夹的执行实例）：叙述层五件套 + 技术层零回退；源码深读篇适配 = 加"何时来读/检索型用法"指引而非稀释深度。
> 项目 05 文档 14 篇（用户自定义机器人平台，2026-10-05 重写收官 + 2026-10-08 双改造）与项目 06 全量整改（2026-10-03，14 篇现行全规则）均已收官，可互为参照。
> **档案纪律**：已完成批次只在文末「已完成批次索引」留一行，明细以 git log 为准；规则以 CLAUDE.md 为准，两者冲突以 CLAUDE.md 为准。

# ✅ AgentScope Java 框架教程夹·源码深读批次（2026-10-15 用户追加"继续深化和补充"并当日收官；26 夹 20-25 篇全 ✅，全夹 26 篇）

> **结果**：源码深读 6 篇全 ✅（20 ReActAgent主循环与事件管线 / 21 工具系统管线 / 22 中间件链与钩子体系 / 23 AgentState快照与状态管线 / 24 HarnessAgent组装与记忆压缩管线 / 25 架构模式取经手册收官），新增 12 张 Mermaid；CLAUDE.md/README 已同步 26 篇口径（README 顶部总数实测修正为 328 篇）。**实证基线**：sources jar 双拉（core/harness 2.0.3-sources）解压 `/tmp/as-sources/`（574 文件；ReActAgent 5355 行/HarnessAgent 2922 行/Toolkit 1060 行），一切 file:line 与签名以 sources 2.0.3 为准。
> **一手实证沉淀（升级 2.1 前必读，25 篇 §5 有源码级升级五步）**：call/streamEvents 双入口统一内核（`buildAgentStream` Flux.create+三 Context key）；`GracefulShutdownMiddleware` 构造器隐式插链头；`CallExecution` 每调用作用域 + doCallInner 五路分发；块级事件 Start/Delta/End 切换即收口 + `__` 前缀隐藏；工具六道检查 + 五层装饰（boundedElastic/timeout/retry jitter0.5/停机 race `firstWithSignal`）+ 并发安全连续段分区；meta tool 实名 **`reset_equipped_tools`**（非 reset_tools）+ `ToolGroupScope` 仅 META/EXTERNAL（无 SESSION，回修 04/17 篇）；钩子体系 `@Deprecated(forRemoval)` 2.0.3 仍被主循环内部使用；**同会话串行门**（`serializeOnKey` 无锁 FIFO 尾随链）；`JsonFileAgentStateStore` 不支持 CAS（多副本 last-writer-wins）；APPEND_MERGE 用 loadedContextSize 切增量；legacy 升级权限静默落默认；HarnessAgent=inner ReActAgent.Builder 门面 + 17 中间件注册序即运行序；压缩动态阈值=窗口−reserved(20K) + 安全切点防劈 ASSISTANT/TOOL 对 + 滚动复合摘要；80K 字符卸载+2K 预览。
> **续做协议**：升级新版本按 25 篇 §5「源码级五步」执行（jar tf diff → 五个决定性行为点核对 → 工具契约复查 → 状态格式 round-trip → 01 篇冒烟+20 篇事件断言）；源码回查 `/tmp/as-sources/`。

# ✅ AgentScope Java 框架教程夹·进阶批次（2026-10-14 用户追加并当日收官；企业级使用 + 工业级落地，篇目 15-19 全 ✅，全夹 20 篇）

> **结果**：进阶 5 篇全 ✅（15 企业级架构与管控分离 / 16 多租户平台化落地 / 17 安全纵深与合规生产化 / 18 可观测成本治理与高可用 / 19 工业级项目落地方法论与实战蓝图），新增 10 张 Mermaid（全夹 41 张）；CLAUDE.md/README 已同步 20 篇口径（教程 27 夹 301 篇）。素材基线：官方 going-to-production / distributed / sandbox（镜像契约+PVC）/ nacos·higress·scheduler 三篇 / session-chat 最佳实践（AgentSession=文档站超前已标注）/ integration 总览。
> **新增实证**：`agentscope-extensions-nacos:2.0.3` 已拉取（a2a/prompt/skill 三子模块）；`AgentProtocolTaskClient`/`RemoteEventCodec` 等 subagent/protocol 8 类 2.0.3 存在；`GracefulShutdownManager` 家族 10 类（core/shutdown）javap 实证（getInstance/setConfig/isAcceptingRequests/ShutdownStateSaver）；`ControlPlaneStores` 判定文档站超前。

# ✅ AgentScope Java 框架教程夹·基础批次（2026-10-14 用户立项并当日收官；本卡留档要点，明细以 git log「AgentScope教程：」系列提交为准）

> **结果**：`docs/教程/26-AgentScopeJava框架/` 15 篇全 ✅（约 5.5 万字 + 31 张 Mermaid 图），CLAUDE.md/README 已同步 27 夹 296 篇口径；全夹双检 0 发现（结构自检 + mermaid 审计逐篇过）。教程 26 夹 = 阿里停更 Spring AI Alibaba 转向 AgentScope 后的框架教材主线，实证基线 = 本地仓库 agentscope-core/harness/redis 扩展 2.0.3 jar javap + 官方 88 篇中文文档 2026-10 快照。
> **篇级清单（15 篇全 ✅）**：00 框架全景与选型定位 / 01 环境搭建与第一个智能体 / 02 消息模型与事件流 / 03 ReActAgent内核与模型层 / 04 工具系统全解 / 05 中间件五阶段 / 06 权限系统与HITL / 07 状态持久化与会话 / 08 工作区与文件系统 / 09 记忆与上下文工程 / 10 子Agent编排 / 11 沙箱与技能体系 / 12 计划模式与任务管理 / 13 SpringBoot集成与Channel网关 / 14 架构师收官（知识地图+生产检查单+选型对照+版本差异终表）。
> **实证沉淀（升级 2.1 前必读，14 篇 §5 有终表）**：文档站超前能力在 2.0.3 GA jar 不存在——`AgentSession`/SessionLog(EVENT_LOG)/`prepareRun`/`prepareCall`/`runId`/`onAgentStateReady`/`activePoints`/`contextSource`/`instruction`/`legacySessionHistory`；反向差异——`@Tool.strict()` 存在未列、`MemoryConfig.sessionRetentionDays` 存在未删、`MiddlewareBase` 钩子一律四参。已拉取 jar：core/harness/extensions-model-openai/extensions-redis 均 2.0.3。
> **续做协议**：升级新版本时按 14 篇 §4「升级方法论」执行（jar tf diff → javap 核对 → 终表逐行过 → 01 篇 FirstAgent 冒烟）。

# ✅ LangChain4j 27 夹·初学者适配改版（2026-10-15 用户指令"读者是初学者 + 不准 timeline 图"当日收官；全夹 21 篇）

> **结果**：① 进阶 5 篇（16-20）叙述层全量重构——读者画像改初学者、术语白话先行、每节末一问自查（S16）、✅ 验证场景句（S09）、题材类比 ≥2 处/篇（军事参谋部/合租公寓/城堡纵深/门禁卡/菜谱刻墙/bulk 物流/坏指示灯，已登记 WRITING-STYLE §5 B 区）；技术层零回退（API/代码/★/验证原样）。② **timeline 全禁落地**：全夹唯一一处（00 篇版本演进）改三列表格，数据零丢失（禁令条文并行会话已入 CLAUDE.md 212/223/273 行）。③ 六篇单图缺口补齐（05 记忆读写时序 / 06 解析流水线 / 07 递归降级链 / 09 default 分层 / 11 MCP 连接生命周期 / 14 reprompt 循环）——全夹 21 篇每篇 ≥2 图（45 块审计 0 阻断）。④ CLAUDE.md 新增「读者画像裁定」（初学者起步，取代"面向中高级开发者"旧口径）。全夹结构自检 0 发现。
> **续做协议**：后续任何 docs 改版按 CLAUDE.md「读者画像裁定」执行；新类比先登记 WRITING-STYLE §5 再使用。

# ✅ LangChain4j 框架教程夹·进阶批次（2026-10-15 用户追加"继续深化，我要企业级的方案"并当日收官；企业级 5 篇 16-20 全 ✅，全夹 21 篇）

> **结果**：`docs/教程/27-LangChain4j框架/` 16-20 五篇全 ✅（约 3.8 万字 + 10 张 Mermaid；物理序=阅读序：16 管控分离与模型网关 / 17 多租户与配额治理 / 18 安全纵深与合规生产化 / 19 可观测成本治理与高可用 / 20 工业级落地灰度评估与数据飞轮）；CLAUDE.md/README 已同步 21 篇口径；全夹 21 文件双检 0 发现（结构自检 + mermaid 审计）。一手实证沉淀：`InvocationContext`/`InvocationParameters` 类型化通道（AiService 方法参数注入 + 工具方法注入 + 构建期豁免，`DefaultAiServices:217`/`AiServiceValidation:205`/`DefaultToolExecutor:351` 源码级）；`systemMessageProviderWithContext(Function<InvocationContext,String>)` prompt 灰度正道；`BatchChatModel` SPI 四方法 + 七态（EXPIRED 态）+ `OpenAiOfficialBatchChatModel` beta 实现唯一性；`RoutingChatModel` 四行为合同（ROUTE_ATTRIBUTE 持久化/工具循环粘路由/能力感知换道/异步 fail-loud）+ `DecisionModelChatModelRouter` 全语义（minProbability 需概率报告否则 IllegalStateException）；`OpenAiChatModel.timeout` 单值双写默认 connect 15s/read 60s + `maxRetries` 默认 2；reactor 三适配器 SPI 引入即生效；`OutputGuardrailResult.blockRetry()` 等。
> **实证基线增量**：本轮补拉 `langchain4j-http-client:1.22.0`（HttpClient SPI 层）。其余见下方新增实证行。
> **续做协议**：升级新版本时除 15 篇 §3 四步外，重点复核进阶批次版本锚（上结果行列出的全部 API——官方文档覆盖薄，jar 是唯一真值）。

> **背景与定位**：基础 16 篇（00-15）当日收官后，用户追加企业级深化批次——把 01-15 篇沉淀的"坑位清单"升格为"完整生产方案"。篇目结构与 AgentScope 进阶 5 篇（15-19）同构：管控分离 → 多租户 → 安全 → 可观测高可用 → 工业级落地；每篇以 LangChain4j 特性（双轨/零观测/声明式/beta 治理）为本，对照体系内项目 05（gateway 管控分离）与教程 13/14 夹（观测/治理）。
> **篇级清单（5 篇）**：16 企业级架构：管控分离与模型网关（RoutingChatModel/DecisionModel 路由家族 + HTTP SPI 生产配置 + KV Cache + 门面层）/ 17 多租户与配额治理（listenerAttributes 租户标签 + 记忆分片 + RAG filter 越权防御 + 配额闸门 + 成本归因）/ 18 安全纵深与合规生产化（注入威胁模型 + Guardrail 纵深矩阵 + 工具权限分级 + 审计链）/ 19 可观测成本治理与高可用（四层观测生产化 + BatchChatModel 降本 + 故障矩阵与降级）/ 20 工业级落地：灰度评估与数据飞轮（Prompt 版本灰度 + 评估自建 + reactor 适配 + 升级方法论生产化）。
> **新增实证（2026-10-15 本轮 javap）**：补拉 `langchain4j-http-client:1.22.0`（SPI 层：`HttpClient`(execute/executeAsync/stream)/`HttpClientBuilder`(connectTimeout/readTimeout)/SSE 解析族/`LoggingHttpClient`）；core 新证——`JdkHttpClientBuilder` 四旋钮（connectTimeout/readTimeout/streamingBufferSize/httpClientBuilder(HttpClient.Builder)）；`RoutingChatModel$Builder`（route 三重载/router/defaultRoute）+ `ChatModelRouter` 接口 + `ChatModelRoute`(name+descriptions) + `ChatModelRoutingResult`(route/defaultRoute/isDefaultRoute) + `DecisionModelChatModelRouter$FallbackStrategy`(DEFAULT_ROUTE/FAIL) + `RoutingStreamingChatModel$Builder` 同构；`DecisionModel`（`doDecide` 唯一抽象）；`OpenAiChatModelBuilder` 全方法（`timeout/maxRetries/logRequests/customHeaders(Supplier)/promptCacheKey/promptCacheOptions/serviceTier/listeners`）；`OpenAiPromptCacheOptions`（MODE_IMPLICIT/EXPLICIT + TTL_30M + implicit()/explicit()）；`BatchChatModel` 四方法 SPI（submit/retrieve/cancel/list）+ `BatchRequest<T>`；`ChatRequestOptions`（listenerAttributes + EMPTY）；guardrail 包全清单（`GuardrailsConfig`/`Input|OutputGuardrailsConfig`/`ChatExecutor`/`DirectChatExecutor`/`StreamingToSynchronousChatExecutor`/`GuardrailExecutor` SPI）；`langchain4j-reactor` 三适配器（FluxPublisherAdapter/MonoCompletableFutureAdapter/TokenStreamToFluxAdapter）。
> **写作规范**：同基础批次卡（教材元素律 + WRITING-STYLE + md-style；每篇 ≥3000 字 + ≥2 Mermaid；代码标注版本号；全部 API 以本地 jar javap 实证）。
> **续做协议**：读本卡 → 写作中随时 javap（jar 在 `/Volumes/data/software/maven/repository/dev/langchain4j/`）+ 回查 `/tmp/l4j-sources/ext/` 与 `/tmp/l4j-docs/`。每篇一 git 提交（前缀 `LangChain4j进阶：`）；收官后同步 README/CLAUDE.md 计数并归档本卡。

# ✅ LangChain4j 框架教程夹·基础批次（2026-10-14 用户立项并当日收官；本卡留档要点，明细以 git log「LangChain4j教程：」系列提交为准）

> **结果**：`docs/教程/27-LangChain4j框架/` 16 篇全 ✅（约 7.8 万字 + 29 张 Mermaid），CLAUDE.md/README 已同步 28 夹口径；全夹双检 0 发现（结构自检 + mermaid 审计逐篇过）。教程 27 夹 = Java 生态供应商中立最大 LLM/Agent 框架教材主线，实证基线 = 本地仓库 langchain4j 稳定线 1.22.0 / beta 线 1.22.0-beta32 jar javap + sources jar（core/main/agentic/mcp/open-ai 五模块）+ 官方 129 篇文档 2026-10 快照 + langchain4j-spring 仓库 tag beta32 源码。
> **篇级清单（16 篇全 ✅）**：00 框架全景与选型定位 / 01 环境搭建与第一个AI服务 / 02 消息模型与ChatModel内核 / 03 AiServices声明式智能体 / 04 工具调用全解 / 05 聊天记忆与会话管理 / 06 结构化输出与输出解析 / 07 RAG基础：摄取管道 / 08 RAG进阶：检索编排 / 09 模型供应商矩阵与适配层 / 10 SpringBoot集成 / 11 MCP协议接入 / 12 Agentic工作流编排 / 13 Agentic高级模式与子模块 / 14 可观测守卫与测试 / 15 架构师收官（知识地图+生产检查单+三方选型决策树+版本差异终表 18 条）。
> **实证沉淀（升级新版本前必读，15 篇 §5 有终表）**：双轨版本（稳定 1.22.0 / beta beta32）；`ChatLanguageModel` 已删；ChatModel 全 default + `doChat` 运行期炸弹；异步三族 fail-loud（1.20+）；`from(store,model)` 不存在；`Metadata.chatMessage()`；记忆实现在主模块+默认单槽；无 `structuredOutput(...)` builder；工具错误默认值同步/异步互为镜像且将变；`AgentListener` 工具回调实名 before/AfterAgentToolExecution；无 AgentWorkflow 新 DSL；无 FakeChatModel（测试=手写假模型+DisabledChatModel+护栏断言库）；MCP 自研协议栈（`delegateToSingleServer` 已删）；boot4 starter 编译基线 Boot 4.0.5；h2c 坑（1.22 对 http:// 发 HTTP/2 升级）；`accumulateToolCallId(false)`（DeepSeek/Qwen 流式工具必配）；决策/路由/批处理三抽象文档站零覆盖。已拉取 jar：langchain4j 全家桶（见上方实证基线行）+ `langchain4j-embeddings-bge-small-zh-v15:1.22.0-beta32`（类名 `BgeSmallZhV15EmbeddingModel`，53MB 离线模型）。
> **续做协议**：升级新版本时按 15 篇 §3「升级方法论」执行（jar tf diff → javap 核对规格参考清单 → 文档站对表 → 01 篇双 Hello World 冒烟）；写作中随时回查 `/tmp/l4j-sources/ext/`（源码）与 `/tmp/l4j-docs/`（文档；被清理则按 jsDelivr `gh/langchain4j/langchain4j@main/docs/docs/<路径>` 重下）。

# ★ LangChain4j 框架教程夹（2026-10-14 用户立项：Java 生态供应商中立最大 LLM/Agent 框架，全面调研 + 从零学习文档）

> **背景与定位**：LangChain4j 是 Java 生态最早立项的 LLM 框架之一（2023 立项）、供应商覆盖最广（20+ 模型供应商 / 30+ 向量库 / 4 框架集成 Quarkus-Spring-Helidon-Micronaut）的供应商中立 LLM/Agent 框架；1.x 稳定线月更、agentic 等新能力走 beta 线。用户要求全面调研 + 从零学习文档，目标读者达到高级 Java Agent 架构师水平。教程 27 夹 = **本体系对"供应商中立框架"的教材主线**，与 05 夹（Spring AI 机制）、26 夹（AgentScope 多智能体）构成三方参照系，15 号收官篇做三方选型对照。
> **实证基线（铁律 0 ground truth）**：本地 Maven 仓库已拉取 `dev.langchain4j` 全家桶（2026-10-14 `mvn dependency:get`）：稳定线 `langchain4j`/`langchain4j-core`/`langchain4j-open-ai`/`langchain4j-ollama`/`http-client-jdk`/`bom` = **1.22.0**；beta 线 `langchain4j-agentic`(+a2a/mcp/patterns)/`mcp`/`open-ai-official`/`spring-boot4-starter`/`observation`/`micrometer-metrics`/`reactor`/`test`/`easy-rag` = **1.22.0-beta32**。sources jar 已解压 `/tmp/l4j-sources/ext/`（langchain4j/core/agentic/mcp/open-ai 五模块）；官方 129 篇文档 Markdown 已下载 `/tmp/l4j-docs/`。
> **★ 版本差异裁定（写作时执行）**：官方文档站（main）与 1.22.0 jar 存在漂移——文档站可能引用更高/更早 API；**教程正文一切签名/注解属性/配置键以本地 jar javap 实证为准**，漂移处显式标注。已知关键版本事实：① BOM=1.22.0 但官方自己声明"多模块仍 beta32、未来可能破坏性变更"；② `spring-boot4-starter` 官方编译基线 = **Spring Boot 4.0.5**（本体系锁 4.1.0，4.x 内向后兼容，教程实操标注此差）；③ 稳定线/beta 线双轨并存是本夹固定教学点。
> **篇级清单（16 篇）**：00 框架全景与选型定位 / 01 环境搭建与第一个AI服务 / 02 消息模型与ChatModel内核 / 03 AiServices声明式智能体 / 04 工具调用全解 / 05 聊天记忆与会话管理 / 06 结构化输出与输出解析 / 07 RAG基础：摄取管道 / 08 RAG进阶：检索编排 / 09 模型供应商矩阵与适配层 / 10 Spring Boot集成 / 11 MCP协议接入 / 12 Agentic工作流编排 / 13 Agentic高级模式与子模块 / 14 可观测守卫与测试 / 15 架构师收官：生产落地与三方选型。
> **写作规范**：教程篇适用「教材元素律」六层 + WRITING-STYLE §1.5 教程篇档 + md-style；每篇 ≥3000 字 + ≥2 Mermaid（flowchart 带 `%%{init:...curve:"basis"}%%` 首行、LR 优先）；API 规格表全部以本地 jar javap 实证；代码标注 `// LangChain4j 1.22.0`（beta 模块标 `// LangChain4j 1.22.0-beta32`）。
> **续做协议**：读本卡 → 读 CLAUDE.md 路由表教程行 → 写作中随时 `jar tf`/`javap` 实证（jar 在 `/Volumes/data/software/maven/repository/dev/langchain4j/`）+ 回查 `/tmp/l4j-sources/ext/`（源码）与 `/tmp/l4j-docs/`（文档；若被清理则按 jsDelivr `gh/langchain4j/langchain4j@main/docs/docs/<路径>` 重新下载）。每完成一篇 git 提交（前缀 `LangChain4j教程：`）；全部收官后同步 docs/README.md 篇目表与 CLAUDE.md 夹计数。

## 任务总览

用户目标 = 成为顶级 Java Agent 架构师；基于 Spring Boot 4.1 + Spring AI 2.0 + WebFlux + Java 21 构建企业级文档体系，核心技术聚焦 Spring AI 2.0。四大板块定位、编写顺序 vs 学习顺序、企业级主题分配详见 CLAUDE.md「项目概述」——本文件不重复。

## 后续方向登记（2026-08-30 收束，以工业可落地为筛选标准）

| # | 方向 | 触发时机 | 状态 |
|---|---|---|---|
| F1 | 实践驱动补缺：用户按 README 路线实践项目 04/05，暴露的跑不通/不够细/缺验证是最真实缺口来源 | 用户实践开始 | ⏳ |
| F2 | 深度质量审计：新增批次的字数达标率 / 代码可编译抽检 / 死链 / 适用不适用齐备度 | 下一批文档任务时 | ⏳ |
| F3 | 时效锚点维护：EU AI Act 执法细则、MCP 规范演进、Spring AI/Boot 升级后 javap 基线重跑、国内 AIGC 标识执法案例 | 季度性 / 用户要求 | ⏳ |
| F4 | P3 候选（评测集扩增 / 教程层混沌工程 / WebRTC）——不主动做 | 用户实践中真需要 | ⏳ |
| F5 | 附录实践篇统一 testNN JUnit 形态（规则真源 = CLAUDE.md「★附录实践篇·可见输出铁律」；判据 = 读者会不会亲手跑这段 API 行为，纯讲解篇不套用）。已合规：20 / 25 / 26 三夹；待逐夹评估：21 / 22 / 23 / 24 | 按夹推进 | 🚧 |
| F6 | 图表选型体检与 timeline 全体系清零（92 处 timeline：教程 17 / 项目 69 / 前沿 6 + 冲突文字 70 处 + 教程 13 张交互图选型修正；审计脚本已加 T1 阻断闸门） | 2026-10-16 当日收官 | ✅ |

## ⚠️ 遗留待裁定清单（需用户拍板；篇内已插警示块，正文按技术层零回退未动）

1. 教程 05-Observation/02 §2.2：`startScopedSpan` 的 try-with-resources 写法在 micrometer-tracing 1.7.0 编译不过（ScopedSpan 非 AutoCloseable，官方形态 try/finally + `end()`）
2. 教程 04-企业级架构主干/04 §6.2：`multicast().onBackpressureLatest()` / `onBackpressureBuffer(256, DROP_OLDEST)` 在 reactor-core 3.8.6 不存在（真实落点 `replay().latest()`；第二参 boolean autoCancel）
3. 教程 04-企业级架构主干/03 §2.1/2.2 属性表与 02 篇实证结论（这些配置键不存在）矛盾
4. 教程 07-Kafka/09：DLT 主题命名注释 `<topic>.dlt` 与实测 `cr.topic() + "-dlt"` 不符；§8"无限重试"与实测"默认 9 次后跳过"有出入
5. 教程 08-架构师进阶/08 §2.2：`onErrorStop` 概览表语义与源码不符（实为限制上游 `onErrorContinue` 作用范围）
6. 项目 04：08 篇统一生成提示词无 INP 埋点而 10 篇 §6 仍保留 INP 前沿目标——是否补由用户定
7. 项目 04：原 06 篇「内存分档」移交后无对应物（08 篇实为「分块 memo 冻结」）——是否回补由用户定
8. 项目 05：12 篇步骤 3 `availableTags:[]` 与 08 篇同查询一致地不精确（两篇同形态，留后续统改）
9. 项目 07：ADR-235「一号两用」需 03/04 篇重编号根治（首次返工该项目时顺带）

# ✅ 教程×附录合并重排（2026-10-14 立项并当日收官；本卡留档要点，明细以 git log「教程合并：」系列提交为准）

> **结果**：附录 27 夹 176 篇全部并入教程，教程重排为 **26 夹 281 篇**（物理序=学习序），docs 顶层=教程/项目/前沿 三板块；CLAUDE.md/README/PLAN.md 已同步。六阶段全过：P0 存量修复（9 文件）→ P1 教程内清（3 提交）→ P2 平移重编号 → P3 融合 17 处（8 组并行，融合源清零）→ P4 引用改写（≈4000 处，归零校验全过）→ P5 体系同步。终检：三板块结构自检 0 发现、教程/前沿 mermaid 阻断 0、README 265 链接全有效。
> **原则沉淀**：知识点零丢失（融合=并集，正本制）；经逐字核对的真重复可删、删处留指针；漂移规格表按列并集合并。
> **合并后遗留（后续批次顺带，不阻塞）**：
> 1. 项目板块引用的**显示文本**仍有历史编号风格（如 `[100-上下文工程生产化]`）——URL 全部正确，纯装饰性，各项目整改时顺带归一。
> 2. 教程各夹存量 flowchart 的 **W1 警告**（未带 init curve basis 首行）数百条——不阻断；新写/迁移图已全部合规，存量图可选项统一补。
> 3. 主题夹（原附录）内部尚有历史 **B1 光杆子链**未清（本次只清教程阻断项+顺手数处）；前沿板块未做 mermaid 审计。
> 4. 08-SpringSecurity 夹「原附录 26-JWT与令牌工程 00-02/05-06 篇」两处为**历史记录语境**，保留不偏移。
> 5. 两处古旧残留引用无法机械解析：项目 07/16 篇「附录 05/12」、23 夹 02 篇「附录 03/04/07」（行文清单非路径）——下次触碰该篇时人工处理。
> 6. P1-B 遗留：15 夹 Retry 规格表与 04 夹实操 06 篇 §4.2 部分重叠，待后续收敛批次裁定归属。

# ★ 项目05：用户自定义机器人平台（文档 14 篇已收官；当前活跃任务 = demo05 边开发边迭代）

> **场景**：任何访问者可匿名创建/管理机器人（不做用户管理、不做多租户）；运维平台可设配额/启停并可查剩余配额。
> **已定稿架构裁定（不再询问用户）**：
> 1. 四模块边界：platform（对话编排+机器人 CRUD+会话）/ gateway（模型唯一出口）/ toolhub（工具注册+执行收口）/ controlplane（治理+统计）
> 2. 机器人 = 业务资产存 platform `store/RobotStore`（学习态 ConcurrentHashMap），字段 robotId/name/description/systemPrompt/model/tools；无 owner（匿名开放）
> 3. 会话隔离在机器人名下：会话列表/详情端点挂 robotId
> 4. 模型由 controlplane 注册表维护（运维添加），用户创建机器人时下拉选内部模型；gateway 按 model 落地供应商/Key/降级
> 5. 工具两级开放取交集：平台白名单 ∩ 机器人勾选 = 对话时生效工具
> 6. 配额不摘：controlplane `RobotPolicyStore`（enabled 启停 + quota 配额，默认+按 robotId 覆盖）；对话两道门 = 查 enabled → 扣配额；查询出口给运维（limit/used/remaining）
> 7. Tr/Ge/Rd 三条预置线 = 出厂预置 Robot（启动 seed 进 RobotStore），线卡机制退役为 seed 数据
> 8. 删除机器人不保护进行中会话：chat 查不到 robotId 返回明确错误事件
> 9. 用户盘上 demo05 骨架（Robot/Session/Chat 三 controller + Resp + ChatReq(robotId,sessionId,message)）= 代码习惯基线，文档向其对齐
> **2026-10-08 双改造（已落全部篇目）**：① toolhub 五源接入——local（@Tool 内嵌）/ jar（URLClassLoader 插件）/ http（注册制 executeUrl）/ mcp（`spring-ai-starter-mcp-client-webflux`）/ script（登记制+安全三边界），`ToolSourceExecutor` 策略分派，审计加 source 归因；② controlplane 配置同步改长轮询——版本锚 bump + snapshot/watch 端点对，判据=写频率（配置走快照毫秒级、余额永远实时）；ADR 总账 20→22（ADR-021 快照、ADR-022 多源）。
> **篇级清单（14 篇全 ✅）**：00 需求与架构 / 01 最小Demo / 02 机器人资产化 / 03 LLM网关独立 / 04 运维平台 / 05 工具服务化两级开放 / 06 全链路可观测 / 07 成本治理与多模型路由 / 08 高可用容灾 / 09 核心代码讲解（总览三图）/ 10 生产态演进 / 11 混沌与容量 / 12 ADR / 13 前沿展望。
> **续做协议**：demo05 迭代按用户实际卡点推进；文档改动完成判据沿用下方「全项目步骤流整改」五项判据。

# ★ 全项目步骤流整改（长期任务，支持跨会话断点续做）

> **任务**：`docs/项目/` 全部 32 项目按项目 05 终态样板（归档口径 + 步骤流 + 现行全规则）整改。规范真源 = CLAUDE.md「实践项目整改规范」（本表不重复条文）；样板 = 05 项目 00 篇 §3.1 + 01/02/03 篇。
> **范围释读（重要）**：00-04 的 ✅ 只是早期旧口径，**不代表已合归档口径，属重做范围**；07-12 是 2026-09-11 归档口径，缺 2026-09-13 后新规则（★三态 / 注释密度 / 全景三图 / 行文 S01-S29 / 特性驱动排序），续做时按 06 篇口径补齐；13-31 仅 00 篇（旧口径）。

## 续做协议（新会话冷启动照此执行，不依赖对话历史）

1. 读下方进度表，找第一个需要工作的项目 → 续做入口
2. 读该项目 00 篇（时间表）+ 05 项目 00/01/02/03 篇（归档口径与步骤流样板）+ 该项目当前待改篇
3. 逐篇整改，每篇一 commit（前缀 `项目XX步骤流：<篇名>`）；每项目完成更新本表 + commit `PLAN.md：项目XX进度更新`
4. **篇级完成判据（五项全过）**：① 步骤流（每步 ≤50 行、类只在被用步骤出现）；② 每步 ✅ 立即验证（curl/日志/actuator 三出口，单测 0 残留）；③ 00 篇代码引入时间表；④ `python3 scripts/check-mermaid-audit.py docs/项目/<目录>` 0 发现（**位置参数，无 --dir**）；⑤ `python3 scripts/check-md-structure.py --dir docs/项目/<目录>` 0 发现（含 java 注释密度 ≥25%）
5. 大项目拆多会话：以"篇"为最小完成单元，提交宁细勿粗

## 进度表（32 项目 00-31）

| 项目 | 篇数 | 状态 | 续做入口 |
|---|---|---|---|
| 05-对话机器人平台 | 14 | ✅ 封板样板（2026-10-05 场景重写收官 + 2026-10-08 双改造，现行全规则） | —（活跃任务见顶部） |
| 06-金融风控Agent系统 | 14 | ✅ 现行全规则整改收官（2026-10-03；★三态 200+ / 注释 ≥25% / 三图 12 篇 / 入口顺链 / S01-S29；沉淀铁律七「重印上游类逐行比对」） | — |
| 04-React-Agent控制台 | 11+1 | ✅ 多批重整改至 2026-09-30（归档口径 / 习惯基线 / 生产态基线 / 行文 / 快读六律 / 实码事实源对齐）；10 月新规（三图等）续做时按 06 口径复查 | — |
| 00-智能客服系统 | 11 | ✅ 旧终版口径（重做范围） | 00 篇 |
| 01-智能文档助手 | 10 | ✅ 旧终版口径（重做范围） | 00 篇 |
| 02-多Agent协作平台 | 11 | ✅ 旧终版口径（重做范围） | 00 篇 |
| 03-MCP工具网关 | 10 | ✅ 旧终版口径（重做范围） | 00 篇 |
| 07~12 六大项目 | 15-17 | ✅ 归档口径返工（2026-09-11）；缺 09-13 后新规则，按 06 口径补齐（07 遗留 ADR-235 见待裁定 #9） | 各 01 篇 |
| 13-31 共 19 项目 | 14（14 号 36） | ⏸ 未开工（仅 00 篇完成统一形态+铁律+账本，旧口径） | 各 01 篇 |

## 批次规划

- 待做顺序建议：13（先行，B 批次余量）→ 00-04 重做（小项目热身）→ 14（36 篇单独一批）→ 14-31 按编号推进（可每项目一个代理并行）。

## 已完成批次索引（明细以 git log 为准）

| 日期 | 批次 | 提交 / 备注 |
|---|---|---|
| 2026-09-13 | 项目 04「用户编程习惯重生成」（11 篇） | 4dc6ebb … 5a215f9，7 个提交 |
| 2026-09-14 | 项目 04 新增 `11-全景默写手册.md` +「架构复审批次」（F1-F5，ADR 04-17~04-21） | 三件套全绿 |
| 2026-09-23 | 附录 `20-RedisReactive技术`（00-21 共 22 篇） | ff0cd80 / a12e9ba；次日被全量重构取代 |
| 2026-09-23 | 附录 `23-SpringBoot-SDK开发`（00-08 共 9 篇） | 本地 4.1.0 jar 实证；样板 `/tmp/sdklab` |
| 2026-09-23 | 附录 `24-Agent工程工具实战`（00-09 共 10 篇，含补二 / 补三） | ea91aba / 8277e4b / b7f4a43 |
| 2026-09-24 | 附录 `20-RedisReactive技术` 全量重构（22 篇 → 17 篇） | 测试类形态 demo；附旧→新知识点落点核对表 |
| 2026-09-25 | 附录 `25-Reactor响应式实操`（00-11 共 12 篇） | 79 个 @Test 在 `/tmp/test25-lab` 实跑通过 |
| 2026-09-25 | 项目 05 注册制重构 + 09-13 新铁律达标（15 篇） | 密度全 ≥25% + 双自检 0 |
| 2026-09-27 | 项目 04 行文生动化改版（12 篇） | 模板 4 + 样板 3 + 铺开 10 |
| 2026-09-27 | 项目 04 B 路线实码对齐重构（12 篇） | 87faaec … 3d57c3d |
| 2026-09-27 | 项目 04 生产态基线全面重构（12 篇） | Redis 管控分离 / 预取 / Observation / Flex+H2 |
| 2026-09-28 | 行文规则补充「注意力双律 S22/S23」 | 论文八件入 WRITING-STYLE §6.4 |
| 2026-09-28 | 项目 04 特性驱动排序整改 | 02 篇首发样板；铁律六之二入 CLAUDE.md |
| 2026-09-28 | 项目 04「核心逻辑开步校准」+「配额组件体系整改」 | 02 篇二次重排；QuotaAdvisor / QuotaService |
| 2026-09-29 | 行文规则补录「S28 设计哲学随文律」+ 项目 04 增量整改（12 篇） | 559bbf1 … 21a5da7；真缺口 32 处补齐 |
| 2026-09-29 | 项目 04 快读六律全量整改（12 篇） | 产出式步骤标题 34 处、步号全程冻结 |
| 2026-09-30 | 项目 04「实码事实源重整改」（12 篇） | 05a708a … 790ee3a；03 篇整篇重写并改名 |
| 2026-09-30 | 项目 04「演进链重组 · 工具迭代归位 03 篇」 | 单次 pathspec 提交；跨篇 53 处引用替换 |
| 2026-09-30 | 项目 04「实码事实源对齐 · 配额/游标/runId」 | a280d0b |
| 2026-09-30 | 教程与附录「教材元素律」全量整改（283 篇） | 教程 122 + 附录 161，全清 |
| 2026-09-30 | 项目 05「04 口径重验」11 篇演进篇 | ≈63 处缺陷整改；02 篇零整改样板 |
| 2026-10-01 | 项目 05 跨"微服务"通信 `@HttpExchange` 化（9 篇 11 提交） | 声明式 HTTP 接口入 CLAUDE.md |
| 2026-10-01 | 项目 05「步骤内特性驱动重排」（7 篇） | 4927c7e … b27d75c |
| 2026-10-01 | 项目 05 全 15 篇「行文开发者化整改」 | c99b68e … d23e7a6；遗留 7 类全清 |
| 2026-10-02 | 项目 05「场景整体重写」（15 篇；军事战争宇宙 → 个人开发者对话机器人平台） | 0608f67 … 838fa99；案例素材本土化 dc1d563 … 1d243d9 |
| 2026-10-02 | 项目 05「01 篇工具层架构重构」（@Tool 声明式 + 线卡制，9 步 → 7 步） | 02-04+09 篇承接对齐 a8e760f … 1802f7c |
| 2026-10-02 | 项目 05「全景双图」全量落地（01-12 共 12 篇） | 2f922ff … bdd936f；13/14 为收官篇不配 |
| 2026-10-03 | 项目 05 01 篇「随步骤生长的接口图」六张重做 → 整体移除 | 3817552 重做 → 9bb4552 移除；CLAUDE.md 条文挂起 |
| 2026-10-03 | 项目 05「各篇图③ 补齐」（02–12 共 11 篇 + 09 复盘篇总览版，逐篇一提交） | 66eec93 … ae8593b；01 篇 §1.4 三图为样板；每篇结构自检 0 + mermaid 审计 0 |
| 2026-10-03 | **项目 06 全量整改**（14 篇按现行全规则，逐篇一提交） | 250fd03 …；★ 三态标注 200+ / 注释密度 12.0%→25%+ / 全景三图 12 篇 / 特性驱动入口顺链 / 行文 S01-S29 / 核对表清零；顺带修 4 处真实缺陷；铁律七补「重印上游类逐行比对」 |
| 2026-10-04 | 附录 `26-SpringSecurity工程` 新建 13 篇收官（取代原 26-JWT 夹，JWT 融入其 05-06 篇） | 双自检 0 发现；关键实测沉淀在该夹与 CLAUDE.md API 铁律 |
| 2026-10-05 | 项目 05「场景整体重写」收官：15 篇推倒重写为 14 篇（用户自定义机器人平台） | 场景与九条裁定见顶部 |
| 2026-10-06 | 附录 25「执行模型重构」：整夹融合并改名 25-Reactor执行模型与响应式实操 | 00 总纲重写 / 02 加三病例 / 06 错误信号 / 08 block 守卫实证 / 11 网关三形态；外部引用同步 |
| 2026-10-06 | 附录 25「+2 篇实践驱动」：12-WebClient全谱、13-DataBuffer与字节流 | 00 篇目地图扩至 14 篇 / javap 实证 spring-webflux 7.0.8 |
| 2026-10-08 | 项目 05「双改造」：toolhub 五源接入 + controlplane 长轮询配置同步（12 篇联动） | ADR-021/022 入总账；MCP 坐标铁律修订 |
| 2026-10-14 | **教程×附录合并重排**（P0-P5 六阶段，16 提交） | 附录 176 篇并入教程成 26 夹 281 篇；引用改写 ≈4000 处归零；CLAUDE.md/README 同步 |
| 2026-10-15 | **教程 27 夹「LangChain4j框架」新建收官**（16 篇；5 个调研代理并行实证后逐篇写作） | 49f4d2d … 482f265；README 16 行篇目表 + CLAUDE.md/PLAN 同步；全夹双检 0 |
| 2026-10-15 | **教程 27 夹「LangChain4j框架」企业级进阶批次收官**（16-20 五篇，物理序=阅读序） | 948987d … f3a74b9；全夹 21 篇口径同步；InvocationContext/BatchChatModel/RoutingChatModel 等 jar 级一手实证 |
| 2026-10-15 | **LangChain4j 27 夹初学者适配改版**（进阶 5 篇叙述层重构 + timeline 清零 + 六篇补图） | 9a65786 … a107abc；读者画像裁定入 CLAUDE.md；类比登记 WRITING-STYLE §5 B 区 |
| 2026-10-16 | **图表选型体检与 timeline 全体系清零**（批次 0-4：T1 脚本闸门 + 教程 17 timeline/8 图改时序 + 前沿 6 + 项目 69 + README 1 + 冲突文字 70+ 处；存量 B1 27 处与表格缺陷 6 处顺带清零） | 8678993 … 04639b6 共 11 提交；F6 卡留档 |
