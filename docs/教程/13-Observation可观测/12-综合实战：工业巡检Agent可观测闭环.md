# 综合实战：工业巡检 Agent 的可观测闭环

> **定位**：收尾总装配。把 00-11 的全部零件组装成一个贴近你工业目标的完整作品：**TimeTool + 流式输出 + RAG 知识库 + 四条观测出口 + 审计归档 + 前端时间线**，并给出向生产演进的架构路线（管控分离、多实例、合规留存）。本篇代码是"简约实现 + 工业级架构"的最终呈现，全部按 demo01 编程风格组织（`ChatConfig` 建 ChatClient、controller `@Autowired`、工具类不挂容器）。
>
> **前置阅读**：[教程 13-Observation可观测/00-最小闭环：Agent各阶段输出打印到控制台]~[11-深度整合：SpringAI2与Observation的完整结合面] 全部（11 关的整合面地图尤其要先看）。


## 12.1 业务设定：一条巡检指令的一生

> "现在几点？当前什么班次？结合手册给今天这个班次的交接记录写一段带时间戳的总结。"

Agent 能力：TimeTool（时间 + 班次两个方法）+ RAG 知识库（09 关接入的设备手册）+ 两轮以上 LLM 推理。工具面刻意精简——**观测面才是本系列的主角**：每一步都要"看得见、查得到、算得清"。

## 12.2 完整架构（本系列成果全景）

先看请求与 Agent 链路——WebFlux 进来、ChatClient 挂工具与 RAG：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    HTTP["接入层：WebFlux<br/>/chat /observe/stream /events"] --> CC["Agent 运行时：ChatClient<br/>TimeTool + RAG Advisor"]
    CC --> T0["TimeTool.getCurrentTime"]
    CC --> T1["TimeTool.getCurrentShift"]
```

再看观测管线——本系列的全部成果挂在 Registry 上：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    R["ObservationRegistry"] --> H1["TextPublisher"]
    R --> H2["AgentEventCollector<br/>→ SSE 前端时间线"]
    R --> H3["TokenCostHandler<br/>→ MeterRegistry/actuator 指标"]
    R --> H4["TracingHandler<br/>→ traceId/Zipkin"]
    R --> F["ToolAuditFilter<br/>审计标记/脱敏位"]
    R --> CV["ShiftChatModelConvention<br/>shift 标签"]
```

最后看治理去向——三类数据各归各的出口：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    H3b["TokenCostHandler"] --> G["指标治理<br/>/actuator/metrics（生产再接 Prometheus）"]
    H4b["TracingHandler"] --> Z["Zipkin<br/>链路检索"]
    H2b["AgentEventCollector"] --> A["审计归档<br/>(traceId+事件落存储)"]
    A --> FE["React 大屏<br/>EventSource"]
```

三张图合看就是本系列的成果全景：请求链路（第一张）上长出观测管线（第二张的六个挂件），管线产出的三类数据各流向指标/链路/审计出口（第三张）——闭环的"闭"就闭在每一类观测数据都有消费出口。

管控分离视角：左侧接入/Agent 属 Data Plane（高频执行），底部治理属 Control Plane（低频决策：采样率、脱敏规则、SLO 阈值、成本预算）——观测管线正是两者之间天然的"数据面"，这也是为什么它值得从最小 demo 就按对的架构搭（呼应 [教程 11-企业级架构主干/00-管控分离架构]）。

## 12.3 代码总装（本篇两处增量，其余复用 00-11 累积工程）

相对 09 关的累积工程，本篇做两处增强：**① `ChatConfig` 升级为 RAG 终版**（系统契约 + QuestionAnswerAdvisor 进默认配置，controller 彻底瘦身）；**② 新增审计归档 Handler**。流式接口、观测管线（Collector/Convention/Filter/TokenCost/ToolLatency/RAG Handler）全部原样复用。

**① `ChatConfig` 终版（完整文件 v4，RAG + 系统契约）**：

```java
// src/main/java/demo/demo01/config/ChatConfig.java（终版 v4）
package demo.demo01.config;

import demo.demo01.tool.TimeTool;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.vectorstore.QuestionAnswerAdvisor;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class ChatConfig {

    /** Agent 行为契约：写在默认配置里，所有入口共用（demo01 习惯：ChatClient 只在这里建） */
    private static final String SYSTEM_PROMPT = """
            你是工厂现场巡检与交接助手。规则：
            1. 结论需要时间戳时必须先调用 getCurrentTime 工具，禁止自己编造时间。
            2. 涉及班次/排班时调用 getCurrentShift 工具获取，不要凭时段猜测。
            3. 设备相关建议优先参考知识库检索到的手册内容，检索不到就明说。
            """;

    @Bean
    public TimeTool timeTool() {
        return new TimeTool();   // 01 关确立：@Bean 才能让 TimeTool 的 @Autowired registry 生效
    }

    // 09 关 SimpleVectorStore（或 pgvector 自动装配）——RAG 教学规划依赖
    @Bean
    public ChatClient chatClient(ChatClient.Builder builder, TimeTool timeTool, VectorStore vectorStore) {
        return builder
                .defaultTools(timeTool)
                .defaultSystem(SYSTEM_PROMPT)
                .defaultAdvisors(QuestionAnswerAdvisor.builder(vectorStore)
                        .searchRequest(SearchRequest.builder()
                                .topK(3)
                                .similarityThreshold(0.5)
                                .build())
                        .build())
                .build();
    }
}
```

**② `ChatController` 终版（完整文件 v6，纯注入零构建）**：

```java
// src/main/java/demo/demo01/controller/ChatController.java（终版 v6，ChatConfig v4 提供 client）
package demo.demo01.controller;

import demo.demo01.obs.AgentEvent;
import demo.demo01.obs.AgentEventCollector;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;

import java.util.List;

@RestController
@RequestMapping("/demo01")
public class ChatController {

    @Autowired
    private ChatClient client;               // ChatConfig 终版：TimeTool + 系统契约 + RAG Advisor

    @Autowired
    private AgentEventCollector eventCollector;

    @Autowired
    private ObservationRegistry registry;    // 手动埋"中断观测"用

    @GetMapping("/chat")
    public String chat(String prompt) {
        return client.prompt().user(prompt).call().content();
    }

    @GetMapping("/events")
    public List<AgentEvent> events() {
        return eventCollector.drain();
    }

    @GetMapping(value = "/observe/stream", produces = "text/event-stream")
    public Flux<ServerSentEvent<AgentEvent>> observeStream() {
        return eventCollector.stream()
                .map(e -> ServerSentEvent.<AgentEvent>builder(e).event("agent-event").build());
    }

    @GetMapping(value = "/chat/stream", produces = "text/event-stream")
    public Flux<ServerSentEvent<String>> chatStream(String prompt) {
        String reqId = String.valueOf(System.nanoTime());
        return doStream(prompt)
                .doOnCancel(() -> Observation
                        .createNotStarted("agent.stream.cancelled", Observation.Context::new, registry)
                        .highCardinalityKeyValue("stream.req", reqId)
                        .observe(() -> { }))
                .doOnError(e -> Observation
                        .createNotStarted("agent.stream.error", Observation.Context::new, registry)
                        .lowCardinalityKeyValue("phase", "stream")
                        .error(e)
                        .observe(() -> { }));
    }

    private Flux<ServerSentEvent<String>> doStream(String prompt) {
        return client.prompt()
                .user(prompt)
                .stream()
                .content()
                .map(token -> ServerSentEvent.<String>builder(token).event("delta").build())
                .concatWith(Flux.just(ServerSentEvent.<String>builder("[完成]").event("done").build()));
    }
}
```

**② 审计归档 Handler（完整文件）**：

```java
// src/main/java/demo/demo01/config/AuditArchiveHandler.java（完整文件）
package demo.demo01.config;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.tool.observation.ToolCallingObservationContext;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Slf4j
@Component
public class AuditArchiveHandler implements ObservationHandler<ToolCallingObservationContext> {

    @Autowired
    private Tracer tracer;   // demo01 习惯：字段注入（引入 06 关 tracing bridge 后自动装配）

    @Override
    public boolean supportsContext(Observation.Context ctx) {
        return ctx instanceof ToolCallingObservationContext;
    }

    @Override
    public void onStop(ToolCallingObservationContext ctx) {
        // demo：结构化日志即审计。生产：换 MQ/JDBC，带 traceId 落库（06 关 §6.6 决策 3）
        Span span = tracer.currentSpan();
        String traceId = span != null ? span.context().traceId() : "no-trace";
        log.info("AUDIT traceId={} tool={} args={} ok={}",
                traceId,
                ctx.getToolDefinition().name(),
                ctx.getToolCallArguments(),
                ctx.getError() == null);
    }
}
```

审计与事件流的区别：事件流给**实时看**（会过期、可截断），审计给**事后查**（不丢、带责任字段）——同一观测源、两种 SLA，所以分成两个 Handler 而不是一个带开关的。

**③ HITL 触发点（预留）**：将来加入高成本操作工具（如改排班、下发停机指令）时插入人工确认。完整 HITL 落点是 `ToolCallingManager`/`ToolCallback` 包装层（非 Advisor，CLAUDE.md 铁律），本篇不展开——观测已把"哪次调用该审批"的信号（工具名+参数+traceId）备齐，[教程 11-企业级架构主干/09-Human-in-the-Loop与审批流] 是正篇。

## 12.4 一次巡检的完整可观测旅程（结果预期）

```mermaid
sequenceDiagram
    participant U as 班组长(浏览器/Postman)
    participant S as 巡检Agent服务
    participant L as LLM
    participant FE as 观测大屏(SSE)
    U->>S: /chat 现在几点？什么班次？写交接总结
    S->>FE: CHAT_CLIENT/LLM事件(traceId=T)
    S->>L: 第1次推理(决策调时间与班次工具)
    S->>FE: TOOL事件×2(getCurrentTime/getCurrentShift)
    S->>L: 第2次推理(结合RAG手册与班次写总结)
    S-->>U: 交接总结(真实时间戳)
    Note over S,FE: 同 traceId 贯穿:前端时间线/日志/Zipkin/审计/指标
```

## 12.5 Postman 综合测试用例（验收清单）

| # | 用例 | 操作 | 验收现象（全部命中才算闭环） |
|---|---|---|---|
| 1 | 多方法工具巡检 | `GET /demo01/chat?prompt=现在几点？当前什么班次？给交接记录写一句总结` | 结论含真实时间戳 + 班次（工具返回，非编造） |
| 2 | 前端时间线 | 先订阅 `GET /demo01/observe/stream` 再发用例 1 | SSE 按序收到 ≥5 条事件（CHAT_CLIENT+2×LLM+TOOL(getCurrentTime)+TOOL(getCurrentShift)），同一 traceId |
| 3 | 链路完整性 | 用例 1 的 traceId 去查 | console 日志行、审计 AUDIT 行、Zipkin span 树三处同一 traceId |
| 4 | 班次标签合规 | 看 `gen_ai.client.operation` span 的 KeyValues | `shift` 取值仅 morning/afternoon/night 之一（低基数纪律落地） |
| 5 | 成本计量 | 调用前后各查一次 `GET /actuator/metrics/agent.token.cost` | `measurements` 的 TOTAL 增量 ≈ 2 次 LLM 调用 token 之和；`availableTags` 含 `type` 维度 |
| 6 | 错误韧性 | 临时让 `getCurrentShift` 抛异常再调 | 结论降级为"班次获取失败"；事件流出现 ERROR；指标照常；服务不崩 |
| 7 | 断线重连 | 中途断开 SSE 再重连 | replay 补发近期事件后继续实时 |

## 12.6 从 demo 到生产：演进路线（ADR 风格）

> **下一步（14 夹综合实战）**：本关总装的工程在 [教程 14-TraceId全链路追踪/10-综合实战：工业巡检Agent的traceId闭环] **原样续用**——四条观测出口（AgentEventCollector/TokenCostHandler/ShiftConvention/ToolAuditFilter）全部在线，那边把 **traceId 专线**并进同一条管线。是"同一个工程、两条观测专线"的递进，不是重搭。

| 演进 | 驱动需求 | 方案 | 取舍理由 |
|---|---|---|---|
| V1（本篇）单实例全内存 | 学习/POC | buffer + Sinks + 结构化日志审计 | 零外部依赖，架构契约已对齐生产 |
| V2 多实例 | 高可用 | 事件走 Redis Pub/Sub 聚合；审计走 MQ；traceId 落巡检/交接记录表 | Handler 不改，只换"广播通道"实现 |
| V3 合规留存 | 审计法规 | 事件+trace 全量入对象存储/时序库，保留期按合规（6 个月~2 年） | 观测数据本身成为合规证据链 |
| V4 治理闭环 | 成本/质量 | 接入 Prometheus+Grafana（只加 registry 依赖，业务代码零改动）；采样率与脱敏规则收敛到 Control Plane 配置中心；告警回驱动（如 token 超预算自动降级模型） | 呼应 [教程 10-React前端与AgenticUI/03-Agentic-UI设计]、[教程 13-Observation可观测/08-流式响应的观测：stream模式下的span闭合] |

## 12.7 系列总结：你带走了什么

| 能力 | 关卡 |
|---|---|
| 框架观测点全景 + 最小 console 闭环 | 00 |
| span 树/生命周期/基数纪律 | 01 |
| 五组件协作与扩展点选型 | 02 |
| 自定义 Handler 收集事件流 | 03 |
| Convention 注班次标签、Filter 收尾加工 | 04 |
| SSE 推前端时间线（断线重连） | 05 |
| traceId 全链路贯穿 + 日志定位 | 06 |
| Token 计量、SLO、基数熔断（零安装） | 07 |
| 流式响应观测（span 闭合/中断/部分结果） | 08 |
| Advisor 与 RAG 检索质量观测 | 09 |
| 观测代码测试 + 跨服务 trace 传播 | 10 |
| Spring AI 2.0 × Observation 整合面全景 | 11 |
| 总装 + 审计 + 生产演进 ADR（本篇） | 12 |

**给架构师的一句话**：Observation 的本质是"一源多消费者的观测总线"。你在 demo 里用十来个类搭出的管线，与生产十万 QPS 系统的差异只在消费者实现与存储介质——契约（Context/事件 DTO/低高基数纪律）从第一天就是同一套。这就是"代码简约、架构工业级"的完整含义。

> 交叉引用：[教程 11-企业级架构主干/03-全链路可观测性]、[教程 11-企业级架构主干/04-工具执行可观测与审计]、[教程 11-企业级架构主干/08-成本治理与Token计量]、[教程 15-架构师进阶/15-数据飞轮与持续改进]

## 12.8 适用场景与不适用场景

**✅ 适用场景**：

- 验收"看得见、查得到、算得清"的完整闭环——同 traceId 贯穿前端时间线/日志/Zipkin/审计/指标五处（12.5 七条用例全命中）；
- 从 demo 到生产的演进推演——V1 单实例全内存 → V2 多实例 → V3 合规留存 → V4 治理闭环，ADR 风格取舍有据；
- 审计与事件流双 SLA 设计——实时看（会过期、可截断）与事后查（不丢、带责任字段）分成两个 Handler，不是一个带开关的；
- HITL 的前置信号准备——工具名+参数+traceId 已备齐，审批信号齐了，落点留给 `ToolCallingManager`/`ToolCallback` 包装层；
- 管控分离的教学样板——观测管线作为 Data Plane（高频执行）与 Control Plane（低频决策）之间的天然数据面。

**❌ 不适用场景**：

- 多实例生产直接上 V1——Sinks/buffer 全进程内，需 Redis Pub/Sub 聚合事件 + MQ 落审计（V2）；
- 合规留存靠内存/日志凑合——事件+trace 需全量入对象存储/时序库，保留期按法规 6 个月~2 年（V3）；
- 把 HITL 塞进 Advisor——铁律：人工审批落点是 `ToolCallingManager`/`ToolCallback` 包装层，不是 Advisor；
- demo 简写直接出门——结构化日志审计、内存档案在故障态第一次翻车就是生产事故，按 12.6 演进路线升级再上量；
- 工具面继续膨胀——本系列工具刻意精简（TimeTool 两方法），观测面才是主角，加工具前先想观测成本。

**合上书自测**（先答再翻回对答案）：

1. 12.5 用例 3 的"三处同一 traceId"是哪三处？如果审计 AUDIT 行有 traceId 而 Zipkin 上查不到，先排查什么？（console 日志行 / 审计 AUDIT 行 / Zipkin span 树；先查是否手写 HTTP 客户端绕过了观测装饰——traceparent 没注入，即 10 篇手动注入场景）
2. 事件流 Handler 与审计 Handler 数据同源，为什么拆成两个而不是一个加开关？（SLA 不同：事件流给实时看（会过期、可截断），审计给事后查（不丢、带责任字段）——拆开后各自的存储介质可独立演进）
3. V1 → V2 多实例时 Handler 代码要改吗？（不改——只换"广播通道"实现：事件走 Redis Pub/Sub 聚合、审计走 MQ，Handler 契约不动）
4. HITL 的正确落点为什么不是 Advisor？本篇观测为它备齐了什么？（落点在 `ToolCallingManager`/`ToolCallback` 包装层（铁律）；观测备齐了"哪次调用该审批"的信号——工具名 + 参数 + traceId）
5. `agent.token.cost` 指标的增量怎么核对？（调用前后各查一次 `GET /actuator/metrics/agent.token.cost`，TOTAL 差值 ≈ 2 次 LLM 调用 token 之和，`availableTags` 含 `type` 维度）

## 12.9 架构师深水区 I：上线自检 12 问——把各关深水判据收拢成一张验收单

> 从本节起是给架构师的深水区增补（§12.9~12.11）——本篇是 13 夹收官，三节把各关深水区的新结论收拢进"巡检 Agent 上线"这一个视角。每问带正本锚点：答不出就回锚点重学那一段，不靠感觉放行。类比：这张单子是**飞行前检查单**——判据都是写好的实测结论，起飞前逐项打钩，不靠临场记忆。

先立本夹深水区的总索引（各关"通关主线之外"新增的实测结论都在哪，07 关的基数熔断在主线 §7.5、06/10/11 关的深化并入主线小节，均不设深水区）：

| 关 | 深水区位置 | 一句话核心 |
|---|---|---|
| 01 | §1.10-1.13 | span 树反查根因 / 一次观测多少钱 / 采样决策 / 生命周期边角 |
| 02 | §2.10-2.12 | 名单快照/标签覆盖/单程 Filter 三坑 + 全链异常矩阵（裸 Registry 零兜底） |
| 03 | §3.10-3.11 | 落账序≠发生序 / onStop 同步执行 / 单例串台 + 收集三形态的背压语义 |
| 04 | §4.10-4.13 | 低基数四问 / 脱敏双向代价与三层防线 / 开关管辖边界 / 事故反查 |
| 05 | §5.10-5.13 | 推送三档与保留窗口 / 事件取舍与合帧 / SSE 时间线三事故 |
| 08 | §8.1/§8.3 | 流式 usage 默认开与显式接管 / 终止三值分桶 / 孤儿 span 防法 |
| 09 | §9.10-9.13 | 离线指标与在线代理 / 归因分界 / 检索观测开销账与三盲区 |

**自检 12 问**（上线验收逐条打钩，任何一条"不知道"= 不放行）：

| # | 问 | 达标判据 | 正本 |
|---|---|---|---|
| 1 | Handler/Filter 的回调异常自吞了吗？ | 裸 Registry 零兜底（notify 无一处 try-catch，实测当场打挂请求）——每个回调体自吞异常 + 错误计数，让观测故障只降级为"少一条观测" | [教程 13-Observation可观测/02-组件交互：Registry、Handler、Convention、Filter协作 §2.11] |
| 2 | Handler 名单快照时机对吗？ | 快照在观测创建那刻定型——测试先建观测后挂 Handler = 回调 0 次；启动期埋点（ApplicationRunner）早于 Handler Bean 初始化 = 同样落空 | 同上 §2.10 坑① |
| 3 | Handler 里有慢 IO 吗？ | onStop 在请求线程同步执行——体内只允许取值+截断+accept()，任何 IO 挪异步侧 | [教程 13-Observation可观测/03-自定义Handler：收集Agent阶段事件流 §3.10] 坑② |
| 4 | 事件收集形态的丢失语义拍板了吗？ | 审计流不许丢（有界缓冲+溢出告警）、大屏可丢（bestEffort）、无界 buffer 是慢动作 OOM——每个消费者一种形态；"该不该记"由采样决策另行拍板 | 同上 §3.11 + [教程 13-Observation可观测/01-读懂输出：span树与观测生命周期 §1.12] |
| 5 | 每个低基数标签过四问了吗？ | 值域闭合/总数有上界/新值只在部署期出现/真要按它聚合告警——四问全过才准进 `getLowCardinalityKeyValues`；07 §7.5 熔断只是后置保险丝，别当代码评审 | [教程 13-Observation可观测/04-自定义Convention与Filter：工业标签与脱敏 §4.10] |
| 6 | 脱敏收口在 Filter 了吗？ | 配置开关管不到直接读字段的 Handler——脱敏必须 Filter 层一次改写；SSE/大屏按消费面登记进脱敏回归测试 | 同上 §4.11 + [教程 13-Observation可观测/10-观测测试与跨服务传播：TestObservationRegistry与trace透传 §10.1] |
| 7 | 流式 usage 的中断缺口有对账口径吗？ | 2.0.0 默认末块带 usage；显式 `streamOptions` 漏 `includeUsage` 即关；中断缺失 = 异常终止流数 × 完成流单流均价对账，禁止 Handler 伪造补平 | [教程 13-Observation可观测/08-流式响应的观测：stream模式下的span闭合 §8.1] |
| 8 | "流怎么死的"进低基数指标了吗？ | `doFinally` 的 SignalType 三值分桶（ON_COMPLETE/ON_ERROR/CANCEL）——事件补记回答"哪一次"，分桶指标回答"比例与趋势" | 同上 §8.3 |
| 9 | 孤儿 span 有告警且校准过基线吗？ | 只压流式流量时 `agent.tool.orphan` 仍增长 = Context 断链实锤；同步路径父链天生 null，不算数 | 同上 §8.3 |
| 10 | 检索归因分界定了吗？ | 命中=0 → 检索入口层；命中不相关 → 排序层；命中相关仍错 → 生成层——观测只裁到"相关不相关"，最终裁决在离线金标准集 | [教程 13-Observation可观测/09-Advisor与RAG观测：检索质量可观测 §9.10] |
| 11 | 观测自身的开销测过吗？ | 标签基数/span 体积/Handler 时延三维各有去处（本篇 §12.10 展开三向账）；预发压测看"新增序列数/请求量"，线性挂钩即红灯 | 同上 §9.11 + [教程 13-Observation可观测/04-自定义Convention与Filter：工业标签与脱敏 §4.12] 事故① |
| 12 | 时间线的落账序与续传语义写清了吗？ | 事件在 stop 那刻才落账（嵌套观测内层先停）——"请求边界"要么挂 onStart 要么接受垫底；断线续传按单调 id + 保留窗口承诺 | [教程 13-Observation可观测/03-自定义Handler：收集Agent阶段事件流 §3.10] 坑① + [教程 13-Observation可观测/05-前端展示：SSE推送观测时间线 §5.10] |

> **一问自查**：这 12 问里哪几问是"不改代码就发现不了"的？（1/2/7/9——异常自吞、快照时机、usage 接管、孤儿基线都不报错、不崩、全绿；这正是 13/10 §10.1 "观测代码必须有测试"的立论。）

## 12.10 架构师深水区 II：观测栈自身的开销账——内存、网络、存储三向

先立量级底盘（数字是**推演**不是实测——推演起点取自 12.5 用例的实证事件序列）：一次巡检（用例 1，带 RAG）按各关实证序列 = 1 ChatClient + 2 ChatModel + 2 Tool + 1 ADVISOR + 1 RETRIEVAL + 1 embedding（query 向量化，09 关）≈ **8 个观测/span**；千次巡检/日 ≈ **万级观测/日**。这笔账的重点不在 8 还是 12——在于**四个出口的分账方式不同**：

| 出口 | 记账方式 | 与观测次数的关系 |
|---|---|---|
| 指标（MeterRegistry） | 聚合（序列数 = 标签组合连乘） | **与次数无关**——千次巡检不涨序列只涨数值；它的风险是基数不是量（07 §7.5） |
| 事件流 buffer | 逐条（截断纪律下每条几百字节量级——以你环境 AgentEvent 实际序列化大小实测为准） | 线性涨，受 03 关 80/100 字符截断约束 |
| trace | 逐条 × 采样率 × 保留期 | 线性涨但被采样裁剪（01 §1.12） |
| 审计（结构化日志） | 逐条（每工具调用一行） | 线性涨，随日志滚动策略过期 |

三向各自的测量法（**给方法不编数字**）：

| 方向 | 构成 | 测量法（demo01 直接可跑） | 超限动作 |
|---|---|---|---|
| 内存 | buffer 事件 + sink replay 窗口 + MeterRegistry 序列 | `jcmd <pid> GC.class_histogram` 落盘后在输出里找 `AgentEvent`/`KeyValue` 行——看实例数与占堆比；序列数看 `/actuator/metrics` 各指标 availableTags 的组合数 | buffer 加上限变环形（03 §3.11 形态二）；序列超限回查标签四问（04 §4.10） |
| 网络 | SSE 帧 = 事件数 × 订阅者数（未合帧时） | 一次巡检期间 `curl -N` 把 `/demo01/observe/stream` 落到文件，再 `grep -c "^event:"` 该文件得"帧/次"，× 订阅者数 × 日巡检量 | 合帧 + 同类合并（05 §5.11），帧数降一个量级 |
| 存储 | 审计日志行 + trace span（采样后） | 审计对日志文件 `wc -l`；trace = 单 trace span 数（本工程 ≈8）× 平均 span 字节（从你的 tracing 后端查）× 日巡检量 × 采样率 × 保留天数 | 采样降档（01 §1.12）；审计按合规保留期归档（12.6 V3） |

类比：观测栈的开销账要像**家庭记账分三个口袋**（现金/刷卡/房贷扣款）——混成一笔总账永远不知道哪项在涨；三向分开记，谁爆了动谁的那条杠杆（合帧/采样/截断/保留期各管一向）。

> **一问自查**：老板问"观测系统一年帮我省了多少排查时间"，本节先逼你答另一半——"观测系统一年花我多少资源"。你的三向账现在拿得出手吗？拿不出手，先补测量再谈收益。

## 12.11 架构师深水区 III：单机到多实例——观测栈状态搬迁清单

12.6 的 V2 一行带过"事件走 Redis Pub/Sub、审计走 MQ"；深水区把这一行展开成**状态搬迁清单**。判据借用 [教程 08-SpringSecurity工程/11-生产部署与多实例 §3.5] 的状态三类（事实类共享 / 计数类共享且原子 / 验证类自持），逐件盘本工程观测栈的状态——类比：多实例改造像**搬家**，每件东西先判三类：必须进公共储藏室的、交给物业统一计费的、随身带不用办的：

| 状态 | 三类归属 | 单机形态 | 多实例动作 |
|---|---|---|---|
| 事件 buffer（ConcurrentHashMap 分组） | 事实类（事实数据，必须全局一致） | 进程内 Map | 外置 Redis/MQ——即 V2 的"事件走 Pub/Sub"；分组 key=traceId 天然跨实例 |
| Sinks 广播（replay 窗口） | 事实类 | 进程内 sink | 进程内 sink 只服务本实例订阅者；跨实例时间线 = 订阅 Pub/Sub 聚合流，或网关按会话粘住同实例 |
| Token 计量（MeterRegistry） | 计数类（共享且原子） | 本进程 registry | **应用内零改动**——每实例自报计数、聚合端（Prometheus）求和；在应用内"共享计数器"反而是反模式（02 §2.6 老话） |
| trace 上下文（traceId 分组） | 验证类自持（随请求走） | Context/scope | **零改动**——trace 上下文随请求传播（06 关桥接），天生多实例安全；跨服务传播见 10 §10.3 |
| 审计日志 | 事实类 | 本地日志文件 | 落 MQ/集中存储（V2 的"审计走 MQ"）——本地文件各实例各写各的，检索要按实例翻 |
| 采样率/脱敏规则/熔断阈值 | 配置事实 | yaml 写死 | 收敛 Control Plane 配置中心（V4）——各实例同刻生效，灰度按实例标签推 |

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TD
    S["观测栈的每一种状态"] --> Q{"它是什么类？"}
    Q -->|"事实类（数据/配置）"| M1["搬进公共设施<br/>Redis / MQ / 配置中心"]
    Q -->|"计数类（指标）"| M2["留在本实例自报<br/>聚合端求和"]
    Q -->|"自持类（trace 上下文）"| M3["零改动<br/>随请求走"]
    M1 --> W{"按消费 SLA 再分流"}
    W -->|"实时看"| W1["Pub/Sub 聚合流"]
    W -->|"事后查"| W2["MQ / 集中存储"]
```

一句话判据：**观测栈的多实例搬迁，搬的是"事实"（数据与配置），不搬"计数"（交给聚合端），不碰"自持"（随请求走）**——把计数器也往公共存储里搬，是这类改造最常见的过度设计。

> **一问自查**：V2 落地后，某用户的大屏有时看不到某台设备的事件——先查什么？（用户连接被负载均衡到了实例 A，事件在实例 B 产生——进程内 sink 的盲区，清单第 2 行：Pub/Sub 聚合或会话粘性。）
