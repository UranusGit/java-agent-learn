# PLAN.md — Java Agent 架构师文档执行轨道

> **⚠️ 当前状态（2026-10-15）**：**AgentScope 26 夹初学者适配批次当日收官（全 26 篇叙述层重构 + timeline 全替换为 0）**；LangChain4j 27 夹 21 篇及其适配亦收官；demo05 边开发边迭代任务挂起可随时恢复。
> **★ timeline 禁用（2026-10-15 用户指令，全体系生效）**：用户阅读工具解析不了 Mermaid `timeline` 图——**全部替换**为 flowchart/表格/编号列表；CLAUDE.md Mermaid 硬闸门已同步修订（原"版本演进路线一律用 timeline"废止）。**全体系存量已于 2026-10-16 清零（F6 卡），审计脚本 T1 阻断项永久闸门**。
> **初学者适配模式（样板 = 27 夹 16 篇，git 9a65786）**：叙述层五件套——① 定位块读者画像降门槛 + 全篇路线预告；② 每节"本节做什么"开头句 + 问题/场景开场替代概念砸脸；③ 术语首次出现给白话解释 + 军事题材类比（用户偏好题材）+ **类比失效边界**必须写；④ 每大节末 ❓ 一问自查（自问自答一行）；⑤ 验证步骤场景化（写清"你做什么→看到什么"）。**技术层零回退**：代码块/签名/规格表/curl/mermaid 结构（timeline 除外）/★标注/锚点全部不动。

# ✅ 教程企业级应用场景批量补充·03 夹批次（2026-11-10 用户指令：「分析教程文档使用的技术，补充企业级应用该技术的场景，越多越好，先做 03 文件夹中的文档」；当日收官 ✅——9 篇全绿，双自检 0 发现）

> **本轮追加指令（定版 demo 形态）**：① "企业级使用该技术点的基础 demo 就行……不要特别复杂的项目级别代码"；② "就像是 test06 这种的……按照 test 文件夹中 test 的方式组织"——demo = `test.testNN` 自包含小工程（启动类+控制器+yaml，路由 /testNN/**，curl 即验）；③ "知识点不要有损失，只能增不能减"；④ "教程中的代码和文档互相隔离，不要互相引用，不要说 xxx 文档/代码中已经有了、文档中省略之类的表述"——demo 自包含，不指向用户仓库已有文件。

> **归置口径（按 CLAUDE.md「新增内容归置判据」第一步=优先归入既有）**：企业级场景是既有篇的补充 → **逐篇补进正文**，不新建文件。每篇新增「企业级应用场景」一节（统一插在「总结」节之前，后续节号顺移并同步全部节号引用——含跨篇引用；03 夹 Sinks详解 的 §10 进阶篇有外部引用，该篇插入点后移至 §12 适用场景之前）。**形态（2026-11-10 用户两次补充指令定版）**：① 场景速查总表（按行业分组，枚举→表格）+ 3-4 个重点场景展开；② **每个重点场景配一个基础 demo**——"就像是 test06 这种的"：按用户仓库 `src/main/java/test/testNN` 小工程形态组织（启动类 `ApplicationTestNN` + `setAdditionalProfiles` + `/testNN/**` 路由 + `application-testNN.yaml` 三处逐字自洽，demo 代码口径对齐用户实码习惯：构造注入 public 字段/控制器直写），**不是项目级复杂代码**，curl/控制台输出即见效果；③ **知识点只增不能减**——改写场景段时既有知识点（类比/判据/引用锚点/一问自查）逐项保留，demo 是增量不是替换。场景锚定本篇已讲过的技术点（**零新 API 主张**；确需本篇未覆盖的操作符先 javap 实证——本批已实证 reactor-core 3.8.6 的 `Mono.flatMapMany/Mono.delay/Mono.defaultIfEmpty`），下钻锚点只指向真实存在的篇目。demo 工程号分配：00 篇=test31、01=test32、02=test33、03=test34、04=test35、05=test36、06=test37、07=test38、08=test39（用户可自改，自洽不能破）。**篇幅带宽：用户点名"越多越多"的扩容批次，S12 守恒带宽由本卡裁定放开（以场景具体不注水为界）。**
> **规则已沉淀（2026-11-10）**：本批口径与 demo 形态已升格为 CLAUDE.md 质量标准「★企业级场景补充与 testNN 基础 demo 律」+ 头部路由表行 + 项目概述批次登记——**后续夹（04 夹起）照该条续做即可，无需重推口径**；每夹开工时在本卡下方新增对应夹清单。
> **技术分析结论（教程 03 夹 = WebFlux与响应式编程，9 篇）**：技术主线 = WebFlux 注解/函数式路由 + WebClient + SSE · Reactor Mono/Flux 操作符与冷热流 · 背压四策略与令牌桶/信号量限流 · Sinks 家族（unicast/multicast/replay）+ FluxSink 桥接 · WebFlux vs MVC vs 虚拟线程选型与混合架构 · Reactor Context/WebSocket/弹性模式（timeout/retry/取消传播） · Schedulers 调度与专用池隔离 · StepVerifier/WebTestClient 测试与 reactor-netty 调优 · Redis Streams 跨服务流与消费组背压。

## 篇级清单（教程 03-WebFlux与响应式编程，9 篇）

| 篇 | 技术主题 | 状态 |
|---|---|---|
| 00-WebFlux从零入门 | WebFlux 线程模型/路由/WebClient/SSE/错误处理 | ✅ §9 企业级场景（速查表 12 行业 + 4 场景 × test31 demo + 尾节顺移/引用同步 + 修 05 夹死锚点 §10.5） |
| 01-Reactor核心 | Mono/Flux 操作符/冷热流/调度 | ✅ §10 企业级场景（速查表 13 行业 + 4 场景 × test32 demo：并行查数三兄弟/抖动弹性链/merge 告警汇聚/cache(ttl) 同题缓存；collectList/Mono.cache(Duration) 已 javap 实证 + 尾节顺移） |
| 02-背压与流量控制 | onBackpressureXxx/令牌桶/并发限流 | ✅ §10 企业级场景（速查表 12 行业 + 4 场景 × test33 demo：Drop/Latest 对照/RPM 令牌桶/批量写入防积压/供需差监控；flatMap 三参预取已实证；§3.5 的 §10 引用随节号顺移同步 + Disposable 类型修正） |
| 03-Sinks详解 | Sinks 家族/emit 语义/FluxSink/每会话 sink | ✅ §12 企业级场景（速查表 12 行业 + 4 场景 × test34 demo：半路加入回放 replay 对照 bestEffort/unicast SDK 回调桥/Sinks.One 远程指令长轮询/latestOrDefault 大屏状态值；双终端验证式；插入点 §12 前避让 §10.x 外部引用） |
| 04-WebFlux-vs-MVC | 选型/虚拟线程/混合架构 | ✅ §8 企业级场景（速查表 12 业务形态 + 3 决策 demo × test35：阻塞债盘点命令三档判定/双 starter 共存陷阱复现与修复/混合架构最小落地含 EventLoop 对照试验；§9→§10 两处结论引用同步 + 总结节顺移） |
| 05-WebFlux进阶实战 | Context/WebSocket/弹性模式/全局错误体 | ✅ §7 企业级场景（速查表 12 行业 + 4 场景 × test36 demo：租户上下文 Context 贯穿/审计受保护落库 DROP_OLDEST+串行/断连止损 doOnCancel+doFinally 分工/ProblemDetail 统一错误出口；尾节顺移 §8→§9） |
| 06-线程模型与调度器 | Schedulers/subscribeOn vs publishOn/池隔离/BlockHound | ✅ §8 企业级场景（速查表 12 行业 + 4 场景 × test37 demo：供应商专用池隔离/flatMap 并发钳制耗时对照/三段线程旅程 subscribeOn+publishOn/queued 过载快速失败并发 curl；陷阱清单→§9 总结→§10 顺移） |
| 07-WebFlux测试与性能调优 | StepVerifier/WebTestClient/连接池/压测口径 | ✅ §9 企业级场景（速查表 12 行业 + 4 demo × test38：WebTestClient SSE 回归测试类/小连接池排队快速失败含推演修正/TTFT 口径 curl 测量/20 并发连接压测最小模拟；陷阱清单→§10 总结→§11 顺移；§1-§8 外部引用零扰动） |
| 08-跨服务流与RedisStreams背压 | Redis Streams/消费组/三路线推送架构 | ✅ §8 企业级场景（速查表 12 行业 + 3 demo × test39：双消费组独立游标/僵尸消息 claim 认领重投/MAXLEN 裁剪保护；pending/claim/RecordId.of 已 javap 实证；本篇 yaml 保留 Redis 自动配置 + 需 redis-reactive 依赖标注；陷阱清单→§9 总结→§10 顺移） |

**后续夹排队**：~~03-WebFlux与响应式编程~~（✅ 9 篇）、~~04-Reactor响应式实操~~（✅ 14 篇）、~~05-SpringAI核心机制~~（✅ 17 篇，见上方 05 夹卡）、~~06-RedisReactive技术~~（✅ 17 篇，见上方 06 夹卡）、~~07-Kafka事件骨干~~（✅ 10 篇，见上方 07 夹卡）→ 下一夹待用户逐夹点名（实践课夹 08/09 照 04 夹口径，教材型夹照 03 夹口径）。

# ✅ 教程企业级应用场景批量补充·04 夹批次（2026-11-10 用户指令「开始04文件夹」；当日收官 ✅——14 篇全绿，双自检 0 发现：结构 0 / mermaid 审计 0）

> **demo 形态适配（夹惯例优先）**：04 夹是 JUnit 实践课夹（「★实践课·可见输出铁律」管辖：代码 = `src/test/java/` JUnit 形态，非 curl 工程）——场景 demo 沿用夹内既有惯例：**14 篇共用 `test25` 统一实验工程**（`ApplicationTest25` + `application-test25.yaml`，00 篇 §3 已立），场景 demo = 各篇 `TestNN` 类**追加 `@Test` 方法**（方法号接续该篇既有编号），IDE 绿三角 / `mvn test -Dtest=TestNN` 跑、控制台预期输出原文。**不新占 test31+ 号段**（03 夹的逐篇独立工程口径只适用于教材型夹；归置判据"优先归入既有"在此 = 归入 test25 既有工程）。后续实践课夹（06/08/09）照此口径。
> **插入点口径（比 03 夹更省）**：14 篇尾部结构统一 = 最后编号节 → 适用/不适用（无编号）→ 合上书自测（无编号）→「企业级应用场景」统一作为**新的最后一个编号节**插在「适用/不适用」前，**零节号顺移、零引用同步**（外部引用的 06§8 / 08§4 / 09§3 均在正文中部不受扰动）。
> **预期输出实证口径（全夹升级）**：42 个场景 demo 的预期控制台输出**全部经 /tmp jshell + 仓库 classpath 实跑取证**（`mvn dependency:build-classpath` 出 /tmp/cp04.txt；jshell 逐段跑真值落文档；毫秒数标注"以实测为准"并给实测样本值）——零凭记忆输出。
> **顺带实证修复（2 处既有编译错误）**：12/13 篇 §2 伪上游 `/chunked` handler 里裸 `Thread.sleep(100)`（`HttpHandler.handle` 只声明 `throws IOException`，lambda 内受检异常必须就地 try/catch）——jshell 实编译报错取证后修复，两篇 fixture 恢复可编译。

## 篇级清单（教程 04-Reactor响应式实操，14 篇）

| 篇 | 技术主题 | 状态 |
|---|---|---|
| 00-总览与环境搭建 | 执行模型四概念/test25 底座 | ✅ §9 企业级场景（速查表 12 行业判障现场 + 3 场景 test05-07：网关白屏判障组装vs订阅/审计埋点没执行/冷流双订阅短信轰炸） |
| 01-创建与惰性求值 | 静态工厂全集/惰性/冷流 | ✅ §10（12 行业 + 3 场景 test11-13：老 DAO null 桥接 justOrEmpty+fromCallable/fromRunnable 启动预热/Mono.error 提现校验门） |
| 02-变换与flatMap三兄弟 | map 族/flatMap 三兄弟/空展开 | ✅ §11（12 行业 + 3 场景 test10-12：详情页槽位序 flatMapSequential/黑名单异步过滤 1→0/积分可选增强 mapNotNull） |
| 03-组合上：zip家族与短路 | zip 三态/zipWhen/组合函数版 | ✅ §11（12 行业 + 3 场景 test11-13：发布双检查 zip+BiFunction/可选渠道空短路 varargs+defaultIfEmpty/租户配额门 zipWhen 双留） |
| 04-组合下：merge·concat·combineLatest | 合流三世界观/firstWithValue | ✅ §10（12 行业 + 3 场景 test11-13：SSE 三段帧 startWith+concatWith/三供应商分段 mergeSequential/分页 concat 正当场景） |
| 05-聚合与规约 | collect/reduce/scan/buffer/window | ✅ §12（12 行业 + 3 场景 test11-13：对账拼串 collect vs reduce GC 账/buffer 批量落库尾窗/collectMap 设备状态表后写覆盖） |
| 06-错误处理家族 | onError 家族/retryWhen/排布铁律 | ✅ §12（12 行业 + 3 场景 test12-14：两层翻译链观测→重试→翻译→降级/谓词精准降级防黑洞/fixedDelay 限流窗口重试） |
| 07-时间与超时 | timeout 间隔语义/delay/interval | ✅ §10（12 行业 + 3 场景 test10-12：生成总预算 take(Duration)/轮询骨架 takeUntilOther/流式僵死检测 timeout 中途触发） |
| 08-调度器与线程实操 | Schedulers/位置语义/block 守卫 | ✅ §12（12 行业 + 3 场景 test12-14：三段线程规划 subscribeOn+publishOn/single 审计串行化/fromExecutorService 老池接入） |
| 09-冷热流与多订阅者 | share/cache/publish/refCount | ✅ §8（12 行业 + 3 场景 test11-13：开盘广播 publish+connect/快照双限 cache(2,Duration)/集群配置广播 autoConnect(2)） |
| 10-Reactor Context实操 | contextWrite/deferContextual/隔离 | ✅ §9（12 行业 + 3 场景 test09-11：审计三键身份包/特性开关双读点+订阅级隔离/重试不丢身份 Context 随订阅） |
| 11-综合实战：迷你工具编排 | 编排六决策/三道安检/网关终审 | ✅ §8（12 行业 + 3 场景 test09-11：询价编排三安检全挂/分级 SLA 两级预算级联/流水线账单依赖串行） |
| 12-WebClient全谱 | retrieve vs exchangeToFlux/伪上游 | ✅ §9（12 行业 + 3 场景 test09-11：错误体解包 BadGateway+getResponseBodyAs/健康巡检 toBodilessEntity+zip/慢供应商超时切缓存快照；+§2 fixture 编译错误修复） |
| 13-DataBuffer与字节流 | 指针模型/窥探/join/split | ✅ §6（12 行业 + 3 场景 test08-10：计量窥探装饰器/网络流 join 拼帧 45B 实证/split 劈包分发；+§2 fixture 编译错误修复） |

# ✅ 教程企业级应用场景批量补充·05 夹批次（2026-11-10 用户指令「继续整改05文件夹」；当日收官 ✅——17 篇全绿，双自检 0 发现：结构 0 / mermaid 审计 114 块 0 阻断；批次中途进程中断一次，05 篇验收补完 + 10-13 篇重发，均无损）

> **demo 形态口径（教材型夹 → 03 夹逐篇独立工程口径）**：05 夹不是 JUnit 实践课夹 → 场景 demo = 各篇独立 `test.testNN` 小工程（启动类 `ApplicationTestNN` + `setAdditionalProfiles` + `/testNN/**` 路由 + `application-testNN.yaml` 四处逐字自洽，yaml 全文含全家桶 `autoconfigure.exclude` 清单；demo 本身用到 Spring AI 组件时对应自动配置**不排除**）。**工程号分配：00→test40、01→test41、02→test42、03→test43、04→test44、05→test45、06→test46、07→test47、08→test48、09→test49、10→test50、11→test51、12→test52、13→test53、14→test54、15→test55、16→test56**（用户可自改，自洽不能破）。端口统一 8081。
> **★ LLM 类 demo 预期输出口径（05 夹新立，区别于 03/04 夹）**：05 夹 demo 大多调真实 LLM（DeepSeek 兼容端点 `${MODEL_API_KEY}`，配置形态照 test06：`base-url: https://api.deepseek.com` + `chat.model`）——模型自然语言内容**不可逐字预测**，预期输出分两档：① **确定性场景**（不调模型：Advisor 短路/控制台打印/JSON Schema 生成/记忆存取/组件直接操作）→ 预期输出**原文**，必须 /tmp 实跑取证（照 04 夹口径）；② **LLM 调用场景** → curl 命令 + 预期输出**结构形态**（JSON 字段清单/SSE 帧格式/控制台行格式，固定部分照写、变化部分用占位说明），紧跟一句「模型自然语言内容每次生成不同，以实际返回为准」——**禁止编造模型回复文本冒充预期输出**。demo 代码一律 /tmp 建工程编译验证（复用仓库 pom 依赖口径）。
> **插入点口径（逐篇查尾部结构，被外部引用的节不得重编号）**：17 篇尾部结构不一（适用/不适用、总结、自测有编号有合并）——统一插在「适用/不适用场景」或「总结」之前；插入前先 grep 本篇内 `§N` 引用面（插入点之后的篇内引用全要顺移）+ 全库 `05-SpringAI核心机制/NN-篇名` 外部引用面（被外部引用的节保持原号，插入点移到它之后）。速查表行业数按各篇技术点定制（10-12 行），重点场景 3-4 个。

## 篇级清单（教程 05-SpringAI核心机制，17 篇）

| 篇 | 工程号 | 场景方向 | 状态 |
|---|---|---|---|
| 00-ChatClient企业级全量样例 | test40 | 统一入口：多租户 mutate 派生/模型路由 ChatOptions/模板文案生成/异常降级 | ✅ §16（12 行业 + 4 场景：多租户派生/路由网关/模板文案/降级出口确定性逐字取证；§16-18 顺移 17-19 零外部引用需改；实证 spring-ai-retry 是 optional 依赖 + curl 中文 query 须 URL 编码） |
| 01-ChatClient执行链源码 | test41 | 排障观测：链路分段耗时/日志观测排障/计时 Advisor 进链 | ✅ §10（12 行业 + 3 场景：计时 Advisor 双圈 HIGHEST/LOWEST 段位/log-prompt 实测 TracerNotPresent 路径也生效/不可达端点异常定位 3 轮恒定；原 §10→§11 零引用需改） |
| 02-Advisor链与拦截器 | test42 | 横切关注：合规前置短路/PII 脱敏/限流防刷/多 Advisor Order 组合 | ✅ §8（12 行业 + 4 场景全确定性——影子短路器链尾替身使连放行路径都不调模型；10 文件实跑与文档逐字节 diff 一致；§8-10 顺移 9-11 零外部引用需改） |
| 03-Advisor执行链源码 | test43 | 生产三件套：语义缓存命中/多模型路由/缓存+限流+路由段位组合 | ✅ §9（11 行业 + 3 场景：语义缓存命中/未命中/再命中三连、路由判定行确定+双模型真实调、三件套 700 段位七行取证；原 §9→§10） |
| 04-Agent状态管理 | test44 | 多轮会话：CONVERSATION_ID 续聊/多用户隔离/Token 预算窗口 | ✅ §8（11 行业 + 3 场景：工单续聊真实调 2 次+轨迹条数确定、隔离 leaked=false、窗口裁剪三形态字符数确定；原 §8→§9） |
| 05-ChatMemory持久化与工业级记忆存储 | test45 | 记忆治理：持久化落库/GDPR 删除权/会话审计/成本计量 | ✅ §10（10 行业 + 4 场景全确定性零模型调用：round-trip 读回对照/GDPR 删除范围/审计计量真相表/TTL 归档三证据；§10-12 顺移 11-13，外部引用最大 §8.2 零波及；进程中断后验收补完——正文完整、/tmp 残留已清） |
| 06-结构化输出 | test46 | 信息提取：工单分类 entity()/JSON Schema 门禁/批量抽取 | ✅ §9（11 行业 + 3 场景：工单分类真实调+字段名确定打印/Schema 门禁逐字+CI diff 叙事+破坏性实验/record-Jackson-converter round-trip 零手写 JSON；实证 Schema 天然全字段 required + additionalProperties:false；§9-11 顺移 10-12） |
| 07-工具调用进阶与ToolCallingManager | test47 | 工具管线：toolContext 身份/HITL 审批/动态上下线工具 | ✅ §12（12 行业 + 3 场景：toolContext 双租户对照/HITL 审批四步轨迹 9 行逐字/动态上下线清单确定+模型概率行为已注；实测沉淀 2 条：工具 description 写「高危」诱导模型先确认而不发起调用——风险分级属门禁名单不进描述、自定义 ToolCallingManager Bean 触发 @ConditionalOnMissingBean 让位使门禁自动生效；原 §12-13 顺移 13-14） |
| 08-SSE流式通信 | test48 | 流式出口：打字机客服/内容生成流/网关转发 | ✅ §12（12 行业 + 3 场景：打字机真实调 29 帧帧结构确定/断连止损 doOnCancel 3 轮恒定/伪上游网关中继 5 帧 od 逐字节核对；+顺带实证修复既有口径 2 处——§5.5「取消沿流传播到 LLM HTTP 连接」旧断言按 09 篇 §3.2 实证正本修正（三处：§5.5/§12.2 设计要点/速查表行）+ Demo 3 报文块字段冒号后空格改无空格（ServerSentEvent.format() sources 实证 append(字段名).append(':')）；§12-13 顺移 13-14） |
| 09-流式执行链源码解析 | test49 | 流式机制：delta 聚合观测/流式记忆 Advisor | ✅ §6（12 行业 + 3 场景：delta 逐帧观测+聚合恒等式/流式记忆 Advisor 聚合后存读回比对恒 true+窗口 2→4 条/parallelToolCalls(false) 串位防线——DeepSeek 实测保留并行到达但按 id 成组恰好演示合并器正常判据；javap 实证 6 项；原 6/7/8 顺移 7/8/9） |
| 10-MCP协议 | test50 | 工具生态：多系统工具汇聚/白名单管控（双工程形态照 test06） | ✅ §8（12 行业 + 3 场景双包 demo 照 test06 形态：统一接入真实调触发远程工具/McpToolFilter 白名单「协议层 vs 模型可见」双清单/initialized:false 离线自愈握手翻转；实证 3 条吸收进 demo：listTools()/.call() 内部 block EventLoop 必炸须 boundedElastic、任一侧 exclude McpServerAnnotationScannerAutoConfiguration 都启动失败、ASYNC+webflux 实跑通过；原 §8 顺移 §9 + 修 11 篇既有死锚 1 处） |
| 11-MCP服务端开发与治理 | test51 | 工具中台服务端：curl 三连验证/命名空间治理 | ✅ §6（11 行业 + 3 场景全确定性零模型：curl 三连全报文逐字/命名空间与 _v2 版本并行对照/错误语义三发负路径 -32601→-32602→isError 三层对照表；实测沉淀 2 条：-32601 报文后 SSE 流不关须 curl -m 限时、-32602 error.message 含 SDK 占位残留真实工具名在 data 字段；原 §6-7 顺移 7-8） |
| 12-模块化RAG与RetrievalAugmentationAdvisor | test52 | 知识库问答：企业文档检索/多租户隔离/ETL 入库 | ✅ §13（11 行业 + 3 场景：TokenTextSplitter 固定 1381 字符中英标点分块对照块尾 8 字符取证/RewriteQueryTransformer→MultiQueryExpander 1 变 4 结构确定/ContextualQueryAugmenter 三形态兜底对照全确定；顺带补 spring-ai-rag 2.0.0 jar 实证基线——本地原无 jar，dependency:get 拉取后全部 demo API javap+sources 复核；原 §13 总结顺移 §14） |
| 13-Embeddings与向量数据库全量样例 | test53 | 语义检索：相似推荐/元数据过滤检索/维度探测 | ✅ §10（12 行业 + 3 场景：租户过滤检索 FixedVectorEmbeddingModel 勾股数商固定向量分数逐字（1.0/0.6/0.3846/0.0）+泄漏对照/阈值四档沙盘零 API/端到端语义搜索——LM Studio 离线时本地 mock OpenAI 兼容端点走真实代码路径取证；铁律 0 沉淀：EMBED 嵌入文本实为 `docType+docId+正文` 模板（DefaultContentFormatter 抓包双证）、SimpleVectorStore 阈值 >= 判据/按分降序/过滤在相似度计算前；原 §10-11 顺移 11-12） |
| 14-嵌入模型升级与索引迁移 | test54 | 迁移运维：成本核算计算/回填验证流程（偏确定性） | ✅ §10（12 行业 + 3 场景全零模型离线可跑：回填成本三笔账计算器/SHA-256 幂等回填键同版本跳过换版本照回填/金标准 R@5 门禁 A/B 对照——B 组总分 +10pp 但表格类 -66.7pp 被类别门禁拦下，把 §5.1「总分不塌 ≠ 类别不塌」做成可计算演示；无号尾节保持无号零顺移） |
| 15-评估测试Evaluation | test55 | 质量门禁：badcase 回归集/门禁批量 runner | ✅ §9（11 行业 + 3 场景：确定性关键词门禁 GATE=PASS/FAIL 双档阈值可调+badcase 清单/指标化汇总 passRate/avgScore/minScore/真实 RelevancyEvaluator 裁判抽检——jdg-04「夹带片段外细节」实测 PASS 的裁判宽严教材入正文；原 §9-10 顺移 10-11） |
| 16-多模态与媒体能力 | test56 | 多模态内容：审核门禁/媒体输入对话（⚠ 需对应模型端点） | ✅ §9（11 行业 + 3 场景：审核门禁 stub 编排命中 403 固定话术/放行真实调 chat/媒体组装 CallAdvisor 短路打印 MIME 大小来源清单/成本台账 765 Token/帧计费；实证坑入文：中文放 HTTP 请求头被 ISO-8859-1 解码乱码致关键词审核静默失效——demo 改 query 参数三处记录；原 §9 总结顺移 §10） |

**批次推进（已完成）**：批次 1 = 00-04（✅）→ 批次 2 = 05-09（✅）→ 批次 3 = 10-13（✅，其中 10-13 因进程中断重发一次）→ 批次 4 = 14-16（✅）→ 收官统一三检全绿 + 08 篇既有口径顺带实证修复 2 处。
**遗留候选（非本批次范围，按需再立项）**：① 项目 02 夹 `02-单Agent工具链.md` 两处「01 篇 §10 局限表」预存死锚（该篇局限表实际在 §5）；② 05 夹场景 demo 的工程号 test40-56 未在用户仓库 src/ 落盘（demo 只写进文档由用户手写，属体系惯例非缺口）。

# ✅ 教程企业级应用场景批量补充·06 夹批次（2026-11-11 用户指令「开始 06 文件夹文档的整改，不要受到 src/test/java 中代码的影响」+ 多轮裁定「只改文档 / 源码分析锚定 / 场景越多越好 + 知识点只能多不能少 / 可补知识点」；当日收官 ✅——17 篇全绿，三检 0 发现：结构 17 文件 0 / mermaid 0 阻断 / 引用同步无死锚；场景总量 115 个重点场景（每篇 5-8 个）+ 14-15 行业速查表，确定性输出全部 /tmp 实跑取证；批次中断一次（15 篇首代理 watchdog 卡死零落盘 → 重发完成无损））

> **demo 形态（JUnit 实践课夹照 04 夹口径 + 两处 06 夹特化）**：17 篇共用 test20 统一实验工程（文档内既有），场景 demo = 各篇**文档内** TestNN 类追加 `@Test` 方法——方法号接续**文档内**该篇既有最大方法号，**不看盘上 `src/test/java` 用户实码**（用户明令）；每个场景给一个完整 `@Test` 方法代码块（可整段追加到类内，新 import 在块前文字列出），零新占 test 号段。
> **范围裁定（用户多轮追加，全批次生效）**：① **只改文档**——交付物 = 文档编辑，不动 `src/test/`、不动环境；② **场景经源码分析锚定**——demo 用到的 API 全过铁律 0（本地 spring-data-redis/lettuce jar javap 实证）；③ **场景越多越好**——每篇重点场景 **5-8 个**（技术点多的篇 7-8 个）+ 速查表 **12-15 行业**；④ **知识点只能多不能少**——纯增量：既有判据/锚点/表格/自测逐项保留，禁止借整改删旧内容；⑤ **可补知识点**——场景展开需要本篇正文未覆盖的支撑知识点时直接补入（仍走铁律 0 javap 实证 + 首次出现给一行规格），不回避绕开。
> **预期输出口径**：Redis 命令返回值协议级确定 → 控制台预期输出写**原文**（Java 包装类型 println 形态：`true`/值/`null`/Long 计数）；毫秒数/并发时序不确定处给样本值 + 标注「以实测为准」。代理可 jshell 抽验（Redis localhost:6379 密码 root 已就绪；classpath 生成 `mvn -q dependency:build-classpath -Dmdep.outputFile=/tmp/cp06.txt`），不强制全量实跑。
> **插入点口径**：统一插在该篇「回归验证」节之前作为**新编号节**（正文讲完 → 企业级场景 → 回归验证 → 自测 → 深水区选读）；被顺移的编号节全量同步引用——插入前先 grep 全库外部引用面，**被外部引用的节不得重编号**（则插到该被引用节之后）。15/16 篇尾部有「附：旧→新知识点落点核对表」——附表永远在最后不动。

## 篇级清单（教程 06-RedisReactive技术，17 篇）

| 篇 | 场景方向（5-8 个，锚定本篇 API） | 状态 |
|---|---|---|
| 00-总览与环境搭建 | 探活巡检/key 前缀扫描台账/TTL 元数据/多环境隔离/结构选型巡检/容量摸底/冷数据归档/降级开关 | ✅ §7（15 行业 + 8 场景 test03-10 归 Test00 类：探活 PING 往返/SCAN 前缀台账/getExpire TTL 盘点/多环境隔离/TYPE 漂移巡检/DBSIZE 摸底/冷数据补 TTL/哨兵降级开关；/tmp 单文件 Java 实跑取证全量；**铁律 0 两条实证新发现入文**——reactor-core 3.8.6 Flux 已无 block() 只剩 blockFirst/blockLast（Mono.block 仍在）、getExpire 4.1.0 从 Long 秒改返回 Mono&lt;Duration&gt;（-1→ZERO、-2→空）；原 §7/§8 顺移 §8/§9 零引用同步） |
| 01-SpringBoot整合底座 | 连接健康端点/配置审计读回/多实例路由/超时配置核查/启动预热/韧性重连 | ✅ §12 尾部新节（§11.2 被外部引用〔00 篇〕→ 场景节插 §12、原 §12→§13 零引用破坏；15 行业 + 7 场景 Test02 类 test01-07——本篇文档内原无测试类，Test01 已被 02 篇占用取未占用 Test02 并篇内 blockquote 说明：健康巡检拿版本细节/配置双口径审计/db 0·1 多实例路由/超时 PT2S 读回/双 ping 预热消惰性/错端口 RedisConnectionFailureException 实证/工厂单例共享复用；javap 实证 4.1.0 真签名——info(String)→Mono&lt;Properties&gt;、setPassword 只收 RedisPassword 无 String 重载、builder 无 connectTimeout；实跑取证全量） |
| 02-五种数据类型操作 | 购物车 hash/排行榜 zset/去重闸门 set/限流计数 incr/轻量队列 list/详情缓存 string+TTL | ✅ §8（15 行业 + 8 场景 test11-18 五结构全覆盖：购物车 entries·remove/积分日榜/IM 去重 SADD 原子判/网关防刷分钟窗/转码队列 rightPop(K,Duration)/课程缓存 GETEX 续期/会话档案滑动 TTL/点赞防负 INCR·DECR；jshell 对真实 Redis 全量抽验 + 新 API javap 实证沉淀隐藏约束——rightPop Duration 经 TimeoutUtils 断言毫秒级抛 IAE 须 0 或 ≥1 秒；§8/§9 顺移 9/10 零引用需改） |
| 03-Bitmap与HyperLogLog与GEO | 签到 bitmap/活跃 UV hll/附近门店 geo/里程碑 bitcount/hll 合并漏斗/配送范围 geo 半径 | ✅ §12 尾部新节（16 篇外部引用锚 §11 → 被引用节不重编号，场景节插 §12 零顺移；15 行业 + 7 场景 test08-14：签到首签判/UV 大盘合并/门店 limit(2) 圈选/里程碑字节区间/周报 size 现场合并/配送 fromMember 圆心首示范/UV 双口径报表 vs 结算；7 场景 jshell 实跑取证；**顺带实证修复既有编译错误**——Metric.KILOMETERS 编译不过，常量宿主是枚举 Metrics 非接口 Metric，修 §4.2/§10.3 共 3 处 + 失败排查教学点） |
| 04-Stream事件流与消费者组 | 订单事件生产/消费者组消费/pending 认领重投/积压监控/MAXLEN 裁剪/多组广播/幂等消费 | ✅ §12（14 行业 + 8 场景 test09-16：订单留底 XADD 回执编链/骑手分派组内分摊/多组独立游标/积压巡检 XLEN+XPENDING/死单 XCLAIM 两步走/遥测 TrimOptions.maxLen 裁剪/防重复发券 SADD 判重台账（追加裁定的支撑知识点）/毒消息死信转移三段；redis-cli+jshell 双路活体抽验纠出 Consumer 真实包路径 connection.stream.Consumer；PendingMessagesSummary minMessageId=String/getTotalDeliveryCount=long 按 javap 实写；§12/13 顺移 13/14 零外部引用需改，附表殿后未动） |
| 05-PubSub与键空间管理 | 配置广播/原子限流 Lua/EVALSHA 缓存/传令兵失效通知/PubSub vs Stream 分工 | ✅ §10（15 行业 + 7 场景 test04-10：集群广播双订阅/会话踢出广播/传令兵失效通知+读时回源/Lua 原子限流 INCR+PEXPIRE/EVALSHA 降级链/不可靠边界取证送达 0 vs 1/TTL 巡检 SCAN+getExpire 三态；jshell 全量实跑——SHA1 逐字节核对、降级链 FLUSH→exists false→EVAL→EVALSHA 全链取证；追加裁定新知识点 5 条全量铁律 0 实证（getSha1/scriptingCommands/scriptFlush/scriptExists/execute）+ sources 实证 DefaultReactiveScriptExecutor 降级链行号 + 实测反模式 scan 流内嵌套 block() 死锁；§10/11 顺移 11/12 零外部引用需改；顺带修本篇裸围栏缺 bash 标签 1 处） |
| 06-分布式锁与并发安全 | 互斥执行/超时安全释放/看门狗续期/可重入/锁粒度设计/防误释放 | ✅ §8（15 行业 + 8 场景 test04-11：定时任务互斥（锁 key 按任务名）/缓存互斥重建单飞（读旧值兜底+先写缓存再放锁）/锁超时易主旧 owner 被 Lua 拦（300ms+500ms 压缩复现坑二）/看门狗续期+失锁探测（事故注入 delete）/可重入锁（两把 key 双 Lua：锁 key 存 owner+计数 key 存深度）/粗细粒度对照/库存判+扣 Lua 原子（哨兵 -1 避歧义）/抢购一人一闸放行闸；支撑 API 补入 `delete(K...)→Mono<Long>`（varargs 删除个数）与 `execute(script, keys)` 两参重载（javap 实证）；实测沉淀：裸 subscribe() 错误落 onErrorDropped ERROR 噪音栈→demo 改显式错误出口 subscribe 第二参；预期输出全量 /tmp jshell + 本地 Redis 实跑取证（含 Lua 脚本协议级行为验证），原 §8-9 顺移 9-10） |
| 07-缓存模式与三防 | 旁路缓存读路径/空值缓存防穿透/互斥重建防击穿/TTL 抖动防雪崩/逻辑过期/一致性双删 | ✅ §10（14 行业 + 8 场景 test05-12：详情 Cache-Aside 回源计数/恶意探测 sentinel 防穿透/爆款 50 并发互斥重建恰 1 true/批量预热 TTL 抖动/热点逻辑过期（新知识点：value 打包内容|时间戳+应用层判断+异步重建，零新 Redis API）/一致性三幕（错误顺序复活旧值→先更后删→延迟双删）/本地+Redis 两级读瀑布/赛季榜快照；/tmp 单文件 Java 实跑两轮逐字取证 + 协议级实证；遵守协调方实证基线（零 Flux.block、getExpire 用 Mono&lt;Duration&gt; 修正形态）；§10/11 顺移 11/12 零外部引用需改，回归表/自测各纯增一行一问） |
| 08-线程模型与韧性 | 命令超时分档/慢命令降级/连接池耗尽预案/阻塞命令规避/熔断探活/共享独占线程账 | ✅ §15（15 行业 + 7 场景 test03-09 归 Test08 类：超时"配了不响"两幕对照（空列表 BLPOP 0 悬置 + TimeoutOptions.enabled(500ms) 传输层开关，QueryTimeoutException/RedisCommandTimeoutException 双层异常实证）/死端口重试退避时序（doOnError 上游计数，3 次尝试 426ms 样本）/慢命令读预算降级快照（delayElement+timeout(Duration,fallback) 双路径确定输出）/SCAN 替代 KEYS（match+count 命中 5 键）/池耗尽三段（占位 PING→占用期快速失败 cause 链 NoSuchElementException: Pool exhausted 28ms→closeLater 释放即恢复；setShareNativeConnection(false) 响应式池借还源码实证）/坏端口降级+恢复探活 PING/共享 vs 独占线程账（ioThreadPoolSize=2 增量口径 +1/+1/+1/+2 确定条数）；7 场景 jshell 全量实跑取证 + 抽验键 demo.redis:scn:verify:* 已清；插入点 = §14 之后（外部引用锚 16 篇引 §12/§13/§14 不重编号），原 §15/§16 顺移 §16/§17（零外部引用）；顺带实证修复 §12.1 池声明编译错误（GenericObjectPoolConfig<?> 与 poolConfig 形参泛型不符 → 全泛型实参 + 教学注释） |
| 09-限流器三算法 | 固定窗口/滑动窗口 Lua/令牌桶 Lua/多维度组合限流/黑名单/降级放行 | ✅ §13（14 行业 + 8 场景 test04-11：固定窗口共享配额/滑动窗口用户维度/秒杀令牌桶扛脉冲/用户×接口双 key 联动取严/黑名单 Set 前置闸+SREM 解封/超限降级 List 缓冲队列/一致性三角两拓扑对照/突发容忍形状涓流 vs 阶跃恢复；jshell 全量实跑取证；**顺带实证修复既有编译错误 2 处**——§5 test03 Range.Bound/count 泛型推理冲突补 (double) 强转（照 03 篇先例）；插入点按外部引用面裁决 §12.1 被 08/16 篇引用 → 场景节插 §13、原 §13 互锚→§14，§9-12 全部未动） |
| 10-键空间通知与过期事件 | 会话超时终结/超时关单/过期事件驱动任务/不可靠通知对账兜底 | ✅ §9（15 行业 + 7 场景 test03-09：多会话错峰超时终结/订单超时关单影子载荷/授权码全生命周期审计/锁租约驱动资源释放/不可靠通知台账 sweep 兜底/断线丢单重连+补空窗三段/TTL 治理审计按频道分流 expire·persist；jshell 端到端实跑逐字取证；**实测新知 2 条入文**——SET 带 TTL 附带发 expire 事件（流水 set→expire→expired）、CONFIG SET "AKEx" 被规范化为 AKE；**顺带实证修复 4 处**——L187 裸围栏补 bash 标签（全夹最后 2 处结构发现清零）、既有 import 编译错误 ReactiveSubscription 实在 connection 包、§6 sweep() 链两层实证缺陷（then 吞空值截断致 closed key 被补收）改 map→flatMap→filter 三态实测全过；4 个新 API javap 规格；回归验证 §9→§10 零引用需改） |
| 11-对象映射与响应式仓储 | 实体 CRUD/二级索引查询/分页/破抽象退回 template/实体演化 | ✅ §12 尾部新节（§10/§11 均被外部引用〔00/16/12 篇〕→ 场景节插 §12、原 §12 互锚→§13 零引用破坏；14 行业 + 7 场景 test05-11：设备档案 CRUD @Version/订单二级索引两段式/设备台账分页/幂等判重 exists/破抽象 HINCRBY 未读数/实体演化兼容读 HDEL 模拟存量/TTL 实体验证码；jshell 实跑抽验——getExpire 实测亚秒 Duration 样本修正、setPassword("root") 编译不过实证仅 RedisPassword.of 重载；5 个新 API javap 速览表；零 Flux.block 口径遵守） |
| 12-响应式批量与管道 | 批量写 pipeline/批量读/背压 window/大批量导入/批量删除 | ✅ §12 尾部新节（§11 被 16 篇引用 → 场景节插 §12、原 §12 互锚→§13 零引用破坏；15 行业 + 7 场景 test03-09：万级档案 multiSet 分批导入/首页聚合 multiGet 空位翻译/异构编链读写一波/IoT 遥测 window 分窗入库/批量清扫 delete 计数暴露幽灵 id/切版配置读旧写新删旧混合管线/Hash 字段级 putAll 编链；jshell 实跑取证全量；铁律 0 实证 4.1.0 无 delete(Collection) 重载集合须 toArray（与 06 篇互证）；零 Flux.block 口径遵守） |
| 13-大key与慢查询诊断 | 大 key 扫描/内存台账/慢查询定位/INFO 拉取巡检/淘汰策略核查 | ✅ §9（15 行业 + 7 场景 test03-09：大 value 体检 SCAN+STRLEN+UNLINK/集合类大 key 双维度确诊/慢命令画像 commandstats/内存压力 INFO 四字段判读/热 key 应用侧 LongAdder 排榜（零新 Redis API）/淘汰策略 getConfig 逐参数判读/云值守三轮夜巡告警；逐方法 /tmp 单文件 Java 实跑取证；**实跑揪出并修正预存编译错误**——getConfig(String) 4.1.0 实为 Mono&lt;Properties&gt; 非 Mono&lt;String&gt;（javap+sources 双证），§5 签名/test02/Test13 import 三处 ★ 修正；**实测新发现 2 条入文**——getConfig pattern 是单 pattern（空格分隔整串回空）、SLOWLOG 无响应式 API 封装（留 redis-cli 出口）；回归验证 §9→§10 零引用需改；登记：本篇自测既有编号重复「4.」两处为预存瑕疵按纯增量律未动） |
| 14-综合实战：迷你状态后端 | 任务状态机/心跳续期+超时回收/多结构组合回归/幂等投递/压力开关 | ✅ §6（14 行业 + 6 场景 test03-08：任务状态机 hash 快照+Stream 流水账同链写非法流转也留底/节点心跳续期 1.5s 压缩复现/用户画像三结构组合回归/回调幂等闸 setIfAbsent 3 回调只入账 1 次/营销压力开关哨兵 key 秒级翻转/工单审计轨迹 XRANGE 回放对账；javap+jshell 活体双实证——**新实证沉淀 hash put 返回 Boolean 是「字段是否新建」非失败**（覆盖旧值返 false 已进代码注释防误读）；原 §6-9 顺移 §7-10 含子节，篇内引用同步 9 处，外部引用全部在插入点之前零破坏；mermaid 审计 0 阻断） |
| 15-深化专题（选读） | 连接定制共享/脚本版本管理/信号量租约/池参数调优 | ✅ §7 尾部新节（14 篇硬引用 §6 选读判据 → 场景节插 §7 零顺移；14 行业 + 7 场景三主题全覆盖：秒杀专用池化连接隔离（Test15Conn 新建类）/热点 50 路并发共享连接最优解/风控脚本灰度发布与回退/重启后脚本巡检自愈（Test15Script）/转码并发租约（Test15）/租约续期看门狗+崩溃回收/上游调用双闸信号量+Lua 配额；全量 /tmp 单文件 Java 非交互实跑取证；**实证新沉淀 ZADD XX 协议事实**——裸 XX 更新返回 0、XX+CH 才返回 1，影响行数信号须两旗标合用；**顺带实证修复编译缺陷 3 处**——§1.3 poolConfig 泛型 GenericObjectPoolConfig&lt;StatefulConnection&lt;?,?&gt;&gt;（前任代理实证基线）+ §2.5 scriptLoad 仅 ByteBuffer 形参 byte[] 编译不过；首代理调研阶段 watchdog 卡死零落盘、重发完成） |
| 16-上生产最小集 | 生产自检清单 demo/监控指标出口/持久化核查/容量预估/多实例拓扑 | ✅ §7（15 行业 + 6 场景 test01-06 归 Test16 类（文档内原无编号方法从 01 起算）：上线自检脚本化 PASS/FAIL 取证/监控水位受控流量增量口径/容量内存账 used_memory 差值反推单 key 开销/db 伪隔离实证+keyspace 台账/值守三件套/故障演练三取证（错端口 150ms 快速失败→onErrorResume→DEGRADED）；jshell 活体取证全量；**实测新发现 2 条入文**——evicted_keys/rejected_connections 本机实例落 stats 段（既有表按经典布局未动+新场景按实测段位读）、主节点无 master_link_status（null≠断链按 role 分支）；顺带修正跨篇锚点错误 3 处（SLOWLOG 读法 13 篇 §5→§3）；原 §7-10 顺移 §8-11，附表殿后未动，回归表/自测各纯增一行一问） |

**批次推进（已完成）**：批次 1 = 00-05（✅）→ 批次 2 = 06-11（✅，06/08 两篇代理自行登记夹卡行）→ 批次 3 = 12-16（✅，15 篇首代理 watchdog 卡死零落盘重发一次）→ 收官统一三检全绿 + 批量提交（用户中途自提交 5dfe8e6「修改 模型变量名称」已带上 00/02/03/04 篇 + yaml 环境变量改名，非批次丢失）。
**本批实证沉淀总账（夹级）**：① 4.1.0 API 边界五条——getExpire→Mono&lt;Duration&gt;、setPassword 仅 RedisPassword 重载、delete 无 Collection 重载（集合须 toArray）、getConfig(String)→Mono&lt;Properties&gt;（单 pattern 陷阱）、scriptLoad 仅 ByteBuffer 形参；② reactor-core 3.8.6 Flux 已无 block()（只剩 blockFirst/blockLast，Mono.block 仍在）；③ 编译缺陷顺带修复 7 处（03 篇 Metric.KILOMETERS×3、09 篇 Range 泛型×2、10 篇 import 包路径+sweep() 链两层缺陷、13 篇 getConfig 签名×3 处、15 篇 poolConfig 泛型+scriptLoad、08 篇 §12.1 泛型）；④ 实测新知——SET 带 TTL 附带发 expire 事件、CONFIG SET "AKEx" 被规范化 AKE、ZADD XX+CH 协议事实、SET 不带过期不发 expire、hash put 返回「字段是否新建」、evicted_keys 落 stats 段、SLOWLOG 无响应式 API 封装、裸 subscribe() 错误落 onErrorDropped、scan 流内嵌套 block() 死锁、rightPop Duration 毫秒级抛 IAE。

# ✅ 教程企业级应用场景批量补充·07 夹批次（2026-11-12 用户指令「开始整改07子文件夹」；当日跨日收官 ✅ 2026-11-13——10 篇全绿，四检 0 发现：结构 10 文件 0 / mermaid 48 块 0 阻断 0 提示 / 夹内节号引用全过 / 全库外部引用 20 处锚全过；场景总量 72 个重点场景（00-09 = 6/7/7/7/7/7/6/8/8/8，每篇 5-8 上限取满为主）+ 每篇 13-15 行业速查表，全部 demo /tmp Boot 真工程实跑取证）

> **demo 形态（教材型夹照 03 夹口径 + Kafka 五处特化）**：逐篇独立 testNN 小工程（包根 `test.testNN` / 启动类 `ApplicationTestNN` + `setAdditionalProfiles` / 路由前缀 `/testNN/**` / profile 与 `application-testNN.yaml` 逐字自洽），工程号 **test57-66** 逐篇分配（03 夹 test31-39、05 夹 test40-56 之后顺延，号段已核空闲）；yaml 全文给出、带 `autoconfigure.exclude` 清单（demo 本身用 Kafka 时 spring-kafka 自动装配不排除），端口 8081 单机同时只跑一个工程。
> **Kafka 特化口径（夹级统一，比 03 夹多出的部分）**：
> ① **验证三出口**：curl 打 REST 端点触发生产/查询 / 控制台消费输出（`@KafkaListener` println / ApplicationRunner）/ `docker exec kafka kafka-console-consumer|kafka-topics|kafka-configs|kafka-log-dirs ...` 命令行出口——broker 已就绪：**localhost:9092（Docker 容器名 `kafka`，confluentinc/cp-kafka:7.7.1，KRaft 单节点，advertised `PLAINTEXT_HOST://localhost:9092`，无 SASL）**；宿主机实跑通路已验证（kafka-clients 4.2.1 ↔ cp-kafka 7.7.1 生产消费全通，/tmp/kafka-probe 配方）。
> ② **预期输出两档**：结构性确定字段（JSON 结构/字段名/异常类型名/命令退出码/AckMode 行为语义）写**原文**；offset/partition 分配、时间戳、并发时序、broker 动态值 → **样本值 + 标注「以实测为准」**——禁止编造未实跑的输出原文。
> ③ **环境不具备的场景降级**：Connect 集群/Debezium/SASL-ACL broker/KRaft 多节点/分层存储等本环境没有的组件——demo 走「kafka 命令行管理出口（kafka-topics/kafka-configs/kafka-log-dirs 真实可跑）+ 预期输出形态」或显式标注「需组件部署，概念演示」；Kafka Streams 用 4.2 客户端库连本地 broker 实测（跑不通则降级标注）。
> ④ **版本基线（jar 已入库全带 sources，铁律 0 javap）**：kafka-clients **4.2.1**（Boot 4.1.0 管理）/ spring-kafka **4.1.0** / spring-boot-kafka **4.1.0**（Boot 自动装配与 `spring.kafka.*` 配置键真值）/ reactor-kafka **1.3.23**（groupId `io.projectreactor.kafka`）。
> ⑤ **实证旗标纪律延续**：07 夹既有篇已带 javap 规格表与实证警示（01/09 篇样板）——场景补充用到的 API 全部铁律 0 实证后才写入；发现既有内容与本批实证矛盾时**当场修正并登记**（如 09 篇 L9「Spring Boot BOM 已管理 reactor-kafka 版本」与 Boot 4.1.0 pom 事实不符——BOM 未管理，需显式指定版本，顺手修正）。
> **范围裁定（延续 06 夹用户五连裁定，全批次生效）**：① 只改文档；② 场景经源码分析锚定；③ 场景越多越好——每篇重点场景 **5-8 个** + 速查表 **12-15 行业**；④ 知识点只能多不能少（纯增量）；⑤ 可补支撑知识点（铁律 0 + 首现一行规格）。
> **插入点**：默认插该篇「适用场景与不适用场景」节之前作新编号节；**被外部引用的节不得重编号**（已知外部 §锚：02 篇 §6〔前沿 10〕、05 篇 §2 与 §7〔11 夹 15 篇〕、08 篇 §6〔11 夹 19 篇 ×4〕、09 篇 §2〔11 夹 09 篇〕）——插入前先 grep 全库引用面裁决落点，夹内互引 145 处收官统一跑节号校验兜底。

## 篇级清单（教程 07-Kafka事件骨干，10 篇）

| 篇 | 工程号 | 场景方向草案（锚定本篇 API，代理按篇裁剪） | 状态 |
|---|---|---|---|
| 00-Kafka全景与核心概念 | test57 | 主题规划台账/事件分类落 topic/分区数与 key 设计定序/broker 探活自检/事件命名规范/容量初估 | ✅ 新 §6 企业级应用场景（速查表 14 行业 + 6 重点场景 × 自包含 demo，工程 test57 Boot+webflux+spring-boot-kafka，/tmp 实跑全通：curl 6 端点 + docker exec kafka-topics/configs/get-offsets/log-dirs/metadata-quorum 五出口实测取证）；插入 §6 前原 §6-9 顺移 §7-10，全库引用面核查=仅 01 篇 §7→§8 一处外部锚修正；实证沉淀：AdminClient/OffsetSpec/ListOffsetsResultInfo/NewTopic/KafkaProducer 全 API javap 4.2.1 + 单节点 KRaft 集群 RF 上限=1/内部主题 listTopics 默认不含需 listInternal(true)/compact 主题头尾差≠消息数/主题级配置 synonyms 覆盖链 kafka-configs 实证 |
| 01-生产者机制与调优 | test58 | 可靠发送回调闭环/幂等生产防重/同 key 同分区保序实测/发送超时与重试/批量压缩吞吐/大消息治理/发送阻塞诊断 | ✅ 新 §7 企业级应用场景（速查表 15 行业 + 7 重点场景 × 自包含 demo，工程 test58 Boot+webflux+spring-kafka+spring-boot-kafka 单工程七 controller，/tmp 实跑全通：curl 9 端点 + docker exec kafka-topics/console-consumer/log-dirs 三出口实测取证——可靠发送双通道兜底表/同 key 保序/幂等三约束/超时预算/压缩对照客户端指标+log-dirs 双出口/大消息两防线/回调静默三通道）；原 §7-10 顺移 §8-11，外部引用面核查=全库对本篇 § 锚全在 §2-§6 区零受累，仅篇内 2 处 §8 反模式→§9 顺手改；**实证修正当场入文 4 条**——① 头部版本基线 4.1.x→4.2.1（Boot BOM kafka.version=4.2.1 pom 实证）+ 依赖块补 spring-boot-kafka（Boot 4 模块化：只引 spring-kafka 不激活 KafkaAutoConfiguration，启动报 No qualifying bean KafkaTemplate，/tmp 实测）；② §6.2 铁律 1 补刀：send() 自身元数据等待阻塞调用线程≈max.block.ms + KafkaTemplate doSend "Maybe an immediate failure" 同步抛 KafkaException（sources jar L869 实证）；③ §6.3 裸 Callback 吞异常由"未实证"转已实证（ProducerBatch ERROR 原文+堆栈）+ "全字段 -1"精化：offset=-1/hasOffset=false/显式分区 partition() 保留 99（实测）；④ 幂等静默关闭经 ProducerConfig 构造实测（acks=1 或 retries=0 → effective enable.idempotence=false）+ 三条 ConfigException 消息原文；新知入场景：RecordTooLargeException 4.2.1 全走 Future 毫秒级失败不同步抛（max.request.size/buffer.memory 两防线实测 4ms 返回）/KRaft 单节点 RF=1 不触发 minISR 拒写（console producer acks=all 协议级复测放行，环境注记入场景四）/lz4=kafka-clients 4.2.1 runtime 依赖 at.yawk.lz4:lz4-java:1.10.1 自动带入；结构自检 0/mermaid 审计 0（5 块全过） |
| 02-消费者与消费组 | test59 | 消费组扩容再平衡/位移提交语义对照/重复消费幂等闸/lag 积压监控/长任务 pause-resume 保组/位移回放/静态成员 | ✅ 新 §7 企业级应用场景（速查表 14 行业 + 7 重点场景 × 自包含 demo，工程 test59 Boot+web+spring-kafka+spring-boot-kafka，/tmp 实跑全通：curl 10 端点 + docker exec kafka-consumer-groups describe/reset-offsets 两出口实测取证——扩容瓜分 describe 对账/三模式提交语义崩溃重放/幂等闸 businessExecuted=2/lag 双出口对账 30=20+10 分区倾斜可读/pause 心跳 4 拍保组一条不丢/offsetsForTimes+seek 回放/reset-offsets dry-run+execute 同形）；§6 未动（外部锚 [前沿 10] 安全），原 §7-11 顺移 §8-12，外部锚修正仅 §10→§11 两文件 3 处（00 篇 ×2 含 k07-00 新增表内 1 处、04 篇 ×1），夹内其余篇对 02 篇引用全在 §1-§6 区无需动；实证沉淀：Boot 4.1 自动装配拆模块——KafkaTemplate 自动配置住 spring-boot-kafka，只带 spring-kafka 启动即报 required a bean KafkaTemplate（demo pom 三依赖写明）/offsetsForTimes 是复数形非 offsetForTimes/静态成员 session.timeout=6000 过 broker 下限实测窗口内回归 w1 零再平衡/超窗 2 次/CLI reset 对 active 组拒绝文案实捕且打 Error 仍退出码 0（脚本判成败看输出不能看 $?）/既有版本基准行 kafka-clients 4.1.x 顺手修正 4.2.1（AppInfoParser 实证） |
| 03-投递语义与事务 | test60 | 至少一次重试闭环/事务原子多消息/consume-transform-produce/Outbox 落库+发事件/业务幂等表/死信分流 | ✅ 新 §7 企业级应用场景（速查表 14 行业 + 7 重点场景 × 自包含 demo，工程 test60 Boot+web+spring-kafka+spring-boot-kafka 单工程七 controller + 三支撑件〔DemoTopics/KafkaSupport/TopicInitializer 显式建 8 主题〕，/tmp 实跑全通：curl 12 端点 + docker exec console-consumer〔read_committed/read_uncommitted 对照/print.headers 死信头〕/kafka-topics describe 三出口实测取证——至少一次闭环 dispatch 二连=回放幂等闸跳过、事务 commit/abort 可见性差集当场对照、EOS 投影重复触发零重复产出、僵尸围栏、minisr 版本边界、毒丸 seek 三次转死信+案发头四件套、Outbox 同事务落库+轮询外发二连）；新 §7 前插原 §7-9 顺移 §8-10，外部引用面核查=全库仅 01 篇 1 处 + 08 篇 1 处 §8→§9 修正（其余外部锚全在 §1-§6 区零受累），篇内 §3.4 末段"§8 反模式 3"→§9 同步；**实证沉淀当场入文 6 条**——① min.insync.replicas 3.7+ 封顶语义：Partition.effectiveMinIsr=min(配置值,副本数)（3.8 源码实证+3.1/3.2/3.5 对照为裸比较会拒写，GitHub 出处入文）——单节点 RF=1 配 minisr=2 acks=all 写入成功"配置静默失效"，§2 矩阵第 4 行防护只在 RF≥2 兑现（场景五双分支接住两种 broker 语义）；② fencing 时序实捕：beginTransaction 是本地状态转换（僵尸开事务不报错），ProducerFencedException 类名原文在第一次 broker 裁决的 send 上兑现；③ spring-kafka 4.1.0 jar 已入库——§3.4"无 jar 可实证"注记实证重写：配 transaction-id-prefix 裸 send 抛 IllegalStateException 消息原文全录 + executeInTransaction 回调实测正常提交 + spring.kafka.template.allow-non-transactional 默认 false metadata 实证；④ Boot 4 自动装配拆模块：spring-boot-kafka 单列依赖（只带 spring-kafka 不激活 KafkaAutoConfiguration，No bean KafkaTemplate /tmp 实捕，00/01/02 篇同口径）；⑤ NewTopic.configs() 未设置返回 null 非空 Map（NPE 实捕入注释）；⑥ seek 后首轮 poll 为空"复位轮"（/tmp SeekProbe 实捕 count=0→count=1 两拍）入 DlqController 注释；双自检 0/0（结构 0、mermaid 5 块全过） |
| 04-日志存储与高可用复制 | test61 | 留存策略验证/compact 快照语义/ISR 观测/min.insync 副本/日志段 dump 观察/留存容量账 | ✅ 新 §6 企业级应用场景（速查表 13 行业 + 7 重点场景 × 自包含 demo，工程 test61 Boot+webflux+spring-boot-kafka 单工程六 controller + TopicRecreate 共用工具〔删旧建新轮询=异步删除实证〕，javap 规格表 18 行 API 全实证；/tmp 实跑全通：curl 6 端点 + docker exec kafka-configs/log-dirs/get-offsets/console-consumer/dump-log/ls 四出口实测取证——留存 alter→describe 读回→6.5 分钟检查周期后读空+earliest 0→3 前移+size=0、compact 同 key 5 版本 lag=600000 护压前视图稳定→alter lag=0→45 秒后剩 4 条最新值、300+3×100 条 dump-log 批头部 partitionLeaderEpoch+稀疏索引 3 条目（索引项在"越过 4KB 的新批次开头"追加——单批 300 条只落 1 条）、describeLogDirs 真实容量 totalBytes/usableBytes 上报+分区 size 台账、listOffsets earliest/LEO=5+replicas=isr=1）；**实证修正 3 处既有内容**：① §1/§1.1/§3.1 `.snapshot` 角色纠正——leader epoch 序列文件是分区级 `leader-epoch-checkpoint`（场景三 cat 实测 0/1/0 0），`.snapshot` 是 producer id 状态快照，§1 实证注记同步（旧"本机无 jar 未实测"改实测含索引项密度）；② §2 脏率口径精化——min.cleanable.dirty.ratio 的"脏"=自上次清理点起的未清理区域占全日志比例（重建主题=100%，0.5 挡不住 Cleaner，实测 10 秒内压掉首段）——真闸门是 min.compaction.lag.ms，demo 把竞态隐患转成该键教学现场；③ §8 误区 2 反方向补全——minISR 配超 RF 不拒写：broker 字节码实证 effectiveMinIsr=min(配置值,远端副本数+1)（javap -c kafka_2.13-7.7.1-ccs.jar，前置检查+异常消息常量逐字抓取）+ under-min-isr 列表按原始配置判的双视角，与 03 篇场景五源码出处互证（3.7 起封顶/3.6 前裸比较，版本边界入文）；重排=原 §6-8 顺移 §7-9，外部引用面**有锚非无锚**（任务书口径存疑已按实况处理）：05 篇 §7→§8 ×2、00 篇 §6→§7 与 §7.1→§8.1、前沿 10 §6→§7 共 5 处全量同步；遗留登记：00 篇对 04 篇的 3 处预存错锚（L49/L51 压实内容指 §3 应为 §2、L115 KRaft 指 §5 应为 §4）系 00 篇自身缺陷非本次重排所致、00 篇正被并行代理大改未动，留给夹级收官节号校验统一兜底；双自检 0/0（结构 0 发现、mermaid 7 块 0 阻断） |
| 05-性能调优与容量规划 | test62 | 吞吐基准模板/端到端延迟测量/linger+batch 对照/压缩算法对照/留存容量估算/lag 告警线 | ✅ 新 §10 企业级应用场景（速查表 14 行业 + 7 重点场景 × 自包含 demo，工程 test62 Boot+webflux+spring-boot-kafka 单工程七 controller + Topics〔删旧建新轮询〕/Payloads〔JSON+160 伪随机 hex 防压缩比失真〕两工具类，javap 规格随首现逐个给一行；/tmp 实跑全通：curl 7 端点 + docker exec kafka-topics/consumer-groups/log-dirs 三出口实测取证——吞吐 91,324 条/s、延迟 P50=19/P99=22ms、批量对照 192→769 条/请求、压缩 none vs lz4 0.18/18% 落盘、分区账 ceil(250÷100)×2=6 与 describeTopics/kafka-topics describe 双出口对账、lag 合计 2000 与 consumer-groups LAG 列逐分区相等、留存账理论 5,120,000B vs 实读 5,199,374B 差额 79,374B=段头/索引）；插入点 = §10 前，原 §10-11 顺移 §11-12，外部引用面核查 = 全库对本篇 § 锚全在 §2-§9.1 区零受累（§2/§7 未动）；**实证沉淀当场入文 4 条**——① 客户端指标出口：producer.metrics() 按名字读 records-per-request-avg/batch-size-avg/record-queue-time-avg/compression-rate-avg 四名（sources 实证 + 官方 producer_monitoring 同名）；② **预热纪律实测踩坑**：新主题 describeTopics 确认 ≠ 数据面 leader 就绪，首波 produce 撞 NotLeaderOrFollower 重试排队把 record-queue-time-avg 顶到 75230.8ms 整轮失真——对策预热 200 条在计时窗外 + 预热/测量分 producer 实例（指标按实例累计），§1 铁律的镜像「测量对象本身要先干净」；③ 反直觉读数：linger=0 的 A 组缓冲等待 13.4ms 反而高于 linger=20 的 B 组 5.2ms（批量小→请求多→in-flight 排队长）——「linger 越小延迟越低」漏算层入文 + 一问自查；④ lz4 端到端 141ms 反而快于 none 347ms（压缩省的 IO > CPU 代价，「压缩必然更慢」是错觉）；量级克制（最大单轮 2 万条×1KB 秒级，测完 9 主题全删净、端口释放）；结构自检 0 发现/mermaid 审计 0 阻断（既有 1 块非阻断） |
| 06-KafkaStreams流处理 | test63 | KStream 聚合拓扑/窗口聚合/KTable join/状态存储观测/流处理 EOS | ✅ 新 §8 企业级应用场景（速查表 14 行业 + 7 重点场景 × 自包含 demo，工程 test63 Boot+web+spring-kafka+spring-boot-kafka+kafka-streams 单工程 6 拓扑实例〔各独立 application.id〕+ 4 支撑件〔DemoTopics/TopicInitializer/StreamsEngine/StreamsStarter——@Order(0) 先建主题 @Order(1) 后启拓扑防启动竞态〕，/tmp 实跑全通：curl 13 端点 + docker exec console-consumer〔LongDeserializer/print.key/read_committed〕三出口 + 重启两轮实测取证——计数变更流逐条可见、suppress 窗口"等 16 秒不关、再打一条事件才关"〔流时间事件驱动现场教学〕、KTable 画像 join+upsert 内连接丢弃 uid99、IQ 点查/全表/metadata 三出口、split 三路分流、双拓扑 describe 原文、EOS read_committed/read_uncommitted 对照）；**Streams 4.2.1 ↔ cp-kafka 7.7.1 broker 兼容性先探针后全跑：跑通**（classic 协议下 CREATED→REBALANCING→RUNNING 全链路，demo 全实跑无降级）；插入 §8 前原 §8-10 顺移 §9-11，外部引用面核查=03 篇 §7×2 + 07 篇 §1 全在 §1-§7 区零受累、篇内 §9 坑一/二/三 4 处改 §10 同步；**实证沉淀当场入文 8 条**——① 头部版本基线 4.1.x→4.2.1（Boot BOM kafka.version=4.2.1）+ 依赖块补 spring-boot-kafka；② §4 实证表整表重写（jar 已入库含 sources）+ **新知：`TimeWindows.ofSize(size)` 工厂 4.2.1 不存在**（只有 ofSizeAndGrace/ofSizeWithNoGrace）→ §5 经典案例旧写法当场修正为 ofSizeAndGrace(grace 1min)；③ §5"概念代码"注记转已实证（六方法 javap + 实跑）；④ §7 实证注记重写：PROCESSING_GUARANTEE/EXACTLY_ONCE_V2 常量 + commit.interval.ms EOS 默认 100ms 实证自源码常量 EOS_DEFAULT_COMMIT_INTERVAL_MS=100L（非 EOS 30000L）；⑤ 坑二补 4.2.1 内部主题命名实测——显式命名存储= `<应用ID>-<存储名>-repartition/changelog`（无 KSTREAM 序号）、未命名仍自动名（实测 KSTREAM-AGGREGATE-STATE-STORE-0000000001/KTABLE-SUPPRESS-STATE-STORE-0000000004）；⑥ **split() 返回 Map 键 = split 的 Named 前缀+branch 名**（源码 BranchedKStreamImpl L97 `splitterName + name`、默认前缀 KSTREAM-BRANCH- 自动名）——不给 Named 时 `branches.get("critical")` NPE 实捕入场景五；⑦ **聚合存储一律 timestamped 形态**——IQ 须 timestampedKeyValueStore() 读 ValueAndTimestamp 取 .value()（keyValueStore 拿到包裹对象）；⑧ **metadataForAllStreamsClients 不配 `application.server` 返回空列表**实捕（StreamsEngine 自报端点后返回 6 实例）；顺带实证 statestore.cache.max.bytes=0 逐条可见 vs 默认缓存同 key 折叠（probe 实捕 ALPHA=1 被折叠只出 ALPHA=2）；双自检 0/0（结构 0 发现、mermaid 6 块 0 阻断） |
| 07-Connect与数据生态 | test64 | 命令行模拟 source/sink 管道/消息契约 header 版本演进/转换 Java 等价演示/Schema 治理概念（组件缺失按特化③降级） | ✅ 新 §6 企业级应用场景（速查表 14 行业 + 6 重点场景 × 自包含 demo，工程 test64 Boot+web+spring-kafka+spring-boot-kafka 单工程六 controller + 三支撑件〔DemoTopics/KafkaSupport/TopicInitializer——CDC 与 PIPELINE 带 cleanup.policy=compact 创建〕，全部按特化②降级口径「Java 层等价语义演示」——Connect 集群/Debezium/SR/MM2 未部署、组件框架概念处标概念演示；/tmp 实跑全通：curl 22 端点 + docker exec console-consumer〔print.key/print.headers〕/kafka-topics describe 四出口实测取证——场景一 CDC source 等价〔Debezium 包络 {op,before,after,source} 五连实捕 + d 与 tombstone 两记录两角色精确口径 + describe Configs 列可见 compact〕/场景二 sink 等价〔failNth=2 拒写位移不推进 → 重读重复重写 audit-1 → 提交到 3 → 增量空轮三段〕/场景三 SMT 变换链〔mask-email+drop-internal，主题里无敏感原文〕/场景四 header 版本分发〔v1 补默认 tags 统一视图、print.headers 行首可见、与真 SR「无集中校验/无兼容拦截」差异显式标注〕/场景五 MM2 等价〔转发 3 条带防环 header + 对端写入 evt-4 防环拦截实捕 + 位移翻译表 + 备集群主题 header 标记〕/场景六 知识库全链〔contentHash 闸 4 upsert 只真实嵌入 3 次 + skip 省成本 + 删除传播，hash 必须算在变换后的精确口径〕）；插入点=原 §6 适用场景前作新 §6，原 §6-8 顺移 §7-9，篇内「§7 误区 4」→§8 一处 + 新节内反模式锚按 §8 写；外部引用面核查=全库对本篇 § 锚全在 §1-§5 区零受累（README 篇级行不动）；**实证沉淀当场入文 4 条**——① connect-api/connect-transforms 4.2.1 已入库（mvn dependency:get），§1 三处「无 jar 未实证」注记实证更新 + 场景层新增 Connect 框架 API javap 规格表 7 行（Connector/SourceTask.poll/SinkTask.put+flush/SourceRecord.sourcePartition/SinkRecord.kafkaOffset/Transformation.apply 真实签名）+ 内置 SMT 真实类名清单（jar tf 实证：字段型带 $Value/$Key 变体、InsertHeader/DropHeaders/RegexRouter/Filter 与三谓词是记录级无变体）；② Boot 4.1 JSON 栈 = Jackson 3.1.4（包名 tools.jackson.databind、JacksonException 是 RuntimeException 非受检——import com.fasterxml 编译不过），两行规格入 6.2；③ 首轮 poll 返回的记录必须进处理循环（丢轮=丢事件且位移照推——首版 sink/契约/复制三处同型 bug 实捕后修复）；④ 残留登记：00 篇 L212「知识库→向量库同步（→ 07-Connect §5）」预存语义错锚（应为 §3 知识库同步管道，§5 是 MM2）非本次重排所致且 §5 未移动，留给夹级收官节号校验兜底（同 04 篇批次先例）；实跑挂 18083（并行批次占线预案，文档口径仍 8081，预期输出与端口无涉）；demo 十文件注释密度全 ≥25%；双自检 0/0（结构 0 发现、mermaid 5 块 0 阻断） |
| 08-运维监控与安全 | test65 | 主题治理命令台账/配置变更 kafka-configs/log-dirs 磁盘台账/ISR与健康观测/安全部分按特化③概念演示 | ✅ 新 §8 企业级应用场景（速查表 14 行业 + 8 重点场景 × demo；工程 test65 Boot+webflux+spring-boot-kafka 三 controller〔主题健康巡检/lag 值守大盘/删除重建演练〕+ 场景三~七全 docker exec 实跑取证），原 §8-9 顺移 §9-10——外部引用面核查 = 全库仅引 §1-§6（全不动），§8/§9 零外部引用；实证沉淀：ACL 无 Authorizer 出口真实形态 SecurityDisabledException + 退出码 1、quota user/clients 双维度 set/describe/delete 三步闭环全真实 + 键名拼错被点名拒绝（实测推翻"静默存入"预设）、broker 动态配置 minISR synonyms 链 alter→DYNAMIC_BROKER_CONFIG 盖 DEFAULT→delete-config 恢复全程实证（单节点 RF=1 封顶语义互锚 04 篇场景五）、SCRAM 凭证发放不依赖 SASL 已开（先凭证后通道零停机轮换）且台账只回显 iterations 不回显凭证、quorum describe --status/--replication 单节点基线逐字段读法表 + AdminClient describeMetadataQuorum/QuorumInfo javap、alterConsumerGroupOffsets 对从未存在的组直接生效（lag 造态=CLI reset-offsets 同通道）、KafkaFuture 在 common 包非 admin 包（实测编译踩坑）+ TopicPartition 不实现 Comparable（TreeMap CCE 实测）+ 固定 1 分区主题被发分区 1 的 producer 60s TimeoutException 原文（分区数=并行上限的运行时表现）；实跑端口 18084 避让并行批次（文档仍 8081 口径）；双自检 0/0（结构 0 发现、mermaid 3 块 0 阻断） |
| 09-Spring集成与Agent事件驱动落地 | test66 | @KafkaListener 最小闭环/手动 Ack/死信 DLT 实跑/重试退避/事务生产消费/消费组并发 | ✅ 新 §7 企业级应用场景（速查表 14 行业 + 8 重点场景 × 自包含 demo，工程 test66 Boot+web+spring-kafka+spring-boot-kafka+actuator+jackson2 单工程八 controller/八 listener/三容器工厂 + 三支撑件，/tmp 实跑全通：curl 12 端点 + docker exec console-consumer〔read_committed/read_uncommitted 对照、print.headers 死信头〕/kafka-topics 三出口实测取证——RECORD 最小闭环、MANUAL_IMMEDIATE 失败重投三连、阻塞重试耗尽落 -dlt（中划线+kafka_dlt- 案发头四件套实证）、@RetryableTopic 非阻塞流转+@DltHandler 兜底、executeInTransaction abort/commit 双隔离级别对照+容器托管事务投影（坏事件 2 次尝试→DLT 与位移同事务原子提交、审计流零污染、不再重投）、concurrency=2 双线程瓜分（curl 回执分区↔线程名对账）、毒消息 ErrorHandlingDeserializer+JsonDeserializer 零重试直达死信（原始字节落盘）、observation+客户端指标三出口）；插入 §7 前原 §7-9 顺移 §8-10，外部引用面核查=全库对本篇 § 锚全在 §2-§6 区零受累，仅篇内 1 处 §8 反模式→§9 顺手改；**实证修正当场入文 7 处**——① L9「Spring Boot BOM 已管理 reactor-kafka 版本」改「BOM 未管理需显式 1.3.23」（spring-boot-dependencies 4.1.0 pom 全文零命中实证）+ 依赖块补 spring-boot-kafka 与 reactor-kafka 显式版本；② §2 @Backoff 宿主修正——spring-kafka 4.x 自带 org.springframework.kafka.annotation.BackOff（spring-retry 已移出 spring-kafka 4.x 依赖、4.1.0 pom 零命中，DEFAULT_DELAY=1000、仅设 delay 即 FixedBackOff）；③ §3 规格表补 Boot 自动织入行（ConcurrentKafkaListenerContainerFactoryConfigurer.configureContainer 末行 map.from(this.transactionManager).to(container::setKafkaAwareTransactionManager)——配 transaction-id-prefix 即整库容器逐条事务化，sources 实证）；④ §4 末「本地无 jar 未实证」注记升格——reactor-kafka 1.3.23 已入库，KafkaReceiver/ReceiverOptions/ReceiverRecord/ReceiverOffset javap 全过；⑤ JsonDeserializer 依赖 Jackson 2 且标记 optional——需显式声明 jackson-databind 2.21.4（NoClassDefFoundError TypeReference 实测）；⑥ Boot 自动模板 @ConditionalOnMissingBean(KafkaTemplate) 被 Bean 顶掉致全工程注入断粮实测（required a bean KafkaTemplate 启动失败原文）——死信模板必须工厂方法内构造；⑦ retry 主题命名实捕：SUFFIX_WITH_DELAY_VALUE 单延迟档主题名不带数字（test66-retry-retry）、multiplier 多档一档一名（-retry-200/-retry-400）；双自检 0/0（结构 0 发现、mermaid 4 块 0 阻断） |

**批次推进（已完成）**：批次 1 = 00-04（✅ 5 篇并行）→ 批次 2 = 05-09（✅ 5 篇并行，端口避让预案 18081-18085 实际只零星触发）→ 收官四检全绿（结构 0 / mermaid 48 块 0 阻断 / 夹内节号引用全过〔短编号+长形态〕/ 全库外部引用 20 处锚全过）+ 主会话补修 00 篇 4 处预存错锚（04 篇 §3→§2 ×2、§5→§4；07 篇 §5→§3——均系 00 篇旧文错锚，批次 1 代理并行期间无法互改而登记移交）+ 批量提交。
**本批实证沉淀总账（夹级）**：① **Boot 4 自动装配拆模块**——spring-boot-kafka 必须单列依赖，只引 spring-kafka 不激活 KafkaAutoConfiguration（KafkaTemplate bean 缺失启动失败，00-09 全夹实测互证）；② Boot 4.1 JSON 栈 = **Jackson 3**（tools.jackson.databind 包名、JacksonException 非受检，import Jackson 2 编译不过——07 篇实捕；JsonDeserializer 需显式 jackson-databind 2.21.4〔optional 依赖〕）；③ **min.insync.replicas 3.7+ 封顶语义** effectiveMinIsr=min(配置值,副本数)（03/04 篇双实证互证，3.6 前裸比较会拒写）——单节点 RF=1 配 minisr=2 acks=all 静默失效成功写入；④ **@BackOff 宿主已迁回 spring-kafka 4.x 自带**（spring-retry 已移出依赖树）；⑤ **TimeWindows.ofSize() 4.2.1 已删**（仅 ofSizeAndGrace/ofSizeWithNoGrace，06 篇顺手修 §5 既有编译错误）；⑥ offsetsForTimes 复数形/reset-offsets 对 active 组拒绝且退出码 0/CLI 报错看输出行不看 $?；⑦ fencing 异常在第一次 broker 裁决的 send 兑现、beginTransaction 只是本地状态；⑧ 预热纪律：describeTopics 确认 ≠ 数据面 leader 就绪，首波 produce 撞 NotLeaderOrFollower 拖垮指标（05 篇）；⑨ retry 主题命名实测单延迟档 `-retry-retry` 无数字、multiplier 变体 `-retry-200`；⑩ 裸 Callback 吞异常已实证（ProducerBatch ERROR）+ 失败 metadata offset=-1/hasOffset=false/显式分区保留；⑪ Streams split() Map 键 = Named 前缀+branch 名（缺 Named NPE 实捕）；⑫ kafka-acls 无 Authorizer 时 SecurityDisabledException 真实形态 + 退出码 1 + SCRAM 凭证发放真实跑通（08 篇）。
**实跑环境账**：broker localhost:9092（容器 `kafka`，cp-kafka:7.7.1）；classpath 单文件配方 = kafka-clients-4.2.1.jar + slf4j-api-1.7.36.jar（/tmp/kafka-probe 验证通过）；Boot 工程 demo 在 /tmp 建临时 Maven 工程（parent 4.1.0 + spring-boot-starter + spring-boot-kafka）；lz4（at.yawk.lz4:lz4-java 1.10.1 runtime 自动带入，01 篇实证）；reactor-kafka 1.3.23 / spring-kafka 4.1.0 / spring-boot-kafka 4.1.0 / kafka-streams 4.2.1 / connect-api 4.2.1 已全部入库带 sources；snappy/zstd/re2j 未拉（默认压缩 none 不触发，用到再补）。

# ✅ Spring AI 2.0 全量纠偏批次（2026-11-08 用户指令：「调研 springai 2.0.X 的文档及其提供的样例、结合本地源码，纠正全部的涉及到所有的 springai2.0 的所有的使用样例的文档，所有涉及到的全部重构——符合官方提供的样例的使用，并且符合企业级架构的版本，完成所有相关文档之前不要停止」；全批次当日收官 ✅）

> **目标**：全库 526 篇涉及 Spring AI API 的文档做 API 纠偏 + 官方形态对齐。**裁决优先级**：本地 2.0.0 jar javap/sources（铁律 0）> 官方 2.0.x 分支文档（124 页已抓 /tmp/spring-ai-official-docs）> 官方样例仓库 main 分支（2.1-SNAPSHOT，/tmp/spring-ai-examples——只参考形态，API 以 2.0.0 为准）。**版本边界**：Tool Call Limits（40/tool/150 总量）、spring.ai.tools.resolution.fallback.enabled、@McpTool 异常语义对齐 @Tool 均为 **2.0.1+**，本地锁 2.0.0 不得写成可用。
> **ground truth（阶段一 ✅）**：① `scripts/api-baseline-spring-ai-2.0.0.md` 全量重建（§0.1 三十项禁用表 + §0.2 七项禁误改排除表 + 全模块签名 + 配置键总表 + JDBC 官方模块当日拉 jar 实证追加）② 官方 2.0.x 文档源 124 页（/tmp/spring-ai-official-docs）③ 形态手册 `scripts/official-patterns-spring-ai-2.0.md`（官方文档+样例提炼，distiller 代理产出中）。
> **关键官方形态结论（已实证）**：2.0.0 破坏性变更总账 = ChatModel 内部工具循环删除（ToolCallingManager/ToolCallingAdvisor 接管）+ PromptChatMemoryAdvisor 删除 + conversationId 必传（调用时 ChatMemory.CONVERSATION_ID）+ FunctionCallback 体系删除 + Options 不可变（mutate()）+ ChatClient.options() 收 Builder + 配置键扁平化 + MCP SDK 2.0（inputSchema() Map、validateToolInputs 默认开、注解包 org.springframework.ai.mcp.annotation.*）+ 观测 span execute_tool。**Memory×ToolLoop 语义**：memory advisor 默认 order +200 在 ToolCallingAdvisor(+300) 外层；Inside the Loop 需 order>+300 且禁内部会话历史（自动注册时框架探测 MemoryAdvisor 自动禁）；支持工具消息的内置仓储仅 InMemory/Redis/Neo4j（**JDBC 不支持，保存时静默过滤**）。**JdbcChatMemoryRepository 官方模块已实证**（builder 四方法/方言族八库/配置键 spring.ai.chat.memory.repository.jdbc.*）。

## 阶段二：符号级整改（5 批次 47 文件 / 130 命中，清单 /tmp/audit-work/symbol-violations.json）

| 批次 | 范围 | 状态 |
|---|---|---|
| 批次 1（fix-t05） | 教程 05 夹 8 文件（01/02/03/05/07/08/10/00） | ✅ 4 文件 6 处改（ChatClientBuilderCustomizer 收口/getDefaultOptions 弃用标注/ToolCallAdvisor 弃用别名/配置键扁平化×2）+1 处预存结构修复 +22 处合法保留 +3 项清单外实证裁决；自检 0 发现 |
| 批次 2（fix-t11-15） | 教程 11+15 夹 8 文件 | ✅ 3 文件改动（14 篇配置键扁平化 3 处/06 篇 Redis 2.0.1 版本边界/15 篇 dockerignore 围栏标注）+15 处合法保留；自检 0 发现（脚本白名单补 dockerfile/promql） |
| 批次 3（fix-t-base） | 教程 00/01/17/18/20 夹 7 文件 | 🔄 跑中 |
| 批次 4（fix-projects） | 项目篇 16 文件 | ✅ 1 处真违规已修（00/07 defaultToolCallbacks 表述收紧）+25 处合法保留；★系统性发现：MCP SDK 本体三构件 group=io.modelcontextprotocol.sdk 合法（仅 mcp-spring-webflux/webmvc 归 org.springframework.ai），基准 §0.1 #31 已补；自检 9 夹 0 发现 |
| 批次 5（fix-t23-24） | 教程 23 夹基准复核 + 24 夹甄别 9 文件 | 🔄 跑中 |

## 阶段三：形态级审计（手册 Top15 差异模式全库扫描——已收敛 ✅）

> 形态手册落地后按其 Top15 差异逐模式全库 grep 扫描：① 流式 entity（stream 无 entity）0 违规；② `ToolCallingAdvisor.DEFAULT_ORDER` 4 处引用均合法（javap 实证常量存在）；③ `spring.ai.mcp.server.protocol` 键合法（2.0.0 metadata 实证默认 streamable）；④ MCP provider 显式 `.defaultTools(provider)` 挂载形态正确；⑤ QAA `FILTER_EXPRESSION` advisor 参数形态正确；⑥ 3 处 `defaultToolCallbacks` 规格表均为合法弃用标注；⑦ **真违规已修 4 处**：11 夹 08 篇 `UsageAccumulator`（2.0.0 无此类 → 官方 `UsageCalculator.getCumulativeUsage` + AtomicReference 累计）、22 夹 02 篇 `data(byte[])` ×2（2.0.0 仅 Object/Resource/URI 三重载，标 2.0.1+ 边界）、01 夹 02 篇 + 22 夹 00 篇补 `ChatMemory.CONVERSATION_ID` 调用传参教学（缺省抛 IllegalArgumentException）；⑧ `BaseAdvisor.HIGHEST_PRECEDENCE` 常量 2.0.0 不存在（手册实证）——全库 0 引用，无需整改。自检：11 夹/22 夹/01 夹 0 发现。

## 阶段四：官方新能力补齐（✅ 两个补强代理收官，净增 700+ 行，零新建文件）

| 批次 | 范围 | 状态 |
|---|---|---|
| 补强 A（enhance-t05） | 05 夹 07 篇（§2.5 Tool Search ⚠2.0.1+ 全键表/§3.6 递归语义+钩子五对+审计子类全码/§6.5 参数增强样例——按官方真实语义改写：模型自愿多填增强参数→应用捕获→剥掉后传原工具，非 tenantId 注入方向）+ 05 篇（§2.7.6 Inside the Loop + §4.5 JDBC 官方对照含运行期新坑 jdbcTemplate 必须带 DataSource）+ 23/00 锚点 | ✅ +435 行，javap/编译/运行期三重实证，双自检 0 发现 |
| 补强 B（enhance-hitl-23） | 11 夹 09 篇（§4.4 HITL 第三落点+三落点对照表+时序图）+ 23/03（mutate/§1.3 多 ChatClient ChatClientBuilderConfigurer 正解/§3.3 Usage 累计语义/§7.1 JSON 门面 JsonHelper）+ 23/04（§1.3 Usage 缓存计量六方法表+供应商支持面/Media 版本边界） | ✅ +295 行，示例对本地 2.0.0 jar 编译通过，双自检 0 发现 |

## 阶段五：终验与同步（✅ 收官；同日追加 MCP 重点补轮 ✅ f00fc58）

> 终验：全库 §0.1 全 pattern + 手册 Top15 模式复扫 = 91 处命中**全部为合法教学句**（弃用标注/禁用警示/历史演进/错误现场教学），零真违规残留；21 个涉及夹（教程 11 + 项目 10，419 文件）结构自检全 0 发现；补强新图 mermaid parse 全过（抓到并修复 participant ID 撞保留字 1 处）。**CLAUDE.md 同步 3 处**：ChatMemory 条目（JDBC 官方模块已实证口径+CONVERSATION_ID 必传+工具消息红线）/ HITL 三落点+2.0.1+ 版本边界总条 / 官方文档裁决顺序+MCP group 边界。**ground truth 双文档封版**：`scripts/api-baseline-spring-ai-2.0.0.md`（706 行，31 项禁用+7 项禁误改+全模块签名+配置键总表）+ `scripts/official-patterns-spring-ai-2.0.md`（1376 行官方形态手册，官方文档+样例提炼，含官方样例工程形态 12 条）。
> **MCP 重点补轮（用户裁定「MCP 是重点、案例不对」触发，全库 MCP 线重核对）**：① 修实锤——10 篇 §2.2 两处配置注释「连接名也用于工具名命名空间」与 §5.4 实测修正自相矛盾，已按实测口径改「配置标识」；② 补重点缺口——官方客户端注解处理器体系（@McpSampling/@McpElicitation/@McpProgress/@McpLogging/@Mcp*ListChanged 七注解 + annotation-scanner 键 + clients=连接名路由）全库零覆盖，补进 10 篇 §3.7（官方原样样例+七注解表+编程式/声明式二选一判据）；③ 补 23 夹 01 §2.4 McpToolUtils 全方法面基准（toSyncToolSpecification 家族/getMcpExchange 摸会话上下文样例）；④ 全库 38 个 MCP 文档代码块类名对照 jar 零假框架类；⑤ MCP SDK group 经 Maven Central 裁决无误（io.modelcontextprotocol.sdk 线含 2.0.0/2.0.1/2.1.0）；⑥ 官方 mcp-annotations 样例证实 @Tool+MethodToolCallbackProvider 与 @McpTool 双路线并存=文档口径一致。

## 第二轮：案例级全库重新分析 + 整改（2026-11-08 用户裁定「类似 MCP 这样的问题数不胜数，重新分析然后再整改」触发；当日两段收官——分析段 12 代理走读 + 整改段 7 代理修复 + 主会话终验 ✅）

> **方法升级**：第一轮=符号级 grep 扫描（抓禁用符号），MCP 补轮暴露其盲区——符号都对但**案例形态/自洽性/覆盖面**有问题。本轮按 **12 个主题域并行走读**（chatclient-core/advisors/tools-a/tools-b/memory/structured-output/rag-etl/vectordbs/openai-module/observability/multimodal/mcp-residual/consistency），每代理先提取官方页能力清单再逐块走读全库案例，产出 **199+ 条问题清单**（/tmp/audit-work/round2/*.json，六分类 A/B/C/D/E/F，184 条 certain；主会话亲验 5 个重磅点全部实锤后分 7 个修复代理整改）。
> **收官账目**：**约 216 条 issue 全部处置**（修复代理逐条报告 fixed；中途 5 小时限额打断一次，恢复续跑完成），涉及 **100+ 文件**。九大系统性病灶清零：① `.options(builder()...build())` 传成品编译不过（10+ 文件）② 16 个自定义 Advisor 缺 getName()/getOrder()（@Order 注解不参与链排序）③ 「官方只有内存仓库」过时口径家族（12 文件→JDBC 官方模块实证口径）④ 观测名系统性错误（11/03 篇四名全错→真值表）⑤ `delete(String)` 误标按 ID 删（3 篇）⑥ Redis/Chroma yaml 键整段虚构 ⑦ 「javap 实证」旗号落空（spring-ai-rag 等构件本地不存在→降级标注）⑧ 嵌套 options「绑了不消费」错误论断（源码实锤委托生效）⑨ 05/02 篇「被拦截的一问不进记忆」核心论点反转（before 已写入+after 无条件）。**B 类零覆盖补强**：MapOutputConverter/ListOutputConverter、Method Tool Limitations、@Nullable 通道、mcp-security 社区模块、Client Scope 会话红线、注解统一上下文与 STATELESS 过滤矩阵、expose-mcp-client-tools、官方 ETL 页两个 MetadataEnricher（23/04 附录新节）等。
> **终验全绿**：34 个涉及夹约 440 文件结构自检 0 发现；mermaid audit 教程涉及夹全 0 阻断（项目 03 夹 22 处经 git stash 对照确认为存量非本轮引入）；核心错误模式全库复扫清零（残留命中经甄别全部为配置键前缀/域名白名单/反例警示块等合法语境）。**主会话手修移交件 6 处**：11/21:463 builder 无参形态、12/05 MC-04（mcp-security 三模块补强）+MC-05 联动红线、12/07 VD-14（ParseException 非 checked）、12/08 SO-08（DeepSeek 限定）、前沿/06 L240 链接错位、项目 03/05 §6 表（mcp-security 对照）、15/18:347 base-url /v1。**ground truth 双文档增补**：基准 §3.4 新增二轮实证表 11 条 + TOKEN_USAGE 改 Counter；CLAUDE.md 同步 4 条（Advisor 编译最低要求与 order 语义/Observation 观测名真值/OpenAI 三条新实证/二轮补充实证汇总条 ⑪ 点）。
> **遗留登记（非本轮范围）**：① 前沿 69 处存量「单块多 subgraph」需内容级拆图（g4 已顺手机械修复 109 处缺 curve basis init）；② 未返工老项目夹的存量 mermaid 风格违规（与上述同类）；③ 教程 05 夹 02/06 篇 StructuredOutputValidationAdvisor「两栖」表述关联点由 g1 在 06 篇修正，02 篇已随 AD-01 一并核对。

# ✅ 两框架新项目立项批次（2026-10-31 用户指令：「补充 AgentScopeJava 和 LangChain4j 的项目，个数多来几个，达到两框架非常熟悉的地步，重点是向架构师前进」；全批次收官 ✅——用户追加指令"一行代码一个文档都不能少，完成所有文档"后 32-37 各补齐 02-09 全套，六项目 60 篇全绿）

> **蓝图**：`docs/项目/` 扩容 6 个新项目（32-37），每项目 10 篇（00 地基 / 01-07 七个迭代 v1-v7 / 08 复盘 / 09 ADR），合计 60 篇。**主题设计 = 两框架核心能力的企业级项目化**：32 电商运营多Agent平台（AgentScope·多智能体编排+管控分离）/ 33 研发知识管家（AgentScope·状态持久化+记忆压缩+工作区）/ 34 Agent治理与运行时中台（AgentScope·中间件五阶段+钩子+权限HITL）/ 35 合同智能审阅（LangChain4j·声明式AiService+结构化输出+多模型交叉）/ 36 跨境电商内容中台（LangChain4j·多租户+ChatMemory持久化+RAG管线）/ 37 企业模型网关（LangChain4j·供应商矩阵+路由降级+可观测）。**技术基线（铁律 0）**：AgentScope 线 = `io.agentscope:agentscope-harness:2.0.3` + `agentscope-extensions-model-openai:2.0.3`，模型三要素显式 builder + 自定义配置键（starter 不在本地仓库不可用）；LangChain4j 线 = `langchain4j-bom:1.22.0`（双轨锁版），35/36 用 boot4 starter（1.22.0-beta32，属性键 jar 实证），37 用低层 ChatModel 手动装配（网关形态）。学习态纪律全数沿用（包根 demo.demoXX、8081、单 profile、/demoXX/**、步骤流+curl、 Jackson 3.x）。**提交纪律（2026-10-31 用户指令）：不频繁提交——按项目节点提交，不逐篇 commit。**项目间互不依赖（硬规则 7），既有 32 项目"已饱和"裁定由本批次用户指令解除（CLAUDE.md 同步）。

## 篇级清单（批次一：立项 00 篇 + 最小 Demo 01 篇；批次二：02-09 全套补齐——60 篇全部收官 ✅）

| 项目 | 00 | 01 | 02-07 迭代 | 08 复盘 | 09 ADR |
|---|---|---|---|---|---|
| 32-电商运营多Agent平台 | ✅ | ✅ | ✅ 路由/流水线/记忆/HITL闸门/计量/灰度 六篇 | ✅ 总览三图+端点表 | ✅ 3201-3220 |
| 33-研发知识管家Agent平台 | ✅ | ✅ | ✅ 状态柜台/记忆压缩/知识文件/计划模式/隔离权限/可观测 六篇 | ✅ | ✅ 3301-3313 |
| 34-Agent治理与运行时中台 | ✅ | ✅ | ✅ 中间件链/钩子留痕/权限闸/预算熔断/Gateway/一屏 六篇 | ✅ | ✅ 3401-3422 |
| 35-合同智能审阅平台 | ✅ | ✅ | ✅ 工具链/会话式/流式/交叉验证/RAG/报告评估 六篇 | ✅ | ✅ 3501-3525 |
| 36-跨境电商内容生成中台 | ✅ | ✅ | ✅ 双租户/记忆持久化/知识RAG/出处拒答/配额/AB 六篇 | ✅ | ✅ 3601-3622 |
| 37-企业模型网关与编排平台 | ✅ | ✅ | ✅ 路由/降级熔断/流式透传/工具编排/可观测/灰度 六篇 | ✅ | ✅ 3701-3720 |

**收官终态**：60 篇全部 md-structure 0 发现 + mermaid audit 0 发现 + 本地 parse 通过（终验命令：六项目全量扫 60 篇 0 失败）。**实证基线沉淀**：AgentScope 线 `MiddlewareBase` 五钩子（`AgentInput/ModelCallInput` 等全在 `io.agentscope.core.middleware` 包——实证纠偏修了三处 import）/`PermissionRule` 四参/`ConfirmResult`+`METADATA_CONFIRM_RESULTS`/`CompactionConfig`/`MemoryConfig`/`JsonFileAgentStateStore(Path)`/`enablePlanMode` 系/`MODEL_CALL_END.getUsage()`；LangChain4j 线 `@Tool(name,value)`/`@MemoryId`/`ChatMemoryStore` 三方法/`TokenStream` 强校验/`@AiService(EXPLICIT)` 五属性/`EmbeddingStoreIngestor`（core jar）/`BgeSmallZhV15EmbeddingModel`/`Flow.Publisher<String>` 桥。**批次二各项目 04-09 提交节点**：32（8 篇）→33（8 篇）→34（8 篇）→35（8 篇）→36（8 篇）→37（8 篇+PLAN），共 6 commits。
| 38-客服SaaS托管平台 | ✅ 双自检+parse 全绿（2026-10-31 切换路线新增立项） | ✅ 双自检+parse 全绿 |

**★ 38 项目全量收官（2026-10-31 同日，用户指令"一行代码、一个文档都不能少"）**：切换路线卡立项当日 10 篇全量交付（00 地基 + 01-07 七个迭代 v1-v7 + 08 复盘 + 09 ADR 总账，ADR 3801-3806 连续闭合）。02-07 迭代篇的框架 API 全部 javap 实证后落笔（`Toolkit.registerTool`/`@Tool`/`@ToolParam`/`PermissionContextState`/`PermissionRule`/`RequireUserConfirmEvent.getToolCalls`/`ConfirmResult`/`Msg.METADATA_CONFIRM_RESULTS`/`ModelCallEndEvent.getUsage`/`ChatUsage.getInputTokens/getOutputTokens`/`call(List, RuntimeContext)` 重载），零凭记忆 API；`Toolkit.registerTool` 对象级注册 → 类粒度裁剪（RefundTools 独立类）为实盘踩坑后修正的教学点。三重校验全绿（结构 10 篇 0 发现 / mermaid 审计 0 阻断 / parse 25 块全过）。**续做入口**：32-37 各项目的 02-09 篇（首个 ⬜ 按编号序 = 32 的 02 篇）。

**后续批次登记（本批次卡下续写）**：批次二起逐项目补 02-07 迭代篇与 08/09 合成篇；每项目 02+ 篇写作前先读该项目 00 §7.1 代码引入时间表对账。**续做入口**：本卡篇级清单首个 ⬜。

## ★ 两框架切换路线卡（2026-10-31 用户确认的职业路线；38 项目由本卡立项）

> **由来（用户裁定原话要点）**："学习效果和我未来的发展比任何事情都重要"——跨框架"同题重做"是架构认知校准与选型话语权的关键动作；只深耕单一框架分不清"懂架构"与"懂框架"。**学习序 = 主线深潜 → 同题重做 → 选型期**三阶段。
>
> **切换闸门（不通过不切换）**：Spring AI 主线（项目 05→06→07）**手写代码收官**（文档生成 ≠ 手写完成）+ **闭卷自测五问**通过——拿新场景（多租户客服/配额/灰度/审批类）不查资料白板画出：①服务拆分图 ②租户隔离维度 ③灰度切流方案 ④HITL 审批缝位置 ⑤每个决策的替代方案。五问全过 → 切换；答不上的那条 = 架构层的洞，回对应主题项目补，禁止用换框架逃避。
>
> **切换后学习序（主线 00-31 之后；两框架项目按此顺序做，不是按编号顺序）**：
>
> | 站 | 项目 | 同题对照（Spring AI 线） | 学什么 |
> |---|---|---|---|
> | AgentScope 第一站 | **38-客服SaaS托管平台**（多租户隔离+配额熔断+租户级灰度，v1-v7） | 07-跨国多租户SaaS-Agent平台 的多租户/配额/灰度主题 | 同题重做：同架构在新框架的表达 → 选型判断力 |
> | AgentScope 第二站 | 32-电商运营多Agent平台 | 12-研发效能DevOps平台 的多 Agent 编排主题域 | AgentScope 原生编排原语（学习焦点全在协作模式） |
> | LangChain4j 站 | 36-跨境电商内容生成中台（→ 35-合同智能审阅进阶选做） | 07 的多租户主题 + 05 的对话平台形态 | 供应商中立集成手感 + 声明式 AiService 契约 |
> | 按需返回 | 33（记忆工程）/ 34（治理中台）/ 37（模型网关）+ Spring AI 08-13 | 按主题驱动 | 选做题库 |
>
> **同题对照笔记要求（切换路线的核心产出）**：每站项目完成后，写一份三段式对照笔记——「同一架构决策点：Spring AI 里怎么做的 → 新框架等价做法 → 差异说明了什么权衡」，逐决策点过；沉淀到该站项目 09-ADR 篇的对照节或仓库根学习笔记。目标市场若偏外企/供应商中立，LangChain4j 站与 AgentScope 站对调，结构不变。

# ✅ 项目 06「新规推开」批次（2026-10-31 用户指令；全 14 篇当日收官）

> **背景**：06 于 2026-10-03 收官，其后新规（timeline 禁 / 禁单线图 / 单图单子图 / 曲线声明 / LR 优先 / 图型选择总则 / 长文本呈现律 / 板块合并改名）需推开。**动作清单**：① 全部 flowchart 块补 `%%{init: {"flowchart": {"curve": "basis"}}}%%`（图③ 已有 natural 的保留）；② 多 subgraph 块拆独立图块（7 处：00/07/08/09/10/12/13），每图跟说明文字；③ 两节点 A→B 单线图改文字/表格/时序化；④ 过程性「前后流程」按图型选择总则时序化（结构图保留；全景三图形态不动——图②因果图/图③数据图是规范例外）；⑤ 真散文段结构化（代码注释豁免）；⑥ 13 篇「附录」措辞修正。**红线**：代码块/curl/★标注/预期输出/ADR 卡零改动（技术层零回退，用户点名代码不省略）。每篇：双自检 0 发现 + mermaid parse + 一 commit（前缀 `项目06新规推开：`）。**收官终态（4 commits：a9bc1d9→1066b5c→0356994→03b50c5）**：curve 25 块补齐；时序化 3 图（02 决策矩阵五格 alt / 03 拦截点执行时点 opt / 05 交叉验证双路嵌套 alt，样例申请贯穿）；多 subgraph 9→0（07/08/09/10 拆图、12/13 枚举对照改表格）；单线图 11 处复核全为误报、3 处真过程图已时序化；13 篇措辞 + 09 篇图② 边标签存量语法错顺手修。**过程教训（已沉淀）**：curve 批量插入首版正则吞闭合围栏（25 块损坏），git 恢复 + 修正脚本重插——「批量脚本替换围栏内容必须 diff 审查 + 单文件模式复验」；md-structure 脚本 Setext 判定修正（跳空行回溯→紧邻，22 假发现清零）。**终验：全夹 14 篇 parse 通过、mermaid audit 0 发现、md-structure 0 发现；代码块/curl/★标注零改动（技术层零回退）。**

## 篇级清单

| 篇 | 动作 | 状态 |
|---|---|---|
| 00 | 架构图（3 subgraph）拆 3 独立图块 + curve + 衔接说明 | ✅ 46f0780 起 |
| 01 | curve + 图逐个复核 | ✅ |
| 02 | curve + 02:676 两节点图处置 | ✅ |
| 03 | curve + 03:322 图复核 | ✅ |
| 04 | curve + 04:146/273 图复核 | ✅ |
| 05 | curve + 05:76 两节点图处置 | ✅ |
| 06 | curve + 06:313 两节点图处置 | ✅ |
| 07 | curve + 07:1346（3 subgraph）拆块 | ✅ |
| 08 | curve + 08:13（2 subgraph）拆块 + 08:170 复核 | ✅ |
| 09 | curve + 09:316（3 subgraph）拆块 + 09:155/1615 复核 | ✅ |
| 10 | curve + 10:566（2 subgraph）拆块 + 10:151 复核 | ✅ |
| 11 | curve + 11:367 两节点图处置 | ✅ |
| 12 | curve + 12:53（6 subgraph）拆块 | ✅ |
| 13 | curve + 13:71/101（各 2 subgraph）拆块 + 附录措辞 | ✅ |

# ✅ 教程 25 夹·批次八「图主文辅整改」（2026-10-31 用户补充规则并三次澄清后推开；全 26 篇收官 ✅）

> **整改形态**：每知识点一张自足核心图**或核心表**（样例原文入图节点/表格单元格）+ 读图读表补充（边界细节/官方来源/自查问）；**形态跟随知识点结构走，禁止硬凑 mermaid**——枚举/对照/规格/清单 → 表格；**时序图最优**（决策/交互/生命周期一律时序化，alt 分支表达出口）；**流程图仅用于说明结构**（2026-10-31 用户三次澄清："知识点密度不要少，时序图是最好的方式，流程图用来说明结构"）。**知识点零损失红线：整改前后知识点清单必须对账**（类比/反例/边界/官方原话逐项保留）。教学辅助层保留。走临时文档替换制 + 结构自检 + mermaid 审计 + parse。
> **推开完成口径**：01 样板（5 图全时序 + 5 表，用户验收"可以了"）→ 02-11 全篇重构（时序图+核心表，过程性 flowchart/stateDiagram 全部时序化）→ 12-21 定向转换（flowchart 逐图判定：决策/过程→时序化，枚举重复→删并表，结构/依赖→保留）→ 22 全时序已合规 → 23 保留（1 结构 + 3 时序）→ 24 传导链单线图转表（缓存/TIA 架构图保留）→ 25 演进图删并文字（裁决表承载）→ 00 定位块加全夹形态声明。**全夹终态：时序图为主力图型，流程图仅存结构表达（00 能力地图/阅读地图、10 teams 心智模型、13 三层加载、14 组件关系、15 Skyline、17 三区归纳、18 法律三层、20 账单构成、23 失效模式、24 缓存与 TIA）；枚举清单型篇（08）纯表格合规。**

## 篇级清单

| 篇 | 形态变化 | 状态 |
|---|---|---|
| 01-上下文工程与CLAUDE规则（样板） | 5 时序图 + 5 表；三类比一反例补回 | ✅ 用户验收（b6f9279/7589752/25b1d38/769bd88） |
| 02-权限模型 | 六档表/五层表/判定表/门锁门卫表/收紧清单×2 + auto mode 决策/事故复盘/选路 3 时序图 | ✅ 47644a6 |
| 03-MCP与hooks | hook 生命周期/权限评估/发布流水线 3 时序图 + 三scope/退出码双表/全家桶/选型表 | ✅ |
| 04-任务分解 | 路由四问 alt 时序/闸门链三方时序 | ✅ |
| 05-headless | 会话续做/并行收口/失败复盘 3 时序图 + flag/格式/四要素/多端表 | ✅ |
| 06-剧本 | 三段式生命周期时序；升级链图并回双表 | ✅ |
| 07-长任务 | 三层资产转表；原时序图保留 | ✅ |
| 08-安全红线 | 纯表格合规（防线表加泄出口列/留存面表） | ✅ |
| 09-指尖操作 | 排错树时序化；总分流图并回症状表 | ✅ |
| 10-多Agent | 三档选型时序化；teams 心智模型结构图保留 | ✅ |
| 11-vibe | 五拍/棕地/单元生命周期 3 时序图 | ✅ |
| 12-指令 | 七机制路由时序化 | ✅ |
| 13-Skills | 四形态阶梯时序化；三层加载结构保留 | ✅ |
| 14-evals | hillclimb 循环时序化；组件关系结构保留 | ✅ |
| 15-大库 | 搜索演进时序化；Skyline 结构保留 | ✅ |
| 16-迁移 | 六步流水线/分级评审 2 时序图 | ✅ |
| 17-内部案例 | 六层防线时序化；三区归纳保留 | ✅ |
| 18-行业案例 | 三阶段采纳时序化；法律三层保留 | ✅ |
| 19-Academy | 四模块阶梯时序化；课程依赖保留 | ✅ |
| 20-任务包 | 五分支决策时序化；账单构成保留 | ✅ |
| 21-直播 | 自检四问时序化 | ✅ |
| 22-时序手册 | 全时序已合规，无需改动 | ✅ |
| 23-harness | 1 结构 + 3 时序，已合规 | ✅ |
| 24-源码CI | 传导链转表；缓存/TIA 结构保留 | ✅ |
| 25-多agent演进 | 演进图删并文字；时序图保留 | ✅ |
| 00-总览 | 定位块加全夹形态声明；能力/阅读地图结构保留 | ✅ |
| 规范立法 | CLAUDE.md 图主文辅三条形态判据 + 旧"每篇 2 图"规则废止 | ✅ |

# ✅ 教程 25 夹·批次七「学习序重排」（2026-10-31 用户指令："学习顺序很重要，重新调整这个文件夹中相应知识点的学习顺序"；26 篇内部重排，总数不变，全 ✅）
（2026-10-31 用户指令："学习顺序很重要，重新调整这个文件夹中相应知识点的学习顺序"；26 篇内部重排，总数不变，全 ✅）

> **顺序诊断结论**：全夹唯一的学习序倒置 = 分解篇——批次六按"新建只挂尾部"权宜挂在 25 位，但它教学上是**方法论章早期知识**（定位块自述"比会用工具更前置"；路由出口全指向 05-10 任务运行层，本质是任务层的总调度台）。其余分组顺序（01-03 配置四层 / 05-08 运行态 / 09 并行 / 10 收官 / 11-18 官方体系章 / 19-21 实操三连 / 22-24 前沿章）经 2026-10-18 全夹审计确认为合理编排，本次不动。
> **重排方案**：分解篇 25 → **04**（配置 01-03 之后、剧本之前——认识工具→配好工具→想清楚怎么切任务→逐类任务照轨道走→装配收官）；原 04-24 共 21 篇顺移 +1（04headless→05、…、24多agent→25）。排除位：01 位太靠前（分解篇引用 plan mode/任务书/hooks 全为未学概念，预告密度过高）；10 位之后太晚（违背"分解更重要"诉求）。
> **同步范围**：22 篇改名（git mv）+ 各篇 H1 编号 + 全量交叉引用（夹内 26 篇互引的篇名全串与短编号"NN 篇/NN §/（NN）"）+ 7 处区间引用手工语义修正（18/19/20/14 篇的"11-17 篇"类）+ 逐篇尾导航"下一步"语义修正（03 篇的下一步改为分解篇等链式变化）+ 00 篇四处结构图/表重写（定位块列表/§3 能力地图/§6 阅读地图/§6.5 知识地图表）+ 分解篇定位块改"预告型引用"教学声明 + docs/README.md（目录树分层描述+篇目表 26 行）+ 26 夹 15 篇跨夹引用 + CLAUDE.md 加重排记录（批次历史保留原编号）。
> **续做协议**：提交前缀 `教程25实操：`。

## 篇级清单

| 项 | 内容 | 状态 |
|---|---|---|
| 改名与全量引用同步 | git mv 22 篇 + H1 + 引用正则映射（单遍回调防连锁） | ✅ 2026-10-31（28 文件替换 + 04/05 补零修复） |
| 手工语义修正 | 区间引用 8 处 + 尾导航链（03 改指 04 分解/05 补链/08 旧"全夹终"改衔接）+ 19 篇"完整地图"段 + 00 篇四图表 + 分解篇定位声明改预告型 + 11 篇定位块/收官段 + 21/22/25 篇旧收官文案 | ✅ 2026-10-31 |
| README/CLAUDE/PLAN 同步 + 终检 | 目录树分层描述 / 篇目表 22 行重写（编号列对齐+vibe URL 链接修复）/ 重排记录 / 结构+mermaid+parse+死链全绿 | ✅ 2026-10-31（check-md-structure 与 check-mermaid-audit 脚本按 CLAUDE.md 规格重建） |

# ✅ 教程 25 夹扩容·批次六「任务分解与人机分步协作」（2026-10-31 用户追加："最难的就是人怎么分解这个任务，让agent协助的时候，第一步先做什么，第二步再做什么"；25 篇 → 26 篇，全 ✅）


> **既有覆盖分析结论（先分析后补充）**：25 夹对"任务分解"的覆盖呈**执行轨道密集、分解前置稀疏**——任务类型已定后的轨道充分（10 篇五拍循环/05 篇五剧本/19 篇六任务包/21 篇六场景时序图/10 §9 长程分解/10 §10.4+10.6 两张人机分工表），但**轨道之前**的四点稀疏：①混沌任务的第一反应（路由）；②分解方法一般原理（按什么切——只有长程任务版）；③排序原理（顺序由什么决定——散落各场景无总纲）；④分解结果承载形态（规模→载体无对应）。
> **调研收获**：知识库五篇官方材料从未萃取且直接命中缺口——scaling-agentic-coding（TDD 切步+顺序 prompt）/ best-practices-for-prompt-engineering（prompt chaining）/ the-ai-native-sdlc-playbook（intent→spec→plan→diff→PR→incident 六 stage artifact 闸门链）/ how-coderabbit-orchestration（计划先行四问+登录页隐含假设教训）/ common-workflow-patterns（sequential/parallel/evaluator-optimizer 三模式+"先当单 agent 试试"裁剪律）。
> **落位**：新建 25-任务分解与人机分步协作（追加尾部，延续"新建只挂尾部"）；与 10 篇分工显式声明（10 管"任务内怎么走"，25 管"任务怎么切出来、步骤怎么排、每步谁做"）；既有篇不重排。
> **续做协议**：同前批次；提交前缀 `教程25实操：`。

## 篇级清单

| 篇 | 形态 | 源 | 状态 |
|---|---|---|---|
| 25-任务分解与人机分步协作 | 新建 | scaling-agentic-coding（2025-10-15）+ prompt-engineering chaining 节 + ai-native-sdlc-playbook（Plan/Design/Build 三 stage 精读）+ coderabbit-orchestration（2026-05-27）+ common-workflow-patterns（2026-03-05）+ introduction-to-agentic-coding（人控点）；含与 09 §6.8 的层位裁决（workflow 层 vs multi-agent 层）与 22 篇 sprint contract 的粒度回指 | ✅ 2026-10-31（3 图全过 parse；含排序三律总纲与 25 夹既有轨道路由表） |
| 收官同步 | 收尾 | 00 篇地图扩至 26 篇 / README / CLAUDE.md 概述 / PLAN 打勾 / 全夹终检 | ✅ 2026-10-31 |

# ✅ 教程 25 夹扩容·批次五「前沿方法论」（2026-10-31 用户追加："这个agent使用还没有什么前沿的方法论，你也可以给我调研继续补充"；22 篇 → 25 篇，全 ✅）

> **调研范围**：知识库 2026 年新发文九篇全读/精读（dynamic workflows 2026-06-02 / harness-design-long-running-apps 2026-03-24 / redesigning-source-control 2026-10-13 / straining-ci 2026-09-14 / fold-subagents 2026-10-22 / multi-agent-systems 2026-01-23 / spending-your-effort 2026-09-25 / human-agent-teams 2026-06-24 / asana 2026-09-29）+ trends-report + advanced-patterns webinar；既有篇已覆盖者不重萃取（02 auto-mode-in-production / 12 verification-loops / 16 straining-ci 教训视角 均已萃取充分）。
> **落位**：新建 22-24 三篇前沿章（追加尾部，延续"新建只挂尾部"）；轻量补节三处（webinar 口径：01 篇 CLAUDE.md 删留判据 / 03 篇 MCP 三不该用 / 09 篇 subagent vs team 之分）。既有篇不重排。
> **续做协议**：同前批次；提交前缀 `教程25实操：`。

## 篇级清单

| 篇 | 形态 | 源 | 状态 |
|---|---|---|---|
| 22-动态工作流与自写harness | 新建 | a-harness-for-every-task（2026-06-02）+ harness-design-long-running-apps（2026-03-24）+ spending-your-effort（2026-09-25） | ✅ 2026-10-31（5c6bdb3；4 图全过 parse，含 effort 缓存键口径裁决） |
| 23-agent时代的源码控制与CI | 新建 | redesigning-source-control（2026-10-13）+ straining-ci（2026-09-14，与 16 篇教训视角分工：16 管教训、本篇管"你的仓库怎么落地"） | ✅ 2026-10-31（0b03c1a；4 图全过 parse） |
| 24-多agent口径演进与人agent团队 | 新建 | fold-subagents（2026-10-22）+ multi-agent-systems（2026-01-23）+ human-agent-teams（2026-06-24）+ asana（2026-09-29）+ trends-report（2026-01-21）；含与 09 篇 §6.8 的口径裁决 | ✅ 2026-10-31（b22f951；2 图全过 parse） |
| 轻量补节×3 | 补节 | webinar claude-code-advanced-patterns：01 篇 CLAUDE.md ≤200 行删留判据 / 03 篇 MCP 三不该用场景 / 09 篇 subagent 与 team agent 本质区别 | ✅ 2026-10-31（三处均带来源标注与锚点） |
| 收官同步 | 收尾 | 00 篇地图扩至 25 篇 / README / CLAUDE.md 概述 / PLAN 打勾 / 全夹终检 | ✅ 2026-10-31 |

# ✅ 教程 25 夹扩容·批次四「实操时序手册」（2026-10-31 用户点名时序图形式并当日收官；21 篇 → 22 篇，全 ✅）

> **需求原话**："重点是实操，给我多多补充实操的经验、用例和方法论，我要最实用的这种材料，还有可以使用 mermaid 的时序图进行说明。"
> **落位**：新建 21-高频场景实操时序手册（追加尾部）；**每场景一张完整交互时序图为篇的主体**（参与者 = 你 / Claude Code 主会话 / 子代理 / hook / 终端，消息带具体 prompt 摘要），配操作序列（可照抄）+ 经验翻车点 + 变体。与 19 篇的分工：19 = 任务级 prompt 与工作流（文字），21 = 同场景的交互时序视图（图），互为正反面。
> **续做协议**：同前批次；提交前缀 `教程25实操：`。

## 篇级清单

| 篇 | 形态 | 源 | 状态 |
|---|---|---|---|
| 21-高频场景实操时序手册 | 新建 | 场景 = 本仓真实工作流 + 前三批次已萃取的官方方法（06 断点续做/09 子代理/12 验证回路/19 会话管理/20 演示复盘的时序化） | ✅ 2026-10-31（361f406；六场景六张时序图全过 parse） |
| 收官同步 | 收尾 | 00 篇地图 / README / CLAUDE.md / PLAN / 终检 | ✅ 2026-10-31 |

# ✅ 教程 25 夹扩容·第二批次「实操案例与实操方法论」（2026-10-31 用户追加并当日收官；19 篇 → 21 篇，全 ✅）

> **任务**：第一批次（11-18 篇）偏方法论与规格，本批次按用户反馈补**案例与实操密度**——萃取知识库中两块未开发的实操富矿：①`claude_com/article/` 下的**任务级实操文**（fix-software-bugs / optimize-code-performance / build-responsive-web-layouts / integrate-apis-seamlessly / maximizing-the-value-of-sessions / using-claude-code-session-management，每篇 15-24KB 官方教程）；②`claude_com/webinar/` 的**完整演示逐字稿**（claude-code-in-an-hour 180KB / claude-code-advanced-patterns 180KB，各含两段 Transcript 的现场演示记录）+ Advanced Patterns PDF（07_source_files_nonvideo/resources.anthropic.com/）。
> **落位**：新篇追加 19-20（延续"新建只挂尾部"）；既有篇不重排。
> **续做协议**：同第一批次卡；提交前缀 `教程25实操：`。

## 篇级清单

| 篇 | 形态 | 源文 | 状态 |
|---|---|---|---|
| 19-高频开发任务实操集 | 新建 | article/{fix-software-bugs-faster, optimize-code-performance-quickly, build-responsive-web-layouts, integrate-apis-seamlessly, maximizing-the-value-of-your-claude-code-sessions, using-claude-code-session-management-and-1m-context} | ✅ 2026-10-31（f7f345b；每任务包 = 官方样例+扩展样例+知识点展开+常见错误四件套） |
| 20-官方直播实操演示集 | 新建 | webinar/{claude-code-in-an-hour-a-developers-intro, claude-code-advanced-patterns}（180KB 逐字稿×2）+ Claude_Code_Advanced_Patterns PDF | ✅ 2026-10-31（80c4646；进阶场逐字稿深读，入门场框架概览） |
| 收官同步 | 收尾 | 00 篇地图扩至 20 篇 / README / CLAUDE.md 概述 / PLAN 打勾 / 全夹终检 | ✅ 2026-10-31 |

**批次二确立的续章教程展开度标准**（后续 25 夹写作沿用）：每个知识点四件套——官方基础样例（忠实原文标来源）→ 扩展样例（本教程分析设计，标「扩展」）→ 知识点展开（完整规格/工作原理/为什么成立）→ 常见错误。

## 批次三「11-18 篇展开度回补」（2026-10-31 当日完成核心；用户反馈"要分析补充而非只提炼"的落地）

| 篇 | 补什么 | 状态 |
|---|---|---|
| 12-Skills | §5.5 扩展走查：本仓真实 curl-gen skill 对照全篇规格（frontmatter 四要素/六心得命中表/两条改进/三条判断句） | ✅ 86a281c |
| 13-evals | §5.5 扩展设计：给 curl-gen 建评估的五问推演（评什么/题哪来/grader 三层降级链/基线自检/评估给谁用） | ✅ 86a281c |
| 11-指令七机制 | §4.5 扩展走查：本仓七机制实盘审计（盘点→在用审计→空缺过路由表→做/挂账/合理留白三分类） | ✅ 83437a3 |
| 15-迁移 | §5.5 扩展裁剪：javax→jakarta 千行级六步裁剪表（编排重量可缩/三根骨架不能省） | ✅ b5e9d7a |
| 14-大型代码库 | §4.5 扩展裁剪：六招在文档仓的适用判定（3 变体/1 真缺口/2 诚实不适用；"菜单不是清单"） | ✅ b5e9d7a |
| 16/17 案例集 | 豁免——案例集天然富样例；其模式节已含可迁移判断 | 豁免 |
| 18-课程路径 | 豁免——映射表型篇章，无展开需求 | 豁免 |

批次三确立的连续教学线：**curl-gen skill 三次出场**（12 篇走查规格落地 → 13 篇建评估设计 → 未来改动时有评估护航），**真实仓库两轮审计**（11 篇七机制 / 14 篇六招）——扩展样例全部锚定本仓真实文件与实盘数据，不是虚构示例。

## 教程 05 夹「样例先行律」全夹整改（2026-11-07 用户指令；长程任务，分批推进）

**立法背景**（条文真源 = WRITING-STYLE S30 + CLAUDE.md「★样例先行律」，三个提交 43a740e/e2131e7/2ac8404）：① 样例先行（样例/现象在前、知识点从样例引出、demo 主线层层加深、首屏纯讲解段即违规）；② demo 代码零省略（逐行可编译、无省略号占位、业务类注释给最小形态）；③ 首个 demo=空项目起步包（pom 全文/启动类全文/application.yml 全文/目录树）；④ 大段文字结构化（单块 >260 字承载并列要点即须改表格/列表）。**整改总则**：技术层零回退（代码/curl/★/实证/规格表/图逐字保留）；SOP=通读诊断→临时文件改写→整体替换→三套校验（mermaid parse/audit/结构自检）0 发现→报告；单篇一个后台代理，主会话逐篇验收后提交。

| 批次 | 篇目 | 状态 |
|---|---|---|
| 样板 | 10-MCP协议（1665 行重写版：demo 主线四段+空项目起步包 §2.1） | ✅ 09a6e0c/2ac8404 |
| 批次 1 | 09（✅ 867224e）/ 14（✅ ee3a6c9）/ 03（✅ 339fe2b）/ 06（✅ c27fc5a）/ 01（✅ e6ac58b） | ✅ 全部验收落库（01 篇核对项通过：03 代理引用修正存活并合并） |
| 批次 1 待裁遗留 | ① 14 篇：`spring-ai-pgvector-store` jar 已不在本地仓库，规格表实证链需重新拉包复核；② 03 篇 5 处技术疑点（§4.1 单参 before/after 示意、§5.1 similaritySearch 返回类型等）；③ 06 篇 §10 总结表「两种真实重载」与规格表 6 重载自相矛盾；④ 09 篇 L315「§3 两轮 Span 树」悬空引用；⑤ 01 篇 Demo1 模型回答行待有 key 后补实测 | ⬜ 待用户裁定 |
| 批次 2 | 13-Embeddings与向量数据库全量样例（✅ f0bef57）/ 11-MCP服务端开发与治理（✅ f91d230）/ 02-Advisor链与拦截器（✅ 478e26b）/ 15-评估测试Evaluation（✅ 252bb49）/ 04-Agent状态管理（✅ 739254c） | ✅ 全部验收落库 |
| 批次 2 待裁遗留 | ① 15 篇 5 处（原代码照抄编译不过/运行失败 ×3，均附已验证最小修复：§4.1 去 `.build()`、§5.2 参数加 `@Autowired`、§6.2/6.3 `Document::new` 映射；§6.4 手写 JSON 拼接违反铁律 8；§6.1 Jackson 2 与本仓 Jackson 3 基线疑点）；② 02 篇：12 篇引用「§线程模型」、16 篇引用「§灰度」悬空锚点；③ 02 篇 §4.3.1 图内 before 单参简写；④ 04 篇 2 处（越权场景自洽性、压缩 Advisor 整体替换 instructions 边界） | ⬜ 并入待裁清单 |
| 批次 3 | 05-ChatMemory持久化（✅ 23d697c）/ 16-多模态与媒体能力（✅ 7ebb08b）/ 07-工具调用进阶与ToolCallingManager（✅ edf9f10）/ 08-SSE流式通信（✅ b65d52f，第三任零违规：/tmp 验证+无编号 Demo 保 60+ 锚点） | ✅ 收口；08 篇 2 处待裁（§5.5 取消传播与 09 篇实证矛盾、§6.2 slice(6) 漏帧）并入待裁清单 |
| 批次 4 | 12-模块化RAG与RetrievalAugmentationAdvisor（✅ b915b14）/ 00-ChatClient企业级全量样例（✅ d948cbf） | ✅ 收口——**教程05夹样例先行律全夹整改 16/16 篇收官**（2026-11-07；终验收=17 篇 105 个 mermaid 块 parse 全绿，行数总账 18975→26238） |

**续做入口**（新会话冷启动）：① 查本表首个非 ✅ 批次；② `git status` 看是否有代理已改完未提交的篇（有则先走验收：三套校验+抽查首屏形态+提交，提交前缀「教程05夹：NN篇样例先行整改」）；③ 按 10-MCP协议.md 样板形态+上方总则 spawn 下一批代理（每篇一个 general-purpose 后台代理，prompt 骨架见批次 1 用法：规则四条+零回退+SOP 四阶段+校验命令）。已知存量误报：08 篇 L997 nginx 注释行被结构自检脚本当标题——非文档损坏，不动。

> **任务**：以本地官方知识库 `/Volumes/data/software/codex/常用会话/CLAUDE_KNOWLEDGE_BASE`（2026-10-31 打包，1085 篇正文 + 226 篇 Best Practices，来源 = claude.com / academy.claude.com / 官方 PDF）为唯一萃取源，全面整理 Claude Code 工具使用方法论——**案例、方法论、使用经验**（用户三裁定：①落位由 agent 按归置判据逐主题分析；②规模 = 全面萃取；③聚焦 Claude Code 工具使用本身、**尽量忠实官方原文场景**，不做本地化代码改写）。
> **知识库使用入口**：总索引 `04_indices/INDEX_ALL_DOCUMENTS.csv`（列 id/source/title/path/web_url/source_type/category/language）；精选总表 `BEST_PRACTICES_KNOWLEDGE_CORPUS.md`（226 篇按日期倒序）；正文 `02_knowledge_corpus/{claude_com,academy,documents}/`；分块 `03_rag/chunks.jsonl`。哈希/UUID 文件名必须经 CSV/TSV 映射标题，禁止猜文件名。
> **口径**：中文行文 + 技术术语保英文；每篇标来源（官方 URL + 知识库本地路径）；适用 WRITING-STYLE 轻档·补课 + 教材元素律（挂接制）+ md-style；本夹讲工具使用不讲 Java API，无 javap 义务；教程 25 夹既有 11 篇与本仓 CLAUDE.md 运营经验仍为本仓口径事实源，官方新料与其冲突时显式标注差异、不静默覆盖。
> **落位裁定（2026-10-31）**：按 PLAN.md 行 109 既有用户裁定「新建只挂已有夹尾部不打乱学习序」——**既有 00-10 篇不重排**，新篇追加 11+；收官篇 10 语义 = 前十章方法论收官，新篇在 00 篇篇目地图补「续章」说明。
> **续做协议**：新会话冷启动 = 读本卡 → 读知识库 README/MANIFEST → 从「篇级清单」找首个未完成项 → 深读该篇映射的源文（路径在清单内）→ 成稿 → 双自检 0 发现 → git 提交（前缀 `教程25扩容：`）→ 本卡打勾。全部收官后同步 docs/README.md 篇目表 + CLAUDE.md 夹计数 + WRITING-STYLE §5/§6.3 登记。

## 归置分析结论（2026-10-31 初排，随深读微调）

**既有 11 篇补强映射**（有真增量才补，逐篇判定）：
- 00 总览 ← 官方文档入口与能力演进（轻补）
- 01 上下文工程与CLAUDE规则 ← Claude 5 代上下文工程新规则 / session management 与 1M 上下文 / prompt caching is everything / Opus 5.5 长会话
- 02 权限模型与settings分层 ← auto mode 官方实现原理 + 生产实践
- 03 MCP与hooks高阶自动化 ← hooks 配置官方专文 / Skills vs prompts/Projects/MCP/subagents 官方对比 / MCP 生产系统落地
- 04 headless工程化与多端协同 ← 成本可见性官方指南 / what a task costs / spending your effort
- 06 长任务与断点续做实操 ← harness design for long-running apps / dynamic workflows（a harness for every task）
- 07 安全红线实操与Desktop深用 ← Zero Trust for AI agents（工具侧）/ securing AI-native SDLC
- 08 指尖操作与诊断面板 ← model & effort level 选择 / Claude Code mods
- 09 多Agent与AgentTeams实操 ← 官方五种多 Agent 协调模式 / subagents when & how / fold subagents into main loop
- 10 vibe coding收官 ← AI-native SDLC playbook / scaling agentic coding / Anthropic code review

**新建篇（追加 11+，逐篇深读后定稿标题）**：
- 11 官方机制精要（steering 权威文 / large codebases / onboarding like a new developer / seeing like an agent 工具设计哲学）
- 12 Skills 完整构建指南（complete guide 两个版本 / how to create skills / verification loops with skills / Academy skills 课）
- 13 评估 evals 实操（demystifying evals / automating eval design and hillclimbing / evals webinar）
- 14 代码迁移与现代化（large-scale code migrations / modernization playbook / COBOL / prepare for modernization）
- 15 Anthropic 内部工程实践案例集（teams use claude code / cybersecurity / legal / marketing / claude.ai 3x faster / test impact analysis / source control redesign）
- 16 行业落地案例集（金融 / 法律 / 医疗 / 零售等 webinar 与行业文精粹——全面萃取要求）
- 17 Academy 系统课程学习路径（claude-code-101 / claude-code-in-action / subagents / MCP 两门课等课程精华）
- 18 官方深度文档导读（PDF：Claude Code Advanced Patterns / 2026 Agentic Coding Trends Report / Startup Guide to Claude Code）

## 篇级清单（推进中逐项打勾；完成判据 = 双自检 0 发现 + 交叉引用同步 + git 提交）

| 篇 | 形态 | 源文（知识库 02_knowledge_corpus/claude_com/article/ 下） | 状态 |
|---|---|---|---|
| 11-指令七机制与harness组件全景 | 新建 | steering-claude-code… / auto-mode-default… / how-claude-code-works-in-large-codebases… / claude-code-mods | ✅ 2026-10-31（4df0d2d） |
| 12-Skills完整构建指南 | 新建 | complete-guide-to-building-skills…（PDF 全文已入正文）/ how-to-create-skills… / lessons-…-how-we-use-skills / building-verification-loops-…-with-skills | ✅ 2026-10-31（92c587d） |
| 13-评估evals实操 | 新建 | article-anthropic-engineering-demystifying-evals… / article-claude-dev-automating-eval-design-and-hillclimbing | ✅ 2026-10-31（98af3cf） |
| 14-大型代码库与长青项目实战 | 新建 | how-claude-code-works-in-large-codebases…（配置三模式）/ onboarding-claude-code-like-a-new-developer… / seeing-like-an-agent | ✅ 2026-10-31（7a12383 + d5e9203 补图） |
| 15-代码迁移与现代化 | 新建 | ai-code-migration / the-code-modernization-playbook（guide/）/ how-ai-helps-break-cost-barrier-cobol… / how-to-prepare-for-ai-driven-code-modernization… | ✅ 2026-10-31（225b681 + 2113a47 补图；playbook guide 版内容与 prepare 篇重叠未单独细读，已标注） |
| 16-Anthropic内部工程实践案例集 | 新建 | how-anthropic-teams-use-claude-code / how-anthropic-uses-claude-cybersecurity / how-anthropic-uses-claude-legal / how-anthropic-uses-claude-marketing / article-claude-dev-how-we-made-claude-ai-faster / agentic-coding-is-straining-ci… / article-anthropic-engineering-redesigning-source-control / 854f552e…（code review） | ✅ 2026-10-31（7d5df55；source control 篇与 CI 篇内容部分并入 15/16 篇叙述，未单独全读） |
| 17-行业落地案例集 | 新建 | 各行业 webinar 精粹（financial-services / legal / healthcare / retail / nonprofits）+ 行业 blog | ✅ 2026-10-31（342e95b；主线 = 金融部署指南/法律行业文/医疗 agent 文三篇，其余行业给知识库检索指引） |
| 18-Academy课程学习路径 | 新建 | academy/courses/{claude-code-101, claude-code-in-action, introduction-to-agent-skills, introduction-to-subagents, introduction-to-model-context-protocol, model-context-protocol-advanced-topics} | ✅ 2026-10-31（28f5e6b；含全夹 19 篇收官说明） |
| 01 篇补强 | 修订 | the-new-rules-of-context-engineering-for-claude-5-generation-models / using-claude-code-session-management-and-1m-context / lessons-from-building-claude-code-prompt-caching-is-everything / claude-opus-5-5-built-for-coding-sessions… | ✅ 2026-10-31（815a9b9，§4.8 = 六条新旧对照 + /doctor + 口径张力裁决；session-management/prompt-caching 两篇的核心事实已由 00 篇既有内容承载，未单独成节） |
| 02 篇补强 | 修订 | article-anthropic-engineering-claude-code-auto-mode / auto-mode-in-production / auto-mode-default-in-claude-code | ✅ 2026-10-31（9f4cf98，§4.8 = 三层决策/两阶段分类器/1053 人对照/生产三案例/deny-and-continue） |
| 03 篇补强 | 修订 | how-to-configure-hooks / skills-explained / extending-claude-capabilities-with-skills-mcp-servers / building-agents-that-reach-production-systems-with-mcp | ✅ 2026-10-31（f5781ac，定位块官方增补锚点——hooks/skills 深水已由 11/12 篇承载，锚点回指避免重复） |
| 04 篇补强 | 修订 | a-guide-to-cost-visibility-and-control-in-claude / article-claude-dev-what-a-task-costs-on-opus-5-5 / article-claude-dev-spending-your-effort | ✅ 2026-10-31（f5781ac，定位块锚点；成本三篇未单独细读，增量由 11 §2 成本定价表与 13 篇评估联动覆盖，后续批次可再深化） |
| 06 篇补强 | 修订 | article-anthropic-engineering-harness-design-long-running-apps / a-harness-for-every-task-dynamic-workflows-in-claude-code | ✅ 2026-10-31（f5781ac，定位块锚点——断点续跑官方同构法在 15 §3，harness 演进复审在 14 §3） |
| 07 篇补强 | 修订 | zero-trust-for-ai-agents / how-anthropic-secures-its-ai-native-software-development-lifecycle | ✅ 2026-10-31（f5781ac，定位块锚点——auto mode 安全数据在 02 §4.8、行业合规在 17 §6） |
| 08 篇补强 | 修订 | claude-model-and-effort-level-in-claude-code / claude-models-explained… | ✅ 2026-10-31（f5781ac，定位块锚点——/doctor 新角色在 01 §4.8、rewind/监督比例在 18 §3.2；模型选型两篇未单独细读，后续批次可再深化） |
| 09 篇补强 | 修订 | multi-agent-coordination-patterns / subagents-in-claude-code / building-multi-agent-systems-when-and-how… / building-agents-when-to-fold-subagents… | ✅ 2026-10-31（172de2f，§6.8 = 五种协调模式 + 模式间演化判据 + 与三档对照） |
| 10 篇补强 | 修订 | the-ai-native-sdlc-playbook / scaling-agentic-coding / 854f552e…（code review）/ running-an-ai-native-engineering-org | ✅ 2026-10-31（f5781ac，定位块锚点——评审体系在 16 §1、迁移放大在 15、四拍课程版在 18 §3.1） |
| 00 篇补强（总览） | 修订 | 篇目地图扩至 18 篇 + 续章说明 | ✅ 2026-10-31（19 篇知识地图 + 续章说明 + 双口径分工） |
| 收官同步 | 收尾 | docs/README.md 篇目表 / CLAUDE.md 夹计数 / WRITING-STYLE §5/§6.3 登记 / 全夹双检 | ✅ 2026-10-31（293d0e3；全夹终检 = 结构自检 0 + 39 mermaid 块阻断 0 + 新篇 16 块 parse 全过 + 交叉引用 0 真死链） |

**收官备注（2026-10-31）**：① 既有篇补强按「有真增量才补」执行——01/02/09 三篇实质成节，03-08/10 六篇定位块锚点回指（增量已由续章承载，避免同主题散落），其中 04/08 篇映射的成本三篇与模型选型两篇**未单独细读**，留后续批次深化入口；② 知识库中 Agent SDK/Managed Agents/Cowork 产品构建类内容与「Claude Code 工具使用」诉求偏离，按用户裁定③未纳入本批次（17 篇仅取行业约束视角），后续如需可另立卡；③ mermaid 本地校验环境 `/tmp/mermaid-check/validate.mjs`（jsdom 方案）可复用于后续任何 mermaid 校验。

推进备注：
- 11 篇写作中定位调整：large codebases 的「仓库级配置三模式 + 组织层」与 onboarding/seeing-like-an-agent 归入 **14 篇**（原计划并入 11，深读后按体量拆分）；11 专注「指令七机制决策框架 + harness 组件全景 + LSP/plugins/mods」。12 篇标题从「Skills 完整构建指南」保持不变，素材主源 = complete guide PDF 全文（33 页已在正文文本内）。
- mermaid 本地校验环境已重建：`/tmp/mermaid-check/validate.mjs`（jsdom + dompurify + mermaid 11.13.0；用法 `node validate.mjs <file.md>`；**必须在 /tmp/mermaid-check 下运行**，依赖本地 node_modules）。

# ★ 教程 00 夹「动机 + 全流程」时序图整改（2026-10-25 用户指令）

> **需求**：用户学完 `docs/教程/00-Agent基础与核心/` 全部 10 篇后要求整改两部分——①「为什么需要这个技术」②「这个技术的全流程」，两部分都要用 **Mermaid 时序图 + 具体样例** 说明，目标是让读者"心里有数"。
> **口径**：不动技术层（代码块/规格表/curl/★标注/既有锚点一字不改）；「为什么」统一为"同一个真实请求的两种命运"时序对比（无技术 ❌ vs 有技术 ✅）；「全流程」统一为"一次请求从进到出"的带编号全链路时序图。每张图配场景句 + 读图要点（不逐字复述图）。
> **既有图处置**：承载能力矩阵/结构清单的 flowchart 保留（补时序样例，不重复叙述）；纯"无 vs 有"低信息量 flowchart（04 §1、07 §1.1）替换为信息量更大的时序对比；已有高质量时序图（03 §2、04 §3.2、05 §5.2、07 §2.1、09 §4.1/§7.4）就地强化为完整链路。
> **校验**：check-md-structure + check-mermaid-audit + 本地 mermaid 11.13.0 parse 三检全绿后提交。
> **进度（2026-10-25 当日收官）**：
> - [x] 00-Agent核心概念（为什么：订机票两命运；全流程：一次 Agent 请求）
> - [x] 01-Spring-AI框架入门（为什么：手写 HTTP vs 框架；全流程：一次对话请求）
> - [x] 02-ChatClient与对话模型（为什么：直接调 ChatModel vs ChatClient；全流程：prompt() 全链路）
> - [x] 03-工具调用（为什么：查天气两命运；全流程：§2 图强化为带序号多轮循环）
> - [x] 04-记忆与会话管理（为什么：两轮对话两命运；全流程：§3.2 强化为含窗口裁剪的完整链路）
> - [x] 05-RAG检索增强生成（为什么：退款式两命运；全流程：离线摄入 + 在线检索时序）
> - [x] 06-向量数据库选型（为什么：全量扫描 vs ANN 索引；全流程：一次检索穿过抽象层）
> - [x] 07-ReAct推理模式（为什么：传统一问一答 vs ReAct 循环；全流程：§2.1 强化）
> - [x] 08-Plan-and-Execute模式（为什么：同一报表任务两条时间线；全流程：规划→校验→并行执行→Replan）
> - [x] 09-多Agent协作（为什么：单 Agent 全能 vs 专家分工；全流程：中心化一次协作请求）
>
> **同日追加两条图规则（用户两轮指令，已写入 CLAUDE.md）**：① **一个 mermaid 块禁止多子图**——全夹扫描出 21 个多子图块（00 篇 5、01 篇 1、03 篇 2、04 篇 1、05 篇 3、06 篇 3、07 篇 1、08 篇 4、09 篇 4），全部拆为单图并逐图配说明；② **禁止单线图（无分叉/无汇聚/无回边）**——单线流程图全部改为表格/编号列表，或合并为带分叉的图，全夹单线图清零（仅保留带环的 Agent 决策图）。
> **同日二次深化（用户复查 08 篇后追加）**：范围从「为什么/全流程」两节扩大到**所有"原因/作用"类小节**——凡标题含"为什么 / 作用 / 职责 / 意义 / 优势 / 短板 / 原理 / 机制"的小节，一律用「具体用例 + 时序图」说明。新增 20+ 张时序图：00 Memory/Planner/概率性决策，01 分层调用/Advisor 链/可观测性/坑②因果链，02 结构化输出/校验重试/System Message/外置模板，03 注解装配/异常回填，04 窗口成本/会话隔离/持久化，05 检索机制/元数据过滤/内存版选型，06 零代码切换，07 循环刹车，08 ReAct 短板/P&E 思想/执行与校验阶段/四组件职责/三种分解/实现组成/Replan/混合模式/进度追踪/依赖漏报，09 核心优势/两种工作原理/分层委派/记忆隔离/降级/循环检测/通信方式/间接注入。审计脚本"原因/作用类小节无时序图"复查 = 0。
> **校验**：check-md-structure 0 发现 + check-mermaid-audit 全文件 0 阻断 + 本地 mermaid 11.13.0 parse 全绿（129 块）+ check-ref-health 0 发现；多子图 0、单线图 0（仅剩带环 Agent 决策图）。

# ★ 教程 01-28 夹「动机 + 全流程」时序图整改推广（2026-10-26 用户指令）

> **★ 拆图口径裁定（2026-10-26 用户中途纠偏，最高优先级）**：「单图单子图」规则的正确执行 = **把多个 subgraph 拆成多个独立的 mermaid 代码块，每个块下面跟一句或几句说明**（这张图讲什么、看完应得出什么结论）——**不是把几组内容合并成一张分色大图**。合并大图又宽又挤，违背降宽初衷。已按"合并分色"方式改造过的图全部按此口径返工；跨组关系用锚点节点重复或说明文字衔接，不强行并图。

> **需求**：将 00 夹整改口径（见上卡）推广到教程其余 28 夹，按夹序 01→28 逐夹进行；**质量优先、速度不重要**。
> **口径**：同 00 夹——①凡标题含「为什么/作用/职责/意义/优势/短板/原理/机制」的小节用「具体用例 + 时序图」说明；②「全流程」用带编号全链路时序图；③ Mermaid 四铁律（禁单线图/单图单子图/流程图优先 LR/禁浏览器校验）；④ 技术层零回退（代码块/规格表/curl/★标注/既有锚点一字不改）；⑤ 每图配场景句 + 读图要点，不逐字复述图；⑥ 既有图处置：能力矩阵/结构清单 flowchart 保留补时序样例，低信息量「无vs有」flowchart 换时序对比，高质量时序图就地强化。
> **提交纪律**：不每篇一提交；**每完成一夹统一提交一次**（message 前缀 `教程整改推广：`）。
> **校验**：每夹 check-md-structure + check-mermaid-audit + 本地 mermaid 11.13.0 parse 三检全绿后才提交。
> **进度**：
> - [x] 01-LLM基础与Prompt工程（6 篇；00 篇补 RNN 动机两命运/掩码作弊通道/KV Cache 双时序/生成全流程图，01 篇补 Embedding 全流程图+五处多子图拆分表格化，02 篇补窗口总账/平方账时序图+两处表格化，03 篇补 CoT 两命运/推理模型对比时序图，04 篇补模板管理两命运/注入攻防时序图，05 篇补采样管线地图/finishReason 与共用参数两命运时序图；四检全绿——结构 0/审计 0/parse 51 块全过/引用 0）
> - [x] 02-Java21语言基座（3 篇；00 篇结构化输出时序图+解构分支流转图+传统 switch 贯穿事故图+对比多子图删表化，01 篇继承三命运时序图替换两难图+两处图补要点，02 篇平台线程 LLM 场景命运图/开关两形态拆分/pin 事故/四层线程模型时序/ShutdownOnFailure 收口时序；四检全绿——结构 0/审计 0/parse 21 块全过/引用 0）
> - [x] 03-WebFlux与响应式编程（9 篇；00 篇聚合串并行两命运时序图+状态图补说明，01 篇六处违规改造（map/flatMap 分叉图、三兄弟分叉对照图+差异表、生命周期时序图、冷热流拆两块、管线压五阶段带形态边、双通道拆两块）+孤立反引号清理，02 篇速率管道图/Push-Pull 拆两块/向量写入带形态边/背压传递五参与者时序图，03 篇 Sink 阀门图与会话路由图去 subgraph 分色改造，04 篇线程模型两命运拆分/学习曲线表格化/混合架构分层标签，05 篇 ThreadLocal 失灵两命运拆分（判断节点版），06 篇引擎室分层单图化/管道图压三段带回边，08 篇多实例裂缝分色改造/网关形态管道加补拉支路；07 篇审计干净；四检全绿——结构 0/审计 0/parse 51 块全过/引用 0）
> - [x] 04-Reactor响应式实操（14 篇；6 处多子图违规改造——00 篇目地图去 subgraph 纯依赖路径+分组说明、01 篇 just/defer 拆两时序图对照、02 篇 test09 三段并一图带结局色、08 篇引擎室图与 03/06 篇同款单图化+subscribeOn/publishOn 双泳道拆两时序图、10 篇 Context 位置 A/B 拆两图带逆流虚线；其余 9 篇审计干净；四检全绿——结构 0/审计 0/parse 31 块全过/引用 0）
> - [x] 05-SpringAI核心机制（17 篇 102 块；13 篇 27 个多子图违规全部改造——对比类拆两命运时序图（无状态 Agent/纯文本输出/同步流式/轮询 SSE/没有MCP），三层架构图去 subgraph 分色（MCP Host-Client-Server/网关化/多模态版图/RAG 流水线/ETL/读写链路/checkpoint 回填），机制对比表格化（MVC-Advisor 映射/SSE-vs-WS/传统Tool-vs-MCP/协议版本演进/文本vs原生 Schema/Flux-SSE 帧映射），流程类时序图化（Advisor 链执行流程补洋葱说明/压缩摘要/断线回放/评估飞轮/Server 角色图）；整改中误改装配类名已当场还原（ToolCallbackConverterAutoConfiguration）；四检全绿——结构 0/审计 0/parse 102 块全过/引用 0）
> - [x] 06-RedisReactive技术（17 篇；4 处违规改造——00 篇阅读地图去 subgraph 纯依赖路径+层说明、07 篇 Cache-Aside 两路径改一次读写的时序图（含删而不更新的悬念）、08 篇独占/共享底座拆两图（独占加资源×2 汇聚）、11 篇实体链/索引链单图分色+三入口双链说明；四检全绿——结构 0/审计 0/parse 修复篇 10 块全过/引用 0）
> - [x] 07-Kafka事件骨干（10 篇；15 处违规改造——两命运拆时序图（Outbox 反模式 vs 正解），机制对比表格化（调优层次模型/监控三层指标），其余 12 块去 subgraph 分色+层信息入节点名（日志与表双身份/KRaft 拓扑/生产者双线程/消费组/日志物理布局/分层存储/KStream-KTable/Streams 任务与状态/保障圈内外/Connect 全景/AZ 部署/总装蓝图）；踩坑沉淀：sequenceDiagram 消息文本里的半角分号是语句分隔符会 parse 炸（改箭头）、flowchart 节点 `:::class` 带空格非法（回退 style 行）；四检全绿——结构 0/审计 0/parse 31 块全过/引用 0）
> - [x] 08-SpringSecurity工程（13 篇 53 块；8 处违规改造——03 篇 anyOf/allOf 拆两图（短路 vs 一票否决）、08 篇 Servlet/WebFlux 拆两图（判断节点版）+权限源头单图分色、06/11 篇单图分色（租户隔离/共享自持）、09/10/12 篇孤节点清单表格化（攻击面分级/身份方向/夹地图）；四检全绿——结构 0/审计 0/parse 53 块全过/引用 0）
> - [x] 09-SpringBoot-SDK开发（9 篇；1 处违规改造——07 篇三决策图表格化（做法→收益对照+共同底色收口）；四检全绿——结构 0/审计 0/parse 17 块全过/引用 0）
> - [x] 10-React前端与AgenticUI（5 篇；3 处违规按拆块口径改造——01 篇三层状态模型拆三层三图+协作关系说明、03 篇三种透明度分级拆三图（信息重量选型收口）、04 篇对齐策略拆恒定底座/路径 A/路径 B 三图；四检全绿——结构 0/审计 0/parse 26 块全过/引用 0）
> - [x] 11-企业级架构主干（22 篇 189 块，全夹最大；53 处违规按拆块口径改造——清单类表格化（单体困境/部署挑战/三道防线/权限分级/故障域/三环境/探针/配额分层/监控面板/gen_ai 属性），架构全景按流向拆多图（管控分离三流/微服务三线/K8s 三线/多租户三线/护栏两图/防腐层三段/AZ 两图/多AZ 两图），两命运对比拆独立图（熔断/舱壁/攻击面/注入三态/投毒/路由/读写分离/事件溯源/双版本路线），分层架构拆层图（三层状态/身份映射/三层版本/渠道三层）；四检全绿——结构 0/审计 0/parse 189 块全过/引用 0）
> - [x] 12-Agent安全深度（9 篇 66 块；14 处违规按拆块口径改造——两命运拆独立图（注入对照/数据指令分离/普通Docker vs gVisor/渗透vs红队循环），攻击链与管线拆阶段图（记忆投毒四阶段/红队流水线三段/变异两段/密级三面/五站传导表格+判断图/边界三层表格+衔接图），清单表格化（五类隔离谱系/工具投毒三形态/泄露三面）；四检全绿——结构 0/审计 0/parse 66 块全过/引用 0）
> - [x] 13-Observation可观测（13 篇；2 处违规拆块（整合全景拆埋点/消费两图、巡检闭环拆请求链/观测管线/治理去向三图）；顺手修一处存量坏图：引用块内嵌 mermaid 无法被解析器读取，已提出引用块；四检全绿——结构 0/审计 0/parse 41 块全过/引用 0）
> - [x] 14-TraceId全链路追踪（11 篇；2 处违规拆块（自动装配链拆启动/Bean/日志渲染三线、微服务拓扑拆主路径/策略旁路两图）；四检全绿——结构 0/审计 0/parse 31 块全过/引用 0）
> - [x] 15-架构师进阶（20 篇 165 块，全夹 54 处违规全部改造——清单类表格化（飞轮五阶段/NIST 四职能/治理五层/评审四阶段/可观测三支柱/结语旅程/风险两域），两命运或对照拆独立图（MVC vs 响应式文字链/三层防护拆三图/被遗忘权三落点拆三图/自研+产品网关叠加拆三段图/多模型编排四池拆 LR 分叉图+分工表），数据旅程表格化（隐私核心矛盾四环节/Key 池快照）；四检全绿——结构 0/审计 0/parse 5 改动文件 33 块全过/引用 0）
> - [x] 16-评估与可观测生态（5 篇 14 块；2 处违规改造——03 篇实验基建两平面去 subgraph 平铺（三源汇聚→决策器→路由，平面归属底色+说明）、04 篇标注工作流三进三出漏斗去 subgraph 平铺（层语义入图下说明+管道豁免说明）；四检全绿——结构 0/审计 0/parse 6 块全过/引用 0）
> - [x] 17-测试策略（4 篇 15 块；4 处违规改造——00 篇传统 vs Agent 测试两条单线链改文字对照、01 篇三层范围表格化 + 测试目录布局改 tree 文本（组间连线无语义）、02 篇双塔对比改自顶向下对照表（鼓包行加粗）、03 篇五故障面星形图表格化（面/注入候选/连接方式）；四检全绿——结构 0/审计 0/parse 15 块全过/引用 0）
> - [x] 18-调优实战与方法论（8 篇 32 块；5 处违规改造——01 篇传统 vs AI 故障检测拆两命运图 + 闭环拆响应/门禁反哺两图、03 篇四层模型表格化、05 篇调优飞轮拆采集分析/验证放量两图、06 篇五级阶梯六列大表；四检全绿——结构 0/审计 0/parse 20 块全过/引用 0）
> - [x] 19-AI治理与合规（7 篇 32 块；9 处违规改造——映射对照表格化（SDLC 集成/GDPR 六冲突/偏见缓解三段/合同三层闭环），水印生成/检测拆两图，备案运营去子图平铺（前/后时序入说明），证据汇编五源表格化+主链管道图（豁免说明），SLA 推导去子图平铺；四检全绿——结构 0/审计 0/parse 27 块全过/引用 0）
> - [x] 20-AIInfra与推理部署（6 篇 22 块；7 处违规改造——请求路径/部署拓扑去子图平铺（PD 分离环路/多 Bean 路由/K8s 三段/Ollama 三层，层语义入说明），显存账本+吞吐引擎双表，数据回流管线拆采集网关/数据工程两图，KV 池旧/新形态拆两命运图；顺手修一处存量坏图：05 篇 sequenceDiagram 全角冒号 parse 炸，改半角；四检全绿——结构 0/审计 0/parse 22 块全过/引用 0）
> - [x] 21-架构决策与工程方法论（3 篇 15 块；2 处违规拆块——02 篇 CI/CD 全景拆 merge gate/部署晋升两图、环境晋升管道拆 dev→staging/prod 两图（回边锚点衔接）；四检全绿——结构 0/审计 0/parse 7 块全过/引用 0）
> - [x] 22-前沿专题（14 篇 34 块；10 处违规改造——三层架构/技能包三层加载/VLM 强弱项表格化，感知-动作环路去子图保留（带环豁免），Playwright MCP 与 A2A-MCP 边界去子图平铺，烟囱 vs 路由拆文字+图，普通 vs 超长任务拆文字+图，三语音方案对比表，FC vs CodeAct 文字对照+表；四检全绿——结构 0/审计 0/parse 22 块全过/引用 0）
> - [ ] 23-SpringAI2-API基准
> - [x] 24-开源代码深度分析（39 篇 129 块，全夹 27 处违规全部改造——清单/对照/映射类表格化（vendor 依赖/五层架构/三事件域/三面管控/五哲学映射/crate 拓扑/三层记忆/三层错误/知识点映射/三扩展模型/三家真相/三哲学链），分层与双路径拆图（接入与宿主两段/LLM 适配缝两段/写入恢复两图），管线去子图平铺（插件注册/服务缝/会话日志三侧/一条消息旅程/Java 融合总蓝图拆四线）；顺手修两处存量坏图：01-codex/05 篇 stateDiagram 标签含 `::`（组合状态语法冲突，改单冒号）、03-对比/02 篇 sequenceDiagram participant 用保留字 `Loop`（改 `LP as agent-loop`）；四检全绿——结构 0/审计 0/parse 74 块全过/引用 0）
> - [ ] 25-Agent工程工具实战
> - [x] 26-AgentScopeJava框架（26 篇 61 块；6 处违规改造——全景四层/五钩子嵌套/工作区三类/全夹知识地图/参照架构五层/大类解剖六区段全部表格化（依赖链/嵌套式子/调用关系文字带出）；四检全绿——结构 0/审计 0/parse 10 块全过/引用 0）
> - [x] 27-LangChain4j框架（21 篇 42 块；6 处违规改造——五层全景/四层结构/六层能力全景表格化，五工作流形态表，管控分离去子图平铺（参谋部/前线语义入说明），进阶总蓝图拆执行面图+治理面闭环文字；四检全绿——结构 0/审计 0/parse 7 块全过/引用 0）
> **终检（2026-10-27）**：全教程库 1537 个 mermaid 块多子图清零。终检扫出 2 处前批漏网已顺手修复（03 夹 00 篇串行 vs 并行对照改文字+图、11 夹 15 篇容量推演大图拆入口表格/负载分发/短板判定三段）——03/11 夹补丁随 27 夹提交后单独提交。
> - [ ] 28-HttpExchange声明式客户端

# ★ 教程 26/27 夹「图型选择总则」整改推广（2026-10-28 用户指令）

> **背景**：CLAUDE.md 新增「Mermaid 图型选择总则」（2026-10-28 用户裁定：业务流程优先时序图、结构表达才用流程图）+「Mermaid 单图单子图」升格**一框一图**总口径（一个代码块 = 一张图，时序图与流程图同限）。按用户指令先在教程 26（AgentScopeJava框架）与 27（LangChain4j框架）两夹全部文档落地。
> **口径**：① 过程类 flowchart（多角色调用往返）改时序图；② 纯单线链图按「禁单线图」处置——过程→时序图、顺序/层栈→列表/表格/删图；③ 一框一图复核（两段内容拼一块的拆开）；④ 数据管道补产物形态边标签 + 图下"为什么不用表格"说明（管道豁免条款）；⑤ 技术层零回退，每图配读图引导。
> **整改结果**：26 夹 9 处（03 ReAct 循环 / 04 工具调用旅程 / 05 中间件洋葱执行时序 / 07 持久化链路 / 16 四层隔离 / 24 压缩五步 → 时序图；08 读决策与写规则两段拆开、写规则降为一句话文字；25 搭建十步链以"三条原则"约束旁挂破单线、§7 六层栈删图——下方六条列表已完整承载）。27 夹 3 处 + 1 处存量漏网（08 五组件管线补产物形态边标签 + 图下管道说明；10 装配四步 → 时序图；16 §5.1 层位图 → 层位表、§5 标题同步；04 篇存量时序图 participant 保留字 `Loop` → `TS`）。
> **校验**：四检全绿——结构 0（26 夹 26 文件 + 27 夹 21 文件）/ 审计 0（54 块 + 41 块）/ parse 95 块全过 / 引用 0。
> **同日追加（用户指令「源码文档使用时序图+流程图+架构图综合说明」）**：源码深读 20-24 篇补齐三视角图 6 张——架构图 3 张（20 篇 §4 CallExecution 作用域 vs ReActAgent 单例、23 篇 §3 AgentStateStore 接口与三后端、24 篇 §2 HarnessAgent 门面组装双登记）、时序图 3 张（20 篇 §5 主循环三相位方法级、21 篇 §4 executeCore+五层装饰执行管线、22 篇 §7 串行门→runLifecycle→洋葱收束）；图内类名/方法名/行号全部取自各篇正文已实证内容。21/22 篇原有架构图、23/24 篇原有时序图与流程图均保留——五篇至此「结构（架构图）/ 判定与数据流（流程图）/ 运行时交互（时序图）」三视角齐备，25 篇收官手册篇型不强补。四检全绿（结构 0 / 审计 60 块 0 / parse 全过 / 引用 0）。
> **同日再追加（用户指令「这个文件夹中的其它文档也按这种方式搞」）**：三视角推广到 00-19 篇——逐篇盘点后补 6 张（有真实素材才补，不硬凑）：架构图 4 张（03 §2 模型层四组件、05 §2 五挂点嵌套结构、07 §1 配置/实例/状态三层分离、15 §2 五层参照架构含控制面旁路 subgraph）、时序图 2 张（09 §2 记忆管线三处 LLM 调用触发时序、13 §3 一条消息穿 Channel→Gateway→Agent 端到端）。**豁免不补**：00/14（地图/收官篇型）、08/11/19（管道/蓝图/决策图已覆盖、运行时交互少）、06（三层组件表格已承载）——其余各篇经本轮后结构+流程+时序三视角均有着落。四检全绿（结构 0 / 审计 66 块 0 / parse 全过 / 引用 0）。
> **同日三追加（用户裁定「`.model("dashscope:qwen-plus")` 快捷写法看不懂三要素去哪了，别缝缝补补加注释，统一替换显式形态」）**：26 夹模型配置统一显式 builder——全夹快捷字符串 `.model("provider:model")` 统一替换 `OpenAIChatModel.builder().baseUrl/apiKey/modelName` 三要素入码（统一 DeepSeek 形态样板），涉及 9 篇：01 §4 主类 CHAT_MODEL 字段 + `model(CHAT_MODEL)`（§3 导向改写「本教程统一显式」、依赖 xml 主次反转 model-openai 必选、bash 示例/失败排查联动）、03 容错块主备双实例（`fallbackModel(Model)` 重载 javap 实证）、07/11/12/13/19 各样例块首显式 chatModel、09 配方三显式小模型（Memory/CompactionConfig `model(Model)` 重载 javap 实证）、10 子 Agent 声明 `SubagentDeclaration.model` **javap 实证仅收字符串 id**——改走 `ModelRegistry.register` 命名注册通道（named 优先于 SPI 为 resolve 源码实证）。实证附带产出：快捷形式机制全链澄清（各 provider 前缀×环境变量×内置 baseUrl——DashScope/MODEL/OPENAI/GEMINI API_KEY、qwen* 无前缀短形式）、01 篇 workspace 注释实证修正（会话快照默认 `~/.agentscope/state`（HarnessAgent sources）不随 workspace、transcripts 挂 workspace）；anthropic 环境变量名本地无 jar 标注待复核。三检全绿（结构 0 / 审计 66 块 0 / 引用 0）。快捷形式速查表保留为框架能力知识（03 篇方式一对照 + 01 篇 §3 表格）。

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
> - [x] 迭代67 第二十八批（04夹Reactor实践课开荒九篇，9文件+1303行纯增——本战役最大单批；代理将文档新写9个test方法逐字提取编译运行DocVerify验证预期输出逐行吻合）：04/01 创建惰性+123（just快照语义拍立得vs监控摄像头实测定格返回值组装后改状态链上一无所知+AtomicReference holder照抄卡点+重复订阅分裂just一次defer两次+副作用接just链不重复是假安慰+empty 13ms正常完成vs never烧满314ms限时裸block+never=测试挂死不是失败给JUnit @Timeout防挂死守卫unit()默认SECONDS javap）+04/02 变换flatMap+128（交错发生在onNext粒度实测[a1,b1,a2,b2]vs flatMapSequential重排高速路汇流口+**默认并发度256实测**in-flight峰值计量法默认8峰值8·199ms vs flatMap(fn,2)峰值2·618ms≈4批×150ms Queues.SMALL_BUFFER_SIZE=256运行时自证并发度=min(元素数,maxConcurrency)打爆的是下游+**假并发实测flatMap不加subscribeOn同样全在main跑1025ms只合并不换线程**subscribeOn(boundedElastic)才206ms真并发完成序乱03夹EventLoop铁律实测版）+04/06 错误处理+146（onErrorResume捕获范围=它的上游错位版穿透到block实测救生员只管自己河段+类型见证照抄卡点；错误翻译成正常值后retry失明——retry内侧2次调用vs onErrorReturn内侧仅1次判据重试放兜底内侧兜底放重试外侧翻译官把投诉译成表扬信类比；retryWhen filter只认从它上游传来的异常翻译放内侧filter类型失配零重试直接炸+耗尽链业务包装→RetryExhaustedException→原始IOException+**排布铁律重试贴源翻译居中降级贴出口观测贴最上**+六意图选型速查表换结果/换异常/重来/传出去/吞掉/只看不拦）+04/07 时间超时265→506行+241（timeout只是放手不是叫停——到点对下游onError对上游发cancel信号cancel协作式sleep类真停interrupt到位伴生sleep interrupted的onErrorDropped实锤/死循环超时后照跑1200ms/远程调用取消止于订阅链互锚05/09关页面≠停止计费并回收04/11悬挂引用；**delayElements不是并行延迟sources实证=delayUntil(d→Mono.delay)即concatMap包裹串行接力严格保序总时长≈n×d并行要flatMap+Mono.delay乱序**；block(timeout)与timeout()两个物种异常类型IllegalStateException vs ReactiveException/计时对象总等待vs相邻间隔/超时动作取消订阅vs流自己失败三重差异+blockOptional超时抛异常而非返回empty实测修正初稿）+04/09 冷热流331→578行+247（share()第一订阅者退场=引用归零拆全流后者触发源重启副作用重复解药refCount(1,Duration)宽限期重载宽限期内重订不重启但新订阅者从当下看起+与03/03 autoCancel口径互锚；**cache连错误一起冻**——retry挂cache下游被缓存击穿3次尝试8ms烧完源只跑1次假重试vs retry挂上游真重试源跑3次实测+TTL cache(Duration)过期触发真重跑+互锚08/06 cache焊死Context跨租户污染；热流丢元素两个地点无人订阅=全局蒸发FAIL_ZERO_SUBSCRIBER唯一知情人是emit返回值/慢订阅者=只丢给它自己directBestEffort静默丢vs onBackpressureBuffer缓冲补发01234补到vs interval经publish响亮OverflowException tick 256=SMALL_BUFFER_SIZE FluxInterval sources实证）+04/10 Context实操233→416行+183（写进兄弟内链读不到写只覆盖自己那条链的上游支流倒墨水比喻正解写在两读点订阅端一侧外层公共链+失败排查收录写作中真实栽过的源侧白写；deferContextual只包自己返回的那段出了defer没有ctx参数值可带出ctx带不出整段包裹=transformDeferredContextual订阅期每订阅一次两次订阅2次打印实证；Context不可变put返回新对象c==returned=false lambda里put但return旧ctx写静默丢失连异常都不给+深水互锚08/08认证链/13夹Observation只锚不重讲）+04/11 编排+86（生产自检三道安检并发度控制test04无上限→补重载/per-tool超时test07有test04无/错误隔离flatMapSequentialDelayError(fn,并发,预取)javap实证——缺失项逐条学习态省了什么在哪篇补+三安检全开test04Guarded /tmp实测517ms假死工具被400ms预算掐在路内；无界collectList内存账100万元素全驻留峰值驻留公式+DAG表达法zip表无依赖flatMap表依赖实测三极266/630/1035ms关键路径392ms）+04/12 WebClient+73（retrieve默认抛错源码形态DEFAULT_STATUS_HANDLER code>=400→createException+17个具名子类先注册先匹配默认殿后+toEntityFlux也不放过错误状态L695实证「上游状态原样保留」只对2xx成立；流式body取消路连接两笔账exchangeToFlux完成/出错路有释放兜底cancel路无钩子netty onInboundCancel→channel().close()治理口径=止损非泄漏与05/09 OpenAI桥cancel后上游照跑**方向相反**对照；retrieve vs exchangeToFlux三问裁决表+实测陷阱**exchangeToMono包ResponseEntity⟨Flux⟩body静默变空**值发射即触发L418 releaseIfNotConsumed——代理初稿被/tmp推翻换实测通过形态+429原样转发骨架实跑通过）+04/13 DataBuffer+74（**slice/retainedSlice本身已@Deprecated(since 6.0)**继任split(int)共享可重叠vs不可重叠劈半语义对照既有规格表以余震小节补正未动原表；引用计数三对象账DefaultDataBuffer heap无账本实测release=false/NettyDataBuffer计数账/CloseableDataBuffer Spring7新口+release返回值只在归零那笔true+双分支生命周期flowchart；三坑不release→直接内存OOM GC救不了护栏三道含releaseConsumer/slice浅拷贝幻觉实测原包release后读slice抛IllegalReferenceCountException运气差是池复用脏字节/读游标错觉实测read后toString仍取回全量字节没消失游标走了）；三检与锚点终验全绿
> - [x] 迭代68 第二十九批（04夹收官14/14+07夹开荒两篇，7文件+1037行纯增）：04/00 总览364→475行+111（**全夹14篇知识地图**一句话学什么+卡住先跳哪节+9篇已深化真实深水小节号+与§5反直觉索引分工按篇查vs按行为查+JUnit默认PER_METHOD每@Test新实例实测三方实例哈希不同/staticCounter累积「单跑全绿整跑红」症状+PER_CLASS例外语义+手写裸版本漂移源本仓pom实证16依赖仅6带裸版本全是BOM不管的三方+dependency:tree实证reactor-core由BOM供给互锚09/00）+04/05 聚合与规约324→561行+237（reduce vs collectList内存差-Xmx256m 2000万元素实测reduce 151ms跑完vs collectList直接OOM滚雪球vs建仓库类比互锚11篇无界聚合账；**实证修正任务书口径——「reduce无种子返回Mono有种子返回Flux」经javap证伪两重载都返回Mono scan才是Flux**按实证改写真实类型陷阱①无种子版BiFunction锁死元素类型不能换类型最高频编译错②空流种子版返种子累加器0次执行③单元素流无种子版累加器0次校验日志静默跳过+scan带种子N+1形状陷阱+null种子抛NPE实测；hasElements/any/all短路=取消上游1000万元素流出1个+doOnCancel实锤any首个命中收工all首个失约收工count对照全量流过空流any=false/all=true空集全称命题点名数人头类比三条工程推论+聚合三兄弟选型速查要不要中间值唯一判据+collect(Supplier,BiConsumer)是collectList/collectMap母体javap+reduce拼字符串反模式中间值全成GC粮StringBuilder正解+选型决策图）+04/03 组合上zip家族+183（任一路empty→整体empty静默完成信号级实证有值/报错/block三样全空只有一声onComplete Flux多值流zipWith空源同款+最短流收口长流剩余两下场实测慢生产版被取消零生产日志取消在发射前生效/即时生产版生产了也被丢弃5生产2配对+一路报错默认zip即刻清场error@100ms慢源123全部陪葬vs **Mono.zipDelayError收完再错@306ms**两路都错合成CompositeException getSuppressed逐路取第三条#block terminated with an error=block自己补的调用点注脚+**实证修正任务书——zipWith 4重载均无delayError参数zipDelayError是Mono独有9重载**+zip收口速查表+单路onErrorResume先于zip排布衔接锚04/06§11）+04/04 组合下merge/concat/combineLatest+160（merge是交错不是打乱同一对源merge/concat各跑一遍实测merge到货序交错但流内顺序严格递增concat的b1在a3完成后才起跑总耗时≈两流之和+判据读法处理计时抖动；**实证推翻常见记忆值merge默认prefetch是32不是256**——sources jar实证merge(Publisher...)转调merge(Queues.XS_BUFFER_SIZE,sources)+doOnRequest抓到request(32)/merge(1,...)压窗后request(1)逐个蹦出+256与04/02§10 flatMap maxConcurrency互锚并点破混淆源；combineLatest各路至少一值才开工空而慢等300ms收口全程零发射空且立即立刻收场+顺手坑实证Mono.empty().delayElement(300)是立即完成delayElement只延迟onNext不延迟onComplete——与03篇§10坑①互锚出any-source-empty是合流家族通用根语义+选型速查7意图×操作符×一句话判据含combineLatest无delayError变体javap零命中）+04/08 调度器418→591行+173（Schedulers.parallel()全局共享池+Reactor计时器同池实锤delayElement发射线程=parallel-1——占满核数条线程后Mono.delay(50ms)实际等1101ms同样重任务放boundedElastic只等51ms分工判据CPU密集且短→parallel一切阻塞→boundedElastic互锚04/09§7.1 share拆台共享物成本共摊；publishOn放错位置白切线程——阻塞环节之后挂publishOn阻塞照旧发生在main挪到阻塞之前位置即效果锚03/06§3.1一句话判据；immediate()=当前线程直通schedule()一返回活已同步干完对照boundedElastic同刻为空+publishOn(immediate)=原地继续不回收既有切换+调度器家族选型5行判据表parallel/boundedElastic/single/immediate/fromExecutorService×典型翻车+fromExecutorService 2重载javap机理正本锚03/06）+07/01 生产者机制与调优320→413行+93（acks=1丢消息窗口确认≠复制官方原文点破leader宕机于已ack未复制之间则消息丢失且回调success不重发时序图两宕机时点分叉+acks=all+min.insync.replicas=1静默退化同坑+复现法kill -9 Leader端到端对账差是唯一痕迹；批量与压缩吞吐账——batch.size满vs linger.ms到期先到者触发官方另点名broker backpressure拉长有效linger+低中高流量三区间判位表用batch-size-avg/record-queue-time-avg官方指标判位+压缩×批量乘法关系官方原文JSON重复字段是压缩比来源+压缩选型三判据带宽磁盘→zstd/CPU→lz4/兼容一票否决zstd需2.1+KIP-110比率排序标注业界经验非官方数字；max.in.flight为什么卡5官方机制原文broker每生产者只保留最近5个批量做序列号窗口超5旧批量被移除+乱序完整过程批量1超时重试被追加到已落盘批量2之后消费侧看到倒序+四种组合对照表+复现三条；发送回调静默失败——Callback javadoc精确语义分区offset在第一参数出错时metadata不是null而是全-1空metadata先判exception再读+回调跑后台IO线程必须快+异常被吞两条通道裸Callback内抛异常仅记日志/whenComplete动作异常只进被丢弃的返回Future JDK javadoc语义+正确姿势回调只是观察口可靠性走Outbox）+07/05 性能调优与容量规划239→319行+80（分区数推导公式链六步每步给测量法目标吞吐业务账→单分区生产吞吐perf-test→单分区消费吞吐裸读会骗人必须挂真实处理逻辑→取两口径大者×余量→副本机架账RF≤Broker数/min.insync.replicas<RF/broker.rack→每Broker分区预算封顶诚实归因官方无硬上限2000~4000/Broker为Confluent与Kafka权威指南业界口径KRaft放宽但物理账不变；保留策略与磁盘账删除策略公式链日增量÷压缩比×RF×retention天数+段滚动余量+retention.ms官方消费SLA语义默认7天与retention.bytes分区级限额官方明文须乘分区数高频算错点+测量法kafka-log-dirs.sh注记未实证+**压实主题例外**不受retention时间账约束磁盘≈活跃key集×(1+脏区比例)min.cleanable.dirty.ratio=0.5官方语义墓碑delete.retention.ms默认1天compact,delete混合合法+cleanup.policy分叉flowchart补齐篇内图数；事故反查×3分区过多元数据/句柄/选举/拉取四重线性成本controller选举窗口拉长第一动作先数分区对照预算/ISR收缩拒写NotEnoughReplicas是闸门按设计工作官方tradeoff原文第一动作恢复副本而非调阈值UnderMinIsrPartitionCount定位/rebalance风暴三类根因分诊实例死亡/处理超时被踢/GC误判各对哪份日志留指纹协议改良不消除踢组根因）；三检与锚点终验全绿。**04 夹 14/14 深化完毕**
> - [x] 迭代69 第三十批（07夹收官10/10，4文件+395行纯增）：07/00 Kafka全景295→362行+67（「Kafka只是一个消息队列」心智错位——官方more akin to a database log定位引文+保留策略/位移自持/压实三大件逐条官方原文+与MQ本质差异表5个工程维度+传送带vs图书馆书库类比；RF=3≠acks=all三副本都写——min.insync.replicas组合误解all=ISR中的所有官方原文+minISR 1/2/3三组合持久性对照表默认1形同虚设+保险柜钥匙类比+全夹十篇知识地图逐篇通读落表含排错/评审两条检索路径）+07/04 日志存储与高可用复制213→317行+104（段文件三件套.log/.index/.timeindex/.snapshot各自角色+稀疏索引查找路径flowchart段级二分→索引二分→≤4KB顺序扫描+复杂度公式+一章书类比；**HW截断丢数据KIP-101完整时序图**含HW落盘5秒快照滞后细节+断电日志分叉Scenario 2+leader epoch解法截断参照物从本地快照换成问现任Leader要epoch终点+unclean选举不保护的边界声明+接力赛交接表类比；机架感知broker.rack官方语义+min(RF,机架数)铺开业界口径显式归因+跨AZ落地判据+replica.selector.class/client.rack读侧就近；事故反查×2磁盘打满retention.bytes<segment.bytes组合误解活跃段不滚动5分钟检查间隔/unclean leader election丢数据KRaft动态开配置后最长等5分钟须手动kafka-leader-election.sh官方注记均症状→根因→第一动作）+07/06 KafkaStreams231→340行+109（**三档承载怎么选普通消费组/Streams/Flink**补全原二元表第三档三判据按序判定①状态跟不跟任务走普通消费组位移只记读到哪不记算到哪②状态复杂度GB级vs TB级跨源join③窗口语义grace够用vs完整watermark+框架税工程账自己拼事务vs processing.guarantee；新手三坑各配官方口径原文——状态本地化工作副本本地RocksDB/changelog保险恢复不是后台补先回放changelog再恢复处理恢复期=分区消费停滞lag尖刺+2.6+优先派给已追平实例与standby减震；repartition隐式产生改key算子触发自动重分区临时中转筐类比+官方三细节内部主题命名<app-id>-<operatorName>-<suffix>不保证跨版本稳定拓扑增删算子→名字漂移→孤儿主题/repartition主题retention=-1无限仅按repartition.purge.interval.ms默认30s清已消费记录/自保四动作Grouped/StreamJoined/Joined/Materialized显式命名+ensure.explicit.internal.resource.naming拒启+Reset Tool清理+磁盘监控；EOS语义边界官方定义句逐句转译保障圈=位移提交+状态更新+输出写入三者原子不把Kafka当外部系统反读即边界+保障圈内外Mermaid图+仓库到仓库保价类比+圈外出口逐个幂等化+自测追3问）+07/07 Connect与数据生态186→301行+115（offset存储机制账本在Kafka不在Connect机器签收登记本类比+三内部主题规格offsets多分区/config单分区/压实+副本+source定期提交possibly duplicated官方原话/sink flush阻塞到下游ack才推进位移——账本只保不丢默认不保不重+精确一次边界sink 0.11/source 3.3起且highly dependent on the connector+KIP-618仅distributed+KIP-875手动改位移口子须先stop；Converter与SMT分层官方定义两句对照independent of connectors关键短语+海关翻译vs贴标机类比+无Registry时JSON的schemas.enable开自描述冗余/关schemaless无护栏两难两者均无兼容性拦截+converter按连接器覆盖worker默认→同集群Avro/JSON共存；tasks.max与并行度官方原话may create fewer tasks上限是申请不是编制招聘类比+source上限=连接器切分数/sink上限=订阅主题总分区数Confluent口径归因+Debezium单线程读WAL加tasks.max不并行+双侧对照表；四个座次Connect/自写消费者/Streams/外部ETL分工判定决策图第一问=位移与恢复想不想托管+Registry真正价值一段失败时机的位移拦截时点前移到写入时/CI闸门+自测追3问）；三检与锚点终验全绿。**07 夹 10/10 深化完毕**
> - [x] 迭代70 第三十一批（25夹开荒收官10/10，10文件+750行纯增；实证口径=官方文档code.claude.com逐页标URL+本机CLI v2.1.306只读内省——WebFetch被拦改走web_reader/官方.md端点实取原文）：25/00 总览109→169行+60（问答式vs委托式官方分界plan mode只提议不动手/复杂任务plan防返工/探索委托子代理只让结论回来+切换判据连续纠正怎么做→退问答式机械点允许→交整任务+同一NPE两姿态对照；双端能力按端查不靠背——default统一叫Manual且manual为官方别名/VSCode扩展不读项目层settings起始模式/云端静默忽略bypass与dontAsk/Desktop bypass单独开关/dontAsk永不进Shift+Tab循环各端状态不互通；上下文当无限用每请求携带全量历史计费+auto-compact定义+/rename+/clear+/resume流程+新起点clear零成本+compact后项目根CLAUDE.md从磁盘重读重注入纯对话指令会丢+缓存寿命订阅1h/API 5min；十篇知识地图+初读/复用/复习三用法）+25/01 上下文工程80→151行+71（保姆手册坑——官方200行红线/多步流程分流skill与.claude/rules+doctor裁剪判据删模型能从代码库推出的留坑点理由与默认不同的约定与本仓条文编写纪律同构；**优先级记反——CLAUDE.md各层是拼接不是覆盖**官方原文All discovered files are concatenated越近启动位置越后读/用户项目层互不覆盖冲突时模型任选其一vs settings优先级栈本质区别口诀settings记谁赢CLAUDE.md记谁后读；临时指令误入——什么才配进四判据同一错误犯第二次等+临时指令三去处会话内/auto memory四类型分流/skill；深水改造对照为什么+判据+边界vs保姆清单Spring Boot事实条/mvn test禁令/提交前缀三例+候选规则判断树mermaid可推导→每会话需要→有判据）+25/02 权限模型99→163行+64（模式背旧——现行六档auto分类器审动作/dontAsk CI专用/Manual命名与manual别名解释本机help无default之谜+bypass三警告仅限隔离环境/prompt injection零防护/保护路径写入直接放行+defaultMode的auto与bypass项目与本地层不生效v2.1.257前曾任意层；分层合并记反——标量键优先级栈vs列表键跨层合并/deny任何层压过任何层allow/项目层allow等workspace trust而deny ask立即生效/dont ask again CLI落local；hooks当权限用——if过滤尽力而为官方硬allow deny用权限系统/超时不阻塞don't count on a stalled hook to act as a gate/路径错动作照跑v2.1.295 onFailure block反转/hook以全用户权限跑shell+反向事实exit 2优先于allow hook allow压不过deny ask门卫vs门锁类比；最小权限两张清单按项目6条additionalDirectories只给文件访问不加载配置/blockReadsOutsideWorkingDirectories全模式拦截/裸名deny移除上下文/Read(.env)任意深度/Write(path)永不匹配/.claudeignore无效/!取反同源生效/Bash deny+sandbox纵深+按任务4条CI dontAsk+allowedTools官方形态/不信任仓四件套setting-sources user+--bare+disableAllHooks/disabledMcpjsonServers/组合命令逐段匹配+权限起点决策树）+25/03 MCP与hooks114→228行+114（hooks退出码三档精确语义0=成功JSON生效/2=阻塞stderr为理由/其他=非阻塞错误动作放行三种记反死法exit1不拦/exit0≠批准saying silent doesn't approve it/JSON决策必须exit0否则连permissionDecision allow都被丢弃+PreToolUse四值allow/deny/ask/defer+旧值approve block已废弃映射+多hook优先级deny>defer>ask>allow+exit2逐事件差异表Stop=不许停继续干/PostToolUse=拦不了只反馈/PermissionRequest不认exit2只认JSON；MCP静默降级官方三情形tool search开会告知/关则doesn't report failed server connections/-p五次重连失败run continues without tools stdio不自动重连+三排错入口claude mcp list健康检查✔!/✘+/mcp面板与reconnect all+headless system/init的mcp_server_errors；hooks重活代价账matcher+if收窄免进程spawn/UserPromptSubmit默认30s stuck hook stalls the session/SessionEnd 1.5s总预算/prompt 30s agent 60s每次触发拉起最多50轮子代理+对策收窄+async:true+debug日志Hooks 31ms找慢hook+hooks事件全家桶选型表三用途拦截/注记/自动化×12事件×一句话判据+hook类型第二维度command/prompt/agent口诀；hooks与权限分工官方三条硬边界deny ask规则永远先行still evaluated regardless/if是best-effort硬allow deny用权限系统+权限先行决策链flowchart）+25/04 headless101→173行+72（输出三格式消费场景表text人眼/json单结果对象含result与session_id与total_cost_usd+json-schema→structured_output/stream-json逐行事件需verbose+末行result；headless权限必配三件套——v2.1.302+的-p默认Manual档需审批即被拒/allowedTools前缀匹配星号前空格语义/permission-mode dontAsk+auto+acceptEdits/permission-prompts none→permission_denials；会话ID三兄弟边界continue只接当前目录最近且v2.1.257+不接在跑会话/resume按ID跨项目可接jsonl路径/-n命名按名恢复/fork-session/no-session-persistence陷阱与30天cleanupPeriodDays清扫；进CI四要素输入/输出三层判据structured_output+退出码+system/init mcp_server_errors/权限白名单+dontAsk+仓内settings+bare确定性/预算max-budget-usd+后台10分钟等待上限+SIGTERM=143+PR审查机器人bash形态+批量重构编排形态+四要素决策flowchart）+25/05 实战剧本108→169行+61（剧本四要素目标可验收/上下文指针/边界与禁区/验证方式×缺失症状表+坏剧本vs好剧本逐要素改造对照+与01篇交接单04篇三闭包06篇派发三要素映射对齐+30秒自检四问；只写目标不写验证自认为完成机制+07篇宣称作废互锚菜谱类比；模板库不迭代反模式链条+迭代记录回写机制+skill与派发三要素两条升级通道+健康度指标最近迭代日期；剧本与CLAUDE.md重复——这条约定每个任务都成立吗三向分流稳定→规则/一次任务→剧本引用不复制/高频→skill+分流flowchart）+25/06 长任务105→169行+64（CLI自动检查点真实边界每回合prompt自动建点/保留最近100个/随会话保存/30天清理+官方Limitations三个不管Bash改动不追踪/子代理编辑不进点/非版本控制替代品→三层可恢复资产分工图检查点管代码秒级反悔/git管单元永久快照/落盘文件管任务语义+服务端Agent工程侧互锚那边自研检查点引擎这边只剩落盘任务语义；上下文将满硬撑——官方定性不是限额是接近auto-compact窗口信号+compact本身是大请求+打冷缓存两条经济账+先落盘再compact/保留指示写进CLAUDE.md/换任务clear别compact/rename配套/Summarize from here定向压缩+Autocompact is thrashing官方恢复四步；只记做到哪不记怎么验证——进度文件追加第五行复跑命令+最近结果+commit hash+恢复后信任建立抽查复跑最近2-3单元）+25/07 安全红线77→146行+69（密钥贴会话三层留存面实证——本地明文转录~/.claude/projects默认30天/服务端消费者默认30天开训练改进则5年商业30天+ZDR需资格/feedback等通道5年+占位符替代法+贴过即按泄露处理立刻轮换；allowlist滑坡三个断坡装置每条allow过三问/宽规则窄模式化/跨层合并不是覆盖所以审计逐层过；生产库当试验场——Desktop环境选择器四档Local/Cloud/SSH/WSL即隔离边界+环境隔离三判据数据可再生动作可逆授权边界跟环境走环境换权限档必换；个人安全红线清单数据出域/凭证面/破坏面/依赖面四类×做机制落点不做症状表+每周自查用法）+25/08 指尖操作86→168行+82（三层排错入口清单会话内doctor/debug/tasks/启动参数-d --debug [filter]--debug-file--verbose/shell层claude doctor--safe-mode--setting-sources--bare+safe-mode二分定位法全断→逐层合闸；记错端CLI/Desktop命令面差异表模式切换入口/bypass开关/dontAsk仅CLI+按端查文档判据+本机help是真源；compact突袭警告官方定性+三道感知线statusline常驻/verbose上下文计数/context体检+真正灾难是没落盘就压缩；Agent不听话系统化排错——不能还是不知道总分流图+四类症状×检查路径表上下文污染/规则未生效/工具受限/权限拦截+排错笔记复利）+25/09 多Agent与AgentTeams126→219行+93（什么都开子Agent——官方选型表主会话四场景vs子代理三场景+数量边界并发20/嵌套3层/description 15k告警+降本两档model haiku/fork复用prompt cache；任务书不自包含——子代理初始上下文五样清单看不到对话历史/已调skills/已读文件/auto memory+官方分工原则团队级规则靠CLAUDE.md自动到达任务级约束必须写进委托prompt+自包含四问检查单teams spawn prompt同理；无主从——官方原话同一文件必相互覆盖按文件所有权拆分+主从三件套文件所有权边界/共享任务清单+认领锁/TeammateIdle·TaskCreated·TaskCompleted退出码2质量门+lead固定不可转让+规模官方口径3-5队友/15任务3队友/每队友5-6任务；三档选型决策表任务规模/上下文体量/并行度三输入×三档对照+两票升档从低档起步+升降档信号含teams约7倍成本口径+全夹收官知识地图补全00篇只画到04补05-09五篇运行态对应表+收官三句话对账）；三检与锚点终验全绿。**25 夹 10/10 深化完毕**
> **★ 2026-10-24 全知识点补充战役（用户指令「全部都要补充，注意补充完成之后文档的整体结构、前后逻辑要合理」）**——落位表：已用全库 grep 排除迭代 27-60 已补项（多模态注入/记忆冲突消解/parent-child 切块/RRF/Nacos/tail sampling/MCP elicitation·roots/Self-RAG·CRAG/Agentic RAG 终止条件/LLMLingua 除外）。
> - [x] **批1｜05 夹机制精核四点**：05/09 流式 tool_call delta 跨 chunk 聚合与并行多路归属（现仅概念提及「arguments 分片到达」）；05/07 工具循环边界控制（轮次上限·递归深度·单次结果截断·错误回流，现仅一句「最大轮次不适合 checker」）；05/05 ChatMemory 三兄弟语义差（Message/Prompt/VectorStore 三种 Advisor，现只讲了 Message）；05/00 ChatOptions 全参矩阵与不可移植字段（与 01/05 分工：那边讲调参八旋钮，这边讲 Spring AI 装配面与供应商差异）
> - [x] **批2｜12 夹新攻击面**：12/02 记忆投毒与文档库投毒（持久化攻击面，全库 0 命中）；12/00 OWASP Agentic Security Initiative（ASI）Top 10 映射（现仅 LLM Top 10）；12/04 模型与依赖供应链安全（权重来源·LoRA 适配器·SBOM·依赖混淆）
> - [x] **批3｜15+11+16 深水**：15/00 上下文压缩三路线（LLMLingua token 级·结构化压缩·分层摘要，现只有「压缩」概念）；15/06 高级检索三件套（late interaction·稀疏-稠密混合·向量压缩·LanceDB，ColBERT/SPLADE/LanceDB 全库 0 命中）；15/10 轨迹评估（过程评估 vs 结果评估）；11/07 限流配额三算法（令牌桶/漏桶/滑动窗口，现令牌桶 0 命中）；11/08 成本异常检测与预算硬闸；11/00 策略下发一致性（版本化·灰度·回滚）；16/00 RAGAS 四指标落地 + 轨迹评估
> - [x] **批4｜知识空白与支撑夹**：代码 Agent 工程化（仓库级改码·SWE-bench 闭环，全库 0 命中，落 22/11）；DSPy 声明式优化（落 18/03）；视频理解（落 05/16，标注非 Spring AI 原生）；MoE 与稀疏激活（落 20/01）；结构化并发（落 02 夹）；logit_bias + seed 可复现性（落 01/05）；23 夹 API 基准扩展（3 篇 682 行，与 ground truth 定位不符）；10/03 生成式 UI 补 AG-UI；24/01 codex-harness 子夹补强（5 篇 695 行低于规范）
> - [x] **批5｜结构收口（对应用户「整体结构、前后逻辑合理」）**：给 05/11/12/15/16/01/02/23 八个无导航大夹的首篇补「本夹知识地图」小节（一句话学什么 + 卡住跳哪节 + 已深化篇的深水小节号），与 04/06/07/25 已有地图同构；同步各篇首定位块的范围描述与新增小节的互锚
> - [x] **批6｜vibe coding 实战方法论（2026-10-24 用户追加指令，用户判定「非常非常重要」）**：25 夹新增第 11 篇（编号 10）「vibe coding 实战方法论：真实工程场景怎么用好 Agent」——三路调研（官方能力面 code.claude.com 逐页标 URL + 本机 CLI v2.1.306；方法论与实证 METR/DORA/StackOverflow/Veracode/Spracklen；真实场景 34 行矩阵）→ 六类核心场景 + 八类高频场景 + 长程任务三文件 + 人机分工/信任阶梯/AI 评审六步 + 术语澄清（Karpathy 原意 vs Willison vibe engineering）+ 实证数字表与争议读法 + 跨工具能力对照；配套更新 25/00 地图、25/05 与 25/09 互锚、README

> - [x] **批7｜14-TraceId 五薄篇**（00/01/07/09/10，均 <250 行）：零代码长出 traceId 的装配机制 + 三个「以为有其实没有」；ID 生成与 span 树读法/断链重接；每服务最小一致集 + 六个断链接缝 + 多语言边界；trace 五种用法 + 告警规则 + 三本账；验收清单 + 三项故障演练 + 全夹知识地图
> - [x] **批8｜19-AI治理七篇**（341-627 行）：NIST 四功能可执行证据 + 三法域映射；卡片数据资产化与 CI 校验；GDPR/PIPL 条款映射 + 偏见指标；三地 AIGC 标识义务 + 水印鲁棒性；备案材料与变更触发；资产五类模型 + 影子发现；SLA 三层 + 合同清单 + 赔付举证
> - [x] **批9｜18-调优七篇**（除 03）：症状四域判别信号 + 归因六步；四类事件处置卡 + 告警设计；健康基线 + 五环节阈值；工具 schema/粒度/返回值；并行工具与失败语义；L0-L4 阶梯与帕累托；病历卡与三处方；八篇知识地图
> - [x] **批10｜17-测试策略 4 篇 + 21-架构决策 3 篇**：Mock ChatModel 三方式/真模型判据/四层金字塔/混沌故障面；ADR 深水与推翻条件/Golden Path 与采纳度量/分支与 PR 与 CI
> - [x] **批11｜22 前沿五薄篇**（00/07/08/12/13）：Agentic 架构/A2A v1.0/边缘端云/Skills 能力包/工具自组织，统一补到工程可操作态
> - [x] **批12a｜新夹基础篇（迭代73）**：26 基础 6 篇（00/03/05/06/07/08）+ 27 基础 6 篇（00/06/07/08/09/10）+ 28 全 6 篇；24 夹 02/03 子夹复检并补齐（8 篇转译小节 + 03/08 补图 + 02/08 节号）
> - [x] **批12b｜新夹进阶篇（迭代74）**：26 剩余 15 篇全部深化（09/10/11/12/13/14/15/17/18 进阶九篇 + 19/20/21/22/23/24/25 源码深读七篇，其中 02 篇补事件收尾边界）；27 剩余 7 篇（11/12/13/14/15/19/20）——进阶篇全部落到量化账
> - [x] **批13a｜散篇第一轮（迭代73）**：05 夹 01/03/09/12/13/14/15/16 复检（8 篇 +632 行，含 8 处实证纠偏）；11 夹 17-21 五篇（+435 行）；12 夹 00/01/03/05/07/08（+481 行）；OWASP 口径已统一为 LLM Top 10 (2025) + ASI (2026)
> - [x] **批13b｜散篇第二轮（迭代74）**：01/01、01/03、02/00、02/01、10/00-02、20/02 复检（8 篇 +649 行，含 record 反序列化、GPU/K8s 等多处实证纠偏）；顺带全库「表格截断残片 + 顶层节号重复/倒序」体检并修完（27/03、27/05、25/01-03、07/05、07/08，复检 0 处）
> - [x] **批14｜全库配图达标（迭代75）**：终局体检发现 45 篇只有 0~1 张 Mermaid 图（硬规则 ≥2）——四路补齐 45 篇共 53 张（04/06 夹 18 篇、09/13/14 夹 8 篇、22/23/24 夹 8 篇、25/28 夹 11 篇），全部纯插入、每张配读图引导；全库 344 篇现均 ≥2 图（1385 块），并用 mermaid 11.13.0 实际解析验证新增图块全部通过
> - **结构纪律**：新小节插入必查节号连续并同步文内引用；与既有内容只锚不重讲；篇首定位块与夹总览知识地图同步更新；每批三检全绿后提交。
>
> - [x] 迭代71 第三十二批（全知识点补充战役第一批，用户指令「还有没有什么可以深化的地方」→「全部都要补充」→ 追加「vibe coding 实操」；35 文件 + 约 3800 行净增，含新建 4 篇）：**05夹机制精核四点**——05/09 §3.3 delta 聚合完整机制（★实证推翻常识：ChunkMerger.mergeDeltas **不读协议 index** 而按 id 切桶、sources 硬断言「no more than one tool call per message currently supported」→ 并行工具 index 交织会参数串位，绕开手段 parallelToolCalls(false)；四类聚合失败形态+三观测点+AggregationGuard 骨架）+05/07 §10 工具循环边界（★源码实证框架**不设轮次上限**：同步 do-while/流式递归/常量零命中；conversationHistoryEnabled 默认 true → 消息数 k+2(N−1)、prompt 二次增长；四类边界落点表+RoundGuard 骨架+优雅收口=合成 ToolResponseMessage+returnDirect）+05/05 §2.3 记忆 Advisor 三形态（Message 窗口/VectorStore 语义/**PromptChatMemoryAdvisor 2.0 已移除实证→第三种按自研讲**；八维对照+四类混用陷阱）+05/00 §6.6 ChatOptions 全参矩阵（类型层次/四种设置时机/combineWith 标量覆盖与 stopSequences 追加/不可移植字段；★实证修正原文：options(...) 是**整体替换** defaultOptions 不是属性合并）+**12夹新攻击面**——12/02 §3 记忆投毒与文档库投毒（攻击链三通道五层防御+清除五步；MINJA/PoisonedRAG）+12/00 §10 OWASP ASI Top 10（官方 PDF 逐条核对+三栏映射；顺手修正 LLM Top 10 旧编号 LLM03/LLM08→2025 版 LLM04/LLM03）+12/04 §6 模型与依赖供应链（四类风险+签名/哈希判据）+**15夹深水三点**——15/00 §4.4 压缩三路线（LLMLingua token 级/结构化/摘要+压缩与 Prompt Cache 成本不等式）+15/06 §1.5+§5.1-5.2 向量压缩谱系与融合量纲（RRF k=60/加权需归一化/源码骨架 javac 通过）+15/10 §3.4 轨迹评估（七指标+四象限+三层管道）+**11夹深水三点**——11/07 §5.3-5.4 限流三算法与分布式原子性（★bucket4j 方法名 **refillGreedy** 非 refillGreedily，Maven Central 拉包 javap 实证；RPM/TPM/并发三维+降级阶梯）+11/08 §4.3-4.4 预算硬闸与 EWMA 成本异常检测+11/00 §3.7 策略下发一致性（生命周期状态机+ACK 收敛+双槽回滚）+**16夹**——16/00 §3.2-3.6 RAGAS 四指标精确口径与四象限判读（docs.ragas.io 逐条核对+自建基线五步）+16/01 §6.1-6.6 裁判三道防线（证据核验/抗注入/方差门禁+成本模型）+**23夹**——新增 03 ChatClient 与消息 API 基准 + 04 模型媒体与 RAG API 基准（★javap 推翻多个常见类名：**Media.Format 非 MediaFormat、TextToSpeechModel 非 AudioSpeechModel、EvaluationResult 不存在、SearchRequest.SimilarityThreshold 不存在**）+**24夹 01-codex-harness 补强**（02/03/04 补到 ≥6000 字符+新增 05 纵向合成与一条消息完整旅程 14504 字符）+**知识空白**——22/11 §4 代码 Agent 仓库级改码闭环（四步+定位四路+补丁三形态+SWE-bench Pro 三分片+JGit/JUnit Launcher/JavaParser）+18/03 §5 DSPy 声明式优化边界（signature/module/optimizer+Java 无对应实证+最小枚举评测循环）+05/16 §7 视频理解三条工程路线（★Media.Format 有 VIDEO_* 但**无 VideoModel**，视频传入不触发理解；Gemini 258 token/帧）+20/01 §4 MoE 容量账（★两处实证修正：vLLM **无 capacity-factor 参数**属 Megatron/NeMo；**KV Cache 按全部注意力层算**不随激活专家缩小）+02/02 §10 结构化并发与 ScopedValue（★JEP 状态实测：JDK21 预览、JDK25 结构化并发 JEP505 仍预览、ScopedValue JEP506 转正；ShutdownOnFailure 只保留首个失败）+01/05 §4 seed 与 logit_bias（★OpenAI 已把 **seed 标为 deprecated beta**；19.7% 幻觉包互锚）+10/03 §5 AG-UI 1.0（★**31 个事件类型逐条从 @ag-ui/core 1.0.3 枚举核对**；无独立审批事件，用 RUN_FINISHED outcome=interrupt）+**结构收口**——05/11/12/15/16/01/02/23 八夹首篇补「全夹知识地图」四列表（篇/一句话学什么/卡住先跳/深水区）+**vibe coding 新篇（用户判定「非常非常重要」）——25/10 976 行**：术语澄清（Karpathy 原意 throwaway weekend projects vs Willison vibe engineering）+六类核心场景（功能开发/旧项目改造/Bug/文档/重构/长程任务）+十一类高频场景（评审/测试补写/依赖升级/上手/事故/POC/数据修复/Schema 迁移/IaC/性能/契约联动）+长程任务三文件与恢复五步+人机分工 12 行+信任阶梯+AI 评审六步+反模式 24 条+实证与争议 13 行数字表（METR +19% vs 主观快20%/DORA 两年反转/SO 84%用29%信/Veracode 45%安全失败/Spracklen 19.7% 幻觉包/Anthropic 学习 50% vs 67%）+跨工具能力对照；三检与引用健康全绿。
> - [x] 迭代72 第三十三批（主线夹深度补全第二批，用户「还有没有未完成的任务」续做；32 文件 + 约 2650 行净增）：**14-TraceId 五薄篇 +460**（00 §0.5 零代码长出 traceId 四段装配链——★实证：Boot 4.1 关联段已从 `logging.pattern.level` 独立到 `logging.pattern.correlation`，默认 `%correlationId` 渲染 `[traceId-spanId]`，应用名独立方括号；01 §1.6-1.8 ID 生成校验+三类接缝+span link+四步读树——★修正「根 spanId 是 traceId 前 16 位」旧口径，实为**后 16 位低 64 位**；07 最小一致集 9 项+采样一致性+跨语言三要求+六断链接缝；09 五种用法+四条告警规则+三本账；10 验收清单+三项故障演练+11 篇知识地图）+**19-AI治理七篇 +565**（NIST 四功能可勾选证据包+L1-L3 成熟度+最小落地集+三法域映射；卡片机器可读契约+SHA-256 绑定+六类过期信号+五段 CI；★GDPR 16 条/PIPL 12 条逐条工程动作+DP/EO/DIR 公式与 0.80 规则；三地 AIGC 标识义务矩阵+统一注入点+水印鲁棒性四攻击；备案十项材料+四类变更触发+12 字段报送映射；五类资产模型+四类影子发现+下线八域清理；五项 SLI 公式+十类合同红旗+DPA 逐项+赔付七步；**顺手修正 6 处法规编号与时效错误**）+**18-调优七篇 +516**（四域症状信号+15 行速查表+六步归因卡；效果告警六字段+完整事件时间线+三资产验收；MAD 滚动基线+三份体检资产+三周校准；工具粒度决策+返回 token 预算账+六类上线探针；部分成功信封+四档处置+工具生命周期账本；L0-L4 准入退出总表+帕累托+可逆分级 RTO；病历卡模板+通用归因树+治愈四判据+八篇知识地图；**顺手修复 07 篇全篇引用系统性错位一篇**）+**17/21 七篇 +627**（三种 Mock 取舍+四类不可控源注入+StepVerifier 五动作+测行为 vs 测实现判定；真模型协议形状选样+四类替身谱系+隔离三层；投入体检五信号+工时折算+偏离退出；实验档案十二字段+爆炸半径量化+实验优先级公式；ADR 六字段深水+两道三问闸门+三向链接+团队落地七项；Golden Path 九件套+三率口径+五种 enables；PR 大小四判据+流水线时长预算+检查单三级裁剪；★实证：本地无 MockChatModel/FakeChatModel 实现 jar，BOM 有 spring-ai-test 未下载，按铁律 0 标注；★修复 17/00 流式示例未定义方法（照抄编译不过）与 21/00 重复 §7.4）+**22 夹两薄篇 +273**（A2A v1.0 八状态生命周期+三种传输绑定+AgentCard 六块契约+JWS 验签四步+四档错误语义+三形态身份+与 MCP 判据+Java SDK 接入——★修正「A2A 无官方 Java SDK」过时结论，a2aproject/a2a-java 存在但本地无 jar 标引入后 javap；边缘量化五档表+格式敏感金标准六步+恢复对账状态机+更新风暴五级暂停+部署三件套滚动顺序+权威源租约与 fencing——★修正带宽算术 38→46MB/s）+**顺手修正 13/06 的 Boot 3 日志口径五处**（关联键/格式/总结表/适用场景，与 14/00 §0.5 对齐）；三检与引用健康全绿。
> - [x] 迭代73 第三十四批（新夹基础篇第二轮 + 散篇第一轮，用户「还有没有未完成的任务」续做；47 文件 +3471 行）：**26 基础 6 篇 +459**（00 与 Python 版同宗不同实现+三方定位+四条阅读路线；03 主循环五步落点+七条终止路径+Model/Formatter 规格；05 中间件注册降序稳定排序+五钩子可干预矩阵+三问判据；06 工具白名单与权限规则两道门+三类 HITL 入口+恢复载荷七项校验；07 快照边界六项+五个保存时机+ConflictPolicy 三值；08 三种 LocalFsMode 路径边界——★实证纠偏十条：DONT_ASK 只降级兜底 ASK / BYPASS 非无条件放行 / 默认不启用引擎 / ACCEPT_EDITS 未读 workingDirectories / 危险路径保护未自动接线 / 建议规则不持久化 / stopOnReject 无消费点 / curIter 不写 / maxIters 两个默认值 / ROOTED 越界路径静默重锚）+**27 基础 6 篇 +531**（模块稳定/beta 双轨 BOM+四圈模块地图+七维定位表；解析器族契约+Result 剥壳+异常族谱；三类加载器+七种切分器+`maxSegmentsPerBatch=2048`/`maxRetries=2`+随机 ID 非幂等三解；QueryTransformer/Router 契约+`FallbackStrategy` 三值；适配层三层覆盖+能力矩阵证据等级；自动配置 8 个模型 Bean+RAG 条件 Bean+多模型命名冲突——★修正 FileSystem/ClassPath loader 重载数、document parser 属 beta、`Map` 属 schemaNotRequired、FallbackStrategy 三值，并修复迭代24 合并遗留的表行截断与缺号）+**28 全 6 篇 +449**（契约三层含义+五客户端定位；类型级/方法级继承规则+多值语义+URI 严格编码；Optional/204/非2xx 三层语义+CompletableFuture 适配边界；失败阶段三族+ErrorHandler 三个投放点+重试算子顺序账；分组配置器 API+按组键全集+order 总表；熔断舱壁+指标与 span+契约演进——★修正六处：无 @HttpExchange 方法调用期才抛 / 双 @RequestBody 静默覆盖 / CompletableFuture 可用但不推荐 / `getHeaders()` vs `getResponseHeaders()` / `spring.http.clients` 复数 / transientErrors 语义）+**24 夹 02/03 子夹合规补齐 +约 250**（02 子夹 8 篇各增独立「转译到 Spring AI / Java 生态」小节+03/08 补两张决策图+02/08 重复 8.7 节号理顺——★修正 MCP client starter 无 webflux 变体的旧断言与 `SmartInitializingSingleton` 拼写）+**11 夹 17-21 +435**（契约漂移三形态+金丝雀探针成本账+重试放大算术；四家 IM 验签对照+body 单次消费重放+去重窗口成本账；五级降级链+备侧容量公式+多活 RTO 取舍；弃用时钟算术+兼容性判定矩阵+契约测试门禁；CVE 可达性分诊+升级批次与 Spring Boot 六类破坏点——★修正 18 篇验签先于读 body 的必然二次读失败，改为缓存原始字节重放+handshake 出口）+**12 夹 6 篇 +481**（注入载体边界扩展+主分类判据；分类器基准率效应 1% 场景精确率 15.4%+两层残余风险 4%/10%/20%；七类下游编码台账+Markdown 图片回连；OAuth 2.1 六处硬化+DPoP vs mTLS vs SPIFFE+委托链四道闸；跨信任边界密级单调性+TLP 2.0；ASR 零漏网置信上界 0/40=8.76% 与 Wilson 区间+CI 停止规则——★修正多处失效锚点、`ToolCallback.call(String)` 缺实现、攻击分类按错误前缀归零）+**05 夹 8 篇 +632**（执行链惰性+响应规格一次性+Builder 合并语义+timeout 60s；DefaultAroundAdvisorChain 单类双队列+流式 after 只在 finishReason 帧一次+同 Order 稳定排序；流式冷流一次性+三出口差异+两条 Context 不可互写；Rerank 接缝+TokenTextSplitter 八参数；批量嵌入按位置对齐+post-filter 召回陷阱；回填一致性+先灌后建索引+回切 Runbook；Wilson 区间与 McNemar；音频仅 byte[]+`mimeType.contains("mp3")` 陷阱——★修正 8 处实证错误含 `minChunkSizeChars` 真实语义与 `maxNumChunks` 尾块行为）；三检与引用健康全绿（344 文件 / 1329 Mermaid 块）。
> - [x] 迭代74 第三十五批（新夹进阶篇 + 散篇第二轮，全知识点补充战役收官；39 文件 +2701 行）：**26 进阶九篇 +656**（09 压缩预算 `T=W−20k`/`K=min(8k,max(2k,usable×0.25))`+记忆时间成本账+WorkspaceContext 8000 预算；10 `MAX_SPAWN_DEPTH=3`/`MAX_TIMEOUT_SECONDS=600`+容量 `F×S×s≤Q×0.7`+委派成本 2.2×算例；11 沙箱池内存 `N×(limit+O)`+技能目录 token 预算+Canary 稳定哈希；12 规划期望成本 `C_plan<(P0−P1)×C_rework`+任务清单四指标；13 Little 定律 `L=λ×W`+副本数公式+会话串行延迟 `(n−1)×W`+灰度稳定哈希；14 三方加权评分 4.00/3.60/3.45+六项上线门槛+TCO 204 万/年算例；15 拆分四信号评分+远程委派延迟账+配置版本原子性；17 纵深残余风险 `R=R0×Π(1−cᵢ)`+审计容量 95GB/年+注入面收敛 92%；18 token 成本归因+停机预算+SLO 错误预算——★修正五处：快照实现分层口径（OSS 未实证）/Docker 链式返回类型编译错/技能目录默认 exposeAllMetadata=true/**Nacos 扩展本地只有 pom 无 jar 降级概念代码**/sessionRetentionDays 默认 180）+**26 源码深读七篇 +647**（20 七条终局+五事件通道+四中断检查点+双善后路径；21 权限闸在执行器前+参数注入优先级+五层装饰嵌套方向；22 五钩子运行序+`next` 四种用法+异常四条路径；23 11 个持久化字段+Msg 多态契约+原子写+`APPEND_MERGE` 真实合并范围；24 条件装配最多 17 个+压缩阈值三边界+摘要失败仍替换前缀；25 模式判据/反例/代价表+组合冲突矩阵；19 落地账本——★修正七处含 **AgentEndEvent 错误/取消路径发不出去**、curIter 不能当断点游标、truncateArgs 默认未开、行号校正）+**02 篇事件收尾边界补注**（本会话补：成功看 AgentResultEvent、失败看 onError）+**27 进阶七篇 +579**（11 MCP 默认值全表+延迟拆账 53ms+健康检查 2880 ping/天+工具 schema 7200 token/请求；12 五拓扑成本公式+supervisor 默认 10 次+默认虚拟线程执行器；13 会话 600KB→1 万会话 6GB+Debate≈maxRounds×n；14 指标序列数公式+守卫最坏 3 次模型调用+三刹车；15 升级 30~38 人日/年+双权重重排对照；19 成本 $54→$36+预算准入+SLO 43m12s+燃烧率；20 样本量 `n≈16p(1−p)/δ²`+微调三门槛+飞轮转速——★修正十二处含三处历史合并表行截断残片、`autoHealthCheck(Interval)` 不存在、`McpApplicationErrorException` 继承链、supervisor 上限 +1）+**01/02 四篇 +293**（Embedding 三尺度数值对照+中英 token 比+批处理真行为+阈值两线标定；Prompt Few-shot 选择策略+CoT vs 推理模型+三种失败模式+六档预算优先级；Record 规范构造器四条硬规则+嵌套模式+Jackson 真实机制+JPA 边界+运行时形态；Sealed permits 六种报错+case null 支配规则+包级可见性陷阱+JSON 落地清单——★修正八处含 **record 反序列化不需要 -parameters**、Embedding options 层存在但已废弃、sealed switch 末尾 default 关闭穷举）+**10/20 四篇 +356**（10 四段渲染成本+组件边界三问+RSC 四判据+并发渲染；状态作用域四问+增量合并+memo 测量优先+URL 单一真相；SSE 协议边界 CRLF/多行 data/id/retry+背压三档丢弃策略+取消收尾；20/02 **+158 补到可操作态**：`nvidia.com/gpu` 硬语义+节点池污点+MIG/时间片/MPS+KV Cache 容量账+HPA 五条结构约束+PD 分离官方“DOES NOT IMPROVE THROUGHPUT”+三探针分工+DCGM/vLLM/Micrometer 三层——★修正十二处含「批利用率」非官方指标、CronJob 切 Deployment 权重不成立）+**全库排版体检**（新增「未闭合表格行」与「顶层节号重复/倒序」两项检查：修 27/03、27/05 两处合并截断残片与 25/01-03、07/05、07/08 五处节号问题，复检 0 处）；三检与引用健康全绿（344 文件 / 1334 Mermaid 块）。**全知识点补充战役 13 批全部收官**。
> - [x] 迭代75 第三十六批（全库配图达标，45 文件 +1060 行纯新增）：终局体检按「每篇 ≥2 张 Mermaid」硬规则扫描，发现 45 篇只有 0~1 图（04 夹 9、06 夹 9、25 夹 6、09 夹 5、23 夹 5、28 夹 5、14 夹 2、22 夹 2、13 夹 1、24 夹 1），四路补齐 53 张——**04/06 夹 18 篇**（21 张：`Mono.just` 与 `flatMap` 的断点差异、zip 三态结局决策树、zipWhen 后路不执行时序、merge 交错 vs concat 排队、combineLatest 滚动配对时刻、buffer vs window 产物层次、timeout 计时器重置状态机、subscribeOn vs publishOn 双泳道、冷热流第二订阅者语义、Context 双向数据流、五种结构选型树、GEO 底层 ZSet 数据流、Pub/Sub 断线消息去向、两步去重竞态与 Lua 时间窗、缓存旧值复活时序、限流三算法分叉、K/E 频道映射、实体链与索引链分居、批量三档省哪一段、EVALSHA→NOSCRIPT→EVAL 降级链）+**09/13/14 夹 8 篇**（条件装配两种结局时序、配置绑定双入口分流、启动四段条件求值时序、校验双闸门判定树、observe 异常路径时序、traceparent 跨服务传播时序、WebFilter 顺序与订阅时机、SSE 事件三分派与心跳）+**22/23/24 夹 8 篇**（Skills 装载三分支、GeneratedTool 四态生命周期、Advisor 继承结构 classDiagram、MCP 发现与调用双图、Tool 扩展点选型、「装配→call→entity」时序、VectorStore 双继承结构、24 夹手册五条哲学→Java 落点映射+四痛点分流决策图）+**25/28 夹 11 篇**（上下文状态迁移、settings 四问合并判定、headless 续做路径、剧本生命周期、密钥四道防线、诊断分层决策树、代理调用全链时序、返回类型五问、异常三族分诊、配置器 order 覆盖时序、症状排除树）；全部纯插入并带读图引导，用 mermaid 11.13.0 实际解析验证新增块全部通过；全库 344 篇均 ≥2 图（1385 块），三检与引用健康全绿。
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
| F1 | 实践驱动补缺：用户按 README 路线实践项目 04/05，暴露的跑不通/不够细/缺验证是最真实缺口来源 | 用户实践开始 | ✅ |
| F2 | 深度质量审计：新增批次的字数达标率 / 代码可编译抽检 / 死链 / 适用不适用齐备度 | 下一批文档任务时 | ✅ |
| F3 | 时效锚点维护：EU AI Act 执法细则、MCP 规范演进、Spring AI/Boot 升级后 javap 基线重跑、国内 AIGC 标识执法案例 | 季度性 / 用户要求 | ✅ |
| F4 | P3 候选（评测集扩增 / 教程层混沌工程 / WebRTC）——不主动做 | 用户实践中真需要 | ✅ |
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
| 03-MCP工具网关 | 10 | ✅ 现行全规则整改收官（2026-11-04，10 篇全过：归档口径一级平铺 / 全景三图 4 篇开工篇 + 04 总览口径 / ★三态 / boundedElastic 纪律 / ADR 裁定回改兑现 / 结构 0 发现 + parse 41 块全 OK + 死链 0） | — |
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
| 2026-11-04 | **教程 MCP 架构师级补全**（05/10 + 05/11 两篇 11 处补节，+412 行） | 报文/握手/协商、OAuth 授权流时序、连接健康（ping/keepAlive 不对称/重连）、裸 SDK 直用（路径 D）、Completions 与 Sampling/Elicitation 反向能力、本地验证三招（/tmp 端到端实测：curl 三连/stdio 管道/负路径 8 项实测形态）、部署三问（会话亲和/保活协同/WebMvc-WebFlux 选型）；实证修订两处旧断言（webmvc starter 真实存在、参数校验失败归 isError）；三检全绿（结构 0/审计 0/parse 24 块全过）+ 引用零死链 |
| 2026-11-04 | **教程 MCP 客户端企业级对接 + 全链路闭环**（用户指令"client端怎么对接服务端、整个逻辑形成闭环"；05/10 新增 §3.7 六小节 + §7.3 实测修订 + §10 闭环地图，05/11 镜像锚点，两篇 +167 行） | 端到端实测（WebFlux 服务端 + 客户端双连接工程跑通）：失败语义二态表（initialized=true 启动失败实测 exit 1 / false 首调补握手 + 手动 initialize() 自愈无需重启）、McpToolFilter 双层清单实测（协议层不变/Provider 层收缩）、动态变更五角色事件链（emitter→event→invalidateCache）、多服务端冲突消解实测（alt_1_echo——推翻"连接名前缀"旧断言，字节码反编译 + noPrefix() 逃生门）、McpClientCustomizer 凭证注入；§10 新增全链路闭环时序图 + 九环节导航表（协议→服务端→客户端→安全→观测→网关→项目 03/08）；05/11 §3.5 尾镜像锚点 + §7 webmvc 残留断言清零；CLAUDE.md 新增客户端基线条目并修正坐标条目旧断言；三检全绿（结构 0 新增/审计通过/parse 27 块全过）+ 引用零死链 |
| 2026-11-04 | **项目 03-MCP工具网关 全项目步骤流整改收官**（10 篇逐篇提交，插队完成；实证先行——端到端实测两批：坏 stdio 下游启动韧性二态 / 池化语义） | 00 立项篇按 05 样板重写（演进路线 v1-v6 全篇覆盖/术语表/归档口径目录树/教学替身形态）；01-03 开工篇全景三图落地 + 步骤流 ★ 三态补齐；实证修正六处真实缺陷（v2/v3/v5 Controller 丢失 boundedElastic 阻塞 EventLoop、跨类签名错位四处、04 复盘状态机与 02 终态矛盾、幽灵组件 ObservationConfig）；08 总集编号裁定回改兑现（02 篇 03-07a / 06 篇 03-16/03-16a）；归档口径：service/ 七层子域包拆平 + record 内嵌生产者 + AgentAuthService→AgentAuthenticator；中文序数标题数字化（07/08/09）；新增 ADR 级实证结论：多 Server 池 initialized=false 韧性语义（坏下游不连累网关启动）；终检全绿：结构 0/审计通过/parse 41 块/死链 0 |
