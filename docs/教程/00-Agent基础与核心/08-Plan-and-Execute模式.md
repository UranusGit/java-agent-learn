# Plan-and-Execute 模式

> **定位**：讲透 Plan-and-Execute 模式——先全局规划再逐步执行的完整机制、任务分解策略、与 ReAct 的对比选型、Spring AI 2.0 中的实现思路。读完这篇，你能让 Agent 面对复杂任务时"先出计划再干活"，实现可追踪、可预算的 Agent 工作流。
>
> **读者画像**：已经掌握 ReAct 推理模式和工具调用，需要面对步骤明确的多步任务，要求可追踪、可预算的开发者。
>
> **前置阅读**：[07-ReAct 推理模式](07-ReAct推理模式.md)、[03-工具调用](03-工具调用.md)。


## 1. 为什么需要 Plan-and-Execute

### 1.1 用一个真实任务看 ReAct 的短板

假设任务是"生成 Q3 销售分析报告，和 Q2 对比"——要查 Q3 营收、Q3 订单量、Q2 营收，算同比，画图，写总结。ReAct 会这样跑：

```mermaid
sequenceDiagram
    autonumber
    actor U as 用户
    participant A as ReAct Agent
    participant L as LLM
    participant T as 报表工具

    U->>A: 生成 Q3 销售分析报告，和 Q2 对比
    Note over A,L: 第 1 轮：LLM 调用 #1（上下文 ~2K）
    A->>L: 任务 + 工具定义
    L-->>A: Thought：先查 Q3 营收 / Action：queryRevenue(Q3)
    A->>T: 执行
    T-->>A: 1.2 亿
    Note over A,L: 第 2 轮：LLM 调用 #2（~3K，带上轮结果）
    A->>L: 上轮结果回填
    L-->>A: Thought：再查 Q3 订单量 / Action：queryOrderCount(Q3)
    A->>T: 执行
    T-->>A: 8.6 万单
    Note over A,L: 第 3 轮：LLM 调用 #3（~4K）
    A->>L: 上轮结果回填
    L-->>A: Thought：查 Q2 营收 / Action：queryRevenue(Q2)
    A->>T: 执行
    T-->>A: 1.0 亿
    Note over A,L: 第 4-6 轮：算同比、画图、写总结
    A->>L: 每轮都携带全部历史
    L-->>A: 下一个 Action
    A->>T: 执行
    T-->>A: 结果
    A->>L: 全部结果
    L-->>A: 最终报告
    A-->>U: 报告（到这一刻才第一次看到进度）
```

这张图上的四个现象，就是 P&E 要解决的四个短板：

| 图上现象 | 短板 | 后果 |
|---------|------|------|
| 第 1-6 轮串行，每轮都要等上一步 Observation | 不可并行 | 本来能同时查的三个数，被迫排队 |
| 每轮上下文都比上一轮大 | 不可预算 | 调用次数和 Token 要到跑完才知道 |
| 用户到最后一轮才看到任何东西 | 不可追踪 | 不知道还要走几步、卡在哪 |
| 相似任务每次重新推理 | 不可复用 | 同样的报表下个月还要再探索一遍 |

关键判断：**这类任务的步骤是可预知的**——你不需要 LLM 探索，只需要它先列清单，然后按清单执行。

### 1.2 P&E 的核心思想：同一个任务的另一条时间线

同一个任务交给 Plan-and-Execute：

```mermaid
sequenceDiagram
    autonumber
    actor U as 用户
    participant O as 编排器
    participant P as Planner（LLM）
    participant E as Executor
    participant T as 报表工具

    U->>O: 生成 Q3 销售分析报告，和 Q2 对比
    Note over O,P: 阶段一：规划（1 次 LLM 调用）
    O->>P: 任务 + 可用工具清单
    P-->>O: 6 步计划（含 dependsOn）
    Note over O,E: 阶段二：执行（步数与并发度已定）
    par 无依赖步骤并行
        O->>E: 步骤1 查 Q3 营收
        O->>E: 步骤2 查 Q3 订单量
        O->>E: 步骤3 查 Q2 营收
    end
    E->>T: 三路查询并行
    T-->>E: 三个结果
    par 依赖已满足
        O->>E: 步骤4 算同比
        O->>E: 步骤5 画图
    end
    E-->>O: 本批结果
    O->>E: 步骤6 汇总
    O-->>U: 报告 + 可回看的计划
```

这张图是 P&E 的两段式：一次规划定下全部步骤，执行阶段按批次并行推进。

- **Plan（规划）**：用一次 LLM 调用，让模型输出一个结构化的步骤清单
- **Execute（执行）**：按照清单逐个（或并行）执行每个步骤

**关键优势**：计划一旦生成，执行阶段是确定性的。你可以精确控制成本、进度和并发度。

### 1.3 两条时间线并排看

| 维度 | ReAct（§1.1 图） | P&E（§1.2 图） |
|------|------------------|----------------|
| LLM 调用次数 | 不确定（本例 6 次以上） | 确定（规划 1 次 + 执行 N 次） |
| 能否并行 | 不能，必须串行 | 能，无依赖步骤并行 |
| 成本 | 跑到哪算到哪 | 规划后即可预估 |
| 进度可见性 | 最后一轮才知道 | 每一步都有计划可对照 |
| 适合任务 | 探索性、步骤不可预知 | 步骤可预知（报表、流水线、部署） |

一句口诀：**ReAct 边走边看路，P&E 先看地图再出发。**

<!-- ★ 一致性修正（2026-10-22 深化校订）：原锚点指向 01夹/00-Transformer架构 并称其含"Plan-and-Solve 论文完整解读"，经 grep 实证该篇无论文内容（全教程亦无此论文解读），改为直指论文源链接 -->
> **想深入？→ Plan-and-Solve 论文**（[arxiv.org/abs/2305.04091](https://arxiv.org/abs/2305.04091)）：Plan-and-Execute 思想的论文源头，"先制定计划、再执行子任务"即出自这里——本篇 §1.2 是它的工程化转述。


## 2. 规划-执行分离架构

### 2.1 完整架构图

§1.2 给了两条时间线的全景；这里把 P&E 的两个阶段放大到"组件级"，看清每一步是谁在做。

**执行阶段**——分发器把计划按 `dependsOn` 分批，批内并行：

```mermaid
sequenceDiagram
    autonumber
    participant D as 步骤分发器
    participant E as Executor
    participant T as 工具

    D->>D: 读 6 步计划，按 dependsOn 分批
    par 第一批：步骤 1/2/3 无依赖
        D->>E: 步骤1 查 Q3 营收
        D->>E: 步骤2 查 Q3 订单量
        D->>E: 步骤3 查 Q2 营收
    end
    E->>T: 三路并行查询
    T-->>E: 三个结果
    E-->>D: 合并结果
    par 第二批：步骤 4/5 依赖步骤 1、3
        D->>E: 步骤4 算同比
        D->>E: 步骤5 画图
    end
    E-->>D: 本批结果
    D->>E: 步骤6 汇总
    E-->>D: 最终报告
```

这张图回答"并行是怎么发生的"：批次边界由 `dependsOn` 决定；同一批里的步骤可以同时起跑，跨批必须等前一批全部回来。

**校验阶段**（可选）——结果不完整就回到 Planner：

```mermaid
sequenceDiagram
    autonumber
    participant D as 编排器
    participant V as Validator
    participant P as Planner

    D->>V: 计划 + 各步结果
    alt expectedOutput 全部满足
        V-->>D: 通过，输出最终报告
    else 有缺失 / 语义不符
        V-->>D: 缺失项清单
        D->>P: 带着缺失项重新规划
    end
```

这张图回答"失败之后怎么办"：校验不是抛异常，而是把"哪里不对"变成下一轮规划的输入——这是框架帮不了、必须自己设计的回路。

### 2.2 核心组件职责

四者在一次任务里的分工，一条时间线看清：

```mermaid
sequenceDiagram
    autonumber
    actor U as 用户
    participant D as Dispatcher（编排器）
    participant P as Planner
    participant V as Validator
    participant E as Executor

    U->>D: 报表任务
    D->>P: ① 规划：任务 + 工具清单
    P-->>D: 6 步计划
    D->>V: ② 校验：序号 / 工具名 / 依赖 / 占位符
    alt 计划不合法
        V-->>D: 错误清单
        D->>P: 重新规划
    else 计划合法
        V-->>D: 通过
    end
    D->>E: ③ 执行：按批分发
    E-->>D: 各步结果
    D->>V: ④ 结果校验（可选）
    V-->>D: 完整 / 需重规划
    D-->>U: 最终报告
```

这张图把"职责"落到动作上：Planner 只产出计划、Executor 只执行单步、Dispatcher 负责分批与汇总、Validator 负责两道校验。对照下表看各自的实现方式：

| 组件 | 职责 | 实现方式 |
|------|------|---------|
| **Planner** | 将用户任务分解为结构化步骤清单 | 专用 ChatClient + 结构化输出 |
| **Dispatcher** | 按步骤依赖关系调度执行 | Java 代码 / 工作流引擎 |
| **Executor** | 执行单个步骤（工具调用或子任务） | 工具 / 子 ChatClient |
| **Validator** | 检查执行结果是否满足计划，决定是否重新规划 | 可选的 LLM 校验 |

### 2.3 与 ReAct 的架构对比

两种架构的差别，一张表说清：

| | ReAct | Plan-and-Execute |
|---|-------|------------------|
| 规划在哪里 | 融合在循环里，每步即时规划 | 独立的 Planner 组件，开工前一次规划 |
| 执行在哪里 | 同一个 Agent 内部循环 | 独立的 Executor 组件 |
| 组件数量 | 1 个 ChatClient + ToolCallingAdvisor | Planner / Executor 至少 2 个 ChatClient |

核心区别：ReAct 把规划和执行融合在一个循环中；Plan-and-Execute 将它们**物理分离**，用不同的组件负责。


## 3. 任务分解策略

Plan-and-Execute 的效果取决于 Planner 的分解质量。以下是三种主要的分解策略。

### 3.1 顺序分解

步骤之间有强依赖时，计划就是一条"接力赛"：

```mermaid
sequenceDiagram
    autonumber
    participant D as 编排器
    participant T as 工具

    D->>T: 步骤1 查 Q3 数据
    T-->>D: Q3 营收 / 订单量
    D->>T: 步骤2 查 Q2 数据（等步骤 1 完成）
    T-->>D: Q2 营收
    D->>D: 步骤3 计算同比（等两期数据齐）
    D->>T: 步骤4 生成图表
    T-->>D: 图表 URL
    D->>D: 步骤5 写总结
```

这张图的关键是"每一步都要等上一步的返回值"：没有 `par`，总耗时是各步之和。

适用场景：步骤之间有强依赖（后一步需要前一步的结果）。

### 3.2 并行分解

步骤互不依赖时，同一批可以同时起跑：

```mermaid
sequenceDiagram
    autonumber
    participant D as 编排器
    participant T as 工具

    par 三路同时查
        D->>T: 查 Q3 销售额
        D->>T: 查 Q3 订单量
        D->>T: 查 Q2 销售额
    end
    T-->>D: 三个结果
    D->>D: 合并 → 计算指标
    D->>T: 生成报告
    T-->>D: 报告
```

这张图的关键是 `par`：三个查询没有依赖，总耗时从"三步之和"降到"最慢那一步"。

适用场景：多个步骤互不依赖（如查不同维度的数据）。

### 3.3 树形分解

任务复杂到一层拆不完时，用"层层委派、逐层汇总"：

```mermaid
sequenceDiagram
    autonumber
    actor U as 用户
    participant R as Root Agent
    participant MA as 销售 Manager
    participant MB as 库存 Manager
    participant MC as 客户 Manager
    participant W as Worker Agent

    U->>R: 分析 Q3 业绩
    par 三路委派
        R->>MA: 分析销售
        R->>MB: 分析库存
        R->>MC: 分析客户
    end
    MA->>W: 查销售额 / 订单量 / 增长率
    W-->>MA: 三项结果
    MB->>W: 查库存周转 / 积压商品
    W-->>MB: 两项结果
    MC->>W: 查新增客户 / 客户活跃度
    W-->>MC: 两项结果
    MA-->>R: 销售结论
    MB-->>R: 库存结论
    MC-->>R: 客户结论
    R-->>U: 汇总报告
```

这张图的关键是"两层委派 + 反向汇总"：Root 不碰具体查询，只拆任务和收结果；Manager 再把子任务拆给 Worker。

适用场景：任务复杂度高，需要分层分解。常用于多 Agent 协作场景。

> → [教程 00-Agent基础与核心/09-多Agent协作 Agent 协作]：树形分解配合多 Agent 的分层委派架构。

### 3.4 分解策略选择

| 策略 | 适用条件 | 优势 | 劣势 |
|------|---------|------|------|
| **顺序分解** | 步骤间强依赖 | 简单可靠 | 无法并行，总时间长 |
| **并行分解** | 步骤间无依赖 | 快，充分利用并发 | 需要处理结果合并 |
| **树形分解** | 任务高度复杂 | 清晰的层级结构 | 实现复杂，需要多 Agent |


## 4. Spring AI 2.0 中的实现

### 4.1 整体实现思路

Plan-and-Execute 在 Spring AI 中没有内置的一行开关——它需要你**组合多个 Spring AI 能力**来实现：

| 组成 | 用什么实现 |
|------|-----------|
| Planner | 专用 ChatClient + 结构化输出（`entity`） |
| Executor | 另一个 ChatClient + 工具调用 |
| 调度器 | Java 代码 + `CompletableFuture`（并行） |
| 横切能力 | Advisor（日志 / 监控 / 重试） |

四者不是一条流水线：Planner 与 Executor 各是一个 ChatClient，调度器与 Advisor 横切在编排层。一次任务里它们怎么协作：

```mermaid
sequenceDiagram
    autonumber
    participant C as PlanExecuteController
    participant P as Planner ChatClient
    participant V as PlanValidator
    participant E as Executor ChatClient
    participant A as Advisor 链
    participant T as ReportTools

    C->>P: entity(ExecutionPlan) 生成计划
    P-->>C: 结构化计划
    C->>V: 校验四类坏计划
    V-->>C: 通过
    C->>E: execute(plan)
    E->>A: 每次模型调用经过日志 / 监控 / 重试
    A-->>E: 放行
    E->>T: 调用工具执行步骤
    T-->>E: 步骤结果
    E-->>C: 各步结果 Map
    C->>C: 汇总成最终报告
```

这张图回答"四个组成各自站在哪"：Planner 与 Executor 是两个独立的 ChatClient；调度器（Controller + Executor 的批次循环）负责谁等谁；Advisor 横切在每次模型调用上。

### 4.2 步骤一：定义计划结构

```java
import com.fasterxml.jackson.annotation.JsonProperty;

// Spring AI 2.0.0 — 计划的结构化定义
public record ExecutionPlan(
    String taskSummary,
    List<PlanStep> steps
) {
    public record PlanStep(
        int order,                    // 步骤序号
        String description,           // 步骤描述
        String toolName,              // 要调用的工具名
        Map<String, String> params,   // 工具参数
        List<Integer> dependsOn,      // 依赖的前置步骤序号（空列表=无依赖，可并行）
        String expectedOutput         // 预期输出描述
    ) {}
}
```

### 4.3 步骤二：Planner——用结构化输出生成计划

```java
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Component;

// Spring AI 2.0.0 — Planner：将任务分解为结构化计划
@Component
public class PlanGenerator {

    private final ChatClient plannerClient;

    public PlanGenerator(ChatClient.Builder builder) {
        // Planner 用独立的 ChatClient，不绑定工具（它的任务是"规划"，不是"执行"）
        this.plannerClient = builder
                .defaultSystem("""
                    你是一个任务规划专家。你的职责是将用户任务分解为可执行的步骤清单。

                    原则：
                    1. 每个步骤必须明确指定用哪个工具、传什么参数
                    2. 标注步骤之间的依赖关系（dependsOn）
                    3. 没有依赖关系的步骤可以并行
                    4. 步骤数量控制在 3-8 个之间
                    5. 最后一步通常是"综合分析"或"汇总输出"

                    可用工具列表：
                    - queryRevenue(quarter): 查询指定季度总营收
                    - queryOrderCount(quarter): 查询指定季度订单量
                    - queryCustomerCount(quarter): 查询指定季度新增客户数
                    - calculateGrowthRate(current, previous): 计算增长率
                    - generateChart(data, type): 生成图表
                    """)
                .build();
    }

    public ExecutionPlan generatePlan(String userTask) {
        return plannerClient.prompt()
                .user(userTask)
                .call()
                .entity(ExecutionPlan.class);  // 结构化输出：直接映射为 Java 对象
    }
}
```

**`entity(...)` 结构化输出规格**（`ChatClient.CallResponseSpec` 上的方法，javap 实证）——这张表回答"entity 一共有哪些重载、转换失败抛什么"：

| 重载签名 | 适用场景 |
|----------|---------|
| `<T> T entity(Class<T> type)` | 目标是简单类型/record（本篇用法），内部用 `BeanOutputConverter` 生成 JSON Schema 约束并反序列化 |
| `<T> T entity(Class<T> type, Consumer<EntityParamSpec> consumer)` | 同上，且需要微调字段描述/属性名（`EntityParamSpec`） |
| `<T> T entity(ParameterizedTypeReference<T> type)` | 目标带泛型（如 `List<PlanStep>`），`Class` 表达不了泛型参数时用 |
| `<T> T entity(ParameterizedTypeReference<T> type, Consumer<EntityParamSpec> consumer)` | 同上 + 字段微调 |
| `<T> T entity(StructuredOutputConverter<T> converter)` | 完全接管格式转换策略（自备 converter） |
| `<T> T entity(StructuredOutputConverter<T> converter, Consumer<EntityParamSpec> consumer)` | 同上 + 字段微调 |

- **返回值**：目标类型 `T` 的实例；模型输出经过 JSON Schema 约束，正常路径直接得到可用对象，不返回 null。
- **异常**：模型输出无法反序列化为 `T` 时，底层 Jackson 反序列化抛**非受检**异常（`tools.jackson.core.JacksonException` 及其子类，如 `DatabindException`）——Plan-and-Execute 中 Planner 是第一环，建议对 `generatePlan` 做 try-catch 兜底或重试，否则整条流水线在第一步就断。
- 同族的 `responseEntity(...)` 重载在拿到 `T` 之外还保留原始 `ChatResponse`（要看 token 用量/finishReason 时用）。

当用户发送 "帮我生成 Q3 季度销售分析报告，需要和 Q2 对比" 时，Planner 输出：

```json
{
  "taskSummary": "Q3销售分析报告（对比Q2）",
  "steps": [
    {"order": 1, "description": "查询Q3总营收", "toolName": "queryRevenue",
     "params": {"quarter": "Q3"}, "dependsOn": [], "expectedOutput": "Q3营收数字"},
    {"order": 2, "description": "查询Q3订单量", "toolName": "queryOrderCount",
     "params": {"quarter": "Q3"}, "dependsOn": [], "expectedOutput": "Q3订单数"},
    {"order": 3, "description": "查询Q2总营收", "toolName": "queryRevenue",
     "params": {"quarter": "Q2"}, "dependsOn": [], "expectedOutput": "Q2营收数字"},
    {"order": 4, "description": "计算营收增长率", "toolName": "calculateGrowthRate",
     "params": {"current": "${step1.result}", "previous": "${step3.result}"},
     "dependsOn": [1, 3], "expectedOutput": "增长率百分比"},
    {"order": 5, "description": "生成对比图表", "toolName": "generateChart",
     "params": {"data": "${step1.result},${step3.result}", "type": "bar"},
     "dependsOn": [1, 3], "expectedOutput": "图表URL"},
    {"order": 6, "description": "汇总分析报告", "toolName": "none",
     "params": {}, "dependsOn": [1,2,3,4,5],
     "expectedOutput": "最终报告文本"}
  ]
}
```

注意步骤 1、2、3 的 `dependsOn` 为空——它们可以并行执行。

#### 新手第一坑①：模型不按 schema 出计划——计划 JSON 解析失败

上面 `entity` 规格表写着"正常路径直接得到可用对象"，但有个前提藏在异常栏里：**模型输出的 JSON 得真能对上 `ExecutionPlan` 的结构**。对不上时，底层 Jackson 反序列化直接抛非受检异常——Planner 是流水线第一环，它一炸，Executor 根本没机会上场。模型跑偏的形态常见三种：

- **围栏与杂文**：输出被 Markdown 代码块围栏包住，或前后带"好的，以下是您的计划："之类客套话——反序列化拿到的不是纯 JSON；
- **字段漂移**：漏写 `dependsOn`、把 `params` 写成字符串而不是对象、`steps` 数组里混进了说明文字；
- **值越界**：`toolName` 编了一个提示词清单里不存在的工具名（"幻觉"——模型一本正经地编造不存在的东西）。

根子在于：`entity(Class)` 的约束是**软约束**——它靠 `BeanOutputConverter` 把 JSON Schema 作为格式说明拼进提示词，请求模型"按这个格式输出"。格式说明写得再细，也只是叮嘱，不是合同。就像点菜时叮嘱"不要香菜"：多数时候管用，后厨一忙照样忘。类比到此为止——工程上不指望叮嘱百分百生效，指望的是**失败要便宜**。三层防御，一层比一层硬：

**第一层：解析失败就重试，把失败原因回喂给模型。** 给 `PlanGenerator` 加一个带重试的版本（★ 本步新增方法，挂进上面 `PlanGenerator` 类，与 `generatePlan` 并列）：

```java
// Spring AI 2.0.0 — 计划生成重试：解析失败，把原因喂回给模型再要一次
public ExecutionPlan generatePlanWithRetry(String userTask) {
    String prompt = userTask;
    // 上限 3 次：绝大多数格式跑偏一次回喂就能自愈，超过三次多半不是格式问题
    for (int attempt = 1; attempt <= 3; attempt++) {
        try {
            return plannerClient.prompt()
                    .user(prompt)
                    .call()
                    .entity(ExecutionPlan.class);
        } catch (Exception ex) {
            // 关键动作是"回喂"：告诉模型上一轮错在哪，它下一轮才知道改什么。
            // 比起换提示词模板碰运气，让模型看着自己的报错自愈，命中率高得多
            prompt = userTask + "\n\n注意：你上一次的输出无法解析为计划 JSON（原因：" + ex.getMessage()
                    + "）。请只输出符合字段要求的 JSON，不要代码块围栏，不要任何解释文字。";
        }
    }
    // 三次都失败，问题多半不在格式而在任务本身（描述太含糊/工具清单不清）——
    // 此时该终止让人介入，而不是无限重试
    throw new IllegalStateException("计划生成连续 3 次解析失败，任务终止：" + userTask);
}
```

**第二层：解析成功 ≠ 计划可用，执行前再校验。** 字段齐了但值不合法——幻觉工具名、漏报依赖——要在执行前拦住，校验器见 §4.4 末尾的新手第一坑②。

**第三层：把软约束升级成硬约束。** 如果所用模型的供应商在 API 层支持结构化输出（服务端强制把输出收敛到 schema，不再靠叮嘱），`entity` 的字段微调入口可以直接打开这个开关：

```java
// Spring AI 2.0.0 — EntityParamSpec 上的两个开关（均改自身并返回自身，可链式）
ExecutionPlan plan = plannerClient.prompt()
        .user(userTask)
        .call()
        .entity(ExecutionPlan.class, spec -> spec.useProviderStructuredOutput());
```

`useProviderStructuredOutput()` 把格式约束从"提示词叮嘱"升级为"供应商 API 强制"（前提是模型支持，如 OpenAI 的 structured outputs）；同族的 `validateSchema()` 则在客户端侧挂校验 Advisor（`StructuredOutputValidationAdvisor`），对返回结果做 schema 比对。两个方法都定义在 `ChatClient.EntityParamSpec` 上、返回 `EntityParamSpec`。注意：开了硬约束，前两层防御也建议保留——供应商约束收敛的是 JSON 的**形状**，防不住幻觉工具名这种**内容**错误。

### 4.4 步骤三：Executor——执行计划

<!-- ★ 一致性修正（2026-10-22 深化校订）：原文两处偏差——"§2.3 的 Reactor 对照"精确节号应为 §2.3.1（Reactor 形态对照）；"08 篇末尾的生产态提示"原为悬空自引用（篇尾并无此块），已在本篇 §9 末补上 -->
> **前置小知识 · CompletableFuture**（下面代码用到，之前没讲过，30 秒补齐）：它是 Java 原生的"未来结果"对象，四个方法够读这段代码——`runAsync(任务, 线程池)` 把任务提交到线程池立刻返回（不等待）；`allOf(futures...)` 打包一组等待；`join()` 阻塞直到全部完成；`ConcurrentHashMap` 接住并行写入的结果。与虚拟线程的关系：`CompletableFuture` 管"编排"（谁等谁、谁并行），线程池管"在哪跑"——把 `Executors.newFixedThreadPool(4)` 换成 `Executors.newVirtualThreadPerTaskExecutor()`，编排代码一行不改（虚拟线程详见 [教程 02-Java21语言基座/02-虚拟线程]）。WebFlux 全响应式的等价写法见本篇末尾的生产态提示与 [教程 15-架构师进阶/09-Agent工作流编排 §2.3.1] 的 Reactor 对照。

```java
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Component;
import java.util.*;
import java.util.concurrent.*;

// Spring AI 2.0.0 — Executor：按计划执行步骤
@Component
public class PlanExecutor {

    private final ChatClient executorClient;
    private final ReportTools tools;
    private final ExecutorService pool = Executors.newFixedThreadPool(4);

    public PlanExecutor(ChatClient.Builder builder, ReportTools tools) {
        // Executor 用另一个 ChatClient，绑定工具
        this.tools = tools;
        this.executorClient = builder
                .defaultSystem("你是执行者。严格按照指令调用工具，返回工具结果。")
                .defaultTools(tools)
                .build();
    }

    public Map<Integer, String> execute(ExecutionPlan plan) throws Exception {
        Map<Integer, String> results = new ConcurrentHashMap<>();
        List<PlanStep> pending = new CopyOnWriteArrayList<>(plan.steps());

        while (!pending.isEmpty()) {
            // 找出所有依赖已满足的步骤
            List<PlanStep> ready = pending.stream()
                    .filter(step -> step.dependsOn().stream()
                            .allMatch(results::containsKey))
                    .toList();

            if (ready.isEmpty()) {
                throw new IllegalStateException("检测到循环依赖！");
            }

            // 并行执行所有就绪步骤
            List<CompletableFuture<Void>> futures = ready.stream()
                    .map(step -> CompletableFuture.runAsync(() -> {
                        String result = executeStep(step, results);
                        results.put(step.order(), result);
                        pending.remove(step);
                    }, pool))
                    .toList();

            // 等待这一批完成
            CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).join();
        }

        return results;
    }

    private String executeStep(PlanStep step, Map<Integer, String> previousResults) {
        // 替换参数中的 ${stepN.result} 占位符
        Map<String, String> resolvedParams = new HashMap<>();
        for (var entry : step.params().entrySet()) {
            String value = entry.getValue();
            for (var e : previousResults.entrySet()) {
                value = value.replace("${step" + e.getKey() + ".result}", e.getValue());
            }
            resolvedParams.put(entry.getKey(), value);
        }

        // 用 Executor ChatClient 执行这一步
        String stepPrompt = String.format(
                "执行步骤：%s\n使用工具：%s\n参数：%s",
                step.description(), step.toolName(), resolvedParams);

        return executorClient.prompt()
                .user(stepPrompt)
                .call()
                .content();
    }
}
```

#### 新手第一坑②：依赖声明错误——并行执行了有依赖的步骤

上面 `execute` 的调度逻辑只认 `dependsOn` 字段：依赖满足的进"就绪批次"，整批并行。这意味着**计划的正确性完全押在模型如实声明依赖上**——而模型最常见的错恰恰是漏报：步骤 4 明明要拼 `${step1.result}`，`dependsOn` 却写成了 `[]`。

后果链条值得逐步看清，因为**它全程不报错**。先看这个坏计划跑起来的样子：

```mermaid
sequenceDiagram
    autonumber
    participant D as 分发器
    participant E as Executor
    participant T as 工具

    Note over D: 计划里步骤 4 漏写 dependsOn（本应依赖步骤 1）
    par 被误判为同一批
        D->>E: 步骤1 查 Q3 营收
        D->>E: 步骤4 算增长率（参数含 ${step1.result}）
    end
    E->>E: 替换占位符：step1 结果还没到
    E->>T: 用未替换的 "${step1.result}" 调 calculateGrowthRate
    T-->>E: 查空 / 报错 / 编一个数
    E-->>D: 垃圾结果
    D-->>D: 流水线照常完成，无任何异常
```

图上这一串没有任何一个红叉——这就是它危险的地方。逐步拆开：

1. 步骤 4 被当成"无依赖"，和步骤 1 进同一批并行起跑；
2. `executeStep` 替换占位符时，`results` 里还没有步骤 1 的结果——`${step1.result}` 替换不到值，**原样留在参数里**；
3. 工具拿着 `${step1.result}` 这串字符去当查询参数，要么查空，要么 Executor 的 LLM 看着占位符自由发挥编一个数；
4. 流水线照样跑完，交付一份建立在垃圾参数上的报告——错误要到人看最终报告时才暴露。

对比一下：循环依赖会在 `ready.isEmpty()` 处当场抛 `IllegalStateException`——**会炸的 bug 反而是安全的**，静默产出垃圾的才难缠。

判据一句话：**参数里出现的每个 `${stepN.result}`，N 必须出现在 `dependsOn` 里**。反方向不要求——`dependsOn` 里声明了但参数里没用，也是合法的（"必须等它完成，只是不用它的值"是纯时序约束）。修法是规划之后、执行之前跑一次校验器，把四类坏计划全拦住：

```java
// Spring AI 2.0.0 — 计划校验器：执行前拦住序号重复/幻觉工具/悬空依赖/漏报依赖
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class PlanValidator {

    // 匹配参数值里的结果占位符，捕获组取出步骤序号，如 ${step1.result} 取出 "1"
    private static final Pattern PLACEHOLDER = Pattern.compile("\\$\\{step(\\d+)\\.result}");

    // 返回错误清单：空列表 = 计划合法，可进执行器；非空 = 带着清单去重新规划
    public static List<String> validate(ExecutionPlan plan, Set<String> allowedTools) {
        List<String> errors = new ArrayList<>();

        // 第一遍：收集全量序号，顺带查两类"一眼假"
        Set<Integer> allOrders = new HashSet<>();
        for (ExecutionPlan.PlanStep step : plan.steps()) {
            // 序号不能重复——order 是并行调度的唯一钥匙，重复会让结果互相覆盖
            if (!allOrders.add(step.order())) {
                errors.add("步骤序号重复：" + step.order());
            }
            // 幻觉工具名——Planner 编了清单之外的工具，此时拦比执行期炸便宜
            if (!"none".equals(step.toolName()) && !allowedTools.contains(step.toolName())) {
                errors.add("步骤" + step.order() + " 引用了可用清单之外的工具：" + step.toolName());
            }
        }

        // 第二遍：依赖一致性（需要全量序号收齐才能判"悬空"）
        for (ExecutionPlan.PlanStep step : plan.steps()) {
            for (int dep : step.dependsOn()) {
                // 悬空依赖——依赖了不存在的序号。不拦的话该步骤永远不就绪，
                // 执行器最终误报"循环依赖"（真凶是引错号，不是环）
                if (!allOrders.contains(dep)) {
                    errors.add("步骤" + step.order() + " 依赖了不存在的步骤序号：" + dep);
                }
            }
            // 漏报依赖（本坑核心）：占位符引用 ⊆ dependsOn——用了谁的结果，就得声明等谁
            for (String value : step.params().values()) {
                Matcher m = PLACEHOLDER.matcher(value);
                while (m.find()) {
                    int ref = Integer.parseInt(m.group(1));
                    if (!step.dependsOn().contains(ref)) {
                        errors.add("步骤" + step.order() + " 的参数引用了 step" + ref
                                + " 的结果，但 dependsOn 未声明它——并行调度时占位符会替换不到值");
                    }
                }
            }
        }
        return errors;
    }
}
```

接线位置在编排器（§4.5）里：`generatePlan` 之后、`execute` 之前。`errors` 非空时别硬跑——把错误清单拼进提示词重新规划（复用坑①的重试骨架，把 `ex.getMessage()` 换成 `String.join("；", errors)` 即可）：模型看着自己错在哪一条去改，比从头再规划命中率高。

顺带交代一个容易误解的点：`${step1.result}` 这套占位符语法是本篇自定的约定（由 Planner 按系统提示里的说明生成、`executeStep` 负责替换），**不是 Spring AI 的功能**——所以校验逻辑完全由你掌握，不存在"框架已经替你校验过了"这回事。

### 4.5 步骤四：编排器——串联 Plan 和 Execute

```java
// Spring AI 2.0.0 — 编排器：入口 Controller
import org.springframework.web.bind.annotation.*;
import java.util.Map;

@RestController
public class PlanExecuteController {

    private final PlanGenerator planner;
    private final PlanExecutor executor;

    public PlanExecuteController(PlanGenerator planner, PlanExecutor executor) {
        this.planner = planner;
        this.executor = executor;
    }

    @PostMapping("/report")
    public ReportResponse generateReport(@RequestBody String task) throws Exception {
        // 阶段一：规划
        ExecutionPlan plan = planner.generatePlan(task);
        System.out.println("计划已生成，共 " + plan.steps().size() + " 步");

        // 阶段二：执行
        Map<Integer, String> results = executor.execute(plan);

        // 汇总最终结果
        String finalReport = results.values().stream()
                .reduce("", (a, b) -> a + "\n\n" + b);

        return new ReportResponse(plan, finalReport);
    }

    public record ReportResponse(ExecutionPlan plan, String report) {}
}
```

### 4.6 Replan 机制：执行中修正计划

实际执行中，某些步骤可能失败或返回意外结果。Replan（重新规划）机制让 Agent 在执行后检查是否需要调整计划：

```java
// Spring AI 2.0.0 — Replan 检查器
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Component;
import java.util.List;
import java.util.Map;

@Component
public class ReplanChecker {

    private final ChatClient client;

    public ReplanChecker(ChatClient.Builder builder) {
        this.client = builder
                .defaultSystem("""
                    你是一个计划审查员。根据原始计划和已执行的步骤结果，
                    判断：
                    1. 计划是否需要修改？
                    2. 是否有步骤需要重新执行？
                    3. 是否需要新增步骤？

                    输出 JSON：
                    {"needsReplan": true/false, "reason": "...", "newSteps": [...]}
                    """)
                .build();
    }

    public ReplanResult check(ExecutionPlan plan, Map<Integer, String> results) {
        return client.prompt()
                .user("计划：" + plan + "\n执行结果：" + results)
                .call()
                .entity(ReplanResult.class);
    }

    public record ReplanResult(boolean needsReplan, String reason, List<ExecutionPlan.PlanStep> newSteps) {}
}
```

Replan 的一次真实触发（步骤 4 硬失败）：

```mermaid
sequenceDiagram
    autonumber
    participant O as 编排器
    participant E as Executor
    participant T as 工具
    participant R as ReplanChecker
    participant P as Planner

    O->>E: 执行步骤4 算增长率
    E->>T: 调 calculateGrowthRate
    T--xE: 超时 / 异常（重试 2 次仍失败）
    E-->>O: 步骤4 硬失败
    O->>R: 对照 expectedOutput 检查
    R-->>O: needsReplan=true（原因：数据源超时）
    O->>P: 带着失败原因重新规划
    P-->>O: 新计划（换数据源 / 先出摘要）
    O->>E: 继续执行新计划
```

这张图回答"Replan 为什么不是简单重试"：重试解决的是瞬时抖动，Replan 解决的是"按原计划已经走不通"——把失败原因喂回 Planner，换一条路径。

#### 新手第一坑③：计划过时——Replan 什么时候该触发

§4.6 的 `ReplanChecker` 解决的是"怎么查"（拿计划和执行结果问一次 LLM）。真正决定这套机制是助力还是负资产的，是"**什么时候查、查到什么才真动计划**"。判据不清只有两个坏极端：从不触发——计划带着过时前提一路跑到底，交付全错；每步都触发——退化成 ReAct（§5.1 里"适应性高"的优势全回来了），还额外多付每步一次审查调用的钱。

先给判断路径。检查点至少设在**整个计划跑完后**（§2.1 校验阶段的位置）；步骤多、单步贵时加密到**每批跑完查一次**：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    CHECK["执行到检查点<br/>对照计划与结果"] --> T1{"① 步骤硬失败？<br/>重试仍异常/超时"}
    T1 -->|"是"| REPLAN["触发 Replan<br/>失败原因写进重规划提示词"]
    T1 -->|"否"| T2{"② 结果与 expectedOutput<br/>语义不符？"}
    T2 -->|"是"| REPLAN
    T2 -->|"否"| T3{"③ 计划前提变了？<br/>需求改口径/数据源下线"}
    T3 -->|"是"| REPLAN
    T3 -->|"否"| KEEP["计划有效<br/>继续剩余步骤"]
    REPLAN --> LIMIT{"本任务已 replan ≥ 2 次？"}
    LIMIT -->|"否"| NEWPLAN["按新计划继续执行"]
    LIMIT -->|"是"| FALLBACK["任务其实不可预知<br/>退回 ReAct（§5.2）"]

    style REPLAN fill:#fff9c4
    style KEEP fill:#c8e6c9
    style FALLBACK fill:#ffcdd2
```

三类信号该触发，两类偏差**不该**——边界比触发清单更重要，因为初学者最常把后两类也拿去 replan，白白烧 token：

| 信号 | 典型样子 | 处置 |
|------|---------|------|
| ① 步骤硬失败 | 工具抛异常/超时，重试 2-3 次仍失败 | **触发**：失败原因喂给 Planner 重新规划绕路 |
| ② 结果语义偏离 | `expectedOutput` 写"Q3营收数字"，返回的却是权限错误页/空集/别的季度 | **触发**：结果和预期不是一回事 |
| ③ 计划前提变化 | 执行到一半需求方改口径（"对比 Q1，不是 Q2"）、外部数据源下线 | **触发**：计划的出发点已不成立 |
| 格式偏差 | 值对，形状不同（`42.5%` vs `0.425`；带明细的 JSON vs 纯数字） | **不触发**：走 §8.2 的参数解析容错 |
| 措辞偏差 | 返回"Q3总营收 1.2 亿元（含税）"，比预期多了个括号注释 | **不触发**：值就是预期值，别折腾 |

两条纪律收束：

- **频率**：默认整个计划查一次就够；要加密也是"每批一次"（§4.4 `while` 循环每轮末尾调 `ReplanChecker.check`），**不要逐步查**——replan 本身是一次 LLM 调用，逐步查等于执行成本接近翻倍，计划频繁变动也让并行批次失去意义。
- **上限**：整个任务 replan 不超过 2 次。超过这个数，说明任务的真实步骤并不可预知——它本来就该用 ReAct（§5.2），继续 replan 只是在用更贵的方式模拟探索。

框架里的对应机制（"计划失败之后"的重规划语义由框架接管是什么样）见 [教程 26-AgentScopeJava框架/12-计划模式与任务管理 §3.2]——本篇立判据，那边讲框架实现对照，分工不重复。

### 4.7 一次报表任务的全流程（含失败分支）

§1.3 那张 P&E 图画的是"一切顺利"的路径；真实流水线还有三道失败分支。把 §4.2-§4.6 的全部零件串成一条完整时间线：

```mermaid
sequenceDiagram
    autonumber
    actor U as 用户
    participant C as PlanExecuteController
    participant P as Planner
    participant V as PlanValidator
    participant E as Executor
    participant R as ReplanChecker

    U->>C: POST /report（任务描述）
    loop 解析失败最多回喂重试 3 次
        C->>P: 生成计划（entity 结构化输出）
        P-->>C: ExecutionPlan，或解析异常
    end
    C->>V: 校验（序号 / 工具名 / 依赖 / 占位符）
    alt 校验不通过
        V-->>C: 错误清单
        C->>P: 带错误清单重新规划
    else 校验通过
        V-->>C: 通过
    end
    C->>E: execute(plan)
    loop 按 dependsOn 分批，批内并行
        E->>E: 替换 ${stepN.result} 占位符
        E->>E: 执行本批步骤
    end
    E-->>C: 各步骤结果
    C->>R: 对照 expectedOutput 检查结果
    alt 命中三类信号且 replan < 2 次
        R-->>C: 需要重新规划
        C->>P: 重新规划
    else 计划有效
        R-->>C: 继续
    end
    C-->>U: ReportResponse（计划 + 最终报告）
```

读图三个要点：

- **坏计划在第一环就被拦住**：第 4-12 步是两道闸（解析重试 + 计划校验），它们发生在任何工具执行之前——这是"失败要便宜"的落点。
- **失败分支是循环，不是异常**：解析失败回喂原因、校验失败带错误清单重规划、结果偏离再 Replan，三者都用"带着反馈再问一次"的套路（§4.3 坑①、§4.4 坑②、§4.6）。
- **两个上限是防失控的刹车**：解析重试 3 次、Replan 2 次；超过就要么终止让人介入，要么承认任务本来就不可预知、退回 ReAct（§5.2）。


## 5. Plan-and-Execute vs ReAct：深度对比

执行流层面的形状完全不同：ReAct 是"走一步看一步"的单链（每一步的结果决定下一步）；Plan-and-Execute 是"先画全景图、各步并行推进、末端汇总"（计划一次成型，执行可并行）。逐项差异见 §5.1。

### 5.1 决策维度对比

| 维度 | ReAct | Plan-and-Execute |
|------|-------|------------------|
| **规划时机** | 每步即时规划 | 开始时全局规划 |
| **LLM 调用模式** | 循环（次数不定） | 规划1次 + 执行N次 |
| **适应性** | 高（每步可调） | 低（计划确定后不轻易改） |
| **并发能力** | 串行 | 可并行 |
| **可追踪性** | 低（路径不可预知） | 高（有完整计划） |
| **成本可预估** | 难 | 可预估（步骤数确定） |
| **上下文消耗** | 高（每轮携带全部历史） | 低（每步可独立执行） |
| **实现复杂度** | 低（框架自动） | 较高（需手动编排） |
| **适合任务** | 探索性、不确定性高 | 步骤明确、可预知 |

### 5.2 何时选 ReAct

ReAct 适合这几类场景：

1. 用户问题千变万化，无法预知步骤
2. 需要根据中间结果动态调整策略
3. 任务路径不确定，需要探索
4. 对实时性要求高——每步虽然串行，但能尽快产出第一个结果

### 5.3 何时选 Plan-and-Execute

Plan-and-Execute 适合这几类场景：

1. 任务步骤可预知（报表、流水线、部署）
2. 需要可追踪（用户想看到计划）
3. 需要并行执行（多个独立子任务）
4. 需要成本预算（LLM 调用次数可控）

### 5.4 混合模式：Plan → ReAct Execute

在实际项目中，两种模式可以组合使用——**用 Plan-and-Execute 出全局计划，用 ReAct 执行每个步骤**：

```mermaid
sequenceDiagram
    autonumber
    participant O as 编排器
    participant P as Planner
    participant E as Executor
    participant R as ReAct Agent
    participant T as 工具

    O->>P: 生成全局计划
    P-->>O: 步骤清单
    loop 每个步骤
        alt 简单工具调用
            O->>E: 直接执行该步骤
            E->>T: 调工具
            T-->>E: 结果
        else 复杂子任务
            O->>R: 交给 ReAct 自主探索
            R->>T: 多轮工具调用
            T-->>R: Observation
            R-->>O: 子任务结果
        end
    end
    O->>O: 汇总最终报告
```

这张图回答"什么时候用哪种执行方式"：步骤能写成一次工具调用就直接执行；需要多轮探索的子任务交给 ReAct Agent，外层计划保持不变。

```java
// Spring AI 2.0.0 — 混合模式实现
public String planAndReActExecute(String task) {
    // 1. 规划
    ExecutionPlan plan = planner.generatePlan(task);

    // 2. 执行——简单步骤直接调工具，复杂步骤交给 ReAct Agent
    StringBuilder report = new StringBuilder();
    for (PlanStep step : plan.steps()) {
        if ("none".equals(step.toolName())) {
            // 汇总步骤——交给 ReAct Agent 综合分析
            String analysis = reactAgent.prompt()
                    .user("基于以下数据写总结：" + report)
                    .call()
                    .content();
            report.append(analysis);
        } else {
            // 普通步骤——直接调工具
            String result = executeStepDirect(step);
            report.append(result).append("\n");
        }
    }
    return report.toString();
}
```


## 6. Plan-and-Execute 的可观测性

Plan-and-Execute 的一个核心优势是**可观测**——因为计划是结构化的，你可以清楚地追踪进度。

### 6.1 计划追踪

计划追踪只做一件事：每个步骤完成时更新计数，前端随时能拉取"走到第几步"。

```mermaid
sequenceDiagram
    autonumber
    participant E as Executor
    participant TR as PlanTracker
    participant API as 查询端点
    actor U as 前端

    loop 每个步骤完成
        E->>TR: step(order, result)
        TR->>TR: 更新 done / total
    end
    U->>API: GET /report/progress
    API->>TR: 读当前快照
    TR-->>API: 3/6（50%）+ 各步状态
    API-->>U: 进度 JSON
```

这张图回答"可观测性从哪来"：追踪器不参与执行，只在旁边记账；前端随时拉取，就能看到"走到第几步、卡在哪一步"。

```java
// Spring AI 2.0.0 — 计划执行追踪
public class PlanTracker {

    public void printProgress(ExecutionPlan plan, Map<Integer, String> results) {
        System.out.println("\n===== 计划执行进度 =====");
        System.out.println("任务：" + plan.taskSummary());

        for (PlanStep step : plan.steps()) {
            String status = results.containsKey(step.order()) ? "✅" : "⏳";
            String deps = step.dependsOn().isEmpty()
                    ? "（无依赖）"
                    : "依赖：" + step.dependsOn();
            System.out.printf("%s 步骤%d: %s [%s]%n",
                    status, step.order(), step.description(), deps);
        }

        int total = plan.steps().size();
        int done = results.size();
        System.out.printf("进度：%d/%d (%.0f%%)%n",
                done, total, (double) done / total * 100);
        System.out.println("========================\n");
    }
}
```

### 6.2 前端可视化

将计划结构化为 JSON 后，前端可以渲染成进度条、看板或甘特图：

```json
{
  "task": "Q3销售分析报告",
  "totalSteps": 6,
  "completedSteps": 3,
  "steps": [
    {"order": 1, "status": "done", "description": "查询Q3总营收"},
    {"order": 2, "status": "done", "description": "查询Q3订单量"},
    {"order": 3, "status": "done", "description": "查询Q2总营收"},
    {"order": 4, "status": "pending", "description": "计算增长率"},
    {"order": 5, "status": "pending", "description": "生成图表"},
    {"order": 6, "status": "pending", "description": "汇总报告"}
  ]
}
```


## 7. 完整示例：自动化报表生成 Agent

```java
// Spring AI 2.0.0 — 报表生成工具
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

@Component
public class ReportTools {

    private final DataWarehouseService dwService;
    private final ChartService chartService;

    // 构造器注入...

    @Tool(description = "查询指定季度的总营收（元）")
    public double queryRevenue(@ToolParam(description = "季度，如 Q1/Q2/Q3/Q4") String quarter) {
        return dwService.queryRevenue(quarter);
    }

    @Tool(description = "查询指定季度的订单总量")
    public int queryOrderCount(@ToolParam(description = "季度") String quarter) {
        return dwService.queryOrderCount(quarter);
    }

    @Tool(description = "查询指定季度新增客户数")
    public int queryCustomerCount(@ToolParam(description = "季度") String quarter) {
        return dwService.queryNewCustomers(quarter);
    }

    @Tool(description = "计算同比增长率百分比")
    public double calculateGrowthRate(
            @ToolParam(description = "当前值") double current,
            @ToolParam(description = "上期值") double previous
    ) {
        if (previous == 0) return 100.0;
        return (current - previous) / previous * 100;
    }

    @Tool(description = "生成图表，返回图表URL")
    public String generateChart(
            @ToolParam(description = "数据，JSON格式") String data,
            @ToolParam(description = "图表类型：bar/line/pie") String type
    ) {
        return chartService.generate(data, type);
    }
}
```

`@Tool` / `@ToolParam` 属性速查（javap 实证）：`@Tool` 四属性——`name()`（默认取方法名）、`description()`（LLM 选工具的依据）、`returnDirect()`（默认 `false`）、`resultConverter()`；`@ToolParam` 两属性——`description()`、`required()`（默认 `true`）。完整属性表与命名规范见 [07-ReAct 推理模式 §3.2]。

> 这里五个工具的 `description` 同时服务两个读者：Executor 的 LLM 靠它选工具（§4.4），Planner 也靠系统提示里的同名工具清单生成 `toolName` 字段（§4.3）——两处清单不一致是 §8.1 "计划质量差"的常见根因。

```java
// Spring AI 2.0.0 — 完整编排
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class ReportAgentConfig {

    @Bean
    ChatClient plannerClient(ChatClient.Builder builder) {
        return builder
                .defaultSystem("""
                    你是报表规划专家。将用户的报表需求分解为可执行步骤。
                    每个步骤指定工具名和参数。无依赖的步骤标记 dependsOn 为空数组。
                    """)
                .build();
    }

    @Bean
    ChatClient executorClient(ChatClient.Builder builder, ReportTools tools) {
        return builder
                .defaultSystem("你是执行者，严格按指令调用工具。")
                .defaultTools(tools)
                .build();
    }
}
```


## 8. 常见陷阱与解决方案

### 8.1 计划质量差

**问题**：Planner 生成的计划步骤不清晰、参数不完整。

**解决**：
- 优化 Planner 的 System Prompt，给出明确的可用工具列表
- 在 Prompt 中提供输出示例（Few-shot）
- 对计划做校验（步骤的工具名是否在可用列表中）

### 8.2 参数占位符解析失败

**问题**：步骤间的参数传递使用 `${step1.result}` 占位符，但前一步的结果格式不匹配。

**解决**：
- 让 Planner 在 `expectedOutput` 中描述输出格式
- 在执行器中做参数解析容错
- 对关键步骤做结果格式校验

### 8.3 并行执行的结果顺序

**问题**：并行步骤的结果合并时顺序混乱。

**解决**：使用 `ConcurrentHashMap` 按步骤序号存储结果，合并时按序号排序。


## 9. 适用场景与不适用场景

### 适用场景

- 报表生成（步骤明确：查数据→算指标→画图→写总结）
- ETL 数据流水线（抽取→转换→加载→校验）
- CI/CD 部署流水线（构建→测试→部署→验证）
- 批量数据处理（多维度查询→聚合→导出）
- 需要向用户展示进度和计划的场景（用户想看到"先做什么再做什么"）
- 需要成本预算的场景（步骤数确定，可以预估总成本）

### 不适用场景

- 探索性任务（步骤不可预知，如 Bug 诊断、问题排查）
- 用户问题千变万化的客服场景（用 ReAct 更灵活）
- 简单的一问一答（不需要规划，直接回答）
- 实时对话（计划阶段增加延迟，不适合需要快速响应的场景）
- 任务只有1-2步（规划的开销大于收益，直接执行即可）

### 生产态提示：Executor 的 WebFlux 响应式等价

§4.4 的并行调度是"线程池 + `CompletableFuture.allOf(...).join()`"，在阻塞式代码里完全够用。但若你的服务是 WebFlux 全响应式，这套写法必须换形——EventLoop 上禁止阻塞等待（`join()` 一挂，事件循环停摆），自建线程池跑任务也绕开了 Reactor 的调度体系。对应关系一张表：

| §4.4 的阻塞形态 | Reactor 等价形态 | 一句话说明 |
|----------------|-----------------|-----------|
| 自建 `ExecutorService` 线程池 | Reactor 调度器（如 `boundedElastic`） | "在哪跑"交给调度器，不自建池 |
| 一批 futures 并行 | `Flux.flatMap(执行逻辑, 并发度)` | 并发度参数就是"一批最多同时跑几个" |
| `ConcurrentHashMap` 按序号收结果 | `flatMapSequential(...)` | 照样并行执行，但结果**按原顺序**落下，序号语义保留 |
| `allOf(...).join()` 等整批 | 不需要了——完成信号沿链自动传播 | 响应式里没有"阻塞着等"这回事 |

一句话记忆：`join()` 换成"什么都不写"（等待在 Reactor 里是隐式的），线程池大小换成 `flatMap` 的并发度参数，`ConcurrentHashMap` 换成 `flatMapSequential` 的保序输出。完整可抄的 Reactor 版调度器见 [教程 15-架构师进阶/09-Agent工作流编排 §2.3.1]（Reactor 形态对照）；"为什么 EventLoop 上不能阻塞"的底层原理见 [教程 03-WebFlux与响应式编程/06-线程模型与调度器]。


## 10. 本章总结

| 概念 | 一句话 |
|------|--------|
| **Plan-and-Execute** | 先用 Planner 生成结构化计划，再用 Executor 按计划执行 |
| **Planner** | 专用 ChatClient，用结构化输出（entity）生成步骤清单 |
| **Executor** | 按计划调用工具执行每个步骤，支持并行 |
| **任务分解** | 顺序（强依赖）、并行（无依赖）、树形（层级分解） |
| **Replan** | 执行后检查结果，必要时修正计划 |
| **混合模式** | Plan-and-Execute 做全局规划 + ReAct 做复杂子步骤 |
| **vs ReAct** | P&E 适合可预知任务（可追踪/可并行/可预算），ReAct 适合探索性任务 |
| **可观测性** | 结构化计划可以直接渲染为进度条、甘特图 |

### 进阶衔接地图：本篇止步，往后去哪

本篇给的是 Plan-and-Execute 的**最小可用实现**：单进程、内存态、只认 `dependsOn` 的扁平调度。它装不下所有需求——四个方向各有一篇"升级路线"，按需取用：

| 你撞到的问题 | 升级方向 | 那边有什么、本篇为什么停在这 |
|-------------|---------|---------------------------|
| 步骤关系超出"依赖列表"：要条件分支、循环、按中间结果走不同路径 | [教程 15-架构师进阶/09-Agent工作流编排] | 完整 DAG 编排（三种基本模式）、条件分支与循环、状态机 vs 工作流选型、Spring AI 生态编排框架——本篇调度器只有"依赖满足就跑" |
| 步骤数上百，要预算上限与死循环防护 | [教程 22-前沿专题/06-超长任务与分布式工作流引擎 §3.3] | 预算闸门（Token/轮次/时长）、幂等重试、死循环防护——本篇的"可预算"只到"步骤数确定所以调用量可预估" |
| 计划要活过进程重启：跑到一半崩了想续跑 | [教程 15-架构师进阶/14-长任务持久化与中断恢复] | 检查点、断点恢复、状态持久化——本篇的计划与结果全在内存 Map 里，进程一挂全没 |
| 不想手写 Planner/Executor 这套骨架 | [教程 26-AgentScopeJava框架/12-计划模式与任务管理] | AgentScopeJava 把计划模式做成框架内置：专用计划工具、任务管理、重规划语义（§3.2）；其 §3.1 的"什么任务值得先规划"判据表与本篇 §9 互补——本篇管原理，那边管框架实现对照 |

读法建议：这张表是"出问题时查表"，不是"继续学习的必经之路"——先撞到哪个问题再去哪篇，不必顺序通读。

### 合上书自测

1. `entity(ExecutionPlan.class)` 一共有几类重载（按参数划分）？目标类型带泛型（如 `List<T>`）时该用哪个？
2. `entity(...)` 转换失败时抛的是受检还是非受检异常？在 Plan-and-Execute 流水线里应该在哪个环节兜底？
3. Planner 的 ChatClient 为什么不绑定工具，而 Executor 的必须绑定？这对应 §2.2 表格里哪个组件职责？
4. `dependsOn` 为空列表意味着什么？Executor 用什么数据结构支撑并行执行与结果合并？
5. `${step1.result}` 占位符解析失败属于 §8 的哪个陷阱？三招缓解手段分别是什么？
6. 混合模式（§5.4）中，什么样的步骤交给 ReAct Agent、什么样的步骤直接调工具？判据是什么？
7. Replan 触发判据（§4.6 末）里，哪两类偏差**不该**触发 replan？各自该走哪条既有出路（§几）？
8. `PlanValidator` 拦的四类错误中，哪一类不拦会把执行器带进"循环依赖"误报？漏报依赖的判据口诀是哪一句？

**下一篇**：[09-多 Agent 协作](09-多Agent协作.md) — 多个 Agent 如何协作完成复杂任务。


> → [教程 00-Agent基础与核心/07-ReAct推理模式 推理模式]：Thought-Action-Observation 循环，ReAct 的完整实现。
> → [教程 00-Agent基础与核心/09-多Agent协作 Agent 协作]：树形分解配合多 Agent 的分层委派架构。
> 想深入？→ Plan-and-Solve 论文（[arxiv.org/abs/2305.04091](https://arxiv.org/abs/2305.04091)）：Plan-and-Execute 思想的论文源头。<!-- ★ 一致性修正：同 §1.2，原 01夹/00-Transformer架构 锚点无论文内容 -->
> 遇到阻塞？→ [教程 05-SpringAI核心机制/02-Advisor链与拦截器]：Advisor 的完整生命周期和自定义实现。<!-- ★ 一致性修正：原指向 03夹/03-Sinks详解（WebFlux Sinks 篇，与 Advisor 无关），Advisor 正家经核实为 05夹/02（其定位即"Advisor 生命周期与自定义实现"） -->
