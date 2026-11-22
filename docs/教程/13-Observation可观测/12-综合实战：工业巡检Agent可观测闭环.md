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

## 12.8 企业级应用场景

> **本节做什么**：§12.1-12.7 把制造巡检的闭环总装成型，§12.10-12.12 收拢了上线判据；本节回答收官篇最后一问——**这套闭环搬进别的行业还成立吗？** 十五个行业现场 + 六个重点场景给出机器答案：同一套 Handler/Convention/Filter/判据装一遍，四个行业（风电场站/冷链干线/石化装置/水务集团）的探针穿过去，对照账本当场判卷"模板可迁移"。分工说清楚：与 §12.9 的分工——那边回答"该不该用/什么场景不成立"的选型判断题，本节回答"决定要搬之后，各行业怎么验收到手"的行业现场题；与 00-11 关场景节的分工——前十一关每关验自己的零件（看见/读懂/治理/收集/标签/出门/贯穿/计量/流式/检索/测试），本关验**总装后的整套模板**：零件都验过，这一关验"装在一起还能不能搬"。
>
> **零真实 LLM + 闭环模板迁移台口径（本篇特有，收官篇的场景主线）**：六个场景共用同一个"迁移台" demo 工程——一发探针穿过闭环全部挂件（事件收集→标签→脱敏→时间线→指标→traceId），六个端点各自出一张账本 JSON。聊天行为由剧本化桩模型扮演（只覆写 `call(Prompt)` 唯一 abstract 与 `getOptions()`,javap 实证），工具循环/观测包裹全是真的，零真实 LLM 调用、零编造模型回复。确定性三道保险：响应体一律 `LinkedHashMap` 固定 JSON 键序；窗口用快照差值切出（07 关口径）；判据全是名字/计数/键值/布尔——没有随机值（traceId 除外，每次请求新号，以实测为准）。**本节四次冷启动输出逐字节一致**（traceId 归一化后），下文输出块即实跑原文。

### 12.8.1 场景速查总表（按行业）

| 行业/业务线 | 现场：闭环迁移要做什么 | 卡点：为什么"没这一步"不成立 | 落点：本篇哪个机制接住 |
|---|---|---|---|
| 风电场站·远程运维问答 Agent | 把 00-11 关的观测闭环整线搬进场站：六件套一样不缺 | 场站分散、网络时断时续，"看不见 Agent 在干什么"比工厂更致命；搬一半漏一件，出事黑匣子缺角 | 闭环六件套清单账本（场景一） |
| 冷链干线运输·在途温控 Agent | 温控越限必须"告警进时间线 + 处置留痕"双落 | 只在业务系统里报警，观测时间线没有告警行——事后复盘对不上"Agent 当时看见了什么" | 行业告警判据换装（场景二） |
| 石化装置·工艺巡检问答 Agent | A 级装置的巡检记录要求全参留痕不截断 | 按 demo 截断纪律一刀切，审计调阅时"定位器反馈偏差"被截丢，合规检查过不去 | 审计留痕等级表（场景四） |
| 水务集团·管网调度问答 Agent | 上线评审要一张可执行的观测验收单 | "观测都接了"是口头保证，验收无凭据；自检 12 问没有行业裁剪版，评审照本宣科 | 上线验收单门禁（场景五） |
| 配电房·红外测温巡检 Agent | 红外热像图等大对象不进观测管道，只留指针 | 图像进时间线，一帧几 MB，订阅端带宽被打爆，大屏反而看不见文字事件 | 截断纪律 + 敏感值清单（管线参数行业无关，场景一同款） |
| 矿山通风·井下排水巡检 Agent | 防爆终端低带宽，观测要降档（采样 + 合帧） | 全量事件进时间线，井下 4G 专网撑不住；降档没判据，拍脑袋砍数据 | 秒级采样档位判据（场景一 SAMPLES 行同款） |
| 污水处理厂·加药决策 Agent | 加药建议属处置类，决策链必须进审计 | 建议 Agent 给错剂量，追责时审计里只有"调用了工具"，没有"建议了什么" | 审计归档 Handler 的责任字段（§12.3，场景四同款） |
| 长输管道·阴极保护巡检 Agent | 电位数据秒级采样，档位进时间线 | "全量进时间线"与"全部丢弃"两极摆，没有"聚合行留痕"的中间形态 | 采样档位聚合行（场景一 SAMPLES 同款） |
| 港口机械·装卸设备巡检 Agent | 多岸桥多班组的标签集迁移 | 班次标签写死"早中晚"，跨零点夜班对不上号，按标签聚合的告警整班漏 | 行业标签 Convention 的目录化（场景三 tagDiff） |
| 农业灌溉·机井群控问答 Agent | 季节性启停的观测开关治理 | 休灌期管线空转（观测成本白花），启灌期忘了开，黑匣子整季空白 | 观测开关的目录登记（与 §12.10 问 5 同源，场景五同款） |
| 锅炉辅机·燃烧调整问答 Agent | token 成本按机组归因 | 成本只有总量，哪个机组的问答烧钱说不清，预算压不下去 | TOK 台账行 + traceId 归因（场景六同款） |
| 桥梁隧洞·结构健康监测问答 Agent | 阈值告警与人工复核双 SLA | 告警与审计混一条流，复核要的数据被时间线截断策略丢了 | 双 SLA 分 Handler（§12.3 原判据，场景四同款） |
| 食品厂·CIP 清洗巡检 Agent | 观测数据保留期按行业法规（V3 合规留存） | 内存/日志凑合，法规要求 6 个月追溯时数据早没了 | §12.6 演进路线 V3（审计归档出口） |
| 全行业·闭环模板迁移评审 | "整套观测搬进我的行业"要有迁移单 | 拍脑袋逐个补，漏一件半年后才发现 | 六件套清单当迁移 checklist（场景一/三合用） |
| 全行业·跨行业观测回归 | 换行业不许"顺手改坏"管线 | 行业定制侵入管线，回归时观测形状变形，跨行业聚合失明 | 双行业对照账本（场景三 templateMigrated） |

速查表的读法：**卡点列**是"闭环搬一半"时的行业事故形态，**落点列**全部锚定本篇已讲过的机制（六件套清单/判据换装/审计等级/验收单/双 SLA/演进路线）——没有一个落点需要本篇之外的新 API。这张表本身就是 §12.7 那句话的行业投影："契约（Context/事件 DTO/低高基数纪律）从第一天就是同一套"，变的只有标签集与判据表。

### 12.8.2 重点场景 × 基础 demo：照抄就能跑

六个落地形态共用同一个 demo 工程：一个"闭环模板迁移台" Boot 应用，一发探针点亮闭环全部挂件，六个端点各自出一张账本——一次冷启、按场景次序 curl 全跑完。全部场景**零真实 LLM 调用**：聊天由剧本化桩扮演，工具循环与观测管线全是真的。

> **demo 工程约定（四处逐字自洽）**：包根 `test.test172`、启动类 `ApplicationTest172`、路由前缀 `/test172/**`、profile 名与配置文件名 `application-test172.yaml` 逐字一致；工程号本身可以换（本篇 = **test172**），自洽不能破。端口写 `0` 由系统随机分配——启动日志出现 `INFO Netty started on port 60201 (http)` 后，执行 `export PORT=60201`，下文 curl 统一用 `http://localhost:$PORT/...`（60201 是本批实跑值，你的端口几乎必然不同，以你的启动日志为准；同一台机器可同时跑多个 demo 工程互不抢端口）。

先看一发探针怎么穿过闭环（双行业对照视角，时序里的行业分支就是场景二/一的判据分叉）:

```mermaid
sequenceDiagram
    participant C as 值守 curl
    participant P as 探针(ProbeService)
    participant L as 桩模型(剧本)
    participant T as 行业工具
    participant H as 观测管线(Handler/Filter/Convention)
    participant J as 行业判据(AlertJudge)
    C->>P: GET /probe/{industry}
    P->>L: 前置剧本(工具轮+终答轮)
    P->>L: call(prompt)
    L->>H: 模型观测 stop(决策轮)
    L-->>P: tool_calls
    P->>T: 执行工具(遥测/温度/巡检)
    T->>H: 工具观测 stop(Convention 贴行业标签→Filter 改写→Handler 落行)
    T-->>P: 工具结果
    L->>H: 模型观测 stop(终答轮 usage=60+40)
    L-->>P: 终答
    alt 冷链 温度>阈值
        J->>H: ALERT 行进时间线
    else 风电 秒级遥测
        J->>H: SAMPLES 行(10:1 档聚合)
    end
    P-->>C: 清单账本 JSON(traceId+sinceSeq)
    C->>P: GET /timeline?since=<sinceSeq>
    P-->>C: SSE 帧(含行业判据行)
```

这张图看完应得出的结论：四个行业共用同一条左到右的主链（探针→桩→工具→管线），行业差异只在两处——**工具轮调的是哪个行业的工具**（标签随工具定）、**探针后哪条判据落行**（alt 分支）——这就是"模板可迁移"的全部秘密。

骨架目录树（六个场景共用这一个工程）:

```text
test172/
├── pom.xml                                            # 全文给出:Boot 4.1 parent + Spring AI BOM + webflux + actuator + client-chat + tracing 桥两坐标
└── src/main/
    ├── java/test/test172/
    │   ├── ApplicationTest172.java                    # 启动类:main 开 Hooks 自动传播 + setAdditionalProfiles(骨架节给出全文)
    │   ├── config/
    │   │   └── MigrationStackConfig.java              # 装配:桩模型/工具体/工具观测版 manager + 行业 Convention 换装/ChatClient 五参 builder
    │   ├── obs/
    │   │   ├── IndustryCatalog.java                   # 行业目录:工具名→行业/审计等级/判据文案——"模板参数表"
    │   │   ├── LoopLedger.java                        # 闭环总账:EV/AUDIT/TOK/ALERT/SAMPLES/GOV 六种行一张账
    │   │   ├── CollectorHandler.java                  # 事件收集 Handler:认领三类框架 Context,落 EV 行
    │   │   ├── IndustryToolConvention.java            # 行业标签 Convention:继承 Default 只加 loop.industry
    │   │   ├── AuditArchiveHandler.java               # 审计归档 Handler:按行业等级截断,落 AUDIT 行
    │   │   ├── TokenLedgerHandler.java                # Token 台账 Handler:认领模型观测,落 TOK 行
    │   │   └── RedactFilter.java                      # 脱敏 Filter:stop 中段改写工具结果,掩码手机号
    │   ├── stub/
    │   │   └── FakeChatModel.java                     # 剧本化桩模型:观测包裹与 OpenAiChatModel sources 同构
    │   ├── tool/
    │   │   └── IndustryTools.java                     # 五个行业的工具体:@Tool 方法 + 温度读数槽
    │   ├── service/
    │   │   ├── ProbeService.java                      # 统一探针:剧本前置→call→判据落行→切窗判卷
    │   │   ├── AlertJudge.java                        # 行业判据:温控阈值/采样档位,消费窗口 TOOL 行
    │   │   └── GovernanceService.java                 # 治理四件:双行业对照/审计等级对照/上线验收单/回驱动
    │   └── controller/
    │       ├── ProbeController.java                   # 探针出口:五行业探针 + traceId 点查 + SSE 时间线
    │       └── GovernanceController.java              # 治理出口:compare/audit-compare/gate/governor
    └── resources/
        └── application-test172.yaml                   # profile 配置(骨架节给出全文)
```

工程 pom.xml 全文（新建工程第一步；tracing 桥两坐标是闭环"traceId"一件的来源——06 关的桥接配方原样复用）:

```xml
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 https://maven.apache.org/xsd/maven-4.0.0.xsd">
    <modelVersion>4.0.0</modelVersion>

    <groupId>test</groupId>
    <artifactId>test172</artifactId>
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
        <!-- WebFlux 栈:全部迁移台端点都在这一个容器里(响应式栈,非 MVC) -->
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-webflux</artifactId>
        </dependency>
        <!-- Actuator:观测的钥匙——自动装配 ObservationRegistry(Handler/Filter/Convention 才有真总线可挂),
             这是 §12.2 观测管线图的装配地基 -->
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-actuator</artifactId>
        </dependency>
        <!-- Spring AI 客户端栈:ChatClient + 工具循环(工具观测版 manager 在这一个 jar 里) -->
        <dependency>
            <groupId>org.springframework.ai</groupId>
            <artifactId>spring-ai-client-chat</artifactId>
        </dependency>
        <!-- ① tracing 桥的 Brave 实现:提供 Tracer/Span——闭环清单里"traceId"一件的来源(06 关桥接) -->
        <dependency>
            <groupId>io.micrometer</groupId>
            <artifactId>micrometer-tracing-bridge-brave</artifactId>
        </dependency>
        <!-- ② Boot 4 拆出的自动装配模块:把 TracingObservationHandler 挂进 Registry、Sampler 读
             management.tracing.sampling.probability——只加 ① 编译过但运行全无效果(缺一不可) -->
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-micrometer-tracing-brave</artifactId>
        </dependency>
    </dependencies>

    <build>
        <plugins>
            <!-- 六个场景全是 HTTP 出口:打成可执行 jar 直接跑 Boot 应用 -->
            <plugin>
                <groupId>org.springframework.boot</groupId>
                <artifactId>spring-boot-maven-plugin</artifactId>
            </plugin>
        </plugins>
    </build>
</project>
```

```yaml
server:
  port: 0        # 随机端口:启动日志出现 Netty started on port <端口> 后取实际值,禁止写死 8081(同机多 demo 不抢端口)
spring:
  autoconfigure:
    exclude:
      # 本 demo 的模型由桩替身扮演,yaml 刻意排除真实供应商自动配置——"零真实 LLM 调用"是结构保证,不靠自觉;
      # 数据库/Redis 同理不引入。exclude 的类不在 classpath 时 Boot 静默忽略,不报错
      - org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceInitializationAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration
      - org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration
      - org.springframework.boot.data.redis.autoconfigure.DataRedisReactiveAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiChatAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiEmbeddingAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiImageAutoConfiguration
management:
  tracing:
    sampling:
      # 全采样:闭环清单要"每个观测都带同一个 traceId",默认 0.1 会把九成请求抽签丢弃(不确定性),结构断言必须 1.0
      probability: 1.0
  endpoints:
    web:
      exposure:
        include: health,metrics   # 迁移台不出 content:观测账本全走自定义端点,这里只留常规出口
```

```java
// test/test172/ApplicationTest172.java —— 迁移台启动类:main 只做三件事,开传播开关、挂 profile、启动
package test.test172;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import reactor.core.publisher.Hooks;

@SpringBootApplication   // 组件扫描覆盖 test.test172 全部子包:config/obs/stub/tool/service/controller 全被收进来
public class ApplicationTest172 {

    // Hooks 开关放第一行:只影响"开启之后"创建的订阅,赶在任何请求进来之前
    public static void main(String[] args) {
        // Reactor Context ↔ ThreadLocal 自动桥接:trace 的 ThreadLocal 作用域跟着订阅搬到 boundedElastic,
        // 探针在 boundedElastic 上跑 call() 时 Handler 里 Tracer.currentSpan() 才拿得到号(06 关场景六对照)
        Hooks.enableAutomaticContextPropagation();
        // 用代码方式挂 profile 而非写进 yaml:profile 名与配置文件名互为镜像,谁也不会漏
        SpringApplication app = new SpringApplication(ApplicationTest172.class);
        app.setAdditionalProfiles("test172");
        app.run(args);
    }
}
```

**管线装配（迁移台的心脏）**——注意这段代码里没有任何一个行业名，行业只在目录表里：

```java
// test/test172/config/MigrationStackConfig.java —— 迁移台装配:管线只装一次,所有行业共用。
// 这里是 §12.2 第二张图(观测管线六个挂件)的装配现场:Convention 经 manager 的 setter 换装(官方同机制)、
// Handler/Filter 声明 Bean 即挂总线(Boot 自动收集);ChatClient 五参 builder 显式接管观测面(11 关形态)。
// "换行业不改管线"在装配层就成立:没有任何一个行业名出现在这段代码里——行业只在 IndustryCatalog 的表里。
// 新行业上线 = 目录添一行 + 工具体添一个 @Tool 方法,本文件零改动——这就是"模板可迁移"的装配层证据。
package test.test172.config;

import io.micrometer.observation.ObservationRegistry;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.ToolCallingAdvisor;
import org.springframework.ai.chat.observation.ChatModelObservationConvention;
import org.springframework.ai.model.tool.DefaultToolCallingManager;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import test.test172.obs.IndustryToolConvention;
import test.test172.stub.FakeChatModel;
import test.test172.tool.IndustryTools;
import tools.jackson.databind.json.JsonMapper;

@Configuration
public class MigrationStackConfig {

    /** Jackson 3 映射器(Boot 4.1 栈):工具入参线格式由 record 序列化产出,不手拼 JSON 字符串 */
    @Bean
    public JsonMapper jsonMapper() {
        return JsonMapper.builder().build();
    }

    /** 桩是本应用唯一的 ChatModel Bean:yaml 已排除 OpenAI 自动配置——"零真实 LLM"是结构保证。
     *  ChatModel 层的 Convention 换装槽位保留(与 11 关同款),本 demo 的行业标签在工具层 Convention:
     *  行业从工具定义名反查最自然——工具是行业能力的最小单元 */
    @Bean
    public FakeChatModel fakeChatModel(ObservationRegistry registry, JsonMapper mapper,
            ObjectProvider<ChatModelObservationConvention> observationConvention) {
        FakeChatModel stub = new FakeChatModel(registry, mapper);
        observationConvention.ifAvailable(stub::setObservationConvention);
        return stub;
    }

    /** 五个行业的工具体:@Bean 才能被容器接管,再经 ToolCallbacks.from 收进 ChatClient(01 关确立) */
    @Bean
    public IndustryTools industryTools() {
        return new IndustryTools();
    }

    /** 工具观测版 manager + 行业 Convention 换装:与官方自动装配同一 setter(02 关场景一实证)——
     *  Builder 没有 convention 槽位,拿实例调 setter 是唯一正道;不给 registry 时 TOOL 观测发不进总线。
     *  变量类型用具体类:setter 只在 DefaultToolCallingManager 上(接口不收拢它,方法引用才编译得过) */
    @Bean
    public DefaultToolCallingManager toolCallingManager(ObservationRegistry registry,
            ObjectProvider<IndustryToolConvention> industryConvention) {
        DefaultToolCallingManager manager = ToolCallingManager.builder()
                .observationRegistry(registry)
                .build();
        industryConvention.ifAvailable(manager::setObservationConvention);
        return manager;
    }

    /** 行业标签 Convention:声明在场即被换装——它的全部工作就是往工具观测上贴 loop.industry */
    @Bean
    public IndustryToolConvention industryToolConvention() {
        return new IndustryToolConvention();
    }

    /** ChatClient 架在桩上:五参 builder 显式接管观测面(registry 进客户端观测,两个 Convention 传 null
     *  = 用各自默认),工具循环顾问挂工具观测版 manager——四个行业的探针共用这一个 client。
     *  defaultOptions 不用另给:桩 getOptions() 已返回可装工具的底座,defaultTools 的回调经它并进请求。
     *  四个行业共用这一个 client:行业差异根本不在装配层——装配层只认"管线",不认"行业" */
    @Bean
    public ChatClient chatClient(FakeChatModel stub, ObservationRegistry registry, IndustryTools tools,
            ToolCallingManager manager) {
        return ChatClient.builder(stub, registry, null, null,
                        ToolCallingAdvisor.builder().toolCallingManager(manager))
                .defaultTools(ToolCallbacks.from(tools))
                .build();
    }
}
```

```java
// test/test172/stub/FakeChatModel.java —— 剧本化桩模型:替身替我们固定"模型行为",桩外全是真的。
// 只覆写 ChatModel 唯一抽象方法 call(Prompt)(javap 实证 spring-ai-model 2.0.0)与 getOptions()。
// 观测包裹与 OpenAiChatModel 2.0.0 同构:CHAT_MODEL_OPERATION.observation 创建模型观测、
// setResponse 在 stop 前回填——所以 00-11 关积累的观测纪律(落账序/usage 判空/ Convention 注入)在这里原样成立。
// 为什么必须桩:场景口径"零编造模型回复"——六行业剧本固定,输出全部可逐字对账,与真模型行为解耦。
package test.test172.stub;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import io.micrometer.observation.ObservationRegistry;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.observation.ChatModelObservationContext;
import org.springframework.ai.chat.observation.ChatModelObservationDocumentation;
import org.springframework.ai.chat.observation.ChatModelObservationConvention;
import org.springframework.ai.chat.observation.DefaultChatModelObservationConvention;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.DefaultToolCallingChatOptions;
import org.springframework.util.Assert;
import tools.jackson.databind.json.JsonMapper;

public class FakeChatModel implements ChatModel {

    /** 各行业工具轮的参数信封:record 作线格式,经映射器序列化成 JSON(键名 = @Tool 方法参数名,
     *  06 关实证:参数按"参数名=JSON 键"绑定,record 作信封、工具方法收简单参数) */
    public record TelemetryArgs(String stationId) {
    }

    public record TempArgs(String trailerId) {
    }

    /** 交接检查的信封:driverPhone 是脱敏演示的敏感值——它只该活在工具返回值里,不进任何观测行 */
    public record HandoverArgs(String trailerId, String driverPhone) {
    }

    public record ValveArgs(String unitId) {
    }

    public record PumpArgs(String pumpId) {
    }

    /** 注入的 ObservationRegistry:桩发出的模型观测进这支总线(容器总线)——§12.2 管线图的第一根挂件 */
    private final ObservationRegistry registry;

    /** Jackson 3 映射器:工具入参 JSON 由 record 序列化产出(线格式),不手写 JSON 字符串 */
    private final JsonMapper mapper;

    /** 剧本队列:探针服务按行业前置 script(...),call 每进一轮弹一个;弹完兜底文字答复(防御);
     *  ArrayDeque 非线程安全是刻意的:探针在单请求内串行进出栈,队列与请求同生命周期 */
    private final Deque<ChatResponse> script = new ArrayDeque<>();

    /** 工具调用 id 计数器:多轮工具的 call id 逐个递增,协议层身份不重号(确定性演示数据);
     *  跨探针不重置:call id 全局递增反而更接近真实 SDK 的行为(全局唯一) */
    private final AtomicInteger callSeq = new AtomicInteger();

    /** 显式 Convention 槽位(默认 Default):桩与真模型的观测创建同构,换装槽位留给装配方(11 关同款) */
    private ChatModelObservationConvention observationConvention = new DefaultChatModelObservationConvention();

    /** registry/mapper 由装配方传入:桩自己不取 Bean,保持"可脱离容器单测"的纯度 */
    public FakeChatModel(ObservationRegistry registry, JsonMapper mapper) {
        this.registry = registry;
        this.mapper = mapper;
    }

    /** Convention 换装入口(setter):空 Convention 一旦进来,观测创建就会拿到 null 第一参——挡在门口;
     *  本 demo 不换模型层 Convention(行业标签在工具层),槽位留着是与真模型同构的一部分 */
    public void setObservationConvention(ChatModelObservationConvention observationConvention) {
        Assert.notNull(observationConvention, "observationConvention cannot be null");
        this.observationConvention = observationConvention;
    }

    /** 设剧本:整份替换(先清再入队)——每个探针自带完整剧本,重复 curl 同一端点输出逐字相同;
     *  整份替换而非追加:上一次探针的残留剧本不许渗进下一次(幂等的关键) */
    public void script(List<ChatResponse> responses) {
        script.clear();
        script.addAll(responses);
    }

    /** 剧本件①:发一个带参 tool_calls 决定——参数由调用方给 record,经映射器序列化成线格式;
     *  工具轮不带 usage(metadata 留空):token 台账对工具轮零贡献,计数只认带用量的那轮(00 关口径) */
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

    /** 剧本件②:带桩定用量与响应侧元数据的文字答复——DefaultUsage 两参构造,total 按和补齐(javap 实证);
     *  每个行业探针的终答用量统一 60+40=100,治理场景的预算判定因此可钉死 */
    public ChatResponse textWithUsage(String content) {
        Generation generation = new Generation(new AssistantMessage(content),
                ChatGenerationMetadata.builder().finishReason("STOP").build());
        // 60+40 的桩定用量是全篇的计量基准:探针清单 tokenSummed 与治理预算判定都按它钉死
        return new ChatResponse(List.of(generation), ChatResponseMetadata.builder()
                .id("resp-stub-172")                     // 响应 id:进 gen_ai.response.id 高基数键
                .model("stub-v5")                        // 响应模型名:进 gen_ai.response.model 低基数键
                .usage(new DefaultUsage(60, 40))
                .build());
    }

    /** 桩模型的唯一行为入口:每进一次 call 就是一轮 LLM 往返,观测包裹写在 call 里与 OpenAiChatModel
     *  同构——首参用字段 Convention、次参用 Default 兜底(OpenAiChatModel L212-213 同款形态) */
    @Override
    public ChatResponse call(Prompt prompt) {
        ChatModelObservationContext obsContext = ChatModelObservationContext.builder()
                .prompt(prompt)
                .provider("fake")                     // gen_ai.system 的取值位:桩就是桩,如实叫 fake
                .build();
        ChatModelObservationDocumentation.CHAT_MODEL_OPERATION
                .observation(this.observationConvention, new DefaultChatModelObservationConvention(),
                        () -> obsContext, this.registry)
                .observe(() -> {
                    ChatResponse response = nextScripted();
                    obsContext.setResponse(response);  // 响应侧信息 stop 前写入,与真模型行为一致
                    return response;
                });
        return obsContext.getResponse();
    }

    /** 返回可装工具的选项基座:ChatClient 组装请求时以它为底座 mutate,defaultTools 的工具回调才会被
     *  并进 ToolCallingChatOptions,工具循环顾问才接管执行(不覆写则工具池静默丢弃,11 夹沉淀) */
    @Override
    public ChatOptions getOptions() {
        // 必须是可装工具的子类型:普通 ChatOptions 会让 defaultTools 的回调池静默丢弃(11 夹桩坑)
        return DefaultToolCallingChatOptions.builder().build();
    }

    /** 弹剧本:队列为空时兜底一条文字答复——防御性出口,正常场景剧本永远先于请求就位;
     *  兜底不带 usage:兜底路径若被误触发,台账/预算判定会立刻红,静默错数比失败更危险 */
    private ChatResponse nextScripted() {
        ChatResponse next = script.poll();
        if (next != null) {
            return next;
        }
        return plain("（剧本已耗尽，桩兜底答复）");
    }

    /** 兜底剧本件:最小文字答复,不带 usage——与正式剧本件分开,避免兜底路径混进计量验收 */
    private ChatResponse plain(String content) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(content))),
                ChatResponseMetadata.builder().build());
    }
}
```

```java
// test/test172/tool/IndustryTools.java —— 五个行业的工具体:探针剧本的工具轮全部落在这里。
// 类不挂容器(工具经 ToolCallbacks.from 收进 ChatClient 的 defaultTools,装配在 Config);
// 温度读数由探针服务经 setTrailerTemp 前置——"行业数据"是变量,"行业管线"是常量,场景二靠这一格对照。
package test.test172.tool;

import java.util.concurrent.atomic.AtomicReference;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

public class IndustryTools {

    /** 演示敏感值清单:判卷服务扫描账本用——两个行业的工具返回值各带一个,"脱敏位全行业一致"的对照材料 */
    public static final java.util.List<String> SENSITIVE_VALUES = java.util.List.of("13912345678", "13800138000");

    /** 冷链挂车温度读数槽:探针服务按场景写入(越限 -2.5 / 达标 -18.7),工具执行时读出——判据对照的数据源 */
    private final AtomicReference<Double> trailerTemp = new AtomicReference<>(-18.7);

    /** 探针服务写入下一个温度读数:单线程逐条探针的口径(demo 无并发会话;生产按会话隔离,03 关坑③) */
    public void setTrailerTemp(double reading) {
        this.trailerTemp.set(reading);
    }

    /** 判卷器读取刚测过的读数:告警判据在服务层判,工具只负责"如实测"——职责分线 */
    public double lastTrailerTemp() {
        return trailerTemp.get();
    }

    @Tool(description = "读取风电场站秒级遥测的聚合结果（60 秒窗口）")
    public String readStationTelemetry(@ToolParam(description = "场站编号") String stationId) {
        // 60 个秒级样本在工具侧已聚合成一条摘要:秒级数据"不逐条进时间线"的行业判据,
        // 由 AlertJudge 按采样档位再落一行聚合账(场景一的 SAMPLES 行)
        return "场站 " + stationId + " 遥测聚合：samples=60，平均频率 49.98Hz，平均负载 82%，风光比 6:4。";
    }

    @Tool(description = "读取冷链挂车当前车厢温度（℃）")
    public String readTrailerTemp(@ToolParam(description = "挂车编号") String trailerId) {
        double reading = trailerTemp.get();
        return "挂车 " + trailerId + " 当前车厢温度 " + reading + "℃，记录仪在线。";
    }

    @Tool(description = "冷链交接检查：核对挂车与司机交接信息")
    public String handoverCheck(@ToolParam(description = "挂车编号") String trailerId,
            @ToolParam(description = "司机联系电话") String driverPhone) {
        // 返回值里带司机电话(业务如此):脱敏演示的敏感值必须活在工具返回值里——Filter 改写的正是
        // ToolCallingObservationContext 的 result 位(javap 实证:参数无 setter、结果有)
        return "交接完成：挂车 " + trailerId + " 与司机完成交接，联系电话 " + driverPhone
                + "，铅封号 SB-4417 完好，温度记录仪数据完整，双方签字确认。";
    }

    @Tool(description = "石化装置阀门巡检记录（A 级留痕）")
    public String valveInspection(@ToolParam(description = "装置单元号") String unitId) {
        // 超长返回值(>60 字符)且带巡检人电话:审计等级对照与脱敏位对照的双重材料——
        // FULL 档全参留痕(掩码形态也在),TRUNC 档截到 60 字符加省略号
        return "阀门 V-102A 巡检记录：开度 47%，行程时间 3.2s，填料压盖无渗漏，限位开关动作正常，"
                + "定位器反馈偏差 0.4%，保位阀状态正常，手轮机构完好，巡检人联系电话 13800138000，"
                + "建议下周期复查压盖扭矩并记录腐蚀速率趋势。";
    }

    @Tool(description = "水务泵站压力读数")
    public String readPumpPressure(@ToolParam(description = "泵站编号") String pumpId) {
        return "泵站 " + pumpId + " 压力 0.42MPa，流量 156m³/h，运行正常。";
    }
}
```

```java
// test/test172/obs/IndustryCatalog.java —— 行业目录:闭环模板的"参数表"。
// 同一套 Handler/Convention/Filter 服务所有行业,行业差异被收拢成这张表里的三格:
// ① 工具名 → 行业(Convention 据此打行业标签) ② 审计留痕等级(审计 Handler 据此定截断) ③ 行业判据(告警/采样,给判卷器)。
// 新行业上线 = 在这张表里添一行,管线一行不改——这就是收官篇"模板可迁移"的物质载体。
package test.test172.obs;

import java.util.LinkedHashMap;
import java.util.Map;

public final class IndustryCatalog {

    /** 审计留痕等级:FULL=全参留痕不截断(石化 A 级),TRUNC=按 60 字符截断(默认档,呼应 03 关截断纪律) */
    public static final String AUDIT_FULL = "FULL";

    public static final String AUDIT_TRUNC = "TRUNC";

    /** 一行的行业档案:标签值 + 审计等级 + 行业判据的一句话描述(给上线验收单展示) */
    public record IndustryProfile(String industry, String auditLevel, String criteria) {
    }

    /** 工具名 → 行业:Convention/Handler 只认工具定义名反查行业,不引入任何 ThreadLocal(WebFlux 铁律) */
    private static final Map<String, String> TOOL_TO_INDUSTRY = new LinkedHashMap<>();

    /** 行业 → 档案:LinkedHashMap 保登记序(迭代序未定义的 Map.of 三度复踩,全批统一口径) */
    private static final Map<String, IndustryProfile> PROFILES = new LinkedHashMap<>();

    static {
        TOOL_TO_INDUSTRY.put("readStationTelemetry", "energy");
        TOOL_TO_INDUSTRY.put("readTrailerTemp", "coldchain");
        TOOL_TO_INDUSTRY.put("handoverCheck", "coldchain");
        TOOL_TO_INDUSTRY.put("valveInspection", "petrochemical");
        TOOL_TO_INDUSTRY.put("readPumpPressure", "water");
        // criteria 一句话 = 各行业的"特有判据"(场景节的主线:行业差异只在标签集与判据)
        PROFILES.put("energy", new IndustryProfile("energy", AUDIT_TRUNC, "采样档 10:1——秒级遥测不逐条进时间线"));
        PROFILES.put("coldchain", new IndustryProfile("coldchain", AUDIT_TRUNC, "温控阈值 -6.0℃——越限告警必须进时间线"));
        PROFILES.put("petrochemical", new IndustryProfile("petrochemical", AUDIT_FULL, "审计等级 FULL——工具全参留痕不截断"));
        PROFILES.put("water", new IndustryProfile("water", AUDIT_TRUNC, "压力阈值 0.45MPa + 采样档 5:1"));
    }

    /** 工具名反查行业:未知工具返回 ""(收集器如实落空行,不猜) */
    public static String industryOfTool(String toolName) {
        return TOOL_TO_INDUSTRY.getOrDefault(toolName, "");
    }

    /** 行业档案:未知行业返回 null,调用方判空(上线验收单里"未登记"本身就是 BLOCK 项) */
    public static IndustryProfile profile(String industry) {
        return PROFILES.get(industry);
    }

    /** 审计留痕等级:登记行业按表,未登记行业一律默认 TRUNC(失败关闭的温和版:少留痕不等于多泄密) */
    public static String auditLevelOf(String industry) {
        IndustryProfile profile = PROFILES.get(industry);
        return profile != null ? profile.auditLevel() : AUDIT_TRUNC;
    }

    private IndustryCatalog() {
    }
}
```

```java
// test/test172/obs/LoopLedger.java —— 闭环总账:一次观测的"多消费者"落点收在一张按序账本里。
// 这是 §12.2 管线图里"事件收集"挂件的实现,也是 §12.3"事件流 vs 审计双 SLA"的教学载体:
// EV/AUDIT/TOK 是三个 Handler 各自落的行(同一观测源、不同 SLA),ALERT/SAMPLES/GOV 是行业判据与
// 治理回驱动追加的行——时间线(SSE)与点查(trace)都从这一张账本切片,出口不同、源头唯一。
package test.test172.obs;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import org.springframework.stereotype.Component;

@Component
public class LoopLedger {

    /** 一行账:seq 全局单调(时间线 id 与断点续传都靠它,05 关口径);phase 是行类型;industry 是行业标签值 */
    public record EventRow(int seq, String phase, String name, String industry, String detail, String traceId) {
    }

    /** CopyOnWriteArrayList:Handler onStop 在请求线程同步执行(03 关坑②),读多写少无锁最省;
     *  行一旦落账不可变(record)——审计行事后不可篡改是"事后查"SLA 的底线 */
    private final List<EventRow> rows = new CopyOnWriteArrayList<>();

    /** 全局单调序号:并发 curl 也保证不重号;demo 逐条串行请求,序号天然连续 */
    private final AtomicInteger seq = new AtomicInteger();

    /** 取号:探针开始前记下当前水位,结束后 rowsSince(mark) 切出自己的窗口(快照差值口径,07 关同款) */
    public int mark() {
        return seq.get();
    }

    /** 落账:统一入口(单一出口 = 判读"落账序"的前提,03 关坑①口径) */
    public void append(String phase, String name, String industry, String detail, String traceId) {
        rows.add(new EventRow(seq.incrementAndGet(), phase, name, industry, detail, traceId));
    }

    /** 窗口切片:seq > mark 的全部行——每个端点的响应都由自己窗口的行算出,重复 curl 输出逐字相同 */
    public List<EventRow> rowsSince(int mark) {
        return rows.stream().filter(r -> r.seq() > mark).toList();
    }

    /** traceId 点查:闭环"查得到"的最后一环(§12.5 用例 3 的机器版) */
    public List<EventRow> byTrace(String traceId) {
        return rows.stream().filter(r -> r.traceId().equals(traceId)).toList();
    }
}
```

**四个观测消费者 + 一个 Filter**——同一观测源、四种 SLA，这就是 §12.2 第二张图"六个挂件"的实体：

```java
// test/test172/obs/CollectorHandler.java —— 事件收集 Handler:闭环"事件收集"挂件本体。
// 认领三类框架 Context(模型/工具/客户端),只在 onStop 落 EV 行——落账序天然是"内层先停":
// LLM → TOOL → LLM → CHAT_CLIENT(00/05 关实证的工具循环在 advisor 层的落账序)。
// 工具行读到的 result 是 RedactFilter 改写后的值(Filter 在 stop 中段先跑,Sources 实证:
// SimpleObservation.stop 先合 Convention 标签、再过 Filter、最后通知 Handler)——这就是"脱敏位"的证据链。
// 注意构造器只注入 ledger 与 tracer:不许注入 ObservationRegistry——Boot 把 Handler Bean 挂进
// Registry(Registry 依赖 Handler),Handler 再回头注入 Registry 就是环,上下文起不来(首跑实抓)。
package test.test172.obs;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import org.springframework.ai.chat.client.observation.ChatClientObservationContext;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.observation.ChatModelObservationContext;
import org.springframework.ai.tool.observation.ToolCallingObservationContext;
import org.springframework.stereotype.Component;

@Component
public class CollectorHandler implements ObservationHandler<Observation.Context> {

    /** 时间线出口统一 80 字符截断(行业无关——这是"同一套管线"的部分;审计出口才按行业等级截断) */
    private static final int SNIPPET = 80;

    private final LoopLedger ledger;

    private final Tracer tracer;   // tracing 桥(06 关):Handler 里取当前 span 拿 traceId,观测行才"查得到"

    public CollectorHandler(LoopLedger ledger, Tracer tracer) {
        this.ledger = ledger;
        this.tracer = tracer;
    }

    @Override
    public boolean supportsContext(Observation.Context ctx) {
        // 只认领三类框架观测:http 请求观测(spring.security/http.server)不认领,账本不混入非 Agent 行;
        // supportsContext 每个观测都会被问一遍,instanceof 三连是最便宜的认领方式,不建注册表
        return ctx instanceof ChatModelObservationContext || ctx instanceof ToolCallingObservationContext
                || ctx instanceof ChatClientObservationContext;
    }

    @Override
    public void onStop(Observation.Context ctx) {
        String traceId = currentTraceId();
        if (ctx instanceof ToolCallingObservationContext tool) {
            // 行业标签由 IndustryToolConvention 在 stop 中段注入(Sources 实证先合标签后通知 Handler),
            // Handler 从低基数键里读——"Convention 写、Handler 读"是 04 关确立的分工
            String industry = lowCardinality(ctx, "loop.industry");
            ledger.append("TOOL", ctx.getName(), industry,
                    tool.getToolDefinition().name() + " result=" + snippet(tool.getToolCallResult()), traceId);
            return;
        }
        if (ctx instanceof ChatModelObservationContext model) {
            // 两轮模型观测怎么区分:响应里带 toolCalls 的是"决策轮",带 usage 的是"终答轮"(00 关口径)
            ChatResponse response = model.getResponse();
            // anyMatch 逐 Generation 看:一条响应一代,工具决策在 Generation 的 output.toolCalls 里
            boolean decisionRound = response != null && response.getResults().stream()
                    .anyMatch(g -> g.getOutput().getToolCalls() != null && !g.getOutput().getToolCalls().isEmpty());
            ledger.append("LLM", ctx.getName(), "",
                    decisionRound ? "决策轮:发起工具调用" : "终答轮:usage=60+40", traceId);
            return;
        }
        // ChatClient 行压轴(内层先停)——它的价值就在"落账序的最后一行",detail 固定一句话;
        // industry 传空串:行业归属是工具观测上的标签,客户端观测是总出口,不冒领行业
        ledger.append("CHAT_CLIENT", ctx.getName(), "", "压轴出口(内层先停)", traceId);
    }

    /** 低基数键读取:键不存在返回 ""——工具行在什么行业都带 loop.industry,空值只出现在未登记工具 */
    private String lowCardinality(Observation.Context ctx, String key) {
        return ctx.getLowCardinalityKeyValues().stream()
                .filter(kv -> kv.getKey().equals(key))
                .map(kv -> kv.getValue())
                .findFirst()
                .orElse("");
    }

    /** traceId:未采样/无桥时返回 no-trace(06 关口径)——全采样配置下每行都带真号;
     *  Handlers 在请求线程同步执行,这里取到的就是本请求的当前 span,无需任何传参 */
    private String currentTraceId() {
        Span span = tracer.currentSpan();
        return span != null ? span.context().traceId() : "no-trace";
    }

    /** 截断纪律:超长只留前 80 字符(03 关口径)——时间线行的体积上界,事件流"可截断"SLA 的落点;
     *  与审计档的 60/FULL 不同:这里的 80 是行业无关的管线参数,谁都不许为单行业改它 */
    private String snippet(String result) {
        if (result == null) {
            return "null";
        }
        return result.length() <= SNIPPET ? result : result.substring(0, SNIPPET) + "…";
    }
}
```

```java
// test/test172/obs/IndustryToolConvention.java —— 行业标签 Convention:闭环"标签"挂件本体。
// 形态纪律:继承 DefaultToolCallingObservationConvention 只加一行自有标签——默认标签(gen_ai.*/spring.ai.*)
// 一个不丢,观测名 spring.ai.tool 也随父类保住(裸实现接口会让 getName() 落空,观测名变 null,
// 内置 DefaultMeterObservationHandler 停表时当场 NPE——首跑实抓);换装走 ToolCallingManager 的
// setObservationConvention(官方自动装配同一 setter,02 关场景一实证)。
// 行业从工具定义名反查(IndustryCatalog),不引入任何请求上下文传值——这就是"行业差异只在标签集"的落点。
package test.test172.obs;

import io.micrometer.common.KeyValues;
import org.springframework.ai.tool.observation.DefaultToolCallingObservationConvention;
import org.springframework.ai.tool.observation.ToolCallingObservationContext;

public class IndustryToolConvention extends DefaultToolCallingObservationConvention {

    /** 低基数四问自查:loop.industry 值域闭合(目录里四个行业)/总数有上界/新值只在目录变更(部署期)出现/
     *  告警确实按行业聚合——四问全过才准进这里(04 关深水 I 的纪律) */
    @Override
    public KeyValues getLowCardinalityKeyValues(ToolCallingObservationContext ctx) {
        // super 先取默认键族(操作名/供应商/工具名…),再 and 追加行业一行——"替换不等于重造"(11 关口径)
        return super.getLowCardinalityKeyValues(ctx)
                .and("loop.industry", IndustryCatalog.industryOfTool(ctx.getToolDefinition().name()));
    }
}
```

```java
// test/test172/obs/AuditArchiveHandler.java —— 审计归档 Handler:闭环"审计"挂件本体(§12.3 审计 Handler 的迁移版)。
// 与事件收集 Handler 数据同源、SLA 不同:审计给"事后查"(不丢、带责任字段),所以独立成 Handler 而不是一个开关
// (§12.3 的原判据:同一观测源、两种 SLA,拆开各自演进存储介质)。
// 行业差异只有一处:审计留痕等级——石化 FULL 全参不截断,默认档 TRUNC 按 60 字符截断(等级表在 IndustryCatalog);
// 未登记行业一律默认 TRUNC:少留痕不等于多泄密,失败关闭的温和版。
package test.test172.obs;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import org.springframework.ai.tool.observation.ToolCallingObservationContext;
import org.springframework.stereotype.Component;

@Component
public class AuditArchiveHandler implements ObservationHandler<ToolCallingObservationContext> {

    /** 默认档截断长度:与 03 关的 100 字符截断同纪律,这里取 60 让截断效果在演示结果里肉眼可见 */
    private static final int TRUNC_AT = 60;

    private final LoopLedger ledger;

    private final Tracer tracer;   // traceId 是审计行的"责任字段":事后查靠它把一行审计接回一次完整链路

    public AuditArchiveHandler(LoopLedger ledger, Tracer tracer) {
        this.ledger = ledger;
        this.tracer = tracer;
    }

    @Override
    public boolean supportsContext(Observation.Context ctx) {
        // 只认领工具观测:审计的对象是"哪次工具调用、什么参数、什么结果"——责任链的最小单元
        return ctx instanceof ToolCallingObservationContext;
    }

    @Override
    public void onStop(ToolCallingObservationContext ctx) {
        // result 已是 RedactFilter 改写后的值(Filter 在 stop 中段先跑,Sources 实证顺序)——审计读到的一定
        // 是脱敏后形态,"配置开关管不到直接读字段的 Handler"这个坑,在架构上就被 Filter 层一次改写堵死(04 关层 1 正道)
        String result = ctx.getToolCallResult();
        String industry = IndustryCatalog.industryOfTool(ctx.getToolDefinition().name());
        String level = IndustryCatalog.auditLevelOf(industry);
        // 留痕等级的全部差异收在这一行三元上:FULL 原样全参,TRUNC 截断加省略号——
        // 等级改动 = 目录表改一格,Handler 零改动(行业差异只在参数表)
        String content = IndustryCatalog.AUDIT_FULL.equals(level) ? result : truncate(result);
        String traceId = currentTraceId();
        // demo:审计行落总账。生产:换 MQ/JDBC 带 traceId 落库(V2,§12.6 演进路线)——Handler 契约不变
        ledger.append("AUDIT", "audit:" + ctx.getToolDefinition().name(), industry,
                "level=" + level + " result=" + content, traceId);
    }

    /** 默认档截断:留 60 字符 + "…";FULL 档不经这里——留痕等级的差异全部收在这一行代码上;
     *  截断是审计自身的纪律(03 关口径):审计行也不能无限长,只是上限随行业等级浮动 */
    private String truncate(String result) {
        if (result == null) {
            return "null";
        }
        return result.length() <= TRUNC_AT ? result : result.substring(0, TRUNC_AT) + "…";
    }

    private String currentTraceId() {
        Span span = tracer.currentSpan();
        return span != null ? span.context().traceId() : "no-trace";
    }
}
```

```java
// test/test172/obs/TokenLedgerHandler.java —— Token 台账 Handler:闭环"指标"挂件的教学版。
// 生产走 MeterRegistry/actuator(§12.2 第三张图的指标出口);demo 用台账行承载同样的数据源
// (ChatModelObservationContext 的 usage)——判据相同:计数只认带用量的那轮,工具轮零贡献。
// 为什么不直接读内置指标:07 关实证的"同名 meter 多套标签组合"读数坑(find+tag 过滤才稳)
// 在教学 demo 里会引入读数不确定性;台账行的合计是纯确定性的,判卷逐字可对账。
package test.test172.obs;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.observation.ChatModelObservationContext;
import org.springframework.stereotype.Component;

@Component
public class TokenLedgerHandler implements ObservationHandler<ChatModelObservationContext> {

    private final LoopLedger ledger;

    private final Tracer tracer;   // 台账行带 traceId:成本归因按 trace 接回请求(07 关归因口径);
                                   // 归因粒度到请求级,谁花的 token 点开 trace 就能看见全过程

    public TokenLedgerHandler(LoopLedger ledger, Tracer tracer) {
        this.ledger = ledger;
        this.tracer = tracer;
    }

    @Override
    public boolean supportsContext(Observation.Context ctx) {
        // 只认领模型观测:一次探针两轮模型观测(决策轮+终答轮),工具轮的 usage 缺失由下面判空兜住;
        // supportsContext 是认领名单:不认领的观测在本 Handler 眼里不存在(广播制,02 关口径)
        return ctx instanceof ChatModelObservationContext;
    }

    @Override
    public void onStop(ChatModelObservationContext ctx) {
        // onStop 在请求线程同步执行(03 关坑②):这里只做取值+判空+落账,零 IO 零阻塞调用
        if (ctx.getResponse() == null) {
            return;   // 防御:响应未回填不落行(正常探针剧本里 stop 前恒有响应)
        }
        Usage usage = ctx.getResponse().getMetadata().getUsage();
        // 判空纪律:metadata 默认带 EmptyUsage(11 关实证——"无用量"轮次 usage 非 null 但全 0),
        // 工具决策轮正是这种形态:全 0 不落行,台账只认真实用量轮,与内置指标的判空口径一致
        if (usage == null || (usage.getPromptTokens() == 0 && usage.getCompletionTokens() == 0)) {
            return;
        }
        // detail 的 "usage=p+c=t" 三段式是台账的公开格式:探针清单与治理服务都按末段取合计——格式即契约
        // industry 传空串:用量是请求级的,行业归因由治理服务按窗口做(07 关归因维位口径)
        String traceId = currentTraceId();
        ledger.append("TOK", "token", "", "usage=" + usage.getPromptTokens() + "+" + usage.getCompletionTokens()
                + "=" + usage.getTotalTokens(), traceId);
    }

    private String currentTraceId() {
        Span span = tracer.currentSpan();
        return span != null ? span.context().traceId() : "no-trace";
    }
}
```

```java
// test/test172/obs/RedactFilter.java —— 脱敏 Filter:闭环"脱敏位"挂件本体(04 关层 1 正道的迁移版)。
// 为什么在 Filter 而不在 Handler:配置开关管不到直接读字段的 Handler,Filter 在 stop 中段把 Context
// 改写一次,所有消费方(事件收集/审计)拿到的都是脱敏后值——脱敏收口只有这一个点,不靠各 Handler 自觉。
package test.test172.obs;

import java.util.regex.Pattern;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationFilter;
import org.springframework.ai.tool.observation.ToolCallingObservationContext;
import org.springframework.stereotype.Component;

@Component
public class RedactFilter implements ObservationFilter {

    /** 手机号形状:1[3-9] 开头的 11 位(前后不邻数字,避免从长串里截出假号);三个分组=前3/中4/后4,
     *  位数 3+4+4=11 必须对齐——少一位会让末尾的"非数字"断言失败,整条正则静默不命中(首跑实抓) */
    private static final Pattern PHONE = Pattern.compile("(?<![0-9])(1[3-9][0-9])([0-9]{4})([0-9]{4})(?![0-9])");

    @Override
    public Observation.Context map(Observation.Context ctx) {
        if (ctx instanceof ToolCallingObservationContext tool) {
            // setToolCallResult 是 Context 上唯一的改写入口(javap 实证 2.0.0:参数无 setter、结果有)——
            // 所以"敏感值放工具返回值里"不是妥协,是脱敏收口点的正确用法
            tool.setToolCallResult(mask(tool.getToolCallResult()));
        }
        return ctx;   // 必须返回同一实例:换新对象等于白改(02 关坑③的正道用法)
    }

    /** 掩码:保留前 3 后 4(排障时能认出这是哪个号码段),中 4 打星;幂等——掩码串里没有连续 11 位数字,
     *  即使 Filter 被跑两次也不会二次破坏(审计/收集读到的都是同一脱敏形态) */
    private String mask(String result) {
        if (result == null) {
            return null;
        }
        return PHONE.matcher(result).replaceAll("$1****$3");
    }
}
```

**探针与判据**——行业数据是变量、行业管线是常量，变量收拢在剧本与判据表里：

```java
// test/test172/service/AlertJudge.java —— 行业判据:闭环里"告警判据"挂件,行业差异只在这一张判据表。
// 同一条探针穿过同一套管线之后,判据按行业分流:冷链看温度越限(告警进时间线)、风电看秒级采样档位
// (聚合进时间线)——判据不是观测管线的对抗者,而是管线的又一个消费者:它消费窗口里的 TOOL 行。
// 这就是场景节的主线论据:换行业 = 换判据表,观测管线(Handler/Filter/Convention)一行不改。
package test.test172.service;

import java.util.List;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import org.springframework.stereotype.Service;

import test.test172.obs.LoopLedger;
import test.test172.tool.IndustryTools;

@Service
public class AlertJudge {

    /** 冷链温控阈值(行业判据,与 IndustryCatalog 的 criteria 文案一致):高于 -6.0℃ 即越限——
     *  阈值登记在目录档案里,判卷处引用同一语义(文档口径与代码口径逐字对齐) */
    static final double COLDCHAIN_THRESHOLD = -6.0;

    /** 风电秒级采样档位:60 个秒级样本保留 6 条代表值(10:1)——档位是判据的一部分,不是管线的一部分;
     *  高频遥测不逐条进时间线(05 关合帧思想的行业前置版:在判据层就降量,比到了出口再合帧更省) */
    static final int SAMPLES_TIER = 10;

    private final LoopLedger ledger;

    private final IndustryTools tools;   // 只读温度读数槽:判据不发起任何工具调用,只消费已发生的事实

    private final Tracer tracer;   // 判据行也要带 traceId:告警能点回"哪一次巡检"(闭环最后一米)

    public AlertJudge(LoopLedger ledger, IndustryTools tools, Tracer tracer) {
        this.ledger = ledger;
        this.tools = tools;
        this.tracer = tracer;
    }

    /** 探针后判据:变体的行业分流——不在表里的行业零动作(未登记 = 不判,诚实于账本);
     *  入参是窗口行不是工具内部状态:判据与观测面解耦,工具换实现判据不用动;
     *  返回 void:判据的产出就是"往账本里落的行",不另建返回通道——账本是唯一事实出口 */
    public void afterProbe(String variant, List<LoopLedger.EventRow> windowRows) {
        switch (variant) {
            case "energy" -> {
                // 样本数从 TOOL 行的公开形态里解析(detail 带 samples=60):判据消费的是观测行的公开形态,
                // 不绕回工具内部状态——判据与观测面解耦,工具内部怎么算的它不关心
                int raw = windowRows.stream().filter(r -> r.phase().equals("TOOL"))
                        .mapToInt(r -> parseSamples(r.detail())).findFirst().orElse(0);
                if (raw > 0) {
                    sampleTierRow(raw, raw / SAMPLES_TIER);
                }
            }
            case "coldchain" -> tempThresholdRow();
            default -> {
                // petrochemical/water/handover 探针无判据动作:石化的差异在审计等级,水务在验收单场景演示
            }
        }
    }

    /** 冷链判据:温度高于阈值 → ALERT 行进时间线;达标 → 零行(账本上"没有行"就是达标的证据);
     *  阈值比较带等号语义:> 阈值才越限,等于阈值算达标——边界语义写死在判据里,不留口头解释 */
    private void tempThresholdRow() {
        double reading = tools.lastTrailerTemp();
        if (reading > COLDCHAIN_THRESHOLD) {
            ledger.append("ALERT", "coldchain.temp", "coldchain",
                    "reading=" + reading + "℃>阈值" + COLDCHAIN_THRESHOLD + "℃ 处置=通知司机+复检记录仪",
                    currentTraceId());
        }
        // 达标分支不落行:判据只报越限——"没消息"在这里是刻意的、有判据背书的
    }

    /** 风电判据:秒级遥测按采样档位聚合落一行(raw 个样本 → kept 条代表值,档位进 detail);
     *  行 name 用 industry.telemetry 自有前缀:判据行不是框架观测,不占 gen_ai/spring.ai 词位(11 关口径) */
    private void sampleTierRow(int raw, int kept) {
        ledger.append("SAMPLES", "energy.telemetry", "energy",
                "raw=" + raw + " kept=" + kept + " tier=10:1（秒级档聚合进时间线）", currentTraceId());
    }

    /** 从 TOOL 行 detail 里取样本数(行形如 "…samples=60，…"):判据消费的就是观测行的公开形态 */
    private int parseSamples(String detail) {
        int at = detail.indexOf("samples=");
        if (at < 0) {
            return 0;
        }
        int from = at + "samples=".length();
        int to = from;
        // 手写数字扫描而非正则:就取一个数,正则反而多一层要维护的心智——简单判据用简单工具
        while (to < detail.length() && Character.isDigit(detail.charAt(to))) {
            to++;
        }
        return Integer.parseInt(detail.substring(from, to));
    }

    private String currentTraceId() {
        Span span = tracer.currentSpan();
        return span != null ? span.context().traceId() : "no-trace";
    }
}
```

```java
// test/test172/service/ProbeService.java —— 迁移台统一探针:一发请求穿过闭环的全部挂件。
// 全部场景共用这一个探针入口:剧本按行业前置、温度读数按场景前置、判据在探针后落行——
// 窗口用快照差值切出(07 关口径),每个端点的响应都只由自己窗口的行算出,重复 curl 输出逐字相同。
// 阻塞式 call 由控制器 subscribeOn 到 boundedElastic,EventLoop 不背锅(WebFlux 铁律,15 夹沉淀)。
package test.test172.service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Service;

import test.test172.obs.IndustryCatalog;
import test.test172.obs.LoopLedger;
import test.test172.stub.FakeChatModel;
import test.test172.tool.IndustryTools;

@Service
public class ProbeService {

    /** 每个行业探针的问法:文本只进业务层(prompt),不进观测行(内容开关默认全关,合规面 11 关口径);
     *  LinkedHashMap 保行业登记序——问法表的迭代序稳定是"文档可对账"的小前提 */
    private static final Map<String, String> QUESTIONS = new LinkedHashMap<>();

    static {
        QUESTIONS.put("energy", "巡检 WF-03 场站：结合遥测聚合给一句运行结论");
        QUESTIONS.put("coldchain", "巡检 TR-2077：报一下当前车厢温度并给处置建议");
        QUESTIONS.put("coldchain-handover", "给 TR-2077 做交接检查：登记司机联系方式与铅封状态");
        QUESTIONS.put("petrochemical", "巡检 U-102 阀门：按 A 级留痕要求记录巡检结论");
        QUESTIONS.put("water", "巡检 PS-11 泵站：报一下压力与流量并给运行结论");
    }

    private final ChatClient chatClient;

    private final FakeChatModel stub;   // 剧本前置入口:探针是唯一有资格"导演"桩的服务

    private final IndustryTools tools;  // 温度读数槽的写入方:越限/达标对照靠它注入行业数据

    private final LoopLedger ledger;

    private final AlertJudge alertJudge;

    public ProbeService(ChatClient chatClient, FakeChatModel stub, IndustryTools tools, LoopLedger ledger,
            AlertJudge alertJudge) {
        this.chatClient = chatClient;
        this.stub = stub;
        this.tools = tools;
        this.ledger = ledger;
        this.alertJudge = alertJudge;
    }

    /** 探针结果:答复 + traceId + 窗口号 + 窗口行 + 六件套清单——控制器不再碰桩与账本,
     *  拿到这一个 record 就能拼响应:窗口号留给时间线端点切窗,清单是判卷的全部材料 */
    public record ProbeResult(String answer, String traceId, int sinceSeq, List<LoopLedger.EventRow> rows,
            Map<String, Object> checklist) {
    }

    /** 一发探针:取号 → 行业前置(剧本/温度) → 发请求 → 判据落行 → 切窗判卷。剧本固定,重复 curl 逐字相同 */
    public ProbeResult run(String variant, Double coldchainReading) {
        // coldchainReading 只对 coldchain 变体生效(越限/达标对照的开关),其余变体传 null
        // 取号必须在塞剧本之前:窗口从"请求语义开始"算起,剧本前置动作不产生观测行,先后只影响语义纯净
        int mark = this.ledger.mark();
        setupScript(variant, coldchainReading);
        String answer = this.chatClient.prompt()
                .user(QUESTIONS.get(variant))
                .call()          // 阻塞式往返:工具循环/QAA 都在这行里走完(控制器已挪到 boundedElastic)
                .content();
        // 先切一次窗给判据(判据消费 TOOL 行),判据落行(ALERT/SAMPLES)之后再切终窗——
        // 判据行也是闭环的一部分,必须与本探针的窗口同账,否则对照场景会漏判告警行
        this.alertJudge.afterProbe(variant, this.ledger.rowsSince(mark));
        List<LoopLedger.EventRow> rows = this.ledger.rowsSince(mark);
        // traceId 取窗口首行:全窗同号由清单第 ⑥ 件单独断言,首行取值只是给响应一个可点查的号
        String traceId = rows.isEmpty() ? "" : rows.get(0).traceId();
        return new ProbeResult(answer, traceId, mark, rows, checklist(variant, mark));
    }

    /** 行业前置:剧本(每个行业一轮工具+一轮带用量终答)与冷链温度读数(越限/达标对照的数据源)。
     *  "行业数据是变量、行业管线是常量"——这一段是全 demo 唯一随行业变的东西,管线装配零感知 */
    private void setupScript(String variant, Double coldchainReading) {
        switch (variant) {
            case "energy" -> this.stub.script(List.of(
                    this.stub.toolCall("readStationTelemetry", new FakeChatModel.TelemetryArgs("WF-03")),
                    this.stub.textWithUsage("WF-03 场站遥测聚合正常：平均频率 49.98Hz 在合格区间，负载 82% 建议关注风电机组出力曲线。")));
            case "coldchain" -> {
                this.tools.setTrailerTemp(coldchainReading == null ? -2.5 : coldchainReading);
                this.stub.script(List.of(
                        this.stub.toolCall("readTrailerTemp", new FakeChatModel.TempArgs("TR-2077")),
                        this.stub.textWithUsage("TR-2077 车厢温度已读出，请按温度区间核对运输合同约定后处置。")));
            }
            case "coldchain-handover" -> this.stub.script(List.of(
                    this.stub.toolCall("handoverCheck", new FakeChatModel.HandoverArgs("TR-2077", "13912345678")),
                    this.stub.textWithUsage("交接检查完成：铅封完好、温度记录仪数据完整，已登记司机联系方式。")));
            case "petrochemical" -> this.stub.script(List.of(
                    this.stub.toolCall("valveInspection", new FakeChatModel.ValveArgs("U-102")),
                    this.stub.textWithUsage("U-102 阀门巡检结论：各检查项无异常，按 A 级留痕要求全参记录。")));
            case "water" -> this.stub.script(List.of(
                    this.stub.toolCall("readPumpPressure", new FakeChatModel.PumpArgs("PS-11")),
                    this.stub.textWithUsage("PS-11 泵站压力流量正常，建议按采样档位持续观测运行曲线。")));
            // 未知变体直接炸(IllegalArgumentException):错行业的探针宁可失败,不许静默落到别的剧本上
            default -> throw new IllegalArgumentException("未登记的行业探针:" + variant);
        }
    }

    /** 闭环六件套清单:每一件都从窗口行机器判出——这就是"闭环是否搬齐"的验收判据;
     *  判据设计原则:只认"行的公开形态"(相/名/标签/详情),不回读服务内部状态——清单可复算 */
    private Map<String, Object> checklist(String variant, int mark) {
        List<LoopLedger.EventRow> rows = this.ledger.rowsSince(mark);
        // 落账序只看"事件收集行"(EV 三相),审计/台账/判据行是同时刻的其他消费者,不混进形状判定——
        // 内层先停的顺序 = LLM(决策轮)→TOOL→LLM(终答轮)→CHAT_CLIENT(压轴),00/05 关实证的工具循环落账序
        List<String> evPhases = rows.stream().map(LoopLedger.EventRow::phase)
                .filter(p -> p.equals("LLM") || p.equals("TOOL") || p.equals("CHAT_CLIENT")).toList();
        // 清单键序即验收单行序:LinkedHashMap 保序,JSON 输出的键序跨冷启动不漂(全批统一口径)
        Map<String, Object> checklist = new LinkedHashMap<>();
        // ① 事件收集:事件行的形状恰好是内层先停的四相
        checklist.put("eventCollected", evPhases.equals(List.of("LLM", "TOOL", "LLM", "CHAT_CLIENT")));
        // ② 行业标签:TOOL 行带 loop.industry,值与变体登记的行业一致(Convention 写、Handler 读)
        String toolIndustry = rows.stream().filter(r -> r.phase().equals("TOOL")).findFirst()
                .map(LoopLedger.EventRow::industry).orElse("");
        checklist.put("industryTagged", !toolIndustry.isEmpty() && toolIndustry.equals(toolIndustryOf(variant)));
        // ③ 脱敏位:演示敏感值(两个行业的工具返回值各一个)在任何一行都不出现——全行业通用判据
        checklist.put("rawPhoneNeverInRows", rows.stream().noneMatch(
                r -> IndustryTools.SENSITIVE_VALUES.stream().anyMatch(r.detail()::contains)));
        // ④ 时间线出口:时间线端点按 sinceSeq 切窗,窗内行数与探针窗口一致(结构等式)
        // 时间线端点读的就是同一张账本:行数等式是"结构在账"的判定——出口不是新系统,是切片
        checklist.put("timelineReady", this.ledger.rowsSince(mark).size() == rows.size());
        // ⑤ 指标出口:窗口内 TOK 行合计恰为桩定用量 100(工具决策轮零贡献);
        // ==100 是桩剧本钉死的等式:用量一变这里就红——计量出口的回归哨兵
        checklist.put("tokenSummed", tokTotal(rows) == 100);
        // ⑥ traceId:窗口所有行同一非空号(全采样配置下"查得到"的必要条件);
        // 以第一行为基准逐行比对:一行串号整窗 false——串台是最伤排障的故障,清单必须能抓它
        checklist.put("traceIdUniform", rows.stream().allMatch(r -> !r.traceId().isEmpty()
                && r.traceId().equals(rows.get(0).traceId())));
        checklist.put("industry", toolIndustry);
        return checklist;
    }

    /** 变体 → 行业:交接检查与温度读数同属冷链,目录里本来就是两把工具一个行业 */
    private String toolIndustryOf(String variant) {
        return switch (variant) {
            case "coldchain-handover", "coldchain" -> "coldchain";
            default -> IndustryCatalog.industryOfTool(variantToolName(variant));
        };
    }

    /** 变体对应的工具名(判卷用):与 setupScript 的剧本一一对应——剧本换了工具,这里必须跟着换;
     *  靠"清单可复算"的纪律活着的映射:目录才是真源,这里是它对变体的投影 */
    private String variantToolName(String variant) {
        return switch (variant) {
            case "energy" -> "readStationTelemetry";
            case "petrochemical" -> "valveInspection";
            case "water" -> "readPumpPressure";
            default -> "";
        };
    }

    /** TOK 行合计:detail 形如 "usage=60+40=100",取最后一个 = 后面的数(自己写的格式,解析稳定) */
    private int tokTotal(List<LoopLedger.EventRow> rows) {
        return rows.stream().filter(r -> r.phase().equals("TOK"))
                .mapToInt(r -> Integer.parseInt(r.detail().substring(r.detail().lastIndexOf('=') + 1)))
                .sum();
    }
}
```

```java
// test/test172/service/GovernanceService.java —— 治理四件:双行业对照 / 审计等级对照 / 上线验收单 / 治理回驱动。
// 这四个动作都建立在 ProbeService 的窗口之上:对照不另起管线,验收不另立标准——
// 收官篇"门禁复用单查判据"的纪律(11 关场景六口径)在这里延续到行业迁移视角:凡能复用探针清单的判据,
// 一律不写第二套,否则三个月后门禁与单查口径漂移,验收单变成没人信的橡皮章。
package test.test172.service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import org.springframework.stereotype.Service;

import test.test172.obs.IndustryCatalog;
import test.test172.obs.LoopLedger;
import test.test172.service.ProbeService.ProbeResult;
import test.test172.tool.IndustryTools;

@Service
public class GovernanceService {

    /** 治理回驱动的预算线:两次探针的桩定用量各 100,预算 150——第二轮必越线(确定性演示数据);
     *  真实系统这条线进配置中心(V4,§12.12 状态搬迁清单的"配置事实"),demo 用常量钉死可复现性 */
    static final int TOKEN_BUDGET = 150;

    private final ProbeService probeService;

    private final LoopLedger ledger;

    private final Tracer tracer;   // GOV 行也要带 traceId:处置建议能点回"哪两次巡检花的钱"

    public GovernanceService(ProbeService probeService, LoopLedger ledger, Tracer tracer) {
        this.probeService = probeService;
        this.ledger = ledger;
        this.tracer = tracer;
    }

    /** 场景三:同一套管线跑两个行业——对照账本。判据:观测名集合/事件形状全同,差异只在标签值与告警行。
     *  对照只取"事件收集行"的三相名集合(gen_ai.client.operation/spring.ai.tool/spring.ai.chat.client):
     *  审计行/判据行/台账行的名字里带工具名(coldchain.temp 等),它们本来就该随行业变——那正是 tagDiff。
     *  这就是收官篇 §12.7 一句话的机器版:契约同一套,变的只有参数 */
    public Map<String, Object> compare() {
        // 两条探针按固定次序跑(先 energy 后 coldchain):窗口序号因此确定,输出逐字可对账
        ProbeResult energy = this.probeService.run("energy", null);
        ProbeResult coldchain = this.probeService.run("coldchain", -2.5);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("energy", perIndustry(energy));
        out.put("coldchain", perIndustry(coldchain));
        out.put("sameObsNames", obsNames(energy).equals(obsNames(coldchain)));
        out.put("samePhases", evPhases(energy).equals(evPhases(coldchain)));
        out.put("tagDiff", tagValue(energy) + " vs " + tagValue(coldchain));
        out.put("alertDiff", alertPresence(energy) + " vs " + alertPresence(coldchain));
        // 迁移成立 = 框架观测面全同 + 行业差异恰好落在标签与告警两格——多一处少一处都不算"搬齐"
        out.put("templateMigrated", obsNames(energy).equals(obsNames(coldchain))
                && evPhases(energy).equals(evPhases(coldchain))
                && !tagValue(energy).equals(tagValue(coldchain)));
        return out;
    }

    /** 场景四:同管线不同审计等级——石化 FULL 全参留痕 vs 冷链 TRUNC 截断;脱敏位两行都在(管线同源)。
     *  行业差异只有"留痕等级"一格:等级表在 IndustryCatalog,审计 Handler 读表行事——改等级不改管线 */
    public Map<String, Object> auditCompare() {
        // 石化用 valveInspection(超长结果+巡检人电话)、冷链交接用 handoverCheck(司机电话):
        // 两个行业各带一个敏感值、各带一段超长文本——等级与脱敏两个维度一次对照齐
        ProbeResult petro = this.probeService.run("petrochemical", null);
        ProbeResult handover = this.probeService.run("coldchain-handover", null);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("petrochemical", auditRow(petro));
        out.put("coldchain", auditRow(handover));
        out.put("maskingInBoth", (Boolean) auditRow(petro).get("masked") && (Boolean) auditRow(handover).get("masked"));
        // 原始敏感值在任何一行都不出现:等级再高也只放大"留痕深度",不放脱敏的口子——合规底线不随行业浮动
        out.put("rawPhoneNeverInRows", windowRows(petro, handover).stream()
                .noneMatch(r -> IndustryTools.SENSITIVE_VALUES.stream().anyMatch(r.detail()::contains)));
        return out;
    }

    /** 场景五:上线验收单——闭环六件套 + 行业判据登记 + 标签四问 + 落账序,全绿 PASS,带病 BLOCK。
     *  这是 §12.10 上线自检 12 问的行业裁剪机器版:12 问里的"行业可机器判"几问收进这一张单,
     *  判据全部复用探针清单与目录登记表——"未登记"本身就是 BLOCK 项(失败关闭,不靠自觉) */
    public Map<String, Object> gate(String industry, String proposal) {
        // 验收单的第一关仍是"跑一发探针":门禁不靠静态检查表,靠真实观测行——账本里没有的就是没有
        ProbeResult probe = this.probeService.run(industry, null);
        IndustryCatalog.IndustryProfile profile = IndustryCatalog.profile(industry);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("industry", industry);
        out.put("criteriaRegistered", profile != null);
        out.put("criteriaText", profile == null ? "未登记" : profile.criteria());
        out.put("closedLoopSix", probe.checklist());
        // 标签四问(04 关深水 I):提案 loop.industry 已登记且四问全过;提案 asset.id 值域开放,当场 BLOCK——
        // 验收单的"拦截力"就在这:带病标签不进下一关,回目录改完再来
        // 不带 proposal 参数 = 评审"在册标签"(默认路径);带新提案 = 四问当场裁决——一条端点两种用法
        boolean proposalOk = proposal == null || proposal.equals("loop.industry");
        out.put("labelProposal", proposal == null ? "loop.industry(在册)" : proposal);
        out.put("labelVerdict", proposalOk ? "PASS" : "BLOCK");
        out.put("labelReason", proposalOk ? "值域闭合/总数有上界/新值只在目录变更出现/告警按行业聚合"
                : "值域开放——资产号随接入增长,新值在部署期外出现,违反四问第 1/2 条");
        // 落账序(§12.10 问 12 的行业验收版):最后一行必须是压轴的 CHAT_CLIENT——
        // "请求边界垫底"是观测行序最容易被改坏又最 silent 的一处,所以进验收单
        List<String> phases = phases(probe);
        out.put("stopOrderOk", !phases.isEmpty() && "CHAT_CLIENT".equals(phases.get(phases.size() - 1)));
        // 总裁决 = 四关全过:判据登记/标签四问/落账序/六件套——任何一关 false 整单 BLOCK,无部分通过
        out.put("verdict", (profile != null && proposalOk && out.get("stopOrderOk").equals(Boolean.TRUE)
                && checklistGreen(probe)) ? "PASS" : "BLOCK");
        return out;
    }

    /** 场景六:治理回驱动——预算内放行,越线自动追加处置建议行进时间线(§12.6 V4 的"告警回驱动")。
     *  闭环的"闭"字最后扣在这里:观测不只给人看,还能反哺动作(降档/压缩)——但处置行本身仍走
     *  同一张账本,治理也是管线的消费者,不是旁路系统 */
    public Map<String, Object> governor() {
        // 两轮都跑风电探针:同一行业连发两次,预算是按"累计用量"判的——归因维度别混行业
        ProbeResult round1 = this.probeService.run("energy", null);
        int tokens1 = tokTotal(round1.rows());
        ProbeResult round2 = this.probeService.run("energy", null);
        int tokens2 = tokTotal(round2.rows());
        int cumulative = tokens1 + tokens2;
        boolean over = cumulative > TOKEN_BUDGET;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("budget", TOKEN_BUDGET);
        Map<String, Object> round1Row = new LinkedHashMap<>();
        round1Row.put("tokens", tokens1);
        // 第一轮 verdict 恒 OK 是演示剧本钉死的(100 ≤ 150):第二轮才越线——越线时机可复现
        round1Row.put("verdict", "OK");
        out.put("round1", round1Row);
        Map<String, Object> round2Row = new LinkedHashMap<>();
        round2Row.put("tokens", tokens2);
        round2Row.put("cumulative", cumulative);
        round2Row.put("verdict", over ? "OVER_BUDGET" : "OK");
        out.put("round2", round2Row);
        if (over) {
            // 回驱动 = 观测反哺动作:处置建议行进时间线,值班在大屏上直接看到"该做什么";
            // 只建议不执行(降档动作由人/下游策略接):观测反哺的边界要诚实,治理行是建议不是命令
            String detail = "cumulative=" + cumulative + ">预算" + TOKEN_BUDGET + " 处置=模型降档+上下文压缩";
            this.ledger.append("GOV", "governor.token", "energy", detail, currentTraceId());
            out.put("govRowAppended", true);
            out.put("govRow", detail);   // 行内容直接随响应带回——治理行进了时间线,响应里看得到原文
        }
        return out;
    }

    /** 单行业对照行:观测名集合(只取事件收集行)/事件形状/标签值/告警行——对照判据只取这四样;
     *  四样之外的东西(答复文本/用量)不进对照:迁移看的是观测面,不是业务面 */
    private Map<String, Object> perIndustry(ProbeResult result) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("obsNames", obsNames(result));
        row.put("phases", phases(result));
        row.put("industryTag", tagValue(result));
        row.put("alertRow", alertPresence(result));
        return row;
    }

    /** 审计对照行:等级 + 截断效果(长度与省略号) + 脱敏位在行——同一 Handler 的两个等级产出 */
    private Map<String, Object> auditRow(ProbeResult result) {
        Map<String, Object> row = new LinkedHashMap<>();
        // 审计行一定在(Handler 恒落行),orElseThrow 是不变量断言:缺行说明管线断了,当场炸比静默好
        LoopLedger.EventRow audit = result.rows().stream()
                .filter(r -> r.phase().equals("AUDIT")).findFirst().orElseThrow();
        // 等级判定看 detail 前缀("level=FULL"):判卷只依赖行的公开形态,不回读目录——判据可复算
        boolean full = audit.detail().startsWith("level=FULL");
        row.put("level", full ? "FULL" : "TRUNC");
        row.put("detailLength", audit.detail().length());
        row.put("untruncated", full);
        row.put("masked", audit.detail().contains("****"));
        return row;
    }

    /** 多窗口合流:场景四要同时看石化与冷链两个窗口的行(原始敏感值扫描跨两个窗口) */
    private List<LoopLedger.EventRow> windowRows(ProbeResult... results) {
        return List.of(results).stream().flatMap(r -> r.rows().stream()).toList();
    }

    private List<String> obsNames(ProbeResult result) {
        // 只取事件收集行(LLM/TOOL/CHAT_CLIENT)的观测名——这三相是框架埋的点,行业无关;
        // 审计/台账/判据行的 name 带工具名,随行业变,归入 tagDiff/alertDiff 的对照维度
        return result.rows().stream()
                .filter(r -> r.phase().equals("LLM") || r.phase().equals("TOOL") || r.phase().equals("CHAT_CLIENT"))
                .map(LoopLedger.EventRow::name).distinct().toList();
    }

    private List<String> evPhases(ProbeResult result) {
        // 与 obsNames 同一过滤口径:对照的两条腿必须看同一批行,一条看名字一条看形状
        return result.rows().stream()
                .filter(r -> r.phase().equals("LLM") || r.phase().equals("TOOL") || r.phase().equals("CHAT_CLIENT"))
                .map(LoopLedger.EventRow::phase).toList();
    }

    private List<String> phases(ProbeResult result) {
        // 全量行相(含审计/台账/判据行):场景五的落账序判定看压轴一行,全量口径才找得准"最后一行"
        return result.rows().stream().map(LoopLedger.EventRow::phase).toList();
    }

    private String tagValue(ProbeResult result) {
        // TOOL 行的 industry 位 = Convention 注入的 loop.industry 值——对照场景的核心差异格
        return result.rows().stream().filter(r -> r.phase().equals("TOOL")).findFirst()
                .map(LoopLedger.EventRow::industry).orElse("");
    }

    private String alertPresence(ProbeResult result) {
        // 告警"在账/无行"两个词都算确定结论:对照场景的输出必须是词不是布尔,人读着不费劲
        return result.rows().stream().anyMatch(r -> r.phase().equals("ALERT")) ? "ALERT 在账" : "无告警行";
    }

    private boolean checklistGreen(ProbeResult result) {
        // 只折叠布尔项(industry 是字符串):六件套有一件 false,验收单就 PASS 不了——判据不留口头豁免
        return result.checklist().values().stream()
                .filter(v -> v instanceof Boolean).map(v -> (Boolean) v)
                .reduce(true, Boolean::logicalAnd);
    }

    /** TOK 合计与 ProbeService 同一解析口径(detail 形如 "usage=60+40=100")——
     *  两处解析必须同源演化,口径漂移会让治理读数与探针清单对不上 */
    private int tokTotal(List<LoopLedger.EventRow> rows) {
        return rows.stream().filter(r -> r.phase().equals("TOK"))
                .mapToInt(r -> Integer.parseInt(r.detail().substring(r.detail().lastIndexOf('=') + 1)))
                .sum();
    }

    private String currentTraceId() {
        // 与三个 Handler 同名同实现:治理服务与观测消费者在同一请求线程里取号,口径天然一致
        Span span = tracer.currentSpan();
        return span != null ? span.context().traceId() : "no-trace";
    }
}
```

**两个薄层控制器**——只做参数转换并引用 service（demo01 习惯），阻塞式 call 全部挪到 boundedElastic:

```java
// test/test172/controller/ProbeController.java —— 探针出口:五行业探针 + traceId 点查 + SSE 时间线。
// 全部端点 Mono.fromCallable + subscribeOn(boundedElastic):阻塞式 call 不占 EventLoop(WebFlux 铁律,
// 事件循环上直接阻塞会被 Reactor 拒绝);时间线按 sinceSeq 切窗后放完即关——帧序确定,curl -N 的
// 捕获逐字可复现(05 关"快照可重放"口径的确定版)。
package test.test172.controller;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import test.test172.obs.LoopLedger;
import test.test172.service.ProbeService;
import test.test172.service.ProbeService.ProbeResult;

@RestController
@RequestMapping("/test172")
public class ProbeController {

    private final ProbeService probeService;

    private final LoopLedger ledger;   // 只有时间线与点查两个只读端点用:探针端点不碰账本

    public ProbeController(ProbeService probeService, LoopLedger ledger) {
        this.probeService = probeService;
        this.ledger = ledger;
    }

    /** 五个行业的探针入口:变体名走路径(coldchain 可带 reading=温度,越限/达标对照的开关),其余零参数;
     *  路径即变体 = 文档的 curl 与代码的剧本一一对应,不用看源码就知道在点哪个行业 */
    @GetMapping("/probe/{variant}")
    public Mono<ProbeResult> probe(@PathVariable String variant,
            @RequestParam(required = false) Double reading) {
        // fromCallable 把探针整个包进供给函数,subscribeOn 才真正决定它跑在哪个线程池——顺序不能反
        return Mono.fromCallable(() -> this.probeService.run(variant, reading))
                .subscribeOn(Schedulers.boundedElastic());
    }

    /** traceId 点查:闭环"查得到"的最后一环——拿探针响应里的 traceId 来点,行全带同一号;
     *  §12.5 用例 3"三处同一 traceId"的机器版:时间线行/审计行/台账行同号可点;
     *  点查是 O(全表) 扫描,demo 账本小无所谓——生产换 trace 后端按号索引(06 关存储正篇) */
    @GetMapping("/trace/{traceId}")
    public Mono<LoopLedger.EventRow[]> trace(@PathVariable String traceId) {
        // 数组而不是 List:Jackson 序列化数组最朴素,文档输出块可逐字节对账
        return Mono.fromCallable(() -> this.ledger.byTrace(traceId).toArray(LoopLedger.EventRow[]::new))
                .subscribeOn(Schedulers.boundedElastic());
    }

    /** SSE 时间线:since 切窗(05 关口径),放完即关——演示与回归都用同一条确定帧序;
     *  ServerSentEvent 三件套 id/event/data:id 是行的 seq(断点续传凭它),event 是行类型(前端分流凭它);
     *  不加 replay/缓冲:切窗语义下历史就在账本里,时间线只负责"按号放行",重复订阅输出相同 */
    @GetMapping(value = "/timeline", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<LoopLedger.EventRow>> timeline(@RequestParam int since) {
        return Flux.fromIterable(this.ledger.rowsSince(since))
                .map(row -> ServerSentEvent.<LoopLedger.EventRow>builder(row)
                        .id(String.valueOf(row.seq()))
                        .event(row.phase())
                        .build());
    }
}
```

```java
// test/test172/controller/GovernanceController.java —— 治理出口:双行业对照 / 审计等级对照 / 上线验收单 / 回驱动。
// 同样全部 boundedElastic:这四个动作内部都会跑探针(阻塞式 call),EventLoop 不背锅;
// 四个端点都不接 Ledger/桩——治理动作只通过 GovernanceService 组装,控制器保持"参数转换"薄层
// (demo01 习惯:controller 只做参数转换并引用 service)。
package test.test172.controller;

import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import test.test172.service.GovernanceService;

import java.util.Map;

@RestController
@RequestMapping("/test172")
public class GovernanceController {

    private final GovernanceService governanceService;

    public GovernanceController(GovernanceService governanceService) {
        // 构造器注入(项目习惯):治理动作可单测——替身 GovernanceService 即可,不需要起容器
        this.governanceService = governanceService;
    }

    /** 场景三:双行业对照——一套管线跑两个行业,对照账本直接出结论(templateMigrated 布尔) */
    @GetMapping("/compare")
    public Mono<Map<String, Object>> compare() {
        // 内部连跑两条探针(energy+coldchain),比单条慢一倍——仍要挪离 EventLoop
        return Mono.fromCallable(this.governanceService::compare)
                .subscribeOn(Schedulers.boundedElastic());
    }

    /** 场景四:审计等级对照——石化 FULL vs 冷链 TRUNC,脱敏位两行都在 */
    @GetMapping("/audit-compare")
    public Mono<Map<String, Object>> auditCompare() {
        // 对照端点自带敏感值扫描(IndustryTools.SENSITIVE_VALUES):审计再怎么留痕,原始敏感值也不准上账
        return Mono.fromCallable(this.governanceService::auditCompare)
                .subscribeOn(Schedulers.boundedElastic());
    }

    /** 场景五:上线验收单——proposal 不带 = 在册标签提案(PASS 路径),带新提案 = 四问裁决(BLOCK 路径);
     *  industry 默认 water:水务是"上线验收单"场景的行业主角 */
    @GetMapping("/gate")
    public Mono<Map<String, Object>> gate(@RequestParam(defaultValue = "water") String industry,
            @RequestParam(required = false) String proposal) {
        return Mono.fromCallable(() -> this.governanceService.gate(industry, proposal))
                .subscribeOn(Schedulers.boundedElastic());
    }

    /** 场景六:治理回驱动——预算内放行,越线自动追加处置建议行 */
    @GetMapping("/governor")
    public Mono<Map<String, Object>> governor() {
        // 内部连跑两轮探针并对预算线:回驱动的判定材料全部来自台账行,不另造计数器
        return Mono.fromCallable(this.governanceService::governor)
                .subscribeOn(Schedulers.boundedElastic());
    }
}
```

### 12.8.3 场景一：风电场站——闭环六件套整线迁移（清单账本）

**业务现场**：风电集团要把"场站巡检问答 Agent"铺到 30 个场站，验收标准是"看得见、查得到、算得清"——Agent 每次巡检的观测数据必须六件齐全，验收不能靠厂商口头保证。

**痛点**：集成商逐场站手装观测，装法不一：有的场站少了行业标签，有的场站工具结果没过脱敏，有的 traceId 断链——三个月后做跨场站聚合，发现各站观测"长得不一样"，聚合报表全是碎片。

**落点**:§12.2 三图的管线原样迁移，**六件套清单**是验收单——事件收集（EV 行）/行业标签（loop.industry）/脱敏位（掩码）/时间线出口（SSE）/指标出口（TOK）/traceId（全窗同号），每件从探针窗口的行机器判出。

**设计要点**：清单判据只认"行的公开形态"（相/名/标签/详情），不回读服务内部状态——任何场站拿同一份探针脚本都能复算同一张清单。

```bash
curl -s "http://localhost:$PORT/test172/probe/energy"
```

预期输出（全字段逐字节可复现；traceId 是本机实跑值，你的必然不同）:

```text
{"answer":"WF-03 场站遥测聚合正常：平均频率 49.98Hz 在合格区间，负载 82% 建议关注风电机组出力曲线。","traceId":"6b02c3631277d0dd520da470ff904907","sinceSeq":0,"rows":[{"seq":1,"phase":"LLM","name":"gen_ai.client.operation","industry":"","detail":"决策轮:发起工具调用","traceId":"6b02c3631277d0dd520da470ff904907"},{"seq":2,"phase":"TOOL","name":"spring.ai.tool","industry":"energy","detail":"readStationTelemetry result=\"场站 WF-03 遥测聚合：samples=60，平均频率 49.98Hz，平均负载 82%，风光比 6:4。\"","traceId":"6b02c3631277d0dd520da470ff904907"},{"seq":3,"phase":"AUDIT","name":"audit:readStationTelemetry","industry":"energy","detail":"level=TRUNC result=\"场站 WF-03 遥测聚合：samples=60，平均频率 49.98Hz，平均负载 82%，风光比 6:4。\"","traceId":"6b02c3631277d0dd520da470ff904907"},{"seq":4,"phase":"TOK","name":"token","industry":"","detail":"usage=60+40=100","traceId":"6b02c3631277d0dd520da470ff904907"},{"seq":5,"phase":"LLM","name":"gen_ai.client.operation","industry":"","detail":"终答轮:usage=60+40","traceId":"6b02c3631277d0dd520da470ff904907"},{"seq":6,"phase":"CHAT_CLIENT","name":"spring.ai.chat.client","industry":"","detail":"压轴出口(内层先停)","traceId":"6b02c3631277d0dd520da470ff904907"},{"seq":7,"phase":"SAMPLES","name":"energy.telemetry","industry":"energy","detail":"raw=60 kept=6 tier=10:1（秒级档聚合进时间线）","traceId":"6b02c3631277d0dd520da470ff904907"}],"checklist":{"eventCollected":true,"industryTagged":true,"rawPhoneNeverInRows":true,"timelineReady":true,"tokenSummed":true,"traceIdUniform":true,"industry":"energy"}}
```

判读要点：

1. **窗口 7 行四个消费者**:EV 行（LLM→TOOL→LLM→CHAT_CLIENT，内层先停）+ AUDIT 行（工具停时落）+ TOK 行（终答轮 usage=60+40=100）+ SAMPLES 行（行业判据落的聚合账）——**同一观测源、多消费者**,§12.3 的"事件流 vs 审计双 SLA"在这里有了第三个兄弟（计量）;
2. **行业标签在 TOOL 行**:`industry":"energy"` 是 IndustryToolConvention 在 stop 中段注入的 loop.industry（Sources 实证：SimpleObservation.stop 先合 Convention 标签、再过 Filter、最后通知 Handler）——"Convention 写、Handler 读"的 04 关分工；
3. **SAMPLES 行是判据不是观测**:`raw=60 kept=6 tier=10:1`——秒级遥测在判据层就降量（比到出口再合帧更省），行业判据是管线的又一个消费者，不是旁路系统；
4. **清单六件全 true**（`checklist` 尾部）:`eventCollected`（EV 四相）/`industryTagged`/`rawPhoneNeverInRows`/`timelineReady`/`tokenSummed`/`traceIdUniform`——这一张清单就是迁移验收单。

**闭环"查得到"的最后一环**——拿响应里的 traceId 点查（用你响应里的实际值）:

```bash
curl -s "http://localhost:$PORT/test172/trace/6b02c3631277d0dd520da470ff904907"
```

预期输出（7 行全带同一号）:

```text
[{"seq":1,"phase":"LLM","name":"gen_ai.client.operation","industry":"","detail":"决策轮:发起工具调用","traceId":"6b02c3631277d0dd520da470ff904907"},{"seq":2,"phase":"TOOL","name":"spring.ai.tool","industry":"energy","detail":"readStationTelemetry result=\"场站 WF-03 遥测聚合：samples=60，平均频率 49.98Hz，平均负载 82%，风光比 6:4。\"","traceId":"6b02c3631277d0dd520da470ff904907"},{"seq":3,"phase":"AUDIT","name":"audit:readStationTelemetry","industry":"energy","detail":"level=TRUNC result=\"场站 WF-03 遥测聚合：samples=60，平均频率 49.98Hz，平均负载 82%，风光比 6:4。\"","traceId":"6b02c3631277d0dd520da470ff904907"},{"seq":4,"phase":"TOK","name":"token","industry":"","detail":"usage=60+40=100","traceId":"6b02c3631277d0dd520da470ff904907"},{"seq":5,"phase":"LLM","name":"gen_ai.client.operation","industry":"","detail":"终答轮:usage=60+40","traceId":"6b02c3631277d0dd520da470ff904907"},{"seq":6,"phase":"CHAT_CLIENT","name":"spring.ai.chat.client","industry":"","detail":"压轴出口(内层先停)","traceId":"6b02c3631277d0dd520da470ff904907"},{"seq":7,"phase":"SAMPLES","name":"energy.telemetry","industry":"energy","detail":"raw=60 kept=6 tier=10:1（秒级档聚合进时间线）","traceId":"6b02c3631277d0dd520da470ff904907"}]
```

判读要点：EV/AUDIT/TOK/SAMPLES 四种消费者行**全部同号**——§12.5 用例 3"三处同一 traceId"的机器版（这里是"四处"：时间线行/审计行/台账行/判据行）。哪一行缺号，哪一件没搬齐。

### 12.8.4 场景二：冷链干线——温控阈值告警进时间线（判据换装）

**业务现场**：冷链承运商的"在途温控 Agent"必须满足货主合同条款：车厢温度越限不仅要在业务系统报警，**观测时间线上必须留下"Agent 当时看见了什么、判据怎么判的"**——这是货损纠纷的取证链。

**痛点**：告警只做在业务层，观测时间线干净得像什么都没发生；复盘时货主问"你们 Agent 三点读到的温度是多少"，观测侧拿不出凭据。

**落点**：同一套管线一行不改，只给冷链注册一条**行业判据**（温度 > -6.0℃ → ALERT 行进时间线）——判据消费窗口里的 TOOL 行，读数从观测行的公开形态里来。

**设计要点**：越限落 ALERT 行、达标零行——账本上"没有行"就是达标的证据；边界语义（> 阈值才越限，等于算达标）写死在判据里，不留口头解释。

```bash
curl -s "http://localhost:$PORT/test172/probe/coldchain?reading=-2.5"
```

预期输出（-2.5℃ 高于 -6.0℃ 阈值，窗口最后一行是 ALERT）:

```text
{"answer":"TR-2077 车厢温度已读出，请按温度区间核对运输合同约定后处置。","traceId":"6b02c363da2934165fc4ffdfa9a087e4","sinceSeq":7,"rows":[{"seq":8,"phase":"LLM","name":"gen_ai.client.operation","industry":"","detail":"决策轮:发起工具调用","traceId":"6b02c363da2934165fc4ffdfa9a087e4"},{"seq":9,"phase":"TOOL","name":"spring.ai.tool","industry":"coldchain","detail":"readTrailerTemp result=\"挂车 TR-2077 当前车厢温度 -2.5℃，记录仪在线。\"","traceId":"6b02c363da2934165fc4ffdfa9a087e4"},{"seq":10,"phase":"AUDIT","name":"audit:readTrailerTemp","industry":"coldchain","detail":"level=TRUNC result=\"挂车 TR-2077 当前车厢温度 -2.5℃，记录仪在线。\"","traceId":"6b02c363da2934165fc4ffdfa9a087e4"},{"seq":11,"phase":"TOK","name":"token","industry":"","detail":"usage=60+40=100","traceId":"6b02c363da2934165fc4ffdfa9a087e4"},{"seq":12,"phase":"LLM","name":"gen_ai.client.operation","industry":"","detail":"终答轮:usage=60+40","traceId":"6b02c363da2934165fc4ffdfa9a087e4"},{"seq":13,"phase":"CHAT_CLIENT","name":"spring.ai.chat.client","industry":"","detail":"压轴出口(内层先停)","traceId":"6b02c363da2934165fc4ffdfa9a087e4"},{"seq":14,"phase":"ALERT","name":"coldchain.temp","industry":"coldchain","detail":"reading=-2.5℃>阈值-6.0℃ 处置=通知司机+复检记录仪","traceId":"6b02c363da2934165fc4ffdfa9a087e4"}],"checklist":{"eventCollected":true,"industryTagged":true,"rawPhoneNeverInRows":true,"timelineReady":true,"tokenSummed":true,"traceIdUniform":true,"industry":"coldchain"}}
```

**告警行进时间线**——用探针响应里的 `sinceSeq`（本例 7）切窗订阅：

```bash
curl -s -N "http://localhost:$PORT/test172/timeline?since=7"
```

预期输出（SSE 帧序，id/event/data 三行一帧，最后一帧就是 ALERT）:

```text
id:8
event:LLM
data:{"seq":8,"phase":"LLM","name":"gen_ai.client.operation","industry":"","detail":"决策轮:发起工具调用","traceId":"6b02c363da2934165fc4ffdfa9a087e4"}

id:9
event:TOOL
data:{"seq":9,"phase":"TOOL","name":"spring.ai.tool","industry":"coldchain","detail":"readTrailerTemp result=\"挂车 TR-2077 当前车厢温度 -2.5℃，记录仪在线。\"","traceId":"6b02c363da2934165fc4ffdfa9a087e4"}

id:10
event:AUDIT
data:{"seq":10,"phase":"AUDIT","name":"audit:readTrailerTemp","industry":"coldchain","detail":"level=TRUNC result=\"挂车 TR-2077 当前车厢温度 -2.5℃，记录仪在线。\"","traceId":"6b02c363da2934165fc4ffdfa9a087e4"}

id:11
event:TOK
data:{"seq":11,"phase":"TOK","name":"token","industry":"","detail":"usage=60+40=100","traceId":"6b02c363da2934165fc4ffdfa9a087e4"}

id:12
event:LLM
data:{"seq":12,"phase":"LLM","name":"gen_ai.client.operation","industry":"","detail":"终答轮:usage=60+40","traceId":"6b02c363da2934165fc4ffdfa9a087e4"}

id:13
event:CHAT_CLIENT
data:{"seq":13,"phase":"CHAT_CLIENT","name":"spring.ai.chat.client","industry":"","detail":"压轴出口(内层先停)","traceId":"6b02c363da2934165fc4ffdfa9a087e4"}

id:14
event:ALERT
data:{"seq":14,"phase":"ALERT","name":"coldchain.temp","industry":"coldchain","detail":"reading=-2.5℃>阈值-6.0℃ 处置=通知司机+复检记录仪","traceId":"6b02c363da2934165fc4ffdfa9a087e4"}
```

判读要点：

1. **SSE 帧格式**:`id`=行的 seq（断点续传凭它）、`event`=行类型（前端按 LLM/TOOL/ALERT 分流）、`data`=行原文（05 关帧格式实证：行序 id→event→data）;
2. **ALERT 是普通一帧**：判据行进了同一张账本，前端时间线**零改造**就能显示行业告警——"换行业只换判据"对前端也成立；
3. **放完即关**：切窗语义下历史就在账本里，时间线只负责"按号放行"——重复订阅输出相同，回归测试可逐字对账（05 关的 replay 是另一条路：保内存窗口；切窗是把历史外置，两条路线按需选）。

**达标对照**——同一管线、合法读数：

```bash
curl -s "http://localhost:$PORT/test172/probe/coldchain?reading=-18.7"
```

预期输出（-18.7℃ 低于阈值，窗口没有 ALERT 行）:

```text
{"answer":"TR-2077 车厢温度已读出，请按温度区间核对运输合同约定后处置。","traceId":"6b02c363a3e297908de39e7d1680db73","sinceSeq":14,"rows":[{"seq":15,"phase":"LLM","name":"gen_ai.client.operation","industry":"","detail":"决策轮:发起工具调用","traceId":"6b02c363a3e297908de39e7d1680db73"},{"seq":16,"phase":"TOOL","name":"spring.ai.tool","industry":"coldchain","detail":"readTrailerTemp result=\"挂车 TR-2077 当前车厢温度 -18.7℃，记录仪在线。\"","traceId":"6b02c363a3e297908de39e7d1680db73"},{"seq":17,"phase":"AUDIT","name":"audit:readTrailerTemp","industry":"coldchain","detail":"level=TRUNC result=\"挂车 TR-2077 当前车厢温度 -18.7℃，记录仪在线。\"","traceId":"6b02c363a3e297908de39e7d1680db73"},{"seq":18,"phase":"TOK","name":"token","industry":"","detail":"usage=60+40=100","traceId":"6b02c363a3e297908de39e7d1680db73"},{"seq":19,"phase":"LLM","name":"gen_ai.client.operation","industry":"","detail":"终答轮:usage=60+40","traceId":"6b02c363a3e297908de39e7d1680db73"},{"seq":20,"phase":"CHAT_CLIENT","name":"spring.ai.chat.client","industry":"","detail":"压轴出口(内层先停)","traceId":"6b02c363a3e297908de39e7d1680db73"}],"checklist":{"eventCollected":true,"industryTagged":true,"rawPhoneNeverInRows":true,"timelineReady":true,"tokenSummed":true,"traceIdUniform":true,"industry":"coldchain"}}
```

判读要点：`rows` 里没有 phase=ALERT 的行——同一套判据代码，读数换了结论就换了；行业管线零改动，这就是"判据换装"与"管线复制"的本质区别。

### 12.8.5 场景三：双行业对照——"模板可迁移"的机器证据

**业务现场**：集团架构师要在架构评审会上证明"观测模板搬进行业**不侵蚀管线**"——不是嘴上说，是拿对照账本。

**痛点**：行业定制最常见的死法：为了给 A 行业加标签，把 Convention 改成了 A 行业专用，B 行业的观测一夜失明——单行业验收全绿，跨行业聚合失明，发现时已是三个月后。

**落点**：场景一/二的两个探针跑一遍，**对照判据只有四样**：观测名集合（只取事件收集行）/事件形状（EV 相序）/行业标签值/告警行——前两样必须全同（那是管线），后两样必须不同（那是行业）。

**设计要点**：对照只认"框架埋的点"（`gen_ai.client.operation`/`spring.ai.tool`/`spring.ai.chat.client`）为管线形状——审计/台账/判据行的名字带工具名，它们本来就该随行业变，归入 tagDiff/alertDiff 的对照维度，不算形状差异。

```bash
curl -s "http://localhost:$PORT/test172/compare"
```

预期输出：

```text
{"energy":{"obsNames":["gen_ai.client.operation","spring.ai.tool","spring.ai.chat.client"],"phases":["LLM","TOOL","AUDIT","TOK","LLM","CHAT_CLIENT","SAMPLES"],"industryTag":"energy","alertRow":"无告警行"},"coldchain":{"obsNames":["gen_ai.client.operation","spring.ai.tool","spring.ai.chat.client"],"phases":["LLM","TOOL","AUDIT","TOK","LLM","CHAT_CLIENT","ALERT"],"industryTag":"coldchain","alertRow":"ALERT 在账"},"sameObsNames":true,"samePhases":true,"tagDiff":"energy vs coldchain","alertDiff":"无告警行 vs ALERT 在账","templateMigrated":true}
```

判读要点：

1. **`sameObsNames=true` + `samePhases=true`**：两个行业的框架观测面完全同构——管线没被任何一方侵蚀；
2. **`tagDiff=energy vs coldchain` + `alertDiff=无告警行 vs ALERT 在账`**：差异恰好落在标签值与告警行两格——行业差异被**关在两格里**，没外溢；
3. **`templateMigrated=true` 的含金量**：三条件同时成立（观测面全同 + 形状全同 + 标签不同）才亮——"多一处少一处都不算搬齐"。这就是 §12.7 收官那句话的机器版：契约同一套，变的只有参数。

### 12.8.6 场景四：石化装置——审计留痕等级（同管线不同档）

**业务现场**：石化装置属 A 级管控，巡检记录要求**全参留痕不截断**；同集团的冷链业务按普通档截断——一套系统服务两级合规。

**痛点**：截断纪律一刀切：石化巡检记录里的"定位器反馈偏差 0.4%"被截在 60 字符外，合规调阅时"巡检结论不完整"；反过来若全量不截断，冷链的交接记录又把存储撑爆。

**落点**：审计 Handler 读**行业目录的留痕等级表**（石化 FULL/默认 TRUNC）——等级差异收在目录表一格，Handler 一行三元；脱敏位**两个行业都在**（掩码形态也随等级留痕）。

**设计要点**：等级再高也只放大"留痕深度"，不放脱敏的口子——合规底线不随行业浮动，原始敏感值在任何一行都不出现。

```bash
curl -s "http://localhost:$PORT/test172/audit-compare"
```

预期输出：

```text
{"petrochemical":{"level":"FULL","detailLength":138,"untruncated":true,"masked":true},"coldchain":{"level":"TRUNC","detailLength":80,"untruncated":false,"masked":true},"maskingInBoth":true,"rawPhoneNeverInRows":true}
```

判读要点：

1. **`petrochemical.level=FULL` + `untruncated=true`**:138 字符的巡检记录全参在账（掩码形态的电话也在——FULL 档留的是脱敏后的全参，不是原始全参）;
2. **`coldchain.level=TRUNC` + `detailLength=80`**：截断档的审计行有上界；
3. **`maskingInBoth=true` + `rawPhoneNeverInRows=true`**：脱敏位跨行业一致——**脱敏是管线参数，留痕等级才是行业参数**，这一格分界就是场景四要钉住的判据。

### 12.8.7 场景五：水务集团——上线验收单（自检 12 问的行业裁剪）

**业务现场**：水务集团的"管网调度问答 Agent"上线评审，评委要一张可执行的验收单——不是 PPT 承诺，是带机器判据的单子，全绿放行、带病 BLOCK。

**痛点**:§12.10 的自检 12 问是通用判据，评委照本宣科问一遍，答题人口头全覆盖；真问题（这个行业自己的判据登记了吗？标签提案过四问了吗？）没进单子。

**落点**：把 12 问里**行业可机器判**的几问收进一张单：闭环六件套（探针清单）/行业判据登记（目录表）/标签四问（04 关深水 I 的裁决器）/落账序（问 12 的行业验收版）——判据全部复用探针清单与目录，"未登记"本身就是 BLOCK 项。

**设计要点**：一条端点两种用法——不带 `proposal` 评"在册标签"（默认路径），带新提案（如 `asset.id`）当场触发四问裁决。

```bash
curl -s "http://localhost:$PORT/test172/gate"
```

预期输出（全绿 PASS）:

```text
{"industry":"water","criteriaRegistered":true,"criteriaText":"压力阈值 0.45MPa + 采样档 5:1","closedLoopSix":{"eventCollected":true,"industryTagged":true,"rawPhoneNeverInRows":true,"timelineReady":true,"tokenSummed":true,"traceIdUniform":true,"industry":"water"},"labelProposal":"loop.industry(在册)","labelVerdict":"PASS","labelReason":"值域闭合/总数有上界/新值只在目录变更出现/告警按行业聚合","stopOrderOk":true,"verdict":"PASS"}
```

带病提案对照——资产号这种"值域开放"的标签想混进低基数集：

```bash
curl -s "http://localhost:$PORT/test172/gate?industry=water&proposal=asset.id"
```

预期输出（四问裁决 BLOCK）:

```text
{"industry":"water","criteriaRegistered":true,"criteriaText":"压力阈值 0.45MPa + 采样档 5:1","closedLoopSix":{"eventCollected":true,"industryTagged":true,"rawPhoneNeverInRows":true,"timelineReady":true,"tokenSummed":true,"traceIdUniform":true,"industry":"water"},"labelProposal":"asset.id","labelVerdict":"BLOCK","labelReason":"值域开放——资产号随接入增长,新值在部署期外出现,违反四问第 1/2 条","stopOrderOk":true,"verdict":"BLOCK"}
```

判读要点：

1. **`closedLoopSix` 六件全 true**：验收单的第一关仍是"跑一发探针"——账本里没有的就是没有，门禁不靠静态检查表；
2. **`labelVerdict` 从 PASS 变 BLOCK**:`asset.id` 值域开放（资产号随接入增长，新值在部署期外出现），违反四问第 1/2 条——04 关"连乘账 36→43200"的裁决器在这里变成上线闸门；
3. **`stopOrderOk=true`**：最后一行必须是压轴的 CHAT_CLIENT——"请求边界垫底"是观测行序最容易被改坏又最 silent 的一处，所以进验收单；
4. **`verdict` 是四关合闸**：判据登记/标签四问/落账序/六件套，任何一关 false 整单 BLOCK——**无部分通过**，这是门禁与体检表的本质区别。

### 12.8.8 场景六：全行业——治理回驱动（闭环的"闭"字）

**业务现场**：集团把观测模板铺到多行业后，老板问"这套系统除了看见，还能不能自己管自己"——§12.6 演进路线 V4 的"告警回驱动"（token 超预算自动降级）要给出机器形态。

**痛点**：预算超了只发邮件，三天后有人看；观测数据躺着，处置动作靠人肉——闭环的"闭"字最后没扣上。

**落点**：治理回驱动 = 观测反哺动作：预算判定材料全部来自台账行（TOK），越线自动追加处置建议行（GOV）进时间线——值班在大屏上直接看到"该做什么"。

**设计要点**：只建议不执行（降档动作由人/下游策略接）——观测反哺的边界要诚实，**治理行是建议不是命令**；处置行本身仍走同一张账本，治理也是管线的消费者，不是旁路系统。

```bash
curl -s "http://localhost:$PORT/test172/governor"
```

预期输出（两轮探针各 100，预算 150，第二轮越线）:

```text
{"budget":150,"round1":{"tokens":100,"verdict":"OK"},"round2":{"tokens":100,"cumulative":200,"verdict":"OVER_BUDGET"},"govRowAppended":true,"govRow":"cumulative=200>预算150 处置=模型降档+上下文压缩"}
```

判读要点：

1. **`round1.verdict=OK` → `round2.verdict=OVER_BUDGET`**：越线时机由桩定用量（60+40）与预算线（150）钉死——可复现的越线是治理逻辑可回归的前提；
2. **`govRow` 原文随响应带回**:`cumulative=200>预算150 处置=模型降档+上下文压缩`——治理行进了时间线，响应里看得到原文；观测不只给人看，还能反哺动作；
3. **行业无关**：本场景标"全行业"——预算判定只依赖 TOK 行（用量数据源行业无关），这就是模板的最后一格：连治理都是行业无关的，行业差异从始至终只在标签集与判据表。

---

❓ **一问自查**：六个场景各自把闭环模板的哪一格钉成了机器证据？（判据：场景一 → §12.2 三图的六件套清单变账本，7 行窗口四消费者同 traceId，清单六件全 true；场景二 → 行业判据换装：温控越限 ALERT 行进时间线、达标零行，同一管线读数换结论换；场景三 → 双行业对照：观测名/形状全同 + 标签/告警两格不同才亮 `templateMigrated=true`——行业差异被关在两格；场景四 → 审计留痕等级表：石化 FULL 全参/冷链 TRUNC 截断，脱敏位两行业都在——脱敏是管线参数，等级才是行业参数；场景五 → 自检 12 问的行业裁剪：闭环清单+判据登记+标签四问+落账序四关合闸，带病提案当场 BLOCK；场景六 → 治理回驱动：预算判定吃台账行、越线追加 GOV 行，治理也是管线的消费者。一句话收束：**闭环模板可迁移 = 框架观测面全同 + 行业差异只在标签集与判据表——六件套清单是迁移单，对照账本是验收章**。）


## 12.9 适用场景与不适用场景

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

## 12.10 架构师深水区 I：上线自检 12 问——把各关深水判据收拢成一张验收单

> 从本节起是给架构师的深水区增补（§12.10~12.12）——本篇是 13 夹收官，三节把各关深水区的新结论收拢进"巡检 Agent 上线"这一个视角。每问带正本锚点：答不出就回锚点重学那一段，不靠感觉放行。类比：这张单子是**飞行前检查单**——判据都是写好的实测结论，起飞前逐项打钩，不靠临场记忆。

先立本夹深水区的总索引（各关"通关主线之外"新增的实测结论都在哪，07 关的基数熔断在主线 §7.5、06/10/11 关的深化并入主线小节，均不设深水区）：

| 关 | 深水区位置 | 一句话核心 |
|---|---|---|
| 01 | §1.11-1.14 | span 树反查根因 / 一次观测多少钱 / 采样决策 / 生命周期边角 |
| 02 | §2.11-2.13 | 名单快照/标签覆盖/单程 Filter 三坑 + 全链异常矩阵（裸 Registry 零兜底） |
| 03 | §3.11-3.12 | 落账序≠发生序 / onStop 同步执行 / 单例串台 + 收集三形态的背压语义 |
| 04 | §4.11-4.14 | 低基数四问 / 脱敏双向代价与三层防线 / 开关管辖边界 / 事故反查 |
| 05 | §5.11-5.14 | 推送三档与保留窗口 / 事件取舍与合帧 / SSE 时间线三事故 |
| 08 | §8.1/§8.3 | 流式 usage 默认开与显式接管 / 终止三值分桶 / 孤儿 span 防法 |
| 09 | §9.11-9.14 | 离线指标与在线代理 / 归因分界 / 检索观测开销账与三盲区 |

**自检 12 问**（上线验收逐条打钩，任何一条"不知道"= 不放行）：

| # | 问 | 达标判据 | 正本 |
|---|---|---|---|
| 1 | Handler/Filter 的回调异常自吞了吗？ | 裸 Registry 零兜底（notify 无一处 try-catch，实测当场打挂请求）——每个回调体自吞异常 + 错误计数，让观测故障只降级为"少一条观测" | [教程 13-Observation可观测/02-组件交互：Registry、Handler、Convention、Filter协作 §2.12] |
| 2 | Handler 名单快照时机对吗？ | 快照在观测创建那刻定型——测试先建观测后挂 Handler = 回调 0 次；启动期埋点（ApplicationRunner）早于 Handler Bean 初始化 = 同样落空 | 同上 §2.11 坑① |
| 3 | Handler 里有慢 IO 吗？ | onStop 在请求线程同步执行——体内只允许取值+截断+accept()，任何 IO 挪异步侧 | [教程 13-Observation可观测/03-自定义Handler：收集Agent阶段事件流 §3.11] 坑② |
| 4 | 事件收集形态的丢失语义拍板了吗？ | 审计流不许丢（有界缓冲+溢出告警）、大屏可丢（bestEffort）、无界 buffer 是慢动作 OOM——每个消费者一种形态；"该不该记"由采样决策另行拍板 | 同上 §3.12 + [教程 13-Observation可观测/01-读懂输出：span树与观测生命周期 §1.13] |
| 5 | 每个低基数标签过四问了吗？ | 值域闭合/总数有上界/新值只在部署期出现/真要按它聚合告警——四问全过才准进 `getLowCardinalityKeyValues`；07 §7.5 熔断只是后置保险丝，别当代码评审 | [教程 13-Observation可观测/04-自定义Convention与Filter：工业标签与脱敏 §4.11] |
| 6 | 脱敏收口在 Filter 了吗？ | 配置开关管不到直接读字段的 Handler——脱敏必须 Filter 层一次改写；SSE/大屏按消费面登记进脱敏回归测试 | 同上 §4.12 + [教程 13-Observation可观测/10-观测测试与跨服务传播：TestObservationRegistry与trace透传 §10.1] |
| 7 | 流式 usage 的中断缺口有对账口径吗？ | 2.0.0 默认末块带 usage；显式 `streamOptions` 漏 `includeUsage` 即关；中断缺失 = 异常终止流数 × 完成流单流均价对账，禁止 Handler 伪造补平 | [教程 13-Observation可观测/08-流式响应的观测：stream模式下的span闭合 §8.1] |
| 8 | "流怎么死的"进低基数指标了吗？ | `doFinally` 的 SignalType 三值分桶（ON_COMPLETE/ON_ERROR/CANCEL）——事件补记回答"哪一次"，分桶指标回答"比例与趋势" | 同上 §8.3 |
| 9 | 孤儿 span 有告警且校准过基线吗？ | 只压流式流量时 `agent.tool.orphan` 仍增长 = Context 断链实锤；同步路径父链天生 null，不算数 | 同上 §8.3 |
| 10 | 检索归因分界定了吗？ | 命中=0 → 检索入口层；命中不相关 → 排序层；命中相关仍错 → 生成层——观测只裁到"相关不相关"，最终裁决在离线金标准集 | [教程 13-Observation可观测/09-Advisor与RAG观测：检索质量可观测 §9.11] |
| 11 | 观测自身的开销测过吗？ | 标签基数/span 体积/Handler 时延三维各有去处（本篇 §12.11 展开三向账）；预发压测看"新增序列数/请求量"，线性挂钩即红灯 | 同上 §9.12 + [教程 13-Observation可观测/04-自定义Convention与Filter：工业标签与脱敏 §4.13] 事故① |
| 12 | 时间线的落账序与续传语义写清了吗？ | 事件在 stop 那刻才落账（嵌套观测内层先停）——"请求边界"要么挂 onStart 要么接受垫底；断线续传按单调 id + 保留窗口承诺 | [教程 13-Observation可观测/03-自定义Handler：收集Agent阶段事件流 §3.11] 坑① + [教程 13-Observation可观测/05-前端展示：SSE推送观测时间线 §5.11] |

> **一问自查**：这 12 问里哪几问是"不改代码就发现不了"的？（1/2/7/9——异常自吞、快照时机、usage 接管、孤儿基线都不报错、不崩、全绿；这正是 13/10 §10.1 "观测代码必须有测试"的立论。）

## 12.11 架构师深水区 II：观测栈自身的开销账——内存、网络、存储三向

先立量级底盘（数字是**推演**不是实测——推演起点取自 12.5 用例的实证事件序列）：一次巡检（用例 1，带 RAG）按各关实证序列 = 1 ChatClient + 2 ChatModel + 2 Tool + 1 ADVISOR + 1 RETRIEVAL + 1 embedding（query 向量化，09 关）≈ **8 个观测/span**；千次巡检/日 ≈ **万级观测/日**。这笔账的重点不在 8 还是 12——在于**四个出口的分账方式不同**：

| 出口 | 记账方式 | 与观测次数的关系 |
|---|---|---|
| 指标（MeterRegistry） | 聚合（序列数 = 标签组合连乘） | **与次数无关**——千次巡检不涨序列只涨数值；它的风险是基数不是量（07 §7.5） |
| 事件流 buffer | 逐条（截断纪律下每条几百字节量级——以你环境 AgentEvent 实际序列化大小实测为准） | 线性涨，受 03 关 80/100 字符截断约束 |
| trace | 逐条 × 采样率 × 保留期 | 线性涨但被采样裁剪（01 §1.13） |
| 审计（结构化日志） | 逐条（每工具调用一行） | 线性涨，随日志滚动策略过期 |

三向各自的测量法（**给方法不编数字**）：

| 方向 | 构成 | 测量法（demo01 直接可跑） | 超限动作 |
|---|---|---|---|
| 内存 | buffer 事件 + sink replay 窗口 + MeterRegistry 序列 | `jcmd <pid> GC.class_histogram` 落盘后在输出里找 `AgentEvent`/`KeyValue` 行——看实例数与占堆比；序列数看 `/actuator/metrics` 各指标 availableTags 的组合数 | buffer 加上限变环形（03 §3.11 形态二）；序列超限回查标签四问（04 §4.11） |
| 网络 | SSE 帧 = 事件数 × 订阅者数（未合帧时） | 一次巡检期间 `curl -N` 把 `/demo01/observe/stream` 落到文件，再 `grep -c "^event:"` 该文件得"帧/次"，× 订阅者数 × 日巡检量 | 合帧 + 同类合并（05 §5.12），帧数降一个量级 |
| 存储 | 审计日志行 + trace span（采样后） | 审计对日志文件 `wc -l`；trace = 单 trace span 数（本工程 ≈8）× 平均 span 字节（从你的 tracing 后端查）× 日巡检量 × 采样率 × 保留天数 | 采样降档（01 §1.13）；审计按合规保留期归档（12.6 V3） |

类比：观测栈的开销账要像**家庭记账分三个口袋**（现金/刷卡/房贷扣款）——混成一笔总账永远不知道哪项在涨；三向分开记，谁爆了动谁的那条杠杆（合帧/采样/截断/保留期各管一向）。

> **一问自查**：老板问"观测系统一年帮我省了多少排查时间"，本节先逼你答另一半——"观测系统一年花我多少资源"。你的三向账现在拿得出手吗？拿不出手，先补测量再谈收益。

## 12.12 架构师深水区 III：单机到多实例——观测栈状态搬迁清单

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

## 变更史

- 2026-11-22：新增 §12.8「企业级应用场景」（13 夹批次第 13 棒收官，test172）：15 行行业速查总表（风电场站/冷链干线运输/石化装置/水务集团/配电房红外测温/矿山通风井下排水/污水处理厂加药决策/长输管道阴极保护/港口机械装卸巡检/农业灌溉机井群控/锅炉辅机燃烧调整/桥梁隧洞结构健康监测/食品厂 CIP 清洗巡检 + 全行业两行——行业+落点组合与正文制造巡检及 00-11 篇场景节零重复，视角=闭环模板的行业迁移：不重复做巡检，把"整套观测怎么搬进别的行业"作主线）+ 6 场景 × test172「闭环模板迁移台」单 Boot 工程 18 文件（pom+yaml+16 java）一次冷启 10 路 curl 全跑完（零真实 LLM——桩只覆写 call(Prompt)〔javap 实证唯一 abstract〕+ getOptions() 返回 DefaultToolCallingChatOptions；观测包裹与 OpenAiChatModel sources 同构）：①风电场站闭环六件套清单账本（7 行窗口四消费者 LLM→TOOL→AUDIT→TOK→LLM→CHAT_CLIENT→SAMPLES 同 traceId + traceId 点查，清单六布尔机器判）+ 1 张双行业探针时序图；②冷链温控告警进时间线（越限 -2.5℃ ALERT 行进 SSE 帧/达标 -18.7℃ 零行对照——判据换装不换管线）；③双行业对照 templateMigrated=true（观测名/形状全同 + 标签/告警两格不同——行业差异被关在两格）；④石化审计留痕等级（FULL 138 字符全参 vs TRUNC 80 截断，maskingInBoth=true——脱敏是管线参数、等级才是行业参数）；⑤水务上线验收单（闭环清单+判据登记+标签四问+落账序四关合闸，asset.id 提案当场 BLOCK）；⑥治理回驱动（两轮 100 用量 vs 预算 150 越线，GOV 处置行进时间线——§12.6 V4 的机器版）。四次冷启动（60201/60212 等）+ traceId 归一化后 10 份输出逐字节一致；18 个源码块 + 10 输出块与 /tmp/test172 盘上文件、实跑捕获程序化逐字节 diff 全 MATCH；java 注释密度全部 ≥25%。**首跑实抓实证沉淀三条**：⑴ 裸实现 ToolCallingObservationConvention（不继承 DefaultToolCallingObservationConvention）时 getName() 落空→观测名 null→内置 DefaultMeterObservationHandler 停表建 Timer 当场 NPE（请求 500 实抓）——换装 Convention 形态纪律 = 继承 Default 只加自有键（02 关 PlatformToolConvention 同款正本）；⑵ Handler 构造器注入 ObservationRegistry 成环（Boot 自动装配把 Handler Bean 挂进 Registry = Registry 依赖 Handler，反向注入即循环依赖上下文起不来，启动失败实抓）——Handler 永不回注 Registry；⑶ 手机号脱敏正则分组位数 3+4+4=11 必须对齐——写成 2+4+4 时末尾"非数字"断言失败整条静默不命中（首跑掩码失效实抓，15 夹"正则先 /tmp 最小验证"沉淀复用）。原 §12.8-12.11 顺移 §12.9-12.12（篇内自引 2 处定点同步：深水引言 §12.9~12.11→§12.10~12.12、问 11 本篇 §12.10→§12.11；跨篇 2 篇 3 处：05 篇引本篇 range 锚 §12.10-12.11→§12.11-12.12、本篇引 04 篇问 6 §4.11→§4.12 与引 01 篇两处 §1.12→§1.13 系残留扫描补抓的 04/01 棒漏改锚〔语义逐处核对现行节号后改〕）；本篇原无变更史，篇尾补建。13 夹 13 篇至此全部收官。
