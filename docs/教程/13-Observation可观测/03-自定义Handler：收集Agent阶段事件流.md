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

## 3.8 适用场景与不适用场景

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

## 3.9 本章总结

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

## 3.10 新手第一坑 ×3：Handler 使用者视角的"代码看着对、事件不对"

> 从本节起是深水区增补（§3.10~3.11）——通关主线到 §3.9 即毕业。三坑的行为结论均经 /tmp 最小程序实测（JDK 21 + micrometer-observation 1.17.0 + micrometer-commons 1.17.0，与 [教程 13-Observation可观测/02-组件交互：Registry、Handler、Convention、Filter协作] §2.10 同一实验环境）；涉及 Spring AI 侧的引证以本地 spring-ai-client-chat 2.0.0 sources jar 逐行为据。

**坑① 收到的事件顺序 ≠ 业务发生顺序：事件在 stop 那一刻才落账。** 现象：前端时间线把 `/events` 里第一条事件当"请求开始"画边界——画错了。实测（一个 Handler 同时记录 onStart/onStop，外层观测包内层观测）：

```text
回调到达顺序（/tmp 实测原文）：
   onStart  outer.request     ← 业务上"请求开始"最先发生，onStart 按发生序到达
   onStart  inner.tool
   onStop   inner.tool        ← 只挂 onStop 的收集器，第一条收到的是它
   onStop   outer.request     ← 外层（请求边界）的事件最后到
```

**为什么**：收集器这类 Handler 的主要落账点是 `onStop`，而嵌套观测的 stop 是**内层先停、外层后停**（span 闭合方向）。两层顺序叠加决定 buffer 里谁在前：**同一观测的多 Handler 回调序**（onStart 注册正序、onStop 注册逆序——13/02 §2.10 坑③ 已实证，对单一收集器无感，因为那是"多个 Handler 之间"的序）；**多个观测之间的落账序**（本坑——这才是 `/events` 顺序的决定者）。Spring AI 侧同样如此：sources jar 实证 `DefaultChatClient` 的 call 路径用 `observation.observe(() -> advisorChain.nextCall(...))` 把**整条 Advisor 链（含模型调用与工具循环）包在 ChatClient 观测里**——外层包内层，所以 ChatClient 观测的事件按此机制落在整轮最后，而不是第一个。**与 §3.6 预期表的分工**：那张表回答"哪些事件会出现"，本坑回答"以什么顺序落账"——两问分开答，对照自己跑出的序列时别混。

**后果与正解**：要"请求边界"类事件，两条路——挂 `onStart`（实测：按发生序到达，第一条就是请求开始），或用外层观测的 `onStop` 并接受它在最后。类比：观测像快递签收——事件在"签收"（stop）那一刻才进系统，最外层的大总箱最后签收；想记录"发货"，得盯发货动作（onStart），不能盯签收。

**坑② 在 Handler 里做慢 IO——onStop 在请求线程上同步执行。** 现象：有人往 `onStop` 里写"查一次库补详情 / 调一次远端 / 等一个锁"，单机看不出来，压测一上 p95 飙高且堆栈里是 Handler。实测（onStop 里 `Thread.sleep(300)`）：

```text
E8 stop() took 310 ms on thread 'main' (returned as 'main')
```

`stop()` 的耗时 ≈ Handler 里最慢的那个回调，且**执行线程就是调用 stop() 的线程**——真实工程里那是 WebFlux EventLoop / 请求处理链（[教程 03-WebFlux与响应式编程/06-线程模型与调度器]）。这笔账在 [教程 13-Observation可观测/09-Advisor与RAG观测：检索质量可观测] §9.11 维度三已经算过（"任何 IO 都必须挪到异步侧"），本坑补的是机制依据：**onStop 不是事后钩子，是请求路径上的一段同步代码**。类比：onStop 像分诊台当场填表——你在柜台上一通慢电话，后面整队请求陪你等。纪律重申：Handler 体内只做取值 + 截断 + `accept()` 投递（内存操作），IO 全部挪给异步消费者。

**坑③ Handler 是单例：状态放实例字段 = 多请求串台。** 现象：有人在 Handler 里写 `private String currentTraceId;`（"记住当前请求"），并发一上来，两个请求的事件互相写进对方的组——且无报错、偶发、难复现。机制：`@Bean`/`@Component` 注册的 Handler 是容器**单例**（singleton：全容器只有一个实例，所有请求共用），且 3.2 已注回调可能来自不同 EventLoop 线程——实例字段就是全体请求共享的可变状态。判据一句话：

| 状态 | 放哪 |
|------|------|
| 与一次观测绑定的数据 | **观测 Context 本身**（§3.5 的领域 Context 范式——数据随观测走，Handler 只读） |
| 按请求/会话分组的数据 | 以分组号为 key 的并发容器（§3.2 的 `ConcurrentHashMap<String, List<AgentEvent>>` 正是这个形状；key 生产化 = 06 关真实 traceId） |
| 全局只读 / 纯计数 | 实例字段可以（`AtomicLong`；多实例部署各自为政的老话在 13/02 §2.6——计数正本走 07 关指标） |

类比：单例 Handler 像全场唯一的一支话筒——谁拿到谁说话；你却按"每桌一台录音机"设计，结果全桌人的话录进同一台。**节末自查**：`/events` 第一条事件一定代表业务上最先发生的阶段吗？（不一定——落账序由 stop 序决定，嵌套观测内层先停；要请求边界事件挂 onStart，本节坑①）

## 3.11 深水：事件收集的落地形态决策——三种形态的背压与丢失语义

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

**分工互锚**（本篇给形态决策，这些正本在别处）：SSE 推送与多实例聚合的实现 = [教程 13-Observation可观测/05-前端展示：SSE推送观测时间线] §5.2/§5.6；事件分组 key 的生产化（真实 traceId 贯通 HTTP/LLM/工具）= [教程 13-Observation可观测/06-Trace链路：traceId贯穿HTTP、LLM、工具与日志] §6.4；"丢什么"的体系级答案（采样决策）= [教程 13-Observation可观测/01-读懂输出：span树与观测生命周期] §1.12。一句话收束：**收集形态回答"事件放哪、慢了丢谁"——回答不了"该不该记"，那是采样的事。**

**节末自查**：审计同学要求"一条事件都不许丢"，实时大屏同学说"卡了就丢，别拖慢请求"——同一个 accept() 出口怎么同时满足？（两个消费者两种形态：审计走有界缓冲+溢出告警或外排，大屏走 directBestEffort——Sink 的多订阅者正好各订各的语义，本节决策图）

**下一篇**：[教程 13-Observation可观测/04-自定义Convention与Filter：工业标签与脱敏]——给事件带上班次等业务标签，并统一做收尾加工。
