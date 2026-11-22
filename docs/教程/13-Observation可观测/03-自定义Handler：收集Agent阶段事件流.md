# 自定义 Handler：把 Agent 各阶段输出收集成事件流

> **定位**：console 散落的文本只适合单次调试。这一关做你要的第二层——**自定义消费**：写一个 Agent 事件收集 Handler，把 LLM 调用、工具执行、错误按阶段抽取成结构化事件（`AgentEvent`），存进按 traceId 归组的会话缓冲，并暴露查询接口。它是 05 关前端时间线的直接数据源。
>
> **前置阅读**：[教程 00-Agent基础与核心/02-ChatClient与对话模型]。


## 3.1 设计先行：工业级的事件模型

不直接把 `Observation.Context` 塞给前端——Context 是框架对象（含不可序列化字段），且暴露面失控。正确做法：**在 Handler 里抽取领域字段，产出自己的 DTO**（这与 CLAUDE.md"存可序列化 Map、读时重建"的教训同源——凡跨边界传对象，先定义稳定契约）：

```java
// src/main/java/demo/demo01/config/AgentEvent.java
package demo.demo01.config;

import java.time.Instant;

/** Agent 阶段事件的稳定契约：阶段类型 + 摘要 + 时间戳 */
public record AgentEvent(
        String phase,      // CHAT_CLIENT / LLM / TOOL / ERROR / BUSINESS
        String name,       // span 名或工具名
        String detail,     // 摘要（prompt片段/参数/结果）
        Instant time) {
}
```

## 3.2 收集器：一个 Handler，认领三类 Context

```java
// src/main/java/demo/demo01/config/AgentEventCollector.java（完整文件，v1）
package demo.demo01.config;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import org.springframework.ai.chat.client.observation.ChatClientObservationContext;
import org.springframework.ai.chat.observation.ChatModelObservationContext;
import org.springframework.ai.tool.observation.ToolCallingObservationContext;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

@Component
public class AgentEventCollector implements ObservationHandler<Observation.Context> {

    /** 分组键 -> 事件序列；06 关引入 Tracer 后 key 换成真实 traceId，此处先用固定分组占位 */
    private final ConcurrentHashMap<String, List<AgentEvent>> buffer = new ConcurrentHashMap<>();

    @Override
    public boolean supportsContext(Observation.Context context) {
        return context instanceof ChatClientObservationContext
                || context instanceof ChatModelObservationContext
                || context instanceof ToolCallingObservationContext;
    }

    @Override
    public void onStop(Observation.Context context) {
        if (context instanceof ChatClientObservationContext) {
            accept(new AgentEvent("CHAT_CLIENT", "chat-client", "请求参数已送入", Instant.now()));
        } else if (context instanceof ChatModelObservationContext cm) {
            String prompt = cm.getRequest().getContents();
            accept(new AgentEvent("LLM", "chat-model", "prompt摘要: " + prompt.substring(0, Math.min(80, prompt.length())), Instant.now()));
        } else if (context instanceof ToolCallingObservationContext tc) {
            accept(new AgentEvent("TOOL", tc.getToolDefinition().name(),
                    "参数=" + tc.getToolCallArguments() + " 结果=" + brief(tc.getToolCallResult()), Instant.now()));
        }
    }

    @Override
    public void onError(Observation.Context context) {
        accept(new AgentEvent("ERROR", "error", String.valueOf(context.getError()), Instant.now()));
    }

    /**
     * 事件唯一入口：分组入 buffer。
     * 设为 public 是刻意的——05 关的 SSE 推送在 09 关被 RAG Handler 复用，都走这个口，
     * 保证"任何来源的事件都经过同一条管线"。
     */
    public void accept(AgentEvent event) {
        buffer.computeIfAbsent(currentGroup(), k -> new CopyOnWriteArrayList<>()).add(event);
    }

    private String brief(String result) {
        if (result == null) return "null";
        return result.length() > 100 ? result.substring(0, 100) + "..." : result;
    }

    /** demo：固定分组；生产用 06 关 traceId 或业务会话号 */
    private String currentGroup() { return "default"; }

    public List<AgentEvent> drain(String group) { return buffer.getOrDefault(group, List.of()); }

    public List<AgentEvent> drain() { return drain("default"); }
}
```

要点：

- **`instanceof` 模式匹配分派**——一个 Handler 认领三类 Context，比写三个类更聚拢"事件流"这个概念；类多了再拆是 04 关之后的重构选项。
- **`accept()` 是事件唯一入口**——本关只做"入 buffer"，05 关在同一个方法里加 SSE 广播、09 关的 RAG Handler 也调它：管线单一出口，前端时间线不用区分事件来自哪个 Handler。
- **只存摘要不存全文**——prompt/结果截断。这是工业系统的边界纪律：观测系统自身不能成为内存泄漏源（LLM 长文本、大 JSON 结果很常见）。
- **ConcurrentHashMap + CopyOnWriteArrayList**——Handler 回调可能来自不同线程（WebFlux 事件循环），写侧并发安全是底线。

## 3.3 暴露查询接口（为 05 关前端做准备）

`ChatController` 本关后的**完整文件**（v2：注入 `AgentEventCollector` + `/events`；ChatClient 仍由 `ChatConfig` 提供，demo01 风格纯注入）：

```java
// src/main/java/demo/demo01/controller/ChatController.java（本关完整版）
package demo.demo01.controller;

import demo.demo01.config.AgentEvent;
import demo.demo01.config.AgentEventCollector;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/demo01")
public class ChatController {

    @Autowired
    private ChatClient client;                 // ChatConfig 提供（TimeTool 已带观测）

    @Autowired
    private AgentEventCollector eventCollector;

    @GetMapping("/chat")
    public String chat(String prompt) {
        return client.prompt()
                .user(prompt)
                .call()
                .content();
    }

    @GetMapping("/events")
    public List<AgentEvent> events() {
        return eventCollector.drain();
    }
}
```

## 3.4 为什么这个架构是"工业可落地"的

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    subgraph 生产者["框架埋点（不改）"]
        A1["ChatClient观测"] --> R["ObservationRegistry"]
        A2["ChatModel观测"] --> R
        A3["Tool观测"] --> R
    end
    R --> H1["ObservationTextPublisher<br/>调试用"]
    R --> H2["AgentEventCollector<br/>本关：内存版"]
    H2 --> Q["/demo01/events<br/>（05关换SSE推送）"]
    R -.-> H3["07关：MeterRegistry<br/>token/耗时指标"]
    R -.-> H4["06关：TracingHandler<br/>zipkin链路"]
```

这个"一源多消费者"结构就是管控分离思想在观测层的投影：**埋点（Data Plane）与消费（不同受众的观测视图）解耦**。生产演进路径也很清晰：把 `buffer` 换成 Redis/MQ、把 `drain` 换成 SSE——类边界都不用动。内存版之所以"简约但架构正确"，正因为它守住了接口契约（`AgentEvent`）和职责边界。

**何时该自定义 Handler、何时不用**：

| 场景 | 选择 |
|---|---|
| 只是本地调试看过程 | `ObservationTextPublisher` 够了，别写代码 |
| 要把过程给前端/审计/落库 | 自定义 Handler + 稳定 DTO（本关姿势） |
| 只要指标（QPS/耗时/token） | 不写 Handler，用 Micrometer（07 关，`ChatModelMeterObservationHandler` 已内置） |
| 要改标签/名称 | 不是 Handler 的事，用 Convention（04 关） |

## 3.5 进阶：仿 ToolCallingObservationContext 造自己的领域 Context

### 3.5.1 为什么要自定义 Context

01 关你给 `getCurrentShift` 手动埋观测时，用的是裸 `Observation.Context`——**业务数据（班次、小时数）只能靠外部变量记住，观测里"看不见"它们**。回看 Spring AI 的做法：`ToolCallingObservationContext extends Observation.Context`，把 `toolDefinition/toolCallArguments/toolCallResult` 全做成 Context 的字段，Handler/Convention 用 `instanceof` 精确认领、用类型安全的 getter 取值（javap 实证：该类提供 `getToolCallArguments()`/`setToolCallResult()` 等访问器 + `Builder` 六件套）。

这就是**自定义 Context 埋点**的标准范式，适合你项目里所有"框架不认识、但值得观测的业务操作"：

| 你的观测需求 | 该不该自定义 Context |
|---|---|
| 框架已有观测点（LLM/工具/ChatClient），只是想消费 | **不用**——直接 `instanceof` 认领框架 Context（本关 3.2 的姿势） |
| 手动埋自己的业务操作，且结果要被 Handler/Convention 消费 | **用**——业务字段进 Context，类型安全且 `supportsContext` 精确路由 |
| 只是本地看看耗时，没有任何下游消费 | 不用——裸 `Observation.Context` 足够（01 关姿势） |

`Observation.Context` 本身就是个"Map + 领域字段"容器（javap 实证：`put(Object,T)`/`get(Object)` 泛型键值对 + `getName()`/`getError()` 等），继承它 = 免费获得 Map 能力和生命周期回调资格，你只需加自己的领域字段。

### 3.5.2 三件套：Context + Convention + Handler

自定义 Context 埋点的完整拼装（全部 API 已对本地 micrometer-observation jar javap 实证）：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TD
    B["业务代码（TimeTool）<br/>Observation.start(name, ShiftResolveObservationContext::new, registry)"] -->|"start 时创建"| C["ShiftResolveObservationContext<br/>extends Observation.Context<br/>业务字段：shift/hour/resolvedBy"]
    C -->|"supportsContext instanceof"| H["自定义 Handler<br/>onStop 里 getShift() 取值"]
    C -->|"supportsContext instanceof"| V["自定义 Convention（可选）<br/>getLowCardinalityKeyValues(ctx)<br/>把 shift 变成标签"]
    H --> E["AgentEvent 流/审计"]
    V --> M["指标或 trace 标签"]
```

动手：把 01 关裸 Context 的 `shift.resolve` 升级为类型化观测。三个新文件 + TimeTool 升 v3（本关后**完整快照**）：

**① 领域 Context——业务字段的类型安全载体**（完整文件）：

```java
// src/main/java/demo/demo01/config/ShiftResolveObservationContext.java
package demo.demo01.config;

import io.micrometer.observation.Observation.Context;

/**
 * 班次判定的领域观测上下文——仿 ToolCallingObservationContext 的"Context 即领域数据袋"范式。
 * 业务字段全部 private + getter，resolve 结果在计算完成后 set 进来（onStop 时 Handler 才取得到）。
 */
public class ShiftResolveObservationContext extends Context {

    private final int hour;          // 判定依据（start 前就已知 → 构造传入）
    private String shift;            // 判定结果（start 后才产出 → setter 回填）
    private String resolvedBy;       // 判定来源（排班表/本地规则），便于区分慢/快路径

    public ShiftResolveObservationContext(int hour) {
        this.hour = hour;
    }

    public int getHour() { return hour; }
    public String getShift() { return shift; }
    public String getResolvedBy() { return resolvedBy; }

    public void setResolved(String shift, String resolvedBy) {
        this.shift = shift;
        this.resolvedBy = resolvedBy;
    }
}
```

**② Convention——把领域字段翻译成低基数标签**（完整文件；也可不写，见 3.5.3）：

```java
// src/main/java/demo/demo01/config/ShiftResolveObservationConvention.java
package demo.demo01.config;

import io.micrometer.common.KeyValue;
import io.micrometer.common.KeyValues;
import io.micrometer.observation.ObservationConvention;
import org.springframework.stereotype.Component;

/**
 * shift.resolve 观测的命名约定：shift（3 个可枚举值，低基数）进标签，
 * hour 属于高基数倾向字段（24 个值勉强可枚举，但聚合价值低）放高基数通道——只进 trace 不进指标。
 * 注册方式：实现 GlobalObservationConvention 并声明为 Bean，Boot 自动装配进 ObservationRegistry。
 */
@Component
public class ShiftResolveObservationConvention implements ObservationConvention<ShiftResolveObservationContext> {

    @Override
    public KeyValues getLowCardinalityKeyValues(ShiftResolveObservationContext context) {
        return KeyValues.of(KeyValue.of("shift", String.valueOf(context.getShift())));
    }

    @Override
    public KeyValues getHighCardinalityKeyValues(ShiftResolveObservationContext context) {
        return KeyValues.of(KeyValue.of("shift.resolve.hour", String.valueOf(context.getHour())));
    }

    @Override
    public boolean supportsContext(io.micrometer.observation.Observation.Context context) {
        return context instanceof ShiftResolveObservationContext;   // ★ 类型路由：只认领自己的 Context
    }
}
```

> 装配说明：Boot 的 Observation 自动配置会把容器里所有 `ObservationHandler` 与 `GlobalObservationConvention` Bean 注册进 `ObservationRegistry`（javap 实证 `ObservationConfig.observationHandler(...)/observationConvention(GlobalObservationConvention)`）。注意 Convention 要被全局注册必须实现 **`GlobalObservationConvention`** 子接口（上面的类为教学清晰实现的是 `ObservationConvention`——按 04 关的 `@Bean` 定制风格挂到具体观测时无需 Global；若要全局生效把 implements 换成 `GlobalObservationConvention`，两者方法签名完全一致）。

> **`ObservationConvention<T>` 接口规格**（micrometer-observation 1.17.0 javap 实证——这张表回答"Convention 共五个方法、② 为什么只覆写三个、剩下两个不写会怎样"）：

| 方法 | 必须实现？ | 不实现时的默认行为（字节码实证） | 语义 |
|---|---|---|---|
| supportsContext | **是**（唯一抽象方法） | 无 | 类型路由：只对返回 true 的 Context 出标签（与 Handler 的认领同机制） |
| getLowCardinalityKeyValues | 否 | 返回 `KeyValues.empty()`（空标签集） | 低基数标签（可进指标维度） |
| getHighCardinalityKeyValues | 否 | 返回 `KeyValues.empty()` | 高基数标签（只进 trace） |
| getName | 否 | 返回 `null` | 事件名 |
| getContextualName | 否 | 返回 `null` | 语境名 |

泛型上界 `T extends Observation.Context`。两个亲缘接口一句话辨析：`GlobalObservationConvention<T>` 是**纯标记子接口**（javap 实证无任何新增方法）——"全局生效"的资格证；`ObservationPredicate` 是另一族（`BiPredicate<String, Observation.Context>`，SAM 为 `test(String name, Observation.Context context)`），管掐不管标，07 关登场。

**③ Handler 消费——AgentEventCollector 加一个认领分支**（v2 增量，加在类内即可）：

```java
// AgentEventCollector 内新增（v2 增量；imports 补 demo.demo01.config 同包无需，ChatModel 那段不变）
@Override
public boolean supportsContext(Observation.Context context) {
    return context instanceof ChatClientObservationContext
            || context instanceof ChatModelObservationContext
            || context instanceof ToolCallingObservationContext
            || context instanceof ShiftResolveObservationContext;   // ★ 新增认领
}

// onStop 的分派链里新增一个分支：
else if (context instanceof ShiftResolveObservationContext sr) {
    accept(new AgentEvent("BUSINESS", "shift.resolve",
            "班次=" + sr.getShift() + " 来源=" + sr.getResolvedBy()
                    + " hour=" + sr.getHour(), Instant.now()));
}
```

**④ 业务代码升级——start 时喂 Context，结果回填**（TimeTool v3 完整文件）：

```java
// src/main/java/demo/demo01/tool/TimeTool.java（本关完整版 v3）
package demo.demo01.tool;

import demo.demo01.config.ShiftResolveObservationContext;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import org.springframework.ai.tool.annotation.Tool;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

public class TimeTool {

    private final ObservationRegistry registry;   // ChatConfig 在 new 时通过构造器传入（01 关起）

    public TimeTool(ObservationRegistry registry) {
        this.registry = registry;
    }

    @Tool(description = "获取系统的当前时间")
    public String getCurrentTime() {
        return LocalDateTime.now().format(DateTimeFormatter.ISO_LOCAL_DATE_TIME);
    }

    @Tool(description = "获取当前班次（morning/afternoon/night），用于巡检排班和交接记录")
    public String getCurrentShift() {
        int hour = LocalDateTime.now().getHour();
        // ★ 类型化观测：Supplier 提供自己的 Context，框架在 start 时创建并回调 Handler/Convention
        Observation obs = Observation.start("shift.resolve",
                () -> new ShiftResolveObservationContext(hour), registry);
        try (Observation.Scope scope = obs.openScope()) {
            String shift = hour < 8 ? "morning" : hour < 16 ? "afternoon" : "night";
            ShiftResolveObservationContext ctx = (ShiftResolveObservationContext) obs.getContext();
            ctx.setResolved(shift, "local-rule");   // ★ 结果回填——onStop 前必须完成，Handler 才取得到
            return "{\"shift\":\"" + shift + "\",\"hour\":" + hour + "}";
        } catch (Exception e) {
            obs.error(e);
            throw e;
        } finally {
            obs.stop();
        }
    }
}
```

`ChatConfig` 不变（v2 已在 `new TimeTool(registry)` 时把 `ObservationRegistry` 传入）。`Observation.start(String, Supplier<T>, ObservationRegistry)` 与 `obs.getContext()` 均已 javap 实证存在。`getContext()` 的规格：`Observation.Context getContext()`——返回 start 时由 Supplier 创建的那个 Context 实例（本例即 `ShiftResolveObservationContext`，向下强转安全）；回填必须在 `stop()` 之前完成（3.5.3 的时机纪律），回填晚了 Handler 与 Convention 都看不见。

### 3.5.3 关键机制与易错点

- **`Supplier<T>` 在 start 时机执行**——`Observation.start("shift.resolve", () -> new ShiftResolveObservationContext(hour), registry)` 的 lambda 延迟到 start 才构造 Context，"start 前已知"的字段用闭包捕获传入；
- **结果必须 stop 前回填**——Handler 的 `onStop` 与 Convention 的标签方法都在 stop 边界触发，之后 set 的字段无人看见。这是该范式最常见的 bug："明明 set 了，事件里却是 null"——多半是把回填写在了 `obs.stop()` 之后（或 observe() 的 lambda 外）；
- **`supportsContext` 是唯一路由器**——Registry 广播给所有 Handler，靠 `instanceof` 各取所需；Context 类型就是你观测点的"身份证"；
- **Convention 是可选件**——不写 Convention，Console/Handler 消费照常；写了才有标签（供 07 关指标分组）。日常一步式写法也可用 `observe()`：`Observation.createNotStarted(name, supplier, registry).observe(() -> { ... 回填 ... })`，lambda 内回填天然满足"stop 前完成"；
- **别把敏感/大文本放 Context 字段**——Context 会流经所有 Handler（含未来的 tracing 导出），遵守 3.2 的截断纪律。

### 3.5.4 Postman 验证（本节专属）

| 用例 | 方法/URL | 现象 |
|---|---|---|
| 触发班次判定 | `GET /demo01/chat?prompt=现在是什么班次？` 后查 `GET /demo01/events` | 出现 `phase=BUSINESS, name=shift.resolve`，detail 含 `班次=... 来源=local-rule hour=...` |
| Convention 生效 | 观察 console 的 `shift.resolve` span 输出 | KeyValues 含 `shift='...'`（低基数）与 `shift.resolve.hour='...'`（高基数通道） |

## 3.6 Postman 测试

| 用例 | 方法/URL | 现象 |
|---|---|---|
| 触发一轮工具调用 | `GET http://localhost:8081/demo01/chat?prompt=现在几点？当前是什么班次？给交接记录写一句总结` | 返回自然语言结论 |
| 查看事件流 | `GET http://localhost:8081/demo01/events` | JSON 数组，按序出现 `CHAT_CLIENT` → `LLM` → `TOOL(getCurrentTime)` → `TOOL(getCurrentShift)` → `LLM`，与你 01 关看到的 span 树一一对应 |
| 错误事件 | 在 `getCurrentShift` 里临时抛异常，重复上一用例，再查 `/events` | 数组中出现 `phase=ERROR` 条目，detail 含异常信息 |
| 无工具对比 | `GET /demo01/chat?prompt=你好` 后查 `/events` | 只有 `CHAT_CLIENT`+`LLM`，无 `TOOL` |

**验证要点**：`/events` 的顺序与 console 各观测日志的输出顺序一致（若临时注册调试原型 `ObservationTextPublisher` 可做整段对照）——同一事件流、两种消费形态，这就是 02 关广播机制的实证。

## 3.7 本关沉淀

- 自定义 Handler 的三步：稳定 DTO → 类型化认领 → `onStop` 抽取（错误另挂 `onError`）；
- 截断、并发安全、不外泄框架对象——观测代码自己的工程纪律；
- 自定义 Context 埋点（仿 ToolCallingObservationContext）：领域字段进 Context、Supplier 闭包喂初值、结果 stop 前回填、`supportsContext` 类型路由；Convention 可选，负责把领域字段翻译成标签；
- "内存 buffer + REST 查询"是通往生产存储（Redis/MQ）的最小正确骨架。

**下一关**：事件里想带班次等业务标签？想对观测内容做统一加工？→ Convention 与 Filter。[教程 13-Observation可观测/04-自定义Convention与Filter：工业标签与脱敏]

## 3.8 企业级应用场景

> **本节做什么**：§3.1-3.7 给了事件收集的完整链路——`AgentEvent` 稳定契约、一个 Handler 认领三类 Context、`accept()` 单一出口、`/events` 查询接口、自定义领域 Context 三件套。这些是**机制**；本节把它们装进**事件收集的行业现场**：司法机构的公证级回放、海关的举证凭据、应急指挥的错误留痕、溯源调查的阶段留痕、安保指挥的双消费者分流、留学咨询的双会话隔离——六个场景同一件核心事：**把 Agent 干过什么，按序存成能回放、能举证、能分流的凭据**。三重分工说清楚：与 §3.9 的分工——那边回答"什么时候该自定义 Handler"的选型判断题，本节回答"决定要做之后，各行业怎么落"的行业现场题；与 00/01/02 关场景节的分工——00 关是"接入第一天的**看见**"，01 关是"看见之后的**读懂**"，02 关是"读懂之上的**治理**"，本关是"治理之下的**存证**"（事件怎么收集、怎么留痕、怎么分流）——四个场景节的速查表行业组合零重复。
>
> **零真实 LLM 声明**：六个场景的"模型行为"由剧本化桩模型扮演（剧本 = 控制器预先塞给桩的响应队列，桩按队列逐轮消费；桩外的 ChatClient、advisor 链、工具循环、观测总线全是框架真件），观测打点、事件抽取、截断、落账、分组回放全是确定性逻辑——每个 demo 照抄即可独立运行，输出可逐字复现（本批两次冷启动 + 同进程重跑比对逐字节一致）。

### 3.8.1 场景速查总表（按行业）

| 行业/业务线 | 现场：要收集、要存证的事 | 卡点：为什么"翻聊天记录/日志"不够 | 落点：本篇哪个机制接住 |
|---|---|---|---|
| 司法辅助·在线公证咨询 | 每次公证咨询出"公证级"回放凭据：每步调了什么工具、带什么参数、给什么结果，按序可查 | 聊天记录只有问答文本，内部过程不可回放；凭据第一条还常被直觉当成"请求开始" | AgentEvent 稳定契约抽取三类 Context + 落账序判读（§3.1/§3.2/§3.11 坑①，场景一） |
| 海关·报关单证预审 | "凭什么放行这票"要出示工具名/入参/结果的过程证据 | 只有最终回复没有中间凭据；结果全文入库存储预算爆炸 | TOOL 事件名/参/果三件套 + 截断纪律（§3.2，场景二） |
| 消防应急·接警研判 | 数据源故障也要进事件流，应急答复降级而不是 500 | 默认工具异常被转成文字喂回模型——观测里"看不见"那次失败；onError 不单独挂勾就漏 | onError 留痕 + 异常上抛配置（§3.2，场景三） |
| 食品溯源·召回调查 | 调查阶段（锁批次→评影响面）各自独立留痕，报告按阶段引用结论 | 业务阶段不是 @Tool，框架不会自动埋；裸 Context 里业务字段"看不见" | 自定义领域 Context 三件套（§3.5，场景四） |
| 大型活动·安保指挥 | 同一事件流两个消费者：指挥大屏要实时可丢历史、稽核组一条不许丢 | 一条管线一种语义，两端各执一词 | `accept()` 单一出口分流 + 两种收集形态（§3.2/§3.12，场景五） |
| 留学咨询·多会话并行 | 两个学生会话并行问，回放凭据各取各的 | Handler 是单例，实例字段当"当前会话号"并发必串台 | 分组 keyed 并发容器 + 快照读出（§3.2/§3.11 坑③，场景六） |
| 气象·灾害预警解读 | 每轮"查了哪个数据源"要可追溯 | 解读文本看不出内部取数路径 | TOOL 事件 detail 带参数摘要（§3.2） |
| 测绘·遥感图斑核查 | 核查结论要附"调过哪些工具"的证据链 | 证据散落日志，人工对不上号 | 分组查询接口按组取增量（§3.3，场景一同款） |
| 渔业·配额核查 | "判定慢在模型还是数据源"要分段举证 | 只有总耗时没有分段凭据 | 事件时序与落账序对账（§3.11 坑①，场景一同款） |
| 水务·供水调度问答 | prompt 原文要留痕，全文入库又超预算 | 全文留存存储爆炸，不留又违约 | 截断纪律：只存摘要（§3.2，场景二同款） |
| 文博·展品讲解 | 每天百万次讲解问答，哪些值得留 | 全留成本高，丢了又怕漏 | 分组 buffer + drain 快照差值（§3.2；生产化路标 §3.4） |
| 农业·植保处方问答 | 出了药害要复盘"当时建议依据什么" | 事后只有回复文本，依据无从查起 | AgentEvent record 即落库契约（§3.1） |
| 环保·排污口巡查 | 巡查阶段（定位→取样→判定）要进监管事件流 | 阶段结果不进观测，监管报表要手抄 | 领域 Context 范式：字段进 Context、stop 前回填（§3.5，场景四同款） |
| 政采·标书合规预审 | 预审被质疑"口径不一致"要出示过程凭据 | 过程凭据散落日志，取证靠人肉翻 | 三类 Context 同流归组按请求回放（§3.2/§3.3，场景一同款） |
| 全行业·收集形态评审 | 新服务上观测先问"事件存哪、慢了丢谁" | 形态没决策，压测才暴露 OOM/丢失 | 三形态选型表与决策图（§3.12，场景五同款） |

### 3.8.2 重点场景 × 基础 demo：照抄就能跑

六个落地形态共用同一个 demo 工程：场景一到场景六各一条 curl，全部走 HTTP、一个 Boot 应用一次冷启全跑完。全部场景**零真实 LLM 调用**：观测打点、事件抽取、截断、落账、分组回放是纯确定性逻辑，输出可逐字复现；"模型行为"由剧本化桩模型扮演，桩外的客户端栈（advisor 链、消息封装、工具循环）全是真的。确定性有三道保险：每个场景端点跑之前先 `clearGroup` 清自己的组（重复 curl 逐字相同）；回放凭据不含绝对时间戳（`Instant` 只做排序证据，输出只给顺序与内容——绝对值逐次漂移，顺序才可复现）；读取全走 `drain` 快照（`List.copyOf` 固化切片，不依赖请求顺序与冷启动次数）。

> **demo 工程约定（四处逐字自洽）**：包根 `test.test163`、启动类 `ApplicationTest163`、路由前缀 `/test163/**`、profile 名与配置文件名 `application-test163.yaml` 逐字一致；工程号本身可以换（本篇 = **test163**），自洽不能破。端口写 `0` 由系统随机分配——启动日志出现 `INFO Netty started on port 53565 (http)` 后，执行 `export PORT=53565`，下文 curl 统一用 `http://localhost:$PORT/...`（53565 是本批实跑值，你的端口几乎必然不同，以你的启动日志为准；同一台机器可同时跑多个 demo 工程互不抢端口）。

骨架目录树（六个场景共用这一个工程）：

```text
test163/
├── pom.xml                                            # 公共件给出全文:Boot 4.1 parent + Spring AI BOM + webflux + actuator + client-chat
└── src/main/
    ├── java/test/test163/
    │   ├── ApplicationTest163.java                    # 启动类:挂 profile test163(骨架节给出全文)
    │   ├── config/
    │   │   └── AgentStackConfig.java                  # 公共件:桩模型 Bean + 架在桩上的 ChatClient + 异常上抛策略
    │   ├── controller/
    │   │   ├── NotarizeReplayController.java          # 场景一:公证级回放凭据 + 落账序断言
    │   │   ├── CustomsEvidenceController.java         # 场景二:举证凭据三件套 + 截断断言
    │   │   ├── FireCommandController.java             # 场景三:ERROR 留痕 + 降级答复
    │   │   ├── RecallTraceController.java             # 场景四:业务阶段 BUSINESS 事件进流
    │   │   ├── FlowShapeController.java               # 场景五:同一事件流两种收集形态
    │   │   └── SessionParallelController.java         # 场景六:双会话分组回放 + 串台反证
    │   ├── event/
    │   │   ├── AgentEvent.java                        # 公共件:事件稳定契约(§3.1 原形)
    │   │   └── RecallInvestigationContext.java        # 公共件:召回调查领域 Context(§3.5 范式)
    │   ├── service/
    │   │   └── AgentEventCollector.java               # 公共件:事件收集器(主角——认领四类/截断/单一入口/分组)
    │   ├── stub/
    │   │   └── FakeChatModel.java                     # 公共件:剧本化桩模型(零真实 LLM,观测行为与真模型同构)
    │   └── tool/
    │       ├── DeedCheckTool.java                     # 公共件:产权核验(场景一/五认领)
    │       ├── DeclarationScreenTool.java             # 公共件:报关单证核验(带参+超长结果,场景二认领)
    │       ├── HazardQueryTool.java                   # 公共件:危化品查询(故意抛故障,场景三认领)
    │       ├── RecallBatchTool.java                   # 公共件:召回调查(内埋领域 Context,场景四认领)
    │       └── MaterialCheckTool.java                 # 公共件:材料清单核对(场景六认领)
    └── resources/
        └── application-test163.yaml                   # profile 配置(骨架节给出全文)
```

工程 pom.xml 全文（新建工程第一步；BOM 管理 Spring AI 2.0.0 全家桶版本）：

```xml
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 https://maven.apache.org/xsd/maven-4.0.0.xsd">
    <modelVersion>4.0.0</modelVersion>

    <groupId>test</groupId>
    <artifactId>test163</artifactId>
    <version>1.0-SNAPSHOT</version>

    <!-- Boot 4.1 parent:统一依赖版本与 Java 21 编译基线,六个场景共用这一个工程 -->
    <parent>
        <groupId>org.springframework.boot</groupId>
        <artifactId>spring-boot-starter-parent</artifactId>
        <version>4.1.0</version>
        <relativePath/>
    </parent>

    <properties>
        <java.version>21</java.version>
        <spring-ai.version>2.0.0</spring-ai.version>
    </properties>

    <!-- Spring AI BOM:2.0.0 全家桶版本管理,下面的依赖一律不写版本号 -->
    <dependencyManagement>
        <dependencies>
            <dependency>
                <groupId>org.springframework.ai</groupId>
                <artifactId>spring-ai-bom</artifactId>
                <version>${spring-ai.version}</version>
                <type>pom</type>
                <scope>import</scope>
            </dependency>
        </dependencies>
    </dependencyManagement>

    <dependencies>
        <!-- WebFlux 栈:六个场景的 HTTP 出口全在这一个容器里(响应式栈,非 MVC) -->
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-webflux</artifactId>
        </dependency>
        <!-- Actuator:观测的钥匙——自动装配 ObservationRegistry,事件流水 Handler 才有真总线可听 -->
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-actuator</artifactId>
        </dependency>
        <!-- Spring AI 客户端栈:ChatClient + advisor 链 + 桩模型所在 ChatModel SPI,BOM 管版本 -->
        <dependency>
            <groupId>org.springframework.ai</groupId>
            <artifactId>spring-ai-client-chat</artifactId>
        </dependency>
    </dependencies>

    <build>
        <plugins>
            <!-- 六个场景都是 HTTP 出口:打成可执行 jar 直接跑 Boot 应用 -->
            <plugin>
                <groupId>org.springframework.boot</groupId>
                <artifactId>spring-boot-maven-plugin</artifactId>
            </plugin>
        </plugins>
    </build>
</project>
```

profile 配置全文（无关自动配置全部关掉，上下文才起得来；exclude 的类不在 classpath 时 Boot 静默忽略，不报错）：

```yaml
server:
  port: 0        # 随机端口:启动日志出现 Netty started on port <端口> 后取实际值,禁止写死 8081(同机多 demo 不抢端口)
spring:
  autoconfigure:
    exclude:
      # 本 demo 不连数据库/Redis,也刻意不用真实模型供应商(模型由桩替身扮演)——
      # 把无关自动配置关掉,上下文才起得来;exclude 的类不在 classpath 时 Boot 静默忽略,不报错
      - org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceInitializationAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration
      - org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration
      - org.springframework.boot.data.redis.autoconfigure.DataRedisReactiveAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiChatAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiEmbeddingAutoConfiguration
```

启动类全文：

```java
// test/test163/ApplicationTest163.java —— 启动类:挂 profile test163,与 application-test163.yaml 逐字自洽
package test.test163;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication   // 组件扫描覆盖 test.test163 全部子包:config/controller/service/stub/tool/event 全被收进来
public class ApplicationTest163 {
    // main 只做两件事:挂 profile、启动——启动类里不写业务,可运行的最小入口就是最好的入口
    public static void main(String[] args) {
        // 用代码方式挂 profile 而非写进 yaml:profile 名与配置文件名互为镜像,谁也不会漏。
        // 这样 yaml 里的 server.port: 0 等键只在 test163 profile 生效,不污染同一工程里的其他 demo
        SpringApplication app = new SpringApplication(ApplicationTest163.class);
        app.setAdditionalProfiles("test163");
        app.run(args);
    }
}
```

**公共件（六组，六个场景共用的地基——装配必须一次编译通过，所以先于场景一次给全，各场景只认领其中一份）**

**件 1｜事件稳定契约：`test163/event/AgentEvent.java`**。§3.1 原形照搬：跨边界传自己的 DTO，框架 `Observation.Context` 一处不漏地挡在收集器里。time 字段保留（排序证据），但任何输出都不带它——绝对时间逐次漂移，回放凭据断言的是顺序与内容（与 01 关"纳秒只做差值不落绝对值"同一纪律）。

```java
// test/test163/event/AgentEvent.java —— 事件稳定契约:phase/name/detail/time 四字段(§3.1 原形)
// 观测流到前端的绝不是框架 Context——是这份自己的 DTO:跨边界传稳定契约,框架对象一处不漏地挡在收集器里。
// time 只用于排序证据,不进任何输出:绝对时间逐次漂移,回放凭据断言的是顺序与内容(与 161 篇纳秒同理)
package test.test163.event;

import java.time.Instant;

/** Agent 阶段事件:阶段类型 + 名字(观测名或工具名) + 摘要 + 时间戳 */
public record AgentEvent(
        String phase,      // CHAT_CLIENT / LLM / TOOL / BUSINESS / ERROR 五类
        String name,       // 观测名或工具名
        String detail,     // 摘要(prompt片段/参数/结果)——截断纪律在收集器统一执行
        Instant time) {
}
```

**件 2｜领域 Context：`test163/event/RecallInvestigationContext.java`**。§3.5 范式的行业落地（场景四要用），先于收集器给出——因为件 3 的认领清单里有它：`supportsContext` 靠 `instanceof` 类型路由，认领的类型必须先存在。业务字段（影响面、结论来源）全走 private + getter，结论在 `stop()` 前回填。

```java
// test/test163/event/RecallInvestigationContext.java —— 召回调查的领域观测上下文(§3.5 范式的行业落地)
// 仿 ToolCallingObservationContext 的"Context 即领域数据袋":业务字段全部 private + getter,
// 调查结论在计算完成后 set 进来(onStop 时收集器才取得到)——回填晚了 Handler 与 Convention 都看不见
package test.test163.event;

import io.micrometer.observation.Observation.Context;

public class RecallInvestigationContext extends Context {

    private final String batchNo;    // 判定依据(调查开始前就已知 → 构造传入)
    private String impact;           // 调查结论:影响面(start 后才产出 → setter 回填)
    private String resolvedBy;       // 结论来源(台账/人工),便于区分快/慢路径

    public RecallInvestigationContext(String batchNo) {
        this.batchNo = batchNo;
    }

    public String getBatchNo() { return batchNo; }
    public String getImpact() { return impact; }
    public String getResolvedBy() { return resolvedBy; }

    /** 结果回填的唯一入口:必须在 stop() 之前调用,否则收集器的 onStop 事件里是空值 */
    public void setResolved(String impact, String resolvedBy) {
        this.impact = impact;
        this.resolvedBy = resolvedBy;
    }
}
```

**件 3｜事件收集器（本篇主角）：`test163/service/AgentEventCollector.java`**。§3.2 的收集器 + §3.5 的认领分支合一：一个 Handler 认领四类 Context（框架三类 + 场景四的领域 Context），`onStop` 抽取、`onError` 留痕、`accept()` 单一入口、分组 keyed 并发容器 + `drain` 快照读出。与正文 demo01 版的三处差异都是"落地化"：分组键从固定 `"default"` 换成显式 `withGroup` 挂载（生产等价物 = 06 关真实 traceId；WebFlux 铁律禁 ThreadLocal，所以不用 ThreadLocal 捷径）；分组容器按会话号分桶（坑③判据表第二行的落地形态）；读出前 `clearGroup` 保证重复 curl 输出逐字相同。

```java
// test/test163/service/AgentEventCollector.java —— 事件收集器:一个 Handler 认领四类 Context,accept() 单一入口
// 与正文 §3.2 同构,三处 demo 化:①分组键用显式 withGroup 挂载(demo 单线程假设,生产换 06 关真实 traceId,
// WebFlux 铁律禁止 ThreadLocal,所以不用 InheritableThreadLocal 之类的捷径);②只存摘要不存全文(80/100 截断);
// ③buffer 按会话号分桶 + drain 快照读出——坑③判据"按请求分组的数据放 keyed 并发容器"的落地形态
package test.test163.service;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Supplier;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import org.springframework.ai.chat.client.observation.ChatClientObservationContext;
import org.springframework.ai.chat.observation.ChatModelObservationContext;
import org.springframework.ai.tool.observation.ToolCallingObservationContext;
import org.springframework.stereotype.Component;

import test.test163.event.AgentEvent;
import test.test163.event.RecallInvestigationContext;

@Component
public class AgentEventCollector implements ObservationHandler<Observation.Context> {

    /** 分组键 -> 事件序列;生产用 06 关 traceId 或业务会话号,demo 由 withGroup 显式指定 */
    private final ConcurrentHashMap<String, List<AgentEvent>> buffer = new ConcurrentHashMap<>();

    /** 当前分组键:demo 单线程假设下由 withGroup 挂载/恢复;多请求并发时它会互相踩——这正是坑③判据的 demo 边界 */
    private volatile String currentGroup = "default";

    @Override
    public boolean supportsContext(Observation.Context context) {
        // instanceof 类型路由:框架三类 + 自定义领域 Context(§3.5 的认领分支)——Registry 广播,各取所需
        return context instanceof ChatClientObservationContext
                || context instanceof ChatModelObservationContext
                || context instanceof ToolCallingObservationContext
                || context instanceof RecallInvestigationContext;
    }

    @Override
    public void onStop(Observation.Context context) {
        // 只挂 onStop 落账:嵌套观测内层先停、外层后停——所以 /events 第一条是 LLM、最后一条才是 CHAT_CLIENT(§3.11 坑①)
        if (context instanceof ChatClientObservationContext) {
            accept(new AgentEvent("CHAT_CLIENT", "chat-client", "请求参数已送入", Instant.now()));
        }
        else if (context instanceof ChatModelObservationContext cm) {
            String prompt = cm.getRequest().getContents();
            accept(new AgentEvent("LLM", "chat-model",
                    "prompt摘要: " + prompt.substring(0, Math.min(80, prompt.length())), Instant.now()));
        }
        else if (context instanceof ToolCallingObservationContext tc) {
            accept(new AgentEvent("TOOL", tc.getToolDefinition().name(),
                    "参数=" + tc.getToolCallArguments() + " 结果=" + brief(tc.getToolCallResult()), Instant.now()));
        }
        else if (context instanceof RecallInvestigationContext ri) {
            accept(new AgentEvent("BUSINESS", context.getName(),
                    "批次=" + ri.getBatchNo() + " 影响面=" + ri.getImpact() + " 来源=" + ri.getResolvedBy(),
                    Instant.now()));
        }
    }

    @Override
    public void onError(Observation.Context context) {
        // 错误也要留痕:ERROR 事件与业务事件同流归组(§3.2);错误路径上结果字段是空的——回填没发生
        accept(new AgentEvent("ERROR", context.getName(),
                String.valueOf(context.getError()), Instant.now()));
    }

    /** 分组挂载执行器:action 期间所有 accept 落进指定组,finally 恢复上一组——生产等价物是 traceId 贯通(06 关) */
    public <T> T withGroup(String group, Supplier<T> action) {
        String prev = currentGroup;
        currentGroup = group;
        try {
            return action.get();
        }
        finally {
            currentGroup = prev;
        }
    }

    /**
     * 事件唯一入口:分组入 buffer。单一出口保证"任何来源的事件都经过同一条管线",
     * 场景五的两种收集形态也从这里分流——前端/审计不区分事件来自哪个 Handler
     */
    public void accept(AgentEvent event) {
        buffer.computeIfAbsent(currentGroup, k -> new CopyOnWriteArrayList<>()).add(event);
    }

    /** 重置某组:每个场景端点跑之前先清组,重复 curl 输出逐字相同(与冷启动次数、请求顺序彻底无关) */
    public void clearGroup(String group) {
        buffer.remove(group);
    }

    /** 快照读出:List.copyOf 固化不可变切片,后续追加不影响已取出的回放凭据 */
    public List<AgentEvent> drain(String group) {
        return List.copyOf(buffer.getOrDefault(group, List.of()));
    }

    /** 截断纪律:结果只存前 100 字符——观测系统自身不能成为内存泄漏源(LLM 长文本/大 JSON 很常见) */
    private String brief(String result) {
        if (result == null) return "null";
        return result.length() > 100 ? result.substring(0, 100) + "..." : result;
    }
}
```

**件 4｜剧本化桩模型：`test163/stub/FakeChatModel.java`**。与 00/01/02 关同款：只覆写 ChatModel 唯一抽象方法 `call(Prompt)`（javap 实证）与 `getOptions()`，每轮 call 包一层 ChatModel 观测——观测层面与真模型完全同构，收集器收到的 LLM 事件是"真总线"上的事件。

```java
// test/test163/stub/FakeChatModel.java —— 剧本化桩模型:替身替我们固定"模型行为",桩外全是真的
// 只覆写 ChatModel 唯一抽象方法 call(Prompt)(javap 实证 spring-ai-model 2.0.0)与 getOptions()。
// 与 00/01/02 关的队列剧本同款:控制器按场景把整份 ChatResponse 队列塞进来,按入队顺序逐轮消费。
// 观测层面与真模型完全同构:每轮 call 都包一层 ChatModel 观测,事件收集器收到的才是"真总线"上的 LLM 事件
package test.test163.stub;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import io.micrometer.observation.ObservationRegistry;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.observation.ChatModelObservationContext;
import org.springframework.ai.chat.observation.ChatModelObservationDocumentation;
import org.springframework.ai.chat.observation.DefaultChatModelObservationConvention;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.DefaultToolCallingChatOptions;
import tools.jackson.databind.json.JsonMapper;

public class FakeChatModel implements ChatModel {

    /** 注入容器里那支真 ObservationRegistry:桩发出的模型观测才进真总线,事件收集器才收得到 LLM 事件 */
    private final ObservationRegistry registry;

    /** Jackson 3 映射器:工具入参 JSON 由 record 序列化产出(线格式),不手写 JSON 字符串 */
    private final JsonMapper mapper = JsonMapper.builder().build();

    /** 剧本队列:控制器 scenario 前置 script(...),call 每进一轮弹一个;弹完兜底文字答复(防御) */
    private final Deque<ChatResponse> script = new ArrayDeque<>();

    /** 工具调用 id 计数器:多轮工具的 call id 逐个递增,协议层身份不重号(确定性演示数据) */
    private final AtomicInteger callSeq = new AtomicInteger();

    /** registry 由装配方传入:桩自己不取 Bean,保持"可脱离容器单测"的纯度 */
    public FakeChatModel(ObservationRegistry registry) {
        this.registry = registry;
    }

    /** 设剧本:整份替换(先清再入队)——每个场景自带完整剧本,重复 curl 同一端点输出逐字相同 */
    public void script(List<ChatResponse> responses) {
        script.clear();
        script.addAll(responses);
    }

    /** 剧本件①:纯文字答复(直答轮/汇总轮共用) */
    public ChatResponse text(String content) {
        AssistantMessage message = new AssistantMessage(content);
        // 用量不在本篇场景的收集面里(那是 07 关指标的主题),metadata 留空、读取侧防御判空
        return new ChatResponse(List.of(new Generation(message)), ChatResponseMetadata.builder().build());
    }

    /** 剧本件②:发一个零参 tool_calls 决定(参数线格式 = 空对象,由 record 序列化产出) */
    public ChatResponse toolCall(String toolName) {
        return toolCall(toolName, new EmptyArgs());
    }

    /** 剧本件②':发一个带参 tool_calls 决定——参数由调用方给 record,经映射器序列化成线格式 */
    public ChatResponse toolCall(String toolName, Object argsRecord) {
        AssistantMessage.ToolCall call = new AssistantMessage.ToolCall(
                // 四参构造(id/type/name/arguments):arguments 必须是合法 JSON,工具执行器要反序列化它
                "call_" + String.format("%04d", callSeq.incrementAndGet()), "FUNCTION", toolName,
                mapper.writeValueAsString(argsRecord));
        AssistantMessage decision = AssistantMessage.builder()
                .content("")                       // 工具轮 content 是空串:协议层的正常表现(00 关实测)
                .toolCalls(List.of(call))
                .build();
        return new ChatResponse(List.of(new Generation(decision)), ChatResponseMetadata.builder().build());
    }

    /** 桩模型的唯一行为入口:每进一次 call 就是一轮 LLM 往返,观测包裹写在 call 里与 OpenAiChatModel 同构 */
    @Override
    public ChatResponse call(Prompt prompt) {
        ChatModelObservationContext obsContext = ChatModelObservationContext.builder()
                .prompt(prompt)
                .provider("fake")                     // 标签里的供应商位:桩就是桩,如实叫 fake
                .build();
        ChatModelObservationDocumentation.CHAT_MODEL_OPERATION
                // 首参传 null = 不挂调用级 Convention,走全局通道/默认口径(micrometer 选型规则)
                .observation(null, new DefaultChatModelObservationConvention(), () -> obsContext, this.registry)
                .observe(() -> {
                    ChatResponse response = nextScripted();
                    obsContext.setResponse(response);  // 响应侧信息 stop 前写入,与真模型行为一致
                    return response;
                });
        return obsContext.getResponse();
    }

    /** 返回可装工具的选项基座:ChatClient 组装请求时以它为底座 mutate,defaultTools 的工具回调
     *  才会被并进 ToolCallingChatOptions,工具循环顾问(ToolCallingAdvisor)才接管执行 */
    @Override
    public ChatOptions getOptions() {
        return DefaultToolCallingChatOptions.builder().build();
    }

    /** 弹剧本:队列为空时兜底一条文字答复——防御性出口,正常场景剧本永远先于请求就位 */
    private ChatResponse nextScripted() {
        ChatResponse next = script.poll();
        if (next != null) {
            return next;
        }
        return text("（剧本已耗尽，桩兜底答复）");
    }

    /** 零参工具的入参契约 record:序列化产物就是空对象线格式 */
    public record EmptyArgs() {
    }
}
```

**件 5｜Agent 装配：`test163/config/AgentStackConfig.java`**。桩是容器里唯一的 ChatModel Bean（yaml 已排除 OpenAI 自动配置，"零真实 LLM"是结构保证不是自觉）；ChatClient 用五参 builder 显式传入真 Registry 与观测版 ToolCallingManager——ChatClient/ChatModel/Tool 三层观测走同一条真总线。多出来的一行是**异常处理策略**：`alwaysThrow(true)` 让工具故障上抛而非转成文字结果喂回模型——场景三的 ERROR 事件全靠它（默认 `false` 的行为与后果在场景三判读里展开）。两件 API 均对本地 spring-ai-model 2.0.0 jar javap 实证（本篇正文未覆盖，先实证后使用）：`DefaultToolCallingManager.Builder.toolExecutionExceptionProcessor(ToolExecutionExceptionProcessor)` 给 manager 挂处理器、`DefaultToolExecutionExceptionProcessor.builder().alwaysThrow(boolean).build()` 造处理器——`true` = 异常原样上抛，`false`（默认） = 转成文字结果喂回模型。

```java
// test/test163/config/AgentStackConfig.java —— Agent 装配:桩模型 Bean + 架在桩上的 ChatClient + 四个行业工具
// 客户端栈(advisor 链、消息封装、工具循环)全是真的,只有"模型行为"由桩扮演:
// ChatClient 用五参 builder 显式传入容器 ObservationRegistry 与观测版 ToolCallingManager,
// 保证 ChatClient/ChatModel/Tool 三层观测走同一条真总线——事件收集器收到的才是同一份事件流。
// 工具异常处理器配置 alwaysThrow(true):致命数据源故障必须上抛留痕(场景三的 ERROR 事件靠它),
// 默认 false 会把异常文本转成工具结果喂回模型——观测里"看不见"那次失败,留痕缺口就是这么来的
package test.test163.config;

import io.micrometer.observation.ObservationRegistry;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.ToolCallingAdvisor;
import org.springframework.ai.model.tool.DefaultToolCallingManager;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.tool.execution.DefaultToolExecutionExceptionProcessor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import test.test163.stub.FakeChatModel;
import test.test163.tool.DeclarationScreenTool;
import test.test163.tool.DeedCheckTool;
import test.test163.tool.HazardQueryTool;
import test.test163.tool.MaterialCheckTool;
import test.test163.tool.RecallBatchTool;

@Configuration
public class AgentStackConfig {

    /** 桩是本应用唯一的 ChatModel Bean:yaml 已排除 OpenAI 自动配置,容器里不存在真实供应商——
     *  "零真实 LLM 调用"是结构保证,不靠自觉。手工 @Bean 注册,桩类保持在 stub 包纯净 */
    @Bean
    public FakeChatModel fakeChatModel(ObservationRegistry registry) {
        return new FakeChatModel(registry);
    }

    /** ChatClient 架在桩上:registry 挂进客户端观测与工具观测,工具循环顾问
     *  (ToolCallingAdvisor,链上自动注册的唯一 ToolAdvisor)拿观测版 manager 执行 @Tool 并发工具观测 */
    @Bean
    public ChatClient chatClient(FakeChatModel stub, ObservationRegistry registry,
            RecallBatchTool recallBatchTool) {
        ToolCallingManager manager = ToolCallingManager.builder()
                .observationRegistry(registry)     // 工具观测(spring.ai.tool)从这里发进真总线
                .toolExecutionExceptionProcessor(  // 工具异常处理策略:上抛而非转文字(场景三留痕的前提)
                        DefaultToolExecutionExceptionProcessor.builder().alwaysThrow(true).build())
                .build();
        return ChatClient.builder(stub, registry, null, null,
                        ToolCallingAdvisor.builder().toolCallingManager(manager))
                // 五件套一次挂齐:场景一 deedCheck / 场景二 declareScreen / 场景三 hazardQuery /
                // 场景四 investigateRecall / 场景六 materialCheck——RecallBatchTool 按正文 §1.5 的纪律显式传入 registry
                .defaultTools(ToolCallbacks.from(new DeedCheckTool(), new DeclarationScreenTool(),
                        new HazardQueryTool(), recallBatchTool, new MaterialCheckTool()))
                .build();
    }

    /** 召回调查工具做成 Bean:它要显式拿 registry 发业务阶段观测(§3.5 的手动埋点纪律) */
    @Bean
    public RecallBatchTool recallBatchTool(ObservationRegistry registry) {
        return new RecallBatchTool(registry);
    }
}
```

**件 6｜行业工具五件套**。五个 @Tool 一次给全（每个十余行、零业务逻辑），装配一次到位——六个场景各自认领：场景一 `deedCheck`、场景二 `declareScreen`（带参 + 故意超长结果）、场景三 `hazardQuery`（故意抛故障）、场景四 `investigateRecall`（内埋领域 Context）、场景五复用 `deedCheck`、场景六 `materialCheck`。

```java
// test/test163/tool/DeedCheckTool.java —— 场景一:产权核验,公证咨询 Agent 的"行动"环节
// 不挂 @Component:工具对象经 ToolCallbacks.from(...) 注册进 ChatClient 的 defaultTools。
// 零参工具 + 固定结果:工具决策复杂度留给桩剧本,留痕内容定死,回放凭据才谈得上逐字对照
package test.test163.tool;

import org.springframework.ai.tool.annotation.Tool;

public class DeedCheckTool {

    @Tool(description = "按房产坐落核验产权登记状态")
    public String deedCheck() {
        // 真实场景是查登记库(REST 到不动产系统):演示数据定死,确定性才可逐字复现
        return "产权核验完成：坐落与登记一致，无查封，无抵押";
    }
}
```

```java
// test/test163/tool/DeclarationScreenTool.java —— 场景二:报关单证要素核验,带参工具 + 超长结果
// 故意返回 150+ 字符:收集器的 100 字符截断纪律才有真东西可演示——举证凭据存的是摘要,不是全文
package test.test163.tool;

import org.springframework.ai.tool.annotation.Tool;

public class DeclarationScreenTool {

    /** 工具入参契约 record:申报编号 + 商品名——线格式 JSON 由桩的映射器序列化产出 */
    public record ScreenArgs(String declareNo, String goods) {
    }

    @Tool(description = "按申报编号核验报关单证要素齐全性")
    public String declareScreen(ScreenArgs args) {
        // 拼一段超过 100 字符的核验报告:截断后凭据里只能看到前 100 字符 + "...",
        // 审计想看全文?那是存储层的事——观测缓冲里永远是摘要(§3.2 截断纪律)
        return "单证核验完成：申报要素齐全；许可要件在册；归类编码与品名相符；查验记录无异常；"
                + "税费核算通过；收发货人备案有效；原产地证明与发票一致；随附单证版本为最新版式，无缺漏项；"
                + "监管证件与申报要素交叉比对一致，无矛盾项，风险等级低。";
    }
}
```

```java
// test/test163/tool/HazardQueryTool.java —— 场景三:危化品查询,故意抛"数据源故障"
// 方法体抛出的异常被 MethodToolCallback 包成 ToolExecutionException(sources 实证);
// 装配侧配了 alwaysThrow(true),它会上抛而不是转成文字结果喂回模型——onError 才有事件可记
package test.test163.tool;

import org.springframework.ai.tool.annotation.Tool;

public class HazardQueryTool {

    @Tool(description = "按化学品名称查询危化品分类与应急处置措施")
    public String hazardQuery() {
        // 模拟危化品数据库连接超时:留痕视角的"工具故障"——错误路径也要进事件流(场景三的业务现场)
        throw new IllegalStateException("危化品数据库连接超时");
    }
}
```

```java
// test/test163/tool/RecallBatchTool.java —— 场景四:召回调查,业务阶段手动埋点(§3.5 范式的行业落地)
// 构造器显式拿 registry:new 出来的工具也要观测——与正文 TimeTool v3 同一条纪律。
// 四步走:start(带领域 Context) → openScope → 结果回填(必须在 stop 前!) → finally stop
package test.test163.tool;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import org.springframework.ai.tool.annotation.Tool;

import test.test163.event.RecallInvestigationContext;

public class RecallBatchTool {

    private final ObservationRegistry registry;   // AgentStackConfig 在 new 时通过构造器传入

    public RecallBatchTool(ObservationRegistry registry) {
        this.registry = registry;
    }

    @Tool(description = "按产品批号锁定召回批次并给出影响面调查结论")
    public String investigateRecall() {
        String batchNo = "B2026-1121-07";
        // ★ 类型化观测:Supplier 提供自己的领域 Context,框架在 start 时创建并回调收集器
        Observation obs = Observation.start("recall.investigate",
                () -> new RecallInvestigationContext(batchNo), registry);
        try (Observation.Scope scope = obs.openScope()) {
            // 调查两步(演示数据定死):锁批次 → 评影响面——真实场景是查台账/抽检记录
            RecallInvestigationContext ctx = (RecallInvestigationContext) obs.getContext();
            ctx.setResolved("华东仓 3 个批次", "local-ledger");   // ★ 结果回填——onStop 前必须完成
            return "批次 " + batchNo + " 影响面已锁定：华东仓 3 个批次";
        }
        catch (Exception e) {
            obs.error(e);
            throw e;
        }
        finally {
            obs.stop();            // 恰好 stop 一次:try 正常/异常都收口
        }
    }
}
```

```java
// test/test163/tool/MaterialCheckTool.java —— 场景六:留学材料清单核对,B 会话认领的工具
// 与 A 会话(直答零工具)形状不同:A 的回放里若出现 TOOL 事件即是串台——形状差异是串台判定的事由
package test.test163.tool;

import org.springframework.ai.tool.annotation.Tool;

public class MaterialCheckTool {

    @Tool(description = "核对留学申请材料清单齐全性")
    public String materialCheck() {
        // 真实场景是查材料柜/申请系统:演示数据定死,回放凭据才可逐字复现
        return "材料清单核对齐全：成绩单在册，推荐信 2 封在册，学习计划在册";
    }
}
```

**场景一：司法辅助·在线公证——"公证级"回放凭据，第一条事件不是请求开始**

**业务现场**：在线公证咨询 Agent，合规要求每次咨询出一份"公证级"回放凭据——咨询里调了什么工具、带了什么参数、给了什么结果，按序可查，争议时逐条对质。**痛点**：聊天记录只有问答文本，内部过程不可回放；更要命的是凭据的"第一条"——直觉上它该是"请求开始"，但事件在 `onStop` 那一刻才落账，嵌套观测**内层先停、外层后停**，第一条事件其实是最内层的模型往返（§3.11 坑①）。**落点**：`AgentEvent` 稳定契约抽取三类 Context（§3.1/§3.2）+ 分组 drain 回放（§3.2）+ 落账序机器断言（§3.11 坑①）。**设计要点**：凭据行不含绝对时间；`firstPhase`/`lastPhase` 两个机器字段把落账序钉死，凭据使用者不再靠猜。

先看落账时序（这张图回答"四条事件为什么是这个顺序"）：

```mermaid
sequenceDiagram
    participant CC as ChatClient 观测(外层)
    participant M as 模型观测(两轮)
    participant T as 工具观测(deedCheck)
    participant C as 收集器(只挂 onStop)
    CC->>CC: start(业务上"请求开始"最先发生)
    M->>M: 第 1 轮 start→stop
    M->>C: stop 落账 e1 LLM
    T->>T: start→stop
    T->>C: stop 落账 e2 TOOL
    M->>M: 第 2 轮 start→stop
    M->>C: stop 落账 e3 LLM
    CC->>C: stop 落账 e4 CHAT_CLIENT(压轴)
    Note over C: 内层先停、外层后停——第一条是 LLM<br/>最后一条才是请求边界(§3.11 坑①)
```

这张图读完应得出：凭据的顺序是**落账序**不是**发生序**——收集器只在 stop 落账，嵌套观测的闭合方向决定谁先进凭据；要"请求开始"挂 `onStart`（它按发生序到达），或接受外层观测垫底。

场景一的端点全文：

```java
// test/test163/controller/NotarizeReplayController.java —— 场景一:公证咨询的回放凭据,事件序列 + 落账序判读
// 回放凭据=按序事件行(不含绝对时间:绝对值逐次漂移,凭据断言的是顺序与内容);
// firstPhase/lastPhase 两个机器字段把"落账序"钉死:第一条是 LLM 不是 CHAT_CLIENT(§3.11 坑①)
package test.test163.controller;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import test.test163.event.AgentEvent;
import test.test163.service.AgentEventCollector;
import test.test163.stub.FakeChatModel;

@RestController
@RequestMapping("/test163")
public class NotarizeReplayController {

    /** 回放凭据的会话号:demo 用业务单号占位,生产换 06 关真实 traceId */
    private static final String CASE_NO = "notarize-2026-1121-01";

    private final ChatClient client;
    private final FakeChatModel model;
    private final AgentEventCollector collector;

    public NotarizeReplayController(ChatClient client, FakeChatModel model, AgentEventCollector collector) {
        this.client = client;
        this.model = model;
        this.collector = collector;
    }

    @GetMapping("/notarize/replay")
    public Map<String, Object> replay() {
        collector.clearGroup(CASE_NO);              // 先清组:重复 curl 输出逐字相同

        // 一轮工具的完整剧本:第 1 轮模型发 tool_calls,工具执行,第 2 轮汇总
        model.script(List.of(
                model.toolCall("deedCheck"),
                model.text("产权核验一致，无查封无抵押，可以进入签署环节")));
        String answer = collector.withGroup(CASE_NO,
                () -> client.prompt().user("这套房的产权核验怎么走？").call().content());

        // 回放凭据:序号 + 阶段/名字 + 摘要——time 字段不进输出(绝对时间漂移,顺序才可复现)
        List<AgentEvent> events = collector.drain(CASE_NO);
        List<String> lines = new ArrayList<>();
        for (int i = 0; i < events.size(); i++) {
            AgentEvent e = events.get(i);
            lines.add("e" + (i + 1) + " " + e.phase() + "/" + e.name() + " " + e.detail());
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("caseNo", CASE_NO);
        body.put("answer", answer);
        body.put("replay", lines);
        body.put("total", events.size());
        body.put("firstPhase", events.isEmpty() ? "（空）" : events.get(0).phase());
        body.put("lastPhase", events.isEmpty() ? "（空）" : events.get(events.size() - 1).phase());
        return body;
    }
}
```

```bash
curl -s "http://localhost:$PORT/test163/notarize/replay"
```

预期输出（单行 JSON 原文，逐字对照）：

```text
{"caseNo":"notarize-2026-1121-01","answer":"产权核验一致，无查封无抵押，可以进入签署环节","replay":["e1 LLM/chat-model prompt摘要: 这套房的产权核验怎么走？","e2 TOOL/deedCheck 参数={} 结果=\"产权核验完成：坐落与登记一致，无查封，无抵押\"","e3 LLM/chat-model prompt摘要: 这套房的产权核验怎么走？","e4 CHAT_CLIENT/chat-client 请求参数已送入"],"total":4,"firstPhase":"LLM","lastPhase":"CHAT_CLIENT"}
```

判读要点：

1. **`firstPhase=LLM`、`lastPhase=CHAT_CLIENT`**——两条机器字段把坑①钉死：凭据第一条是最内层模型往返的落账，最后一条才是外层 ChatClient 观测（请求边界）。把 `/events` 第一条当"请求开始"画边界的前端，画的就是错的；
2. **e2 的 `结果=` 值外面那层引号**不是工具返回的一部分——`DefaultToolCallResultConverter` 把字符串返回值 JSON 序列化后再存进观测（00 关场景二实证的同款行为），抽取侧照原样存，凭据层不做"去引号"的美化；
3. **e1 与 e3 的 `prompt摘要` 相同**——`Prompt.getContents()` 只拼接各条 message 的 `getText()`（sources 实证），工具轮的决策消息与工具响应消息对文本的贡献为空，两轮摘要里都只有用户问句。轮次区分靠事件顺序，不靠 detail 差异；
4. **advisor 层观测不进凭据**——收集器的认领清单里没有 `AdvisorObservationContext`（§3.2 只认领三类框架 Context），凭据是业务视角的事件流，不是全量观测流水（要全量流水是 01 关账本的姿势）。

**场景二：海关·报关单证预审——"凭什么放行"的举证凭据**

**业务现场**：报关单证预审 Agent 放行一票单证，企业事后申诉"凭什么"，海关要出示过程证据：核验工具名、入参（申报编号/商品名）、核验结果。**痛点**：只有最终回复没有中间凭据，申诉复核退化成口头对质；核验报告全文入库，一天几十万票的存储预算立刻爆炸。**落点**：TOOL 事件的名/参/果三件套（§3.2 的 `getToolDefinition().name()`/`getToolCallArguments()`/`getToolCallResult()`）+ 截断纪律（§3.2 的 `brief` 100 字符）。**设计要点**：入参线格式由 record + Jackson 产出（桩的剧本件带参变体）；`evidenceTruncated` 机器字段把"存的是摘要"钉成断言，稽核侧明知道凭据是摘要、全文去存储层查。

场景二的端点全文：

```java
// test/test163/controller/CustomsEvidenceController.java —— 场景二:报关预审的举证凭据,名/参/果三件套 + 截断实证
// 举证凭据=TOOL 事件的三件套(工具名/入参/结果摘要);evidenceTruncated 字段把"截断纪律"钉成机器断言
package test.test163.controller;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import test.test163.event.AgentEvent;
import test.test163.service.AgentEventCollector;
import test.test163.stub.FakeChatModel;

@RestController
@RequestMapping("/test163")
public class CustomsEvidenceController {

    private static final String ENTRY_NO = "customs-entry-2026-0089";

    private final ChatClient client;
    private final FakeChatModel model;
    private final AgentEventCollector collector;

    public CustomsEvidenceController(ChatClient client, FakeChatModel model, AgentEventCollector collector) {
        this.client = client;
        this.model = model;
        this.collector = collector;
    }

    @GetMapping("/customs/evidence")
    public Map<String, Object> evidence() {
        collector.clearGroup(ENTRY_NO);

        // 带参剧本:参数由 record 经映射器序列化成线格式——"像单证号"的数据先进工具入参,凭据才有真东西
        model.script(List.of(
                model.toolCall("declareScreen", new DeclarationScreenArgs("ECL-2026-0089", "锂电池组（UN3480）")),
                model.text("单证核验通过，可以放行")));
        String answer = collector.withGroup(ENTRY_NO,
                () -> client.prompt().user("ECL-2026-0089 这票单证能放行吗？").call().content());

        // 从事件流里取 TOOL 凭据:名/参/果三件套正是申诉复核要出示的过程证据
        List<AgentEvent> events = collector.drain(ENTRY_NO);
        AgentEvent toolEvidence = events.stream()
                .filter(e -> "TOOL".equals(e.phase()))
                .findFirst()
                .orElse(null);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("entryNo", ENTRY_NO);
        body.put("answer", answer);
        body.put("evidence", toolEvidence == null ? "（无）" : toolEvidence.phase() + "/" + toolEvidence.name()
                + " " + toolEvidence.detail());
        body.put("evidenceTruncated", toolEvidence != null && toolEvidence.detail().endsWith("..."));
        return body;
    }

    /** 场景二的剧本参数 record:与工具侧 DeclarationScreenTool.ScreenArgs 同形,线格式一致 */
    record DeclarationScreenArgs(String declareNo, String goods) {
    }
}
```

```bash
curl -s "http://localhost:$PORT/test163/customs/evidence"
```

预期输出（单行 JSON 原文，逐字对照）：

```text
{"entryNo":"customs-entry-2026-0089","answer":"单证核验通过，可以放行","evidence":"TOOL/declareScreen 参数={\"declareNo\":\"ECL-2026-0089\",\"goods\":\"锂电池组（UN3480）\"} 结果=\"单证核验完成：申报要素齐全；许可要件在册；归类编码与品名相符；查验记录无异常；税费核算通过；收发货人备案有效；原产地证明与发票一致；随附单证版本为最新版式，无缺漏项；监管证件与申报要素交叉比对一致，...","evidenceTruncated":true}
```

判读要点：

1. **凭据三件套齐整**——工具名 `declareScreen`、入参原文 `{"declareNo":"ECL-2026-0089","goods":"锂电池组（UN3480）"}`、结果摘要各占其位：申诉复核要出示的"过程证据"就是这三个字段，不用再翻日志拼；
2. **`evidenceTruncated=true`**——核验报告 100+ 字符，凭据里只有前 100 字符 + `...`（§3.2 截断纪律的机器实证）：观测缓冲存摘要、存储层存全文，两层职责不混；
3. **入参不是手写的 JSON 字符串**——它是 record 经映射器序列化的线格式（桩剧本件 `toolCall(name, argsRecord)`），与真实模型吐出的 tool_calls 参数同构，凭据里看到的就是"模型给了工具什么"；
4. **带参工具是演示主角**——场景二选带参剧本件而不是零参工具：参数进得去凭据，举证才有"具体到票号"的颗粒度。

**场景三：消防应急·接警研判——错也要留痕，业务不陪葬**

**业务现场**：接警研判 Agent 问危化品处置措施，危化品数据库连接超时——研判链路故障了，但应急值班不能等：答复降级为"转人工研判"，同时错误路径必须进事件流（事后复盘要看清是哪一环坏的）。**痛点**：默认配置下工具异常**不会**进观测错误事件——Spring AI 的工具异常处理器会把它转成一段文字结果喂回模型（`DefaultToolExecutionExceptionProcessor` 默认 `alwaysThrow=false`，sources 实证），链路继续走，观测里"看不见"那次失败；`onError` 不单独挂勾的收集器更是永远收不到。**落点**：`onError` 单独挂勾（§3.2）+ 装配侧异常上抛策略（`alwaysThrow(true)`）+ 业务侧 catch 降级。**设计要点**：错误留痕与业务降级双成立——观测层记 ERROR、业务层 500 变降级答复；`errorAt` 字段给出每条 ERROR 事件的位置，错误传播路径从凭据里直接读出来。

场景三的端点全文：

```java
// test/test163/controller/FireCommandController.java —— 场景三:接警研判的错误留痕,ERROR 与业务事件同流归组
// 业务上 catch 住降级(应急不能 500),观测上 ERROR 已进事件流——"错也要留痕,业务不陪葬"双成立;
// errorPhases 字段给出 ERROR 事件各来自哪层,错误传播路径从凭据里就能读出来
package test.test163.controller;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import test.test163.event.AgentEvent;
import test.test163.service.AgentEventCollector;
import test.test163.stub.FakeChatModel;

@RestController
@RequestMapping("/test163")
public class FireCommandController {

    private static final String CASE_NO = "fire-2026-1121-03";

    private final ChatClient client;
    private final FakeChatModel model;
    private final AgentEventCollector collector;

    public FireCommandController(ChatClient client, FakeChatModel model, AgentEventCollector collector) {
        this.client = client;
        this.model = model;
        this.collector = collector;
    }

    @GetMapping("/fire/error-trace")
    public Map<String, Object> errorTrace() {
        collector.clearGroup(CASE_NO);

        // 剧本第 2 轮永远不会被消费:第 1 轮的工具(hazardQuery)抛"数据库连接超时"后调用中断
        model.script(List.of(
                model.toolCall("hazardQuery"),
                model.text("（不会走到）")));
        String answer;
        try {
            answer = collector.withGroup(CASE_NO,
                    () -> client.prompt().user("现场乙醇储罐起火，应急处置措施？").call().content());
        }
        catch (Exception ex) {
            // 应急研判不能 500:降级答复让值班员转人工——同时事件流里 ERROR 已留痕(这是本场景的承重墙)
            answer = "已降级：数据源故障，请值班员人工研判（错误已留痕）";
        }

        List<AgentEvent> events = collector.drain(CASE_NO);
        List<String> replay = new ArrayList<>();
        List<String> errorPhases = new ArrayList<>();
        for (int i = 0; i < events.size(); i++) {
            AgentEvent e = events.get(i);
            replay.add("e" + (i + 1) + " " + e.phase() + "/" + e.name() + " " + e.detail());
            if ("ERROR".equals(e.phase())) {
                errorPhases.add("e" + (i + 1));
            }
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("caseNo", CASE_NO);
        body.put("degraded", answer);
        body.put("replay", replay);
        body.put("errorCount", errorPhases.size());
        body.put("errorAt", errorPhases);
        return body;
    }
}
```

```bash
curl -s "http://localhost:$PORT/test163/fire/error-trace"
```

预期输出（单行 JSON 原文，逐字对照）：

```text
{"caseNo":"fire-2026-1121-03","degraded":"已降级：数据源故障，请值班员人工研判（错误已留痕）","replay":["e1 LLM/chat-model prompt摘要: 现场乙醇储罐起火，应急处置措施？","e2 ERROR/spring.ai.tool org.springframework.ai.tool.execution.ToolExecutionException: 危化品数据库连接超时","e3 TOOL/hazardQuery 参数={} 结果=null","e4 ERROR/spring.ai.chat.client org.springframework.ai.tool.execution.ToolExecutionException: 危化品数据库连接超时","e5 CHAT_CLIENT/chat-client 请求参数已送入"],"errorCount":2,"errorAt":["e2","e4"]}
```

判读要点：

1. **两条 ERROR、两个来源**——e2 的 `ERROR/spring.ai.tool` 是工具观测记的（`onError` 收到 `ToolExecutionException`），e4 的 `ERROR/spring.ai.chat.client` 是外层 ChatClient 观测记的（异常上抛穿过 advisor 链时又触发一次）：错误传播路径凭据里直接可读；
2. **e3 的 `结果=null` 是生命周期事实**——错误路径上 `setToolCallResult` 从没发生（回填没机会执行），`onStop` 照常触发（micrometer 的 `observe` 异常时先 `error()` 再 `stop()`，01 关生命周期三姿势的同款行为），结果字段就是 null：凭据不掩盖、也不美化；
3. **`degraded` 字段证明业务没陪葬**——控制器 catch 住上抛异常转降级答复，HTTP 200 返回：观测记账与业务降级是两层的事，混在一起（Handler 里做业务降级）就是坑②要拆的反模式；
4. **默认行为对齐面**——不配 `alwaysThrow(true)` 时，同一故障的凭据里**没有任何 ERROR**（异常文本变成工具结果喂回模型，链路走完，模型还可能编一段"处置建议"）：留痕缺口就是这么来的，应急场景必须显式选边。

**场景四：食品溯源·召回调查——业务阶段类型化留痕**

**业务现场**：召回调查 Agent 的结论要进监管报告，报告按阶段引用：锁了哪个批次（调查依据）、影响面多大（调查结论）、结论来源（台账还是人工）——三个字段各自独立留痕。**痛点**：调查阶段不是 @Tool，框架不会自动埋；用裸 `Observation.Context` 埋（01 关姿势），业务字段只能靠外部变量记，观测事件里"看不见"它们。**落点**：自定义领域 Context 三件套（§3.5）：字段进 Context 子类、Supplier 闭包喂初值、结果 stop 前回填、收集器加一条 `instanceof` 认领分支。**设计要点**：`RecallInvestigationContext` 仿 `ToolCallingObservationContext` 的"Context 即领域数据袋"；回填时机是承重墙——`setResolved` 在 `stop()` 前调用，晚一步事件里就是 null。

场景四的端点全文：

```java
// test/test163/controller/RecallTraceController.java —— 场景四:召回调查的阶段留痕,BUSINESS 事件进同一事件流
// 业务阶段(recall.investigate)不是 @Tool,框架不会自动埋——仿 ToolCallingObservationContext
// 造领域 Context(§3.5)后,收集器多认领一类,阶段结论就与 LLM/TOOL 事件同流归组、按序可查
package test.test163.controller;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import test.test163.event.AgentEvent;
import test.test163.service.AgentEventCollector;
import test.test163.stub.FakeChatModel;

@RestController
@RequestMapping("/test163")
public class RecallTraceController {

    private static final String CASE_NO = "recall-2026-1121-04";

    private final ChatClient client;
    private final FakeChatModel model;
    private final AgentEventCollector collector;

    public RecallTraceController(ChatClient client, FakeChatModel model, AgentEventCollector collector) {
        this.client = client;
        this.model = model;
        this.collector = collector;
    }

    @GetMapping("/recall/trace")
    public Map<String, Object> trace() {
        collector.clearGroup(CASE_NO);

        model.script(List.of(
                model.toolCall("investigateRecall"),
                model.text("已锁定影响面：华东仓 3 个批次，建议按预案启动召回")));
        String answer = collector.withGroup(CASE_NO,
                () -> client.prompt().user("批号 B2026-1121-07 的召回调查怎么出结论？").call().content());

        List<AgentEvent> events = collector.drain(CASE_NO);
        List<String> replay = new ArrayList<>();
        String bizDetail = "（无）";
        for (int i = 0; i < events.size(); i++) {
            AgentEvent e = events.get(i);
            replay.add("e" + (i + 1) + " " + e.phase() + "/" + e.name() + " " + e.detail());
            if ("BUSINESS".equals(e.phase())) {
                bizDetail = e.detail();      // 阶段结论:回填发生在 stop 前,事件里才取得到
            }
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("caseNo", CASE_NO);
        body.put("answer", answer);
        body.put("replay", replay);
        body.put("bizStageDetail", bizDetail);
        return body;
    }
}
```

```bash
curl -s "http://localhost:$PORT/test163/recall/trace"
```

预期输出（单行 JSON 原文，逐字对照）：

```text
{"caseNo":"recall-2026-1121-04","answer":"已锁定影响面：华东仓 3 个批次，建议按预案启动召回","replay":["e1 LLM/chat-model prompt摘要: 批号 B2026-1121-07 的召回调查怎么出结论？","e2 BUSINESS/recall.investigate 批次=B2026-1121-07 影响面=华东仓 3 个批次 来源=local-ledger","e3 TOOL/investigateRecall 参数={} 结果=\"批次 B2026-1121-07 影响面已锁定：华东仓 3 个批次\"","e4 LLM/chat-model prompt摘要: 批号 B2026-1121-07 的召回调查怎么出结论？","e5 CHAT_CLIENT/chat-client 请求参数已送入"],"bizStageDetail":"批次=B2026-1121-07 影响面=华东仓 3 个批次 来源=local-ledger"}
```

判读要点：

1. **e2 是 BUSINESS 事件，且排在 e3 TOOL 之前**——调查观测是工具观测的**内层**（工具体里手动埋的点），落账序又是"内层先停"：阶段留痕先落、工具留痕后落，坑①的机制在同一份凭据里二次实证；
2. **`bizStageDetail` 三字段齐整**——`批次=B2026-1121-07 影响面=华东仓 3 个批次 来源=local-ledger`：领域字段全部从 Context 取到，"裸 Context 看不见业务字段"的痛点被范式接住；
3. **回填时机反证**——把 `setResolved` 挪到 `obs.stop()` 之后重跑，`bizStageDetail` 立刻变 `影响面=null 来源=null`（`onStop` 在 stop 边界触发，之后 set 无人看见）：§3.5.3 时机纪律的机器版，敢改就现形；
4. **报告按阶段引用有了着落**——监管报告的每个结论字段对应事件 detail 里的一段，回放凭据即报告附件，不用人工从聊天记录里二次整理。

**场景五：大型活动安保·指挥分流——同一事件流两种收集形态**

**业务现场**：安保指挥 Agent 的事件流有两个消费者：指挥大屏要"刚刚发生了什么"（实时、可丢历史），稽核组要"每一笔都在"（审计、一条不许丢）。**痛点**：一条管线一种语义——全量 List 喂大屏，内存只涨不消（§3.12 表第一行的慢动作 OOM 账）；环形缓冲喂稽核，历史被挤掉就是审计事故。**落点**：`accept()` 单一出口分流（§3.2 的事件唯一入口）+ 两种收集形态（§3.12 形态表：环形缓冲"丢最旧永不 OOM" vs 全量 List"不丢但消费侧必须持续清"）。**设计要点**：一轮工具恰好产 4 条事件，大屏容量 3——多出的一条当场演示"丢最旧"；两个消费者从同一份事件流各取各形，Sink 三族（§3.12）是它们的同步外排生产形态。

场景五的端点全文：

```java
// test/test163/controller/FlowShapeController.java —— 场景五:同一事件流两种收集形态,环形缓冲 vs 全量留痕
// 形态选型(§3.12)在 demo 里的机器版:大屏只要"最近现场"用环形缓冲(丢最旧),稽核一条不许丢走全量 List;
// 两个消费者都从同一个 accept() 源分流——Sink 三族是生产形态,本 demo 用同语义的最小实现对照
package test.test163.controller;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import test.test163.event.AgentEvent;
import test.test163.service.AgentEventCollector;
import test.test163.stub.FakeChatModel;

@RestController
@RequestMapping("/test163")
public class FlowShapeController {

    private static final String CASE_NO = "eventflow-2026-1121-05";

    private final ChatClient client;
    private final FakeChatModel model;
    private final AgentEventCollector collector;

    public FlowShapeController(ChatClient client, FakeChatModel model, AgentEventCollector collector) {
        this.client = client;
        this.model = model;
        this.collector = collector;
    }

    @GetMapping("/flow/two-shapes")
    public Map<String, Object> twoShapes() {
        collector.clearGroup(CASE_NO);

        // 一轮工具 = 4 条 stop 落账事件(LLM/TOOL/LLM/CHAT_CLIENT)——比大屏容量 3 多一条,才演得出"丢最旧"
        model.script(List.of(
                model.toolCall("deedCheck"),
                model.text("产权核验一致，可以进入签署环节")));
        collector.withGroup(CASE_NO,
                () -> client.prompt().user("公证签署前还要核验产权吗？").call().content());

        List<AgentEvent> events = collector.drain(CASE_NO);

        // 形态一:大屏环形缓冲(容量 3)——写满后新条目挤掉最旧,"最近现场"永远在
        ArrayDeque<String> screen = new ArrayDeque<>(3);
        for (AgentEvent e : events) {
            if (screen.size() == 3) {
                screen.pollFirst();          // 环形语义:丢最旧,永不 OOM(§3.12 表第二行)
            }
            screen.addLast(e.phase() + "/" + e.name());
        }

        // 形态二:稽核全量 List——审计一条不许丢,代价是消费侧必须持续清(生产换 MQ/库,§3.12 表第一行的账)
        List<String> audit = new ArrayList<>();
        for (AgentEvent e : events) {
            audit.add(e.phase() + "/" + e.name());
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("produced", events.size());
        body.put("screenCapacity", 3);
        body.put("screenKept", new ArrayList<>(screen));
        body.put("screenDroppedOldest", events.get(0).phase() + "/" + events.get(0).name());
        body.put("auditKept", audit);
        return body;
    }
}
```

```bash
curl -s "http://localhost:$PORT/test163/flow/two-shapes"
```

预期输出（单行 JSON 原文，逐字对照）：

```text
{"produced":4,"screenCapacity":3,"screenKept":["TOOL/deedCheck","LLM/chat-model","CHAT_CLIENT/chat-client"],"screenDroppedOldest":"LLM/chat-model","auditKept":["LLM/chat-model","TOOL/deedCheck","LLM/chat-model","CHAT_CLIENT/chat-client"]}
```

判读要点：

1. **`produced=4`、`screenKept` 只有 3 条**——环形缓冲容量 3 容不下 4 条，`screenDroppedOldest=LLM/chat-model`：被挤掉的正是最旧的第 1 条，"最近现场永远在、历史让位"的语义一条不差（§3.12 表环形缓冲行）；
2. **`auditKept` 4 条全在**——同一份事件流，稽核形态一条不丢；代价写在该形态的账上：消费侧必须持续清（生产换 MQ/库外排），否则就是第一行的内存账；
3. **形态没有优劣只有适配**——大屏丢最旧是特性不是缺陷（它只关心"刚刚"），稽核全量是职责不是浪费：选错形态两头都是事故，§3.12 决策图的第一个分叉就问"消费者要不要实时看"；
4. **分流点在 accept() 之后**——事件生产侧（收集器）一个字没改：`accept()` 单一出口保证任何来源事件经过同一条管线，形态分叉是消费者侧的事——这就是 §3.2"管线单一出口"与 §3.4"一源多消费者"的合流。

**场景六：留学咨询·双会话并行——分组回放不串台**

**业务现场**：留学咨询 Agent 同时服务两个学生（A 问文书、B 问材料），各自的回放凭据各取各的——A 的凭据里绝不能混进 B 的工具事件，反之亦然。**痛点**：Handler 是容器单例（§3.11 坑③），有人把"当前会话号"写成 Handler 的实例字段，并发一上来两个请求的事件互相写进对方的组——无报错、偶发、极难复现。**落点**：分组 keyed 并发容器（§3.2 的 `ConcurrentHashMap<String, List<AgentEvent>>` 正是坑③判据表"按请求/会话分组的数据"的落地形态）+ `withGroup` 显式挂载（demo 占位，生产换 06 关真实 traceId）。**设计要点**：A 直答零工具、B 一轮工具——两条凭据形状刻意不同，串台才看得见；`crossContamination` 字段做串台反证（A 凭据里出现 TOOL 事件即 true）。

场景六的端点全文：

```java
// test/test163/controller/SessionParallelController.java —— 场景六:两个学生并行问,分组回放互不串台
// 坑③判据"按请求分组的数据放 keyed 并发容器"的正面落地:withGroup 挂载分组,drain 按组快照读出;
// crossContamination 字段是串台反证:A 组里若混进 B 的 TOOL 事件,该字段当场变 true
package test.test163.controller;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import test.test163.event.AgentEvent;
import test.test163.service.AgentEventCollector;
import test.test163.stub.FakeChatModel;

@RestController
@RequestMapping("/test163")
public class SessionParallelController {

    private static final String STU_A = "stu-A-2026-1121";
    private static final String STU_B = "stu-B-2026-1121";

    private final ChatClient client;
    private final FakeChatModel model;
    private final AgentEventCollector collector;

    public SessionParallelController(ChatClient client, FakeChatModel model, AgentEventCollector collector) {
        this.client = client;
        this.model = model;
        this.collector = collector;
    }

    @GetMapping("/session/parallel")
    public Map<String, Object> parallel() {
        collector.clearGroup(STU_A);
        collector.clearGroup(STU_B);

        // A 学生:闲聊直答(1 轮模型,零工具);B 学生:材料清单查询(一轮工具)——两条剧本形状不同,串台才看得见
        model.script(List.of(model.text("文书的重点是把学习计划写具体")));
        String answerA = collector.withGroup(STU_A,
                () -> client.prompt().user("文书要怎么写？").call().content());

        model.script(List.of(
                model.toolCall("materialCheck"),
                model.text("材料清单已按清单核对齐全")));
        String answerB = collector.withGroup(STU_B,
                () -> client.prompt().user("我的材料齐了吗？").call().content());

        List<AgentEvent> a = collector.drain(STU_A);
        List<AgentEvent> b = collector.drain(STU_B);
        boolean aHasTool = a.stream().anyMatch(e -> "TOOL".equals(e.phase()));
        boolean bHasTool = b.stream().anyMatch(e -> "TOOL".equals(e.phase()));

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("answerA", answerA);
        body.put("answerB", answerB);
        body.put("aPhases", phasesOf(a));
        body.put("bPhases", phasesOf(b));
        body.put("aHasTool", aHasTool);
        body.put("bHasTool", bHasTool);
        body.put("crossContamination", aHasTool && !bHasTool);   // 串台判定:A 本不该有工具事件
        return body;
    }

    /** 事件流投影成阶段序列:回放凭据看形状,不看时间戳 */
    private List<String> phasesOf(List<AgentEvent> events) {
        List<String> out = new ArrayList<>();
        for (AgentEvent e : events) {
            out.add(e.phase());
        }
        return out;
    }
}
```

```bash
curl -s "http://localhost:$PORT/test163/session/parallel"
```

预期输出（单行 JSON 原文，逐字对照）：

```text
{"answerA":"文书的重点是把学习计划写具体","answerB":"材料清单已按清单核对齐全","aPhases":["LLM","CHAT_CLIENT"],"bPhases":["LLM","TOOL","LLM","CHAT_CLIENT"],"aHasTool":false,"bHasTool":true,"crossContamination":false}
```

判读要点：

1. **两条凭据形状不同且各自完整**——`aPhases=[LLM, CHAT_CLIENT]`（直答两条）、`bPhases=[LLM, TOOL, LLM, CHAT_CLIENT]`（工具轮四条）：分组容器按键分桶，A/B 各自的事件序列一根不串；
2. **`crossContamination=false` 是串台反证**——A 凭据里若混进 TOOL 事件，该字段当场变 true：把"没串台"从口头承诺变成可断言字段（坑③的并发事故在串行 demo 里演不出来，但分组机制的正确形态可以先立住）；
3. **`withGroup` 是 demo 占位不是生产形态**——它靠显式挂载/恢复分组键，依赖"demo 单线程"假设；生产的分组键来自 06 关的真实 traceId（贯穿 HTTP/LLM/工具），多请求并发下天然各归各组；
4. **坑③判据对号入座**——与一次观测绑定的数据放 Context（场景四）、按会话分组的数据放 keyed 并发容器（本场景）、全局只读/纯计数才放实例字段：三种状态三种去处，Handler 单例的可变状态一个不留。

❓ **一问自查**：六个场景各自把"哪一类数据"收集进了凭据，用的是什么认领与抽取机制？（判据：场景一 → 框架三类 Context 的 `instanceof` 认领 + `onStop` 抽取，凭据顺序是落账序不是发生序（§3.11 坑①）；场景二 → TOOL 事件名/参/果三件套 + 截断纪律（§3.2）；场景三 → `onError` 单独挂勾 + 异常上抛策略，ERROR 与业务事件同流归组（§3.2）；场景四 → 自定义领域 Context 三件套，回填必须在 stop 前（§3.5）；场景五 → `accept()` 单一出口分流两种收集形态（§3.2/§3.12）；场景六 → 分组 keyed 并发容器 + 快照读出（§3.2/§3.11 坑③）。一句话收束：**收集器是"框架观测"与"行业凭据"之间的翻译官——翻译契约（AgentEvent）、翻译时机（stop 落账）、翻译边界（截断/分组）三件齐了，凭据才可信。**）

## 3.9 适用场景与不适用场景

**✅ 适用场景**：

- 把 Agent 过程给前端/审计/落库消费——自定义 Handler + 稳定 DTO（`AgentEvent` record）是标准姿势；
- 业务操作需要被 Handler/Convention 类型化消费——仿 `ToolCallingObservationContext` 造领域 Context（`shift.resolve` 范式：字段进 Context、Supplier 喂初值、结果 stop 前回填）；
- 多来源事件要统一管线——`accept()` 单一出口让 SSE/RAG Handler/审计复用同一条路，前端不区分事件来自哪个 Handler；
- 长文本/大结果要进观测流——截断纪律 + ConcurrentHashMap/CopyOnWriteArrayList，观测系统自身不能成为内存泄漏源；
- 错误也要留痕——`onError` 单独挂勾，ERROR 事件与业务事件同流归组。

**❌ 不适用场景**：

- 只是本地调试看过程——`ObservationTextPublisher` 原型够了，别写代码；
- 只要 QPS/耗时/token 指标——不写 Handler，内置 `ChatModelMeterObservationHandler` + MeterRegistry（07 关）；
- 想改标签/名称——不是 Handler 的职责，用 Convention（04 关）；
- 把框架 `Observation.Context` 直接塞给前端——含不可序列化字段且暴露面失控，必须抽自己的 DTO；
- 敏感/大文本放 Context 字段——Context 会流经所有 Handler（含未来 tracing 导出），违反 3.2 截断纪律。

## 3.10 本章总结

| 核心概念 | 一句话要点 |
|---|---|
| AgentEvent | 稳定事件契约：phase/name/detail/time，跨边界传自己的 DTO 而非框架对象 |
| supportsContext | 唯一路由器：instanceof 认领 ChatClient/ChatModel/Tool/业务 Context |
| accept() 单一出口 | 事件唯一入口：入 buffer + 发 SSE，多 Handler 复用同一管线 |
| 截断纪律 | prompt/结果只存摘要（80/100 字符），防止观测系统成为内存泄漏源 |
| 自定义 Context 范式 | 领域字段进 Context 子类 + Supplier 闭包喂初值 + 结果 stop 前回填 |
| 结果回填时机 | Handler onStop 与 Convention 标签都在 stop 边界触发，stop 后 set 无人看见 |
| 一源多消费者 | 埋点与消费解耦：buffer 换 Redis/MQ、drain 换 SSE，类边界不动 |

**合上书自测**（卡住再回对应小节，规格细节优先自查）：

1. 为什么不能把框架 `Observation.Context` 直接塞给前端？正解是先做什么？（§3.1）
2. 一个 Handler 认领三类 Context，代码上靠什么分派？在 Registry 的广播语义下 `supportsContext` 扮演什么角色？（§3.2）
3. 自定义 Context 范式四问：字段放哪、初值怎么进来、结果何时回填、Handler/Convention 靠什么路由？（§3.5）
4. `ObservationConvention` 的 `getLowCardinalityKeyValues` 不覆写时默认返回什么？`supportsContext` 不实现会怎样？（§3.5.2 规格表）
5. `accept()` 为什么必须是唯一入口？它为 05/09 关预留了什么？（§3.2）

**下一篇**：[教程 13-Observation可观测/04-自定义Convention与Filter：工业标签与脱敏]——给事件带上班次等业务标签，并统一做收尾加工。

## 3.11 新手第一坑 ×3：Handler 使用者视角的"代码看着对、事件不对"

> 从本节起是深水区增补（§3.11~3.12）——通关主线到 §3.10 即毕业。三坑的行为结论均经 /tmp 最小程序实测（JDK 21 + micrometer-observation 1.17.0 + micrometer-commons 1.17.0，与 [教程 13-Observation可观测/02-组件交互：Registry、Handler、Convention、Filter协作] §2.11 同一实验环境）；涉及 Spring AI 侧的引证以本地 spring-ai-client-chat 2.0.0 sources jar 逐行为据。

**坑① 收到的事件顺序 ≠ 业务发生顺序：事件在 stop 那一刻才落账。** 现象：前端时间线把 `/events` 里第一条事件当"请求开始"画边界——画错了。实测（一个 Handler 同时记录 onStart/onStop，外层观测包内层观测）：

```text
回调到达顺序（/tmp 实测原文）：
   onStart  outer.request     ← 业务上"请求开始"最先发生，onStart 按发生序到达
   onStart  inner.tool
   onStop   inner.tool        ← 只挂 onStop 的收集器，第一条收到的是它
   onStop   outer.request     ← 外层（请求边界）的事件最后到
```

**为什么**：收集器这类 Handler 的主要落账点是 `onStop`，而嵌套观测的 stop 是**内层先停、外层后停**（span 闭合方向）。两层顺序叠加决定 buffer 里谁在前：**同一观测的多 Handler 回调序**（onStart 注册正序、onStop 注册逆序——13/02 §2.11 坑③ 已实证，对单一收集器无感，因为那是"多个 Handler 之间"的序）；**多个观测之间的落账序**（本坑——这才是 `/events` 顺序的决定者）。Spring AI 侧同样如此：sources jar 实证 `DefaultChatClient` 的 call 路径用 `observation.observe(() -> advisorChain.nextCall(...))` 把**整条 Advisor 链（含模型调用与工具循环）包在 ChatClient 观测里**——外层包内层，所以 ChatClient 观测的事件按此机制落在整轮最后，而不是第一个。**与 §3.6 预期表的分工**：那张表回答"哪些事件会出现"，本坑回答"以什么顺序落账"——两问分开答，对照自己跑出的序列时别混。

**后果与正解**：要"请求边界"类事件，两条路——挂 `onStart`（实测：按发生序到达，第一条就是请求开始），或用外层观测的 `onStop` 并接受它在最后。类比：观测像快递签收——事件在"签收"（stop）那一刻才进系统，最外层的大总箱最后签收；想记录"发货"，得盯发货动作（onStart），不能盯签收。

**坑② 在 Handler 里做慢 IO——onStop 在请求线程上同步执行。** 现象：有人往 `onStop` 里写"查一次库补详情 / 调一次远端 / 等一个锁"，单机看不出来，压测一上 p95 飙高且堆栈里是 Handler。实测（onStop 里 `Thread.sleep(300)`）：

```text
E8 stop() took 310 ms on thread 'main' (returned as 'main')
```

`stop()` 的耗时 ≈ Handler 里最慢的那个回调，且**执行线程就是调用 stop() 的线程**——真实工程里那是 WebFlux EventLoop / 请求处理链（[教程 03-WebFlux与响应式编程/06-线程模型与调度器]）。这笔账在 [教程 13-Observation可观测/09-Advisor与RAG观测：检索质量可观测] §9.12 维度三已经算过（"任何 IO 都必须挪到异步侧"），本坑补的是机制依据：**onStop 不是事后钩子，是请求路径上的一段同步代码**。类比：onStop 像分诊台当场填表——你在柜台上一通慢电话，后面整队请求陪你等。纪律重申：Handler 体内只做取值 + 截断 + `accept()` 投递（内存操作），IO 全部挪给异步消费者。

**坑③ Handler 是单例：状态放实例字段 = 多请求串台。** 现象：有人在 Handler 里写 `private String currentTraceId;`（"记住当前请求"），并发一上来，两个请求的事件互相写进对方的组——且无报错、偶发、难复现。机制：`@Bean`/`@Component` 注册的 Handler 是容器**单例**（singleton：全容器只有一个实例，所有请求共用），且 3.2 已注回调可能来自不同 EventLoop 线程——实例字段就是全体请求共享的可变状态。判据一句话：

| 状态 | 放哪 |
|------|------|
| 与一次观测绑定的数据 | **观测 Context 本身**（§3.5 的领域 Context 范式——数据随观测走，Handler 只读） |
| 按请求/会话分组的数据 | 以分组号为 key 的并发容器（§3.2 的 `ConcurrentHashMap<String, List<AgentEvent>>` 正是这个形状；key 生产化 = 06 关真实 traceId） |
| 全局只读 / 纯计数 | 实例字段可以（`AtomicLong`；多实例部署各自为政的老话在 13/02 §2.6——计数正本走 07 关指标） |

类比：单例 Handler 像全场唯一的一支话筒——谁拿到谁说话；你却按"每桌一台录音机"设计，结果全桌人的话录进同一台。**节末自查**：`/events` 第一条事件一定代表业务上最先发生的阶段吗？（不一定——落账序由 stop 序决定，嵌套观测内层先停；要请求边界事件挂 onStart，本节坑①）

## 3.12 深水：事件收集的落地形态决策——三种形态的背压与丢失语义

§3.2 的"内存 buffer"是起步形态。真要落生产，先回答一个架构问题：**消费不来的时候，事件怎么办？**（背压，backpressure：下游消费不过来时，上游按约定"怎么办"的机制。）三种形态的账各不相同（Sink 侧 API 全部对本地 reactor-core 3.8.6 jar javap/sources 实证）：

| 形态 | 有界性 | 满/慢时的丢失语义 | 消费者离线时 | 适合 |
|------|-------|------------------|-------------|------|
| **内存 List**（§3.2 原形） | 无界 | **不丢——但内存只涨不消**，长文本事件下就是慢动作 OOM | 照存不误（回来全量拉到） | REST 拉模式演示、小流量审计（§3.3 的 `/events`） |
| **环形缓冲**（ring buffer：固定容量队列，写满后新条目覆盖最旧） | 有界 | **丢最旧**，永不 OOM——"最近现场"永远在，历史让位 | 只能看到最近 N 条 | 诊断现场缓冲："只关心刚刚发生了什么" |
| **Sink 异步外排** | 按策略 | **策略显式可选**（下表）——丢什么自己拍板 | 有回放能力的变体可补发 | SSE 实时（05 关正本）、落库/MQ 外排（生产） |

Sink 侧的"策略显式可选"展开（`Sinks.many()` 三族，javap 实证；丢失语义读自 3.8.6 sources javadoc）：

| API | 语义（实证） | 丢失语义 |
|-----|-------------|---------|
| `unicast().onBackpressureBuffer()` / `(Queue)` | 单订阅者；**无订阅者时先存后放**（订阅到达即回放） | 尊重下游需求；Queue 版可用有界队列换掉无界 |
| `multicast().onBackpressureBuffer()` / `(int)` / `(int, boolean)` | 多订阅者 + 预热缓冲（int 版容量有界） | 缓冲期内不丢，超出走溢出 |
| `multicast().directAllOrNothing()` | 直接推送 | **一个慢、全体丢**（任一订阅者无需求则该元素整体放弃） |
| `multicast().directBestEffort()` | 直接推送 | **慢的丢自己的**（只要还有一个订阅者能收就发，`FAIL_OVERFLOW` 仅在全体都收不动时返回） |
| `replay().limit(N)` | 新订阅者先回放最近 ≤N 条再接实时 | 上限滚动淘汰——05 关"断线重连不丢上下文"的承重墙 |

`tryEmitNext` 的返回值 `EmitResult` 常量表与 `FAIL_NON_SERIALIZED` 并发坑，05 关 §5.2 的规格卡已经给全，不重讲；本篇补一个 05 关没展开的判据：**emit 失败要不要重试，用 `emitNext(event, EmitFailureHandler.FAIL_FAST)`（失败立即返回不空转）还是 `busyLooping(Duration)`（短暂忙等重试）——按"事件丢了疼不疼"选，审计流用后者，实时预览用前者。**

选型决策图（三种形态不是进化关系，是按消费者需求选边）：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TD
    Q1{"消费者要不要实时看？"}
    Q1 -->|"不用，定期拉"| F1["内存 List + 轮询<br/>§3.3 的 /events 形态<br/>注意无界的 OOM 账"]
    Q1 -->|"要实时（SSE）"| Q2{"断线重连要回放吗？"}
    Q2 -->|"要"| F2["replay().limit(N)<br/>05 关 §5.2 正本"]
    Q2 -->|"不要"| Q3{"多个消费者<br/>要不要步调一致？"}
    Q3 -->|"要（少一条都算事故）"| F3["multicast + 有界缓冲<br/>溢出走告警"]
    Q3 -->|"不要（预览即可）"| F4["directBestEffort<br/>慢的丢自己的"]
    F1 --> X{"要跨实例/落库留存？"}
    F2 --> X
    F3 --> X
    F4 --> X
    X -->|"是"| Y["外排：Redis Pub/Sub / MQ<br/>05 关 §5.6、07 关出口"]
    X -->|"否"| Z["进程内形态封板"]
```

**分工互锚**（本篇给形态决策，这些正本在别处）：SSE 推送与多实例聚合的实现 = [教程 13-Observation可观测/05-前端展示：SSE推送观测时间线] §5.2/§5.6；事件分组 key 的生产化（真实 traceId 贯通 HTTP/LLM/工具）= [教程 13-Observation可观测/06-Trace链路：traceId贯穿HTTP、LLM、工具与日志] §6.4；"丢什么"的体系级答案（采样决策）= [教程 13-Observation可观测/01-读懂输出：span树与观测生命周期] §1.13。一句话收束：**收集形态回答"事件放哪、慢了丢谁"——回答不了"该不该记"，那是采样的事。**

**节末自查**：审计同学要求"一条事件都不许丢"，实时大屏同学说"卡了就丢，别拖慢请求"——同一个 accept() 出口怎么同时满足？（两个消费者两种形态：审计走有界缓冲+溢出告警或外排，大屏走 directBestEffort——Sink 的多订阅者正好各订各的语义，本节决策图）

**下一篇**：[教程 13-Observation可观测/04-自定义Convention与Filter：工业标签与脱敏]——给事件带上班次等业务标签，并统一做收尾加工。

## 变更史

- **2026-11-21 企业级应用场景补充**：新增 §3.8 企业级应用场景（15 行行业速查总表〔司法辅助在线公证/海关报关单证预审/消防应急接警研判/食品溯源召回调查/大型活动安保指挥/留学咨询多会话并行/气象灾害预警解读/测绘遥感图斑核查/渔业配额核查/水务供水调度问答/文博展品讲解/农业植保处方问答/环保排污口巡查/政采标书合规预审/全行业收集形态评审——行业+落点组合与 00/01/02 关场景节零重复，视角 = 事件收集的行业存证：合规审计留痕/风控事件流/质检回放/形态分流〕+ 6 场景 × test163 单 Boot 工程一次冷启 6 条 curl 全 HTTP：①司法公证级回放凭据——AgentEvent 抽取三类 Context + firstPhase/lastPhase 机器断言落账序（first=LLM/last=CHAT_CLIENT，坑①机器版）+ 1 张落账时序图（sequenceDiagram：内层先停外层后停、收集器只在 stop 落账）+ 判读沉淀三条（结果值外层引号 = DefaultToolCallResultConverter 把字符串返回值 JSON 序列化（00 关场景二同款）；两轮 prompt摘要相同 = Prompt.getContents() 只拼各条 getText() 而 ToolResponseMessage 的 textContent 为空串〔sources 实证〕；advisor 层不在认领清单不进凭据）；②海关举证凭据——TOOL 名/参/果三件套 + evidenceTruncated=true 机器断言截断纪律（100+ 字符结果只存前 100+"..."），入参线格式由 record+Jackson 剧本件产出；③消防应急 ERROR 留痕——**实证新知：2.0.0 默认工具异常不进错误观测**（sources 实证 DefaultToolCallingManager 在工具观测 observe() 内 catch ToolExecutionException 经 DefaultToolExecutionExceptionProcessor.process 转 String 结果喂回模型，默认 alwaysThrow=false——链路走完、凭据零 ERROR、留痕缺口就在这），装配侧配 alwaysThrow(true) 上抛后 errorAt=[e2 spring.ai.tool, e4 spring.ai.chat.client] 双 ERROR 同流归组 + 控制器 catch 降级业务不陪葬 + e3 TOOL stop 事件结果=null（observe 异常先 error() 后 stop()，回填未发生——01 关生命周期三姿势同款）；④食品溯源阶段留痕——RecallInvestigationContext extends Observation.Context（仿 ToolCallingObservationContext 数据袋范式：字段 private+getter、Supplier 闭包喂初值、stop 前回填），BUSINESS 事件 e2 排在 TOOL e3 之前（内层先停的落账序二次实证）+ bizStageDetail 三字段齐整（批次/影响面/来源）；⑤安保指挥双形态——produced=4、screenKept=3（环形缓冲丢最旧 screenDroppedOldest=LLM/chat-model）vs auditKept=4 全量，accept() 单一出口分流——§3.12 形态表前两行的机器版；⑥留学双会话分组——aPhases/bPhases 形状互异（直答两条 vs 工具轮四条）+ crossContamination=false 串台反证，坑③判据"按会话分组放 keyed 并发容器"落地 + withGroup 显式挂载（demo 单线程占位，生产 = 06 关真实 traceId，WebFlux 铁律禁 ThreadLocal）；全部零真实 LLM——FakeChatModel 剧本桩（只覆写 call(Prompt) 唯一 abstract〔javap 实证〕+ getOptions() 返回 DefaultToolCallingChatOptions）；输出实跑取证：最终态两次冷启动（53565/53593）+ 同进程重跑 + 同端点重复 curl 输出逐字节一致（此前 3 次冷启动 53469/53507/53539 亦全一致）；19 个代码块（pom/yaml/启动类/5 公共件+工具五件/6 场景控制器）与 /tmp/test163 盘上文件程序化逐字节 diff 全 MATCH，6 个输出块与 curl 实存原文逐字节一致；铁律 0 javap/sources 补证：ToolCallingObservationContext 的 getToolDefinition/getToolCallArguments/getToolCallResult、ModelObservationContext.getRequest()→Prompt、Prompt.getContents() 拼接语义、ToolDefinition.name()、DefaultToolCallingManager.Builder.toolExecutionExceptionProcessor(...)、DefaultToolExecutionExceptionProcessor.Builder.alwaysThrow(boolean)、ToolExecutionException（message=cause.getMessage()，getToolDefinition()）——均先实证后入文；原 §3.8-3.11 顺移 §3.9-3.12（篇内自引 2 处定点同步：深水区引言 range 锚 §3.10~3.11→§3.11~3.12、"通关主线到 §3.9 即毕业"→§3.10；全库对本篇 §3.1x 引用逐处读语境后同步 2 篇 10 处：05 篇 6 处 5 行〔L335"13/03 §3.11"环形缓冲形态、L371 §3.11 表第一行 + 同行 §3.10 坑②、L373 形态决策图、L389 三份对齐动作、L398 分工表——后三处系残留扫描补抓的"13/03"缩写形锚，master 预研仅列 12 篇一处〕，12 篇 4 处〔知识地图 03 行 range 锚 §3.10-3.11→§3.11-3.12 + 自检问 3 §3.10 坑② + 自检问 4"同上 §3.11" + 自检问 12 §3.10 坑①〕）；结构自检 0 新发现（仅剩 11 篇 L174 预存项留 11 篇棒）+ mermaid audit/parse 见本批检查记录；篇尾补建变更史（本篇原无）
