# Java 工程师借鉴手册：Codex Harness 全部机制 → Spring AI 落地映射

> **定位**：把 00-03 全部核心机制逐条映射到 Java/Spring AI 2.0 落地，作为会话引擎建设的取经总手册。读者画像：要在 Spring AI 上自建 harness 层的 Java 架构师。锚点：[教程 00-Agent基础与核心/02-ChatClient与对话模型]、[教程 00-Agent基础与核心/03-工具调用]、[教程 05-SpringAI核心机制/04-Agent状态管理]、[教程 10-React前端与AgenticUI/04-流式工具调用与事件协议]、[教程 10-React前端与AgenticUI/04-流式工具调用与事件协议]、[教程 15-架构师进阶/00-上下文工程]、[教程 13-Observation可观测/07-指标治理：Token计量、SLO与基数熔断]。API 均以已实证基准为界，未实证标注「概念代码」。系列纵向合成见 [05-纵向合成与一条消息的完整旅程](05-纵向合成与一条消息的完整旅程.md)。


## 一、机制总映射表（30 条）

### 骨架级（必抄）

| # | codex 机制 | Spring AI / Java 落地 |
|---|-----------|----------------------|
| 1 | 单写者 actor + 有界命令/无界事件双通道 | `ArrayBlockingQueue<Op>`(容量~512) 单消费者虚拟线程 + `Sinks.Many<AgentEvent>`；Op/Event = Java 21 sealed interface |
| 2 | SessionTask trait + 单点收尾 | `interface SessionTask { Mono<Void> run(); Mono<Void> abort(reason); }`；收尾统一在 `doFinally` 钩子（统计/落盘/终态事件/idle） |
| 3 | 三段式取消（cancel→100ms 宽限→强杀） | ①`Disposable`/取消信号 ②`block(Duration.ofMillis(100))` 宽限 ③dispose 强停 |
| 4 | AbortOnDrop 防泄漏 | try-with-resources 包 Disposable（Java 无 RAII，弱化为显式作用域） |
| 5 | 持久化先于终态事件 | `persist().then(emitFinal())` 串行保序 |
| 6 | Op/Event 枚举即完整 API 契约 | 先写契约再写实现；Web 后端直接映射 WebSocket 双向消息 |

### 交互级

| # | 机制 | 落地 |
|---|------|------|
| 7 | Steering（运行中输入不丢不打断） | 会话 pendingInput 队列；stream 工具循环的采样间隙（`concatMap`）检查合并 |
| 8 | MailboxDeliveryPhase 迟到消息裁决 | 状态机两态：已展示给用户→归下轮；未展示→本轮吸收 |
| 9 | 自动唤醒 | idle 会话监听 pending 队列带 trigger 的消息自动开新 turn |
| 10 | 事件分层（生命周期/delta/工具 Begin-End 成对/资源/流错误） | 与 [教程 10-React前端与AgenticUI/04-流式工具调用与事件协议] AgentEvent 协议同构，补充 TokenCount 资源事件 |

### 工具级

| # | 机制 | 落地 |
|---|------|------|
| 11 | spec/executor/exposure 三分离 | `ToolCallback`（已实证）+ 自研注册表侧 car data（exposure/parallel/escalate）「概念代码」 |
| 12 | 每 turn 装配（特性门控+暴露重算） | turn 开始重建 model-visible 工具集，而非启动时固定 |
| 13 | trusted vs external 注册 + 保留名守卫 | 内置工具重名 fail-fast；MCP 工具禁注册 shell 类保留名（防冒充） |
| 14 | **失败回填而非抛异常** | 工具错误返回 `{"success":false,...}` 文本；Spring AI 工具抛异常会断流 |
| 15 | RwLock 并行门 | `ReentrantReadWriteLock` 按工具粒度；支持并行=read，否则=write |
| 16 | PTY 常驻会话+增量轮询 | `session_id/chunk_id/yield_time_ms` 协议照搬；Web 形态改 WebSocket 续航 |
| 17 | 审批三态纯函数 | `decide(policy, request) → Skip/NeedsApproval/Forbidden`，单测 4×2 矩阵 |
| 18 | 结构化 key 审批缓存 | key 按资源粒度（canonical 命令/path/host+port）；命中=全 key 已批；写入=逐 key |
| 19 | 失败升级重试（最小权限先试） | TCM 装饰器两段尝试（受限→全权），缓存联动免二次审批 |
| 20 | fail-closed 默认 | 一切异常路径落最保守决策（Deny/Forbidden） |

### 上下文级

| # | 机制 | 落地 |
|---|------|------|
| 21 | `Arc<Vec>`+版本号 | `record HistorySnapshot(List,long)` + `AtomicReference`；CAS 替换 |
| 22 | 三路径压缩统一生命周期 | `CompactionStrategy` 策略接口 + 统一 CompactTask（事件/落盘不变） |
| 23 | pre/mid-turn 重注入位置 | turn 中压缩：初始上下文插在**最后一条真实 user 消息前** |
| 24 | 模型切换触发压缩 | comp_hash 等价物：模型标识 hash 变化→重压历史 |
| 25 | world_state 差异注入 | 环境快照+baseline，变化才注 diff；静态指令一次注入 |
| 26 | token 服务器优先+启发式兜底 | `Usage.getPromptTokens()` 等已实证方法做决策；估算只预警 |

### 客户端/持久化级

| # | 机制 | 落地 |
|---|------|------|
| 27 | 双层客户端+降级粘性 | ChatClient 请求级 + ProviderSession 连接级（降级后锁会话） |
| 28 | 集中重试状态机 | `Retry.backoff` 按请求类别 filter 区分 |
| 29 | 协议投影层 | 内部全量事件 → 前端视图服务投影；多端一后端 |
| 30 | append-only JSONL+投影方法族恢复 | 每行自完整 JSON；恢复入口枚举（New/Resumed/Forked）纯函数重放；TurnContext 每 turn 快照 |

## 二、按项目形态裁剪

| 形态 | 必抄 | 可省 |
|------|------|------|
| Web 服务（Spring AI 主形态） | #1-6/10-20/21-30，Op/Event→WebSocket | 本地沙箱（容器/VM 替代）、PTY（改 WebSocket 会话） |
| 流式对话 Agent | #1/2/3/5/7/10/14 + 教程 05-SpringAI核心机制/08-SSE流式通信 全量 | 审批缓存、压缩（短会话） |
| 长任务 Agent | + #21-26/30（压缩与恢复是命门） | — |
| 多 Agent 平台 | + #8/9（mailbox/唤醒）、TOML 式声明角色 | — |

## 三、最小骨架 cold start 清单（Java 版）

- [ ] `sealed interface Op/Event permits ...`（契约先行）
- [ ] 有界命令队列 + 单消费者虚拟线程 + Sinks 事件出口
- [ ] `SessionTask` 接口 + `doFinally` 单点收尾
- [ ] 三段取消包装器（`interrupt(TaskHandle)`）
- [ ] 工具注册表：exposure/parallel 元数据 + 失败回填工具基类
- [ ] 审批三态函数 + ApprovalKey 缓存（第一版只有 Never/Always 也要有表结构）
- [ ] `HistorySnapshot`+version + 一条压缩路径（先做 token-budget 最简）
- [ ] ChatClient 重试分类 + 降级粘性
- [ ] JSONL 事件日志 + 恢复重放（持久化先于终态事件）

## 四、与本项目体系的接点

- 教程层：#1-10 ↔ [教程 00-Agent基础与核心/02-ChatClient与对话模型 §19/40]；#11-20 ↔ [教程 00-Agent基础与核心/00-Agent核心概念 §28/31]；#21-26 ↔ [教程 15-架构师进阶/00-上下文工程]；#27-29 ↔ [教程 00-Agent基础与核心/04-记忆与会话管理 §42/44]
- 实践层：会话引擎骨架是"管控分离"的单机内缩影（[教程 11-企业级架构主干/00-管控分离架构]）；Guardian 转译 = "AI 审 AI"受限子会话模式；JSONL 恢复与事件溯源方法论互证
- API 纪律：表内涉及 Spring API 处均为已实证基准（ChatClient/ToolCallback/Usage/entity spec）；harness 层自研部分标注「概念代码」

## 五、检验方式

- 逐条打勾：§三清单 9 项，你的项目缺哪项？
- 三大铁律自查：失败回填（#14）、持久化先于终态（#5）、fail-closed（#20）——多数自建 harness 缺至少一条。

## 六、移植陷阱与验收判据

> §一的 30 条是"抄什么"，本节补"抄错长什么样"与"抄完怎么算数"——前者防止把 Rust 语义硬套进 JVM，后者把 cold start 清单从"打过勾"升级为"可验收"。

### 6.1 最容易误移植的五条

| # | 原映射 | 误移植的典型症状 | Java 侧正确替代 | 怎么验证 |
|---|---|---|---|---|
| 1 | 单写者 actor + 双通道 | 把 `Sinks.Many` 当成 actor 本身：业务状态在多个订阅者里改，或多线程直接 `tryEmitNext` → 锁没了但竞态回来了；`multicast()` 无缓冲时还会丢事件 | `ArrayBlockingQueue<Op>` + **单消费者虚拟线程**持有全部可变状态；`Sinks` 只做事件出口，用单播 + 缓冲（`unicast().onBackpressureBuffer()`）或直接接队列 | 并发提交 1000 个 Op，断言状态转移严格串行（无丢失更新）；事件数与提交数对账 |
| 3 | 三段式取消 | 以为 `Disposable.dispose()` 等于协作取消：`Thread.sleep`/阻塞 IO 不响应，任务照跑；或在 EventLoop 上调 `block(Duration)` 做宽限 | 协作取消信号（`AtomicBoolean`/`Sinks`）+ 阻塞处响应中断/检查信号；宽限等待放 `boundedElastic`；最后 `dispose()`/`Future.cancel(true)` 强停 | 长任务取消后 100ms 内进入终态；无视中断的任务被强杀且记录；EventLoop 无阻塞告警 |
| 5 | 持久化先于终态事件 | `.then()` 串了，但持久化本身是异步缓冲/另一个线程未 join，终态事件先到；或只 `write` 未 `flush/fsync` | `persist().subscribeOn(boundedElastic()).then(emitFinal())`；持久化实现内部完成 flush 再 complete；失败时发"降级终态"而非静默 | 在持久化完成前注入延迟，断言终态事件必定后到；kill -9 后账实相符 |
| 14 | 失败回填而非抛异常 | 返回了 `success:false` 文本但把异常整个吞掉，指标/日志全无；或 catch 了 `Error`/中断异常 | 在 `ToolCallback` 边界 catch 业务异常 → 结构化失败结果；同时打日志/加指标；`Error` 与中断继续上抛 | 工具抛异常时会话不中断且模型能读到失败原因；错误指标有计数；中断仍可取消 |
| 18 | 结构化 key 审批缓存 | key 用展示用命令字符串（空白/引号不同就不命中），或不含 cwd/host/env → **不同上下文共享审批**（越权免审）；另一头 key 含随机临时路径 → 永远不命中 | 一个集中 canonicalizer：命令规范化 + cwd + 环境 + 网络目标；`record ApprovalKey(...)` 显式列字段；命中条件仍是"全 key 已批" | 同命令不同 cwd 必须重新审批；空白差异不重新审批；批量批准后子集请求免审 |

另外两条高频但不在 30 条主表里的坑：**#23 的注入位置**——Java 侧不能简单"插到列表末尾"，要找到最后一条**真实用户消息**（某些 API 里工具结果也是 user 角色）；**#30 的恢复重放**——投影必须是纯数据变换，重放时**不得重新调模型或执行工具**，否则恢复 = 副作用重放。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TD
    A["准备移植一条映射"] --> B{"属于状态/并发?"}
    B -->|是| C["先定位唯一写者<br/>再谈队列与 Sinks"]
    B -->|否| D{"属于可靠性?<br/>持久化/取消/重试"}
    D -->|是| E["先画崩溃时点<br/>再定写入顺序"]
    D -->|否| F{"属于安全边界?<br/>审批/key/沙箱"}
    F -->|是| G["先定 key 粒度与<br/>fail-closed 默认"]
    F -->|否| H["按 30 条表直接映射<br/>仍需失败路径验收"]
    style C fill:#fff9c4
    style G fill:#fff9c4
```

### 6.2 冷启动清单的验收判据

§三的 9 项清单只能回答"有没有写"，不能回答"对不对"。每项配一条**可观测**的验收判据（优先走接口/日志/指标，不靠"看代码觉得对"）：

| 清单项 | 验收判据（可观测） | 失败路径也必测 |
|---|---|---|
| sealed Op/Event 契约 | 编译期穷尽 `switch` 无 default 也能过；未知事件有兜底分支 | 旧客户端收到新事件不崩 |
| 有界命令队列 + 单消费者 | 生产者打满队列时阻塞而非 OOM；1000 并发提交后状态无丢失更新 | 消费者线程异常退出时，队列不再被消费且有告警 |
| SessionTask + 单点收尾 | 新增第五种任务类型后，统计/落盘/终态事件/idle 钩子**各恰好一次** | 任务 panic/异常时收尾仍执行 |
| 三段取消 | 协作退出 ≤100ms；超时强杀；终态事件在持久化之后 | 任务无视取消信号时能被强杀且不泄漏 |
| 工具注册表 | trusted 重名启动失败；external 撞保留名被拒；暴露面按 turn 投影正确 | MCP 工具无法冒充 `exec_command` |
| 审批三态 + key 缓存 | 4×2 推导矩阵全分支单测；同命令不同 cwd 重新审批；同 host 并发只弹一次 | 审批通道异常时落 Deny（fail-closed） |
| HistorySnapshot + 压缩 | 读写并发下旧读者能检测 version 变化；压缩原子替换 | 压缩失败保留旧版本，历史不丢 |
| 重试分类 + 降级粘性 | 三类请求各自预算；不可重试错误零重试；降级后同会话锁定 provider | 预算耗尽发终态而非无限重试 |
| JSONL + 恢复重放 | kill -9 三个时点恢复最多丢尾部一条；重放两次结果一致 | 尾部半行被截断、不污染状态 |

**验收三原则**：① **只看可观测出口**（接口/结构化日志/指标），"代码里写了"不算；② **失败路径优先于快乐路径**——取消、超时、半写、降级各至少一条；③ **幂等靠重放证明**——同一输入重放两次结果一致，才算恢复正确。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TD
    A["cold start 清单某项"] --> B{"有可观测出口?"}
    B -->|否| C["先补接口/日志/指标<br/>再谈验收"]
    B -->|是| D{"失败路径测过?"}
    D -->|否| E["补取消/超时/半写/降级用例"]
    D -->|是| F{"重放两次一致?"}
    F -->|否| G["投影层有副作用或非确定性"]
    F -->|是| H["该项验收通过"]
    style H fill:#c8e6c9
    style C fill:#fff9c4
    style G fill:#ffcdd2
```

**一句话**：清单是地图，验收判据是到达证明；没有失败路径用例的"通过"，只是快乐路径的错觉。

**系列收束**：本手册负责"逐条搬"，系列最后一篇 [05-纵向合成与一条消息的完整旅程](05-纵向合成与一条消息的完整旅程.md) 负责"整体怎么跑"——设计哲学、模式组合与一条消息的全链路。codex harness 的价值不在 Rust 实现，在于它把"LLM 之外的工程问题"切成了一组可独立迁移的机制——Java 生态按本手册逐条搬即可。

## 设计哲学与适用边界

**为什么这样组织**：

1. **按机制而非按代码映射**：机制（单写者/失败回填/投影层）可跨语言迁移，Rust 实现不可——取经的对象是"每个机制回答了什么工程问题"，30 条每条都是一条决策而非一段代码。
2. **三大铁律是兜底集**：失败回填（#14）、持久化先于终态（#5）、fail-closed（#20）共同的哲学是"**错误发生时不放大错误**"——终端产品的信任建立在响应正确上，铁律保证最坏情况下账实相符、会话不崩、权限不越。多数自建 harness 缺至少一条，正是因为它们解决的不是"正常时跑得快"，而是"出错时不出事"。
3. **裁剪表的存在本身是哲学**：codex 的克制（敢不做多 Agent、协议只留必要方法）说明 harness 复杂度该由真实需求拉出——少即是多，代码越少 bug 越少，预先抄满 30 条恰恰违背了原作精神。

**好处**：§三 9 项 cold start 清单可直接当验收单；§二 裁剪表给出"必抄/可省"的判断起点，把"全抄负担"变成"按形态取用"。

**代价**：机制表会随版本过时（codex 行号与 Spring API 均以实测为准）；「概念代码」条目必须自行 javap/round-trip 实证后才能上生产——手册给的是地图，不是路。

**适用边界**：自建 harness 前当 checklist 全量过一遍；已有会话引擎的团队用 §五 三大铁律做差距审计；纯 demo/POC 项目只抄 #1/2/14（单写者骨架、单点收尾、失败回填）三条即可起步，其余等需求出现再回来查表。

### 合上书自测

1. 三大铁律（#14 失败回填 / #5 持久化先于终态 / #20 fail-closed）共同的哲学是什么？为什么说多数自建 harness 至少缺一条？
2. 机制总映射表为什么"按机制而非按代码"组织？直接照抄 Rust 实现的问题在哪？
3. 四种项目形态（Web 服务/流式对话/长任务 Agent/多 Agent 平台）里，你当前的项目属于哪种？对照裁剪表，你的"必抄"清单还缺哪几条？
4. 手册中标注「概念代码」的条目，上生产前必须先做什么？为什么手册给的是地图不是路？
5. V1 cold start 清单 9 项中，为什么"契约先行"（sealed Op/Event）排第一？
