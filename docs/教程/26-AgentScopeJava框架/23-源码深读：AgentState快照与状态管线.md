# 源码深读：AgentState 快照与状态管线

> **定位**：源码深读系列第 4 篇——下钻到 `io.agentscope.core.state` 包（16 类 + legacy，共约 2700 行）：`AgentState` 六类状态怎么组织、`AgentStateStore` 的 CAS 三态语义、三种冲突策略的完整实现、两内置后端的存储策略差异，以及"默认 JsonFile 后端不支持版本"这个生产关键事实。读者画像与时机：**初学者先读 07 篇会用即可**；多副本部署选型时（"JsonFile 能不能多副本共享"）、排查"状态被覆盖/迁移后权限变了"时回来读本篇——§4 的三种冲突策略是本篇最值钱的一节。前置阅读：[教程 26-AgentScopeJava框架/07-状态持久化与会话]、20 篇（CallExecution 持有 state）、22 篇（同会话串行门）。实证基线：本地 sources jar `agentscope-core-2.0.3-sources.jar`。

## 1. 快照模型：一个不可变对象承载六类状态

`AgentState`（423 行）是**全量快照**而非增量日志——每次保存覆盖整个会话状态。字段清单（L61-71 + 相关 getter）：

| 字段 | 类型 | 承载什么（07 篇的对应物） |
|---|---|---|
| `sessionId` / `userId` | `String` | 槽位身份（userId 可 null = 匿名） |
| `context` | `List<Msg>` | 对话历史（20 篇主循环全程读写的对象） |
| `toolContext` | `ToolContextState` | 工具组激活状态（04 篇 ToolGroup 的持久化面） |
| `tasksContext` | `TaskContextState` | 任务清单（12 篇 Plan Mode / TaskReminder 的数据源） |
| `planModeContext` | `PlanModeContextState` | 计划模式状态 |
| `permissionContext` | `PermissionContextState` | 权限规则快照（06 篇"策略随会话持久化"） |
| `summary` / `replyId` / `curIter` | `String` / `String` / `int` | 压缩摘要、回复关联、迭代字段（`curIter` 会被序列化，但主 Agent 从不写它——见 §6.1） |

**设计取舍**：快照式的好处是**崩溃恢复零重放**（读一个对象即完整状态——游戏存档不用重打一遍关）、写入路径单一（整存整取）；代价是**写放大**（写放大白话：只想记一句话，却要把整本日记重抄一遍——长会话每轮全量序列化，`context` 越大 JSON 越大）——09 篇压缩配置间接降 Redis 容量的原理就在这：`context` 是快照体积的大头。

不可变性注意：`AgentState` 字段 `private final`，但 `contextMutable()`（20 篇主循环里大量出现）暴露**可变列表视图**——快照的"不可变"是引用级（字段指向不变），内容级可变。这是 2.0.3 的实际形态：调用期内原地演进，调用末整体落库。

## 2. `AgentStateStore`：接口即规格书

接口（228 行）的 javadoc 把存储契约写成了规格（L30-40）：

- **槽位寻址**：`(userId, sessionId)` 二元组，**"Callers MUST NOT concatenate them manually"**——组合成存储 key 是实现方的职责（文件路径 / Redis 前缀 / SQL 列）。16 篇"三维身份拼装后隔离零代码"的接口层依据：框架在每一层都用这对原始二元组寻址，不引入应用层拼接的 key；
- **版本哨兵**：`UNVERSIONED = -1L`（L67）——"后端不支持乐观并发"与"CAS 冲突未写入"共用这个值；
- **`supportsVersioning()` 默认 false**（L87-89）——不覆写它的后端自动降级为 last-writer-wins。

`saveIfVersion` 的三态语义（L109-135 的 javadoc 精确翻译）：

| expectedVersion | 语义 | 用途 |
|---|---|---|
| `0` | **create-if-absent**（已存在则失败） | 首次创建会话竞态保护 |
| `UNVERSIONED(-1)` | 无条件覆盖（等同 save） | 非版本后端 / 冲突后强制覆盖 |
| 其他正数 | 乐观锁：存储版本相等才写 | 常规保存 |

冲突时**不写、返回 `UNVERSIONED`**——调用方靠返回值判定成败，不靠异常。

**list 存储的策略差异**（L140-147 javadoc 明示）：`saveList` 传全量列表，但 `JsonFileAgentStateStore` 做**增量 append**（只写新元素），`InMemoryAgentStateStore` 做**全量替换**——同一接口两种存储策略，调用方无感。这是"接口定语义、实现定策略"的教科书示范。

## 3. 两内置后端的源码形态

存储侧的组件结构先立地图——读图引导：接口是唯一的契约面，三个后端挂同一接口，**`supportsVersioning` 的真假决定 §4 冲突策略有没有牙齿**（InMemory 真、JsonFile 假、Redis 扩展真）：

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}", "flowchart": {"curve": "basis", "wrappingWidth": 300, "nodeSpacing": 14, "rankSpacing": 22}}}%%
flowchart LR
    APP["ReActAgent<br/>persistAgentStateCas（§4）"] --> IF["AgentStateStore 接口<br/>（228 行规格书：槽位寻址 /<br/>UNVERSIONED / saveIfVersion 三态）"]
    IF --> M1["InMemoryAgentStateStore<br/>supportsVersioning=true<br/>（参照实现，生产不用）"]
    IF --> M2["JsonFileAgentStateStore<br/>默认后端：不支持 CAS<br/>→ last-writer-wins"]
    IF --> EXT["Redis 扩展后端<br/>agentscope-extensions-redis<br/>（多副本必选）"]
    IF -.legacy 数据迁移.-> LG["LegacyStateLoader（§5）"]
```

### 3.1 `InMemoryAgentStateStore`：版本机制的参照实现

结构三层（L52、L211-226）：

```java
// InMemoryAgentStateStore.java（结构节选）
private final Map<String, Map<String, SessionData>> users = new ConcurrentHashMap<>();
//                                            SessionData:
//    private final Map<String, VersionedEntry> singleStates = new ConcurrentHashMap<>();
//    private final Map<String, List<State>> listStates = new ConcurrentHashMap<>();
//    private record VersionedEntry(State value, long version) {}
//    版本递增：long next = prev == null ? 1L : prev.version() + 1L;
```

`supportsVersioning() = true`（L61），`saveIfVersion` 比对 `current == expectedVersion` 后原子换入新 `VersionedEntry`。**生产上不用它**（副本间不共享），但它是"版本后端该怎么实现"的 250 行参考答案——自研 JDBC/Redis 后端照着这个语义写就对。

### 3.2 `JsonFileAgentStateStore`：默认后端的三个事实

1. **不支持 CAS**：全文件无 `supportsVersioning`/`saveIfVersion` 覆写——**走接口默认值**。生产含义直接引用 §4 的 `persistAgentStateCas` 逻辑：`!supportsVersioning()` → 直接 `save` 无条件覆盖。**默认配置下多副本共享同一文件目录 = last-writer-wins，没有冲突检测**。07 篇"上生产换 Redis"的建议在这里有了源码级的紧迫性；
2. **文件名安全化**（L60-64 javadoc）：sessionId 匹配 `^[a-zA-Z0-9_\-.]+$` 原样用，否则 **Base64-URL 编码（无 padding）**——防路径穿越与非法文件名，也意味着"用了特殊字符的 sessionId 在磁盘上是编码名"（人肉翻文件排查时别慌）；
3. **原子写 + list 增量**（L67、L129、L154）：文件操作原子化；`appendToList` 对 list 状态做哈希判定后只追加新元素——长会话的对话历史不会每轮重写整个 JSON 文件，落盘成本与增量成正比而非全量。

### 3.3 扩展后端的位置

Redis/JDBC 后端不在 core（07 篇的 `agentscope-extensions-redis`，`RedisDistributedStore.fromJedis` 一键注入）——core 只定契约与两个内置实现，分布式后端走扩展 jar。**选型判断一句话**：`supportsVersioning()=false` 的后端（JsonFile）配单副本；多副本必须上版本后端（Redis 扩展），否则冲突策略形同虚设。

## 4. 应用层 CAS：`persistAgentStateCas` 与三种冲突策略

先把"两个副本同时想写同一个会话"的三层防线画出来——它们按发生顺序递进，前一层挡住的不会到后一层：

读图引导：串行门在进程内挡掉同会话并发（同一副本），CAS 在存储层挡掉跨副本竞写，冲突策略兜底处理已发生的冲突。

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}", "flowchart": {"curve": "basis", "wrappingWidth": 300, "nodeSpacing": 14, "rankSpacing": 22}}}%%
flowchart TB
    R1["副本1 · 同会话请求"] --> G1["① 串行门<br/>（22 篇 §7）"]
    R2["副本2 · 同会话请求"] --> G2["（跨副本，串行门管不到）"]
    G1 -->|"排队 → 顺序执行"| CAS["② CAS<br/>saveIfVersion(expected)"]
    G2 --> CAS
    CAS -->|"版本相等 → 写入成功"| OK["落库，更新 slotVersions"]
    CAS -->|"版本不等 → 冲突"| CP["③ ConflictPolicy<br/>OVERWRITE / FAIL / APPEND_MERGE"]
    CP --> OK
```

冲突处理不在 store 里，而在 `ReActAgent.persistAgentStateCas`（L536-632）——**快照竞争的裁决逻辑全部在这 97 行**：

```java
// ReActAgent.java L543-563（主路径节选）
if (!stateStore.supportsVersioning() || expectedVersion == AgentStateStore.UNVERSIONED) {
    stateStore.save(userId, sessionId, "agent_state", toSave);       // 非版本后端：直接覆盖
    ...
    return AgentStateStore.UNVERSIONED;
}
long newVersion = stateStore.saveIfVersion(..., toSave, expectedVersion);
if (newVersion != AgentStateStore.UNVERSIONED) {
    slotVersions.put(slot, newVersion);                              // 成功：更新本地版本基准
    return newVersion;
}
stateConflictCount.incrementAndGet();                                // 冲突：进入策略分派
switch (conflictPolicy) { ... }
```

三种策略的完整行为（L564-631）：

| 策略 | 行为 | 适用（`ConflictPolicy.java` L26-32 javadoc） |
|---|---|---|
| `OVERWRITE`（默认） | warn 日志 + 无条件覆盖（`saveIfVersion(UNVERSIONED)`，失败再退 `save`） | 单副本/可容忍覆盖 |
| `FAIL` | 抛 `ConcurrentSessionModificationException`（带 userId/sessionId/key/expectedVersion），**跳过写入** | 配了分布式会话门禁时推荐 |
| `APPEND_MERGE` | **重读最新基线 → `subList(loadedContextSize, ...)` 取本轮新增消息 → 追加到基线 → 以基线版本重试 CAS 一次**；再失败仍抛异常 | 普通聊天轮可开；**压缩/摘要轮不安全**（重写历史的轮次不能只追加） |

`APPEND_MERGE` 是三者中最精巧的：它利用 `CallExecution.loadedContextSize`（20 篇 §4 字段表——载入时的上下文大小）精确切出"本轮新增的消息"，把**全量快照冲突**降维成**增量合并**（类比：两人在同一份文档上各写各的段落，冲突时不必整篇重选——只把"我这轮新写的几段"贴到对方最新版后面）。javadoc 的警告值得抄进团队规范："CAS failures occur at the end of a turn — the reply may already have been streamed and tool side effects may already have run — so the policy cannot roll those back"——**冲突发生在轮末，回复已流出去、工具副作用已发生，任何策略都只是决定"怎么记账"，不能撤销业务效果**。这把幂等性责任又指回了工具作者（21 篇 §4.1 重试的同一结论）。

❓ 一问自查：默认配置（OVERWRITE）下两个副本同时写同一会话，会怎样？（答案：后写者赢、先写者的状态被覆盖——框架 warn 但不报错；生产多副本要么换支持 CAS 的 Redis 后端（冲突仍有裁决），要么接受"同会话同时只在一个副本活跃"的部署约定。）

### 4.1 保存时机与失败路径

`doCall` 的收尾（L1216-1218，20 篇 §3 内核的最后一环）：

```java
// ReActAgent.java L1216-1218
return scope.doCallInner(msgs)
        .onErrorResume(error -> saveStateAfterCallFailure(scope, error))
        .flatMap(result -> saveStateToSession(scope).thenReturn(result));   // 成功：先存后返回
```

- **成功路径**：`saveStateToSession` 完成后才向调用方返回结果——**调用返回 = 状态已落库**（下一次调用换副本也能续上）；
- **失败路径**（`saveStateAfterCallFailure` L511-528）：**中断（InterruptedException）不保存**（保住的是 §20 篇 5.1 的半截消息逻辑，由停机保存器接管）；其他失败**尽力保存**已演进的状态，保存再失败则 `addSuppressed` 挂到原异常上——**原始失败永远优先**，不因落库失败吞掉业务异常。

### 4.2 读取时机：每调用都从 store 重读

一次调用的状态读写全周期（把本篇各节的时机串成一条线）：

读图引导：关注两个"强保证"时刻——调用开始的重读（多副本看最新）与调用返回前的落库（返回即持久）。

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}"}}%%
sequenceDiagram
    autonumber
    participant C as 调用方
    participant A as ReActAgent
    participant ST as AgentStateStore
    participant L as 主循环

    C->>A: call(msg, ctx)
    A->>ST: activateSlot：重读 (userId, sessionId) 的 agent_state
    ST-->>A: 最新快照 + version（记入 loadedVersion/loadedContextSize）
    A->>L: 主循环演进 contextMutable()（原地，20 篇）
    L-->>A: 本轮结果 Msg
    A->>ST: persistAgentStateCas(saveIfVersion, expected=loadedVersion)
    alt 版本相等
        ST-->>A: 新 version → slotVersions 更新
    else 冲突
        ST-->>A: UNVERSIONED → ConflictPolicy 分派
    end
    A-->>C: 返回结果（此时状态已落库）
```

`activateSlotForContext` 的 javadoc（L639-642）："When a AgentStateStore is configured the state is always reloaded from the store at the beginning of each call so that distributed deployments ... see the latest persisted state rather than a stale local cache entry. The per-call cost of one store read is negligible compared to the LLM round-trip."

**`stateCache` 只是同进程加速，不是事实源**——配置了 store 后每次调用开头都重读。这意味着：① 多副本天然读最新（配合先存后返回，会话迁移窗口极小）；② 外部直接改 store（运维修复数据）下一次调用即生效；③ store 读延迟直接加在每次调用的首字节时间上（对比 LLM 往返可忽略，但自研后端别做出 100ms 级的读）。

## 5. 版本迁移：`LegacyStateLoader` 与静默降级

`LegacyStateLoader`（144 行）从 v1 会话键（`memory_messages` + `toolkit_activeGroups`）重建 `AgentState`——20 篇 §2.2 三层加载的第三步。它 javadoc 里的警告是升级 2.x 时最阴的一处（L31-35）：

> Legacy keys carry no 2.0-era PermissionContextState, so callers that need a specific permission context ... must pass it in explicitly — **otherwise the reconstructed state silently falls back to the default permission mode**.

**v1 会话升级后权限上下文静默落回默认模式**——如果 v1 时代你依赖某个特权配置跑批，升级后它会变成 `DEFAULT` 模式，行为收紧而非报错。`loadOrCreateAgentStateForSlot`（20 篇 §2.2）支持传入 `permCtx` 参数正是为了显式补上。迁移 checklist 加一条：**v1 → 2.0 升级后逐会话核对权限模式，别信"能跑就是对的"**。

## 6. 序列化边界与恢复一致性（补充深水）

§1-§5 讲了"存什么、怎么仲裁"，这一节讲**落盘的那一刻到底发生了什么**：JSON 里有哪些字段、缺字段会怎样、原子写保证到哪一层、哪些字段其实没人维护。多副本迁移、版本升级、事后翻盘排查，全部绕不开这四条边界。

### 6.1 磁盘字段全集：11 个持久化字段 + 1 个 transient

`AgentState` 的 `@JsonPropertyOrder`（L46-57）就是磁盘契约的字段清单，逐字段的持久化语义如下：

| JSON 键 | 类型 | 持久化 | 恢复后的语义 |
|---|---|---|---|
| `session_id` | String | 是 | 槽位身份之一；缺失时**重新随机生成**（L82） |
| `user_id` | String | 是（可 null） | null = 匿名租户 |
| `summary` | String | 是 | 压缩摘要；缺失回落 `""` |
| `context` | List<Msg> | 是 | 对话历史；缺失回落空列表 |
| `reply_id` | String | 是 | 回复关联 id；缺失时**重新随机生成**（L86） |
| `cur_iter` | int | 是 | **主 Agent 从不写它**（见下） |
| `shutdown_interrupted` | boolean | 是 | 停机中断的一次性脏标记（见下） |
| `permission_context` | 对象 | 是 | 权限规则/模式；缺失回落默认模式 |
| `tool_context` | 对象 | 是 | 工具组激活状态 |
| `tasks_context` | 对象 | 是 | 任务清单 |
| `plan_mode_context` | 对象 | 是 | 计划模式状态 |
| （不落盘）`interruptControl` | — | **否**（`transient volatile` + `@JsonIgnore`，L79） | 恢复后惰性新建，中断信号不会跨进程"复活" |

两个"有字段但别误用"的成员：

- **`cur_iter` 是序列化字段，但主循环从不递增它**——全仓 `setCurIter` 的唯一调用点在 `SubAgentTool.java` L292（把载入值抄给 live 状态）。`ReActAgent` 的迭代号是方法参数 `iter`，不落盘。所以**别拿 `cur_iter` 当断点游标**；断点语义实际由"上下文里的 pending 工具调用"承担（20 篇 §4.1）。
- **`shutdown_interrupted` 是持久化的一次性标记**：停机保存时由 `ActiveRequestContext.saveState()` 置 true（L78-85）；下次调用在 `doCallInner` 开头被 `checkAndClearShutdownInterruptedForState(state)` 读取并清零（`ReActAgent.java` L1735-1741），命中则丢弃客户端重发的重复输入。它必须持久化，否则进程重启后"去重"就失效；它必须清零，否则正常调用也会被误丢输入。

### 6.2 `Msg` 的多态契约：`role` 是线格式的一部分

`context` 里不是普通 POJO，而是多态 `Msg`。它的 Jackson 契约（`Msg.java` L54-67）：

```java
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.EXISTING_PROPERTY,
        property = "role", visible = true, defaultImpl = Msg.class)
@JsonSubTypes({
    @JsonSubTypes.Type(value = UserMessage.class, name = "USER"),
    @JsonSubTypes.Type(value = AssistantMessage.class, name = "ASSISTANT"),
    @JsonSubTypes.Type(value = SystemMessage.class, name = "SYSTEM"),
    @JsonSubTypes.Type(value = ToolResultMessage.class, name = "TOOL"),
})
```

三个升级含义：① **`role` 的字符串值是磁盘契约**——把 `USER` 改名/删子类型，旧状态文件读出来会退化成基类 `Msg`；② `defaultImpl = Msg.class` 意味着**未知 role 不报错**，而是静默降级成基类（又是"缺省即合法"）；③ `ignoreUnknown = true` 让新增字段对旧版本前向兼容（`JacksonJsonCodec` 也全局关闭了 `FAIL_ON_UNKNOWN_PROPERTIES`，L74），但**删除/改名字段不会报错，只会静默丢值**。跨版本 round-trip 测试必须覆盖"旧文件→新版本→再写回→旧版本读"的完整回路。

### 6.3 "缺省即合法"：最危险的恢复特性

`AgentState.fromJson`（L106-149）对每个入参都做了 `if (x != null)` 判断，缺什么就用 Builder 默认值补什么——包括**重新生成 `sessionId`/`replyId` 两个 UUID**、把 `context` 补成空列表、把权限上下文补成默认模式。配合全局"忽略未知字段"，后果是：**一份被人工删掉部分字段、或来自不同 schema 的 JSON，只要还能解析，就会变成一个"看起来合法"的状态**——历史静默清空、权限静默回落默认模式、身份 id 静默换新，全程没有异常。

这与 §5 的 `LegacyStateLoader` 是同一类问题的两个入口：迁移缺字段落默认、损坏文件缺字段也落默认。工程对策：加载后做**一致性断言**（`context` 是否为空、`session_id` 是否等于槽位 key、权限模式是否符合预期），并在状态里加 `schema_version`/校验和——框架当前没有这两个字段，属于自研后端的必加项。

对照之下，**语法坏 JSON 反而会响亮失败**：`JsonFileAgentStateStore.get` 只捕获 `IOException`（L166-180），Jackson 解析异常会一路抛到 `activateSlotForContext`，调用在模型请求前就失败。**能解析但缺字段的损坏，比不能解析的损坏更危险。**

### 6.4 原子替换 ≠ 持久化

`JsonFileAgentStateStore.save` 先写 `<key>.json.tmp`，再 `Files.move(..., ATOMIC_MOVE, REPLACE_EXISTING)`（L318-328）。这保证**读者永远看不到半写文件**，但只到"原子可见"这一层，不等同于"已落盘"：

1. **没有 `fsync`**：`ATOMIC_MOVE` 只保证目录项替换的原子性，不保证文件内容已刷到磁盘；突然断电仍可能丢最后一次写。
2. **`.tmp` 文件名是确定的**：两个进程同时写同一会话，会竞争同一个 `.tmp` 路径，互相截断对方正在写的临时文件。
3. **没有跨进程锁**：两个副本各自"原子替换"，最终仍是 last-writer-wins，只是每次写入本身不撕裂。

所以 §3.2 的结论可以更硬：**JsonFile 是单写者后端**——同一会话同一时刻只允许一个进程写。多副本共享目录不只是"没有 CAS"，连文件级安全都不成立。

### 6.5 list 存储的抽样哈希：只适合追加，不适合原地改

`ListHashUtil.computeHash` 为了避开 O(n) 遍历，对超过 5 个元素的列表只采样 5 个位置：`[0, n/4, n/2, 3n/4, n-1]`（L110-121），再加列表长度。`needsFullRewrite`（L147-180）用这个哈希判断"已有前缀有没有被改过"：没改且变长 → 只追加新元素；改过/变短/无哈希 → 全量重写。

推论：**如果某个元素的原地修改恰好落在未采样位置，且列表长度不变、5 个采样点也没变，哈希就不变，增量追加路径会认为"没有修改"——磁盘上的旧值永远不会被更新。** 因此 `save(..., List)` 只适合**只追加的日志型数据**；任何"会改历史元素"的列表状态必须走全量重写，或自己实现可靠变更检测。`agent_state` 是单对象 `save`（全量替换），不受此影响——这也解释了为什么框架把最重要的状态放在单对象里、把日志放在 list 里。

### 6.6 `APPEND_MERGE` 的真实合并范围：只有两样

§4 说压缩轮不能开 `APPEND_MERGE`，源码给出的原因比"重写历史"更具体（`ReActAgent.java` L595-621）：

```java
// ReActAgent.java L597-616（节选）
VersionedState<AgentState> latest = stateStore.getVersioned(...);
AgentState baseline = latest.isPresent() ? latest.value() : freshState(...);
List<Msg> local = toSave.getContext();
if (loadedContextSize >= 0 && loadedContextSize < local.size()) {
    List<Msg> appended = local.subList(loadedContextSize, local.size());
    baseline.contextMutable().addAll(appended);          // 只合并 context 增量
}
baseline.setPermissionContext(toSave.getPermissionContext());   // 只额外合并权限
long merged = stateStore.saveIfVersion(..., baseline, latest.version());
```

**冲突时被保留的本地改动只有两样：`context` 的新增尾部、`permissionContext`。** `summary`（压缩摘要）、`toolContext`（工具组激活）、`tasksContext`（任务清单）、`planModeContext`（计划模式）、`replyId`、`shutdownInterrupted` 全部使用"最新基线"的旧值——本轮对它们的修改在冲突中静默丢失。所以判据要升级为：**只要本轮改过 context 之外的任何状态，`APPEND_MERGE` 就不安全**，不只是压缩轮。

### 6.7 恢复一致性自检清单

上线前对每个状态后端跑这五项（都能用日志/接口观察）：

1. **round-trip**：`toJson()` → `fromJsonString()` → 逐字段比对（尤其 `context` 的消息 role/块类型、权限模式）；
2. **缺字段演练**：手工删掉 `context`/`permission_context` 再加载，确认你的加载层能识别"这不是正常空状态"；
3. **截断演练**：把 JSON 截掉后半段，确认是"响亮失败"而不是"空历史继续跑"；
4. **并发写演练**：两个进程对同一会话交替写，确认后端要么有 CAS 拒绝、要么部署上根本不允许（JsonFile）；
5. **版本回滚演练**：新版本写出的文件用旧版本读一遍，确认 role/字段的降级行为可接受。

❓ 一问自查：状态文件能正常解析，就说明恢复是安全的吗？（答案：不。`fromJson` 对缺字段一律补默认值，`context` 缺失会得到空历史、权限缺失会回落默认模式，全程无异常；必须做加载后一致性断言和 schema 版本校验。）

## 7. 转译到 Spring AI / Java 生态

| AgentScope 的做法 | Spring AI 2.0 对应物 | 取经点 |
|---|---|---|
| 全量快照 + 整存整取 | `ChatMemory` 的按窗口消息读写 | 快照式自研（教程 23 的 Map 重建范式）时可参考其"调用末一次落库"的写入时机——写放大换实现简单 |
| `UNVERSIONED` 哨兵 + CAS 返回值判定 | 需自研（ChatMemoryRepository 无版本概念） | 多副本会话状态的第一等公民是版本号；接口默认降级 + 显式 `supportsVersioning()` 的兼容设计值得抄 |
| `APPEND_MERGE` 用 loadedContextSize 切增量 | 需自研 | "载入时记基线、冲突时切增量"是把全量快照冲突降维成增量合并的通用技巧 |
| 先存后返回 / 失败尽力存且原异常优先 | 需自研 | 调用返回即落库的强保证 + `addSuppressed` 不吞业务异常，是持久化层与调用方的正确契约 |
| Legacy 静默落默认的教训 | — | 迁移代码里"缺失字段给默认值"必须配合迁移 checklist，静默兜底是最贵的 bug |

## 8. 适用与不适用

**适用**：多副本部署前评估状态后端（版本支持是硬门槛）；自研 `AgentStateStore` 实现（以 InMemory 为语义参照）；排查"会话状态被覆盖/迁移后权限变了"类问题。

**不适用**：单机 JsonFile 部署不用纠结本篇的 CAS 细节（无版本、无冲突，行为就是 last-writer-wins）；压缩/摘要的内部机制在 24 篇（compaction 管线），本篇只关心它写入 `summary` 字段；Redis 扩展的配置在 07/15 篇。

## 9. 小结

金句：**状态管线的全部复杂度都在"两个副本同时想写同一个会话"——框架的答案是三层递进：设计上让同会话调用排队（串行门），存储上用版本号裁决（CAS），裁决不了用策略收尾（三种 ConflictPolicy）；而所有策略都只能决定怎么记账，撤不掉已经发生的业务效果。**

合上书自测：

1. `AgentState` 的六类状态分别被主循环的哪些机制读写？
2. `saveIfVersion` 的三态语义？`UNVERSIONED` 哨兵同时表达哪两种含义？
3. 默认 JsonFile 后端支持 CAS 吗？多副本下它的实际行为是什么？
4. `APPEND_MERGE` 怎么切出"本轮新增"？为什么压缩轮不能开它？
5. 保存时机上"先存后返回"保证了什么？中断为什么不走普通保存？
6. `stateCache` 是事实源吗？配置 store 后的读取行为是什么？
7. v1 会话升级到 2.0 时哪个字段会静默降级？怎么显式补救？
8. `AgentState` 的 11 个持久化字段里，哪个主 Agent 从不维护？为什么不能拿它做断点游标？
9. "能解析但缺字段"的损坏为什么比"不能解析"更危险？`fromJson` 对缺失字段做了什么？
10. `APPEND_MERGE` 冲突时到底保留了本地哪两样？哪些改动会静默丢失？

下一钩子：状态里的 `context` 会越长越大——HarnessAgent 怎么把它压回去、记忆怎么策划、大工具结果怎么卸载，下一篇进 harness 层拆组装与记忆压缩管线。

---

**变更史**：2026-10-15 初版（state 包 16 类精读；persistAgentStateCas 三策略完整实现为源码实证；JsonFile 后端不支持 CAS 为 grep 全文核实的反向实证）。2026-10-15 初学者适配（定位加"何时来读"指引 + 存档/写放大/文档合并类比 + 一处一问自查；技术层零回退）。2026-10-24 知识深化（新增 §6 序列化边界：11 字段契约、Msg 多态、缺省即合法、原子写边界、抽样哈希、APPEND_MERGE 合并范围、恢复一致性清单；§7-§9 顺延）。
