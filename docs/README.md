
> **技术栈**：Spring Boot 4.1 + Spring AI 2.0.0 + WebFlux + Java 21
>
> **定位**：一套面向中高级 Java 开发者的 AI Agent 架构师完整教程体系——从核心概念到前沿研究，从教程到实战项目，覆盖 Agent 开发的全生命周期。
>
> **文档规模**：约 766 篇文档（教程 281 + 项目 468 + 前沿 17）。
>
> **2026-10-14 板块合并**：附录 27 夹 176 篇全部并入教程（26 夹重排为学习顺序，物理序=学习序），附录板块撤销；全仓交叉引用已脚本化改写（旧→新映射见 git 提交 教程合并：P4）。原附录主题去了哪，见下文[「附录去哪儿了」](#附录去哪儿了)。


## 目录结构

> **⚠️ 核心原则：docs 顶层为 教程/项目/前沿 三个板块；同一文件夹下的文件和子文件夹一律从 `00` 开始计数，序号就是学习顺序。**
> 三个板块各自的阅读方式：教程按编号线性精读（主题夹在被需要时下钻）；项目按编号依次实战；前沿按编号最后扩展。跨板块的穿插时机见下文[推荐学习路线](#推荐学习路线)。

```
docs/
├── README.md                          ← 你在这里
│
├── 教程/                                ← 28 个分类夹（00-27）、335 篇，物理序=学习序（2026-10-14 板块合并 + AgentScope Java 夹 26 篇 + LangChain4j 夹 22 篇 + HttpExchange 声明式客户端夹 7 篇）
│   ├── 00-Agent基础与核心/               # 11 篇：Agent概念 → Spring AI 入门 → 工具/记忆/RAG → ReAct/Plan-and-Execute/多Agent
│   ├── 01-LLM基础与Prompt工程/           # 5 篇：Transformer/Embedding/Token 原理 → Prompt 设计模式与模板管理
│   ├── 02-Java21语言基座/                # 3 篇：Record 与模式匹配、密封类、虚拟线程（语法在前、并发在后）
│   ├── 03-WebFlux与响应式编程/           # 9 篇：从零入门 → Reactor/背压/Sinks → 线程模型/测试 → 跨服务流
│   ├── 04-Reactor响应式实操/             # 15 篇：JUnit 实验场（testNN 即跑即看）——执行模型四概念 + 操作符全谱真代码实验 + WebClient/DataBuffer
│   ├── 05-SpringAI核心机制/              # 18 篇：ChatClient 全量与执行链源码 / Advisor / 记忆持久化 / 工具管线 / SSE / MCP / 模块化RAG / 评估 / 多模态
│   ├── 06-RedisReactive技术/             # 18 篇：ReactiveRedisTemplate → 五类型/Stream/锁/缓存三防/限流 → 综合实战与上生产
│   ├── 07-Kafka事件骨干/                 # 11 篇：全景 → 生产消费/事务/存储 → Spring 集成与 Agent 事件驱动落地
│   ├── 08-SpringSecurity工程/            # 14 篇：过滤器链/路径授权/JWT/密钥治理 → 多租户/方法级安全/审计 → Agent 身份链路/生产部署
│   ├── 09-SpringBoot-SDK开发/            # 9 篇：SDK 形态 → 自动配置/Starter/条件装配/配置绑定 → SpringAI 生态 SDK 化与发布复用
│   ├── 10-React前端与AgenticUI/          # 5 篇：React 入门/状态 → SSE 流式 UI → Agentic-UI 设计 → 事件协议（含 AG-UI 对齐）
│   ├── 11-企业级架构主干/                # 23 篇：管控分离/微服务/事件驱动 → 可观测 → 多租户/成本/HITL/灰度 → 推理预算/护栏/IM/高可用/API版本
│   ├── 12-Agent安全深度/                 # 9 篇：Prompt 注入/Tool Poisoning/DLP → 沙箱/机器身份 OAuth/身份联邦/密级传导 → 红队
│   ├── 13-Observation可观测/             # 13 篇：最小闭环 → 机制/自定义/前端/Trace/指标 → 工业实战
│   ├── 14-TraceId全链路追踪/             # 12 篇：最小闭环 → 族谱/Baggage/跨服务/存储 → 工业实战
│   ├── 15-架构师进阶/                    # 21 篇：上下文工程/三级缓存 → 高级RAG/GraphRAG/检索工程 → 编排/记忆/长任务/飞轮 → 反模式收官
│   ├── 16-评估与可观测生态/              # 5 篇：Langfuse/Ragas、LLM-as-Judge、数据集版本化、AB 统计、标注运营
│   ├── 17-测试策略/                      # 4 篇：单元/集成测试、测试金字塔与分层投入、混沌工程
│   ├── 18-调优实战与方法论/              # 8 篇：病理总论/AI事件响应 → 环节体检 → Prompt/工具/架构调优 → 综合实战
│   ├── 19-AI治理与合规/                  # 7 篇：NIST RMF/模型卡片/隐私偏见 → 内容标识/算法备案/资产治理/供应商 SLA
│   ├── 20-AIInfra与推理部署/             # 6 篇：vLLM 集成 → vLLM 调优与容量规划 → GPU 调度/K8s → 微调决策/Ollama 本地部署 → KVCache 分层卸载与跨实例共享
│   ├── 21-架构决策与工程方法论/          # 3 篇：ADR、平台工程与组织采纳、工程协作流程
│   ├── 22-前沿专题/                      # 12 篇：Agentic 架构 → ComputerUse/多模态/经济/路由 → 超长任务/协作/边缘/可解释/语音实时
│   ├── 23-SpringAI2-API基准/             # 5 篇：Advisor/ChatMemory、MCP、Tool/Observation、ChatClient/消息、模型/媒体/RAG 真实 API 对照（全体系 ground truth）
│   ├── 24-开源代码深度分析/              # 39 篇（4 子夹）：deepseek-harness / codex-harness / claude-code源码架构 / 三大Harness综合对比
│   ├── 25-Agent工程工具实战/             # 26 篇：ClaudeCode 双端实操——00-03 配置三层（CLAUDE 规则/权限/MCP hooks）+ 04 分解专篇（任务分解与人机分步协作：路由/分解四法/排序三律/人机分步时序）+ 05-11 方法论章（headless/实战剧本/长任务/安全红线/指尖操作/多Agent → vibe coding 收官）+ 12-19 官方知识库萃取续章（指令七机制/Skills 构建/evals/大型代码库/迁移现代化/内部案例/行业案例/Academy 课程路径）+ 20-22 实操三连（高频任务实操/直播演示实录/实操时序手册）+ 23-25 前沿章（动态工作流与自写harness/agent时代源码控制与CI/多agent口径演进与人agent团队）
│   ├── 26-AgentScopeJava框架/            # 26 篇：阿里主攻框架从零到架构师——全景/上手/内核六篇/Harness五篇/集成收官/企业级工业级进阶五篇/源码深读六篇（实证基线=本地 2.0.3 jar javap + sources jar）
│   ├── 27-LangChain4j框架/               # 22 篇：供应商中立框架从零到架构师——基础 17 篇（全景/上手/模型内核/声明式四件套/RAG两篇/接入三篇/Agentic两篇/治理收官）+ 进阶 5 篇（管控分离/多租户/安全/可观测高可用/灰度飞轮）（实证基线=本地 1.22.0+beta32 jar javap）
│   └── 28-HttpExchange声明式客户端/      # 7 篇：声明式 HTTP 客户端从零到企业级——全景/手工装配/注解参数全解/返回类型与适配器/错误处理/Boot分组自动装配（含4.1.0按组超时覆盖陷阱实录）/企业级实战收官（实证基线=本地 spring-web/webflux 7.0.8 + Boot 4.1.0 javap + 端到端实测）
│
├── 项目/                                ← 39 个互相独立的项目（00-38），按编号依次实战
│   ├── 00-智能客服系统/                  # 内部从 00-需求分析 迭代到收官，编号即阅读顺序
│   ├── 01-智能文档助手/ ~ 13-事件溯源Agent运行时平台/   # 行业纵深与运行时
│   ├── 14-企业级多微服务管控Agent平台/    # 大型综合旗舰（36 篇）
│   ├── 15-31  视角旗舰系列（内核/网格/实时/知识/评测/经济/仿真/会话/意图路由/长任务/记忆/协作/飞轮/可观测/边缘/可解释/上下文）
│   ├── 32-38  两框架项目系列（AgentScope×4：多智能体编排/知识管家/治理中台/客服SaaS · LangChain4j×3：合同审阅/内容中台/模型网关）
│   └── （完整清单见下方「项目快速索引」）
│
└── 前沿/                                ← 18 篇（00-16），最后扩展视野
    ├── 00-A2A协议.md ~ 10-边缘Agent与端云协同.md
    ├── 11-八旗舰组合蓝图.md            # 体系收官导读
    └── 12-16 推理时计算/SWE基准/协作实证/上下文压缩/多模态评测
```

**板块定位**：教程=教材主线+下钻专篇+实践课（原附录已并入）｜项目=实战（互相独立，从最小 demo 迭代到企业级）｜前沿=技术雷达。阻塞路由：项目受阻→查教程对应篇（基础概念在 00-02 夹、机制在 05 夹、下钻在主题夹、规格基准在 23 夹）。

## 阅读路线推荐

> **同一文件夹下序号即学习顺序**（详见上方目录结构）。此处仅保留速查路线；完整跨板块穿插路线见下文[推荐学习路线](#推荐学习路线)。

### 速查路线（约 3~5 小时）

适合有 AI 开发经验、需要快速查阅关键实践的工程师：

1. `教程/15-架构师进阶/19-Agent架构反模式与避坑指南.md` ← 先看避坑清单，避免踩雷
2. `教程/11-企业级架构主干/00-管控分离架构.md` ← 理解数据面/控制面分离核心架构
3. `教程/11-企业级架构主干/03-全链路可观测性.md` ← 生产级 Agent 的眼睛
4. 按需查阅下方索引表中的具体章节

**目标**：快速建立架构质量检查意识，知道"什么该做、什么不该做"。


## 教程编号快速索引

> 分类列即教程 28 夹（物理序=学习序）。大夹列全，系统课与实践课夹列关键篇；23/24 夹为全体系参考基准，见表末专区；26 夹为 AgentScope Java 框架教材主线；28 夹为声明式 HTTP 客户端（@HttpExchange）专题。

| 分类 | 编号 | 主题 | 关键词 |
|------|------|------|--------|
| 00-Agent基础与核心 | 00 | [Agent 核心概念](教程/00-Agent基础与核心/00-Agent核心概念.md) | LLM、Agent 定义、感知-决策-行动 |
| 00-Agent基础与核心 | 01 | [Spring AI 框架入门](教程/00-Agent基础与核心/01-Spring-AI框架入门.md) | 环境搭建、项目结构、Hello World |
| 00-Agent基础与核心 | 02 | [ChatClient 与对话模型](教程/00-Agent基础与核心/02-ChatClient与对话模型.md) | ChatClient、Prompt、System Message |
| 00-Agent基础与核心 | 03 | [工具调用](教程/00-Agent基础与核心/03-工具调用.md) | @Tool、Function Calling、工具注册 |
| 00-Agent基础与核心 | 04 | [记忆与会话管理](教程/00-Agent基础与核心/04-记忆与会话管理.md) | ChatMemory、会话窗口、MessageWindow |
| 00-Agent基础与核心 | 05 | [RAG 检索增强生成](教程/00-Agent基础与核心/05-RAG检索增强生成.md) | 向量检索、ETL、知识库 |
| 00-Agent基础与核心 | 06 | [向量数据库选型](教程/00-Agent基础与核心/06-向量数据库选型.md) | Milvus、Pinecone、PgVector、选型矩阵 |
| 00-Agent基础与核心 | 07 | [ReAct 推理模式](教程/00-Agent基础与核心/07-ReAct推理模式.md) | Thought-Action-Observation 循环 |
| 00-Agent基础与核心 | 08 | [Plan-and-Execute 模式](教程/00-Agent基础与核心/08-Plan-and-Execute模式.md) | 任务分解、先规划后执行 |
| 00-Agent基础与核心 | 09 | [多 Agent 协作](教程/00-Agent基础与核心/09-多Agent协作.md) | Agent 通信、委派、角色分工 |
| 01-LLM基础与Prompt工程 | 00 | [Transformer 架构](教程/01-LLM基础与Prompt工程/00-Transformer架构.md) | Transformer、注意力机制、自回归生成 |
| 01-LLM基础与Prompt工程 | 01 | [Embedding 原理](教程/01-LLM基础与Prompt工程/01-Embedding原理.md) | 词向量、语义相似度、嵌入空间 |
| 01-LLM基础与Prompt工程 | 02 | [上下文窗口与 Token](教程/01-LLM基础与Prompt工程/02-上下文窗口与Token.md) | Token 计数、上下文限制、成本估算 |
| 01-LLM基础与Prompt工程 | 03 | [Prompt 设计模式](教程/01-LLM基础与Prompt工程/03-Prompt设计模式.md) | 设计模式、few-shot、思维链 |
| 01-LLM基础与Prompt工程 | 04 | [Prompt 模板管理](教程/01-LLM基础与Prompt工程/04-Prompt模板管理.md) | 模板化、变量插值、版本管理 |
| 02-Java21语言基座 | 00 | [Record 与模式匹配](教程/02-Java21语言基座/00-Record与模式匹配.md) | Record、模式匹配、数据载体 |
| 02-Java21语言基座 | 01 | [SealedClasses](教程/02-Java21语言基座/01-SealedClasses.md) | 密封类、代数数据类型、穷举匹配 |
| 02-Java21语言基座 | 02 | [虚拟线程](教程/02-Java21语言基座/02-虚拟线程.md) | 虚拟线程、阻塞成本、并发模型 |
| 03-WebFlux与响应式编程 | 00 | [WebFlux 从零入门](教程/03-WebFlux与响应式编程/00-WebFlux从零入门.md) | 为什么需要响应式、Mono/Flux 最小铺垫、第一个流式 SSE 接口 |
| 03-WebFlux与响应式编程 | 01 | [Reactor 核心](教程/03-WebFlux与响应式编程/01-Reactor核心.md) | 操作符全集、cold/hot、subscribe 调度 |
| 03-WebFlux与响应式编程 | 02 | [背压与流量控制](教程/03-WebFlux与响应式编程/02-背压与流量控制.md) | 需求速率、onBackpressure 家族、策略选型 |
| 03-WebFlux与响应式编程 | 03 | [Sinks 详解](教程/03-WebFlux与响应式编程/03-Sinks详解.md) | Sinks.Many/One、多播与粘合、线程安全 emit、FluxSink 连接级推送、多端广播与 replay 回放 |
| 03-WebFlux与响应式编程 | 04 | [WebFlux vs MVC](教程/03-WebFlux与响应式编程/04-WebFlux-vs-MVC.md) | 两个栈的边界、线程模型差异、选型决策 |
| 03-WebFlux与响应式编程 | 05 | [WebFlux 进阶实战](教程/03-WebFlux与响应式编程/05-WebFlux进阶实战.md) | 过滤器、异常体系、SSE/文件/超时实战 |
| 03-WebFlux与响应式编程 | 06 | [线程模型与调度器](教程/03-WebFlux与响应式编程/06-线程模型与调度器.md) | Scheduler 全家族、EventLoop 与阻塞、虚拟线程合流 |
| 03-WebFlux与响应式编程 | 07 | [WebFlux 测试与性能调优](教程/03-WebFlux与响应式编程/07-WebFlux测试与性能调优.md) | StepVerifier、WebTestClient、吞吐调优 |
| 03-WebFlux与响应式编程 | 08 | [跨服务流与 Redis Streams 背压](教程/03-WebFlux与响应式编程/08-跨服务流与RedisStreams背压.md) | 粘性路由 vs 广播、Redis Streams 消费组、三档背压、落地日志+跨实例信号、业务与连接层分离三路线 |
| 04-Reactor响应式实操 | 00 | [总览与环境搭建](教程/04-Reactor响应式实操/00-总览与环境搭建.md) | JUnit 实验场、执行模型四概念（懒/信号时序/flatMap=以后/线程纪律） |
| 04-Reactor响应式实操 | 02 | [变换与flatMap三兄弟](教程/04-Reactor响应式实操/02-变换与flatMap三兄弟.md) | flatMap 计时、Mono.just 包成品、block 罚站 |
| 04-Reactor响应式实操 | 06 | [错误处理家族](教程/04-Reactor响应式实操/06-错误处理家族.md) | onErrorResume/onErrorMap/retryWhen、错误信号 |
| 04-Reactor响应式实操 | 08 | [调度器与线程实操](教程/04-Reactor响应式实操/08-调度器与线程实操.md) | block 死锁、EventLoop 冻结、block 守卫 jar 实证 |
| 04-Reactor响应式实操 | 09 | [冷热流与多订阅者](教程/04-Reactor响应式实操/09-冷热流与多订阅者.md) | cold/hot、多订阅者行为差异 |
| 04-Reactor响应式实操 | 10 | [Reactor Context实操](教程/04-Reactor响应式实操/10-Reactor%20Context实操.md) | Context 传递、ThreadLocal 替代 |
| 04-Reactor响应式实操 | 12 | [WebClient全谱：retrieve家族与exchangeToFlux](教程/04-Reactor响应式实操/12-WebClient全谱：retrieve家族与exchangeToFlux.md) | retrieve 家族、exchangeToFlux、onStatus |
| 04-Reactor响应式实操 | 13 | [DataBuffer与字节流](教程/04-Reactor响应式实操/13-DataBuffer与字节流：wrap·slice·透传.md) | wrap/slice 窥探、join 拼帧、透传延迟 |
| 05-SpringAI核心机制 | 00 | [ChatClient 企业级全量样例](教程/05-SpringAI核心机制/00-ChatClient企业级全量样例.md) | 官网 ChatClient/Prompt 全样例、运行时 Options、多租户 mutate、官网 vs jar 差异表 |
| 05-SpringAI核心机制 | 01 | [ChatClient 执行链源码](教程/05-SpringAI核心机制/01-ChatClient执行链源码.md) | ChatClient 源码、DefaultChatClient、代理机制 |
| 05-SpringAI核心机制 | 02 | [Advisor 链与拦截器](教程/05-SpringAI核心机制/02-Advisor链与拦截器.md) | CallAdvisor/StreamAdvisor、链式执行、AOP 式扩展 |
| 05-SpringAI核心机制 | 03 | [Advisor 执行链源码](教程/05-SpringAI核心机制/03-Advisor执行链源码.md) | Advisor 链源码、顺序与短路、CallAdvisorChain |
| 05-SpringAI核心机制 | 04 | [Agent 状态管理](教程/05-SpringAI核心机制/04-Agent状态管理.md) | 状态机、会话状态、上下文管理 |
| 05-SpringAI核心机制 | 05 | [ChatMemory 持久化与工业级记忆存储](教程/05-SpringAI核心机制/05-ChatMemory持久化与工业级记忆存储.md) | 自研 Redis 仓储（单存储学习态+两级路标）、Map round-trip、多实例共享、TTL 生命周期、GDPR、任务检查点 |
| 05-SpringAI核心机制 | 06 | [结构化输出](教程/05-SpringAI核心机制/06-结构化输出.md) | JSON 输出、BeanOutputConverter、entity() |
| 05-SpringAI核心机制 | 07 | [工具调用进阶与 ToolCallingManager](教程/05-SpringAI核心机制/07-工具调用进阶与ToolCallingManager.md) | ToolCallingManager 执行管线、toolContext、审批装饰器、ToolCallingAdvisor 循环 |
| 05-SpringAI核心机制 | 08 | [SSE 流式通信](教程/05-SpringAI核心机制/08-SSE流式通信.md) | Server-Sent Events、流式输出、WebFlux |
| 05-SpringAI核心机制 | 09 | [流式执行链源码解析](教程/05-SpringAI核心机制/09-流式执行链源码解析.md) | 流式源码、Flux 串联、流式 Advisor 执行（内部类名为机制推断口径，非 javap 逐字实证） |
| 05-SpringAI核心机制 | 10 | [MCP 协议](教程/05-SpringAI核心机制/10-MCP协议.md) | Model Context Protocol、工具协议、Host/Client/Server、JSON-RPC 报文与握手、版本协商、OAuth 授权流、连接健康、客户端企业级对接（装配全景/失败语义与自愈/McpToolFilter 白名单/工具变更事件链）、工具名冲突消解、全链路闭环地图 |
| 05-SpringAI核心机制 | 11 | [MCP 服务端开发与治理](教程/05-SpringAI核心机制/11-MCP服务端开发与治理.md) | 三原语选型、@McpTool/三条暴露路径+裸 SDK 直用、Completions 与反向能力、传输层与配置键全表、本地验证三招、部署与会话亲和、治理四件套、网关化 |
| 05-SpringAI核心机制 | 12 | [模块化 RAG 与 RetrievalAugmentationAdvisor](教程/05-SpringAI核心机制/12-模块化RAG与RetrievalAugmentationAdvisor.md) | Query 变换/扩展/检索/合并/增强六模块、ETL 管道、多租户 filter |
| 05-SpringAI核心机制 | 13 | [Embeddings 与向量数据库全量样例](教程/05-SpringAI核心机制/13-Embeddings与向量数据库全量样例.md) | EmbeddingModel 全 API、Filter DSL、pgvector 批量导入与索引、检索服务 |
| 05-SpringAI核心机制 | 14 | [嵌入模型升级与索引迁移](教程/05-SpringAI核心机制/14-嵌入模型升级与索引迁移.md) | 嵌入升级三策略、回填管线、双索引切换与回滚 |
| 05-SpringAI核心机制 | 15 | [评估测试 Evaluation](教程/05-SpringAI核心机制/15-评估测试Evaluation.md) | Relevancy/FactChecking 评估器、badcase 回归集、CI 门禁、指标化 |
| 05-SpringAI核心机制 | 16 | [多模态与媒体能力](教程/05-SpringAI核心机制/16-多模态与媒体能力.md) | Image/TTS/转写/Moderation 全 API、语音问答链路、审核门禁、配额治理 |
| 06-RedisReactive技术 | 00 | [总览与环境搭建](教程/06-RedisReactive技术/00-总览与环境搭建.md) | ReactiveRedisTemplate、序列化方案、环境搭建 |
| 06-RedisReactive技术 | 02 | [五种数据类型操作](教程/06-RedisReactive技术/02-五种数据类型操作.md) | String/List/Set/Hash/ZSet 响应式操作 |
| 06-RedisReactive技术 | 04 | [Stream事件流与消费者组](教程/06-RedisReactive技术/04-Stream事件流与消费者组.md) | Stream、消费组、事件骨干 |
| 06-RedisReactive技术 | 06 | [分布式锁与并发安全](教程/06-RedisReactive技术/06-分布式锁与并发安全.md) | 分布式锁、Lua 脚本、并发安全 |
| 06-RedisReactive技术 | 07 | [缓存模式与三防](教程/06-RedisReactive技术/07-缓存模式与三防.md) | 缓存穿透/击穿/雪崩、缓存模式 |
| 06-RedisReactive技术 | 09 | [限流器三算法](教程/06-RedisReactive技术/09-限流器三算法.md) | 令牌桶、滑动窗口、限流 |
| 06-RedisReactive技术 | 14 | [综合实战：迷你状态后端](教程/06-RedisReactive技术/14-综合实战：迷你状态后端.md) | Agent 状态后端、会话落地综合实战 |
| 07-Kafka事件骨干 | 00 | [Kafka 全景与核心概念](教程/07-Kafka事件骨干/00-Kafka全景与核心概念.md) | Topic/分区/位移、Broker 拓扑 |
| 07-Kafka事件骨干 | 01 | [生产者机制与调优](教程/07-Kafka事件骨干/01-生产者机制与调优.md) | PID/序列号、批量压缩、幂等生产者 |
| 07-Kafka事件骨干 | 02 | [消费者与消费组](教程/07-Kafka事件骨干/02-消费者与消费组.md) | 消费组协议、位移提交、再均衡 |
| 07-Kafka事件骨干 | 03 | [投递语义与事务](教程/07-Kafka事件骨干/03-投递语义与事务.md) | 至少一次/恰好一次、Kafka 事务、Outbox |
| 07-Kafka事件骨干 | 04 | [日志存储与高可用复制](教程/07-Kafka事件骨干/04-日志存储与高可用复制.md) | 分段日志、ISR、副本机制 |
| 07-Kafka事件骨干 | 05 | [性能调优与容量规划](教程/07-Kafka事件骨干/05-性能调优与容量规划.md) | 吞吐/延迟/留存三层拆解、分区数决策 |
| 07-Kafka事件骨干 | 06 | [Kafka Streams 流处理](教程/07-Kafka事件骨干/06-KafkaStreams流处理.md) | 流表对偶、本地状态、EOS 计算 |
| 07-Kafka事件骨干 | 07 | [Connect 与数据生态](教程/07-Kafka事件骨干/07-Connect与数据生态.md) | CDC/Debezium、Schema Registry、MM2 |
| 07-Kafka事件骨干 | 08 | [运维监控与安全](教程/07-Kafka事件骨干/08-运维监控与安全.md) | 部署拓扑、SASL/ACL、关键监控指标 |
| 07-Kafka事件骨干 | 09 | [Spring 集成与 Agent 事件驱动落地](教程/07-Kafka事件骨干/09-Spring集成与Agent事件驱动落地.md) | Spring Kafka、Agent 事件骨干实战 |
| 08-SpringSecurity工程 | 00 | [Spring Security 是什么](教程/08-SpringSecurity工程/00-Spring%20Security%20是什么.md) | 默认要认证、生成账号、建立直觉 |
| 08-SpringSecurity工程 | 01 | [过滤器链：请求进来之后发生了什么](教程/08-SpringSecurity工程/01-过滤器链：请求进来之后发生了什么.md) | 21 槽位、@Order 排错位置 |
| 08-SpringSecurity工程 | 02 | [路径授权：谁可以访问什么](教程/08-SpringSecurity工程/02-路径授权：谁可以访问什么.md) | Access 9 方法、顺序陷阱、401 vs 403 |
| 08-SpringSecurity工程 | 04 | [凭证：JWT从哪来、怎么验](教程/08-SpringSecurity工程/04-凭证：JWT从哪来、怎么验.md) | JWT 三段、签发、三层校验 |
| 08-SpringSecurity工程 | 05 | [密钥治理：轮换、JWKS与IdP](教程/08-SpringSecurity工程/05-密钥治理：轮换、JWKS与IdP.md) | kid、轮换四阶段、吊销、JWKS |
| 08-SpringSecurity工程 | 06 | [多租户隔离：tenantId与fail-closed](教程/08-SpringSecurity工程/06-多租户隔离：tenantId与fail-closed.md) | 租户边界、fail-closed、五层校验 |
| 08-SpringSecurity工程 | 07 | [方法级安全：@PreAuthorize与表达式](教程/08-SpringSecurity工程/07-方法级安全：@PreAuthorize与表达式.md) | @PreAuthorize、静默失效实测 |
| 08-SpringSecurity工程 | 10 | [Agent场景的四条身份链路](教程/08-SpringSecurity工程/10-Agent场景的四条身份链路.md) | Agent 身份、服务到服务、机器身份 |
| 08-SpringSecurity工程 | 12 | [测试与排错手册](教程/08-SpringSecurity工程/12-测试与排错手册.md) | 越权测试、排错路径 |
| 09-SpringBoot-SDK开发 | 00 | [总览与SDK形态](教程/09-SpringBoot-SDK开发/00-总览与SDK形态.md) | SDK 形态盘点、starter 设计 |
| 09-SpringBoot-SDK开发 | 01 | [自动配置机制](教程/09-SpringBoot-SDK开发/01-自动配置机制.md) | @AutoConfiguration、SPI、条件装配 |
| 09-SpringBoot-SDK开发 | 03 | [自定义Starter实战](教程/09-SpringBoot-SDK开发/03-自定义Starter实战.md) | Starter 实战、命名规范、装配 |
| 09-SpringBoot-SDK开发 | 07 | [SpringAI生态SDK化收官](教程/09-SpringBoot-SDK开发/07-SpringAI生态SDK化收官.md) | AI 能力 SDK 化、生态封装 |
| 09-SpringBoot-SDK开发 | 08 | [发布与多项目复用工程](教程/09-SpringBoot-SDK开发/08-发布与多项目复用工程.md) | 发布流程、版本管理、多项目复用 |
| 10-React前端与AgenticUI | 00 | [React 入门与现代前端工程](教程/10-React前端与AgenticUI/00-React入门与现代前端工程.md) | Vite、TS、组件化、现代前端工程 |
| 10-React前端与AgenticUI | 01 | [React 状态管理](教程/10-React前端与AgenticUI/01-React状态管理.md) | useState/useReducer、Context、状态提升 |
| 10-React前端与AgenticUI | 02 | [React 与 SSE 流式 UI](教程/10-React前端与AgenticUI/02-React与SSE流式UI.md) | EventSource、流式渲染、打字机效果 |
| 10-React前端与AgenticUI | 03 | [Agentic-UI 设计](教程/10-React前端与AgenticUI/03-Agentic-UI设计.md) | 工具调用可视化、人工确认、过程透明、Agent 用户体验与中间过程可见性 |
| 10-React前端与AgenticUI | 04 | [流式工具调用与事件协议](教程/10-React前端与AgenticUI/04-流式工具调用与事件协议.md) | 事件类型、流式 ToolCall、前端事件协议 |
| 11-企业级架构主干 | 00 | [管控分离架构](教程/11-企业级架构主干/00-管控分离架构.md) | 数据面/控制面、ControlPlane 设计模式、Agent Mesh、Sidecar |
| 11-企业级架构主干 | 01 | [微服务拆分与 Agent 部署](教程/11-企业级架构主干/01-微服务拆分与Agent部署.md) | 微服务、容器化、服务网格 |
| 11-企业级架构主干 | 02 | [事件驱动 Agent 架构](教程/11-企业级架构主干/02-事件驱动Agent架构.md) | 事件驱动、事件溯源、与 Kafka 协同 |
| 11-企业级架构主干 | 03 | [全链路可观测性](教程/11-企业级架构主干/03-全链路可观测性.md) | Tracing、Metrics、Micrometer、OpenTelemetry |
| 11-企业级架构主干 | 04 | [工具执行可观测与审计](教程/11-企业级架构主干/04-工具执行可观测与审计.md) | 工具调用日志、审计追踪 |
| 11-企业级架构主干 | 05 | [多页面流式响应与会话管理](教程/11-企业级架构主干/05-多页面流式响应与会话管理.md) | 多 Tab、会话隔离、前端流式 |
| 11-企业级架构主干 | 06 | [历史记录持久化与合规](教程/11-企业级架构主干/06-历史记录持久化与合规.md) | 对话存档、GDPR、数据保留策略 |
| 11-企业级架构主干 | 07 | [多租户隔离与资源治理](教程/11-企业级架构主干/07-多租户隔离与资源治理.md) | 租户隔离、资源配额、命名空间 |
| 11-企业级架构主干 | 08 | [成本治理与 Token 计量](教程/11-企业级架构主干/08-成本治理与Token计量.md) | Token 计费、成本告警、预算控制 |
| 11-企业级架构主干 | 09 | [Human-in-the-Loop 与审批流](教程/11-企业级架构主干/09-Human-in-the-Loop与审批流.md) | 人工审批、工作流、低置信度拦截 |
| 11-企业级架构主干 | 10 | [灰度发布与版本管理](教程/11-企业级架构主干/10-灰度发布与版本管理.md) | 灰度策略、A/B 测试、回滚 |
| 11-企业级架构主干 | 11 | [容错与弹性设计](教程/11-企业级架构主干/11-容错与弹性设计.md) | 重试、熔断、降级、超时 |
| 11-企业级架构主干 | 12 | [安全与权限控制](教程/11-企业级架构主干/12-安全与权限控制.md) | RBAC、Prompt 注入防御、数据脱敏 |
| 11-企业级架构主干 | 13 | [模型路由与降级](教程/11-企业级架构主干/13-模型路由与降级.md) | 多模型路由、降级策略、成本优化 |
| 11-企业级架构主干 | 14 | [推理模型与思考预算编程](教程/11-企业级架构主干/14-推理模型与思考预算编程.md) | reasoning-effort、思考预算、reasoning_content 回传陷阱 |
| 11-企业级架构主干 | 15 | [部署与运维](教程/11-企业级架构主干/15-部署与运维.md) | Docker、K8s、CI/CD、蓝绿部署 |
| 11-企业级架构主干 | 16 | [输入输出护栏与内容审核](教程/11-企业级架构主干/16-输入输出护栏与内容审核.md) | 四审查面、Moderation 审核闸、三档处置矩阵、双闸管线、fail-open/closed |
| 11-企业级架构主干 | 17 | [工具集成与防腐层](教程/11-企业级架构主干/17-工具集成与防腐层.md) | 遗留系统接入、防腐层、四种集成风格、分阶段只读→写 |
| 11-企业级架构主干 | 18 | [IM渠道接入工程](教程/11-企业级架构主干/18-IM渠道接入工程.md) | 钉钉/飞书/企微/Slack 适配层、回调验签幂等、流式三策略 |
| 11-企业级架构主干 | 19 | [高可用与灾备设计](教程/11-企业级架构主干/19-高可用与灾备设计.md) | 三层高可用、四故障域 RTO/RPO、多 AZ/多区域、切换 runbook |
| 11-企业级架构主干 | 20 | [API版本管理与产品化](教程/11-企业级架构主干/20-API版本管理与产品化.md) | Framework 7 原生版本化、弃用状态机与 Sunset 头、双版本并行 |
| 11-企业级架构主干 | 21 | [依赖与版本升级治理](教程/11-企业级架构主干/21-依赖与版本升级治理.md) | 依赖升级、版本策略、升级治理 |
| 12-Agent安全深度 | 00 | [Prompt 注入分类与案例](教程/12-Agent安全深度/00-Prompt注入分类与案例.md) | 直接/间接注入、真实案例 |
| 12-Agent安全深度 | 01 | [Prompt 注入防御](教程/12-Agent安全深度/01-Prompt注入防御.md) | 注入防御、输入过滤、权限最小化 |
| 12-Agent安全深度 | 02 | [ToolPoisoning 攻击](教程/12-Agent安全深度/02-ToolPoisoning攻击.md) | 工具投毒、描述注入、供应链 |
| 12-Agent安全深度 | 03 | [数据泄露防护](教程/12-Agent安全深度/03-数据泄露防护.md) | DLP、脱敏、泄露路径 |
| 12-Agent安全深度 | 04 | [沙箱与隔离机制](教程/12-Agent安全深度/04-沙箱与隔离机制.md) | Docker/gVisor/Kata/Firecracker/WASM 对比与选型 |
| 12-Agent安全深度 | 05 | [Agent 机器身份与 OAuth](教程/12-Agent安全深度/05-Agent机器身份与OAuth.md) | 机器身份、OAuth 流程、凭证管理 |
| 12-Agent安全深度 | 06 | [用户身份联邦与企业权限传导](教程/12-Agent安全深度/06-用户身份联邦与企业权限传导.md) | 身份联邦、权限传导、企业集成 |
| 12-Agent安全深度 | 07 | [数据分类分级与密级传导](教程/12-Agent安全深度/07-数据分类分级与密级传导.md) | 分类分级、密级标签、传导链 |
| 12-Agent安全深度 | 08 | [红队与对抗测试方法论](教程/12-Agent安全深度/08-红队与对抗测试方法论.md) | 红队、对抗测试、攻击面评估 |
| 13-Observation可观测 | 00 | [Observation 最小闭环：Agent 各阶段输出打印到控制台](教程/13-Observation可观测/00-最小闭环：Agent各阶段输出打印到控制台.md) | ObservationRegistry、最小可运行观测 |
| 13-Observation可观测 | 01 | [读懂输出：span 树与观测生命周期](教程/13-Observation可观测/01-读懂输出：span树与观测生命周期.md) | span 树、Observation 生命周期四阶段 |
| 13-Observation可观测 | 02 | [组件交互：Registry、Handler、Convention、Filter 协作](教程/13-Observation可观测/02-组件交互：Registry、Handler、Convention、Filter协作.md) | 四大组件职责与协作机制 |
| 13-Observation可观测 | 03 | [自定义 Handler：收集 Agent 阶段事件流](教程/13-Observation可观测/03-自定义Handler：收集Agent阶段事件流.md) | 自定义 ObservationHandler、事件收集 |
| 13-Observation可观测 | 04 | [自定义 Convention 与 Filter：工业标签与脱敏](教程/13-Observation可观测/04-自定义Convention与Filter：工业标签与脱敏.md) | Convention 命名约定、Filter 脱敏 |
| 13-Observation可观测 | 05 | [前端展示：SSE 推送观测时间线](教程/13-Observation可观测/05-前端展示：SSE推送观测时间线.md) | 观测事件→SSE→前端时间线 |
| 13-Observation可观测 | 06 | [Trace 链路：traceId 贯穿 HTTP、LLM、工具与日志](教程/13-Observation可观测/06-Trace链路：traceId贯穿HTTP、LLM、工具与日志.md) | Observation 微观 trace 传播 |
| 13-Observation可观测 | 07 | [指标治理：Token 计量、SLO 与基数熔断](教程/13-Observation可观测/07-指标治理：Token计量、SLO与基数熔断.md) | MeterFilter、基数治理、SLO |
| 13-Observation可观测 | 08 | [流式响应的观测：stream 模式下的 span 闭合](教程/13-Observation可观测/08-流式响应的观测：stream模式下的span闭合.md) | 流式场景 span 生命周期 |
| 13-Observation可观测 | 09 | [Advisor 与 RAG 观测：检索质量可观测](教程/13-Observation可观测/09-Advisor与RAG观测：检索质量可观测.md) | Advisor 观测埋点、检索质量指标 |
| 13-Observation可观测 | 10 | [观测测试与跨服务传播](教程/13-Observation可观测/10-观测测试与跨服务传播：TestObservationRegistry与trace透传.md) | TestObservationRegistry、跨服务 trace 透传 |
| 13-Observation可观测 | 11 | [深度整合：SpringAI2 与 Observation 的完整结合面](教程/13-Observation可观测/11-深度整合：SpringAI2与Observation的完整结合面.md) | Spring AI 2.0 观测面全量对照、OTel 管道与 gen_ai 语义约定 |
| 13-Observation可观测 | 12 | [综合实战：工业巡检 Agent 可观测闭环](教程/13-Observation可观测/12-综合实战：工业巡检Agent可观测闭环.md) | 工业标签、脱敏、SSE 时间线综合实战 |
| 14-TraceId全链路追踪 | 00 | [TraceId 最小闭环：日志里长出 traceId](教程/14-TraceId全链路追踪/00-最小闭环：日志里长出traceId.md) | 两个依赖、traceId 自动注入日志 |
| 14-TraceId全链路追踪 | 01 | [读懂族谱：traceId、spanId 与 span 树](教程/14-TraceId全链路追踪/01-读懂族谱：traceId、spanId与span树.md) | trace/span 概念、族谱关系 |
| 14-TraceId全链路追踪 | 02 | [Tracer 编程模型：手动开 span](教程/14-TraceId全链路追踪/02-Tracer编程模型：手动开span.md) | Tracer API、手动 span 与属性 |
| 14-TraceId全链路追踪 | 03 | [Baggage：业务属性随链路传播](教程/14-TraceId全链路追踪/03-Baggage：业务属性随链路传播.md) | Baggage 原理、业务字段透传 |
| 14-TraceId全链路追踪 | 04 | [记录：traceId 落日志、响应头与链路档案](教程/14-TraceId全链路追踪/04-记录：traceId落日志、响应头与链路档案.md) | 三通道记录：日志/响应头/档案 |
| 14-TraceId全链路追踪 | 05 | [跨服务传播：traceparent 穿透 WebClient](教程/14-TraceId全链路追踪/05-跨服务传播：traceparent穿透WebClient.md) | W3C traceparent、WebClient 传播 |
| 14-TraceId全链路追踪 | 06 | [展示：SSE 推送 trace 时间线到前端](教程/14-TraceId全链路追踪/06-展示：SSE推送trace时间线到前端.md) | trace 数据→SSE→前端时间线 |
| 14-TraceId全链路追踪 | 07 | [管控分离微服务落地：traceId 架构](教程/14-TraceId全链路追踪/07-管控分离微服务落地：traceId架构.md) | 多服务 trace 架构与治理面 |
| 14-TraceId全链路追踪 | 08 | [存储工程：span 数据落到哪、怎么存、怎么查](教程/14-TraceId全链路追踪/08-存储工程：span数据落到哪怎么存怎么查.md) | span 存储、索引、查询 |
| 14-TraceId全链路追踪 | 09 | [使用运营：从排障到告警、成本与飞轮](教程/14-TraceId全链路追踪/09-使用运营：从排障到告警成本与飞轮.md) | trace 运营、告警、成本归因 |
| 14-TraceId全链路追踪 | 10 | [综合实战：工业巡检 Agent 的 traceId 闭环](教程/14-TraceId全链路追踪/10-综合实战：工业巡检Agent的traceId闭环.md) | traceId 全链路综合实战 |
| 15-架构师进阶 | 00 | [上下文工程](教程/15-架构师进阶/00-上下文工程.md) | 上下文窗口管理、压缩、截断策略、五层拼接生产化管线 |
| 15-架构师进阶 | 01 | [语义缓存实现](教程/15-架构师进阶/01-语义缓存实现.md) | 语义缓存、向量相似匹配、缓存命中 |
| 15-架构师进阶 | 02 | [Prompt缓存与KVCache](教程/15-架构师进阶/02-Prompt缓存与KVCache.md) | 前缀缓存、KV Cache、缓存友好层序 |
| 15-架构师进阶 | 03 | [多级缓存架构](教程/15-架构师进阶/03-多级缓存架构.md) | 多级缓存、本地+远程、失效策略 |
| 15-架构师进阶 | 04 | [高级 RAG 与 Agentic RAG](教程/15-架构师进阶/04-高级RAG与AgenticRAG.md) | 混合检索、重排序、Agentic RAG |
| 15-架构师进阶 | 05 | [GraphRAG 工程化](教程/15-架构师进阶/05-GraphRAG工程化.md) | 知识图谱、Neo4j 落地、多跳推理、GraphRAG 工程化 |
| 15-架构师进阶 | 06 | [索引与检索工程深度](教程/15-架构师进阶/06-索引与检索工程深度.md) | HNSW/IVF/量化索引、延迟-召回曲线、multi-vector 存储工程、分片 |
| 15-架构师进阶 | 07 | [重排序与 Rerank 工程](教程/15-架构师进阶/07-重排序与Rerank工程.md) | 两阶段管线、三路线选型、nDCG 评估 |
| 15-架构师进阶 | 08 | [检索权限与文档级裁剪](教程/15-架构师进阶/08-检索权限与文档级裁剪.md) | filter-during、权限翻译层、失效模式 |
| 15-架构师进阶 | 09 | [Agent 工作流编排](教程/15-架构师进阶/09-Agent工作流编排.md) | DAG、状态机编排、条件分支 |
| 15-架构师进阶 | 10 | [自我反思与 Agent 评估](教程/15-架构师进阶/10-自我反思与Agent评估.md) | 自我评估、Reflection、质量度量 |
| 15-架构师进阶 | 11 | [Agent 性能优化](教程/15-架构师进阶/11-Agent性能优化.md) | 延迟优化、吞吐提升、缓存策略 |
| 15-架构师进阶 | 12 | [批量推理与请求合并](教程/15-架构师进阶/12-批量推理与请求合并.md) | 批处理、请求合并、吞吐优化 |
| 15-架构师进阶 | 13 | [高级记忆架构](教程/15-架构师进阶/13-高级记忆架构.md) | 三层记忆、语义/情景记忆、工业级记忆读写与演化衰减 |
| 15-架构师进阶 | 14 | [长任务持久化与中断恢复](教程/15-架构师进阶/14-长任务持久化与中断恢复.md) | 任务持久化、Checkpoint、恢复 |
| 15-架构师进阶 | 15 | [数据飞轮与持续改进](教程/15-架构师进阶/15-数据飞轮与持续改进.md) | 数据闭环、反馈飞轮、企业级飞轮四环齿轮 |
| 15-架构师进阶 | 16 | [响应式错误处理](教程/15-架构师进阶/16-响应式错误处理.md) | Reactor 错误处理、错误边界 |
| 15-架构师进阶 | 17 | [Agent 治理与合规框架](教程/15-架构师进阶/17-Agent治理与合规框架.md) | AI 治理、合规审计、政策引擎 |
| 15-架构师进阶 | 18 | [多模型协作与供应策略](教程/15-架构师进阶/18-多模型协作与供应策略.md) | 模型组合、供应策略、混合推理 |
| 15-架构师进阶 | 19 | [Agent 架构反模式与避坑指南](教程/15-架构师进阶/19-Agent架构反模式与避坑指南.md) | 十大反模式、避坑清单、收官总结 |
| 16-评估与可观测生态 | 00 | [Langfuse 与 Ragas 集成](教程/16-评估与可观测生态/00-Langfuse与Ragas集成.md) | Langfuse、Ragas、评估平台对接 |
| 16-评估与可观测生态 | 01 | [LLM-as-Judge 工程化](教程/16-评估与可观测生态/01-LLM-as-Judge工程化.md) | 评委模型、判分提示、一致性校准 |
| 16-评估与可观测生态 | 02 | [评估数据集管理与版本化](教程/16-评估与可观测生态/02-评估数据集管理与版本化.md) | 金标数据集、版本化、防污染 |
| 16-评估与可观测生态 | 03 | [在线实验与 AB 统计](教程/16-评估与可观测生态/03-在线实验与AB统计.md) | A/B 实验、统计显著性、流量切分 |
| 16-评估与可观测生态 | 04 | [标注平台与人工质检运营](教程/16-评估与可观测生态/04-标注平台与人工质检运营.md) | 标注流程、人工质检、质检运营 |
| 17-测试策略 | 00 | [单元测试](教程/17-测试策略/00-单元测试.md) | 单元测试、Mock、Agent 单测 |
| 17-测试策略 | 01 | [集成测试](教程/17-测试策略/01-集成测试.md) | 集成测试、Testcontainers、端到端 |
| 17-测试策略 | 02 | [测试金字塔与分层投入](教程/17-测试策略/02-测试金字塔与分层投入.md) | 测试金字塔、分层策略、投入配比 |
| 17-测试策略 | 03 | [混沌工程与故障注入](教程/17-测试策略/03-混沌工程与故障注入.md) | 混沌工程、故障注入、韧性验证 |
| 18-调优实战与方法论 | 00 | [Agent 病理总论](教程/18-调优实战与方法论/00-Agent病理总论.md) | 四大症状域、五环节病因清单、六步归因推理链、归因决策树、三条诊断铁律 |
| 18-调优实战与方法论 | 01 | [AI 事件响应工程](教程/18-调优实战与方法论/01-AI事件响应工程.md) | 四形态、P0-P3 分级、Runbook 处置卡 |
| 18-调优实战与方法论 | 02 | [环节体检：五环节指标与判病阈值](教程/18-调优实战与方法论/02-环节体检：五环节指标与判病阈值.md) | 检索/工具/模型/上下文/编排分环节指标、健康基线、金标准集 |
| 18-调优实战与方法论 | 03 | [Prompt 调优工程](教程/18-调优实战与方法论/03-Prompt调优工程.md) | System Prompt 四层架构、few-shot 示例库、版本与回归门禁 |
| 18-调优实战与方法论 | 04 | [工具调优上：接口设计学](教程/18-调优实战与方法论/04-工具调优上：接口设计学.md) | 工具 schema/命名/描述设计学、粒度拆分、返回值工程 |
| 18-调优实战与方法论 | 05 | [工具调优下：执行与治理](教程/18-调优实战与方法论/05-工具调优下：执行与治理.md) | 执行模式选型、并行工具调用、幂等/熔断、租户工具目录、版本灰度 |
| 18-调优实战与方法论 | 06 | [架构调优](教程/18-调优实战与方法论/06-架构调优.md) | L0-L4 调优阶梯、成本-效果帕累托、影子双跑与回滚 |
| 18-调优实战与方法论 | 07 | [综合实战：一个效果差 Agent 的治愈全过程](教程/18-调优实战与方法论/07-综合实战：一个效果差Agent的治愈全过程.md) | 体检报告→三病因归因→三处方→回归灰度→复盘沉淀 |
| 19-AI治理与合规 | 00 | [NIST AI RMF 框架](教程/19-AI治理与合规/00-NIST-AI-RMF框架.md) | NIST AI RMF、治理框架、风险分级 |
| 19-AI治理与合规 | 01 | [模型卡片与数据卡片](教程/19-AI治理与合规/01-模型卡片与数据卡片.md) | 模型卡片、数据卡片、透明度文档 |
| 19-AI治理与合规 | 02 | [数据隐私与偏见检测](教程/19-AI治理与合规/02-数据隐私与偏见检测.md) | GDPR、个人信息保护、偏见检测与缓解 |
| 19-AI治理与合规 | 03 | [AIGC 内容标识与数字水印](教程/19-AI治理与合规/03-AIGC内容标识与数字水印.md) | 内容标识、数字水印、合规披露 |
| 19-AI治理与合规 | 04 | [算法备案与监管报送运营](教程/19-AI治理与合规/04-算法备案与监管报送运营.md) | 算法备案、监管报送、合规运营 |
| 19-AI治理与合规 | 05 | [Agent 资产清单与影子治理](教程/19-AI治理与合规/05-Agent资产清单与影子治理.md) | 资产清单、影子 Agent、治理台账 |
| 19-AI治理与合规 | 06 | [模型供应商合同与 SLA 审查](教程/19-AI治理与合规/06-模型供应商合同与SLA审查.md) | 供应商合同、SLA 审查、数据条款 |
| 20-AIInfra与推理部署 | 00 | [vLLM 推理服务与 SpringAI 集成](教程/20-AIInfra与推理部署/00-vLLM推理服务与SpringAI集成.md) | vLLM、推理服务、OpenAI 兼容接入 |
| 20-AIInfra与推理部署 | 01 | [vLLM 调优与 GPU 容量规划](教程/20-AIInfra与推理部署/01-vLLM调优与GPU容量规划.md) | vLLM 调优、容量规划、吞吐/显存 |
| 20-AIInfra与推理部署 | 02 | [GPU 调度与 K8s 部署](教程/20-AIInfra与推理部署/02-GPU调度与K8s部署.md) | GPU 调度、K8s 部署、资源配额 |
| 20-AIInfra与推理部署 | 03 | [微调与数据回流决策](教程/20-AIInfra与推理部署/03-微调与数据回流决策.md) | 微调时机、数据回流、决策框架 |
| 20-AIInfra与推理部署 | 04 | [Ollama 本地模型部署与 SpringAI 集成](教程/20-AIInfra与推理部署/04-Ollama本地模型部署与SpringAI集成.md) | Ollama、本地部署、端侧推理 |
| 20-AIInfra与推理部署 | 05 | [KVCache 分层卸载与跨实例共享](教程/20-AIInfra与推理部署/05-KVCache分层卸载与跨实例共享.md) | KV 卸载、LMCache、Mooncake、跨实例共享、PD 传输 |
| 21-架构决策与工程方法论 | 00 | [ADR 架构决策记录](教程/21-架构决策与工程方法论/00-ADR架构决策记录.md) | ADR、决策上下文、备选方案、取舍 |
| 21-架构决策与工程方法论 | 01 | [平台工程与组织采纳](教程/21-架构决策与工程方法论/01-平台工程与组织采纳.md) | 平台工程、组织采纳、推广策略 |
| 21-架构决策与工程方法论 | 02 | [工程协作流程](教程/21-架构决策与工程方法论/02-工程协作流程.md) | 协作流程、评审机制、工程规范 |
| 22-前沿专题 | 00 | [SpringAI2-Agentic 架构](教程/22-前沿专题/00-SpringAI2-Agentic架构.md) | Agentic 模式、Spring AI 2.0 架构演进 |
| 22-前沿专题 | 01 | [ComputerUse 与浏览器 Agent](教程/22-前沿专题/01-ComputerUse与浏览器Agent.md) | 截图循环、Playwright MCP、护栏与审计 |
| 22-前沿专题 | 02 | [多模态 Agent 开发](教程/22-前沿专题/02-多模态Agent开发.md) | 图像/音频/文档输入、多模态 RAG、VLM 边界、图内注入 |
| 22-前沿专题 | 03 | [Agent 经济与支付集成](教程/22-前沿专题/03-Agent经济与支付集成.md) | 授权三闸、支付轨道、支付工具幂等、风险面 |
| 22-前沿专题 | 04 | [意图路由与路由编排](教程/22-前沿专题/04-意图路由与路由编排.md) | 意图识别三层漏斗、语义路由、按意图阈值、路由观测/漂移 |
| 22-前沿专题 | 05 | [路由表与语义路由](教程/22-前沿专题/05-路由表与语义路由.md) | 路由表、多级语义路由、阈值标定 |
| 22-前沿专题 | 06 | [超长任务与分布式工作流引擎](教程/22-前沿专题/06-超长任务与分布式工作流引擎.md) | Durable Workflow、Checkpoint 断点续跑、幂等重试、三层预算、死循环防护 |
| 22-前沿专题 | 07 | [Agent 间协作协议工程化](教程/22-前沿专题/07-Agent间协作协议工程化.md) | AgentCard 能力发现、任务委托协商、协议栈技术层、身份互信、委托不放大 |
| 22-前沿专题 | 08 | [边缘 Agent 与端云协同部署](教程/22-前沿专题/08-边缘Agent与端云协同部署.md) | 端云五形态、边缘推理栈、断网自治降级、TCO 经济账 |
| 22-前沿专题 | 09 | [Agent 可解释与透明工程](教程/22-前沿专题/09-Agent可解释与透明工程.md) | 可解释三维度、证据归因与校验、反事实、监管披露 |
| 22-前沿专题 | 10 | [语音与实时多模态工程](教程/22-前沿专题/10-语音与实时多模态工程.md) | 级联 vs 端到端架构、WebFlux 全 Reactive 语音管线、打断三机制 |
| 25-Agent工程工具实战 | 00 | [总览与双端定位](教程/25-Agent工程工具实战/00-总览与双端定位.md) | ClaudeCode CLI/Desktop 双端定位、学习地图 |
| 25-Agent工程工具实战 | 01 | [上下文工程与CLAUDE规则](教程/25-Agent工程工具实战/01-上下文工程与CLAUDE规则.md) | CLAUDE.md、上下文工程、规则分层 |
| 25-Agent工程工具实战 | 02 | [权限模型与settings分层](教程/25-Agent工程工具实战/02-权限模型与settings分层.md) | 权限模型、settings.json、分层配置 |
| 25-Agent工程工具实战 | 03 | [MCP与hooks高阶自动化](教程/25-Agent工程工具实战/03-MCP与hooks高阶自动化.md) | MCP 接入、hooks 自动化、高阶玩法 |
| 25-Agent工程工具实战 | 04 | [任务分解与人机分步协作](教程/25-Agent工程工具实战/04-任务分解与人机分步协作.md) | 先路由两裁剪律、分解四法（TDD 切步/prompt 链/artifact 闸门链/计划先行四问）、排序三律、人机分步全景时序、承载形态 |
| 25-Agent工程工具实战 | 07 | [长任务与断点续做实操](教程/25-Agent工程工具实战/07-长任务与断点续做实操.md) | 长任务、断点续做、隐性状态显性化 |
| 25-Agent工程工具实战 | 10 | [多Agent与AgentTeams实操](教程/25-Agent工程工具实战/10-多Agent与AgentTeams实操.md) | 子代理、Agent Teams、协作实操、五种协调模式 |
| 25-Agent工程工具实战 | 11 | [vibe coding实战方法论](教程/25-Agent工程工具实战/11-vibe%20coding实战方法论：真实工程场景怎么用好Agent.md) | 五拍循环、六类核心场景、11 类高频场景、长程任务、实证读法、跨工具对照 |
| 25-Agent工程工具实战 | 12 | [指令七机制与harness组件全景](教程/25-Agent工程工具实战/12-指令七机制与harness组件全景.md) | 七机制加载/压缩/权威总表、指令路由口诀、LSP/plugins/mods |
| 25-Agent工程工具实战 | 13 | [Skills完整构建指南](教程/25-Agent工程工具实战/13-Skills完整构建指南.md) | frontmatter 硬规则、九分类、五编排模式、验证回路四形态 |
| 25-Agent工程工具实战 | 14 | [评估evals实操](教程/25-Agent工程工具实战/14-评估evals实操.md) | grader 三类型、pass@k/pass^k、八步路线图、build-eval/hillclimb |
| 25-Agent工程工具实战 | 15 | [大型代码库与长青项目实战](教程/25-Agent工程工具实战/15-大型代码库与长青项目实战.md) | 可导航六招、CLAUDE.md 生命周期、组织层、context-as-artifact |
| 25-Agent工程工具实战 | 16 | [代码迁移与现代化实战](教程/25-Agent工程工具实战/16-代码迁移与现代化实战.md) | 六步迁移法、certificate/promotion policy、COBOL 4R |
| 25-Agent工程工具实战 | 17 | [Anthropic内部工程实践案例集](教程/25-Agent工程工具实战/17-Anthropic内部工程实践案例集.md) | 六层评审、收敛治理、incidents 即 eval、性能与 CI 变形 |
| 25-Agent工程工具实战 | 18 | [行业落地案例集](教程/25-Agent工程工具实战/18-行业落地案例集.md) | 产品矩阵、三阶段剧本、金融/法律/医疗约束手法 |
| 25-Agent工程工具实战 | 19 | [Academy课程学习路径](教程/25-Agent工程工具实战/19-Academy课程学习路径.md) | 课表总览、双线修读路径、课程-篇章映射 |
| 25-Agent工程工具实战 | 20 | [高频开发任务实操集](教程/25-Agent工程工具实战/20-高频开发任务实操集.md) | 修bug/性能/会话经济学/1M上下文/布局/API 六任务包、token 经济学、五分支决策 |
| 25-Agent工程工具实战 | 21 | [官方直播实操演示集](教程/25-Agent工程工具实战/21-官方直播实操演示集.md) | 四大心智模型、嵌套 CLAUDE.md、MCP ROI 框架、一心三用演示复盘、btw/test author |
| 25-Agent工程工具实战 | 22 | [高频场景实操时序手册](教程/25-Agent工程工具实战/22-高频场景实操时序手册.md) | 六场景交互时序图、闸门式放行、断点续做时序、会话自救、三层防线 |
| 25-Agent工程工具实战 | 23 | [动态工作流与自写harness](教程/25-Agent工程工具实战/23-动态工作流与自写harness.md) | 三大失效模式、agent/parallel/pipeline 三原语、六模式库、quarantine、effort 四档、GAN 式设计法 |
| 25-Agent工程工具实战 | 24 | [agent时代的源码控制与CI](教程/25-Agent工程工具实战/24-agent时代的源码控制与CI.md) | 瓶颈传导链、Scion 六原则、五条教训、merge queue 失效、TIA 架构与四条落地清单 |
| 25-Agent工程工具实战 | 25 | [多agent口径演进与人agent团队](教程/25-Agent工程工具实战/25-多agent口径演进与人agent团队.md) | 拆/合口径裁决、三场景判据、验证子代理四对策、迁移五步、人-agent 团队四课、趋势八条 |
| 26-AgentScopeJava框架 | 00 | [框架全景与选型定位](教程/26-AgentScopeJava框架/00-框架全景与选型定位.md) | 阿里主攻框架、双层架构、与 Spring AI 映射、选型判据 |
| 26-AgentScopeJava框架 | 01 | [环境搭建与第一个智能体](教程/26-AgentScopeJava框架/01-环境搭建与第一个智能体.md) | HarnessAgent、call/streamEvents、共享 Builder、WebFlux |
| 26-AgentScopeJava框架 | 02 | [消息模型与事件流](教程/26-AgentScopeJava框架/02-消息模型与事件流.md) | Msg/ContentBlock、31 事件、重建契约、SSE |
| 26-AgentScopeJava框架 | 03 | [ReActAgent内核与模型层](教程/26-AgentScopeJava框架/03-ReActAgent内核与模型层.md) | ReAct 循环、ModelRegistry、结构化输出、容错 |
| 26-AgentScopeJava框架 | 04 | [工具系统全解](教程/26-AgentScopeJava框架/04-工具系统全解.md) | @Tool/@ToolParam、ToolBase、MCP、工具组 |
| 26-AgentScopeJava框架 | 05 | [中间件五阶段](教程/26-AgentScopeJava框架/05-中间件五阶段.md) | 五钩子、order 语义、OtelTracing、对照 Advisor |
| 26-AgentScopeJava框架 | 06 | [权限系统与HITL](教程/26-AgentScopeJava框架/06-权限系统与HITL.md) | 三态决策、五模式、ConfirmResult 恢复、外部执行 |
| 26-AgentScopeJava框架 | 07 | [状态持久化与会话](教程/26-AgentScopeJava框架/07-状态持久化与会话.md) | AgentState、AgentStateStore、Transcript、版本对照 |
| 26-AgentScopeJava框架 | 08 | [工作区与文件系统](教程/26-AgentScopeJava框架/08-工作区与文件系统.md) | source of truth、三模式、IsolationScope、两层读 |
| 26-AgentScopeJava框架 | 09 | [记忆与上下文工程](教程/26-AgentScopeJava框架/09-记忆与上下文工程.md) | 双层记忆、三处 LLM 调用、压缩卸载 |
| 26-AgentScopeJava框架 | 10 | [子Agent编排](教程/26-AgentScopeJava框架/10-子Agent编排.md) | agent_spawn、同步后台、反向通知、流式转发 |
| 26-AgentScopeJava框架 | 11 | [沙箱与技能体系](教程/26-AgentScopeJava框架/11-沙箱与技能体系.md) | Docker/K8s 沙箱、快照、四层技能、自学习闭环 |
| 26-AgentScopeJava框架 | 12 | [计划模式与任务管理](教程/26-AgentScopeJava框架/12-计划模式与任务管理.md) | 只读阶段、HITL 退出、四终态、todo_write |
| 26-AgentScopeJava框架 | 13 | [SpringBoot集成与Channel网关](教程/26-AgentScopeJava框架/13-SpringBoot集成与Channel网关.md) | starter、ChatUiChannel、GatewayBootstrap、IM 适配 |
| 26-AgentScopeJava框架 | 14 | [基础篇收官：生产落地与选型对照](教程/26-AgentScopeJava框架/14-基础篇收官：生产落地与选型对照.md) | 生产检查单、选型决策、版本差异终表 |
| 26-AgentScopeJava框架 | 15 | [企业级架构与管控分离](教程/26-AgentScopeJava框架/15-企业级架构与管控分离.md) | 四角色参照、远程子Agent、A2A+Nacos、治理下沉 |
| 26-AgentScopeJava框架 | 16 | [多租户平台化落地](教程/26-AgentScopeJava框架/16-多租户平台化落地.md) | 三维身份、四层隔离、modelResolver 租户路由、配额 |
| 26-AgentScopeJava框架 | 17 | [安全纵深与合规生产化](教程/26-AgentScopeJava框架/17-安全纵深与合规生产化.md) | 三闸纵深、权限矩阵、镜像契约、密钥、注入收敛 |
| 26-AgentScopeJava框架 | 18 | [可观测成本治理与高可用](教程/26-AgentScopeJava框架/18-可观测成本治理与高可用.md) | span 树、指标四板斧、优雅停机、发布 checklist |
| 26-AgentScopeJava框架 | 19 | [工业级项目落地方法论与实战蓝图](教程/26-AgentScopeJava框架/19-工业级项目落地方法论与实战蓝图.md) | 五阶段路线、生产 builder、AIOps 蓝图、坑位速查 |
| 26-AgentScopeJava框架 | 20 | [源码深读：ReActAgent主循环与事件管线](教程/26-AgentScopeJava框架/20-源码深读：ReActAgent主循环与事件管线.md) | 5355 行解剖、双入口统一内核、五路分发、块配对、会话级中断 |
| 26-AgentScopeJava框架 | 21 | [源码深读：工具系统管线](教程/26-AgentScopeJava框架/21-源码深读：工具系统管线.md) | 门面五专管、六道检查五层装饰、并发安全分区、meta tool 实名 |
| 26-AgentScopeJava框架 | 22 | [源码深读：中间件链与钩子体系](教程/26-AgentScopeJava框架/22-源码深读：中间件链与钩子体系.md) | 78 行洋葱、order 物理位置、钩子 deprecated、同会话串行门 |
| 26-AgentScopeJava框架 | 23 | [源码深读：AgentState快照与状态管线](教程/26-AgentScopeJava框架/23-源码深读：AgentState快照与状态管线.md) | CAS 三态、三冲突策略、JsonFile 无版本实证、legacy 静默降级 |
| 26-AgentScopeJava框架 | 24 | [源码深读：HarnessAgent组装与记忆压缩管线](教程/26-AgentScopeJava框架/24-源码深读：HarnessAgent组装与记忆压缩管线.md) | 17 中间件装配、动态阈值、安全切点、滚动摘要、80K 卸载 |
| 26-AgentScopeJava框架 | 25 | [源码深读收官：架构模式取经手册](教程/26-AgentScopeJava框架/25-源码深读收官：架构模式取经手册.md) | 十大模式、自研搭建顺序、三大 Harness 对照、升级五步 |
| 27-LangChain4j框架 | 00 | [框架全景与选型定位](教程/27-LangChain4j框架/00-框架全景与选型定位.md) | 供应商中立定位、双轨版本、全景架构、三方映射 |
| 27-LangChain4j框架 | 01 | [环境搭建与第一个AI服务](教程/27-LangChain4j框架/01-环境搭建与第一个AI服务.md) | BOM 锁版、三要素、双 HelloWorld、javap 实证 |
| 27-LangChain4j框架 | 02 | [消息模型与ChatModel内核](教程/27-LangChain4j框架/02-消息模型与ChatModel内核.md) | 五消息、参数两层合并、流式异步、决策/路由/批处理 |
| 27-LangChain4j框架 | 03 | [AiServices声明式智能体](教程/27-LangChain4j框架/03-AiServices声明式智能体.md) | 模板体系、返回类型谱系、十站流水线、TokenStream |
| 27-LangChain4j框架 | 04 | [工具调用全解](教程/27-LangChain4j框架/04-工具调用全解.md) | @Tool 五属性、执行循环、动态工具、错误双轨、Saga 补偿 |
| 27-LangChain4j框架 | 05 | [聊天记忆与会话管理](教程/27-LangChain4j框架/05-聊天记忆与会话管理.md) | 三层记忆、双实现、单槽真相、Store SPI、双红线 |
| 27-LangChain4j框架 | 06 | [结构化输出与输出解析](教程/27-LangChain4j框架/06-结构化输出与输出解析.md) | 双轨分叉、类型谱系、静默降级、流式边界 |
| 27-LangChain4j框架 | 07 | [RAG基础：摄取管道](教程/27-LangChain4j框架/07-RAG基础：摄取管道.md) | 三形态、切分算法、中文双缺口、bge-zh 实证、Ingestor |
| 27-LangChain4j框架 | 08 | [RAG进阶：检索编排](教程/27-LangChain4j框架/08-RAG进阶：检索编排.md) | 五组件管线、Naive 等价性、多租户红线、RAG-as-Tool |
| 27-LangChain4j框架 | 09 | [模型供应商矩阵与适配层](教程/27-LangChain4j框架/09-模型供应商矩阵与适配层.md) | OpenAI 双模块、HTTP SPI、自实现清单、兼容端点暗雷 |
| 27-LangChain4j框架 | 10 | [SpringBoot集成](教程/27-LangChain4j框架/10-SpringBoot集成.md) | 双代 starter、@AiService 流水线、隐形 Bean 坑、Spring AI 共存 |
| 27-LangChain4j框架 | 11 | [MCP协议接入](教程/27-LangChain4j框架/11-MCP协议接入.md) | 自研协议栈、生命周期合同、三传输、治理 Provider |
| 27-LangChain4j框架 | 12 | [Agentic工作流编排](教程/27-LangChain4j框架/12-Agentic工作流编排.md) | @Agent、AgenticScope、四工作流、supervisor、PlannerLoop |
| 27-LangChain4j框架 | 13 | [Agentic高级模式与子模块](教程/27-LangChain4j框架/13-Agentic高级模式与子模块.md) | Planner SPI、HITL 双语义、双 checkpoint、Saga 补偿、a2a/mcp/patterns |
| 27-LangChain4j框架 | 14 | [可观测守卫与测试](教程/27-LangChain4j框架/14-可观测守卫与测试.md) | 四层观测、gen_ai 指标、Guardrails reprompt、测试三件套 |
| 27-LangChain4j框架 | 15 | [基础篇收官：生产落地与三方选型](教程/27-LangChain4j框架/15-基础篇收官：生产落地与三方选型.md) | 知识地图、生产检查单、三方选型决策树、版本差异终表 |
| 27-LangChain4j框架 | 16 | [企业级架构：管控分离与模型网关](教程/27-LangChain4j框架/16-企业级架构：管控分离与模型网关.md) | HTTP SPI 生产配置、RoutingChatModel 路由家族、决策路由、KV Cache、门面收口 |
| 27-LangChain4j框架 | 17 | [多租户与配额治理](教程/27-LangChain4j框架/17-多租户与配额治理.md) | InvocationContext/Parameters 通道、记忆分片 TTL、RAG 越权防御、配额闸门、成本归因 |
| 27-LangChain4j框架 | 18 | [安全纵深与合规生产化](教程/27-LangChain4j框架/18-安全纵深与合规生产化.md) | 五攻击面、输入输出护栏矩阵、工具三级权限、审计链与删除权 |
| 27-LangChain4j框架 | 19 | [可观测成本治理与高可用](教程/27-LangChain4j框架/19-可观测成本治理与高可用.md) | 指标体系生产化、三降本杠杆（BatchChatModel）、故障矩阵与降级三态、混沌探针 |
| 27-LangChain4j框架 | 20 | [工业级落地：灰度评估与数据飞轮](教程/27-LangChain4j框架/20-工业级落地：灰度评估与数据飞轮.md) | prompt 版本灰度、评估三层、飞轮四环节、reactor SPI 真相、升级纪律与总蓝图 |
| 28-HttpExchange声明式客户端 | 00 | [开篇：声明式HTTP客户端全景——接口即契约](教程/28-HttpExchange声明式客户端/00-开篇：声明式HTTP客户端全景——接口即契约.md) | 契约即面单、表达层与执行层、版本演进 6.0→7.0、双端契约 |
| 28-HttpExchange声明式客户端 | 01 | [第一个声明式客户端：手工装配跑通](教程/28-HttpExchange声明式客户端/01-第一个声明式客户端：手工装配跑通.md) | 四行装配、代理工厂/适配器规格、装配期时序、两大姿势错误 |
| 28-HttpExchange声明式客户端 | 02 | [契约注解与参数绑定全解](教程/28-HttpExchange声明式客户端/02-契约注解与参数绑定全解.md) | 七属性规格表、GET 属性不对称、参数九路、解析器链、反模式三炸 |
| 28-HttpExchange声明式客户端 | 03 | [返回类型矩阵与适配器选型](教程/28-HttpExchange声明式客户端/03-返回类型矩阵与适配器选型.md) | 同步五形+响应式七形、配对矩阵、blockTimeout、NotFound 装饰器 |
| 28-HttpExchange声明式客户端 | 04 | [错误处理与状态码工程](教程/28-HttpExchange声明式客户端/04-错误处理与状态码工程.md) | 异常两族、子类分诊表、错误体解包、404 特例、装饰器收口 |
| 28-HttpExchange声明式客户端 | 05 | [Boot自动装配：分组注册与按组配置](教程/28-HttpExchange声明式客户端/05-Boot自动装配：分组注册与按组配置.md) | ImportHttpServices、serviceclient 按组配置、4.1.0 超时覆盖陷阱实录与对策 |
| 28-HttpExchange声明式客户端 | 06 | [企业级实战：弹性、可观测与微服务通信](教程/28-HttpExchange声明式客户端/06-企业级实战：弹性、可观测与微服务通信.md) | 超时预算四层、重试幂等纪律、自动观测、连接池、契约假实现测试、十条速查 |

### 参考基准区

> 全体系 ground truth 与外部代码取经——写文档查 API、做架构选型时来这两夹。

| 分类 | 编号 | 主题 | 关键词 |
|------|------|------|--------|
| 23-SpringAI2-API基准 | 00 | [Advisor 与 ChatMemory 真实 API](教程/23-SpringAI2-API基准/00-Advisor与ChatMemory.md) | Advisor/ChatMemory 签名基准、javap 实证 |
| 23-SpringAI2-API基准 | 01 | [MCP 真实 API 与坐标](教程/23-SpringAI2-API基准/01-MCP真实API与坐标.md) | MCP 坐标、McpSyncClient、配置键基准 |
| 23-SpringAI2-API基准 | 02 | [Tool 与 Observation 真实 API](教程/23-SpringAI2-API基准/02-Tool与Observation真实API.md) | @Tool/@ToolParam、Observation 上下文基准 |
| 23-SpringAI2-API基准 | 03 | [ChatClient 与消息 API 基准](教程/23-SpringAI2-API基准/03-ChatClient与消息API基准.md) | ChatClient/Builder、RequestSpec/ResponseSpec、Message 体系、Prompt/PromptTemplate 签名基准 |
| 23-SpringAI2-API基准 | 04 | [模型、媒体与 RAG API 基准](教程/23-SpringAI2-API基准/04-模型媒体与RAG%20API基准.md) | ChatModel/EmbeddingModel、ChatOptions、Image/Audio/Moderation、Media、VectorStore/SearchRequest/Document、Evaluator |
| 24-开源代码深度分析 | 00-deepseek-harness | [总览与架构解析](教程/24-开源代码深度分析/00-deepseek-harness/00-总览与架构解析.md) 等 14 篇 | Cordis 插件范式、Agent 生命周期、设计哲学、Java 工程师借鉴手册 |
| 24-开源代码深度分析 | 01-codex-harness | [总体架构与会话Actor](教程/24-开源代码深度分析/01-codex-harness/00-总体架构与会话Actor.md) 等 6 篇 | 会话 Actor、工具审批沙箱、上下文压缩、Java 借鉴手册、纵向合成 |
| 24-开源代码深度分析 | 02-claude-code源码架构 | [总览与架构全景](教程/24-开源代码深度分析/02-claude-code源码架构/00-总览与架构全景.md) 等 12 篇 | 核心循环、系统提示词全解、工具系统、设计哲学 |
| 24-开源代码深度分析 | 03-三大Harness综合对比 | [总览与选型地图](教程/24-开源代码深度分析/03-三大Harness综合对比/00-总览与选型地图.md) 等 9 篇 | 六维度深度对比、Java 融合落地总手册 |


## 项目快速索引

| 项目 | 主题 | 核心技术 | 篇数 |
|------|------|----------|------|
| [00-智能客服系统](项目/00-智能客服系统/00-需求分析与架构设计.md) | 客服 Agent 全流程 | 工具调用 + RAG + 记忆 + 意图分流/坐席HITL/数据飞轮 | 11 |
| [01-智能文档助手](项目/01-智能文档助手/00-需求分析与架构设计.md) | 文档处理与检索 | 文档解析 + 混合检索重排 + GraphRAG/长文档/多模态 | 10 |
| [02-多Agent协作平台](项目/02-多Agent协作平台/00-需求分析与架构设计.md) | 多 Agent 编排 | 工具链 + DAG/A2A/协作评估 | 11 |
| [03-MCP工具网关](项目/03-MCP工具网关/00-需求分析与架构设计.md) | MCP 工具管理 | 双面网关 + Streamable/OAuth + 市场 + 联邦 | 10 |
| [04-React-Agent控制台](项目/04-React-Agent控制台/00-需求分析与生产态架构.md) | Agent 前端 | 流式对话 + 工具可视化 + 性能/多端/a11y | 11 |
| [05-对话机器人平台](项目/05-对话机器人平台/00-需求分析与架构设计.md) | 个人对话机器人平台 | 管控分离微服务 + 路由成本/能力开放/混沌 | 15 |
| [06-金融风控Agent系统](项目/06-金融风控Agent系统/00-需求分析与架构设计.md) | 金融风控 | HITL + 交叉验证 + 实时流式/监管/反欺诈 | 14 |
| [07-跨国多租户SaaS平台](项目/07-跨国多租户SaaS-Agent平台/00-需求分析与架构设计.md) | 跨国 SaaS | 多租户 + 数据驻留/全球调度/多币种 | 17 |
| [08-Agent供应链安全网关](项目/08-Agent供应链安全网关/00-需求分析与架构设计.md) | 供应链安全 | 工具准入 + SBOM/零信任/投毒检测 | 15 |
| [09-智能运维AIOps平台](项目/09-智能运维AIOps平台/00-需求分析与架构设计.md) | 智能运维 | 降噪RCA + 知识图谱/预测弹性/自愈 | 15 |
| [10-数据智能分析平台](项目/10-数据智能分析平台/00-需求分析与架构设计.md) | 数据分析 | SQL护栏 + 语义层/Text2SQL评测/血缘 | 16 |
| [11-工业质检与预测性维护](项目/11-工业质检与预测性维护/00-需求分析与架构设计.md) | 工业质检 | 多模态 + 边缘优化/融合质检/模型管理 | 15 |
| [12-研发效能DevOps平台](项目/12-研发效能DevOps平台/00-需求分析与架构设计.md) | 研发效能 | 多Agent评审 + 代码图谱/CICD自愈 | 15 |
| [13-事件溯源Agent运行时平台](项目/13-事件溯源Agent运行时平台/00-需求分析与架构设计.md) | 事件溯源 | 会话日志 + 版本化/快照/租户隔离 | 15 |
| [14-企业级多微服务管控Agent平台](项目/14-企业级多微服务管控Agent平台/00-需求分析与架构设计.md) | **综合旗舰** | 全能力：管控分离/多租户/工具治理/评估/安全/高可用/合规(标识/信创/BCM/ESG)/ADR/SRE | 36 |
| [15-企业级Agent操作系统内核](项目/15-企业级Agent操作系统内核/00-需求分析与架构设计.md) | **内核视角旗舰** | OS 隐喻：进程/syscall/记忆FS/调度cgroup/信号HITL/IPC-ns + 编排守护/沙箱/分布式内核HA | 14 |
| [16-企业级Agent服务网格](项目/16-企业级Agent服务网格/00-需求分析与架构设计.md) | **网格视角旗舰** | 零改造 Sidecar/xDS/身份mTLS/流量治理+混沌+Kill/自动遥测/联邦 + WAF/eBPF/A2A市场 | 14 |
| [17-企业级实时多模态交互Agent平台](项目/17-企业级实时多模态交互Agent平台/00-需求分析与架构设计.md) | **实时视角旗舰** | 延迟预算倒推：全双工/打断≤200ms/多模态/流中合规/边缘 + 情感/数字人/电话端侧 | 14 |
| [18-企业级Agent数据与知识中枢](项目/18-企业级Agent数据与知识中枢/00-需求分析与架构设计.md) | **知识视角旗舰** | 知识即资产：Connector/语义层/质量血缘/时效失效/检索/共享 + GraphRAG/变更回归/多模态联邦 | 14 |
| [19-企业级Agent信任与评测平台](项目/19-企业级Agent信任与评测平台/00-需求分析与架构设计.md) | **评测视角旗舰** | 效果可信：金标资产防污染/离线在线双评估/红队拦截率/五维信任分双卡闸门/飞轮AB + 轨迹沙箱/攻防自博弈/互认披露 | 14 |
| [20-企业级Agent经济与结算平台](项目/20-企业级Agent经济与结算平台/00-需求分析与架构设计.md) | **经济视角旗舰（第七旗舰）** | 交易可信：授权三闸/委托凭证/三源计量/幂等账本/多Agent分账/hash链审计/生态分润 + 预算治理/跨境合规/防套利/净额结算/协议互操作/信用体系 | 17 |
| [21-企业级Agent仿真与数字孪生平台](项目/21-企业级Agent仿真与数字孪生平台/00-需求分析与架构设计.md) | **仿真视角旗舰（第八旗舰）** | 变更可信：流量资产脱敏/全依赖替身/场景矩阵扫描/故障彩排/容量拐点/仿真闸门审批 + 合成冷启动/极端推演/孪生健康度 | 14 |
| [22-企业级Agent会话引擎](项目/22-企业级Agent会话引擎/00-需求分析与架构设计.md) | **会话引擎视角旗舰（第九旗舰）** | 交互可信：Actor会话核/三段取消/失败回填/审批三态key缓存/三路径压缩/JSONL恢复/steering + Guardian审阅/会话树/投影层 | 14 |
| [23-企业级Agent意图路由网关](项目/23-企业级Agent意图路由网关/00-需求分析与架构设计.md) | **入口路由视角旗舰（第十旗舰）** | 收敛入口：三层漏斗识别/语义路由/可执行链路由表/按意图阈值/观测漂移/灰度回滚/HITL兜底/两级缓存/审计回放/策略下发 | 14 |
| [24-企业级长任务工作流引擎](项目/24-企业级长任务工作流引擎/00-需求分析与架构设计.md) | **长任务可靠视角旗舰（第十一旗舰）** | 长任务=可持久化轨迹：Actor生命周期/三段式幂等/三层预算+死循环/DAG多Worker/断点续跑崩溃闭合/可视回放/独立引擎SPI/多机分布/成本台+HITL | 14 |
| [25-企业级Agent记忆中枢](项目/25-企业级Agent记忆中枢/00-需求分析与架构设计.md) | **记忆基础设施视角（第十二旗舰）** | 记忆=分层读写演化治理：三层记忆/窗口管理/长期持久化/语义混合召回/作用域隔离/演化衰减冲突消解/遗忘权Token预算/共享记忆/审计缓存 | 14 |
| [26-企业级Agent数据飞轮平台](项目/26-企业级Agent数据飞轮平台/00-需求分析与架构设计.md) | **飞轮收束视角旗舰（第十五旗舰）** | 飞轮=四环齿轮+免疫：多源采集免疫/五层血缘/评估门禁哨兵回流/归因定向修复/灰度守门/联邦共享/健康度/主动加速 | 14 |
| [27-企业级Agent协作平台](项目/27-企业级Agent协作平台/00-需求分析与架构设计.md) | **协作互操作视角旗舰（第十三旗舰）** | 协作=跨信任域发现+可控委托+可审计：AgentCard注册心跳/两级发现/协商两阶段委托/进度取消/身份互信委托不放大/注入边界结果校验/降级补偿/可观测联邦/协作市场 | 14 |
| [28-企业级Agent统一可观测平台](项目/28-企业级Agent统一可观测平台/00-需求分析与架构设计.md) | **可观测合一视角旗舰（第十六旗舰）** | 单一玻璃板：OTel管道脱敏采样/三视图下钻/成本会话归因/评测信号挂链/告警聚合根因/双层SLO错误预算/自动回滚双门/多租户双视角/容量画像 | 14 |
| [29-企业级边缘Agent部署平台](项目/29-企业级边缘Agent部署平台/00-需求分析与架构设计.md) | **边缘部署视角旗舰（第十八旗舰）** | 断网可用/数据不出域/延迟达标：节点纳管分组/模型分层分发灰度回滚/断网分层降级/端云三层分工/边缘四道安全/远程运维自愈/局域联邦/边缘AB/TCO运营 | 14 |
| [30-企业级Agent可解释与透明平台](项目/30-企业级Agent可解释与透明平台/00-需求分析与架构设计.md) | **可解释视角旗舰（第十四旗舰）** | 每个决策有证据链：时间线分层投影/证据归因两级校验防伪/分来源置信+校准/解释API快照/精确近似反事实/监管披露hash链/质量飞轮/置信×风险HITL | 14 |
| [31-企业级Agent上下文管理平台](项目/31-企业级Agent上下文管理平台/00-需求分析与架构设计.md) | **上下文中枢视角旗舰（第十七旗舰）** | 一个管线一份预算一套优先级：五层渐进瘦身/压缩三路径/分层配额场景模板/缓存友好层序三级缓存/装配留痕漂移检测/多租户隔离/端云分工 | 14 |
| [32-电商运营多Agent平台](项目/32-电商运营多Agent平台/00-需求分析与架构设计.md) | **多智能体编排（AgentScope）** | 统一入口+意图路由/专职Agent分工/审校流水线产物交接/会话记忆治理/HITL发布闸门/成本归因/会话键灰度 | 10 |
| [33-研发知识管家Agent平台](项目/33-研发知识管家Agent平台/00-需求分析与架构设计.md) | **状态与记忆工程（AgentScope）** | 知识问答+工作区/AgentState快照跨天恢复/记忆压缩/知识文件出处引用/计划模式断点续做/多用户隔离 | 10 |
| [34-Agent治理与运行时中台](项目/34-Agent治理与运行时中台/00-需求分析与架构设计.md) | **治理与管控（AgentScope）** | 示范业务Agent+工具/中间件链审计限流/钩子决策留痕/权限闸三档HITL/预算熔断/Gateway多Agent路由 | 10 |
| [35-合同智能审阅平台](项目/35-合同智能审阅平台/00-需求分析与架构设计.md) | **声明式智能体（LangChain4j）** | @AiService契约+结构化风险清单/审阅工具链/会话式审阅/流式进度/多模型交叉验证/RAG条款库 | 10 |
| [36-跨境电商内容生成中台](项目/36-跨境电商内容生成中台/00-需求分析与架构设计.md) | **多租户与RAG（LangChain4j）** | 文案生成契约/租户隔离EXPLICIT/自研ChatMemoryStore持久化/品牌知识库RAG/检索管线工程化/配额与AB | 10 |
| [37-企业模型网关与编排平台](项目/37-企业模型网关与编排平台/00-需求分析与架构设计.md) | **模型网关（LangChain4j）** | 低层ChatModel手动装配/统一对话接口/多模型路由/降级熔断/流式透传/工具注册编排/出口计量/灰度切流 | 10 |
| [38-客服SaaS托管平台](项目/38-客服SaaS托管平台/00-需求分析与架构设计.md) | **SaaS 多租户托管（AgentScope·同题对照项目 07）** | 租户隔离/租户配额熔断/租户级灰度话术升级——AgentScope 第 4 站（两框架切换路线，见 PLAN.md 切换路线卡） | 10 |

> 每项目内部结构统一：**00 需求架构（含★阅读顺序总览）→ 主体迭代 → 核心代码讲解 → 进阶迭代（领域深化）→ ADR 架构决策记录 → 工业前沿与演进收官**。文件名编号即阅读顺序。


## 附录去哪儿了

> **2026-10-14 板块合并**：原附录 27 夹 176 篇全部并入教程（26 夹重排为学习顺序）。旧引用按上表找新位置即可：

| 原附录主题 | 新位置（教程夹） |
|------------|------------------|
| 00-Java21新特性 | 02-Java21语言基座 |
| 01-LLM基础理论 + 02-Prompt工程 | 01-LLM基础与Prompt工程（注入防御篇入 12 夹） |
| 03-Spring-AI源码解析 | 05-SpringAI核心机制（源码三篇：01/03/09） |
| 04-测试策略 | 17-测试策略（Eval 深度并入 16 夹） |
| 05-SpringAI2-API基准 | 23-SpringAI2-API基准 |
| 06-企业级架构模式 | 11-企业级架构主干（沙箱篇入 12 夹） |
| 07-架构决策方法论 | 21-架构决策与工程方法论 |
| 08-Agent安全深度 + 16-Agent沙箱与执行环境 | 12-Agent安全深度 |
| 09-语义缓存与性能 | 15-架构师进阶（01/02/03/11） |
| 10-知识图谱工程 | 15-架构师进阶/05-GraphRAG工程化（两篇融合成新篇） |
| 11-评估与可观测生态 | 16-评估与可观测生态 |
| 12-AI治理与合规 | 19-AI治理与合规 |
| 13-Agent交互设计 | 10-React前端与AgenticUI（融入 03-Agentic-UI设计） |
| 14-开源代码深度分析 | 24-开源代码深度分析 |
| 15-AIInfra与推理部署 | 20-AIInfra与推理部署 |
| 17-路由与推理策略 | 22-前沿专题（04/05）+ 11 夹 14-推理模型与思考预算编程 |
| 18-可观测平台实践 | 13/14 夹相关篇 + 18 夹 01-AI事件响应工程 |
| 19-向量数据库与检索工程 | 15 夹 06-08 检索工程三篇 + 05 夹 14-嵌入模型升级与索引迁移 |
| 20-RedisReactive技术 | 06-RedisReactive技术 |
| 21-ReactorSink与流式推送 + 22-流式推送三路线最小Demo | 03-WebFlux与响应式编程（融入 03-Sinks详解、08-跨服务流与RedisStreams背压） |
| 23-SpringBoot-SDK开发 | 09-SpringBoot-SDK开发 |
| 24-Agent工程工具实战 | 25-Agent工程工具实战 |
| 25-Reactor执行模型与响应式实操 | 04-Reactor响应式实操 |
| 26-SpringSecurity工程 | 08-SpringSecurity工程 |


## 前沿调研快速索引

| 编号 | 主题 | 关键词 |
|------|------|--------|
| [00](前沿/00-A2A协议.md) | A2A 协议 | Google A2A、Agent 互操作、与 MCP 的关系 |
| [01](前沿/01-Agent操作系统.md) | Agent 操作系统 | Agent OS、运行时、调度、资源管理 |
| [02](前沿/02-多模态Agent.md) | 多模态 Agent | 视觉/音频 Agent、多模态 LLM |
| [03](前沿/03-Agent评测基准.md) | Agent 评测基准 | AgentBench、SWE-bench、GAIA、评估方法与局限性 |
| [04](前沿/04-MCP生态全景.md) | MCP 生态全景 | Server 注册中心、服务发现、工具市场、企业 Gateway |
| [05](前沿/05-Agent记忆前沿.md) | Agent 记忆前沿 | 记忆演化、神经记忆、持久化、遗忘机制 |
| [06](前沿/06-Spring-AI生态全景.md) | Spring AI 生态全景 | Spring AI Alibaba、Koog、JManus 对比与选型 |
| [10](前沿/10-边缘Agent与端云协同.md) | 边缘 Agent 与端云协同 | 端云五形态、边缘推理栈、断网韧性、经济账 |
| [12](前沿/12-推理时计算与长程推理.md) | 推理时计算与长程推理 | 推理时计算、Long Horizon RL、按需分档 |
| [13](前沿/13-Agent代码生成与SWE基准深挖.md) | Agent 代码生成与 SWE 基准 | SWE-bench、自动判定评测、金标分层 |
| [14](前沿/14-Chain-of-Agents与协作协议实证.md) | Chain-of-Agents 与协作协议实证 | 串行摘要/树状并行/角色分工 |
| [15](前沿/15-上下文压缩前沿.md) | 上下文压缩前沿 | KV 缓存量化、前缀缓存、Infini-attention |
| [16](前沿/16-多模态人工评测局限与自动化.md) | 多模态人工评测局限与自动化 | 混合判分、多法官一致性 |


## 技术栈说明

| 组件 | 版本 | 用途 |
|------|------|------|
| Java | 21（LTS） | 虚拟线程、Record、密封类、模式匹配 |
| Spring Boot | 4.1 | 应用框架、自动配置、Actuator |
| Spring AI | 2.0.0 | AI 模型集成、ChatClient、Tool、Memory |
| Spring WebFlux | (随 Spring Boot) | 响应式 Web、SSE 流式通信 |
| Reactor | (随 Spring Boot) | Mono/Flux 响应式编程 |
| Micrometer | (随 Spring Boot) | 可观测性、Metrics |


## 推荐学习路线（按学习顺序，全量 766 篇）

> **第一优先级：同一文件夹下文件/子文件夹从 00 计数，序号即学习顺序**——三个板块内部各自按编号线性阅读即可，本文补充的是跨板块的穿插时机（何时从教程切到项目、何时下钻教程主题夹与参考基准）。排序原则（与编写顺序相反，详见 CLAUDE.md）：**项目实践先行 → 遇到阻塞点查教程 → 教材不够深再下钻教程主题夹与规格基准（23 夹）→ 前沿扩展视野**。每阶段给出「主线（项目实践）」「配套教程（阻塞时按需查）」「下钻教程（深度不够时查）」三层。教程 24（开源代码深度分析）与前沿放在最后，因为它们需要前面全部知识做地基。
>
> **总览时间轴**（按每周 10~15 小时投入估算，总计约 7~10 个月）：

| 阶段 | 主题 | 主线 | 配套/下钻 |
|---|---|---|---|
| 0 | 地基准备 | ——（教程主线） | 概念 + 框架入门 + LLM/Prompt + Java21 |
| 1 | 第一个完整 Agent | 项目 00 智能客服 | 工具 / 记忆 / SSE |
| 2 | 检索与知识 | 项目 01 文档助手 | RAG / 向量库 / 检索工程 |
| 3 | Agent 模式与编排 | 项目 02 多Agent平台 | ReAct / 编排 / 长任务 |
| 4 | 协议与前端 | 项目 03 MCP网关 + 04 React控制台 | MCP / React / Reactor 实验 |
| 5 | 企业级主干（第一里程碑） | 项目 05 对话机器人平台 | 教程 11 企业级主干 + 12 安全 + 13/14 可观测 |
| 6 | 行业纵深 | 项目 06 金融 + 07 SaaS | 安全 / 治理 / 多租户 / 灰度 |
| 7 | 架构师进阶 | 项目 08/09 选一 | 教程 15 全夹 + 16/17 评估测试 + 06/07 中间件 |
| 8 | 专家纵深 | 项目 10-14 按主题选读 | 教程 18 调优 + 19 治理 + 20 AIInfra + 21 ADR + 08/09 工程课 |
| 9 | 前沿扩展 | 教程 22 前沿专题 + 24 开源分析 + 25 工具实战 | 前沿 00-16 |

**阻塞路由规则**（学习顺序的核心机制）：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TD
    P["主线：项目实践"] --> B1{"跑不通/<br/>不理解？"}
    B1 -->|是| T["查配套教程对应章节"]
    B1 -->|否| N["继续推进项目迭代"]
    T --> B2{"教程讲得<br/>不够深？"}
    B2 -->|是| A["下钻教程主题夹/规格基准（23夹）"]
    B2 -->|否| N2["回到项目继续"]
    A --> N2
```


### 阶段 0｜地基准备（1~2 周）

| 层 | 阅读顺序 | 说明 |
|----|----------|------|
| 教程主线 | 教程 00-Agent基础与核心/00-Agent核心概念 → 01-Spring-AI框架入门 → 02-ChatClient与对话模型 | 建立心智模型，跑通第一次模型调用 |
| 地基教程（通读） | 教程 01-LLM基础与Prompt工程/00-Transformer架构 → 04-Prompt模板管理（全 5 篇）；教程 02-Java21语言基座/00-Record与模式匹配 → 01-SealedClasses → 02-虚拟线程（全 3 篇，语法在前、并发在后） | LLM/Prompt 原理与 Java 21 语言基座，板块合并后这两夹就是地基主线的一部分 |

### 阶段 1｜第一个完整 Agent（2 周）

| 层 | 阅读顺序 | 说明 |
|----|----------|------|
| **项目主线** | 项目 00-智能客服系统（00 需求分析 → 01 最小Demo → 02 工具集成 → 03 RAG知识库 → 04 记忆与会话 → 05 核心代码讲解） | 第一个完整闭环，含 3 次迭代 |
| 配套教程（复习） | 教程 00-Agent基础与核心/03-工具调用（记忆查 04、RAG 查 05） | 项目迭代受阻时按需查 |
| 下钻教程 | 教程 05-SpringAI核心机制/00-ChatClient企业级全量样例 → 08-SSE流式通信（00-08 按序：全量样例、执行链源码、Advisor、执行链源码、状态管理、记忆持久化、结构化输出、工具进阶、SSE）；教程 17-测试策略/00-单元测试、01-集成测试 | 想吃透调用链或开始写测试时查 |

### 阶段 2｜检索与知识（2 周）

| 层 | 阅读顺序 | 说明 |
|----|----------|------|
| **项目主线** | 项目 01-智能文档助手（00 → 01 → 02 文档解析与向量化 → 03 多源检索与重排 → 04 核心代码讲解） | RAG 全链路实战 |
| 配套教程 | 教程 00-Agent基础与核心/05-RAG检索增强生成（入门）→ 教程 05-SpringAI核心机制/12-模块化RAG与RetrievalAugmentationAdvisor → 13-Embeddings与向量数据库全量样例 → 14-嵌入模型升级与索引迁移 | 检索主线：入门 → 模块化机制 → 全量 API → 升级迁移 |
| 下钻教程 | 教程 15-架构师进阶/04-高级RAG与AgenticRAG → 08-检索权限与文档级裁剪（04-08 按序：高级RAG、GraphRAG 工程化、索引与检索工程深度、重排序与 Rerank、检索权限与文档级裁剪） | 检索质量上不去时下钻 |

### 阶段 3｜Agent 模式与编排（2~3 周）

| 层 | 阅读顺序 | 说明 |
|----|----------|------|
| **项目主线** | 项目 02-多Agent协作平台（00 → 01 → 02 单Agent工具链 → 03 多Agent编排 → 04 任务委派与路由 → 05 核心代码讲解） | 从单 Agent 到多 Agent |
| 配套教程 | 教程 00-Agent基础与核心/07-ReAct推理模式 → 08-Plan-and-Execute模式 → 09-多Agent协作 | 编排模式主干三篇 |
| 下钻教程 | 教程 15-架构师进阶/09-Agent工作流编排、14-长任务持久化与中断恢复；教程 23-SpringAI2-API基准/00-Advisor与ChatMemory | 想懂框架内部机制与编排工程化时查 |

### 阶段 4｜协议与前端控制台（3 周）

| 层 | 阅读顺序 | 说明 |
|----|----------|------|
| **项目主线** | 项目 03-MCP工具网关（00→04）→ 项目 04-React-Agent控制台（00→05） | MCP 协议 + 前端可视化双线 |
| 配套教程 | 教程 05-SpringAI核心机制/10-MCP协议 → 11-MCP服务端开发与治理；教程 10-React前端与AgenticUI/00-React入门与现代前端工程 → 04-流式工具调用与事件协议（前端零基础则全 5 篇通读） | MCP 与前端两条配套线 |
| 响应式实验（穿插） | 教程 04-Reactor响应式实操/00-总览与环境搭建 起 15 篇按需实验（JUnit 绿三角即跑即看）；教程 03-WebFlux与响应式编程/03-Sinks详解、08-跨服务流与RedisStreams背压 | 流式 UI 卡壳时穿插补响应式，实验场与教材互为对照 |
| 下钻教程 | 教程 23-SpringAI2-API基准/01-MCP真实API与坐标、02-Tool与Observation真实API | MCP 坐标与真实签名 |

### 阶段 5｜企业级架构主干（4~6 周，第一里程碑）

| 层 | 阅读顺序 | 说明 |
|----|----------|------|
| **项目主线** | 项目 05-对话机器人平台（00→09，11 篇：LLM网关→ControlPlane→工具服务化→可观测→多助手隔离→灰度AB→高可用容灾→核心代码） | 企业级能力的集中落地 |
| 配套教程 | 教程 11-企业级架构主干/00-管控分离架构 → 21-依赖与版本升级治理（全 23 篇按序） | 企业级主干教程，与项目 05 多对多呼应（管控/成本/灰度/高可用等主题在项目 05 有工程级落地；多租户等项目 05 不做，以教程为准） |
| 下钻教程 | 教程 12-Agent安全深度（00-08 全 9 篇）；教程 13-Observation可观测（全 13 篇）与教程 14-TraceId全链路追踪（全 12 篇）——观测两大系统课；教程 07-Kafka事件骨干（02 事件驱动涉及 Kafka 时） | 安全纵深 + 可观测深水区 + 事件骨干 |

### 阶段 6｜行业纵深（4~6 周）

| 层 | 阅读顺序 | 说明 |
|----|----------|------|
| **项目主线** | 项目 06-金融风控Agent系统（00→08：置信度分级→HITL审批→全量审计→多模型交叉验证→脱敏合规→成本治理部署）→ 项目 07-跨国多租户SaaS-Agent平台（00→11：数据隔离→配额限流→租户路由→计费→三维灰度→SLO容量→数据驻留→SOC2→DR多活） | 两大高合规行业纵深 |
| 配套教程 | 教程 15-架构师进阶/17-Agent治理与合规框架 | 治理框架总览 |
| 下钻教程 | 教程 12-Agent安全深度/00-Prompt注入分类与案例、01-Prompt注入防御、02-ToolPoisoning攻击、03-数据泄露防护；教程 19-AI治理与合规/00-NIST-AI-RMF框架、01-模型卡片与数据卡片、02-数据隐私与偏见检测 | 安全与治理深度 |

### 阶段 7｜架构师进阶（6~8 周）

| 层 | 阅读顺序 | 说明 |
|----|----------|------|
| **教程主线**（本阶段教程为主） | 教程 15-架构师进阶/00-上下文工程 → 19-Agent架构反模式与避坑指南（全 21 篇按序：上下文工程、三级缓存、高级RAG、GraphRAG、检索工程、编排、评估、性能、记忆、长任务、飞轮、响应式错误、治理合规、多模型供应，反模式篇收束全局） | 进阶能力主干 + 反模式收官 |
| **项目主线** | 项目 08-Agent供应链安全网关（00→09）或 项目 09-智能运维AIOps平台（00→09）——**二选一深入**，另一个可后补 | 安全纵深或可观测+HITL+长任务纵深 |
| 配套教程 | 教程 16-评估与可观测生态（全 5 篇）；教程 17-测试策略/02-测试金字塔与分层投入、03-混沌工程与故障注入 | 评估生态与测试工程化 |
| 下钻教程 | 教程 06-RedisReactive技术（00-16 系统课：状态后端/缓存三防/限流/Stream 事件流，Agent 中间件按需取用）；教程 07-Kafka事件骨干/05-性能调优与容量规划、09-Spring集成与Agent事件驱动落地 | 中间件系统课（Redis/Kafka），事件驱动架构的纵深 |

### 阶段 8｜专家纵深（6~8 周）

| 层 | 阅读顺序 | 说明 |
|----|----------|------|
| **项目主线** | 项目 10-数据智能分析平台（SQL安全/语义层/数据权限/AgenticRAG）→ 项目 11-工业质检与预测性维护（多模态/边缘/时序）→ 项目 12-研发效能DevOps平台（多Agent评审/工作流/评估闭环）→ 项目 13-事件溯源Agent运行时平台（事件溯源会话日志/能力缝/工具管线）→ **项目 14-企业级多微服务管控Agent平台（大型综合：多微服务管控分离/多租户/模型网关/工具治理/可观测/HITL/灰度成本/高可用/评估飞轮/多Agent/高级RAG/模型供应/可解释/安全纵深/前端/多模态 + ADR/数据模型/事件/SRE/运营/前沿，36 篇）**——**按职业方向选读**：数据方向优先10、工业方向优先11、效能方向优先12、运行时方向优先13、**综合平台方向优先14** | 四大行业纵深 + 综合平台旗舰，全读约 4 个月；项目 14 的事件骨干机制下钻 [教程 07-Kafka事件骨干/00-Kafka全景与核心概念](教程/07-Kafka事件骨干/00-Kafka全景与核心概念.md) |
| 教程主线 | 教程 18-调优实战与方法论/00-Agent病理总论 → 07-综合实战：一个效果差Agent的治愈全过程（全 8 篇按序）；教程 21-架构决策与工程方法论/00-ADR架构决策记录；教程 19-AI治理与合规（03-06 按需：内容标识、算法备案、资产治理、供应商 SLA） | 调优方法论 + 决策记录 + 治理合规纵深 |
| 下钻教程 | 教程 20-AIInfra与推理部署/00-vLLM推理服务与SpringAI集成、01-vLLM调优与GPU容量规划、02-GPU调度与K8s部署（自建推理，呼应教程 15-架构师进阶/18-多模型协作与供应策略 自建vs商用决策）；教程 08-SpringSecurity工程（00-12 全 14 篇，安全工程课）；教程 09-SpringBoot-SDK开发（00-08 全 9 篇，自定义 Starter 与 SDK 化） | Infra 与两门工程课：Security + SDK |

### 阶段 9｜前沿扩展（持续）

| 层 | 阅读顺序 | 说明 |
|----|----------|------|
| 教程主线 | 教程 22-前沿专题/00-SpringAI2-Agentic架构 → 10-语音与实时多模态工程（全 12 篇按序） | 前沿专题：Agentic 架构 → ComputerUse/多模态/经济/路由 → 超长任务/协作/边缘/可解释/语音 |
| 前沿全景 | 前沿 00-16 按编号通读 | 扩展视野，保持技术雷达 |
| 下钻教程 | 教程 24-开源代码深度分析：00-deepseek-harness/00-总览与架构解析 → 11-设计哲学与架构模式 → 12-Java工程师借鉴手册（三篇必读）→ 01-10 各子系统篇（按需）；01-codex-harness/00-05（会话引擎取经，配项目 22）；02-claude-code源码架构/00-10（Claude Code 架构与提示词全解）；03-三大Harness综合对比/00-08（六维度深度对比 + Java 融合总手册，读完三个子系列后的必读收束）；教程 25-Agent工程工具实战（全 12 篇，ClaudeCode 双端实操，边学边用；收官篇 10 把工具零件装成真实工程工作流） | 站在巨人肩膀上（DeepSeek / Codex / Claude Code 三大 Harness 全量代码分析）+ AI 工程工具链实战 |


## 附：职业发展方向调研最终结论（2026-08）

> **背景**：基于 2026 年 7~8 月两轮全量市场调研（猎聘《2026 人工智能行业人才供需趋势洞察》WAIC 报告、腾讯云 1 亿条招聘数据研究、紫牛新闻求职洞察、大厂实时 JD 抽样、JavaGuide 转型路线图、Addy Osmani/TechCrunch 职业趋势分析等 40+ 来源），回答"Python 算法 / Java+Spring AI Agent 平台 / Go 三条路线如何选"。

### 一、三路线前景排序（3~5 年）

| 排序 | 路线 | 前景判断 | 核心数据 |
|------|------|----------|----------|
| ① | **Java + Spring AI Agent 平台** | ⭐⭐⭐⭐⭐ 需求确定性最高，3~5 年标准化红利窗口（MCP/A2A 之于 Agent ≈ 2015 年 K8s 之于微服务） | 62% 企业已用 Java 支撑 AI；架构师新发职位 **+76.74%**（行业第一）；Agent Java 岗 25~50K、智能体方向 20~60K |
| ② | **Go / AI Infra** | ⭐⭐⭐⭐ 抗 AI 替代性最强，但岗位总量有限，"深而窄" | AI Infra 岗 40~70K·15 薪；腾讯/牛客 JD 明确 Go 为硬性要求；具身智能爆发抬升底座需求 |
| ③ | **Python 算法（作为独立路线）** | ⭐⭐ 收窄最快：算法岗增速仅 +12.84%（行业垫底）；"最紧缺"（TSI 2.64）是门票制造成的结构性稀缺 | 校招 35~45W（博士/论文价）vs 月薪 6,000 助理 offer 并存，回报方差全行业最大 |

### 二、最终选择：不对称组合，不三路并发也不单点押注

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TD
    subgraph main["主线 70%：Java+Spring AI Agent 平台架构"]
        B1["AI 平台工程：Gateway/多租户/成本治理/灰度"]
        B2["Agent 工程：编排/记忆/状态持久化/HITL"]
        B3["协议红利：MCP / A2A 标准化窗口"]
    end
    subgraph aux["辅线 20%：Python 保持算法触觉"]
        A1["读懂 LangChain/评测脚本；模型路由与降级决策有算法依据"]
    end
    subgraph reserve["储备 10%→15~20%：Go 挂钩 AI Infra"]
        C1["K8s/推理服务部署；第 2 年升级为第二曲线候选"]
    end
    main --> aux
    aux --> main
    reserve -.-> main
```

**为什么**：三路并发 = 三边都浅（AI 时代只为深度付费）；单点押注 = 丢掉最大差异化。市场上"懂算法语言"和"懂平台"的人都不少，**同时懂算法、企业平台、基础设施的工程师极少**——FDE 岗位（2026 年增速 1000%+，底薪 $200K+）本质上就是这个复合画像的定价。

### 三、Java Agent vs Go Agent（补充结论）

**写 Agent 的人 → Java 吃香**：存量企业系统 AI 化是主流路径，Spring AI 2.0 GA + LangChain4j + AgentScope Java 三线并行，受监管行业的合规型 Agent 天然选 Java。
**养 Agent 的底座 → Go 吃香**：Agent 网关、调度、观测平面、推理服务是 Go + K8s 主场，壁垒更高、更抗替代。
大厂 Agent 岗 JD（字节/腾讯/滴滴）语言要求均为"Python/Java/Go 任一"——企业按工程能力招人，不按语言。

### 四、关键时间窗与行动原则

1. **2026~2028 建仓期**：应用层红利约 2~3 年（之后培训批量供给涌入），协议标准化红利约 3~5 年
2. **2029 年前**完成"AI 应用工程师 → Agent 平台架构师"身份跃迁——从调 API 的人，变成设计别人在上面调 API 的平台的人
3. **叠能力，不换身份**：AI 技能叠加在任何既有技能上均有 40~50% 定价增益（腾讯云 1 亿条数据实证）
4. **经验可复利**：AI 行业 10 年+ 从业者年薪中位数 55.2 万（猎聘）——优先选"经验可积累"的方向，而非"吃论文新鲜度"的方向

**核心来源**：[猎聘 WAIC 2026 人才供需洞察](https://zhuanlan.zhihu.com/p/2061603921500566533) · [腾讯云 1 亿条招聘数据研究](https://cloud.tencent.com/developer/article/2674207) · [紫牛新闻 2026 求职洞察](https://www.yzwb.net/news/kj/202603/t20260309_329694.html) · [JavaGuide 后端转 AI Agent 路线图](https://javaguide.cn/roadmap/backend-to-ai-agent-roadmap.html) · [Red Hat：企业级 Agent 用 Java](https://developers.redhat.com/articles/2026/01/13/case-building-enterprise-agentic-apps-java) · [TechCrunch：FDE 崛起](https://techcrunch.com/2026/07/30/forward-deployed-engineers-are-the-ai-industrys-latest-talent-obsession/)
