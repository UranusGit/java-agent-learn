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

**HarnessAgent 不是另一种 Agent，是"替你配好了 17 个中间件的 ReActAgent"**。javadoc（L147 附近）也点明：要裸核就用 `ReActAgent.builder()` 直连。这个分层给我们的启示：产品级封装的正确姿势不是继承扩展，而是**门面 + 默认装配**——用户层 API 收敛为业务语义（`workspace()`/`compaction()`/`skillRepository()`），装配复杂度全部收在门面 build 里。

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

## 3. `CompactionMiddleware`：挂在 onReasoning 上的动态阈值

压缩不是后台定时任务，而是**每次推理前的前置检查**（javadoc L39："Fires on onReasoning"）——模型每次被调用前，管线先问一句"该压了吗"。

**动态阈值**（javadoc L49-53）是 09 篇"压缩触发"的精确机制：

```text
triggerTokens = 0（动态模式，默认）
  → 有效阈值 = model.getContextWindowSize() − reserved   // reserved 默认 20_000
  → 模型不报上下文窗口 → 退 FALLBACK_TRIGGER_TOKENS
```

**为什么是"窗口 − 预留"而不是"窗口"**：压缩发生在**请求发出前**，摘要调用本身还要消耗输出 token、本轮回复也要空间——`reserved=20K` 就是给"压缩后的第一轮"留的工作空间。这个设计把"上下文溢出"从运行时错误变成了**预测性治理**：永远在溢出前一轮动手。09 篇"triggerMessages(50) 与 triggerTokens 二选一"的完整语义：两者任一命中即触发（`shouldCompact` L217-234 是 OR 关系）。

触发了做什么？五步（javadoc L40-48 原文次序）：

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}", "flowchart": {"curve": "basis", "wrappingWidth": 300, "nodeSpacing": 14, "rankSpacing": 22}}}%%
flowchart TB
    T["onReasoning 触发<br/>超阈值"] --> S1["① flush 长期记忆<br/>（前缀 → memory/，best-effort）"]
    S1 --> S2["② offload 全对话<br/>→ 会话 JSONL 存档"]
    S2 --> S3["③ LLM 摘要<br/>（前缀 + 旧摘要 → 结构化总结）"]
    S3 --> S4["④ 替换 AgentState.context<br/>= [summaryMsg] + 保留尾部"]
    S4 --> S5["⑤ 重建下游 ReasoningInput<br/>= system + summary + tail"]
    S5 --> GO["继续本轮推理"]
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

压缩管线第一步**不花一分钱 LLM 预算**：先截断超长工具入参（`truncateArgs`，L648-708 按配置规则裁 `ToolUseBlock` 的 input）、再聚合修剪旧工具结果（`pruneToolResults`）。很多对话的 token 大头是工具 I/O 而非对话文本——**先做免费的减法，再决定要不要花钱摘要**。`CompactionConfig` 的 `truncateArgsConfig`/`pruneConfig` 两个字段（L129-130）就是这两步的开关。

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

## 7. 转译到 Spring AI / Java 生态

| AgentScope 的做法 | Spring AI 2.0 对应物 | 取经点 |
|---|---|---|
| 门面 + 默认装配（inner ReActAgent.Builder） | `ChatClient`（门面）+ ChatOptions/Advisors（装配） | 产品级封装用"门面替用户配齐默认管线"，裸核 API 保留给高级用户——两条路线本体系 05/26 夹各走一边 |
| 压缩挂 onReasoning 前置检查 + 动态阈值（窗口 − reserved） | 无内置（需自研 Advisor，教程 23 的 ChatMemory 重建范式） | "在溢出前一轮动手 + 给压缩后第一轮留 reserved"是预测性上下文治理的最小正确实现 |
| ASSISTANT/TOOL 对不可劈的安全切点 | 需自研 | 任何做历史裁剪的代码都要有"最小完整单元"概念；对 Spring AI 是"AssistantMessage(toolCalls) 与 ToolResponseMessage 成对" |
| 滚动复合摘要 + flush 排除旧摘要 | 需自研 | 压缩叠加不丢信息、记忆抽取不重复——双管线对同一数据不同裁剪 |
| 80K 字符卸载 + 2K 预览 | 需自研 | "正文落盘 + 预览留上下文 + 模型可取回"三件套，是长工具结果的通用治理模板（项目 05 的 toolhub 大结果治理可对照） |
| best-effort 辅助步（中断穿透、异常 warn 继续） | Reactor `onErrorResume` 惯用法 | 辅助功能的失败不该阻断主链，但**停机中断必须穿透**（`containsInterruptedException` 检查）——18 篇优雅停机在应用代码层的同款写法 |

## 8. 适用与不适用

**适用**：长会话场景调压缩参数前想理解阈值语义（`triggerTokens=0` 的动态模式默认开启）；自研上下文治理/记忆系统找参照实现；排查"摘要后模型忘了早期约定/工具结果变预览"类问题的机制根源。

**不适用**：短对话场景压缩永不触发（默认阈值不命中），本篇是背景知识；记忆的双层模型与提示词配方在 09 篇（本篇讲执行管线不重讲概念）；技能/子 Agent 中间件的内部（#10-17）在 10/11 篇，本篇只给装配位置。

## 9. 小结

金句：**HarnessAgent 的 2922 行可以压缩成一句话——"替你把 17 个中间件按正确顺序装进 ReActAgent"；而压缩管线的全部巧思，是让上下文在溢出前一轮被"免费的减法 + 一次摘要调用"接住，旧的对话变总结、大的结果变预览，什么都没丢，只是换了存放的层级。**

合上书自测：

1. HarnessAgent 与 ReActAgent 的真实关系？为什么用门面而非继承？
2. 17 个中间件的运行顺序由什么决定？用户自定义中间件怎么插进它们之间？
3. 动态阈值怎么算？`reserved=20K` 给谁留的？
4. 压缩前先做哪两步"免费减法"？为什么先做它们？
5. 安全切点防的是什么？"最小完整单元"是什么？
6. 滚动摘要为什么包含旧摘要、flush 却排除旧摘要？
7. 80K 卸载的四个默认值连出的完整策略？eviction 与 compaction 的分工？

收官钩子：五篇源码深读至此，AgentScope 的内核（主循环/工具/中间件/状态/记忆）全部下钻完毕——下一篇做全源码综合：可复用的架构模式清单与"如果要自研 Agent 框架"的取经手册。

---

**变更史**：2026-10-15 初版（HarnessAgent 装配序列 L2427-2860 与 ConversationCompactor L92-336 全文精读；80K 阈值族/动态阈值公式/HarnessRuntimeMiddleware 无 order 为源码实证）。2026-10-15 初学者适配（定位加"何时来读"指引 + 二分/病历白话与类比 + 一处一问自查；技术层零回退）。
