# 最小闭环：日志里长出 traceId

> **定位**：本文是 `TraceId 全链路追踪` 系列（教程 14 夹，全 11 篇）的第一篇，也是整个系列的最小闭环——从零代码开始，让 demo01 的每条日志自动长出 `[traceId-spanId]`，一次 Agent 请求的所有日志可以用同一个 traceId 串起来。后续十关都在这个最小闭环上逐层加码。本篇还会拆开"零代码为什么能长出 traceId"的自动装配链，并给出三个"以为有、其实没有"的一分钟判别法——这是后面所有排障的地基。
>
> **读者画像**：已经跑通过 demo01 的 ChatClient + TimeTool（[教程 00-Agent基础与核心/00-Agent核心概念]），见过 span 树，但还没让 traceId 出现在自己的日志里。
>
> **前置阅读**：[教程 00-Agent基础与核心/00-Agent核心概念]、[教程 13-Observation可观测/01-读懂输出：span树与观测生命周期]（Observation 生命周期）。


## 0.1 先看清：traceId 到底解决什么问题

没有 traceId 时，一次 Agent 请求的日志长这样（TimeTool 工具日志、SimpleLogAdvisor 日志、框架日志混在一起）：

```text
14:02:11 INFO  d.d.tools.TimeTool    - 开始调用工具
14:02:11 INFO  d.d.c.SimpleLogAdvisor - before: 用户问当前时间
14:02:12 INFO  d.d.tools.TimeTool    - 开始调用工具
```

第二行 `SimpleLogAdvisor` 的 before 和第一行 TimeTool 的日志**谁属于哪次请求？**并发一上来就彻底分不清——这是工业运维的第一痛点：**报警时无法从一条日志定位整条链路**。

加上 traceId 后：

```text
14:02:11 INFO  [demo01] [ctor-http-nio-2] [64f8a1c2b9d04e7a3b2c1d0e9f8a7b6c-3b2c1d0e9f8a7b6c] d.d.tools.TimeTool     - 开始调用工具
14:02:11 INFO  [demo01] [ctor-http-nio-2] [64f8a1c2b9d04e7a3b2c1d0e9f8a7b6c-f3c2b9d04e7a1234] d.d.c.SimpleLogAdvisor - before: 用户问当前时间
```

> **格式先对齐（Boot 4.1 实测）**：Boot 4.1 的默认关联段是 `[traceId-spanId]`（中间是短横线），应用名单独占一个方括号；而 Boot 3 时代常见的是 `[应用名,traceId,spanId]`（应用名与两个 id 挤在同一个方括号、逗号分隔）。两种都表达同一件事，看到旧教程的逗号格式不要以为你配错了。本系列后续统一按 Boot 4.1 的 `[traceId-spanId]` 书写。

同一个 `64f8a1c2b9d04e7a3b2c1d0e9f8a7b6c` 就是**这次请求的全链路身份证**。`grep 64f8a1c2` 一下，HTTP 入口、ChatClient、LLM 调用、工具执行——全部召回。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    A["没有 traceId<br/>日志是散沙"] -->|"加两个依赖"| B["有 traceId<br/>日志按链路分组"]
    B --> C["grep traceId<br/>一次召回全链路日志"]
```

**与 Observation 系列的关系**（[教程 13-Observation可观测/06-Trace链路：traceId贯穿HTTP、LLM、工具与日志] 已铺过一次）：Micrometer Tracing 不是另一套 API，它就是一组特殊的 `ObservationHandler`。你已有的全部 Observation 知识（Registry/Handler/Convention/Filter）原样有效，本系列专注 traceId 这条线打穿：**生成 → 编程 → Baggage → 记录 → 跨服务 → 展示 → 微服务架构 → 工业闭环**。

## 0.2 依赖：Boot 4.1 的坐标和 Boot 3 不一样（重要差异）

> **需在 pom.xml 中添加依赖**（建议并入 `observation` profile 或新建 `tracing` profile，遵守 demo01 习惯；pom 由你自己改）：

```xml
<!-- ① Micrometer Tracing 的 Brave 桥（Boot 4.1 管理版本为 1.7.0） -->
<dependency>
    <groupId>io.micrometer</groupId>
    <artifactId>micrometer-tracing-bridge-brave</artifactId>
</dependency>
<!-- ② Boot 4 拆分出来的 tracing 自动装配模块（Boot 3 时代不存在，网上旧教程没有它！） -->
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-micrometer-tracing-brave</artifactId>
</dependency>
```

两个坐标缺一不可，这是 2026 年从旧文档迁移时**最高频的坑**：

| 坐标 | 作用 | 不加会怎样 |
|------|------|-----------|
| `micrometer-tracing-bridge-brave` | 提供 `Tracer`/`Span` 接口的 Brave 实现 | 没有 Tracer Bean |
| `spring-boot-micrometer-tracing-brave` | Boot 4 拆出的自动装配（`BraveAutoConfiguration` 等） | 依赖能编译、运行全无效果 |

版本核对（javap 实证，仓库 `/Volumes/data/software/maven/repository`）：Boot 4.1.0 的 BOM 管理 `micrometer-tracing 1.7.0`、`brave 6.3.1`、`zipkin-reporter 3.5.3`——文档一律不写版本号，交给 BOM。

## 0.3 零代码验证：启动即生效

加完依赖直接启动（`-Ddemo.demo=demo`，与教程 13-Observation可观测 系列同一套 ChatController/TimeTool）：

```bash
mvn clean spring-boot:run -Dspring-boot.run.profiles=demo -Ddemo.demo=demo
```

发一次请求：

```bash
curl -X POST "http://localhost:8080/chat" \
  -H "Content-Type: application/x-www-form-urlencoded" \
  -d "message=现在几点了"
```

控制台日志（关注 level 列后面方括号）：

```text
2026-10-24T14:02:11.123+08:00  INFO 39814 --- [demo01] [ctor-http-nio-2] [64f8a1c2b9d04e7a3b2c1d0e9f8a7b6c-3b2c1d0e9f8a7b6c] d.d.tools.TimeTool : 开始调用工具
```

关联段是 `[traceId-spanId]`（32 位 traceId + 短横线 + 16 位 spanId），应用名 `[demo01]` 与它并列。**你没有写任何 pattern 配置**——Boot 4.1 的默认 console pattern 自带 `${LOG_CORRELATION_PATTERN:-}`，它的默认值 `%correlationId` 再由 `CorrelationIdFormatter` 渲染成 `[traceId(32)-spanId(16)]`。完整装配链见 0.5。

### 什么情况下不会自动生效（边界情况，必看）

- **你自定义过 `logging.pattern.console` 且没保留关联占位**：Boot 4.1 的关联段挂在 `logging.pattern.correlation`（默认 `%correlationId`），console 默认 pattern 用 `${LOG_CORRELATION_PATTERN:-}` 把它插进来——整行 console pattern 被覆盖时，这个插入点也一起没了。解法：新 pattern 里保留 `${LOG_CORRELATION_PATTERN:-}`（或直接写 `%correlationId`），不要再用旧教程的 `%X{traceId:-}`（Boot 4.1 仍能读 MDC，但会绕过 `CorrelationIdFormatter` 的定宽对齐）。**注意：只改 `logging.pattern.level` 在 Boot 4.1 不会弄丢 traceId**——关联段与 level 段已经分家（这也是与 Boot 3 的重要差异）。
- **日志不走 SLF4J MDC 的通道**（如直接 System.out）：traceId 当然不进。
- **没有 span 的线程上打日志**：traceId 为空。哪些线程"有 span"——见 0.4；WebFlux 业务代码还要满足 0.5 末尾的 Reactor 传播前提。

## 0.4 为什么零代码就长出了 traceId：一条链路图

你的 demo01 里**已经存在 Observation**（[教程 13-Observation可观测/00-最小闭环：Agent各阶段输出打印到控制台] 埋的点）：ChatClient 调用、ChatModel 调用、Tool 调用、HTTP server 请求。tracing 依赖一加，自动装配把 `TracingObservationHandler` 挂进 `ObservationRegistry`，每个 Observation 的 `start/stop` 就被翻译成 span 的入栈/出栈，当前 span 的 traceId/spanId 同步写入 SLF4J MDC——你的日志就这样"免费"长出了链路号。

```mermaid
sequenceDiagram
    participant C as curl
    participant H as HTTP server Observation
    participant O as ObservationRegistry
    participant T as TracingObservationHandler<br/>(自动装配挂入)
    participant L as SLF4J MDC
    C->>H: POST /chat
    H->>O: observation.start()
    O->>T: onStart(context)
    T->>L: put(traceId, spanId)
    Note over L: 此后本线程打的日志<br/>自动带 [traceId-spanId]
    H->>O: observation.stop()
    T->>L: 清理/恢复父级
```

适用场景：任何想"从日志定位全链路"的服务——尤其是 LLM 网关、Agent 中台这类一次请求跨越 HTTP/LLM/工具三层的系统。

不适用场景：纯离线批处理无请求边界的任务（没有天然的"一次执行"切割点，需 02 关手动开 span）；已用 OTel Java Agent 全量埋点的系统（会双份 span，选其一）。

## 0.5 零代码长出 traceId：自动装配链拆开看

"什么都没配就有 traceId"不是一个魔法，而是四段现成装配首尾相接。按启动顺序拆开（类名、方法名与默认值均来自本地 4.1.0 / 1.7.0 jar 的 javap 与配置元数据，实测日志见本节末）：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TD
    E1["启动期：LogCorrelationEnvironmentPostProcessor<br/>（spring.factories 注册）"] --> E2["看到 tracing 在 classpath<br/>写入 logging.expect-correlation-id=true<br/>来源=management.tracing.export.enabled（默认 true）<br/>→ 允许默认关联段生效"]
    E2 -.->|"告诉日志系统：可以期待关联号"| L1
```

再看 Bean 装配线——Brave 后端怎么被桥接进 Observation：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TD
    B1["BraveAutoConfiguration<br/>@ConditionalOnClass({brave.Tracer, BraveTracer})"] --> B2["Tracing.newBuilder()<br/>.traceId128Bit(true)<br/>→ traceId 32 位 hex"]
    B2 --> B3["BraveTracer（桥接成 micrometer Tracer）"]
    B3 --> O2["DefaultTracingObservationHandler<br/>+ PropagatingSender/Receiver"]
    O1["MicrometerTracingAutoConfiguration"] --> O2
    O2 --> O3["Observation start/stop<br/>→ span start/end + MDC 写入"]
```

最后看日志渲染线——MDC 里的 span 怎么变成日志里的方括号：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    O3b["Observation 写 MDC<br/>（上一条的终点）"] -->|"当前 span 写入"| L1["LogbackLoggingSystem<br/>getDefaultLogCorrelationPattern() = %correlationId"]
    L1 --> L2["CorrelationIdFormatter.DEFAULT<br/>= traceId(32),spanId(16)<br/>渲染为 [traceId-spanId]"]
```

三张图合看就是"零代码长出 traceId"的完整装配链：启动期探 classpath 打开日志的关联段开关（第一张），Bean 期把 Brave 桥接成 micrometer Tracer 并挂上 Observation Handler（第二张），运行期每个 Observation 的起止写 MDC、Logback 按 %correlationId 渲染成方括号（第三张）——每一环都是自动装配，所以你一行代码没写。

四段各自的职责：

| 段 | 关键类/方法（实证） | 它做了什么 | 不做会怎样 |
|----|-------------------|-----------|-----------|
| ① 环境后处理 | `LogCorrelationEnvironmentPostProcessor`（`spring-boot-micrometer-tracing` 的 `spring.factories` 注册） | 检测到 `io.micrometer.tracing.Tracer` 在 classpath 后，写入 `logging.expect-correlation-id`（值来自 `management.tracing.export.enabled`，默认 `true`）；该标志决定**未显式配置 `logging.pattern.correlation` 时是否采用默认 `%correlationId` 关联段** | 默认关联段不启用，日志里没有 `[traceId-spanId]`——不报错，静默降级 |
| ② Brave 后端 | `BraveAutoConfiguration.braveTracing(...)` | 建 `brave.Tracing`；字节码里硬编码 `.traceId128Bit(true)`，所以 Boot 4.1 的 traceId 是 32 位 hex（128 位） | 没有 `Tracer` 实现，只剩 `Tracer.NOOP`（见 0.6 第 1 行） |
| ③ 观测桥接 | `BraveAutoConfiguration.braveTracerBridge(...)` → `BraveTracer`；`MicrometerTracingAutoConfiguration.tracingObservationHandlerGroup(...)` | 把 `DefaultTracingObservationHandler` 等三个 handler 挂进 `ObservationRegistry`；每个 Observation 的 start/stop 翻译成 span 的 start/end，当前 span 写进 MDC | Observation 照常跑（console 事件、指标都在），但没有 traceId/spanId |
| ④ 日志渲染 | `LogbackLoggingSystem.getDefaultLogCorrelationPattern()` 返回 `%correlationId`；`CorrelationIdFormatter.DEFAULT` 静态初始化 = `traceId(32),spanId(16)` | 从 MDC 取两个 id，按 32/16 定宽补空格并用 `-` 连接，渲染成 `[traceId-spanId]` | 关联段整段消失（自定义 console pattern 没留插槽）；若插槽在但没有 span，则显示为定宽空白 `[ ... - ... ]` |

**为什么"什么都没配"也能成立**：①②③都是"检测到类就装配"的条件装配，④是 Boot 4.1 Logback 默认 pattern 里预留的 `${LOG_CORRELATION_PATTERN:-}` 插槽——四段都不需要你写配置。真正需要你介入的只有两种情形：**依赖不齐**（第 0.6 节第 1 行）与**你覆盖了默认 pattern**（第 0.6 节第 3 行）。

> **Boot 3 → Boot 4.1 的关键差异（旧教程迁移必看）**：Boot 3 常见做法是把关联段直接追加到 `logging.pattern.level`（形如 `%5p [${spring.application.name:},%X{traceId:-},%X{spanId:-}]`）；Boot 4.1 已把关联段独立成 `logging.pattern.correlation`（默认 `%correlationId`），应用名也独立成一个方括号。因此：**自定义 `logging.pattern.level` 不会再弄丢 traceId**，而自定义 `logging.pattern.console` 必须保留 `${LOG_CORRELATION_PATTERN:-}` 插槽。两条行为均在 `/tmp` 的最小 Boot 4.1 应用上实测（同一应用分别只改 `logging.pattern.level` 与只改 `logging.pattern.console`）。

**WebFlux 的隐藏前提**：上述链只保证"框架观测点上存在 span"。在 WebFlux 里，如果你的 `main` 没有 `Hooks.enableAutomaticContextPropagation()`，server span 虽然在 EventLoop 上建了，但不会随 Reactor Context 传到业务方法——`tracer.currentSpan()` 返回 `null`、业务日志关联段为空（`/tmp` 实测：去掉 Hooks 后同一端点 `traceId=null`，加上后恢复；server 指标 `http.server.requests` 始终存在）。所以 0.6 的三条排查完之后仍无号，第四个检查点就是它。

## 0.6 三个"以为有、其实没有"：一分钟判别法

工业排障里最常见的不是"完全没配"，而是"以为配好了"。下面三条按出现频率排序，每条给出**症状 → 一分钟命令 → 修法**（命令假设 actuator 已暴露 `env`/`beans`：`management.endpoints.web.exposure.include=env,beans,metrics`）。

| # | 你以为 | 实际症状 | 一分钟判别 | 修法 |
|---|--------|---------|-----------|------|
| 1 | "两个依赖加了一个就够" | 代码能编译；启动时 `Tracer` 注入失败（只有 bridge、无装配），或注入成功但拿到的是 `Tracer.NOOP`（只有 boot 模块）——`currentSpan()` 返回的是**非 null 的 NOOP span**（`traceId()` 为空串）、所有日志关联段渲染为空白 | `mvn dependency:tree -Dincludes=io.micrometer:micrometer-tracing-bridge-brave,org.springframework.boot:spring-boot-micrometer-tracing-brave`；再 `curl -s localhost:8080/actuator/beans \| grep -E 'braveTracer\|noopTracer'` | 两坐标补齐：bridge 提供实现、boot 模块提供装配。**只有 bridge** → 没有自动装配，容器里没有 `Tracer` Bean；**只有 boot 模块** → `NoopTracerAutoConfiguration` 补一个 `Tracer.NOOP`（javap 实证：`@ConditionalOnMissingBean(Tracer.class)` 返回 `Tracer.NOOP`），注入成功但一切都是空操作——这比启动失败更隐蔽 |
| 2 | "日志里有 traceId，APM 里就该有这条链" | 日志关联段正常，Zipkin/Tempo 搜不到 span；`http.server.requests` 指标还在 | `curl -s localhost:8080/actuator/env/management.tracing.sampling.probability`；若为 `0.0`（或自定义了 `Sampler.NEVER_SAMPLE`），就是它 | 学习期设 `1.0`；生产按 07 关分级。**采样只影响 span 导出，不影响 traceId 生成与 MDC**——`/tmp` 实测 `probability=0.0` 时日志仍打印完整 `[traceId-spanId]`。反过来"APM 有链、日志没号"才去查日志侧（第 3 行） |
| 3 | "自定义日志格式与 traceId 无关" | 自定义 console pattern 后关联段**整段消失**；若 pattern 留了插槽但没有 span，则显示定宽空白（`[                    -                ]`） | `curl -s localhost:8080/actuator/env/logging.pattern.console`，看是否含 `${LOG_CORRELATION_PATTERN:-}` 或 `%correlationId` | 在新 console pattern 里保留插槽：`... ${LOG_CORRELATION_PATTERN:-} ...`。**别再照抄旧教程补 `%X{traceId:-}` 到 `logging.pattern.level`**——Boot 4.1 的关联段已独立，改 level 不是元凶，改 console 才是 |

> **`/actuator/env/{key}` 的读法**：它只列**显式设置过**的属性。某键返回 404 = 你没设过它（走默认值），**不是故障**——采样键没设就是默认 0.1，pattern 键没设就是默认带关联插槽。所以判别顺序是：先看"有没有显式覆盖"，再看"值是不是把功能关了"。`/actuator/env` 全量输出里搜同名键也可以，适合一次看多个。

一分钟判别的最小命令串（照抄）：

```bash
# 1) 依赖齐不齐（两条都要出现）
mvn -q dependency:tree -Dincludes=io.micrometer:micrometer-tracing-bridge-brave,org.springframework.boot:spring-boot-micrometer-tracing-brave

# 2) 容器里是真 Tracer 还是 Noop（NoopTracer 命中 = 只有 boot 模块、没 bridge）
curl -s "http://localhost:8080/actuator/beans" | python3 -c "import json,sys; d=json.load(sys.stdin)['contexts']; print([n for c in d.values() for n in c['beans'] if 'tracer' in n.lower()])"

# 3) 采样与日志 pattern（两个 env 端点；404 = 未显式设置，走默认值，不是故障）
curl -s "http://localhost:8080/actuator/env/management.tracing.sampling.probability"
curl -s "http://localhost:8080/actuator/env/logging.pattern.console"

# 4) 入站传播是否被接住：带一个已知 traceId 请求，看日志关联段是否原样出现
curl -s -H 'traceparent: 00-11111111111111111111111111111111-2222222222222222-01' http://localhost:8080/chat -d 'message=现在几点了'
```

第 4 条同时验证"入站是否延续而不是新建"：日志里应出现 `11111111111111111111111111111111`；若变成新号，查 `management.tracing.propagation.consume` 是否把 `W3C` 剔除了（07 关 7.5 展开）。`/tmp` 实测：`consume=B3` 时同一请求立刻变成全新 traceId——网关"自作主张剥头"的后果与此完全相同。

> **与 13 夹的分工**：本文回答"**怎么看见、怎么判断有没有**"；`ObservationRegistry`/Handler/Convention 的机制正本在 [教程 13-Observation可观测/02-组件交互：Registry、Handler、Convention、Filter协作] 与 [教程 13-Observation可观测/06-Trace链路：traceId贯穿HTTP、LLM、工具与日志]。本文只锚定、不重讲机制。

## 0.7 用 Tracer 读出 traceId（第一段 traceId 代码）

最小闭环的最后一步：在**代码里**拿到当前 traceId（后面每关都用得上）。给 TimeTool 加一个只读方法——**不改既有方法**，保持零侵入验证：

```java
// src/main/java/demo/demo01/tools/TimeTool.java（本关完整版）
package demo.demo01.tools;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.tool.annotation.Tool;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

@Slf4j
public class TimeTool {

    private final Tracer tracer;   // ★ Tracer 由 Boot 自动装配成 Bean，构造注入即可

    public TimeTool(Tracer tracer) {
        this.tracer = tracer;
    }

    @Tool(description = "获取系统的当前时间")
    public String getCurrentTime() {
        log.info("开始调用工具");
        // ★ Tracer.currentSpan()：当前线程/Reactor 链上的活跃 span；无 span 时返回 null
        Span span = tracer.currentSpan();
        if (span != null) {
            // ★ TraceContext 携带三件套：traceId() / spanId() / parentId()（javap 实证）
            log.info("当前 traceId={} spanId={}", span.context().traceId(), span.context().spanId());
        } else {
            log.info("当前无活跃 span");
        }
        return LocalDateTime.now().format(DateTimeFormatter.ISO_LOCAL_DATE_TIME);
    }
}
```

注册处同步改构造参数（ChatConfig 其余不动）：

```java
// src/main/java/demo/demo01/config/ChatConfig.java（本关完整版）
package demo.demo01.config;

import demo.demo01.tools.TimeTool;
import io.micrometer.tracing.Tracer;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class ChatConfig {

    @Bean
    public ChatClient chatClient(ChatClient.Builder builder, Tracer tracer) {
        return builder
                .defaultSystem(" 你必须严格遵守：在发起任何工具调用之前，先输出一段以【调用说明】开头的话，解释你需要什么信息、为什么调用该工具。输出【调用说明】之后才允许调用工具。")
                .defaultTools(new TimeTool(tracer))   // ★ 传入自动装配的 Tracer
                .defaultAdvisors(new SimpleLogAdvisor())
                .build();
    }
}
```

> 依赖注入语义说明：`@Bean` 方法返回的对象（这里是 `ChatClient` 内部持有的 `TimeTool`）其构造由你手动完成，所以 Tracer 走 `chatClient` Bean 方法的参数注入——这正是教程 13-Observation可观测 系列"工具不挂 @Component、new 后经 @Bean 注册"风格的延续。

**本关 API 规格**（javap 实证，micrometer-tracing 1.7.0）——这张表回答"上面代码里每个链路读取方法的真实签名、返回什么、什么时候是 `null`"：

| API | 签名 | 返回值 | 空值语义 |
|-----|------|--------|---------|
| 读当前 span | `Span Tracer.currentSpan()` | 当前线程/Reactor 链上的活跃 span | **无活跃 span 时返回 `null`**（不抛异常）——所以代码先判空再取 id |
| 拿 id 载体 | `TraceContext Span.context()` | 该 span 的链路上下文 | span 非 `null` 时恒非 `null` |
| 全链路号 | `String TraceContext.traceId()` | 32 位 hex | 恒非空 |
| 当前操作号 | `String TraceContext.spanId()` | 16 位 hex | 恒非空 |
| 父操作号 | `String TraceContext.parentId()` | 16 位 hex | **根 span 时为 `null`**——01 关判"根"就靠它 |

再跑一次 0.3 的 curl，你会看到工具日志里打印的 traceId 与方括号里的完全一致——**日志侧和代码侧拿到的是同一个链路号**，最小闭环完成。

## 0.8 常见误区

- **以为要自己生成 traceId 再塞进 MDC**：不要。Brave 已经在 Observation 生命周期里管理 MDC，手工 set 会与自动清理打架，出现"日志串号"。
- **以为 traceId 是 Spring AI 的功能**：它是 Micrometer Tracing 的；Spring AI 只负责产生 Observation（[教程 13-Observation可观测/11-深度整合：SpringAI2与Observation的完整结合面 §11.2] 的七大观测点），tracing 把观测变链路。
- **在非请求线程（如自建线程池）里期待 traceId**：span 不随线程自动走，WebFlux 场景要开 `Hooks.enableAutomaticContextPropagation()`（[教程 13-Observation可观测/06-Trace链路：traceId贯穿HTTP、LLM、工具与日志]，05 关跨服务时同样关键）。

## 0.9 企业级应用场景

> **本节做什么**：前文把"日志里长出 traceId"的最小闭环建成了——两个依赖的坐标（§0.2）、零代码验证（§0.3）、自动装配四段链（§0.5）、三条"假象"判别法（§0.6）、Tracer 读号（§0.7）。本节把这些机制装进真实企业的业务现场：**上线第一天到值班第 N 天，traceId 各自怎么变现**——多实例日志聚合排查、启动健康检查、网关接入联调、采样降本验证、pattern 迁移回归、上线验收脚本化，六个 demo 全部照抄即可独立运行。与 §0.10 的分工：那边回答"这一关学到什么、下一关去哪"，本节回答"这套机制在各行业的现场怎么落"。
>
> **零 LLM 声明**：本篇 demo **零 LLM 依赖、零桩模型**——traceId 长在 HTTP 与日志层，工程里没有 ChatModel，工单查询的三层全是确定性内存逻辑，不需要模型扮演任何角色。traceId/spanId 是运行时随机 32/16 位 hex，预期输出里一律写**样本值**并标注「以实测为准」；结构性确定的部分（关联段 `[traceId-spanId]` 形态、`traceparent` 头里的已知号、JSON 字段名、doctor 的布尔结论）写原文。

### 0.9.1 场景速查总表（按行业）

| 行业/业务线 | 现场 | 卡点 | 落点：本篇哪个机制接住 |
|---|---|---|---|
| SaaS 平台·多实例网关后 | 负载均衡把一次请求散到多台实例，日志在多台机器各写各的 | 聚合后靠时间戳对齐并发请求——几毫秒内几十次请求根本对不上 | 关联段 `[traceId-spanId]` 零代码进日志（§0.3）：聚合池里 grep 一个号召回全部实例的行（场景一） |
| 客服/工单平台·报障通道 | 用户报障只会说"下午查了单 X"，工单系统要给运维一个可检索凭据 | 转述级描述到不了日志层，运维只能全量翻 | 响应体回传 traceId（§0.7）：客服抄号给运维，`grep 号` 即证据链（场景一） |
| AI 中台·模型网关被调方 | 网关带着链路号调进来，接入方怕"接住变新建"把上游链弄断 | 号一变，两边各自成链、互相对不上 | 入站 traceparent 延续验证（§0.6 第 4 条，场景三） |
| 金融·指令审计取证 | 合规要"这条指令从进来到执行完毕的全动作回放" | 海量日志里取"同一指令"的证据，逐行翻等于大海捞针 | 同 traceId 召回全部动作行（§0.1 的"全链路身份证"） |
| 电商·大促值班 | 报警响时手里只有一条错误日志 | 没号时报警信息止于最后一行堆栈，前因全丢 | 报警带上 traceId，值班从"断言"回放到"受理"（场景一的 grep 用法） |
| 物流·运单调度 | 一次运单查询过受理/编排/档案三层，三处日志各自为政 | 分不清哪几行属于同一单，跨层追责没有凭据 | 三层同号（场景一的三层 demo 形态） |
| 医疗·问诊 Agent 归档 | 一次问诊的多轮调用要按"次"归档 | 按时间窗切割会切错并发会话 | traceId 是"一次执行"的天然切割键（§0.4 适用场景） |
| 政企·多方系统联调 | 对接方要你自证"你们的号我们接住了" | 口头承诺无凭据，联调会扯皮 | echo 端点回显链路四件套当场自证（场景三） |
| 在线教育·课前检查 | 新学期换镜像后怕依赖只加了一半 | 编译过 ≠ 运行有效，漏验就带病上课 | 启动自检一行定性真/Noop（§0.6 第 1 行，场景二） |
| 游戏·高并发客服 | 高峰期日志混流，请求与日志行对不上 | 时间戳毫秒级也不够分辨并发 | traceId 全局唯一，并发请求照样认得出（§0.1） |
| 运营商·值班手册 | 值班同学遇到"日志没号"，第一步看哪没有章法 | 三类断点症状一模一样，全靠猜 | §0.6 四步判别脚本化成验收脚本（场景六） |
| 保险·理赔链路追责 | 理赔跨受理/审核/支付三段系统 | 段与段之间日志没有共同身份，追责变成各段自证 | 同号贯穿 + 入站延续（场景一/三的组合） |
| HR 共享服务·工单进度 | 员工问"我的单卡在哪一步" | 只能答"正在处理"，说不出精确到层的进度 | 分层日志 + traceId 回查（场景一的分层形态） |
| 平台工程·采样降本试点 | 想关掉采样省导出成本，又怕连日志的号都没了 | "采样"两个字吓退了降本动作 | 采样只关上报面、号面仍在（§0.6 第 2 行，场景四） |
| 全行业·Boot 3 → 4.1 迁移 | 旧 pattern 写法迁移后关联段消失 | Boot 4.1 关联段已搬家（§0.2/§0.3 差异），旧改法失灵 | pattern 插槽回归（§0.6 第 3 行，场景五） |

### 0.9.2 重点场景 × 基础 demo：照抄就能跑

六个落地形态共用同一个 demo 工程：场景一到场景五各一条 curl（或一次启动观察），场景六把 §0.6 的四步判别接上本工程的出口一次跑完。全部场景**零 LLM 依赖**：traceId 长在 HTTP 与日志层，工程里没有 ChatModel、没有桩模型——工单查询的三层全是确定性内存逻辑。验证出口有两种：**JSON 响应体**（curl 直接对账）与**控制台日志行**（看关联段），两边互为证据。

> **demo 工程约定（四处逐字自洽）**：包根 `test.test173`、启动类 `ApplicationTest173`、路由前缀 `/test173/**`、profile 名与配置文件名 `application-test173.yaml` 逐字一致；工程号本身可以换（本篇 = **test173**），自洽不能破。端口写 `0` 由系统随机分配——启动日志出现 `Netty started on port 49654 (http)` 后执行 `export PORT=49654`，下文 curl 统一用 `http://localhost:$PORT/...`（49654 是本批实跑值，你的端口几乎必然不同，以你的启动日志为准；同一台机器可同时跑多个 demo 工程互不抢端口）。
>
> **随机值口径（本夹特化）**：traceId 是运行时随机 32 位 hex、spanId 是 16 位 hex，本节预期输出里的所有 id 值都是**样本值**——你的实跑必然不同，判据是「形态逐字一致 + id 是 32/16 位 hex」，不是逐字节相等；结构性确定的部分写原文。本批两次冷启动（端口 49654/49721）已对账：结构字段逐字一致、随机号各不相同。

骨架目录树（六个场景共用这一个工程）：

```text
test173/
├── pom.xml                                            # 骨架节给出全文:Boot 4.1 parent + webflux + actuator + 两个 tracing 坐标
└── src/main/
    ├── java/test/test173/
    │   ├── ApplicationTest173.java                    # 启动类:挂 profile test173 + 开 Hooks(骨架节给出全文)
    │   ├── config/
    │   │   └── TraceStartupHealth.java                # 场景二:启动自检 ApplicationRunner——一行日志定性真/Noop
    │   ├── controller/
    │   │   ├── TicketLookupController.java            # 场景一:工单查询受理层——响应体回传 traceId
    │   │   ├── TraceEchoController.java               # 场景三:入站 traceparent 回显端点
    │   │   └── TraceDoctorController.java             # 场景二/六:运行时判别 doctor 端点
    │   └── service/
    │       ├── TicketLookupService.java               # 场景一:编排层(中间一层日志)
    │       └── TicketArchiveService.java              # 场景一:档案库层(最内一层日志)
    └── resources/
        └── application-test173.yaml                   # profile 配置(骨架节给出全文)
```

工程 pom.xml 全文（新建工程第一步；版本全部交 Boot 4.1 parent/BOM 管理，一个版本号都不写）：

```xml
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 https://maven.apache.org/xsd/maven-4.0.0.xsd">
    <modelVersion>4.0.0</modelVersion>

    <groupId>test</groupId>
    <artifactId>test173</artifactId>
    <version>1.0-SNAPSHOT</version>

    <!-- Boot 4.1 parent:统一依赖版本与 Java 21 编译基线 -->
    <parent>
        <groupId>org.springframework.boot</groupId>
        <artifactId>spring-boot-starter-parent</artifactId>
        <version>4.1.0</version>
        <relativePath/>
    </parent>

    <properties>
        <java.version>21</java.version>
    </properties>

    <dependencies>
        <!-- WebFlux 栈:HTTP 出口(响应式栈,非 MVC);server span 由 WebFluxObservationAutoConfiguration 自动挂 -->
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-webflux</artifactId>
        </dependency>
        <!-- Actuator:自动装配 ObservationRegistry(经 starter-micrometer-metrics 传递 micrometer-observation 模块),
             同时提供 /actuator/env、/actuator/beans 两个判别出口 -->
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-actuator</artifactId>
        </dependency>
        <!-- ① Micrometer Tracing 的 Brave 桥(Boot 4.1 BOM 管理版本 1.7.0):提供 Tracer/Span 接口的 Brave 实现 -->
        <dependency>
            <groupId>io.micrometer</groupId>
            <artifactId>micrometer-tracing-bridge-brave</artifactId>
        </dependency>
        <!-- ② Boot 4 拆分出来的 tracing 自动装配模块(Boot 3 时代不存在):BraveAutoConfiguration 等 -->
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-micrometer-tracing-brave</artifactId>
        </dependency>
    </dependencies>

    <build>
        <plugins>
            <!-- HTTP 出口的 demo:打成可执行 jar 直接跑 Boot 应用 -->
            <plugin>
                <groupId>org.springframework.boot</groupId>
                <artifactId>spring-boot-maven-plugin</artifactId>
            </plugin>
        </plugins>
    </build>
</project>
```

profile 配置全文（本工程 pom 极简——没有数据库/Redis/模型供应商在 classpath 上，所以**不需要** `autoconfigure.exclude` 清单；exclude 纪律针对的是"全家桶 pom"的工程，无关自动配置只有那种工程里才存在）：

```yaml
# 端口随机分配:启动日志出现 "Netty started on port <端口>" 后取实际值,禁止写死 8081(同机多 demo 不抢端口)
server:
  port: 0

spring:
  application:
    # 应用名独立占一个方括号出现在每行日志里(Boot 4.1 默认 console 形态)
    name: test173

management:
  tracing:
    sampling:
      # 学习期全采:采样只影响 span 上报面,不影响 traceId 生成与日志关联段(0.6 第 2 行)
      probability: 1.0
  endpoints:
    web:
      exposure:
        # 暴露 env/beans:0.6 一分钟判别的两个 actuator 出口在 demo 里也可用
        include: health,env,beans,metrics
```

启动类全文：

```java
// test/test173/ApplicationTest173.java —— 启动类:挂 profile test173,与 application-test173.yaml 逐字自洽
package test.test173;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

import reactor.core.publisher.Hooks;

@SpringBootApplication   // 组件扫描覆盖 test.test173 全部子包:config/controller/service 全被收进来
public class ApplicationTest173 {

    public static void main(String[] args) {
        // WebFlux 必配(0.5 末尾的隐藏前提):不开它,server span 不会随 Reactor Context 传到业务方法,
        // 业务日志关联段为空、tracer.currentSpan() 返回 null——server 指标照常在,极具迷惑性
        Hooks.enableAutomaticContextPropagation();
        SpringApplication app = new SpringApplication(ApplicationTest173.class);
        // 用代码方式挂 profile 而非写进 yaml:profile 名与配置文件名互为镜像,谁也不会漏
        app.setAdditionalProfiles("test173");
        app.run(args);
    }
}
```

构建与启动（后续场景的变体都从这条命令出发，只追加参数）：

```bash
cd test173
mvn clean package -DskipTests
java -jar target/test173-1.0-SNAPSHOT.jar 2>&1 | tee test173-run.log
```

预期输出（启动两行，时间戳/pid/端口以实测为准）：

```text
2026-11-28T10:05:16.414+08:00  INFO 23816 --- [test173] [           main] [                                                 ] o.s.boot.reactor.netty.NettyWebServer    : Netty started on port 49654 (http)
2026-11-28T10:05:16.418+08:00  INFO 23816 --- [test173] [           main] [                                                 ] test.test173.config.TraceStartupHealth   : 链路自检：Tracer 实现 = io.micrometer.tracing.brave.bridge.BraveTracer，判定 = 真实现——日志关联段已就位
```

**怎么读这两行**：第二行是场景二的启动自检在报告——`BraveTracer` = 真 Tracer，依赖齐了。另注意两行方括号里的第三段（关联段）渲染成了**定宽空白**：启动线程（main）上没有活跃 span，插槽还在、号不在——这正是 0.6 第 3 行说的"插槽在但没有 span"的形态，先混个眼熟，场景二会再见到它。

**场景一：客服/工单平台·全链路定位入口——一条 traceId 串回全部证据**

**业务现场**：用户报障"下午查了单 TCK-20261128-001，结果不对"。客服能查到这次请求的业务记录，但运维那边需要回答：这次查询走到了哪几层、每层做了什么。**痛点**：没有 traceId 时，三层的日志行靠时间戳对齐——并发一高就对不上；客服转述"下午三点那个查询"更是到不了日志层。**落点**：§0.3 的零代码关联段 + §0.7 的 Tracer 读号——受理层把 traceId 放进响应体交给客服，运维凭这一个号 `grep` 出三层全部日志行。**设计要点**：受理/编排/档案库三层各打一行日志（确定性内存逻辑）；`Mono.fromCallable` 把查询推迟到订阅时执行，`Hooks.enableAutomaticContextPropagation()`（启动类已配）让 span 随 Reactor Context 传播——三层日志的关联段全部非空。

先看这次查询的完整旅程（每个环节打的日志、号的去向）：

```mermaid
sequenceDiagram
    participant U as 客服（curl）
    participant TC as TicketLookupController
    participant LS as TicketLookupService
    participant AS as TicketArchiveService
    participant LOG as 日志聚合池（多实例）
    U->>TC: GET /test173/ticket/lookup?ticketId=TCK-20261128-001
    Note over TC: server span 在场<br/>受理日志带 [traceId-spanId]
    TC->>LS: lookup(ticketId)
    Note over LS: 编排层日志同号
    LS->>AS: find(ticketId)
    Note over AS: 档案库日志同号
    AS-->>LS: TicketRecord
    LS-->>TC: TicketRecord
    TC->>TC: currentSpan() 读出 traceId 放进响应体
    TC-->>U: JSON（traceId=样本值 6b0a36ec…）
    U->>LOG: 事后 grep 6b0a36ec（完整 32 位）
    LOG-->>U: 召回受理/编排/档案库三行同号日志
```

这张图讲两件事：请求处理时**号一路在场**（三层日志同号）；请求结束后**号是唯一的检索键**（响应体回传，grep 召回证据链）。

三层链路的三个类全文（受理层把号读进响应体；编排/档案库只打日志）：

```java
// test/test173/controller/TicketLookupController.java —— 场景一:工单系统的全链路定位入口
// 受理层:打一行受理日志,把 traceId 读进响应体交给客服——运维凭这一个号 grep 出全部三层证据
package test.test173.controller;

import java.util.LinkedHashMap;
import java.util.Map;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Mono;
import test.test173.service.TicketLookupService;
import test.test173.service.TicketLookupService.TicketRecord;

@RestController
@RequestMapping("/test173")
public class TicketLookupController {

    private static final Logger log = LoggerFactory.getLogger(TicketLookupController.class);

    private final TicketLookupService service;
    private final Tracer tracer;

    public TicketLookupController(TicketLookupService service, Tracer tracer) {
        this.service = service;
        this.tracer = tracer;
    }

    /** 受理工单查询:响应体里带上本请求的 traceId——客服把号抄给运维,这就是全链路定位入口 */
    @GetMapping("/ticket/lookup")
    public Mono<Map<String, Object>> lookup(@RequestParam String ticketId) {
        // 入口日志:此刻在 server span 内,关联段自动带号(0.3 零代码验证的形态)
        log.info("受理：工单查询请求，单号 = {}", ticketId);
        // fromCallable 把查询推迟到订阅时执行;Hooks 开着,span 随 Reactor Context 传播(0.5 末尾前提),
        // 订阅发生在 EventLoop 线程上——三层日志的关联段全部非空
        return Mono.fromCallable(() -> service.lookup(ticketId))
                .map(record -> toBody(record));
    }

    /** 组装响应:traceId 从代码侧读出(0.7),与日志方括号里的是同一个号——两份证据可互证 */
    private Map<String, Object> toBody(TicketRecord record) {
        Span span = tracer.currentSpan();
        // LinkedHashMap 保序:JSON 键序即写入序,跨冷启动不漂移
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ticketId", record.ticketId());
        body.put("status", record.status());
        body.put("owner", record.owner());
        // 无活跃 span 时如实给 null——这本身就是 doctor 之外的另一个"假象"信号(0.6 第 1 行)
        body.put("traceId", span != null ? span.context().traceId() : null);
        return body;
    }
}
```

```java
// test/test173/service/TicketLookupService.java —— 场景一:工单查询编排层(中间一层)
// 三层确定性链路的中间层:它的日志要能靠 traceId 与入口、档案库两层的日志串成一条证据链
package test.test173.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

@Service
public class TicketLookupService {

    private static final Logger log = LoggerFactory.getLogger(TicketLookupService.class);

    private final TicketArchiveService archive;

    public TicketLookupService(TicketArchiveService archive) {
        this.archive = archive;
    }

    /** 编排一次工单查询:校验单号、调档案库——纯确定性逻辑,不依赖任何外部系统 */
    public TicketRecord lookup(String ticketId) {
        log.info("编排层：校验单号格式并调用工单档案库");
        return archive.find(ticketId);
    }

    /** 工单记录:查询结果的最小契约(嵌套进唯一生产者,字段即演示数据) */
    public record TicketRecord(String ticketId, String status, String owner) {
    }
}
```

```java
// test/test173/service/TicketArchiveService.java —— 场景一:工单档案库(最内一层,模拟下游存储)
// 在真实系统里这一层是 DB/RPC;demo 用内存固定值代替——链路身份的演示与"下游是什么"无关
package test.test173.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import test.test173.service.TicketLookupService.TicketRecord;

@Service
public class TicketArchiveService {

    private static final Logger log = LoggerFactory.getLogger(TicketArchiveService.class);

    /** 读取工单档案:返回固定演示记录——确定性才谈得上逐字对照 */
    public TicketRecord find(String ticketId) {
        log.info("档案库：读取工单记录（模拟下游存储）");
        return new TicketRecord(ticketId, "处理中", "客服小艾");
    }
}
```

跑起来（应用已在跑，另开一个终端）：

```bash
export PORT=49654
curl -s "http://localhost:$PORT/test173/ticket/lookup?ticketId=TCK-20261128-001"
```

预期输出（单行 JSON 原文；traceId 是样本值，以实测为准）：

```
{"ticketId":"TCK-20261128-001","status":"处理中","owner":"客服小艾","traceId":"6b0a36ec8106003000d5923e71462c65"}
```

同一时刻应用控制台打出的三行（关联段才是主角，时间戳/pid 以实测为准）：

```text
2026-11-28T10:05:32.353+08:00  INFO 23816 --- [test173] [ctor-http-nio-3] [6b0a36ec8106003000d5923e71462c65-00d5923e71462c65] t.t.controller.TicketLookupController    : 受理：工单查询请求，单号 = TCK-20261128-001
2026-11-28T10:05:32.354+08:00  INFO 23816 --- [test173] [ctor-http-nio-3] [6b0a36ec8106003000d5923e71462c65-00d5923e71462c65] t.test173.service.TicketLookupService    : 编排层：校验单号格式并调用工单档案库
2026-11-28T10:05:32.354+08:00  INFO 23816 --- [test173] [ctor-http-nio-3] [6b0a36ec8106003000d5923e71462c65-00d5923e71462c65] t.test173.service.TicketArchiveService   : 档案库：读取工单记录（模拟下游存储）
```

运维拿到响应体里的号，一条命令召回证据链（`test173-run.log` 是启动命令里 tee 出来的日志文件；多实例时换成聚合池日志）：

```bash
grep 6b0a36ec8106003000d5923e71462c65 test173-run.log
```

预期输出（三行全部召回，与上面三行逐字一致——grep 召回的就是原日志行）：

```text
2026-11-28T10:05:32.353+08:00  INFO 23816 --- [test173] [ctor-http-nio-3] [6b0a36ec8106003000d5923e71462c65-00d5923e71462c65] t.t.controller.TicketLookupController    : 受理：工单查询请求，单号 = TCK-20261128-001
2026-11-28T10:05:32.354+08:00  INFO 23816 --- [test173] [ctor-http-nio-3] [6b0a36ec8106003000d5923e71462c65-00d5923e71462c65] t.test173.service.TicketLookupService    : 编排层：校验单号格式并调用工单档案库
2026-11-28T10:05:32.354+08:00  INFO 23816 --- [test173] [ctor-http-nio-3] [6b0a36ec8106003000d5923e71462c65-00d5923e71462c65] t.test173.service.TicketArchiveService   : 档案库：读取工单记录（模拟下游存储）
```

**怎么读**：① 三行同 traceId——这就是 §0.1 说的"一次请求的全链路身份证"，grep 一下全部召回；② 响应体里的 `traceId` 与方括号里的是**同一个号**（§0.7 的"日志侧和代码侧拿到的是同一个链路号"）；③ 三行连 spanId 都相同——因为这个纯 HTTP demo 的三层没有内层观测点，当前 span 一直是 server span；demo01 里 ChatClient/工具层有内层观测，spanId 才会分层（§0.4）；④ 一个取证细节：本批实跑中**同一进程内的多个 traceId 共享前 8 位 hex**（三次请求都是 `6b0a36ec` 开头，brave 6.3.1 生成器的实现细节，不同版本可能不同）——`grep` 取证请用**完整 32 位号**，用短前缀可能把并发请求误召回。

失败排查：`traceId` 是 `null` → 先看启动类有没有 `Hooks.enableAutomaticContextPropagation()`（§0.5 末尾的隐藏前提）；三行日志关联段是定宽空白 → 按 §0.6 第 1 行查依赖。

**场景二：平台工程·生产启动健康检查——真 Tracer 还是 Noop，一行日志定性**

**业务现场**：发布流水线要过一道门：新镜像里的 tracing 依赖齐不齐。**痛点**：0.6 第 1 行的病理是"编译过、启动成、运行全无效果"——只有 boot 模块时 `NoopTracerAutoConfiguration` 补一个 `Tracer.NOOP`，注入成功但一切都是空操作，比启动失败更隐蔽；人肉检查 pom 或等用户报障都太晚。**落点**：把判别前移到**启动时刻**——`ApplicationRunner` 在启动日志里打一行定性结论，流水线 grep 这行就能拦下带病镜像；再加一个 `/tracing/doctor` 运行时端点做事后复核。**设计要点**：判 Noop 用**身份比对**（`tracer == Tracer.NOOP`），不用 `currentSpan()` 判空——NOOP 场景下 `currentSpan()` 返回的是**非 null 的 NOOP span**（`traceId()` 是空串），判空会漏判（字节码实证：`Tracer` 接口上的 NOOP 单例 `currentSpan()` 直接返回 `Span.NOOP`）。

场景二的两个类全文（启动自检 + doctor 端点）：

```java
// test/test173/config/TraceStartupHealth.java —— 场景二:生产启动健康检查
// 启动期一行日志定性"真 Tracer 还是 Noop":把 0.6 第 1 行的判别前移到启动时刻,
// 部署流水线里 grep 这行日志,就能在流量进来之前拦下"只有 boot 模块、缺 bridge"的静默故障
package test.test173.config;

import io.micrometer.tracing.Tracer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

@Component
public class TraceStartupHealth implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(TraceStartupHealth.class);

    /** Tracer 由 Boot 自动装配成 Bean,构造注入即可(0.7 同款写法) */
    private final Tracer tracer;

    public TraceStartupHealth(Tracer tracer) {
        this.tracer = tracer;
    }

    @Override
    public void run(ApplicationArguments args) {
        // 判别依据(0.6 第 1 行):只加 boot 模块时 NoopTracerAutoConfiguration 返回 Tracer.NOOP,
        // 与接口上的 NOOP 单例是同一个对象——身份比对即可定性;BraveTracer 则是桥接的真实现
        boolean noop = tracer == Tracer.NOOP;
        // 启动线程没有活跃 span,此时不能拿 currentSpan() 判空定性(真实现也是 null)——必须看身份
        log.info("链路自检：Tracer 实现 = {}，判定 = {}",
                tracer.getClass().getName(),
                noop ? "NOOP——只有 boot 模块在岗、缺 micrometer-tracing-bridge-brave：日志不会有号"
                     : "真实现——日志关联段已就位");
    }
}
```

```java
// test/test173/controller/TraceDoctorController.java —— 场景二/场景六:运行时判别 doctor 端点
// 把 0.6 的"一分钟判别"接口化:依赖齐不齐、真 Tracer 还是 Noop、采样配置——一次调用全部交出
package test.test173.controller;

import java.util.LinkedHashMap;
import java.util.Map;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;
import org.springframework.util.ClassUtils;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/test173")
public class TraceDoctorController {

    private static final Logger log = LoggerFactory.getLogger(TraceDoctorController.class);

    private final Tracer tracer;
    private final Environment environment;

    public TraceDoctorController(Tracer tracer, Environment environment) {
        this.tracer = tracer;
        this.environment = environment;
    }

    /** doctor 巡检:三组检查一次交出——对应 0.6 判别表的前三行的运行时镜像 */
    @GetMapping("/tracing/doctor")
    public Map<String, Object> doctor() {
        Map<String, Object> body = new LinkedHashMap<>();
        ClassLoader cl = TraceDoctorController.class.getClassLoader();
        // ① 依赖齐不齐(0.6 第 1 行):brave 本体 / bridge 桥 / boot 自动装配模块,三个关键类逐个点名
        body.put("braveCoreOnClasspath", ClassUtils.isPresent("brave.Tracing", cl));
        body.put("bridgeJarOnClasspath", ClassUtils.isPresent("io.micrometer.tracing.brave.bridge.BraveTracer", cl));
        body.put("bootBraveModuleOnClasspath",
                ClassUtils.isPresent("org.springframework.boot.micrometer.tracing.brave.autoconfigure.BraveAutoConfiguration", cl));
        // ② 真 Tracer 还是 Noop:身份比对(与 Tracer.NOOP 同一对象 = 只有 boot 模块在岗)
        boolean noop = tracer == Tracer.NOOP;
        Span span = tracer.currentSpan();
        body.put("tracerClass", tracer.getClass().getName());
        body.put("isNoopTracer", noop);
        // 请求线程上 currentSpan() 非 null 才说明观测链路真在建 span(启动线程上是 null,别拿它判)
        body.put("requestSpanAlive", span != null);
        body.put("traceId", span != null ? span.context().traceId() : null);
        // ③ 采样配置(0.6 第 2 行):显式值原样交出;没设过就报"未显式设置"——404 不是故障,走默认 0.1
        String probability = environment.getProperty("management.tracing.sampling.probability");
        body.put("samplingProbability", probability != null ? probability : "未显式设置（默认 0.1）");
        // doctor 自己也打一行日志:本行关联段非空 = 日志侧第四道证据,与 JSON 互证
        log.info("doctor 巡检完成：isNoopTracer = {}", noop);
        return body;
    }
}
```

跑起来（健康形态，依赖齐全时的 doctor）：

```bash
export PORT=49654
curl -s "http://localhost:$PORT/test173/tracing/doctor"
```

预期输出（单行 JSON 原文；traceId 是样本值）：

```
{"braveCoreOnClasspath":true,"bridgeJarOnClasspath":true,"bootBraveModuleOnClasspath":true,"tracerClass":"io.micrometer.tracing.brave.bridge.BraveTracer","isNoopTracer":false,"requestSpanAlive":true,"traceId":"6b0a36ec5e1362f947f8a3cd16402929","samplingProbability":"1.0"}
```

病理形态（把 pom 里 `micrometer-tracing-bridge-brave` 那段注释掉、重新 `mvn clean package` 再启动——模拟"只加 boot 模块"的 0.6 第 1 行）：

```text
链路自检：Tracer 实现 = io.micrometer.tracing.Tracer$1，判定 = NOOP——只有 boot 模块在岗、缺 micrometer-tracing-bridge-brave：日志不会有号
```

```bash
curl -s "http://localhost:$PORT/test173/tracing/doctor"
```

预期输出（单行 JSON 原文）：

```
{"braveCoreOnClasspath":false,"bridgeJarOnClasspath":false,"bootBraveModuleOnClasspath":true,"tracerClass":"io.micrometer.tracing.Tracer$1","isNoopTracer":true,"requestSpanAlive":true,"traceId":"","samplingProbability":"1.0"}
```

doctor 字段判读表（左两列是两种形态的实跑值）：

| 字段 | 健康形态 | Noop 病理 | 判读 |
|---|---|---|---|
| `braveCoreOnClasspath` | `true` | `false` | brave 本体经 bridge 传递引入；`false` = bridge 不在 |
| `bridgeJarOnClasspath` | `true` | `false` | 缺它 = 自动装配没有实现可用（§0.6 第 1 行） |
| `bootBraveModuleOnClasspath` | `true` | `true` | "半截工程"这行也是 `true`——**单看它会误判**，所以要有下一行 |
| `tracerClass` | `io.micrometer.tracing.brave.bridge.BraveTracer` | `io.micrometer.tracing.Tracer$1` | `$1` 是接口上的匿名 NOOP 单例（javap 实证：`currentSpan()` 直接返回 `Span.NOOP`） |
| `isNoopTracer` | `false` | `true` | 身份比对：与 `Tracer.NOOP` 是同一对象即 Noop——**这是定性判据** |
| `requestSpanAlive` | `true` | `true` | **别拿它判 Noop**——NOOP span 非 null，只是号是空串 |
| `traceId` | 32 位 hex（样本值） | `""`（空串） | 空串 = 号面为空；对应日志关联段渲染为定宽空白 |

**怎么读**：病理形态下 `bootBraveModuleOnClasspath` 仍是 `true`——"加了 boot 模块"这个半截动作自己会报告自己，所以依赖检查要**三个类一起看**；定性靠 `isNoopTracer`。顺带一句实证精化：§0.6 第 1 行原文说 Noop 时 "`currentSpan()` 永远 `null`"，本批 /tmp 实跑 + 字节码双证后修正为——`currentSpan()` 返回的是**非 null 的 NOOP span**（`traceId()` 为空串），关联段才是空白的（本篇场景二的判读表即按修正后口径书写）。

失败排查：启动直接报 `Tracer` 注入失败 → pom **两个**依赖都没齐（§0.6 第 1 行的"只有 bridge"形态：bridge 在、装配不在，容器里没有 `Tracer` Bean）；启动自检报 NOOP 但你以为加齐了 → `mvn dependency:tree` 看两条坐标是否都在（场景六步骤 1）。

**场景三：AI 中台/网关接入联调——带已知 traceId 的请求被原样接住**

**业务现场**：AI 中台的模型网关调你的服务，网关侧带着链路号（W3C `traceparent` 头）进来。接入联调要自证：你们的号我们**延续**了，不是接住后另起炉灶。**痛点**：号一变，两边各自成链、互相查不到对方——联调会扯皮"到底谁断了"。**落点**：§0.6 第 4 条的入站验证——带一个**已知 traceId** 的 `traceparent` 头请求回显端点，日志关联段与响应体都应出现这个号。**设计要点**：回显端点交出"链路四件套"（traceId/spanId/parentId/sampled）+ 入站头原文——`parentId` 指向头里的 spanId 是"延续而非新建"的最硬证据。

场景三新增的端点全文（骨架与场景一相同，无新增依赖）：

```java
// test/test173/controller/TraceEchoController.java —— 场景三:入站 traceparent 接住验证
// 回显端点:把"上游是谁、传来的链路号是什么、本地接住没有"一次交出——网关/上游接入联调的判定凭据
package test.test173.controller;

import java.util.LinkedHashMap;
import java.util.Map;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/test173")
public class TraceEchoController {

    private static final Logger log = LoggerFactory.getLogger(TraceEchoController.class);

    private final Tracer tracer;

    public TraceEchoController(Tracer tracer) {
        this.tracer = tracer;
    }

    /** 回显:入站 traceparent 原文 + 本地读出的链路四件套(traceId/spanId/parentId/sampled) */
    @GetMapping("/tracing/echo")
    public Map<String, Object> echo(
            // required = false:不带头也是合法请求——两种形态各验各的(带头 = 延续,不带头 = 新建)
            @RequestHeader(name = "traceparent", required = false) String traceparent) {
        Map<String, Object> body = new LinkedHashMap<>();
        // 先交"上游发来什么"原文,再交"本地读到什么"——两段对照,接没接住一目了然
        body.put("traceparentIn", traceparent);
        Span span = tracer.currentSpan();
        if (span != null) {
            // 链路四件套(0.7 规格表):parentId 非 null 当且仅当入站带 traceparent(或上游 span 在场)
            body.put("traceId", span.context().traceId());
            body.put("spanId", span.context().spanId());
            body.put("parentId", span.context().parentId());
            // sampled 是 Boolean:采样决定权在入站 sampled 位或本地采样率(0.6 第 2 行)
            body.put("sampled", span.context().sampled());
            log.info("echo 命中：当前链路号 traceId = {}", span.context().traceId());
        } else {
            // 走到这里 = "以为有、其实没有"(0.6 第 1 行),如实交 null
            body.put("traceId", null);
            body.put("spanId", null);
            body.put("parentId", null);
            body.put("sampled", null);
            log.info("echo 未命中：当前无活跃 span");
        }
        return body;
    }
}
```

跑起来（带头形态——`traceparent` 的 W3C 格式见 01 关；这里的号是**约定好的已知值**，结构性确定、写原文）：

```bash
curl -s -H 'traceparent: 00-11111111111111111111111111111111-2222222222222222-01' \
  "http://localhost:$PORT/test173/tracing/echo"
```

预期输出（单行 JSON 原文；spanId 是样本值，以实测为准）：

```
{"traceparentIn":"00-11111111111111111111111111111111-2222222222222222-01","traceId":"11111111111111111111111111111111","spanId":"b13aab6cc147d103","parentId":"2222222222222222","sampled":true}
```

同一时刻控制台一行（关联段里就是那个已知号）：

```text
2026-11-28T10:05:32.366+08:00  INFO 23816 --- [test173] [ctor-http-nio-4] [11111111111111111111111111111111-b13aab6cc147d103] t.t.controller.TraceEchoController       : echo 命中：当前链路号 traceId = 11111111111111111111111111111111
```

对照形态（不带头——本地新建链路）：

```bash
curl -s "http://localhost:$PORT/test173/tracing/echo"
```

预期输出（单行 JSON 原文；traceId/spanId 是样本值）：

```
{"traceparentIn":null,"traceId":"6b0a36ecf76b8c41348d021986841b00","spanId":"348d021986841b00","parentId":null,"sampled":true}
```

**怎么读**：带头形态拿到的是**延续的三重证据**——① `traceId` 等于头里的号（`1111…1111`，不是新号）；② `parentId` 等于头里的 spanId（`2222…2222`）——本地 server span 的"爹"就是上游发起方，族谱关系见 01 关；③ 日志关联段同号（日志侧同一事实）。对照形态则是**新建的形态**：全新随机号 + `parentId: null`（根 span；顺带注意 `spanId` 与 `traceId` 的后 16 位相同——根 span 的特征，01 关族谱细节）。联调翻车现场对照：如果带头请求拿到的是**新随机号**，查 `management.tracing.propagation.consume` 是否把 `W3C` 剔除了（§0.6 第 4 条的"网关自作主张剥头"，07 关展开）。

**场景四：平台工程·采样概率的成本验证——probability=0 号面仍在**

**业务现场**：导出成本要降——平台组想把采样概率调低甚至关掉，只上报一部分链路。**痛点**："采样"两个字吓退了动作：关了采样，日志里的号会不会也没了？报警和 grep 证据链还能用吗？没人敢按按钮。**落点**：§0.6 第 2 行的实测结论——**采样只影响 span 上报面，不影响 traceId 生成与 MDC**：概率调到 0，日志关联段仍是完整的 `[traceId-spanId]`。**设计要点**：不改编译产物，启动时追加一个命令行参数覆盖 yaml（命令行参数优先级最高），再跑一次场景三的 echo——`sampled` 变 `false`、号面照旧。

跑起来（停掉原进程，带参数重启）：

```bash
java -jar target/test173-1.0-SNAPSHOT.jar --management.tracing.sampling.probability=0.0 2>&1 | tee test173-run.log
# 等启动完成后取新端口:
export PORT=49686   # 以你这次启动日志为准
curl -s "http://localhost:$PORT/test173/tracing/echo"
```

预期输出（单行 JSON 原文；traceId/spanId 是样本值）：

```
{"traceparentIn":null,"traceId":"6b0a370432879b0cd8581bba2972bdb6","spanId":"d8581bba2972bdb6","parentId":null,"sampled":false}
```

同一时刻控制台一行（关联段仍是完整 32+16 位）：

```text
2026-11-28T10:05:56.858+08:00  INFO 23861 --- [test173] [ctor-http-nio-2] [6b0a370432879b0cd8581bba2972bdb6-d8581bba2972bdb6] t.t.controller.TraceEchoController       : echo 命中：当前链路号 traceId = 6b0a370432879b0cd8581bba2972bdb6
```

**怎么读**：`sampled=false`（这条链不上报 APM）而 `traceId`/`spanId`/关联段全在——**号面与上报面是两回事**。降本动作的验证口径就此定型：关采样前先跑这条 curl，确认 `sampled=false` 而号仍在，报警与 grep 流程不受影响；"日志有号、APM 搜不到"从此不再当故障（§0.6 第 2 行）。验证完把参数去掉、按 yaml 的 `1.0` 重启（学习态全采口径）。

**场景五：全行业·自定义日志 pattern 的插槽回归——改了 pattern 号不能丢**

**业务现场**：日志要接公司的采集格式（去时间戳、加统一前缀），研发重写了 `logging.pattern.console`。**痛点**：§0.3 边界情况——默认 console pattern 里的关联插槽 `${LOG_CORRELATION_PATTERN:-}` 被**整段覆盖**后，traceId 静默消失（不报错）；上线后才发现，报警已经丢了一片。**落点**：§0.6 第 3 行——自定义 pattern **必须保留插槽**；本场景把"保留"与"不留"两种形态各跑一次，插槽回归测试从此有预期输出可对账。**设计要点**：同样不改代码，启动参数覆盖 pattern；先跑**正确形态**（插槽保留）再跑**反例形态**（插槽丢失）。

正确形态（插槽保留——注意整段参数要用**单引号**包住，双引号会让 bash 把 `${...}` 提前展开成空串、pattern 就"被丢了"，这是个真实高频坑）：

```bash
java -jar target/test173-1.0-SNAPSHOT.jar \
  '--logging.pattern.console=%d{HH:mm:ss.SSS} %-5p [%thread] ${LOG_CORRELATION_PATTERN:-} %logger{12} : %msg%n' \
  2>&1 | tee test173-run.log
# 等启动完成后取新端口:
export PORT=49696   # 以你这次启动日志为准
curl -s "http://localhost:$PORT/test173/ticket/lookup?ticketId=TCK-20261128-002" > /dev/null
grep 受理 test173-run.log | tail -1
```

预期输出（自定义格式 + 关联段健在；id 是样本值）：

```text
10:06:33.620 INFO  [reactor-http-nio-2] [6b0a37297ddebb0f84fc701fe772e9ca-84fc701fe772e9ca]  t.t.c.TicketLookupController : 受理：工单查询请求，单号 = TCK-20261128-002
```

反例形态（插槽丢失——同样的参数少写一段）：

```bash
java -jar target/test173-1.0-SNAPSHOT.jar \
  '--logging.pattern.console=%d{HH:mm:ss.SSS} %-5p [%thread] %logger{12} : %msg%n' \
  2>&1 | tee test173-run.log
export PORT=49700   # 以你这次启动日志为准
curl -s "http://localhost:$PORT/test173/ticket/lookup?ticketId=TCK-20261128-003" > /dev/null
grep 受理 test173-run.log | tail -1
```

预期输出（关联段**整段消失**，不报错——这正是要拦的静默故障）：

```text
10:06:50.808 INFO  [reactor-http-nio-2] t.t.c.TicketLookupController : 受理：工单查询请求，单号 = TCK-20261128-003
```

**怎么读**：两种 pattern 只差一段 `${LOG_CORRELATION_PATTERN:-}`，日志形态差出一整个方括号——这就是 Boot 4.1 关联段的插槽机制（§0.5 第四段）。迁移验收的标准动作由此而来：任何自定义 pattern 上线前，用本场景的两条命令各跑一次，`grep` 一行日志看关联段在不在。另一个细节：只改 `logging.pattern.level` **不会**弄丢 traceId（§0.3 的 Boot 4.1 差异——关联段已与 level 段分家），别按旧教程的经验白查一遍。

**场景六：运营商/值班·上线验收四步判别脚本化——§0.6 一分钟判别一次跑完**

**业务现场**：新服务上线，值班手册要求"链路埋点健康"有**机可读**的验收记录，而不是"我看了应该没问题"。**痛点**：§0.6 的三条判别法散在正文，值班同学现翻现查容易漏步；人工判别也没有留档。**落点**：把四步判别接上本 demo 工程的出口，串成一条可照抄的命令串——每步的预期输出都给原文，跑完留档即是验收记录。**设计要点**：四步分别对应 §0.6 的第 1 行（依赖/Noop）、第 2 行（采样）、第 3 行（pattern）、第 4 条（入站传播）；步骤 2 用 doctor 端点替代 actuator beans 翻找（语义更直白），步骤 3 保留 actuator 出口作交叉验证。

跑起来（应用按骨架默认配置在跑；`$PORT` 取自本次启动日志）：

```bash
# 步骤 1) 依赖齐不齐：两条坐标都要出现
mvn dependency:tree -Dincludes=io.micrometer:micrometer-tracing-bridge-brave,org.springframework.boot:spring-boot-micrometer-tracing-brave

# 步骤 2) 真 Tracer 还是 Noop + 采样配置：doctor 一次交出
curl -s "http://localhost:$PORT/test173/tracing/doctor"

# 步骤 3) 配置面两个 actuator 出口（交叉验证）
curl -s -o /dev/null -w "pattern 显式设置状态码 = %{http_code}\n" "http://localhost:$PORT/actuator/env/logging.pattern.console"
curl -s "http://localhost:$PORT/actuator/beans" | python3 -c "import json,sys; d=json.load(sys.stdin)['contexts']; print([n for c in d.values() for n in c['beans'] if 'tracer' in n.lower()])"

# 步骤 4) 入站传播是否被接住：带已知号请求
curl -s -H 'traceparent: 00-11111111111111111111111111111111-2222222222222222-01' "http://localhost:$PORT/test173/tracing/echo"
```

四步的预期输出原文（本批实跑值；id 是样本值）：

```text
# 步骤 1（mvn 输出节选，两行坐标都要在）
[INFO] test:test173:jar:1.0-SNAPSHOT
[INFO] +- io.micrometer:micrometer-tracing-bridge-brave:jar:1.7.0:compile
[INFO] \- org.springframework.boot:spring-boot-micrometer-tracing-brave:jar:4.1.0:compile
```

```
# 步骤 2
{"braveCoreOnClasspath":true,"bridgeJarOnClasspath":true,"bootBraveModuleOnClasspath":true,"tracerClass":"io.micrometer.tracing.brave.bridge.BraveTracer","isNoopTracer":false,"requestSpanAlive":true,"traceId":"6b0a36ec5e1362f947f8a3cd16402929","samplingProbability":"1.0"}
```

```text
# 步骤 3（404 = pattern 未显式设置、走默认——不是故障，§0.6 的读法纪律）
pattern 显式设置状态码 = 404
['braveTracer', 'braveTracerBridge']
```

```
# 步骤 4
{"traceparentIn":"00-11111111111111111111111111111111-2222222222222222-01","traceId":"11111111111111111111111111111111","spanId":"403d6b4506f4caa9","parentId":"2222222222222222","sampled":true}
```

四步判读表（留档用）：

| 步骤 | 出口 | 健康形态（判据） | 破了对应 §0.6 |
|---|---|---|---|
| 1 依赖 | `dependency:tree` | 两条坐标各占一行都在 | 第 1 行 |
| 2 身份 | doctor JSON | `isNoopTracer=false` 且 `traceId` 是非空 32 位 hex | 第 1 行 |
| 3 配置面 | env 404 探测 + beans | 404 = 未显式设置（走默认，不是故障）；beans 见 `braveTracer` | 第 2/3 行 |
| 4 入站 | echo JSON | `traceId` 等于头里的已知号、`parentId` 等于头部 spanId | 第 4 条 |

**怎么读**：步骤 3 的两个出口回答的是"有没有显式覆盖"——`/actuator/env/{key}` 只列**显式设置过**的属性（§0.6 的读法），本 demo 的 pattern 没设过 → 404 是**健康**信号；beans 里 `braveTracer`/`braveTracerBridge` 两个 Bean 名在场 = 装配线真的建了桥（与 doctor 的 `isNoopTracer=false` 互证）。四步全绿，这份输出就是该次上线的链路埋点验收记录。

❓ **一问自查**：六个场景各自把本篇哪个机制变成了"可交付的验收物"？为什么场景二判 Noop 用身份比对（`tracer == Tracer.NOOP`）而不用 `currentSpan()` 判空，场景四里 `sampled=false` 时日志关联段为什么仍是完整的 32+16 位？（判据：场景一 → 零代码关联段 + 响应体回传 traceId，grep 一个号召回三层证据（§0.3/§0.7）；场景二 → 启动自检/doctor 把 §0.6 第 1 行接口化——NOOP 时 `currentSpan()` 返回的是**非 null 的 NOOP span**（`traceId()` 为空串），判空会漏判，身份比对才定性（`Tracer$1` 字节码实证返回 `Span.NOOP`）；场景三 → 入站延续的三重证据：traceId 同号、`parentId` 指向头部 spanId、日志关联段同号（§0.6 第 4 条）；场景四 → 采样只关 span 上报面、不影响 traceId 生成与 MDC（§0.6 第 2 行）；场景五 → 关联段插槽 `${LOG_CORRELATION_PATTERN:-}`，自定义 pattern 不留插槽整段消失、留了就在（§0.3 边界/§0.6 第 3 行）；场景六 → 四步分别对应依赖/Tracer 身份/采样与 pattern/入站传播（§0.6 全表）。）

## 0.10 本关交付与下一关

| 交付 | 验证方式 |
|------|---------|
| 日志带 `[traceId-spanId]` | 启动后任意请求，看控制台 |
| 代码读出 traceId | `TimeTool` 日志输出与方括号一致 |
| 能拆自动装配四段链 | 口述 0.5 表：环境后处理 / Brave 后端 / Observation 桥接 / 日志渲染 |
| 三条"假象"一分钟判别 | 照抄 0.6 命令串，能指出缺哪一段 |

下一关 [教程 14-TraceId全链路追踪/01-读懂族谱：traceId、spanId与span树]：把方括号里那串 16 进制**读透**——traceId/spanId/parentId 的族谱关系、W3C `traceparent` 报文格式、采样位怎么读、span 树怎么在脑中成像。

### 合上书自测

1. `tracer.currentSpan()` 在没有活跃 span 的线程上调用，返回什么？会抛异常吗？
2. `TraceContext` 三件套是哪三个方法？其中哪个的返回值可能为 `null`，什么时候？
3. Boot 4.1 里关联段挂在哪个配置键/占位符上？为什么只改 `logging.pattern.level` 不会再弄丢 traceId，而改 `logging.pattern.console` 会？
4. "traceId 是 Micrometer Tracing 的功能，不是 Spring AI 的"——两者各自负责什么？
5. Boot 4.1 让日志长出 traceId，哪两个依赖坐标缺一不可？只加 bridge、只加 boot 模块分别会发生什么？
6. 日志有 traceId、APM 里却搜不到 span——按 0.6 的顺序先查哪两个键？为什么采样率 0 不会让日志里的号消失？


**本系列实证基线**（全部来自本地仓库 javap，jar 版本：micrometer-tracing 1.7.0 / bridge-brave 1.7.0 / spring-boot-micrometer-tracing{,-brave} 4.1.0）：`Tracer.currentSpan()/nextSpan()/startScopedSpan(String)/withSpan(Span)`、`Span.context()/tag(String,String)/event(String)/error(Throwable)/end()`、`TraceContext.traceId()/spanId()/parentId()/sampled()` 均真实存在，签名一致。

**本篇新增实证**：`LogCorrelationEnvironmentPostProcessor` 及 `LogCorrelationPropertySource`（只写 `logging.expect-correlation-id`，值取 `management.tracing.export.enabled`）、`BraveAutoConfiguration.braveTracing(...)` 字节码 `.traceId128Bit(true)`、`NoopTracerAutoConfiguration`（`@ConditionalOnMissingBean(Tracer.class)` → `Tracer.NOOP`）、`LogbackLoggingSystem.getDefaultLogCorrelationPattern()` 返回 `%correlationId`、`CorrelationIdFormatter.DEFAULT = traceId(32),spanId(16)` 且以 `-` 连接（以上均 4.1.0 jar javap/配置元数据）；`logging.pattern.level` 与 `logging.pattern.console` 两种自定义的差异、`probability=0.0` 时日志仍有号、`consume=B3` 时 W3C 入站换新号、WebFlux 缺 `Hooks` 时 `currentSpan()=null`，均在 `/tmp` 最小 Boot 4.1 应用实跑验证（2026-10-24）。

## 变更史

- **2026-11-28 企业级应用场景补充**：新增 §0.9 企业级应用场景（15 行行业速查总表 + 6 个重点场景 × test173 自包含 demo 工程〔包根 test.test173，Boot 4.1 单工程零 LLM 零桩模型——traceId 长在 HTTP/日志层，工单三层全确定性内存逻辑：①客服/工单平台全链路定位入口——响应体回传 traceId + 三层同号日志 grep 证据链（实证：同一进程内多个 traceId 共享前 8 位 hex——brave 6.3.1 生成器细节，grep 取证须用完整 32 位号）+ 1 张时序图；②平台工程启动健康检查——ApplicationRunner 启动一行定性 + doctor 端点（依赖三类点名/身份比对/采样配置一次交出），no-bridge 变体实跑 Tracer$1 NOOP 病理（isNoopTracer=true、traceId=""、关联段定宽空白）+ 七字段判读表；③AI 中台网关接入联调——traceparent 已知号入站延续三重证据（traceId 同号 + parentId=头部 spanId + 日志同号）+ 不带头对照（新建根 span：parentId=null、spanId=traceId 后 16 位）；④采样概率成本验证——`--management.tracing.sampling.probability=0.0` 变体实跑 sampled=false 而号面/关联段照旧；⑤自定义 pattern 插槽回归——保留 `${LOG_CORRELATION_PATTERN:-}` 号在/不留整段消失两形态实跑 + bash 单引号防 `${...}` 提前展开的坑；⑥上线验收四步判别脚本化——dependency:tree/doctor/env 404 探测+beans/traceparent 入站四步预期输出原文 + 判读表〕；两次冷启动（端口 49654/49721）结构字段逐字一致、随机号各不同）；原 §0.9「本关交付与下一关」顺移 §0.10（篇内零 §0.9 自引；跨篇引用面 grep 全过——04/05/07/08/10 篇引 00 关 0.3/0.5/0.6、01 篇引 0.3/0.5、13 夹 06 篇引 §0.2-0.5、28/22 夹全篇级，全部在插入点前零受累）；**顺带实证精化 §0.6 第 1 行预存口径**：NOOP 场景 `currentSpan()` 返回非 null 的 NOOP span（`traceId()` 为空串）而非 null——`Tracer$1` 字节码（返回 `Span.NOOP`）+ /tmp no-bridge 实跑双证；铁律 0 新增实证：reactor-core 3.8.6 `reactor.core.publisher.Hooks.enableAutomaticContextPropagation`、Boot 4.1 配置元数据 `management.tracing.sampling.probability` 默认 0.1 / `management.tracing.propagation.consume` 默认 [W3C,B3,B3_MULTI]、`BraveAutoConfiguration` 全 Bean 面（braveTracing 六参/braveSampler/braveTracerBridge）、`ObservationAutoConfiguration` 在 spring-boot-micrometer-observation 4.1.0（actuator starter 传递引入）；全部 /tmp/test173 六轮实跑取证（A 健康形态 49654 / A2 二次冷启 49721 / B 采样 0.0 49686 / C 插槽保留 49696 / D 插槽丢失 49700 / E no-bridge 49711）；篇尾补建变更史（本篇原无）。
