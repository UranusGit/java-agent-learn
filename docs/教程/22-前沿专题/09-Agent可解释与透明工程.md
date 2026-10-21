# Agent 可解释与透明工程
> **定位**：讲透 Agent 的**可解释性（XAI）与透明工程**——让"Agent 为什么这么做"变得**可回答**。涵盖：**可解释三维度（过程透明/决策归因/置信度）、归因证据链（Trace→工具→检索→结论）、反事实解释、可解释与审计合规/信任分的关系**。读完这篇，你能把"黑盒 Agent"改造成"每个决策有据可查、每个结论有置信度"的系统。读者画像：要回答"监管/用户/排障问'Agent 为什么这样'时拿得出证据"的架构师。
>
> **前置阅读**：[03-全链路可观测性](../11-企业级架构主干/03-全链路可观测性.md)、[04-工具执行可观测与审计](../11-企业级架构主干/04-工具执行可观测与审计.md)、[17-Agent治理与合规框架](../15-架构师进阶/17-Agent治理与合规框架.md)。想深入评估 → [10-自我反思与Agent评估](../15-架构师进阶/10-自我反思与Agent评估.md)。


## 1. 可解释不是"让模型讲原理"，是"让决策有证据链"

对 LLM Agent 而言，可解释性**不是**解释 Transformer 内部权重（那是模型层 XAI），而是**系统层**：这次回答**依据了什么**（哪些检索片段/工具结果/记忆）、**经历了什么**（调了什么工具、走了哪条链路）、**有多大把握**（置信度/不确定性）。这三个问题构成可解释三维度。

## 2. 可解释三维度

| 维度 | 回答的问题 | 工程载体 |
|------|-----------|---------|
| **过程透明** | Agent 经历了什么？ | 事件流/轨迹（Trace：工具调用、检索、路由） |
| **决策归因** | 结论依据什么？ | 证据链：结论 ← 引用了哪些片段/工具输出 |
| **置信度** | 有多大把握？ | 校准的置信度 + 不确定性来源标记 |

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    A["用户问: 为什么拒我的贷款?"] --> B{"解释请求"}
    B -->|"过程"| C["轨迹: 查征信→查流水→风控规则→模型评估"]
    B -->|"归因"| D["证据: 流水不足(工具输出#3)<br/>征信查询次数超限(规则#7)"]
    B -->|"置信度"| E["综合置信 0.86<br/>规则项确定 / 模型项中置信"]
```

## 3. 过程透明：轨迹即解释素材

过程透明的基座是**全链路事件流**（[教程 11-企业级架构主干/03-全链路可观测性](../11-企业级架构主干/03-全链路可观测性.md) 的 Trace + [19-轨迹级评估](../../项目/19-企业级Agent信任与评测平台/08-轨迹级评估与模拟沙箱.md) 的轨迹）——但可解释视角要求事件**面向"人类可读的解释"再组织**：

```java
// 概念代码：把执行轨迹投影成解释时间线
public ExplanationTimeline explain(String runId) {
    List<TraceEvent> events = traceStore.query(runId);       // gen_ai/工具/检索 Span(实证 Observation)
    return events.stream()
        .map(e -> switch (e) {
            case LlmCall s   -> Step.model(e.summary(), s.usage());
            case ToolCall t  -> Step.action(t.toolName(), t.inputDigest(), t.resultDigest());
            case Retrieval r -> Step.evidence(r.query(), r.topDocs());   // 检索=证据来源
            default          -> Step.other(e);
        }).collect(toTimeline());
}
```

**要点**：检索结果（Retrieval）是**证据**，工具输出是**事实来源**，模型调用只是**推理步骤**——解释时间线把三者按"人能懂的语言"重排。

### 3.1 四类可解释信号：Spring AI 侧的采集点位与透出形态

上面解决了"轨迹从哪来"，工程上真正要回答的是：可解释信号**有哪几类、各自从哪个 API 点位采、往哪里透**。按采集点位分四类：

| 信号 | Spring AI 2.0.0 采集点位 | 透出形态 | 细讲 |
|------|------------------------|---------|------|
| ① 思考内容 | `AssistantMessage.getMetadata().get("reasoningContent")`（字节码实证的 metadata key） | 前端独立 SSE 帧（折叠展示）/ 审计脱敏落档 | 本节 |
| ② 工具调用理由 | 输出契约前置声明 + `ToolCallback` 包装层 `call()` | 轨迹时间线的动作节点 / 决策档案 | 本节 |
| ③ 引用来源 | 结构化输出 `citations` 字段 + 检索侧证据 id 注入 | 答案脚注 / 档案 `EvidenceRef` | §4.1 |
| ④ 置信度 | 自报字段 / 采样一致性 / 裁判打分 | 置信徽标 / 档案置信记录 | §5.1 |

**信号① 思考内容的透出工程**——读取机制的正本在 [教程 11-企业级架构主干/14-推理模型与思考预算编程 §2.4](../11-企业级架构主干/14-推理模型与思考预算编程.md)（`metadata["reasoningContent"]` 这个 key 怎么来的），本节只讲**采到之后怎么透**。三条纪律：

1. **流式透出独立成帧**：思考增量与正文增量分流成两类 SSE 事件（`reasoning` 帧 / `message` 帧），前端把 reasoning 帧渲染成可折叠的"思考中"区。禁止把思考内容拼进正文文本流——前端无法再分离，且思考里的中间态（自我纠正、废弃分支）不该直出给最终读者：

```java
// demo/assist/ExplanationStreamAssembler.java（模式讲解代码）
// Spring AI 2.0.0：StreamResponseSpec.chatResponse() 返回 Flux<ChatResponse>（javap 实证）；
// 流式下思考增量同样从同一 metadata key 逐帧搬运（数据流见 14 §5.2 时序图）
public Flux<ServerSentEvent<String>> toSse(Flux<ChatResponse> stream) {
    return stream.map(resp -> {
        AssistantMessage out = resp.getResult().getOutput();          // Generation.getOutput() → AssistantMessage（javap 实证）
        Object thinking = out.getMetadata().get("reasoningContent");  // 字节码实证 key（读法正本 14 §2.4）
        // DeepSeek 协议下思考与正文是互斥的两种增量字段：有思考发 reasoning 帧，否则发 message 帧
        return (thinking != null && !thinking.toString().isEmpty())
                ? ServerSentEvent.<String>builder(thinking.toString()).event("reasoning").build()
                : ServerSentEvent.<String>builder(out.getText()).event("message").build();
    });
}
```

2. **审计侧脱敏后落档**：思考内容会复述用户输入原文与中间推断——它是四类信号里**隐私浓度最高**的（分级保留与脱敏判据见 §8「权衡判据」）。
3. **思考内容不是归因证据**：它是模型的自述中间态，**不可校验**（模型自称"我依据了 X"不等于真的依据了 X）。档案里 reasoningContent 记为"过程参考"字段，归因证据仍只认可核对的检索片段与工具输出（§4 纪律的直接推论）。工程判据：**审计报告若把思考内容当"依据"引用，该报告不合规**。

**信号② 工具调用理由的采集工程**——Observation 记了"调了什么工具、什么参数、多久"（[教程 11-企业级架构主干/04-工具执行可观测与审计](../11-企业级架构主干/04-工具执行可观测与审计.md)），但**没记"为什么调"**——理由只存在于模型的决策瞬间，不主动采集就永久丢失。两层采集：

1. **契约前置（零成本）**：系统提示里要求"调用任何工具前，先用一句话声明本次调用目的"。理由作为工具调用前的文本增量被轨迹天然记录，不加任何调用成本；理由质量靠工具 `description` 引导——描述越讲清"什么时候该用我"，理由越具体（description 决定工具触发质量，与技能包同律，见 [教程 22-前沿专题/12-Agent-Skills能力包架构 §4](12-Agent-Skills能力包架构.md)）。
2. **包装层固化（落档）**：用装饰器包住真实 `ToolCallback`，执行前后把参数摘要/结果摘要/耗时写进决策档案（档案形态见 §7.1）。`ToolCallback` 的双 `call` 重载与 `getToolDefinition()` 均 javap 实证（spring-ai-model-2.0.0）：

```java
// demo/assist/AuditedToolCallback.java（模式讲解代码）
// 包装层只加档不换行为。字节码实证：接口默认的 call(String, ToolContext)
// 在告警后无条件转发到 call(String)——所以只覆写 call(String) 即同时覆盖两条路径
public final class AuditedToolCallback implements ToolCallback {

    private final ToolCallback delegate;
    private final DecisionArchiveSink archive;   // 决策档案出口（§7.1）

    public AuditedToolCallback(ToolCallback delegate, DecisionArchiveSink archive) {
        this.delegate = delegate;
        this.archive = archive;
    }

    @Override
    public ToolDefinition getToolDefinition() {
        return delegate.getToolDefinition();     // 名字/描述/Schema 原样透传，模型侧无感知
    }

    @Override
    public String call(String toolInput) {
        long start = System.nanoTime();
        String result = delegate.call(toolInput);
        // 摘要落档而非原文：档案默认存 digest，原文按 §8 的档位决定留不留
        archive.recordToolStep(delegate.getToolDefinition().name(),   // ToolDefinition.name()（javap 实证）
                digest(toolInput), digest(result), System.nanoTime() - start);
        return result;
    }

    private String digest(String s) {
        return s.length() <= 200 ? s : s.substring(0, 200) + "…[摘要]";
    }
}
```

**分工判据**：Observation 面向指标与排障（机器读，随 tracing/metrics 管线走，`spring.ai.tools.observations.include-content=true` 才带工具内容——配置键表见 [教程 23-SpringAI2-API基准/02-Tool与Observation真实API](../23-SpringAI2-API基准/02-Tool与Observation真实API.md)），决策档案面向解释（人读、不可改、按风险级保留）——**审计义务落在档案上，不落在 Observation 上**。

## 4. 决策归因：结论 ← 证据链

最重要的维度：**每个关键结论能追溯到支撑它的证据**。工程做法是**归因记录**（哪个结论引用了哪个片段/工具输出）：

```java
// 概念代码：结论-证据归因表
record Attribution(String conclusionId, String conclusion,    // 结论
                   List<EvidenceRef> evidences) {}             // 支撑证据
record EvidenceRef(EvidenceType type,      // RETRIEVAL_CHUNK / TOOL_OUTPUT / MEMORY / RULE
                   String refId, String digest) {}
// 生成时：结构化输出要求模型标注"依据了哪些证据id"（实体抽取，实证 entity 思想）
// 校验时：引用的证据id必须真实存在于本次上下文（防编造归因）
```

**基础案例**：归因抽取的最小可用形态（`call().entity(Class)` 一行出结构化实体）：

```java
// Spring AI 2.0.0（CallResponseSpec.entity() 六重载经本地 jar javap 实证）
AttributionView view = chatClient.prompt()      // AttributionView：承载"结论+证据id列表"的 record
        .user(conclusionText + "\n请标注：本结论依据了哪些证据 id？")
        .call()
        .entity(AttributionView.class);         // 模型输出 → 目标类型实体
```

`entity()` 完整规格（`ChatClient.CallResponseSpec` 接口，`org.springframework.ai.chat.client`，spring-ai-client-chat-2.0.0.jar javap 实证，Spring AI 2.0.0）——六个重载：

| 重载签名 | 参数 | 返回值 | 适用 |
|---------|------|--------|------|
| `<T> T entity(Class<T> type)` | type：目标实体 Class，必填 | T：转换后的实体实例 | 最简形态，record/POJO 直转 |
| `<T> T entity(Class<T> type, Consumer<EntityParamSpec> spec)` | type 同上 + spec：字段映射细粒度配置 | T | 需自定义字段映射 |
| `<T> T entity(ParameterizedTypeReference<T> type)` | type：泛型目标（如 `List<X>`），必填 | T | 泛型集合/嵌套类型 |
| `<T> T entity(ParameterizedTypeReference<T> type, Consumer<EntityParamSpec> spec)` | type 同上 + spec | T | 泛型 + 细粒度配置 |
| `<T> T entity(StructuredOutputConverter<T> converter)` | converter：自定义结构化转换器，必填 | T | 自控输出格式约定 |
| `<T> T entity(StructuredOutputConverter<T> converter, Consumer<EntityParamSpec> spec)` | 同上 + spec | T | 自定义转换 + 细粒度配置 |

异常与空值：签名无 `throws` 声明，转换失败（模型输出不合目标结构）抛**非受检异常**而非返回 null——所以归因抽取后仍须做证据 id 存在性校验兜底（下文纪律）。同接口还有 `responseEntity(...)` 六重载（返回 `ResponseEntity<ChatResponse, T>`，实体与完整 ChatResponse 双载）与 `content()`（纯文本）。上文归因表 + 校验纪律即 entity 的**经典案例**形态。

**纪律**：归因要**可校验**——模型声称"依据了文档#3"，系统核对 #3 是否真在上下文中且内容相关。**编造的归因比没有归因更糟**（伪解释）。

### 4.1 引用来源的结构化携带：citations 与 chunk 关联

四类信号里，引用来源是**唯一能被机器校验**的——所以档案里 `EvidenceRef` 的主力只能是它。工程闭环三步：

1. **检索侧注入稳定证据 id**：片段进上下文前编上 `EVID-001` 式序号（同一次检索内唯一、随 Prompt 一起发给模型）。没有 id 的引用无从校对——"根据文档说"式的自然语言出处不算引用。
2. **输出契约带 citations + 越界校验**：结构化输出要求答案逐声明带 citations 数组（`entity()` 用法与六重载规格见上），代码校验引用序号必须 ⊆ 本次检索命中集合。这道闸就是接地校验的 A 档（引用强制 + 序号校验，微秒级零模型成本），完整实现与 B/C 档（声明级 NLI 判别 / 约束解码）的正本在 [教程 11-企业级架构主干/16-输入输出护栏与内容审核 §5.3](../11-企业级架构主干/16-输入输出护栏与内容审核.md)——那边管**拦截与降级改写**（护栏视角），本节管**校验通过后引用怎么固化**（归因视角）：同一道闸，两个消费方。
3. **固化进档案**：闸门放行后，把 citations 映射成 `EvidenceRef` 落档（证据 id + 片段摘要 + 检索得分）——从此归因不依赖"模型声称依据了什么"，而依赖"检索系统记录了什么"：

```java
// demo/assist/CitationBinder.java（模式讲解代码）
// 16 §5.3 的 GroundedAnswer（引用强制 + 越界校验）通过闸门后，把引用固化成档案级证据
// record RetrievedChunk(String id, String text, double score)——检索层随命中集合一起传入
public List<EvidenceRef> bind(GroundedAnswer answer, Map<Integer, RetrievedChunk> hitIndex) {
    return answer.claims().stream()
            .flatMap(c -> c.citations().stream())        // GroundedAnswer.Claim(statement, citations) 形态见 16 §5.3
            .distinct()
            .map(i -> {
                RetrievedChunk chunk = hitIndex.get(i);  // 越界校验已在闸门做过，此处必命中
                return new EvidenceRef(EvidenceType.RETRIEVAL_CHUNK,   // §4 上文定义的证据类型
                        chunk.id(), digest(chunk.text()));
            })
            .distinct()
            .toList();
}
```

**两个质量指标（citations 工程的验收线）**：

- **引用覆盖率** = 关键结论句中有引用的比例——覆盖率低说明模型在"裸奔"（有答案无依据）；
- **引用有效率** = 被引片段真的支撑该句的比例——A 档只保证"出处存在"，不保证"真的支撑"，有效率要靠 B 档 NLI 或人工抽检抬。

两个指标进评估集跑趋势（评估闭环见 [教程 15-架构师进阶/10-自我反思与Agent评估](../15-架构师进阶/10-自我反思与Agent评估.md)）。**引用必须与置信度联动**：被引片段相似度低于阈值时，该结论按 §5 表"检索低相似"行降级置信——"低相似引用 + 高自报置信"是最危险的组合，工程上直接以证据状态为准。

## 5. 置信度与不确定性

置信度分**来源**标注，不是单一数字：

| 来源 | 置信度性质 | 表达 |
|------|-----------|------|
| 规则命中 | 确定 | "规则#7 明确命中" |
| 检索高相似 | 高 | "依据 3 篇高度相关文档" |
| 检索低相似/无结果 | 低 | "未找到直接依据，以下为推测" |
| 模型生成 | 校准分 | 多次采样一致性 / 判别器打分 |

**要点**：低置信结论要**显式降级表达**（"未找到直接依据"）或走 HITL（呼应 [09-Human-in-the-Loop与审批流](../11-企业级架构主干/09-Human-in-the-Loop与审批流.md)）——置信度是**触发行为**的信号，不是装饰数字。

### 5.1 置信度怎么算出来：三种采集工程与选型判据

上面的表回答"置信度长什么样"，本节回答"**数值从哪来**"。三种采集工程按成本递增：

| 方法 | 做法 | 额外成本 | 校准性 | 适用 |
|------|------|---------|--------|------|
| **自报置信** | 输出契约带 `confidence` 字段（`entity()` 一行，零改动） | 零 | **差**——LLM 普遍过度自信，只能当相对排序信号 | 全量初筛，不允许单独当绝对值用 |
| **采样一致性**（self-consistency） | 同一 prompt 高温采样 N 次，多数派占比 = 置信度 | N 倍 token 与延迟 | 中——对纯模型判断有效；对检索依赖型问题采不出检索的错 | 高风险且无证据可依的判断型结论（与 §6 反事实同档限定） |
| **裁判打分**（LLM-as-judge） | 单独一次调用对"结论-证据"一致性打 0~1 分 | +1 次调用 | **可校准**——用人工标注样本回归校准裁判 | 中高风险归因质量的独立复核 |

```java
// demo/assist/SelfConsistencyConfidence.java（模式讲解代码）
// Spring AI 2.0.0：options() 泛型 <B extends ChatOptions.Builder<?>> 收 Builder 不收成品（javap 实证）；
// OpenAiChatOptions.builder().temperature(...) 沿 AbstractBuilder 继承链可用（javap 实证）
public double confidence(String question, int n) {
    List<String> answers = new ArrayList<>();
    for (int i = 0; i < n; i++) {
        answers.add(this.chatClient.prompt()
                .user(question)
                .options(OpenAiChatOptions.builder().temperature(0.9))   // 高温才有分歧可统计
                .call()
                .content());                                             // CallResponseSpec.content()（javap 实证）
    }
    long majority = answers.stream()
            .collect(Collectors.groupingBy(Function.identity(), Collectors.counting()))
            .values().stream().mapToLong(Long::longValue).max().orElse(0L);
    return (double) majority / n;    // 0.6 = 十次采样六次同答案——是频率，不是概率
}
```

**选型判据**：最小可用组合 = **自报（全量）+ 裁判（高风险全查）**；采样一致性只留给"无检索证据、纯模型判断"的决策。校准方法一句话：拿人工标注的对/错样本按分数分桶画可靠性曲线，对裁判输出做一次单调映射（后处理即可，不必反复改 prompt）。**任何方法产出的置信度都必须与证据状态联动**（§4.1 末尾的联动纪律：证据状态优先于模型自述）。

## 6. 反事实解释

对"为什么拒/为什么选 A 不选 B"类问题，**反事实**比归因更有说服力："若流水 ≥ X 则通过"。工程化：对关键决策记录**最近边界**（差多少会翻转）——规则项天然可算（阈值差）；模型项用扰动近似（概念代码，成本高只用于高风险决策）。

## 7. 可解释与治理的关系

- **审计合规**：归因链 + 置信度是 [43-治理](../15-架构师进阶/17-Agent治理与合规框架.md)/EU AI Act 式"决策解释义务"的直接交付物（呼应 [13-附录治理](../19-AI治理与合规/00-NIST-AI-RMF框架.md)）。
- **信任分**：解释质量（归因可校验率/置信校准度）可作为 [19-信任平台](../../项目/19-企业级Agent信任与评测平台/00-需求分析与架构设计.md) 的一维。
- **排障**：解释时间线就是排障入口（哪步证据缺失/哪个工具输出异常）。

### 7.1 面向审计的会话决策档案：落盘、检索与报告生成

上节说归因链是合规交付物——交付物的具体形态就是**会话决策档案**。与 [教程 11-企业级架构主干/06-历史记录持久化与合规](../11-企业级架构主干/06-历史记录持久化与合规.md) 的分工：那篇管**会话记录**（"聊了什么"——消息流持久化、审计日志必备字段 §4.1、留存期限矩阵 §6.2、冷热分层 §7），本节管**决策档案**（"为什么这么答"——证据/理由/置信/边界）。两份档案按 `conversationId` 关联，决策档案再按 `traceId` 关联 Observation Trace——审计追问时"聊了什么"与"为什么这么答"互相对得上。

档案是 §3.1/§4.1/§5.1 全部信号的汇合点，形态：

```java
// demo/assist/DecisionArchive.java（模式讲解代码）
// 一次高风险回答的完整决策档案——四类信号 + 反事实边界的落点
public record DecisionArchive(
        String archiveId,
        String conversationId,          // 关联会话记录（06 篇管的那份）
        String traceId,                 // 关联 Observation Trace（11 夹 03 篇）
        String inputDigest,             // 输入摘要（脱敏后——§8 权衡判据）
        List<EvidenceRef> evidences,    // 本次上下文全部证据（§4.1 固化）
        List<ToolStepRecord> toolSteps, // 工具步摘要（§3.1 包装层记录）
        String conclusion,              // 最终结论全文
        List<EvidenceRef> citations,    // 结论实际引用 ⊆ evidences
        ConfidenceRecord confidence,    // 分来源置信（§5.1）
        String counterfactualBoundary,  // 反事实边界（§6，高风险项，可空）
        ArchiveStatus status,           // PENDING_ATTRIBUTION → COMPLETE
        Instant createdAt) { }

public enum ArchiveStatus { PENDING_ATTRIBUTION, COMPLETE }
```

**时序判据：档案落盘不得挡回答路径**。请求内同步做的只有纯代码动作（digest / 越界校验 / 先落 `PENDING_ATTRIBUTION`），归因抽取与裁判打分走异步任务补齐后转 `COMPLETE`——监管要的是"案卷齐"，不要求"案卷在回答的那一毫秒就齐"。

**落盘形态纪律**：只存自建 record + Jackson 显式序列化存 JSON 列；**禁止**把 Spring AI 多态对象（`Message` 族）直接喂给序列化器持久化——round-trip 必炸的实证正本在 [教程 23-SpringAI2-API基准/00-Advisor与ChatMemory §2.3](../23-SpringAI2-API基准/00-Advisor与ChatMemory.md)。档案天生只存 record 与摘要，规避该坑。存储选型与迁移直接复用 06 篇 §7 冷热分层（活跃期热存可查 → 归档期温存 → 到期删除）。

**检索出口（审计要"拿得出"，三条纪律）**：

- 独立权限域：`GET /audit/decisions?conversationId=&from=&to=&risk=HIGH` 出档案索引、`GET /audit/decisions/{archiveId}` 出完整证据链——审计员角色与运营角色分开建；
- **档案不可改**：纠错走追加更正条目，不开 UPDATE 通道（审计完整性优先于"看起来干净"）；
- 每次导出留导出记录（谁、何时、取了哪些档案）。

**监管检查场景的报告生成要点**——报告 = 档案的**人读投影**（结论 / 依据清单 / 置信与来源 / 反事实边界 / 复核人签字）：

- **报告只能引用档案内已有条目**：LLM 起草允许改措辞，不允许新增依据——与 §4"反伪解释"同一纪律，二次编造的解释比没有解释更糟。生成后代码核对"报告依据 ⊆ 档案条目"的引用闭合；
- **人工签发**：监管场景报告的责任主体是人——LLM 出初稿、人签字，报告带"生成方式"标注（哪些字段是模型摘要）；
- 报告本身也落档（reportId 关联 archiveId）——"我们向监管交过什么"自身也要可追溯。

```java
// demo/audit/ExplanationReportGenerator.java（模式讲解代码）
public ExplanationReport draft(DecisionArchive archive) {
    ExplanationReport report = this.chatClient.prompt()
            .user(REPORT_TEMPLATE.formatted(archive.summaryText()))  // 模板只喂档案已有内容
            .call()
            .entity(ExplanationReport.class);                        // 报告结构契约化（entity 规格 §4）
    this.reportValidator.checkCitationClosure(report, archive);      // 引用闭合：报告依据 ⊆ 档案条目，越界即拒
    return report;
}
```

四类信号、一份档案、三个出口的全景：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    REQ["一次高风险回答"] --> RUN["推理与工具执行<br/>（ChatClient 主链路）"]
    RUN -->|"思考增量"| S1["信号① 思考内容<br/>metadata 键 reasoningContent"]
    RUN -->|"调用前后"| S2["信号② 工具调用理由<br/>契约前置 + 包装层固化"]
    RUN -->|"闸门放行"| S3["信号③ 引用来源<br/>citations 固化为 EvidenceRef"]
    RUN -->|"自报字段/裁判"| S4["信号④ 置信度<br/>分来源标注"]
    S1 --> AR
    S2 --> AR
    S3 --> AR
    S4 --> AR
    AR["决策档案 DecisionArchive<br/>先落 PENDING_ATTRIBUTION，异步补齐转 COMPLETE"]
    AR --> O1["出口① 前端透出<br/>reasoning 帧 / 引用脚注 / 置信徽标"]
    AR --> O2["出口② 审计检索<br/>GET /audit/decisions"]
    AR --> O3["出口③ 报告生成<br/>LLM 起草 + 引用闭合校验 + 人工签发"]
```

## 8. 适用场景与不适用场景

### 适用场景 ✅
- 受监管业务（金融/医疗/政务）的决策解释义务。
- 高风险自动化决策需要 HITL 复核依据。
- 需要向用户/客服展示"依据什么回答"的信任建设。

### 不适用场景 ❌
- 低风险闲聊/创意生成（解释是过度工程，加成本）。
- 期望解释"模型内部为什么"（本文是系统层 XAI，模型层 XAI 是另一领域）。

### 权衡判据：记多少、记多久、怎么脱敏

上面"不适用场景"说低风险场景解释是过度工程——更准确的工程表述是**分级**：不是"做不做可解释"，是"什么风险级配什么采集档位"。先把全链路记录的三项开销量化：

1. **存储**：档案体积大头是思考内容与工具/检索原文（结论 + 引用本身只有 KB 级）。**摘要化（digest）可压约一个数量级**——判据：档案默认落摘要；原文只在"高风险且未结案"窗口内留全量，结案即压缩。
2. **延迟**：同步做归因抽取/裁判打分 = 回答路径上多 1~2 次 LLM 调用（秒级）。判据：**同步路径只允许纯代码动作**（digest / 越界校验 / 落状态），一切模型调用（归因抽取 / 裁判 / 反事实扰动）全部异步——§7.1 的 `PENDING_ATTRIBUTION` 就是为这条判据设计的。
3. **token 成本**：采样一致性 N 倍、裁判 +1 次——按 §5.1 的档位开，不全量。

**分级判据表（"记多少"）**：

| 决策风险级 | 档位 | 记什么 | 典型场景 |
|-----------|------|--------|---------|
| 高（监管/资金/健康） | 全量档 | 思考（脱敏）+ 归因 + 置信 + 反事实边界，原文短留 | 信贷拒贷、医疗建议、法务意见 |
| 中（影响用户权益） | 摘要档 | 摘要化证据与工具步 + 归因 + 置信 | 推荐降权、内容处置、客服承诺 |
| 低（闲聊/创意） | 事件档 | 仅 Trace 索引（[教程 11-企业级架构主干/03-全链路可观测性](../11-企业级架构主干/03-全链路可观测性.md) 已有），零额外采集 | 闲聊、头脑风暴 |

风险级判定**复用业务自己的分级**：命中 [09-Human-in-the-Loop与审批流](../11-企业级架构主干/09-Human-in-the-Loop与审批流.md) 审批条件的决策天然是全量档——不另造一套标准（一套分级同时管审批与归档，两处不会打架）。

**保留期与隐私冲突（"记多久"）**——冲突本体：监管要档案留得久（审计追溯期以年计，期限矩阵见 [教程 11-企业级架构主干/06-历史记录持久化与合规 §6.2](../11-企业级架构主干/06-历史记录持久化与合规.md)），隐私权要数据删得掉（GDPR 删除权 / PIPL）。冲突最尖锐处就是思考内容：它常复述用户输入原文。三条工程纪律：

1. **分层存档**：档案拆两层——**结构层**（结论/证据 id/置信/时间线，低敏，长保留）与**内容层**（思考原文/工具原文/输入原文，高敏，短保留到点删除）。审计报告只允许引用结构层与已脱敏摘要；
2. **删除权响应 = 结构保留、内容脱敏**：用户行使删除权时抹内容层、保留证据 id 与结论骨架——监管的"解释为什么"义务仍可履行，个人数据不再留存。删除期与墓碑机制直接复用 06 篇 §2.3；
3. **写入侧脱敏**：思考内容与输入摘要在落盘**前**过 PII 脱敏器（脱敏器形态见 06 篇 §4.3）。判据：脱敏必须做在写入侧——读取侧脱敏漏一处配置就是事故。


## 总结

Agent 可解释工程的本质：**让每个决策有证据链、每个结论有置信度、每次执行有可读时间线**。五根支柱：

1. **三维度**：过程透明（轨迹投影）/ 决策归因（结论←证据）/ 置信度（分来源标注）。
2. **归因可校验**：证据引用必须核对真实存在——反伪解释。
3. **置信度触发行为**：低置信显式降级或转 HITL，不是装饰数字。
4. **反事实**：高风险决策记录"差多少会翻转"。
5. **与治理联动**：解释链是合规义务交付物 + 信任分维度 + 排障入口。

### 合上书自测

1. 可解释三维度各回答什么问题、工程载体各是什么？为什么说"检索结果是证据、工具输出是事实来源、模型调用只是推理步骤"？
2. 归因为什么必须可校验？模型声称"依据了文档#3"时系统要核对什么？为什么编造的归因比没有归因更糟？
3. `entity()` 六个重载里，抽 `List<EvidenceRef>` 该选哪个？它转换失败时返回 null 还是抛异常——这个语义对归因校验兜底意味着什么？
4. 置信度为什么分来源标注而非单一数字？低置信结论的两种行为出口是什么？
5. 反事实解释（"差多少会翻转"）对规则项与模型项分别怎么算？哪类场景不该上可解释工程？
6. 四类可解释信号各从哪个 API 点位采集、透出到哪？为什么思考内容不能进 `EvidenceRef`、只能当"过程参考"？
7. 决策档案为什么先落 `PENDING_ATTRIBUTION` 再异步补归因？高/中/低风险各配什么档位？用户行使删除权时，档案怎么处理才能同时满足监管追溯与隐私删除？

> **实操建议**：先把 [教程 11-企业级架构主干/03-全链路可观测性](../11-企业级架构主干/03-全链路可观测性.md) 的 Trace 投影成解释时间线（成本最低），再给高风险结论加归因表，最后做置信校准。落地完整平台 → [项目30-企业级Agent可解释与透明平台](../../项目/30-企业级Agent可解释与透明平台/00-需求分析与架构设计.md)。
