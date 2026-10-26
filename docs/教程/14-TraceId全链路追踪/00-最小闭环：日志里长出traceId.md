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
| 1 | "两个依赖加了一个就够" | 代码能编译；启动时 `Tracer` 注入失败，或注入成功但 `currentSpan()` 永远 `null`、所有日志关联段为空 | `mvn dependency:tree -Dincludes=io.micrometer:micrometer-tracing-bridge-brave,org.springframework.boot:spring-boot-micrometer-tracing-brave`；再 `curl -s localhost:8080/actuator/beans \| grep -E 'braveTracer\|noopTracer'` | 两坐标补齐：bridge 提供实现、boot 模块提供装配。**只有 bridge** → 没有自动装配，容器里没有 `Tracer` Bean；**只有 boot 模块** → `NoopTracerAutoConfiguration` 补一个 `Tracer.NOOP`（javap 实证：`@ConditionalOnMissingBean(Tracer.class)` 返回 `Tracer.NOOP`），注入成功但一切都是空操作——这比启动失败更隐蔽 |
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

## 0.9 本关交付与下一关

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
