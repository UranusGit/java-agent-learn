# 源码深读：HarnessAgent 组装与记忆压缩管线

> **定位**：源码深读系列第 5 篇——跨过 core/harness 边界：`HarnessAgent`（2922 行）怎么在 `ReActAgent` 之上组装出 17 个中间件的产品级管线，以及其中最复杂的一条——记忆与压缩管线（`CompactionMiddleware` → `ConversationCompactor` 728 行 → `MemoryFlushManager`）：动态阈值怎么算、安全切点怎么防劈开工具调用对、滚动摘要怎么复合、大结果怎么在 80K 字符处卸载。读者画像与时机：**初学者先读 09 篇会配压缩即可**；调压缩参数前（"阈值到底按什么算的"）、自定义中间件想插进 Harness 管线时、或想学"门面 + 默认装配"这种产品级封装手艺时，回来读本篇——§1 的门面揭示与 §4 的安全切点是两处最值得学的设计。前置阅读：[教程 26-AgentScopeJava框架/09-记忆与上下文工程]、01 篇（HarnessAgent 用法）、20/22 篇（主循环与中间件链）。实证基线：本地 sources jar `agentscope-harness-2.0.3-sources.jar`。

## 1. HarnessAgent 的真实身份：ReActAgent 的配置门面

09 篇说过"HarnessAgent = ReActAgent + 工程能力全家桶"，源码形态比这句话还简单——`HarnessAgent.Builder` 内部**直接持有一个 `ReActAgent.Builder`**：

```java
// HarnessAgent.java L1192
private final ReActAgent.Builder inner = ReActAgent.builder();
```

用户在 Harness 层调的 `middleware()` 同时把中间件塞进两个列表（L1586-1592）：

```java
// HarnessAgent.java L1586-1592
public Builder middleware(MiddlewareBase middleware) {
    if (middleware != null) {
        middlewares.add(middleware);
        inner.middleware(middleware);
    }
    return this;
}
```

**HarnessAgent 不是另一种 Agent，是"替你按条件配好中间件（最多 17 个）的 ReActAgent"**（条件装配的真相见 §7.1）。javadoc（L147 附近）也点明：要裸核就用 `ReActAgent.builder()` 直连。这个分层给我们的启示：产品级封装的正确姿势不是继承扩展，而是**门面 + 默认装配**——用户层 API 收敛为业务语义（`workspace()`/`compaction()`/`skillRepository()`），装配复杂度全部收在门面 build 里。

## 2. 十七个中间件的装配序列

`HarnessAgent.build()` 里按代码顺序装配（L2427-2860）——22 篇讲过 harness 中间件全部走默认 `order()=1`（`HarnessRuntimeMiddleware` 是纯标记接口 `extends MiddlewareBase {}`，无 order 覆写），稳定排序保持注册顺序，**所以 build 里的代码顺序就是运行期的洋葱内外顺序**：

| # | 中间件 | 职责 | 教程锚 |
|---|---|---|---|
| 1 | `SandboxLifecycleMiddleware` | 沙箱创建/快照/销毁随调用生命周期 | 11/17 篇 |
| 2 | `AgentTraceMiddleware` | 观测 span（Harness 层默认开启） | 18 篇 |
| 3 | `WorkspaceContextMiddleware` | 工作区上下文注入 | 08 篇 |
| 4 | `AtPathExpansionMiddleware` | `@路径` 展开为文件内容 | 08 篇 |
| 5 | `TranscriptMiddleware` | 分段执行记录（审计素材） | 07/17 篇 |
| 6 | `MemoryFlushMiddleware` | 对话→长期记忆的 flush | 09 篇 |
| 7 | `MemoryMaintenanceMiddleware` | 记忆维护（consolidation 等） | 09 篇 |
| 8 | `CompactionMiddleware` | **上下文压缩（本篇主角）** | 09 篇 |
| 9 | `ToolResultEvictionMiddleware` | 大工具结果卸载 | 09 篇 |
| 10 | `InboxMiddleware` | 异步消息收件箱 | 10 篇 |
| 11 | `TeamsMiddleware` | 团队协作模式 | 10 篇 |
| 12 | `SubagentsMiddleware`（或 Dynamic 版） | 子 Agent 编排 | 10 篇 |
| 13 | `AsyncToolMiddleware` | 工具异步执行与回执 | 04 篇 |
| 14 | `PlanModeMiddleware` | 计划模式 | 12 篇 |
| 15 | `SkillUsageMiddleware` | 技能使用跟踪 | 11 篇 |
| 16 | `SkillCuratorMiddleware` | 技能策展（自学习） | 11 篇 |
| 17 | `HarnessSkillMiddleware` | 技能加载 | 11 篇 |

读这张表的正确方式：**它就是 09 篇"Harness 记忆管线"的源码索引**——记忆三件套（flush/maintenance/compaction）+ 卸载件（eviction）在位置 6-9 连续排布，且都在 `TranscriptMiddleware`（审计）之后、子 Agent 件之前。22 篇的"隐式挂载 vs 用户配置"在这里的反面印证：**Harness 层的能力全部是显式中间件，你甚至可以在 builder 里插自己的中间件到它们之间**（顺序由你调 `middleware()` 的时机决定——在 build 之前注册的用户中间件按稳定排序与它们并列）。

门面与 17 个内置件的组装关系一张图钉住——读图引导：门面不是继承是组装——你注册的每个中间件被**同时**塞进 Harness 自己的列表和 inner 的列表（虚线双登记），build 时 17 个内置件按上表序号进洋葱，注册顺序即运行期内外顺序：

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}", "flowchart": {"curve": "basis", "wrappingWidth": 300, "nodeSpacing": 14, "rankSpacing": 22}}}%%
flowchart LR
    U["你：builder.middleware(mw)"] --> HA["HarnessAgent.Builder<br/>（配置门面）"]
    U -.同一调用双登记.-> IN["inner = ReActAgent.builder()<br/>（L1192 直接持有）"]
    HA --> BUILT["build()（L2427-2860）：<br/>17 个内置中间件按代码顺序进洋葱"]
    IN --> BUILT
    BUILT --> PROD["产品 = 配好洋葱的 ReActAgent<br/>（要裸核走 ReActAgent.builder() 直连）"]
```

## 3. `CompactionMiddleware`：挂在 onReasoning 上的动态阈值

压缩不是后台定时任务，而是**每次推理前的前置检查**（javadoc L39："Fires on onReasoning"）——模型每次被调用前，管线先问一句"该压了吗"。

**动态阈值**（javadoc L49-53）是 09 篇"压缩触发"的精确机制：

```text
triggerTokens = 0（动态模式，默认）
  → 有效阈值 = model.getContextWindowSize() − reserved   // reserved 默认 20_000
  → 模型不报上下文窗口 → 退 FALLBACK_TRIGGER_TOKENS
```

**为什么是"窗口 − 预留"而不是"窗口"**：压缩发生在**请求发出前**，摘要调用本身还要消耗输出 token、本轮回复也要空间——`reserved=20K` 就是给"压缩后的第一轮"留的工作空间。这个设计把"上下文溢出"从运行时错误变成了**预测性治理**：永远在溢出前一轮动手。09 篇"triggerMessages(50) 与 triggerTokens 二选一"的完整语义：两者任一命中即触发（`shouldCompact` L217-234 是 OR 关系）。

触发了做什么？五步（javadoc L40-48 原文次序）——读图引导：从上往下是触发后的动作时序，注意五步的落点各不相同：记忆、存档、摘要、上下文、下游输入各去一处。

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}"}}%%
sequenceDiagram
    autonumber
    participant MW as CompactionMiddleware（onReasoning 触发）
    participant MEM as 长期记忆（memory/）
    participant WS as 会话存档（JSONL）
    participant LLM as 摘要 LLM
    participant ST as AgentState.context

    MW->>MEM: ① flush 长期记忆（前缀 → memory/，best-effort）
    MW->>WS: ② offload 全对话 → 会话 JSONL 存档
    MW->>LLM: ③ 摘要请求（前缀 + 旧摘要）
    LLM-->>MW: 结构化总结
    MW->>ST: ④ 替换 context = [summaryMsg] + 保留尾部
    MW->>MW: ⑤ 重建下游 ReasoningInput = system + summary + tail
    Note over MW: 继续本轮推理
```

## 4. `ConversationCompactor`：切分的安全学

`compactIfNeeded`（L92-211）是压缩的执行体，签名先注意一个契约（javadoc L82-83）："Only conversation messages (non-SYSTEM) should be passed. The caller must separate system messages before invoking and re-prepend them after"——**系统消息不参与压缩**，调用方（CompactionMiddleware）负责摘出来再放回去（§2 五步图的 ⑤）。

### 4.1 非 LLM 预处理先行（L103-108）

```java
// ConversationCompactor.java L105-108
List<Msg> messages =
        pruneToolResults(
                truncateArgs(conversationMessages, config.getTruncateArgsConfig()),
                config.getPruneConfig());
```

压缩管线第一步**不花一分钱 LLM 预算**：先截断超长工具入参（`truncateArgs`，L648-708 按配置规则裁 `ToolUseBlock` 的 input）、再聚合修剪旧工具结果（`pruneToolResults`）。很多对话的 token 大头是工具 I/O 而非对话文本——**先做免费的减法，再决定要不要花钱摘要**。`CompactionConfig` 的 `truncateArgsConfig`/`pruneConfig` 两个字段（L129-130）就是这两步的开关——**注意默认只有 `pruneConfig` 开启，`truncateArgsConfig` 默认 null（不截断）**，§7.3 有默认值全貌。

### 4.2 切点：token 二分 + 工具对回溯（L245-336）

切分前缀（要摘要的）与尾部（原样保留的）有两级保护：

1. **token 模式二分**（`findTokenBasedCutoff` L257-278）：找"尾部 token 数 ≤ keepTokens"的最早索引——对消息序列**二分搜索**（二分白话：每次砍一半猜——100 条消息最多猜 7 次就定位，比从头数快得多），不是线性扫描；`keepTokens` 还带 `keepTokensMin/Max/Ratio` 三重钳制（`CompactionConfig` L123-125：最少保 2000 token，防止"保尾部"缩到没意义）；
2. **安全切点回溯**（`findSafeCutoffPoint` L296-336）：切点落在 `TOOL` 角色消息上时，**收集切点起的连续工具结果 id、回溯找到配对的 ASSISTANT 工具调用消息，把切点移到它之前**——绝不允许"工具调用被摘要掉、工具结果留在尾部"的孤儿对（那会让模型看到没有因的结果，API 也会拒绝）。没有 id 可配时干脆越过全部 TOOL 消息（L318-319）。

这条"ASSISTANT/TOOL 对不可劈"的约束与 20 篇 §4.1 恢复路的 pending 语义同源：**对话历史的最小完整单元是"调用+结果"对，不是单条消息**——类比病历：只有"处方"没有"诊断"的半张纸毫无价值还误导人。自研上下文管理时把它当铁律。

❓ 一问自查：如果切点恰好落在一批工具结果上，框架怎么处理？（答案：回溯——找到与这批结果配对的 ASSISTANT 工具调用消息，把切点移到它**之前**，让整对一起进"被摘要的前缀"；没有 id 可配时干脆越过全部 TOOL 消息，绝不留下"只有结果没有调用"的孤儿。）

### 4.3 滚动复合摘要（L121-124）

```java
// ConversationCompactor.java L121-124（注释原文）
// Keep prior summaries in the summarization input so each compaction builds on the
// previous one, but exclude them from memory flushing to avoid duplicate extraction.
List<Msg> summaryInput = new ArrayList<>(messages.subList(0, cutoff));
List<Msg> flushInput = filterSummaryMessages(summaryInput);
```

第 N 次压缩的摘要输入**包含前 N−1 次的摘要**——每次压缩都是在上次总结之上的增量提炼（信息不因压缩丢失，只是层层浓缩）；但 flush 长期记忆时**排除旧摘要**——同一段对话的记忆抽取只做一次（flushInput 是滤掉摘要后的原始消息）。**同一份数据在两条管线里的不同裁剪**，是双记忆系统（09 篇 memory/ 流水账 vs MEMORY.md 策划本）不重复劳动的关键。

摘要消息本身（`buildSummaryMessage` L454+）带确定性 id（`buildSummaryMessageId` 按内容生成）——**内容不变则 id 不变**，重复压缩不会在历史里堆出多个等价摘要。

### 4.4 best-effort 哲学：压缩不能因辅助功能而失败

flush 步与 offload 步的失败处理完全同构（L140-150 与 L171-180）：**中断（InterruptedException）向上抛**（停机语义优先，18 篇）、**其他异常 warn 后继续**——flush 失败照样压缩（丢一次记忆抽取机会）、offload 失败用空路径（摘要消息不带存档引用）。`Mono<Void> flushStep.then(Mono<String> offloadStep).flatMap(...)` 的串联（L186-188）把两条 best-effort 链自然接在主链上。

对比 23 篇状态管线的"失败要尽力保存"：**核心功能失败要兜住、辅助功能失败要让路**——两条管线对"失败"的分级处理是同一哲学的正反面。

## 5. `ToolResultEvictionConfig`：80K 阈值族的精确出处

09 篇"大结果卸载（80K 阈值）"的常量级证据（L37-66）：

```java
// ToolResultEvictionConfig.java（常量节选）
/** Trigger at 80,000 characters (~20 K tokens at 4 chars/token) */
public static final int DEFAULT_MAX_RESULT_CHARS = 80_000;
public static final int DEFAULT_PREVIEW_CHARS = 2_000;
public static final String DEFAULT_EVICTION_PATH = "large_tool_results";
public static final Set<String> DEFAULT_EXCLUDED_TOOLS = ...;   // 默认排除集
```

四个默认值连读就是完整策略：**单条工具结果超 80K 字符（≈20K token，按 4 字符/token 估）→ 正文卸载到工作区 `large_tool_results/` 目录 → 上下文里只留 2000 字符预览（模型知道"有什么"并可用文件工具去读全文）→ 某些工具（排除集）永不卸载**。注意单位是**字符**不是 token——避免对每条工具结果跑 tokenizer（性能），用字符数近似。`ToolResultEvictionMiddleware` 挂的位置（装配表 #9，compaction 之后）也说明分工：**eviction 管单条结果的"体量"，compaction 管整体历史的"条数"**——两个正交的上下文治理维度：

读图引导：上下文是个长方体——eviction 沿"单条厚度"切割，compaction 沿"历史长度"切割，互不替代、组合生效。

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}", "flowchart": {"curve": "basis", "wrappingWidth": 280, "nodeSpacing": 14, "rankSpacing": 22}}}%%
flowchart LR
    CTX["上下文<br/>（消息序列）"] --> EV["Eviction（#9）<br/>单条 > 80K 字符<br/>→ 正文卸载留 2K 预览"]
    CTX --> CP["Compaction（#8）<br/>整体超阈值<br/>→ 前缀变摘要保尾部"]
    EV --> R["上下文回归预算内<br/>（细节在工作区可取回）"]
    CP --> R
```

## 6. 记忆管线三件套与 session 归档

- **`MemoryFlushManager`**（362 行）：flush（对话 → 记忆条目）与 offload（全对话 → 会话 JSONL）的执行者；`resolveOffloadPath`（L188 javadoc）给压缩层提供存档路径——§4.3 摘要消息里嵌的就是它；
- **`MemoryConsolidator`**（385 行）：记忆的"策划"——把零散记忆条目合并、去重、升级（09 篇"三处 LLM 调用"中的 consolidation）；
- **`MemoryBackgroundTasks`**（88 行）：后台记忆任务调度（把 flush/consolidation 挪出关键路径的形态）；
- **`memory/session/` 四件**：`SessionTree`/`SessionEntry`（会话树归档）、`SessionTranscriptWriter`（JSONL 写入）、`SessionFreshnessEvaluator`（新鲜度评估，驱动记忆衰减）——07 篇 Transcript 与 09 篇记忆演化的源码落点。

**三处 LLM 调用的成本结构**（09 篇"降本三件套"的依据）：flush 一次 + consolidation 一次 + compaction 摘要一次，全部可以换小模型（`CompactionConfig.model` 字段 L131——压缩模型可与主模型不同，09 篇"辅助调用用小模型"的配置点）。

## 7. 装配的真实条件与压缩的三级降级（补充深水）

§2 给的是"17 个中间件"的清单，§4 给的是"best-effort"的原则。这一节把两处补成可操作的真相：**17 是上限不是恒定值**（装配有大量条件），**"压缩失败"不是一个结果而是三级降级**（跳过 / 占位摘要 / 整个管线跳过），而且最坏的一级会把前缀从上下文里换掉。

### 7.1 "17 个"是最大集：条件装配与默认值

`HarnessAgent.build()` 的中间件段（L2459-2870）是一串 `if`，不是固定列表。关键开关与默认值（Builder 字段 L1221-1250）：

| 中间件 | 装配条件（源码位置） | 默认 |
|---|---|---|
| `SandboxLifecycleMiddleware` | 配了 `sandboxFilesystemSpec`（L2427、L2465-2466） | 不装 |
| `AgentTraceMiddleware` | `agentTracingLogEnabled`（L2468-2469） | **装**（true，L1221） |
| `WorkspaceContextMiddleware` | `!disableWorkspaceContext`（L2473-2484） | 装 |
| `AtPathExpansionMiddleware` | `!disableAtPathExpansion`（L2486-2487） | 装 |
| `TranscriptMiddleware` | `!disableTranscript`（L2490-2505） | 装 |
| `MemoryFlushMiddleware` / `MemoryMaintenanceMiddleware` | `memoryModel != null && !disableMemoryHooks`（L2509-2543） | 装（memoryModel 默认取主模型） |
| `CompactionMiddleware` | `!disableCompaction && compactionConfig != null && compactionModel != null`（L2547-2553） | 装（`CompactionConfig.builder().build()`，L1222） |
| `ToolResultEvictionMiddleware` | `!disableToolResultEviction && toolResultEvictionConfig != null`（L2556-2558） | 装（defaults，L1224） |
| `InboxMiddleware` | `messageBus != null`（L2560-2561；filesystem 存在时自动建 workspace bus，L2453-2457） | 视 filesystem |
| `TeamsMiddleware` | `teamsModeClient != null && teamsModeContext != null`（L2565-2571） | 不装 |
| `SubagentsMiddleware` / Dynamic 版 | `!leafSubagent && !disableSubagents && model != null`（L2579-2603） | 装 |
| `AsyncToolMiddleware` | `messageBus != null && asyncToolTimeout != null`（L2612-2614） | 视配置 |
| `PlanModeMiddleware` | 显式启用计划模式（L2685 附近） | 不装 |
| 技能三件套 | 配了技能仓库 / 启用了动态技能（L2781-2868） | 不装 |

所以"默认 17 个"是误读：**有模型、有默认 workspace 的普通配置大约装 9-12 个；沙箱、团队、计划模式、技能都要显式能力才会出现。** 排查"某个能力没生效"时，第一步不是看中间件代码，而是看它对应的 `if` 条件是否成立。

### 7.2 用户中间件在洋葱的哪一层？

`HarnessAgent.Builder.middleware()` 做了一件容易被忽略的事（L1586-1592）：

```java
// HarnessAgent.java L1586-1592
public Builder middleware(MiddlewareBase middleware) {
    if (middleware != null) {
        middlewares.add(middleware);
        inner.middleware(middleware);     // 立刻写进 ReActAgent.Builder 的列表
    }
    return this;
}
```

而 Harness 自己的中间件是在 `build()` 里**之后**才逐个 `inner.middleware(...)` 追加的。全仓没有任何中间件覆写 `order()`（grep 只有 `MiddlewareBase` 的默认实现），所以所有中间件都是 `order=1`，稳定排序保留注册顺序——**用户在 build 前注册的中间件，全部排在 Harness 中间件之前 = 洋葱更外层**。

行为含义：你的 `onReasoning` 在压缩（#8）**之前**看到消息、在压缩**之后**拿到 `next` 的返回；要观察压缩后的输入，得把 `order` 设为 0（排到所有 order=1 的内侧）——但这也会让你排到权限、观测等所有框架中间件内侧，通常不建议。更稳的做法是：**要改压缩前输入 → 默认位置；要改压缩后输入 → 在 `onReasoning` 里调 `next` 之前自己再压一次，而不是抢层级。**

### 7.3 阈值解析的三个边界

`CompactionMiddleware.resolveEffectiveConfig`（L155-218）在每次推理前把配置里的动态值算成具体数字，三个边界必须知道：

1. **`triggerTokens=0` 是"动态"不是"关闭"**：有效阈值 = `contextWindow - reserved`；若模型不报窗口 → `FALLBACK_TRIGGER_TOKENS = 160_000`（`CompactionConfig.java` L67）。
2. **`reserved >= contextWindow` 会钳制到半个窗口**：`effectiveTrigger = max(1, contextWindow/2)` 并打 warn（L169-181）——否则每次调用都触发压缩、"压完还是超"。小窗口模型（如 8K）配默认 `reserved=20_000` 就会命中这条。
3. **`keepTokens=-1` 是动态保留比例**：`clamp((contextWindow-reserved) × 0.25, 2000, 8000)`（L199-212）；模型不报窗口时 `effectiveKeep=0`，切回按条数保留 `keepMessages`（默认 20）。

默认值全貌（`CompactionConfig.Builder` L273-283）：`triggerMessages=50`、`triggerTokens=0`、`reserved=20_000`、`keepMessages=20`、`keepTokens=-1`、`keepTokensMin/Max=2_000/8_000`、`keepTokensRatio=0.25`、`flushBeforeCompact=true`、`offloadBeforeCompact=true`。**注意 `truncateArgsConfig` 默认是 null**——§4.1 说的"截断超长工具入参"默认并不发生，需要显式传 `truncateArgsConfig` 才启用；默认开启的免费减法只有 `pruneConfig`。

### 7.4 压缩不是"成功/失败"二值：三级降级

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    T["compactIfNeeded"] --> C{"cutoff <= 0?"}
    C -->|是| SKIP0["跳过本轮压缩<br/>（上下文不变）"]
    C -->|否| F["flush（默认开）"]
    F -->|失败非中断| W1["warn 后继续"]
    F --> O["offload 到会话 JSONL（默认开）"]
    O -->|失败非中断| W2["warn，摘要不带存档路径"]
    O --> S{"摘要 LLM 调用成功?"}
    S -->|成功| OK["真摘要 + 尾部"]
    S -->|空白| P1["占位 '(Summary unavailable)'"]
    S -->|异常| P2["占位 '(Summarization failed: ...)'"]
    P1 --> REPL["仍替换 context = 占位摘要 + 尾部"]
    P2 --> REPL
    F -->|InterruptedException| ERR["向上抛，不降级"]
    O -->|InterruptedException| ERR
    T -->|其他未预期异常| SKIP1["CompactionMiddleware 捕获<br/>跳过压缩继续推理"]
```

逐级拆开：

- **第 0 级：切点无效就跳过**（`ConversationCompactor.java` L116-119）。`cutoff <= 0` 意味着"整个对话都该保留"，返回 `Optional.empty()`，上下文原样不动——这是真正的"没压"。
- **第 1 级：辅助步骤失败让路**（L140-150、L171-180）。flush/offload 失败只 warn，主链继续；但 `InterruptedException` 必须穿透（停机优先）。
- **第 2 级：摘要失败仍然替换前缀**（L344-382）。这是最容易被误读的一级：`summarizePrefix` 对空白返回 `"(Summary unavailable)"`、对异常返回 `"(Summarization failed: ...)"`（L375-382），`compactIfNeeded` 随后**照样构造摘要消息、照样把 `[占位摘要] + tail` 写回 context**（L197-201）。也就是说，**摘要 LLM 挂了不等于"压缩没做"，而是"旧前缀被一句失败说明替换掉了"**。默认 `offloadBeforeCompact=true` 时全文还在会话 JSONL 里、摘要消息里带路径，模型可以回读；如果 offload 也失败，前缀就从上下文里彻底消失（只能靠记忆层的 flush 结果）。生产建议：**offload 开关不要关**，它是摘要失败时的唯一兜底。
- **第 3 级：未预期异常才整段跳过**（`CompactionMiddleware.java` L114-127）。`compactIfNeeded` 抛出非中断异常时，`onErrorResume` 返回 `Optional.empty()`，本轮不压缩、继续推理；而下游 `next.apply(...)` 的推理异常不会被这个 `onErrorResume` 接住（它在 `flatMapMany` 之前），会正常向上传播。

还有一个静默分叉：`applyToContext` 在 `AgentState` 为 null 时只 warn、不更新状态（`CompactionMiddleware.java` L220-228），但本轮仍然用压缩后的消息去调模型——下一轮又从完整历史开始，压缩等于白做。`RuntimeContext.resolveAgentState` 正常不会返回 null，但自定义中间件/子 Agent 场景值得断言。

### 7.5 压缩的 token 估算成本

`TokenCounterUtil.calculateToken` 用 **2.5 字符/token** 的混合中英文近似（`TokenCounterUtil.java` L49），外加每条消息 5 token、每个工具调用 10 token、每个工具结果 8 token 的结构开销（L52-58）。`findTokenBasedCutoff` 的二分查找每次迭代都会对"后缀子列表"重新跑一遍 `calculateToken`（`ConversationCompactor.java` L257-278）——复杂度是 **O(n log n) 次字符统计**，不是 O(log n)。这只在触发压缩时发生，但长会话下仍可能吃掉几十毫秒到几百毫秒；对延迟敏感的入口，把它当成"压缩轮的首 token 额外成本"预算。

### 7.6 生产参数的一句话判据

- **默认值适合"普通对话、模型报窗口"**：50 条或窗口−20K 触发，保留约 25%（钳在 2K-8K）；
- **工具输出巨大的编码 Agent**：显式启用 `truncateArgsConfig`（默认关），并调低 `protectTokens`/`maxOutputChars`，让免费减法先干活；
- **小窗口模型**：`reserved` 必须小于窗口，否则会命中"半个窗口"钳制并每轮告警；
- **不能接受摘要失败丢前缀**：保持 `offloadBeforeCompact=true`，并把 `CompactionConfig.model` 指到一个稳定的小模型；
- **要观察压缩是否发生**：日志里认 `Compaction triggered: ...` / `Compaction complete: ...` / `Compaction failed, continuing without compaction` 三类行。

## 8. 转译到 Spring AI / Java 生态

| AgentScope 的做法 | Spring AI 2.0 对应物 | 取经点 |
|---|---|---|
| 门面 + 默认装配（inner ReActAgent.Builder） | `ChatClient`（门面）+ ChatOptions/Advisors（装配） | 产品级封装用"门面替用户配齐默认管线"，裸核 API 保留给高级用户——两条路线本体系 05/26 夹各走一边 |
| 压缩挂 onReasoning 前置检查 + 动态阈值（窗口 − reserved） | 无内置（需自研 Advisor，教程 23 的 ChatMemory 重建范式） | "在溢出前一轮动手 + 给压缩后第一轮留 reserved"是预测性上下文治理的最小正确实现 |
| ASSISTANT/TOOL 对不可劈的安全切点 | 需自研 | 任何做历史裁剪的代码都要有"最小完整单元"概念；对 Spring AI 是"AssistantMessage(toolCalls) 与 ToolResponseMessage 成对" |
| 滚动复合摘要 + flush 排除旧摘要 | 需自研 | 压缩叠加不丢信息、记忆抽取不重复——双管线对同一数据不同裁剪 |
| 80K 字符卸载 + 2K 预览 | 需自研 | "正文落盘 + 预览留上下文 + 模型可取回"三件套，是长工具结果的通用治理模板（项目 05 的 toolhub 大结果治理可对照） |
| best-effort 辅助步（中断穿透、异常 warn 继续） | Reactor `onErrorResume` 惯用法 | 辅助功能的失败不该阻断主链，但**停机中断必须穿透**（`containsInterruptedException` 检查）——18 篇优雅停机在应用代码层的同款写法 |

## 9. 适用与不适用

**适用**：长会话场景调压缩参数前想理解阈值语义（`triggerTokens=0` 的动态模式默认开启）；自研上下文治理/记忆系统找参照实现；排查"摘要后模型忘了早期约定/工具结果变预览"类问题的机制根源。

**不适用**：短对话场景压缩永不触发（默认阈值不命中），本篇是背景知识；记忆的双层模型与提示词配方在 09 篇（本篇讲执行管线不重讲概念）；技能/子 Agent 中间件的内部（#10-17）在 10/11 篇，本篇只给装配位置。

## 10. 小结

金句：**HarnessAgent 的 2922 行可以压缩成一句话——"替你把 17 个中间件按正确顺序装进 ReActAgent"；而压缩管线的全部巧思，是让上下文在溢出前一轮被"免费的减法 + 一次摘要调用"接住，旧的对话变总结、大的结果变预览，什么都没丢，只是换了存放的层级。**

合上书自测：

1. HarnessAgent 与 ReActAgent 的真实关系？为什么用门面而非继承？
2. 17 个中间件的运行顺序由什么决定？用户自定义中间件怎么插进它们之间？
3. 动态阈值怎么算？`reserved=20K` 给谁留的？
4. 压缩前先做哪两步"免费减法"？为什么先做它们？
5. 安全切点防的是什么？"最小完整单元"是什么？
6. 滚动摘要为什么包含旧摘要、flush 却排除旧摘要？
7. 80K 卸载的四个默认值连出的完整策略？eviction 与 compaction 的分工？
8. "17 个中间件"为什么是最大集？默认配置下大概装几个？你的自定义中间件默认在压缩的内侧还是外侧？
9. `triggerTokens=0`、`reserved>=contextWindow`、`keepTokens=-1` 三个边界各解析成什么？
10. 摘要 LLM 调用失败时，压缩是"跳过"还是"仍然替换前缀"？此时唯一的兜底是什么？

收官钩子：五篇源码深读至此，AgentScope 的内核（主循环/工具/中间件/状态/记忆）全部下钻完毕——下一篇做全源码综合：可复用的架构模式清单与"如果要自研 Agent 框架"的取经手册。

---

**变更史**：2026-10-15 初版（HarnessAgent 装配序列 L2427-2860 与 ConversationCompactor L92-336 全文精读；80K 阈值族/动态阈值公式/HarnessRuntimeMiddleware 无 order 为源码实证）。2026-10-15 初学者适配（定位加"何时来读"指引 + 二分/病历白话与类比 + 一处一问自查；技术层零回退）。2026-10-24 知识深化（新增 §7 条件装配表/用户中间件层级/阈值三边界/压缩三级降级/估算成本/参数判据；修订 §4.1 的 truncateArgs 默认关闭；§8-§10 顺延）。
