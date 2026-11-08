# 项目 00：智能客服系统 — 09-ADR 架构决策记录

> **定位**：把项目 00 从 00 到 08 的全部架构决策收束成**决策资产总集**——12 条 ADR（ADR-1 ~ ADR-12），每条含决策上下文 / 备选方案（≥2）/ 取舍理由 / 后果与可回滚性。这是项目的「决策 DNA」：几个月后改架构时，能知道「当时为什么这么定」、哪些决策还活着、哪些该被重评。**本文不引入新功能，只做决策的体系化沉淀与复盘**。读者画像：想复盘本项目每个关键决策「为什么」的读者，以及学习 ADR 写法范式的架构师。前置阅读：[00-需求分析与架构设计]、[05-核心代码讲解]。
>
> 「遇到阻塞？→ [教程 21-架构决策与工程方法论/00-ADR架构决策记录]（ADR 通用方法论与模板）」
> **铁律 0**：涉及 Spring AI 2.0 API 的决策均以 [教程 23-SpringAI2-API基准] 与本地 jar `javap` 实证为准。
> **落地形态备注（读全部 ADR 前必读）**：本项目实践采用**单工程学习态**（[00 §7]）——全部代码在**一个包 `demo.demo`** 内：启动类 `ApplicationDemo00` 放包根、**单应用、端口 8081、单 profile `demo00`**（`application-demo00.yaml`，profile 名与文件名逐字自洽）、REST 路由统一前缀 `/demo00/**`；包内传统分层 `controller/` + `service/` + `config/`（另按需 `tool/`、`rag/`、`model/` 专属子包），`@RestController` 类一律命名 `XxxController`，**service 单实现直接写真实业务类、不建 interface+impl**。本项目从最小 Demo 到数据飞轮始终是单体单模块，**无"服务间调用"叙述**——个别 ADR 备选中出现的"独立服务/独立部署"均为**生产态演进蓝图**（如 ADR-4 的"记忆读写下沉独立服务"），学习态一律落在本包内。**学习态 vs 生产态对照**：凡决策涉及 Redis / PGVector / MySQL 等真实中间件处，学习态一律**内存实现先行**（零中间件跑通链路），生产态才换真实组件（需在 pom.xml 添加依赖，完整对照见各条详解的「落地形态」行）。ADR 的决策逻辑（上下文/备选/取舍）在两种形态下完全一致，差异只在物理承载——每条详解不再逐条重复此总则。


## 1. 为什么需要 ADR

| 情形 | 走向 |
|---|---|
| 没有 ADR | 3 个月后改架构："当时为什么选 PGVector？"——翻多篇文档拼答案，或推倒重来 / 重复踩坑 |
| 有 ADR | 一条决策 = 上下文 + 备选 + 取舍 + 回滚；改动前先查约束，决策可演进可回滚 |

本项目从最小 Demo 到数据飞轮共 6 个迭代（01-08），每一次「选 A 不选 B」都是一次架构决策。ADR 三问（每条决策必须能回答）：**当时面对什么问题**（上下文）、**还有什么别的路**（备选）、**为什么这条路在当时最优**（取舍）。ADR 三要素：**上下文**（当时的问题与约束）、**决策**（选了什么）、**后果**（代价与如何回滚）。

### 1.1 本节核对（为什么需要 ADR）

- "3 个月后改架构"的论断可执行：§2 总索引 12 条均含上下文/备选/取舍三要素（§2.1 核对项 2），§5 决策纪律给出复审触发时机。

## 2. ADR 总索引（12 条）

| # | 决策 | 落地迭代 | 领域 | 状态 |
|---|------|---------|------|------|
| ADR-1 | WebFlux + SSE 而非 MVC + WebSocket | 00/01 | 通道选型 | ✅ 采纳 |
| ADR-2 | PGVector 而非独立向量数据库 | 00/03 | 通道选型 | ✅ 采纳（学习态=进程内检索，生产态=PGVector） |
| ADR-3 | 能力经 Advisor 组装，业务代码不感知 | 02/03/04 | 组装与记忆 | ✅ 采纳 |
| ADR-4 | 记忆持久化自研 `ChatMemoryRepository` 实现 | 04 | 组装与记忆 | ✅ 采纳（学习态=InMemory 仓库，生产态=自研 Redis 仓库） |
| ADR-5 | 意图三级分流前置（记忆链/完整链/无记忆辅助链三链分流） | 06 | 对话深化 | ✅ 采纳 |
| ADR-6 | 槽位状态外置独立存储，不进 ChatMemory | 06 | 对话深化 | ✅ 采纳（学习态=内存 Map，生产态=Redis） |
| ADR-7 | 长会话压缩用自研完整 ChatMemory（滚动摘要） | 06 | 组装与记忆 | ✅ 采纳 |
| ADR-8 | HITL 落点选 `ToolCallback` 包装层，非 Advisor | 07 | 人机与进化 | ✅ 采纳 |
| ADR-9 | 审批挂起-恢复模式，EventLoop 零占用 | 07 | 人机与进化 | ✅ 采纳 |
| ADR-10 | 转人工双信号置信度（意图 + 自评估） | 07 | 人机与进化 | ✅ 采纳 |
| ADR-11 | 评估用官方 Evaluator + 企业自持金标 | 08 | 人机与进化 | ✅ 采纳 |
| ADR-12 | Prompt 版本化 + 哈希灰度分流 | 08 | 人机与进化 | ✅ 采纳 |

> 状态只有三种：✅ 采纳 / 🔄 被取代（须注明被哪条取代）/ ⛔ 已回滚。决策被推翻时**新增 ADR 记录原因，不删旧 ADR**。
> 四个领域为并列分类、无先后关系，计数合计 12（2+3+2+5），覆盖全部 ADR；领域划分与 §6 总结的四类口径一致。

### 2.1 本节核对（ADR 总览完整性）

| # | 核对项 | PASS 判据 |
|---|--------|----------|
| 1 | 12 条 ADR 与 §4 映射表、§3 详解 | 每条 ADR 在"决策与迭代映射"中有落点、在 §3 分类详解中有条目，无孤儿决策、无索引/详解条数不一致 |
| 2 | 字段完整性 | 每条 ADR 含上下文/备选方案/取舍理由/可回滚性四件套（缺一即不合格） |
| 3 | 状态口径 | 状态只有 ✅ 采纳 / 🔄 被取代（注明取代者）/ ⛔ 已回滚 三种 |
| 4 | 落地形态 | 涉及 Redis/PGVector 的条目（ADR-2/4/6/9）均有学习态/生产态对照，学习态无中间件依赖 |

## 3. 关键 ADR 分类详解（12 条全量）

> 格式：上下文 → 备选方案 → 决策与取舍 → 后果与可回滚性；涉及真实中间件的条目追加「落地形态」行（学习态/生产态对照）。按 §2 索引的四个领域分组——本项目 12 条全量详解（规模小于项目 05 的 39 条索引 + 12 条精选详解形态，单体项目决策均可一条不落展开）。

### 3.1 通道选型（2 条）：地基级，最难改

#### ADR-1：WebFlux + SSE 而非 MVC + WebSocket

- **上下文**：日均万级请求、峰值 50 QPS，每次对话等 LLM 2-10 秒（[00 §1.2]）；流式输出是硬指标（TTFT < 1s）。
- **备选**：
  - A：Spring MVC + 同步线程池——每请求占一线程等 LLM，200 并发需 200+ 线程
  - B：WebFlux + SSE——少量 EventLoop 处理大量挂起请求，`Flux` 天然映射流式 token
  - C：WebSocket——全双工，但客服对话本质「一问一答流」，双向通道冗余且断线重连/代理穿透成本高
- **决策与取舍**：B。SSE 是 HTTP 单向流，浏览器兼容好、网关友好、断线用 EventSource 自动重连；WebSocket 只在「坐席工作台需要服务端主动推」时局部引入（[07 §4] 坐席侧 SSE 亦够用）。代价：响应式学习曲线，同步调用必须收敛 `boundedElastic`（[01 §2.5] 的 `Mono.fromCallable` 模式）。
- **后果与可回滚性**：中。Controller 层换回 MVC 需重写流式端点；`ChatService` 核心逻辑（ChatClient 调用）不受影响。**落地形态**：学习态即 `demo.demo` 单应用承载——`ChatController`（`/demo00/chat/stream`）出 SSE 流，WebFlux 是全项目统一 Web 栈（含 07 坐席侧），不存在"按服务拆 Web 栈"的例外。

#### ADR-2：PGVector 而非独立向量数据库

- **上下文**：知识库规模万级 chunk（产品手册 + FAQ），团队有 PostgreSQL 运维经验，无向量库专职运维（[00 §3.2]）。
- **备选**：A：Milvus/Qdrant（专业向量库，性能强）；B：PGVector（Postgres 扩展）；C：SimpleVectorStore（内存，重启即丢）。
- **决策与取舍**：B。`PgVectorStore.builder(JdbcTemplate, EmbeddingModel)`（javap 实证，[03 §2.3]；[教程 23-SpringAI2-API基准] 收录该签名）+ HNSW + COSINE。万级规模下 PGVector 检索延迟 < 50ms，够用；少一个中间件 = 少一套备份/监控/升级。**何时该换**：向量过千万、需要多副本水平扩展时迁 Milvus——检索走 `VectorStore` 接口抽象，迁移成本集中在数据搬迁，不改业务代码。
- **后果与可回滚性**：高（接口隔离）。**落地形态**：**学习态 = 进程内向量检索**（03 篇 ETL 入库 + 内存检索，零中间件跑通 RAG 全链路）；**生产态 = PGVector**（需在 pom.xml 添加 `spring-ai-starter-vector-store-pgvector` 依赖并部署 PostgreSQL 实例，HNSW 索引与 COSINE 距离在生产态建表时落库）。决策逻辑（借关系型数据库运维经验、少一个中间件）在两种形态下一致。

### 3.2 组装与记忆架构（3 条）：Advisor 组装 + 记忆三层决策

#### ADR-3：能力经 Advisor 组装，业务代码不感知

- **上下文**：02 加工具、03 加 RAG、04 加记忆——若每步都改 `ChatService`，业务代码被横切能力反复侵入（[02 §2.5]：ChatService 全程无改动）。
- **备选**：A：在 ChatService 里手写「先检索→拼 prompt→调模型→存记忆」过程式编排；B：能力做成 Advisor/Builder 配置，`ChatClientConfig` 一处组装。
- **决策与取舍**：B。`defaultTools(...)` + `defaultAdvisors(ragAdvisor, memoryAdvisor)`（javap 实证 Builder 方法，[教程 23-SpringAI2-API基准]）。组装式让能力可独立开关（调试期只开工具不开 RAG）、顺序由 Advisor Order 控制；代价是链路执行流不直观（「我的检索在哪发生的？」要看 Advisor 链）——靠可观测补（[00 §8.3]）。Advisor 本体按 Spring AI 2.0 基准书写：`CallAdvisor.adviseCall(ChatClientRequest, CallAdvisorChain)` / `BaseAdvisor` 双参 `before(ChatClientRequest, AdvisorChain)`——旧式 `adviseRequest`/`chain.next()`/单参 before/after 均为 1.x 口径，禁止出现（铁律 0）。
- **后果与可回滚性**：高。摘掉一个 Advisor 即下线一个能力。**落地形态**：`demo/demo00/config/ChatClientConfig.java` 一处组装全部能力 Bean，`ChatService` 只面向 `ChatClient`——10 篇据此推断"语音热线接入零改动文本链路"正是本决策的复利。

#### ADR-4：记忆持久化自研 `ChatMemoryRepository` 实现

- **上下文**：跨重启多轮对话要求记忆持久化；本地 jar 实证 Spring AI 2.0 **只有 `InMemoryChatMemoryRepository`** 官方实现，无官方 Redis 仓库（[04 §1] 关键 API 澄清：`RedisChatMemoryRepository`/`MongoChatMemoryRepository` 官方均不存在）。
- **备选**：A：等官方/引社区实现（不可控）；B：自研 `implements ChatMemoryRepository`（4 个同步方法 `findConversationIds()` / `findByConversationId(String)` / `saveAll(String, List<Message>)` / `deleteByConversationId(String)`，javap 实证签名）；C：JDBC 仓库（官方 starter 本地未实证，且客服会话 24h TTL 语义 Redis 更贴）。
- **决策与取舍**：B。**教训沉淀**：自研的代价是边角自己踩——`saveAll` 必须是**整体替换**语义（官方 `InMemoryChatMemoryRepository` 即 `Map.put` 整体覆盖，框架每轮传入的已是完整窗口），初版若写成 RPUSH 追加会让历史越攒越多，Redis 侧对应「先删后写」；序列化必须走 `Message → Map → JSON`、读回按 `MessageType` 用 `.builder()` 重建——**禁止** `GenericJackson2JsonRedisSerializer` 直存 `Message`（其字段 `private final` 且无 property-based Creator，读回必炸，round-trip 实证教训，[04 §2.3] 序列化铁律）。
- **后果与可回滚性**：中。换存储 = 换 repository 实现类，门面 `MessageWindowChatMemory` 不动。**落地形态**：**学习态 = 官方自动装配的 `InMemoryChatMemoryRepository` 先行**（零 Redis 跑通记忆链路，应用重启记忆丢失在学习态可接受）；**生产态 = 自研 `RedisChatMemoryRepository`**（需在 pom.xml 添加 `spring-boot-starter-data-redis`，同步 `RedisTemplate` + StringRedisTemplate）。决策逻辑（自研实现 SPI 补官方缺口、序列化纪律）不变，仅实现类与依赖随形态切换。
- **修订记录（2026-11-08）**：决策依据更新——官方 JDBC 记忆仓储模块 2.0.0 已拉 jar 实证可用（`spring-ai-starter-model-chat-memory-repository-jdbc`，BOM 收录，[教程 05-SpringAI核心机制/05-ChatMemory持久化与工业级记忆存储 §4.5]）；上文「无官方 Redis 仓库」的绝对化表述随之失效（官方另有 redis/mongodb/neo4j/cassandra 仓储模块，但 jar 未拉取未实证）。**自研决策维持**，依据重立为：①官方 Redis 模块 jar 未实证（铁律 0，采用前先拉包 javap）；②本项目要 24h TTL 与多租户列扩展，官方 JDBC 模块均不提供且对工具消息静默过滤——只需标准 JDBC 持久化的项目可直接采用官方 starter。

#### ADR-7：长会话压缩用自研完整 ChatMemory（非装饰器）

- **上下文**：`maxMessages(20)` 硬截断，头部关键事实（订单号、承诺）静默丢失（[06 §4.1]）。
- **备选**：A：调大窗口到 100（Token 成本线性涨，且仍会截断）；B：用装饰器包住 `MessageWindowChatMemory` 做滚动摘要；C：**自研完整 `ChatMemory` 实现 `SummarizingChatMemory`**，直接持有 ADR-4 的 `ChatMemoryRepository`，自己完成「读全量→判阈值→折叠→覆盖写」（30 条阈值 / 保 10 条原文）。
- **决策与取舍**：C。**不是 B**——依据 spring-ai-model-2.0.0 真实源码（javap/反编译实证）：`MessageWindowChatMemory.process()` 每轮已按 `maxMessages(20)` 硬裁窗，其 `get()` 恒 ≤20 条；若用装饰器包它，`COMPRESS_THRESHOLD(30)` **恒不触发**，滚动摘要形同虚设。故只能自研实现替换掉它（[06 §4.2]）。代价：读改写全走 repository 覆盖语义、阈值真正生效都要自己保证；换来「摘要 + 近期原文」兼顾长期事实与近期细节。摘要 Prompt 必须显式要求保留订单/工单号/承诺事项，否则压缩就是新的丢信息路径。
- **后果与可回滚性**：高。`chatMemory(...)` Bean 换回 `MessageWindowChatMemory` 即回窗口模式。**落地形态**：与 ADR-4 同轨——学习态持 `InMemoryChatMemoryRepository`、生产态持自研 Redis 实现，`SummarizingChatMemory` 本体对 repository 只依赖 SPI 签名，形态切换零改动。

### 3.3 对话深化（2 条）：确定性归 Java、灵活性归 LLM

#### ADR-5：意图三级分流前置

- **上下文**：04 后所有消息无差别走全链；闲聊占比 30-40%，白白付检索费与延迟（[06 §2.1]）。
- **备选**：A：不分流，全靠系统提示词让 LLM 少检索（不可控）；B：关键词规则快通道（便宜但脆）；C：前置 LLM 意图分类（`entity` 结构化输出）+ **三链分流**（`chatClient` 完整 / `liteChatClient` 闲聊记忆 / `assistantChatClient` 无记忆辅助判定）。
- **决策与取舍**：C，B 作快通道保留余地。分流后三链职责边界见 [06 §2.4]「链选型」：分类/抽取/摘要等**单轮无状态判定统一走 `assistantChatClient`**（不挂记忆，也不依赖 `chatMemory`，天然避开了与 `SummarizingChatMemory` 的构造器循环依赖）。多一次轻量 LLM 调用（约 300 token）；闲聊占比 > 20% 时净收益为正。分类器所在的 `assistantChatClient` 可单独配小模型进一步压成本。
- **后果与可回滚性**：高。路由器退化直通完整链即回到 05 版行为。**落地形态**：三条 `ChatClient` Bean 均在 `demo/demo00/config/` 装配（单应用内多 Bean，非多服务）——「三链」是装配态差异，不是进程拆分。

#### ADR-6：槽位状态外置独立存储，不进 ChatMemory

- **上下文**：换货多步业务需要确定性骨架；ChatMemory 是「对话消息流」，混入工单状态会互相污染（[06 §3.2]）。
- **备选**：A：槽位信息写进对话历史，靠 LLM 自己记（不可靠，窗口截断即丢）；B：独立 `ExchangeSlotState` + 独立存储 + 24h 过期。
- **决策与取舍**：B。多一套状态存储与「消息→槽位」抽取步骤；换来执行前的完整性由 Java 判定（缺槽必问、不偷跑工具），不赌模型自觉。
- **后果与可回滚性**：高。槽位层可整体摘除退回纯 LLM 模式。**落地形态**：**学习态 = 进程内 `ConcurrentHashMap` 存 `ExchangeSlotState` + 存入时间戳判定 24h 过期**（懒过期：读取时比对即可，无需后台线程）；**生产态 = Redis**（Hash 结构存槽位字段 + `EXPIRE` 24h，需在 pom.xml 添加 `spring-boot-starter-data-redis`）。决策核心（槽位是业务状态不是对话消息，两套存储物理分开）与存储选型正交。

### 3.4 人机协同与进化（5 条）：HITL、转人工、评估、灰度

#### ADR-8：HITL 落点选 `ToolCallback` 包装层，非 Advisor

- **上下文**：`createExchange` 等写操作须人工确认；审批需要「哪个工具、什么参数」级别的信息（[07 §3.1]）。
- **备选**：
  - A：Advisor 层拦截——❌ `ChatClientRequest` 阶段工具意图尚未发生，拿不到工具与参数（铁律：HITL 不是 Advisor；2.0 的 `CallAdvisor.adviseCall` 入参只有请求与链，工具执行在其下游 `ToolCallingManager`）
  - B：`ToolCallingManager` 装饰器——✅ 工具执行统一入口，适合全局策略（限流/审计）
  - C：`ToolCallback` 包装层——✅ 单工具粒度、参数级信息、最贴近执行
- **决策与取舍**：C（本项目审批粒度 = 单个危险工具）。C 拿到参数级信息但需逐工具包装注册；B 拦批量但粒度粗。两者可叠加：审批用 C、观测用 B。
- **后果与可回滚性**：高。包装层内聚，摘掉包装即恢复直执行。**落地形态**：被包装的 `@Tool` 工具（`tool/` 包）与包装类同在 `demo.demo` 单应用内注册，审批记录存独立存储（同 ADR-9 形态）。

#### ADR-9：审批挂起-恢复模式

- **上下文**：`ToolCallback.call` 是同步契约，人工审批要几十秒起——EventLoop 上 block 是 WebFlux 铁律禁区（[07 §3.3]）。
- **备选**：A：`call` 内部自旋/阻塞等待审批（线程灾难）；B：挂起（返回占位文本 + SSE 通知）+ 恢复（坐席批准后带 `toolContext` 审批凭证重放请求）。
- **决策与取舍**：B。`toolContext(Map)` 传审批凭证（javap 实证 `ChatClientRequestSpec.toolContext(Map<String,Object>)`，[教程 23-SpringAI2-API基准]）；30 分钟未决自动拒绝。恢复是「新请求」而非「真挂起线程」，中间零线程占用；代价是重放逻辑要保证幂等（同一审批凭证只执行一次，`isApproved` 校验后即消费）。
- **后果与可回滚性**：中。审批模式整体可降级为「危险工具直接拒绝并转人工」。**落地形态**：**学习态 = 审批单存进程内 `ConcurrentHashMap` + 存入时间戳做 30 分钟过期判定**（懒过期）；**生产态 = Redis TTL**（审批单写 Redis 并 `EXPIRE 30min`，到期自动失效即"自动拒绝"的物理实现，需在 pom.xml 添加 `spring-boot-starter-data-redis`）。

#### ADR-10：转人工双信号置信度

- **上下文**：单一信号各有盲区——意图分类器看不到「知识库有没有答案」，回复自评估看不到「这句话是不是业务」（[07 §2.1]）。
- **备选**：A：仅意图置信度；B：仅回复自评估；C：双信号合并判定（意图 ≥0.6 且自评 ≥0.7 才硬答，中间档附转人工入口）。
- **决策与取舍**：C。两套阈值需持续校准（金标集回归的一部分）；换来误转率与硬答率同时可控。自评可只在「低相似度召回/工具空结果」时条件触发，省一半调用。
- **后果与可回滚性**：高。阈值是配置，单信号模式一行可退。**落地形态**：双信号判定在 `demo/demo00/service/` 业务类内纯 Java 计算，无存储依赖，学习态/生产态零差异（阈值外置配置文件 `application-demo00.yaml`）。

#### ADR-11：评估用官方 Evaluator + 企业自持金标

- **上下文**：改话术全凭感觉、无回归保护（[08 §1]）；本地 javap 实证官方评估体系真实存在（`RelevancyEvaluator` 构造基于 `ChatClient.Builder`，[08 §2.1]；[教程 23-SpringAI2-API基准] 收录 `RelevancyEvaluator.builder().chatClientBuilder(...)` 链）。
- **备选**：A：全自研 Judge（灵活但重复造轮子且口径漂移）；B：官方 Evaluator（契约 + 内置相关性与事实核查）+ 自研满意度/合规评估器实现同一 `Evaluator` 接口 + 企业自持金标集。
- **决策与取舍**：B。官方评估器即 LLM-as-Judge，评审质量依赖所用模型；红线与满意度是私有标准必须自研——但实现同一接口，质检流水线里官方/自研同构编排。**金标数据集与判分口径是护城河**：换模型可以，标准必须自持。
- **后果与可回滚性**：低（评估口径变更须全量重跑金标）——所以判分口径演进要像数据库 schema 一样版本化（[教程 16-评估与可观测生态/02-评估数据集管理与版本化]）。**落地形态**：评估器与金标集全在单应用内（`service/` 装配、`resources` 下金标文件），学习态/生产态零差异。

#### ADR-12：Prompt 版本化 + 哈希灰度分流

- **上下文**：话术改动直接全量，出错波及所有用户（[08 §5]）。
- **备选**：A：Prompt 写死代码，改动走发版（慢，且无法快速回滚）；B：`PromptRegistry` 版本化 + `Math.floorMod(sessionId.hashCode(), 100)` 分流 + `grayPercent` 配置回滚。
- **决策与取舍**：B。分桶用 `Math.floorMod` 而非裸 `%`：`hashCode()` 可能为负，裸 `%` 结果随之为负，`< grayPercent` 判定整体错位——`floorMod` 保证结果恒在 [0, 100)（与项目 05 灰度分桶 ADR 的坑位结论一致）。哈希分流保证「同一会话稳定同版本」（对比实验有效）；无按人群分流能力（需要时升级为带用户标签的分流器）。回滚 = `grayPercent` 调 0，配置生效、不发版。
- **后果与可回滚性**：高（这是本决策的核心收益）。**落地形态**：`PromptRegistry` 在 `demo/demo00/service/` 单应用内直接注入，`grayPercent` 等参数走 `application-demo00.yaml`；学习态/生产态零差异（生产态仅配置中心替换 yaml 热更新，需按 [00 §10] 生产态小节引入）。


### 3.5 本节核对（12 条详解质量）

| # | 核对项 | PASS 判据 |
|---|--------|----------|
| 1 | 五要素完整 | 每条含上下文/备选（≥2，含被否理由）/决策取舍/后果与可回滚性；涉及中间件的 4 条（ADR-2/4/6/9）另有「落地形态」行 |
| 2 | 与索引一致 | §3 分组条目 = §2 索引 12 条，无多无漏（2+3+2+5=12） |
| 3 | API 真实性 | Advisor/工具/记忆相关表述均对齐 [教程 23-SpringAI2-API基准]（`CallAdvisor.adviseCall`/`BaseAdvisor` 双参、`ChatMemoryRepository` 4 同步方法、`toolContext(Map)`、`RelevancyEvaluator(ChatClient.Builder)`），无旧式 1.x API |
| 4 | 形态统一 | 全篇无历史遗留包名/端口/profile 残留，统一为 `demo.demo`/8081/`demo00`；"独立服务"叙述仅出现在生产态蓝图语境（ADR-4） |

## 4. 决策与迭代映射

项目 00 决策落地时间线（阶段 → 决策）：

| 阶段（篇目） | 决策落地 |
|--------------|----------|
| 00 需求分析 | ADR-1 WebFlux+SSE；ADR-2 向量检索选型 |
| 01 最小Demo | 双端点（同步+流式）跑通 ADR-1 通道 |
| 02~04 主体迭代 | ADR-3 Advisor 组装；ADR-4 自研记忆仓库 |
| 06 进阶一 | ADR-5 意图分流；ADR-6 槽位外置；ADR-7 自研完整ChatMemory |
| 07 进阶二 | ADR-8 HITL 落点；ADR-9 挂起恢复；ADR-10 双信号 |
| 08 进阶三 | ADR-11 官方 Evaluator+金标；ADR-12 Prompt 灰度 |

规律：**00 的两个「通道级」决策最先定且最难改；02-08 的「能力级」决策全部可独立回滚**——前者是地基（改 = 重写接入层），后者是家具（换 = 摘一层）。做决策时先问：这条是地基还是家具？另一个规律：**02-08 的全部能力级决策都发生在同一个 `demo.demo` 单应用内**——没有一条决策依赖"拆服务"才成立，这正是模块化单体先行（项目 05 ADR-001 同款结论）在最小项目上的映照。

### 4.1 本节核对（决策-迭代一致性）

| # | 核对项 | PASS 判据 |
|---|--------|----------|
| 1 | 映射表 vs 迭代篇 | 每个映射到的迭代篇真实存在且内容体现该决策（如 ADR-4 自研记忆仓库 ↔ [04 §2.3]） |
| 2 | 决策可回滚性 | 每条详解 ADR 有"可回滚性"评级与回滚路径 |

## 5. ADR 使用规范（本项目决策纪律）

```mermaid
flowchart LR
    P["新决策触发<br/>（架构/API/依赖/安全/运维）"] --> Q{"可逆性判定"}
    Q -->|"可逆且低成本"| FAST["快速试错<br/>（记录在迭代篇即可）"]
    Q -->|"不可逆或高成本"| C["写上下文<br/>问题/约束/量化目标"]
    C --> A["列备选 ≥2<br/>（含否决理由）"]
    A --> T["给取舍<br/>为什么是它"]
    T --> D["定后果<br/>代价 + 可回滚性"]
    D --> R["登记 ADR-N<br/>（追加不改旧）"]

    style R fill:#c8e6c9
    style FAST fill:#e3f2fd
```

| 规范 | 说明 |
|------|------|
| 触发条件 | 影响模块边界 / 引入或替换依赖 / 性能与成本量级变化 / 安全边界变化 |
| 必填四件套 | 上下文 + 备选（≥2）+ 取舍理由 + 后果与可回滚性；涉及真实中间件的决策另附学习态/生产态落地形态 |
| 编号 | ADR-N 只追加（当前至 ADR-12），永不复用；推翻旧决策 = 新增 ADR 注明「取代 ADR-X」 |
| 引用纪律 | 迭代文档中做决策处标 ADR 编号；ADR 中标落地迭代（双向可追溯） |
| API 纪律 | 决策涉及 Spring AI API 时先对 [教程 23-SpringAI2-API基准] 核对签名再落笔（铁律 0） |
| 复审时机 | 量化指标恶化（如闲聊占比、向量规模、误转率超阈）时复审对应 ADR |

**自检清单**（新决策合入前过一遍）：

1. 被否掉的备选方案写了吗？（环境变了被否方案可能变优——不写就没法重评）
2. 决策的代价诚实写了吗？（只写好处的 ADR 是宣传稿；ADR-4 的自研边角、ADR-7 的覆盖写义务都是代价记录）
3. 涉及 Redis/PGVector 的决策，学习态/生产态对照写了吗？（内存先行的口径见 [00 §7]）
4. 涉及 Spring AI API 的，对基线核对签名了吗？（铁律 0）

### 5.1 本节核对（决策纪律）

- 自检清单 4 条可执行：①被否备选有记录（§3 每条备选均含否决理由）②代价诚实（ADR-4/ADR-7 详解）③形态对照（ADR-2/4/6/9 落地形态行）④API 基准核对（§3.5 核对项 3）。

## 6. 总结

12 条 ADR 覆盖了项目 00 的四类决策：**通道选型**（WebFlux/SSE、向量检索）、**组装与记忆**（Advisor 组装、自研记忆仓库、自研压缩记忆）、**对话深化**（分流/槽位）、**人机与进化**（HITL 落点、挂起恢复、双信号、评估、灰度）。最重要的模式是**可回滚性分层**——地基决策慎定，家具决策快换；第二个模式是**决策逻辑与物理承载分离**——学习态内存先行、生产态换真实组件，上下文/备选/取舍原样保留（[教程 21-架构决策与工程方法论/00-ADR架构决策记录]）。ADR 本身就是让「快换」有据可依的资产。

**下一篇**：[10-工业前沿与演进方向](10-工业前沿与演进方向.md)——站在 2026 年行业共识上审视本项目，给出下一程演进路线。

### 6.1 本节核对（衔接）

- 10 篇存在且编号衔接；本篇为决策资产收官篇，无运行时端点，验证走 §7 回归核对（静态一致性），无 curl/actuator 出口需求。

## 7. 全篇回归验证（ADR 总集一致性）

| # | 操作 | 预期（PASS 判据） |
|---|------|------------------|
| 1 | 对照 §2 总索引逐条回 §3 详解 | 12 条编号/领域/状态一一对应，无跳号、无重复、无索引/详解条数差 |
| 2 | 四领域计数合计 | = 12（2+3+2+5），覆盖全部 ADR 无遗漏 |
| 3 | 抽 ADR-4 / ADR-12 详解与产生篇实现 | ADR-4 的 saveAll 整体替换语义与 [04 §2.3] 一致；ADR-12 的 `Math.floorMod` 与 [08 §5] 分流实现一致 |
| 4 | 状态字段扫描 | 12 条均 ✅ 采纳且无一条被后续事实推翻；被推翻时按 §5 纪律新增 ADR 而非改状态 |
| 5 | 形态口径扫描 | 全篇无旧包名/旧端口/旧 profile；涉及中间件的决策均有学习态/生产态对照 |

失败排查：任一核对不通过 → 该 ADR 的表述与产生篇/统一形态口径不同步，回到对应条目修正后重跑本表。
