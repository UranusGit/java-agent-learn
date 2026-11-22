# 前端展示：用 SSE 把观测事件推给页面

> **定位**：你要的第三层——**展示到前端**。这一关把 03 关的事件收集升级为**实时推送**：`AgentEventCollector` 写入时同步发到 Sinks（进程内广播），新增 SSE 端点 `/demo01/observe/stream`，前端（React）订阅后渲染成"Agent 执行时间线"。工业价值：运维大屏上，工程师实时看到巡检 Agent 正在查哪台设备、等哪个 LLM 响应。
>
> **前置阅读**：[教程 00-Agent基础与核心/03-工具调用]、[教程 05-SpringAI核心机制/08-SSE流式通信]、[教程 10-React前端与AgenticUI/02-React与SSE流式UI]。


## 5.1 架构：从"拉"到"推"的最小改动

03 关是**拉模式**（前端轮询 `/events`）。推模式只需在收集器里加一个 `Sinks.Many`：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    subgraph 服务端
        R["ObservationRegistry"] --> C["AgentEventCollector<br/>onStop 抽取"]
        C --> S["Sinks.many().replay().limit(64)<br/>进程内广播（近期回放）"]
        C --> B["内存buffer<br/>(保留，兜底/审计)"]
        S --> E["GET /demo01/observe/stream<br/>SSE 端点"]
    end
    E -->|text/event-stream| F["React 页面<br/>EventSource + 时间线UI"]
```

设计决策：

- **`replay().limit(N)` 而非 `multicast()`**：新订阅者先收到最近 N 条（进页面即可见"刚发生过什么"），之后实时推。工控大屏断线重连（EventSource 自动重连）后不丢上下文——呼应 [教程 11-企业级架构主干/05-多页面流式响应与会话管理] 的断线重连主题。
- **buffer 保留不删**：SSE 是"看"，buffer 是"查/审计"——两种消费形态并存，别为了推把存砍了。

一条完整的订阅-推送-重连时序（回放分支 + 实时循环 + 断线重连分支，对应 5.5 测试的步骤 1/3/4）：

```mermaid
sequenceDiagram
    participant B as 浏览器(EventSource)
    participant S as SSE端点
    participant K as Sinks(replay 64)
    participant C as AgentEventCollector
    B->>S: GET /demo01/observe/stream
    S->>K: 订阅 sink.asFlux()
    alt 进程内已有历史事件
        K-->>B: 先回放最近 64 条以内（replay 语义）
    else 刚启动无历史
        K-->>B: 无回放，直接等实时
    end
    loop 巡检请求进行中
        C->>K: accept() 内 tryEmitNext(AgentEvent)
        K-->>B: event: agent-event（实时推）
    end
    opt 断线（关页面/网络闪断）
        B->>S: EventSource 自动重连
        S->>K: 重新订阅
        K-->>B: 再回放近期事件（上下文不丢）
    end
```

## 5.2 服务端代码：`AgentEventCollector` v2 完整文件

本关只改一个类——在 03 关 `accept()` 入口处接入 Sinks 广播（`AgentEvent`、其余 Handler 均不动）。**注意一个搬包动作**：从本关起观测类从 `demo.demo01.config` 迁入 `demo.demo01.obs` 包（config 包只留配置类，观测组件独立成包——03 关的 `AgentEventCollector.java` 文件要移动到新路径 `src/main/java/demo/demo01/obs/` 并改包声明），代码逻辑不变：

```java
// src/main/java/demo/demo01/obs/AgentEventCollector.java（本关完整版 v2）
package demo.demo01.obs;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import org.springframework.ai.chat.client.observation.ChatClientObservationContext;
import org.springframework.ai.chat.observation.ChatModelObservationContext;
import org.springframework.ai.tool.observation.ToolCallingObservationContext;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

@Component
public class AgentEventCollector implements ObservationHandler<Observation.Context> {

    private final ConcurrentHashMap<String, List<AgentEvent>> buffer = new ConcurrentHashMap<>();

    /** SSE 广播通道：新订阅者先回放最近 64 条，再实时推（断线重连不丢上下文） */
    private final Sinks.Many<AgentEvent> sink = Sinks.many().replay().limit(64);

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

    /** 事件唯一入口：入 buffer（留查/审计）+ 发 SSE（实时看）——03 关埋的口，本关长出血肉 */
    public void accept(AgentEvent event) {
        buffer.computeIfAbsent(currentGroup(), k -> new CopyOnWriteArrayList<>()).add(event);
        sink.tryEmitNext(event);   // 单请求内回调串行，无并发抢占；多请求并发的坑见下方注记
    }

    private String brief(String result) {
        if (result == null) return "null";
        return result.length() > 100 ? result.substring(0, 100) + "..." : result;
    }

    private String currentGroup() { return "default"; }

    public List<AgentEvent> drain(String group) { return buffer.getOrDefault(group, List.of()); }

    public List<AgentEvent> drain() { return drain("default"); }

    public Flux<AgentEvent> stream() { return sink.asFlux(); }
}
```

> 注意：`tryEmitNext` 在**多线程并发写**时会返回失败（`FAIL_NON_SERIALIZED`）。demo 单实例低并发下回调近似串行；若多请求并发明显，改用 `Sinks.many().multicast().onBackpressureBuffer()` 并对 emit 结果做 `EmitResult` 判断重试，或用 `sink.asFlux().publishOn(scheduler)` 收敛写入侧——这是 Reactor 的经典坑，工业落地时按实际并发模型选型。

规格卡：`Sinks.Many` 方法面（javap 实证，reactor-core 3.8.6）——这张表回答"广播通道的三个方法各管什么、并发抢占时能拿到什么"：

| 方法 | 签名 | 返回值 | 说明 |
|---|---|---|---|
| tryEmitNext | `tryEmitNext(T)` | `Sinks.EmitResult` | 非阻塞投递一条数据；不抛异常，成败看返回值——并发写时返回 `FAIL_NON_SERIALIZED` |
| emitNext | `emitNext(T, EmitFailureHandler)` | void | 投递并让失败策略交给 `EmitFailureHandler` 回调决定（重试/终止/兜底） |
| asFlux | `asFlux()` | `Flux<T>` | 取出订阅视图——SSE 端点返回的就是它 |

`EmitResult` 常量（javap 实证）：`OK`、`FAIL_NON_SERIALIZED`（并发抢占）、`FAIL_OVERFLOW`（背压溢出）、`FAIL_ZERO_SUBSCRIBER`、`FAIL_CANCELLED`、`FAIL_TERMINATED`。`Sinks.many().replay().limit(64)` 的语义：新订阅者先回放最近 ≤64 条再接实时，上限滚动淘汰——"断线重连不丢上下文"就是靠它实现的。

## 5.3 SSE 端点：`ChatController` v3 完整文件

```java
// src/main/java/demo/demo01/controller/ChatController.java（本关完整版 v3）
package demo.demo01.controller;

import demo.demo01.obs.AgentEvent;
import demo.demo01.obs.AgentEventCollector;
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
    private ChatClient client;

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

    @GetMapping(value = "/observe/stream", produces = "text/event-stream")
    public Flux<ServerSentEvent<AgentEvent>> observeStream() {
        return eventCollector.stream()
                .map(e -> ServerSentEvent.<AgentEvent>builder(e).event("agent-event").build());
    }
}
```

规格卡：`ServerSentEvent`（javap 实证，spring-web 7.0.8）——这张表回答"Builder 能配哪几个 SSE 帧字段、各自进报文的哪一行"：

| Builder 方法 | 签名 | 对应 SSE 帧字段 | 说明 |
|---|---|---|---|
| data | `data(T)` | `data:` 行 | 事件载荷，本关放 AgentEvent 序列化结果 |
| event | `event(String)` | `event:` 行 | 事件类型名——前端 `addEventListener` 按它分流（`agent-event`/`delta`/`done`） |
| id | `id(String)` | `id:` 行 | 帧序号，配合请求头 `Last-Event-ID` 可做精确续传 |
| retry | `retry(Duration)` | `retry:` 行 | 告知浏览器断线后的重连等待间隔 |
| comment | `comment(String)` | `:` 开头注释行 | 常作心跳保活，防中间代理掐空闲连接 |

静态工厂两个重载：`builder()`（空帧）与 `builder(T data)`（带载荷，本关用法）；构建产物只读，帧字段经 `id()/event()/retry()/comment()/data()` 访问器读出。版本差异：Spring Framework 6.x 此类在 spring-webflux jar，7.0 起挪入 spring-web jar——包名 `org.springframework.http.codec` 不变，import 与代码零改动。

## 5.4 前端（React 19，讲解用，源码你手写）

```jsx
// ObserveTimeline.jsx —— 核心 20 行
import { useEffect, useState } from "react";

export default function ObserveTimeline() {
  const [events, setEvents] = useState([]);
  useEffect(() => {
    const es = new EventSource("/demo01/observe/stream");
    es.addEventListener("agent-event", (msg) => {
      setEvents((prev) => [...prev, JSON.parse(msg.data)].slice(-100));
    });
    return () => es.close();          // 组件卸载断连
  }, []);
  return (
    <ul>
      {events.map((e, i) => (
        <li key={i}>[{e.phase}] {e.name} — {e.detail}</li>
      ))}
    </ul>
  );
}
```

> 「React 工程化与 SSE UI 细节 → [教程 03-WebFlux与响应式编程/05-WebFlux进阶实战 §工程化]、[教程 10-React前端与AgenticUI/02-React与SSE流式UI]」

## 5.5 测试：Postman 原生支持 SSE

| 步骤 | 操作 | 现象 |
|---|---|---|
| 1 建订阅 | Postman 新建请求 `GET http://localhost:8081/demo01/observe/stream`，点 **Send**（Postman 会识别 event-stream 并保持连接） | Body 面板进入等待，可能先收到最近的历史事件回放（`replay().limit(64)`） |
| 2 触发业务 | **另开一个请求标签页**：`GET http://localhost:8081/demo01/chat?prompt=现在几点？当前是什么班次？给交接记录写一句总结` | 返回正常结论 |
| 3 看推送 | 回到步骤 1 的标签页 | 逐条实时出现 `event: agent-event`，`data` 为 AgentEvent JSON，顺序 `CHAT_CLIENT → LLM → TOOL(getCurrentTime) → TOOL(getCurrentShift) → LLM` |
| 4 断线重连 | 手动断开再重发步骤 1 请求 | 先回放最近若干条再继续实时——验证 replay 语义 |
| 5 脱敏回归 | 检查 TOOL 事件的 detail | `temp` 字段为 `***`（04 关 Filter 在 SSE 链路同样生效——**一次加工处处安全**的实证） |

curl 等价：`curl -N "http://localhost:8081/demo01/observe/stream"`（`-N` 关闭缓冲）。

## 5.6 工业落地提醒（何时该超越本关方案）

| 场景 | 本关方案的问题 | 工业演进 |
|---|---|---|
| 多实例部署 | Sinks 是进程内的，连到 B 实例看不到 A 的事件 | Handler 里发 Redis Pub/Sub，SSE 端点订阅聚合 |
| 大屏 + 审计双受众 | 单一事件流无权限分级 | 观测事件按受众分 topic（脱敏版/完整版）|
| 长时间巡检任务 | replay(64) 不够回放 | 加会话维度分组 + 按时间段查询（buffer 升级为存储） |

事件量级与节流判据：高频 Agent（多工具轮次 + 流式）**单请求可产生数百个观测事件**，逐条推送对人是刷屏、对前端是 DOM 渲染压力。推送侧建议 `bufferTimeout` 合帧——200～500ms 窗口攒一批合并推送（人眼对 200ms 内的合并无感，渲染压力降一个量级）。**丢弃率是节流的红灯**：「缓冲满丢弃率」>0 即消费端跟不上生产端——先调大缓冲或拉长合帧窗口，仍满就降事件粒度（采样、只推关键阶段），不要让队列无限堆积。

架构不变的点：**Handler → 广播通道 → SSE** 这三层解耦。换 Redis 不改 Handler，加大屏不改 SSE 协议——这就是"代码简约、架构可落地"的含义。

## 5.7 本关沉淀

- 推送三件套：收集器内嵌 Sinks → SSE 端点（`text/event-stream`）→ 前端 EventSource；
- `replay().limit(N)` 兼顾实时与断线重连；`tryEmitNext` 的串行化前提要清楚；
- 观测数据出前端前的合规链路：Filter 脱敏 → Handler 抽取 → SSE 推送，层层收口。

**下一关**：把所有观测用 traceId 串成一条跨阶段链路。→ [教程 13-Observation可观测/06-Trace链路：traceId贯穿HTTP、LLM、工具与日志]

## 5.8 企业级应用场景


> **本节做什么**：§5.1-5.7 给了"观测怎么出门"的完整通路——收集器内嵌 Sinks（replay 回放）、SSE 端点、前端 EventSource 订阅，外加脱敏链路与双通道分工。这些是**机制**；本节把它们装进**观测时间线推前端的行业现场**：制造运维大屏逐帧对账、客服协作屏按 event 行分流、物流调度屏断线续传、医保审核大屏合规出屏、变电站高频巡检合帧、政务值班大屏开屏即见现状——六个场景同一件核心事：**让"Agent 正在干什么"以帧的形态活着到达人眼，且不重复、不缺段、不泄漏**。六重分工说清楚：与 §5.9 的分工——那边回答"该不该推"的选型判断题，本节回答"决定要推之后，各行业怎么落"的行业现场题；与 00-04 关场景节的分工——00 关是接入第一天的**看见**、01 关是看见之后的**读懂**、02 关是读懂之上的**治理**、03 关是治理之下的**存证**、04 关是存证之侧的**合规**，本关是合规之后的**出门**——观测数据从管道到屏幕的最后一段。六个场景的行业+落点组合与前五关零重复。
>
> **零真实 LLM 声明**：六个场景的"模型行为"由剧本化桩模型扮演（只有场景一/四走真观测总线，其余四场景是纯 SSE 推送基础设施），观测打点、帧序、合帧分批、续传补缺、脱敏改写全是确定性逻辑——每个 demo 照抄即可独立运行，输出可逐字复现（本批三次冷启动 + 重复订阅比对逐字节一致）。**帧序列逐字对账是本篇 demo 的天然强项**：SSE 帧是纯文本（`event:`/`id:`/`data:` 三类行），`curl -N` 落到文件就是账本——"推了什么、按什么序、带什么 id"不靠肉眼，靠 diff。

### 5.8.1 场景速查总表（按行业）


| 行业/业务线 | 现场：观测时间线要做的事 | 卡点：为什么"把事件全推出去"不成立 | 落点：本篇哪个机制接住 |
|---|---|---|---|
| 制造·工控运维大屏 | 巡检 Agent 查哪台设备、等哪个 LLM 响应，要逐条点亮在大屏时间线上 | 观测数据躺在 APM 里，值班室大屏拿不到——"看得见"先于"看得懂" | 收集器内嵌 Sinks → SSE 端点推送三件套，帧序逐字对账（§5.1/§5.2/§5.3，场景一） |
| 电商·客服工单协作屏 | 主管屏与坐席屏同看一轮工单处理；告警要与普通进度分开亮 | 告警混在时间线里被进度刷走；中间代理 60 秒掐空闲连接，屏老是静默掉线 | 帧 id/retry/comment + event 行分流（agent-event/phase-alert 两路，§5.3 规格卡，场景二） |
| 物流·干线调度监控 | 调度屏断线 30 秒重连，中间发生的调度事件不能丢也不能重 | 重连只给"订阅之后"的增量 = 失忆；全量重推 = 重复刷屏 | Last-Event-ID + 单调 id + 服务端存储补缺口（§5.11，场景三） |
| 医保·结算审核监控大屏 | 参保人姓名/手机号/凭证号随工具结果推到审核大屏 | 脱敏只做了 console 出口，SSE 端点是新的泄漏面——推出去就是传播 | Filter → 收集器 → SSE 合规链路，一次加工处处生效（§5.5 步骤 5，场景四） |
| 电网·变电站高频巡检 | 数百间隔轮询，单请求数百观测事件全量推给监控屏 | 逐条推送 = 人眼刷屏 + 前端 DOM 渲染被打爆（§5.6 量级账） | bufferTimeout 合帧 + 批内同 phase 折叠（§5.12，场景五） |
| 政务·城市运行值班大屏 | 大屏页面晚开 10 分钟，要立刻看到"现在进行到哪" | 增量推送开屏一片空白；全量重推成本随历史线性涨（§5.11 三档表） | 快照+delta 第三档策略：订阅先收快照再接 delta（§5.11，场景六） |
| 轨道交通·车载设备诊断 | 车载诊断 Agent 的观测事件要推回地面监控屏 | Sinks 是进程内的，多实例部署互不可见（§5.6 表第一行） | Redis Pub/Sub 聚合路标——换通道不改 Handler 的三层解耦（§5.6） |
| 银行·跨境汇款审核 | 审核时间线双受众：大屏实时看 + 审计事后查 | 为"看"砍掉"存"，审计断粮；为"存"砍掉"看"，大屏失明 | accept() 双写：sink 实时看 / `/events` 事后查，两形态互不替代（§5.2） |
| 机场·地服调度助手 | 同一时间线要推到值机口、廊桥、调度室多块屏 | 每块屏一份独立推送 = 事件数 × 屏数的重复开销 | Sinks 多订阅者共享一条流：一条广播，多端各取（§5.1 架构图） |
| 冷链仓储·温控巡检 | 温控告警事件与普通阶段事件混在同一条流里 | 告警被高频进度刷走，值班员漏看 = 事故 | event 行分流：告警单独一路 addEventListener（§5.3 规格卡，场景二同款） |
| 水产养殖·投喂监控 | 海上平台网络闪断频繁，EventSource 反复自动重连 | 重连后时间线重复出现两遍——没有 id 就没有去重依据（§5.13 事故③） | 帧 id: 行 + 前端按 id 幂等去重（§5.11 单调 id 第一步） |
| 油气管线·巡线机器人 | 巡线 Agent 的观测要出前端，途经坐标是商密 | 明文坐标推上大屏 = 商密出域；逐帧加工 = 漏一层就漏一处 | 脱敏收口在 accept() 出口前的 Filter 层，别指望前端自觉（§5.5/§5.13 事故②） |
| 供热·管网巡检问答 | 值班室想知道"Agent 活着吗"——长时间无 LLM 响应像死机 | 无心跳帧：代理掐线 + 用户以为页面死了，两头都误判 | retry/comment 保活与"活着感"（§5.3 规格卡，场景二 comment 帧同款） |
| 港口·集装箱闸口调度 | 每票放行指令的执行阶段实时上值班屏，盯"卡在哪一步" | 30 个闸口并发推，逐条刷屏值班员看不过来——丢弃率悄悄变红灯 | 事件取舍四档去向 + 合帧窗口是测出来的极值点（§5.12 取舍表/一问自查） |
| 全行业·观测出前端方案评审 | 评审"观测数据要不要推前端、推什么、断了怎么办" | "全推"与"不推"之外没有可执行的判据单，评审变成嗓门大战 | 四档去向取舍表 + 三档推送策略 + 续传 SLA 承诺进评审清单（§5.12/§5.11） |

### 5.8.2 重点场景 × 基础 demo：照抄就能跑


六个落地形态共用同一个 demo 工程：场景一/四走容器真总线（ChatClient + 工具循环 + 真观测总线，事件由收集器写进 Sinks 再推 SSE），场景二/三/五/六是纯 SSE 推送基础设施（事件是确定性演示数据，不走 LLM 链路）——一个 Boot 应用一次冷启、按场景次序 curl 全跑完。全部场景**零真实 LLM 调用**："模型行为"由剧本化桩模型扮演，观测打点、帧序、合帧分批、续传补缺、脱敏改写是纯确定性逻辑，输出可逐字复现。确定性有两道保险：场景四每轮触发先换新 sink（重复触发互不污染）；批帧/快照的聚合容器一律 `LinkedHashMap`/定序渲染（JSON 键序跨冷启动漂移是已知坑）。

> **demo 工程约定（四处逐字自洽）**：包根 `test.test165`、启动类 `ApplicationTest165`、路由前缀 `/test165/**`、profile 名与配置文件名 `application-test165.yaml` 逐字一致；工程号本身可以换（本篇 = **test165**），自洽不能破。端口写 `0` 由系统随机分配——启动日志出现 `INFO Netty started on port 57165 (http)` 后，执行 `export PORT=57165`，下文 curl 统一用 `http://localhost:$PORT/...`（57165 是本批实跑值，你的端口几乎必然不同，以你的启动日志为准；同一台机器可同时跑多个 demo 工程互不抢端口）。

骨架目录树（六个场景共用这一个工程）：

```text
test165/
├── pom.xml                                            # 公共件给出全文:Boot 4.1 parent + Spring AI BOM + webflux + actuator + client-chat
└── src/main/
    ├── java/test/test165/
    │   ├── ApplicationTest165.java                    # 启动类:挂 profile test165(骨架节给出全文)
    │   ├── config/
    │   │   ├── AgentStackConfig.java                  # 公共件:桩模型 Bean + 架在桩上的 ChatClient(挂两件行业工具)
    │   │   └── MaskingObservationFilterConfig.java    # 公共件:容器级脱敏 Filter(场景四的真总线走它)
    │   ├── controller/
    │   │   ├── ObserveStreamController.java           # 场景一:触发巡检 + SSE 端点(帧序列与重连回放)
    │   │   ├── FrameFieldController.java              # 场景二:帧字段全量(id/retry/comment/event 分流)
    │   │   ├── ResumeController.java                  # 场景三:Last-Event-ID 精确续传
    │   │   ├── CareAuditController.java               # 场景四:脱敏 Filter 之后的 SSE 帧(合规出屏)
    │   │   ├── BatchFrameController.java              # 场景五:bufferTimeout 合帧 + 批内折叠
    │   │   └── SnapshotDeltaController.java           # 场景六:快照+delta 第三档推送策略
    │   ├── obs/
    │   │   ├── AgentEvent.java                        # 公共件:观测事件契约 record(phase/name/detail)
    │   │   ├── AgentEventCollector.java               # 公共件:共享收集器 v2(buffer + Sinks replay(64) 双写)
    │   │   └── FollowupCollector.java                 # 公共件:场景四专管收集器(每轮独立 sink,只认随访工具)
    │   ├── stub/
    │   │   └── FakeChatModel.java                     # 公共件:剧本化桩模型(场景一/四的真总线驱动器)
    │   └── tool/
    │       ├── DeviceCheckTool.java                   # 公共件:设备读数查询(纯文本结果,场景一认领)
    │       └── FollowupTool.java                      # 公共件:结算单查询(JSON 结果带 PII,场景四认领)
    └── resources/
        └── application-test165.yaml                   # profile 配置(骨架节给出全文)
```

工程 pom.xml 全文（新建工程第一步；BOM 管理 Spring AI 2.0.0 全家桶版本）：

```xml
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 https://maven.apache.org/xsd/maven-4.0.0.xsd">
    <modelVersion>4.0.0</modelVersion>

    <groupId>test</groupId>
    <artifactId>test165</artifactId>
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
        <!-- WebFlux 栈:六个场景的 HTTP 出口(SSE 端点)全在这一个容器里(响应式栈,非 MVC) -->
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-webflux</artifactId>
        </dependency>
        <!-- Actuator:观测的钥匙——自动装配 ObservationRegistry,收集器 Handler 才有真总线可听 -->
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-actuator</artifactId>
        </dependency>
        <!-- Spring AI 客户端栈:ChatClient + advisor 链 + 工具循环,桩模型所在 ChatModel SPI,BOM 管版本 -->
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
  ai:
    tools:
      observations:
        include-content: false   # 层 0 源头开关(默认就是 false,这里显式写出便于对照):它只管官方"注入组件"——
                                 # 自定义收集器直读 getToolCallResult() 不经此开关,脱敏必须在 Filter 层收口(场景四)
```

启动类全文：

```java
// test/test165/ApplicationTest165.java —— 启动类:挂 profile test165,与 application-test165.yaml 逐字自洽
package test.test165;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication   // 组件扫描覆盖 test.test165 全部子包:config/controller/obs/stub/tool 全被收进来
public class ApplicationTest165 {
    // main 只做两件事:挂 profile、启动——启动类里不写业务,可运行的最小入口就是最好的入口
    public static void main(String[] args) {
        // 用代码方式挂 profile 而非写进 yaml:profile 名与配置文件名互为镜像,谁也不会漏。
        // 这样 yaml 里的 server.port: 0 等键只在 test165 profile 生效,不污染同一工程里的其他 demo
        SpringApplication app = new SpringApplication(ApplicationTest165.class);
        app.setAdditionalProfiles("test165");
        app.run(args);
    }
}
```

**公共件（七组，六个场景共用的地基——装配必须一次编译通过，所以先于场景一次给全，各场景只认领其中一份）**

**件 1｜观测事件契约：`test165/obs/AgentEvent.java`**。进 sink（实时看）与进 buffer（留查）的是同一份载体——§5.2 双写纪律的契约面。与正文 §5.2 的 `AgentEvent` 同形但**略去 `Instant` 时间戳字段**：SSE `data:` 行要逐字复现，时间戳逐次运行必然不同；帧的先后次序由到达顺序（或场景二/三的 `id:` 行）承载，演示数据与结论不受影响——生产版请把时间戳加回来。

```java
// test/test165/obs/AgentEvent.java —— 观测事件契约:进 sink(实时看)与进 buffer(留查)的是同一份载体
// 与正文 §5.2 的 AgentEvent 同形,但略去 Instant 时间戳字段:SSE data 行要逐字复现,时间戳逐次运行必然不同;
// 帧的先后次序由 SSE 的 id: 行(场景二/三)或到达顺序承载,演示数据与结论不受影响。生产版请把时间戳加回来。
package test.test165.obs;

/** phase = 阶段边界(CHAT_CLIENT/LLM/TOOL/ERROR),name = 阶段名或工具名,detail = 人读的事件摘要 */
public record AgentEvent(String phase, String name, String detail) {
}
```

**件 2｜共享收集器 v2：`test165/obs/AgentEventCollector.java`**。§5.2 完整版的同构移植：`accept()` 唯一入口双写（buffer + Sinks），`supportsContext` 认领三类框架观测——场景一的全部事件都出自它。

```java
// test/test165/obs/AgentEventCollector.java —— 共享收集器 v2:buffer(留查/审计) + Sinks 广播(实时推) 双写
// 与正文 §5.2 的 v2 同构:accept() 是唯一入口,入 buffer 与发 sink 在同一口子里完成——
// "实时看"与"事后查"两种消费形态并存,谁也不替代谁(§5.9 双受众)。场景一用它把观测事件推出 SSE。
package test.test165.obs;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import org.springframework.ai.chat.client.observation.ChatClientObservationContext;
import org.springframework.ai.chat.observation.ChatModelObservationContext;
import org.springframework.ai.tool.observation.ToolCallingObservationContext;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

@Component
public class AgentEventCollector implements ObservationHandler<Observation.Context> {

    /** buffer:留查/审计兜底——SSE 是"看",buffer 是"查",两种消费形态并存别为了推把存砍了(§5.1 设计决策) */
    private final ConcurrentHashMap<String, List<AgentEvent>> buffer = new ConcurrentHashMap<>();

    /** SSE 广播通道:新订阅者先回放最近 64 条再实时推——大屏断线重连不丢上下文(场景一的重连帧就靠它) */
    private final Sinks.Many<AgentEvent> sink = Sinks.many().replay().limit(64);

    /** 类型化认领:只认领三类框架观测——Advisor/HTTP 等其他观测从旁边过,互不干扰 */
    @Override
    public boolean supportsContext(Observation.Context context) {
        return context instanceof ChatClientObservationContext
                || context instanceof ChatModelObservationContext
                || context instanceof ToolCallingObservationContext;
    }

    /** stop 时字段已定型:在此抽取人读摘要。三类观测各抽各的,ERROR 单独留痕 */
    @Override
    public void onStop(Observation.Context context) {
        if (context instanceof ChatClientObservationContext) {
            accept(new AgentEvent("CHAT_CLIENT", "chat-client", "请求参数已送入"));
        } else if (context instanceof ChatModelObservationContext cm) {
            // prompt 摘要截 80 字:前端时间线要的是"在问什么",不是全文——全文进前端是合规事故(场景四的正题)
            String prompt = cm.getRequest().getContents();
            accept(new AgentEvent("LLM", "chat-model", "prompt摘要: " + prompt.substring(0, Math.min(80, prompt.length()))));
        } else if (context instanceof ToolCallingObservationContext tc) {
            accept(new AgentEvent("TOOL", tc.getToolDefinition().name(),
                    "参数=" + tc.getToolCallArguments() + " 结果=" + brief(tc.getToolCallResult())));
        }
    }

    /** 事件唯一入口:入 buffer(留查) + 发 sink(实时看)——出口唯一,取舍才收得住口(§5.12 的纪律) */
    public void accept(AgentEvent event) {
        buffer.computeIfAbsent("default", k -> new CopyOnWriteArrayList<>()).add(event);
        // demo 单请求内回调串行,无并发抢占;多请求并发的 FAIL_NON_SERIALIZED 坑见正文 §5.2 注记
        sink.tryEmitNext(event);
    }

    /** 结果摘要截 100 字:与正文 §5.2 同一条截断纪律——帧是给人看的,不是数据导出 */
    private String brief(String result) {
        if (result == null) return "null";
        return result.length() > 100 ? result.substring(0, 100) + "..." : result;
    }

    /** 事后查出口:buffer 全量(§5.9 双通道里的"查"那一头) */
    public List<AgentEvent> drain() { return buffer.getOrDefault("default", List.of()); }

    /** SSE 端点要的就是它:订阅视图(回放 + 实时) */
    public Flux<AgentEvent> stream() { return sink.asFlux(); }
}
```

**件 3｜剧本化桩模型：`test165/stub/FakeChatModel.java`**。00-04 关同款：只覆写 ChatModel 唯一抽象方法 `call(Prompt)`（javap 实证）与 `getOptions()`，每轮 call 包一层 ChatModel 观测——观测包裹与 OpenAiChatModel 同构，桩发出的 LLM 事件才进真总线。`getOptions()` 返回 `DefaultToolCallingChatOptions` 是成败关键：不覆写时 per-call 工具池被静默丢弃，工具循环根本不会发起 @Tool 调用，总线就收不到 TOOL 事件。

```java
// test/test165/stub/FakeChatModel.java —— 剧本化桩模型:替身替我们固定"模型行为",桩外全是真的
// 只覆写 ChatModel 唯一抽象方法 call(Prompt)(javap 实证 spring-ai-model 2.0.0)与 getOptions()。
// 队列剧本制(00-04 关同款):控制器按场景把整份 ChatResponse 队列塞进来,按入队顺序逐轮消费。
// getOptions() 返回 DefaultToolCallingChatOptions 是成败关键:不覆写时 per-call 的工具池被静默丢弃,
// 工具循环(ToolCallingAdvisor)根本不会发起 @Tool 调用——观测总线就收不到 TOOL 事件了。
package test.test165.stub;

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

    /** 注入容器里那支真 ObservationRegistry:桩发出的模型观测才进真总线,共享收集器才收得到 LLM 事件 */
    private final ObservationRegistry registry;

    /** Jackson 3 映射器:工具入参 JSON 由 record 序列化产出(线格式),不手写 JSON 字符串 */
    private final JsonMapper mapper;

    /** 剧本队列:控制器 scenario 前置 script(...),call 每进一轮弹一个;弹完兜底文字答复(防御) */
    private final Deque<ChatResponse> script = new ArrayDeque<>();

    /** 工具调用 id 计数器:多轮工具的 call id 逐个递增,协议层身份不重号(确定性演示数据) */
    private final AtomicInteger callSeq = new AtomicInteger();

    /** registry 由装配方传入:桩自己不取 Bean,保持"可脱离容器单测"的纯度 */
    public FakeChatModel(ObservationRegistry registry, JsonMapper mapper) {
        this.registry = registry;
        this.mapper = mapper;
    }

    /** 设剧本:整份替换(先清再入队)——每个场景自带完整剧本,重复 curl 同一端点输出逐字相同 */
    public void script(List<ChatResponse> responses) {
        script.clear();
        script.addAll(responses);
    }

    /** 剧本件①:纯文字答复(直答轮/汇总轮共用) */
    public ChatResponse text(String content) {
        AssistantMessage message = new AssistantMessage(content);
        // 用量不在本篇场景的收集面里(那是指标治理关的主题),metadata 留空、读取侧防御判空
        return new ChatResponse(List.of(new Generation(message)), ChatResponseMetadata.builder().build());
    }

    /** 剧本件②:发一个带参 tool_calls 决定——参数由调用方给 record,经映射器序列化成线格式 */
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
                // 首参 = 显式 Convention(恒非空:OpenAiChatModel sources 同款),这里用 Default 即可——
                // 本篇场景不玩标签换装,只要观测事件照常进总线
                .observation(new DefaultChatModelObservationConvention(), new DefaultChatModelObservationConvention(),
                        () -> obsContext, this.registry)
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
}
```

**件 4｜Agent 装配：`test165/config/AgentStackConfig.java`**。观测版 ToolCallingManager 显式装配：工具观测（`spring.ai.tool`）从这里发进真总线——共享收集器（场景一）与随访收集器（场景四）收到的 TOOL 事件都出自这一支。两件工具一次挂齐，每轮实际调谁由剧本的 tool_calls 决定。

```java
// test/test165/config/AgentStackConfig.java —— Agent 装配:桩模型 Bean + 架在桩上的 ChatClient(挂两件行业工具)
// 客户端栈(advisor 链、消息封装、工具循环)全是真的,只有"模型行为"由桩扮演。
// 观测版 ToolCallingManager 显式装配:工具观测(spring.ai.tool)从这里发进真总线——
// 共享收集器(场景一)与随访收集器(场景四)收到的 TOOL 事件都出自这一支。
package test.test165.config;

import io.micrometer.observation.ObservationRegistry;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.ToolCallingAdvisor;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import test.test165.stub.FakeChatModel;
import test.test165.tool.DeviceCheckTool;
import test.test165.tool.FollowupTool;
import tools.jackson.databind.json.JsonMapper;

@Configuration
public class AgentStackConfig {

    /** Jackson 3 映射器:全工程共用一支——工具返回 JSON、脱敏 Filter 读写全走它(线格式由序列化产出) */
    @Bean
    public JsonMapper jsonMapper() {
        return JsonMapper.builder().build();
    }

    /** 桩是本应用唯一的 ChatModel Bean:yaml 已排除 OpenAI 自动配置,容器里不存在真实供应商——
     *  "零真实 LLM 调用"是结构保证,不靠自觉 */
    @Bean
    public FakeChatModel fakeChatModel(ObservationRegistry registry, JsonMapper mapper) {
        return new FakeChatModel(registry, mapper);
    }

    /** ChatClient 架在桩上:registry 挂进客户端观测与工具观测,工具循环顾问
     *  (ToolCallingAdvisor,链上自动注册的唯一 ToolAdvisor)拿观测版 manager 执行 @Tool 并发工具观测。
     *  两件工具一次挂齐:场景一 deviceCheck(纯文本结果) / 场景四 followupTool(JSON 结果带 PII);
     *  每轮请求实际调谁由剧本的 tool_calls 决定,工具池只是"货架" */
    @Bean
    public ChatClient chatClient(FakeChatModel stub, ObservationRegistry registry, JsonMapper mapper) {
        ToolCallingManager manager = ToolCallingManager.builder()
                .observationRegistry(registry)     // 工具观测从真总线走,收集器才收得到 TOOL 事件
                .build();
        return ChatClient.builder(stub, registry, null, null,
                        ToolCallingAdvisor.builder().toolCallingManager(manager))
                .defaultTools(ToolCallbacks.from(new DeviceCheckTool(), new FollowupTool(mapper)))
                .build();
    }
}
```

**件 5｜场景四专管收集器：`test165/obs/FollowupCollector.java`**。它是"消费面"的实证载体：Filter 在 stop 中段改写后，它在 onStop 读到的已是掩码值——读到什么推什么上 SSE。每轮触发换一支新 sink（`newRound()`）：重复触发互不污染，订阅永远只见"当前这一轮"的帧。

```java
// test/test165/obs/FollowupCollector.java —— 场景四专管收集器:只收随访工具事件,每轮独立 sink
// 它是"消费面"的实证载体:Filter 在 stop 中段改写后,它在 onStop 读到的已是掩码值——
// 读到什么推什么上 SSE,没有第二次加工的机会(脱敏收口必须在 Filter,指望 Handler 自己脱 = 漏一层)。
// 每轮触发 newRound() 换一支新 sink:重复触发互不污染,订阅永远只见"当前这一轮"的帧。
package test.test165.obs;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import org.springframework.ai.tool.observation.ToolCallingObservationContext;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

@Component
public class FollowupCollector implements ObservationHandler<Observation.Context> {

    /** 只管随访工具:其余工具观测(DeviceCheck 等)从旁边过,归共享收集器管 */
    private static final String WATCHED_TOOL = "followupTool";

    /** 当前轮的广播通道:replay(16) 让"先触发后订阅"也能拿到本轮帧——这正是断线重连的机制(§5.11) */
    private volatile Sinks.Many<AgentEvent> currentSink = Sinks.many().replay().limit(16);

    /** 当前轮的 buffer:事后查出口(留查/审计那一头),与 sink 双写同源 */
    private final CopyOnWriteArrayList<AgentEvent> roundBuffer = new CopyOnWriteArrayList<>();

    /** 类型化认领:只认领工具观测;工具名过滤写在 onStop(认领阶段拿不到名字语义的取舍) */
    @Override
    public boolean supportsContext(Observation.Context context) {
        return context instanceof ToolCallingObservationContext;
    }

    /** stop 时字段已定型(Filter 已在中段改写):直读即终值——读到掩码值 = "一次加工处处生效"的机器证据 */
    @Override
    public void onStop(Observation.Context context) {
        if (context instanceof ToolCallingObservationContext tc
                && WATCHED_TOOL.equals(tc.getToolDefinition().name())) {
            accept(new AgentEvent("TOOL", WATCHED_TOOL,
                    "参数=" + tc.getToolCallArguments() + " 结果=" + tc.getToolCallResult()));
        }
    }

    /** 双写唯一入口:入 buffer(留查) + 发当前轮 sink(实时看)——与共享收集器同一条纪律 */
    public void accept(AgentEvent event) {
        roundBuffer.add(event);
        currentSink.tryEmitNext(event);
    }

    /** 开新一轮:换新 sink(旧轮的帧对新订阅者不可见) + 清 buffer——端点先复位再触发,重复 curl 逐字相同 */
    public void newRound() {
        this.currentSink = Sinks.many().replay().limit(16);
        this.roundBuffer.clear();
    }

    /** SSE 端点要的就是它:当前轮的订阅视图 */
    public Flux<AgentEvent> currentStream() { return currentSink.asFlux(); }

    /** 事后查出口:本轮 buffer 全量 */
    public List<AgentEvent> drain() { return List.copyOf(roundBuffer); }
}
```

**件 6｜容器级脱敏 Filter：`test165/config/MaskingObservationFilterConfig.java`**。场景四的合规正道（§5.5 步骤 5 的机制本座）：Filter 在所有 Handler 消费前执行，把 JSON 结果按字段判据重建一遍——收集器、SSE 推送、审计读到的都是同一份掩码值；非 JSON 结果（场景一的纯文本工具）不在处理范围。

```java
// test/test165/config/MaskingObservationFilterConfig.java —— 容器级脱敏 Filter:stop 前一次改写,处处生效
// 场景四的合规正道(§5.5 步骤 5 的机制本座):Filter 在所有 Handler 消费前执行,
// 把 JSON 结果按字段判据重建一遍(setToolCallResult 改写)——收集器、SSE 推送、审计读到的都是同一份掩码值。
// 非 JSON 结果(场景一的纯文本工具)不在处理范围:白名单重建的前提是"结构化"。
package test.test165.config;

import java.util.LinkedHashMap;
import java.util.Map;

import io.micrometer.observation.ObservationFilter;
import org.springframework.ai.tool.observation.ToolCallingObservationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

@Configuration
public class MaskingObservationFilterConfig {

    /** Filter 是否已动手的状态键:消费方可从 Context 里读它判断"这份结果过没过层 1"(§4.3 规格表同款) */
    public static final String MASK_APPLIED = "mask.filter.applied";

    /** 层 1 收口点:原地改写 + 返回同一实例(§4.3 最常用形态;返回新实例 = 后续管线拿到的是另一个 Context,坑) */
    @Bean
    public ObservationFilter settleMaskingFilter(JsonMapper mapper) {
        return context -> {
            if (context instanceof ToolCallingObservationContext tc) {
                String result = tc.getToolCallResult();
                // 只处理 JSON 结果:非 JSON(纯文本工具)跳过——白名单重建的前提是"结构化"
                if (result != null && result.trim().startsWith("{")) {
                    tc.setToolCallResult(maskSettleJson(result, mapper));
                    context.put(MASK_APPLIED, true);
                }
            }
            return context;   // 必须返回同一实例:Filter 链与 Handler 拿到的才是同一个 Context
        };
    }

    /** 字段判据表的可执行版(§4.12 正解):按字段名分级处置,不按值形状盲扫——
     *  LinkedHashMap 保序重建:输出键序跨冷启动漂移是已知坑(Map.of 键序未定义),逐字复现必须保序 */
    static String maskSettleJson(String raw, JsonMapper mapper) {
        Map<String, String> fields = mapper.readValue(raw, new TypeReference<LinkedHashMap<String, String>>() {
        });
        Map<String, String> masked = new LinkedHashMap<>();
        fields.forEach((key, value) -> {
            switch (key) {
                // 直接标识符三类必脱:姓名留首字、手机号留 3+4、凭证号全掩(掩码样式是"脱而不废"的最小可读性)
                case "patientName" -> masked.put(key, value.charAt(0) + "**");
                case "patientPhone" -> masked.put(key, value.substring(0, 3) + "****" + value.substring(value.length() - 4));
                case "credential" -> masked.put(key, "****");
                // 业务字段保留:结算审核大屏要看结论,关联键被脱掉就是脱过头(排障断链)
                default -> masked.put(key, value);
            }
        });
        return mapper.writeValueAsString(masked);
    }
}
```

**件 7｜行业工具两件套**（经 `ToolCallbacks.from(...)` 挂进 ChatClient 的 defaultTools）：场景一 `deviceCheck`（**故意返回纯文本**——演示脱敏 Filter 的 JSON 边界）、场景四 `followupTool`（JSON 结果带 PII）。

```java
// test/test165/tool/DeviceCheckTool.java —— 场景一:制造工控运维大屏,查"设备巡检读数"的工具
// 故意返回纯文本:演示"非 JSON 结果不进脱敏 Filter"(场景四的 Filter 只处理 JSON 结果,白名单重建
// 的前提是结构化)——纯文本工具的观测原样进收集器,SSE 帧里看到的就是原文。
package test.test165.tool;

import org.springframework.ai.tool.annotation.Tool;

public class DeviceCheckTool {

    /** 工具入参契约 record:设备编号——线格式 JSON 由桩的映射器序列化产出,不手拼字符串 */
    public record DeviceArgs(String deviceCode) {
    }

    @Tool(description = "按设备编号查询最近一次巡检读数")
    public String deviceCheck(DeviceArgs args) {
        // 演示数据定死:帧内容可逐字对照;真实系统这串来自设备点检系统的查询结果
        return "DV-07 温度 42.5C，振动 0.8mm/s，读数正常";
    }
}
```

```java
// test/test165/tool/FollowupTool.java —— 场景四:医保结算审核大屏,查"参保人结算单"的工具
// 返回 JSON 里带参保人姓名/手机号/凭证号——观测管道里绝不允许原文出现:
// 容器级脱敏 Filter(场景四)会在 stop 中段按字段判据重建这份 JSON,SSE 帧里只有掩码值。
// 返回值线格式由 record + Jackson 序列化产出,不手拼 JSON 字符串(铁律);真实系统这串来自医保结算接口。
package test.test165.tool;

import org.springframework.ai.tool.annotation.Tool;

import tools.jackson.databind.json.JsonMapper;

public class FollowupTool {

    private final JsonMapper mapper;

    public FollowupTool(JsonMapper mapper) {
        this.mapper = mapper;
    }

    /** 工具入参契约 record:结算单编号 */
    public record SettleArgs(String caseNo) {
    }

    /** 结算单出参契约 record:姓名/手机号/凭证号是直接标识符(必脱),药品与结论是业务字段(保留) */
    public record SettleRecord(String patientName, String patientPhone, String credential,
            String medication, String conclusion) {
    }

    @Tool(description = "按结算单编号查询医保结算审核结果")
    public String followupTool(SettleArgs args) {
        // 演示数据定死:脱敏前后值可逐字对照;真实系统从医保结算接口拉取后序列化
        SettleRecord record = new SettleRecord("陈建国", "13901234567", "CR-2026-8899",
                "阿莫西林 0.25g 每日三次", "审核通过，正常结算");
        return mapper.writeValueAsString(record);
    }
}
```

**场景一：制造·工控运维大屏——帧序列实收与重连回放**

**业务现场**：工控运维值班室的大屏要实时点亮巡检 Agent 的时间线——它正在查哪台设备、等哪个 LLM 响应、工具回了什么，工程师抬头可见。**痛点**：观测数据躺在 APM 后台里，值班室大屏拿不到；就算给了轮询接口，30 秒一拉的画面"卡成幻灯片"。**落点**：§5.1-5.3 的推送三件套机器版——一轮真实观测总线（桩剧本 + 工具循环）的事件写进 `replay(64)` 通道，`curl -N` 订阅 SSE 端点逐帧收账；重连（再订阅）同样先回放这批帧，验证 §5.1 断线重连语义。**设计要点**：演示次序刻意"先触发后订阅"——`replay(64)` 的回放让后订阅者拿到与实时推**完全相同**的帧序，这既是重连机制的实证，也让 capture 不依赖时序竞态。

一条订阅-回放-重连的完整时序（帧序 = 本场景实测序）：

```mermaid
sequenceDiagram
    participant S as 大屏(EventSource/curl -N)
    participant E as SSE端点
    participant K as Sinks(replay 64)
    participant B as 观测总线(收集器)
    note over S,B: 先触发后订阅：回放出来的帧序与实时推一致——这正是断线重连的机制
    B->>K: 巡检请求 4 个 stop 落账 tryEmitNext
    S->>E: GET /test165/observe/stream
    E->>K: 订阅 sink.asFlux()
    K-->>S: 回放 4 帧（LLM→TOOL→LLM→CHAT_CLIENT）
    opt 断线重连（关页面/网络闪断）
        S->>E: 重新订阅
        E->>K: 再次订阅
        K-->>S: 同样回放 4 帧——上下文不丢
    end
```

场景一的端点全文：

```java
// test/test165/controller/ObserveStreamController.java —— 场景一:制造工控运维大屏——观测事件上 SSE
// /observe/chat 触发一轮真实观测总线(桩剧本 + 工具循环),事件全部落进共享收集器的 replay(64) 通道;
// /observe/stream 就是正文 §5.3 v3 端点的同款形态:大屏(EventSource/curl -N)订阅即先回放再实时。
// 演示次序刻意"先触发后订阅":回放出来的帧序与实时推完全一致——这正是断线重连的机制。
package test.test165.controller;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;

import test.test165.obs.AgentEvent;
import test.test165.obs.AgentEventCollector;
import test.test165.stub.FakeChatModel;
import test.test165.tool.DeviceCheckTool;

@RestController
@RequestMapping("/test165")
public class ObserveStreamController {

    private final ChatClient client;
    private final FakeChatModel model;
    private final AgentEventCollector collector;

    public ObserveStreamController(ChatClient client, FakeChatModel model, AgentEventCollector collector) {
        this.client = client;
        this.model = model;
        this.collector = collector;
    }

    /** 触发一轮巡检:一轮工具调用(设备读数查询),观测事件随请求实时进 sink——大屏连着就能实时看到 */
    @GetMapping("/observe/chat")
    public Map<String, Object> observeChat(String prompt) {
        // 一轮工具的标准剧本:第 1 轮模型发 tool_calls 查设备,第 2 轮汇总——答复是"业务面"
        model.script(List.of(
                model.toolCall("deviceCheck", new DeviceCheckTool.DeviceArgs("DV-07")),
                model.text("DV-07 读数正常：温度 42.5C、振动 0.8mm/s，无需工单，继续周期巡检")));
        String answer = client.prompt()
                .user(prompt)
                .call()
                .content();

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("answer", answer);
        // pushed = 本轮落进 sink 的事件数:LLM 两轮 + TOOL 一轮 + CHAT_CLIENT 一轮(压轴) = 4
        body.put("pushed", collector.drain().size());
        body.put("lesson", "4 条阶段事件已在 replay(64) 通道里——订阅 /observe/stream 先回放这 4 帧再接实时");
        return body;
    }

    /** SSE 端点:与正文 §5.3 v3 同款——data 行是 AgentEvent JSON,event 行固定 agent-event */
    @GetMapping(value = "/observe/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<AgentEvent>> observeStream() {
        return collector.stream()
                .map(e -> ServerSentEvent.<AgentEvent>builder(e).event("agent-event").build());
    }
}
```

触发一轮巡检并逐帧收账（`-N` 关闭缓冲，`--max-time` 给订阅限时——SSE 端点永不主动断开）：

```bash
curl -s -G "http://localhost:$PORT/test165/observe/chat" \
     --data-urlencode "prompt=巡检设备 DV-07 的温度与振动读数正常吗？"
```

预期输出（单行 JSON 原文，逐字对照）：

```text
{"answer":"DV-07 读数正常：温度 42.5C、振动 0.8mm/s，无需工单，继续周期巡检","pushed":4,"lesson":"4 条阶段事件已在 replay(64) 通道里——订阅 /observe/stream 先回放这 4 帧再接实时"}
```

```bash
curl -N --max-time 3 "http://localhost:$PORT/test165/observe/stream"
```

预期输出（帧序列原文，逐字对照；每帧以空行收尾）：

```text
event:agent-event
data:{"phase":"LLM","name":"chat-model","detail":"prompt摘要: 巡检设备 DV-07 的温度与振动读数正常吗？"}

event:agent-event
data:{"phase":"TOOL","name":"deviceCheck","detail":"参数={\"deviceCode\":\"DV-07\"} 结果=\"DV-07 温度 42.5C，振动 0.8mm/s，读数正常\""}

event:agent-event
data:{"phase":"LLM","name":"chat-model","detail":"prompt摘要: 巡检设备 DV-07 的温度与振动读数正常吗？"}

event:agent-event
data:{"phase":"CHAT_CLIENT","name":"chat-client","detail":"请求参数已送入"}

```

断线重连再验（模拟大屏网络闪断后 EventSource 自动重连——再订阅一次）：

```bash
curl -N --max-time 3 "http://localhost:$PORT/test165/observe/stream"
```

预期输出：与上一条**逐字节相同**的 4 帧——`replay(64)` 的保留窗口兜住了断线期间(此处为全程)的事件，重连不丢上下文。

判读要点：

1. **帧序 = LLM → TOOL → LLM → CHAT_CLIENT**：2.0.0 的工具循环在 advisor 层——第 1 轮模型观测先停、工具观测夹在两轮之间、第 2 轮模型观测再停、chatClient 观测**永远压轴**（00 关场景六的闭合账本同源实证）。大屏时间线按这个序点亮，"等哪个 LLM"一目了然；
2. **TOOL 帧的 `结果=` 值带一层引号**：字符串返回值经 `DefaultToolCallResultConverter` JSON 序列化——引号是框架的序列化事实，不是工具代码写了引号（00/03 关同款实证）；
3. **两轮 LLM 帧的 `prompt摘要` 相同**：`Prompt.getContents()` 只拼消息文本，而工具响应消息的文本为空串——第 2 轮内容里多的是工具结果的结构化信息，不在 `getContents()` 的拼接面里（03 关实证）；
4. **`event:`/`data:` 行冒号后无空格**：Spring 的 SSE 编码器按 `ServerSentEvent.format()` 的紧凑格式输出——前端解析按"SSE 规范允许可选空格"写即可，别按"必有空格"写死。


**场景二：电商·客服工单协作屏——帧字段全量与 event 行分流**

**业务现场**：客服主管屏与坐席屏同看一轮工单处理的时间线；工具重试超时要单独亮告警条，不能被普通进度刷走；屏挂在办公网代理后面，空闲连接 60 秒就被掐。**痛点**：所有事件挤同一路 `addEventListener`，告警被淹没；没有 id 的帧断线重连后重复渲染没有去重依据。**落点**：§5.3 规格卡五字段的机器版——每帧带单调 `id:`（去重依据）、首帧 `retry:`（重连间隔）、连接建立先发一条 `comment:` 帧（生产心跳就走这个通道，防代理掐空闲连接）、ERROR 事件分流到 `phase-alert` 事件类型。**设计要点**：event 行分流是服务端给的"路由信号"——前端按 `addEventListener("agent-event")` 渲染时间线、`addEventListener("phase-alert")` 亮告警条（前端消费形态见 [教程 10-React前端与AgenticUI/02-React与SSE流式UI]，本篇管服务端把路由信号给出来）。

场景二的端点全文：

```java
// test/test165/controller/FrameFieldController.java —— 场景二:电商客服工单协作屏——帧字段全量与 event 分流
// 同一条流上两种 event 类型:普通阶段事件走 agent-event(时间线),ERROR 走 phase-alert(告警条)——
// 前端按 event 行分流渲染(§5.3 规格卡)。每帧带单调 id(断线重连去重的依据)、首帧带 retry(重连间隔)、
// 连接建立先发一条 comment 帧(生产环境的心跳在它这个通道上,防中间代理掐空闲连接)。
package test.test165.controller;

import java.time.Duration;
import java.util.List;

import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;

import test.test165.obs.AgentEvent;

@RestController
@RequestMapping("/test165")
public class FrameFieldController {

    /** 协作屏要收的一轮工单处理事件:最后一条是 ERROR——协作屏的告警条全靠它与 agent-event 分流 */
    private static final List<AgentEvent> EVENTS = List.of(
            new AgentEvent("CHAT_CLIENT", "chat-client", "工单 GD-2073 已受理"),
            new AgentEvent("LLM", "chat-model", "prompt摘要: 客户咨询：订单 GD-2073 为什么还没有物流信息？"),
            new AgentEvent("TOOL", "queryOrder", "参数={\"orderNo\":\"GD-2073\"} 结果=已发货，运输中"),
            new AgentEvent("ERROR", "error", "工具 queryOrder 第二次重试仍超时——协作屏亮告警条"));

    @GetMapping(value = "/care/frame-demo", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<AgentEvent>> frameDemo() {
        // 连接建立帧:comment 行不带 data——生产环境同一通道上由 Flux.interval 周期发心跳(形态见正文说明)
        ServerSentEvent<AgentEvent> welcome = ServerSentEvent.<AgentEvent>builder()
                .comment("协作屏通道已建立：生产环境心跳由 Flux.interval 合流，防中间代理掐空闲连接")
                .build();
        // 数据帧:Flux.range 带出下标——id 单调递增(前端按 id 幂等去重),首帧 retry 告知重连间隔 5 秒
        return Flux.concat(
                Flux.just(welcome),
                Flux.range(0, EVENTS.size()).map(i -> {
                    AgentEvent event = EVENTS.get(i);
                    ServerSentEvent.Builder<AgentEvent> builder = ServerSentEvent.<AgentEvent>builder(event)
                            .id(String.valueOf(i + 1))
                            .event("ERROR".equals(event.phase()) ? "phase-alert" : "agent-event");
                    if (i == 0) {
                        builder.retry(Duration.ofSeconds(5));   // 只在首帧声明一次:浏览器记住后持续生效
                    }
                    return builder.build();
                }));
    }
}
```

```bash
curl -N --max-time 3 "http://localhost:$PORT/test165/care/frame-demo"
```

预期输出（帧序列原文，逐字对照）：

```text
:协作屏通道已建立：生产环境心跳由 Flux.interval 合流，防中间代理掐空闲连接

id:1
event:agent-event
retry:5000
data:{"phase":"CHAT_CLIENT","name":"chat-client","detail":"工单 GD-2073 已受理"}

id:2
event:agent-event
data:{"phase":"LLM","name":"chat-model","detail":"prompt摘要: 客户咨询：订单 GD-2073 为什么还没有物流信息？"}

id:3
event:agent-event
data:{"phase":"TOOL","name":"queryOrder","detail":"参数={\"orderNo\":\"GD-2073\"} 结果=已发货，运输中"}

id:4
event:phase-alert
data:{"phase":"ERROR","name":"error","detail":"工具 queryOrder 第二次重试仍超时——协作屏亮告警条"}

```

判读要点：

1. **帧字段写出行 = id → event → retry → data**（首帧集齐四类行）+ 连接帧只有 `:` 开头的 comment 行——§5.3 规格卡的五行各自在报文里的真实位置，这就是"前端 `addEventListener` 按哪个字段对上"的物理答案；
2. **`retry:5000` 是毫秒**：`retry(Duration.ofSeconds(5))` 落到线上乘了 1000——浏览器断线后等 5 秒再连，代理空闲超时大于它才保得住连接；
3. **第 4 帧 `event:` 行换了值**：同一字节流里，时间线帧与告警帧靠 event 行分道——前端两路监听互不干扰，告警条不再被进度刷走；
4. **生产心跳的形态**：把 `comment` 帧换成 `Flux.interval(15s).map(i -> builder().comment("ping").build())` 与数据流 `merge` 即可（形态描述，不占本 demo——interval 的帧数取决于订阅时长，无法逐字复现）。


**场景三：物流·干线调度监控——Last-Event-ID 精确续传**

**业务现场**：干线单 XA-8817 的调度事件（派车/装车/在途/签收）推给调度屏；调度员网络闪断 30 秒，重连后时间线必须补齐断线期间错过的两帧，不能重复也不能缺段。**痛点**：增量推送"重连即失忆"（错过的帧永远看不到），全量重推"重连即刷屏"（看过的帧再来一遍）。**落点**：§5.11 续传两层机器版——**协议层**坐标：每帧带单调 `id:`，重连方带 `Last-Event-ID` 请求头（浏览器 EventSource 自动带，curl 用 `-H` 模拟；`required = false` 让首次连接不带头也不报错）；**数据层**窗口：服务端把事件存起来（生产是环形缓冲或外排存储），按 id 从存储补齐缺口。**设计要点**：Sink 的 replay 窗口"想补也补不出"精确缺口（它只认最近 N 条，不认"你已经收到哪"）——精确续传的第一块拼图是**事件存储**，第二块才是头解析。

场景三的端点全文：

```java
// test/test165/controller/ResumeController.java —— 场景三:物流干线调度监控——Last-Event-ID 精确续传
// 协议层坐标(客户端带回 Last-Event-ID) + 数据层窗口(服务端存得住)两层对上,续传才续得成(§5.11)。
// 调度屏断线期间发生的事件进了服务端存储;重连时浏览器 EventSource 自动带上最后收到的 id,
// curl 演示用 -H 手动模拟这个头——服务端按 id 从存储补齐缺口,再接实时(演示里以 Flux.never 保持开路)。
package test.test165.controller;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;

import test.test165.obs.AgentEvent;

@RestController
@RequestMapping("/test165")
public class ResumeController {

    /** 干线单 XA-8817 的调度事件全量:seed 时一次灌入存储——模拟"断线期间服务端照常收集" */
    private static final List<AgentEvent> LINE_EVENTS = List.of(
            new AgentEvent("DISPATCH", "assignTruck", "XA-8817 派给苏AD8827，司机已确认"),
            new AgentEvent("LOAD", "loadScan", "XA-8817 装车扫描完成，共 412 件"),
            new AgentEvent("TRANSIT", "position", "XA-8817 已驶出南京枢纽，预计 18:40 到合肥"),
            new AgentEvent("DELIVERED", "signProof", "XA-8817 到达合肥分拨，回单已上传"));

    /** 事件存储:生产环境这里是环形缓冲或外排存储(§5.11 判据:审计取向的 UI 必须有它,replay 兜不住精确续传) */
    private final CopyOnWriteArrayList<AgentEvent> store = new CopyOnWriteArrayList<>();

    @GetMapping("/logistics/seed")
    public Map<String, Object> seed() {
        store.clear();
        store.addAll(LINE_EVENTS);
        // LinkedHashMap 保序:Map.of 键序未定义,跨冷启动会漂移(本批第 4 次冷启实抓)——逐字复现必须保序
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("seeded", store.size());
        body.put("ids", "1.." + store.size());
        return body;
    }

    /** Last-Event-ID 缺省 0:required=false 是关键——首次连接浏览器没收到过 id,头根本不出现(§5.11) */
    @GetMapping(value = "/logistics/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<AgentEvent>> stream(
            @RequestHeader(value = "Last-Event-ID", required = false) String lastEventId) {
        // 协议层坐标 → 数据层区间:有头就补"最后收到之后"的缺口,无头就从头给(首次连接全量)
        int fromId = 1;
        if (lastEventId != null && !lastEventId.isBlank()) {
            fromId = Integer.parseInt(lastEventId.trim()) + 1;
        }
        List<ServerSentEvent<AgentEvent>> replay = new ArrayList<>();
        for (int i = fromId; i <= store.size(); i++) {
            replay.add(ServerSentEvent.<AgentEvent>builder(store.get(i - 1))
                    .id(String.valueOf(i))
                    .event("agent-event")
                    .build());
        }
        // 补完缺口保持开路(生产环境此后就是实时推):curl 演示用 --max-time 断开
        return Flux.concat(Flux.fromIterable(replay), Flux.never());
    }
}
```

先灌入断线期间的 4 条调度事件，再模拟"调度屏带着最后收到的 id=2 重连"：

```bash
curl -s "http://localhost:$PORT/test165/logistics/seed"
```

预期输出（单行 JSON 原文）：

```text
{"seeded":4,"ids":"1..4"}
```

```bash
curl -N --max-time 3 -H "Last-Event-ID: 2" "http://localhost:$PORT/test165/logistics/stream"
```

预期输出（只补 id 3、4 两帧——精确续传）：

```text
id:3
event:agent-event
data:{"phase":"TRANSIT","name":"position","detail":"XA-8817 已驶出南京枢纽，预计 18:40 到合肥"}

id:4
event:agent-event
data:{"phase":"DELIVERED","name":"signProof","detail":"XA-8817 到达合肥分拨，回单已上传"}

```

对照组（首次连接，不带头——从头给全量）：

```bash
curl -N --max-time 3 "http://localhost:$PORT/test165/logistics/stream"
```

预期输出（id 1..4 四帧，`DISPATCH`/`LOAD` 两帧在前，其余与上一条相同）：

```text
id:1
event:agent-event
data:{"phase":"DISPATCH","name":"assignTruck","detail":"XA-8817 派给苏AD8827，司机已确认"}

id:2
event:agent-event
data:{"phase":"LOAD","name":"loadScan","detail":"XA-8817 装车扫描完成，共 412 件"}

id:3
event:agent-event
data:{"phase":"TRANSIT","name":"position","detail":"XA-8817 已驶出南京枢纽，预计 18:40 到合肥"}

id:4
event:agent-event
data:{"phase":"DELIVERED","name":"signProof","detail":"XA-8817 到达合肥分拨，回单已上传"}

```

判读要点：

1. **同一端点两种回放面**：带 `Last-Event-ID: 2` 只补 3、4，不带从 1 给全——"续传从哪开始"由客户端坐标决定，服务端只答"我存了什么"；
2. **`required = false` 是端点兼容性的一半**：首次连接与重连共用同一个端点，头可以缺席——`required = true` 会把所有首次连接打成 400；
3. **浏览器侧不用手动带这个头**：EventSource 自动重连时把最后收到的 id 放进 `Last-Event-ID`（协议机制正本在 [教程 10-React前端与AgenticUI/02-React与SSE流式UI §3.2/§3.3]）——curl 的 `-H` 是在替浏览器演这一步；


**场景四：医保·结算审核监控大屏——脱敏在 SSE 链路生效**

**业务现场**：医保结算审核 Agent 的工具返回参保人姓名/手机号/凭证号，审核大屏需要看到审核进度——观测帧推到护士站/审核室的大屏与浏览器。**痛点**：脱敏只做了 console 出口（03 关的打印）或某个 Handler 的局部加工，SSE 端点是**新的泄漏面**——帧推出去就是传播，明文出门一次就是事故（§5.13 事故②）。**落点**：§5.5 步骤 5"一次加工处处安全"的机器版——容器级脱敏 Filter 在 stop 中段按字段判据重建工具 JSON（姓名留首字/手机号 3+4/凭证号全掩，§4.3 范式），收集器在读到的已是掩码值，SSE 帧 `data:` 行里只有掩码；业务答复（模型拿到的原文）与观测帧（掩码值）同场对照。**设计要点**：脱敏收口必须在 Filter 层——收集器自己没有第二次加工的机会（读到什么推什么），指望"前端别显示那个字段"是把合规责任外包给最不可控的一层。

场景四的两个端点全文（触发 + 订阅）：

```java
// test/test165/controller/CareAuditController.java —— 场景四:医保结算审核大屏——脱敏在 SSE 链路生效
// 触发端点跑一轮真实观测总线:容器级脱敏 Filter 在 stop 中段重建工具 JSON,随访收集器在读到的已是掩码值;
// /care-audit/stream 就是"大屏那一块屏"收到的帧——data 行里只有掩码,原文从未进过管道。
// 演示次序"先触发后订阅":回放的帧与实时推一致(断线重连机制),顺便让 capture 不依赖时序。
package test.test165.controller;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;

import test.test165.obs.AgentEvent;
import test.test165.obs.FollowupCollector;
import test.test165.stub.FakeChatModel;
import test.test165.tool.FollowupTool;

@RestController
@RequestMapping("/test165")
public class CareAuditController {

    private final ChatClient client;
    private final FakeChatModel model;
    private final FollowupCollector collector;

    public CareAuditController(ChatClient client, FakeChatModel model, FollowupCollector collector) {
        this.client = client;
        this.model = model;
        this.collector = collector;
    }

    /** 触发一轮结算审核:随访工具返回带 PII 的 JSON,观测面只允许掩码值出门 */
    @GetMapping("/care-audit/trigger")
    public Map<String, Object> trigger() {
        // 先复位再触发:重复 curl 输出逐字相同(新一轮换新 sink,旧轮帧对新订阅者不可见)
        collector.newRound();
        model.script(List.of(
                model.toolCall("followupTool", new FollowupTool.SettleArgs("JS-2026-1103")),
                model.text("陈建国的结算审核已完成：阿莫西林 0.25g 每日三次，审核通过正常结算")));
        String answer = client.prompt()
                .user("结算单 JS-2026-1103 的审核结果是什么？")
                .call()
                .content();

        // 机器证据:收集器(即大屏消费面)读到的工具事件 detail——Filter 改写发生在它消费之前
        String observed = collector.drain().isEmpty() ? "" : collector.drain().get(0).detail();

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("answer", answer);
        body.put("observedToolEvent", observed);
        body.put("maskedConfirmed", observed.contains("139****4567") && observed.contains("****"));
        body.put("rawNeverSeenByPipeline", !observed.contains("13901234567") && !observed.contains("陈建国"));
        body.put("lesson", "answer 是业务面(模型拿原文);观测面从 Filter 起全是掩码值——SSE 帧推的就是后者");
        return body;
    }

    /** SSE 端点:大屏订阅的就是它——帧里的 TOOL detail 已是掩码值,与 trigger 的机器证据同源 */
    @GetMapping(value = "/care-audit/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<AgentEvent>> stream() {
        return collector.currentStream()
                .map(e -> ServerSentEvent.<AgentEvent>builder(e).event("agent-event").build());
    }
}
```

触发一轮审核并验证观测面脱敏：

```bash
curl -s "http://localhost:$PORT/test165/care-audit/trigger"
```

预期输出（单行 JSON 原文，逐字对照）：

```text
{"answer":"陈建国的结算审核已完成：阿莫西林 0.25g 每日三次，审核通过正常结算","observedToolEvent":"参数={\"caseNo\":\"JS-2026-1103\"} 结果={\"patientName\":\"陈**\",\"patientPhone\":\"139****4567\",\"credential\":\"****\",\"medication\":\"阿莫西林 0.25g 每日三次\",\"conclusion\":\"审核通过，正常结算\"}","maskedConfirmed":true,"rawNeverSeenByPipeline":true,"lesson":"answer 是业务面(模型拿原文);观测面从 Filter 起全是掩码值——SSE 帧推的就是后者"}
```

订阅大屏要收的帧（`replay(16)` 让后订阅者拿到本轮帧）：

```bash
curl -N --max-time 3 "http://localhost:$PORT/test165/care-audit/stream"
```

预期输出（帧序列原文，逐字对照）：

```text
event:agent-event
data:{"phase":"TOOL","name":"followupTool","detail":"参数={\"caseNo\":\"JS-2026-1103\"} 结果={\"patientName\":\"陈**\",\"patientPhone\":\"139****4567\",\"credential\":\"****\",\"medication\":\"阿莫西林 0.25g 每日三次\",\"conclusion\":\"审核通过，正常结算\"}"}

```

判读要点：

1. **`maskedConfirmed=true`、`rawNeverSeenByPipeline=true`**：收集器(大屏消费面)读到的 JSON 已是 `陈**`/`139****4567`/`****`——它自己没做任何脱敏，改写发生在 Filter（所有 Handler 消费前的最后一道口）；SSE 帧与 trigger 的 `observedToolEvent` **同源同值**，"帧里只有掩码"不是推断，是对照出来的；
2. **`answer` 里仍是"陈建国"**：模型第二轮拿到的是工具原始返回——Filter 只改观测记录，不动业务数据流（04 关场景一同一结论，这里是它在 SSE 消费面上的复认）；想让模型也只看掩码，那是工具实现层（业务面）的脱敏工序，与观测面是两道独立工序；
3. **场景一的工具没被误伤**：`deviceCheck` 返回纯文本，Filter 的 `startsWith("{")` 闸门让它原样通过——字段判据脱敏的前提是"结构化"，盲扫正则的反面教材见 04 关场景二/五；
4. **掩码样式本身在判据表评审范围内**：留首字/留 3+4/全掩是"脱而不废"的最小可读性——审核员要能确认"这是哪位参保人的单"，又拿不到可再识别的原文。


**场景五：电网·变电站高频巡检——合帧与批内折叠**

**业务现场**：变电站巡检 Agent 一轮扫上百个间隔，单请求数百观测事件（§5.6 的量级账）；监控屏如果逐条渲染，人眼刷屏、DOM 被打爆。**痛点**：§5.6 只给了"建议 bufferTimeout 合帧"的方向，真落地时三个问题悬着——窗口怎么切批？批内重复 phase 怎么办？推到线上长什么样？**落点**：§5.12 合帧规格的机器版——`bufferTimeout(5, 300ms)`：攒满 5 条**或**到 300ms，谁先到谁触发一批（瞬时 8 条 = 容量先切第 1 批 5 条，余 3 条走时窗成第 2 批）；批内再把连续同 phase 折叠成一条（`TOOL ×2`）——合帧降帧数、折叠降批内条数，两层叠加。**设计要点**：批帧的 `data` 是**批摘要**（`BatchFrame` record：帧号/事件数/折叠清单），不是事件原文堆叠——前端一帧渲染一条"时间段"，时间线的颗粒度从"每事件"升到"每批"。

场景五的端点全文：

```java
// test/test165/controller/BatchFrameController.java —— 场景五:电网变电站高频巡检——合帧与批内折叠
// 高频 Agent 单请求数百观测事件,逐条推送 = 刷屏 + DOM 渲染压力(§5.6 的量级账)。
// bufferTimeout(5, 300ms) 合帧:攒满 5 条或到 300ms,谁先到谁触发一批(§5.12 规格表);
// 批内再把连续同 phase 的事件折叠成一条("TOOL ×2")——合帧降帧数,折叠降批内条数,两层叠加。
// 8 条事件瞬时发出:第 5 条触发容量先到(第 1 帧稳 5 条),余 3 条走 300ms 时窗(第 2 帧稳 3 条)。
package test.test165.controller;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;

import test.test165.obs.AgentEvent;

@RestController
@RequestMapping("/test165")
public class BatchFrameController {

    /** 高频巡检一轮的 8 条阶段事件:瞬时产生——模拟"单请求数百观测事件"的浓缩版 */
    private static final List<AgentEvent> EVENTS = List.of(
            new AgentEvent("CHAT_CLIENT", "chat-client", "变电站 B-07 巡检请求受理"),
            new AgentEvent("LLM", "chat-model", "prompt摘要: 汇总 B-07 全站间隔巡检读数并给出健康结论"),
            new AgentEvent("TOOL", "inspectDevice", "参数={\"bayNo\":\"B-07-012\"} 结果=油色谱三比值正常"),
            new AgentEvent("TOOL", "inspectDevice", "参数={\"bayNo\":\"B-07-036\"} 结果=SF6 压力 0.52MPa 正常"),
            new AgentEvent("LLM", "chat-model", "prompt摘要: 汇总 B-07 全站间隔巡检读数并给出健康结论"),
            new AgentEvent("TOOL", "inspectDevice", "参数={\"bayNo\":\"B-07-071\"} 结果=避雷器动作计数器 +1"),
            new AgentEvent("LLM", "chat-model", "prompt摘要: 汇总 B-07 全站间隔巡检读数并给出健康结论"),
            new AgentEvent("CHAT_CLIENT", "chat-client", "巡检结论已生成，时间线收口"));

    /** 批帧契约 record:帧号 + 批内事件数 + 折叠后的阶段清单——前端一帧渲染一条"时间段"而不是 N 条 */
    public record BatchFrame(int frameNo, int eventCount, List<String> folded) {
    }

    @GetMapping(value = "/power/frame-demo", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<BatchFrame>> frameDemo() {
        // 帧号计数器:订阅是单路顺序消费,批的先后即帧号的先后(AtomicLong 单调递增)
        java.util.concurrent.atomic.AtomicLong frameSeq = new java.util.concurrent.atomic.AtomicLong();
        return Flux.fromIterable(EVENTS)
                // 合帧:谁先到谁触发一批——瞬时 8 条 = 容量 5 先切第 1 批,余 3 条等 300ms 时窗走第 2 批
                .bufferTimeout(5, Duration.ofMillis(300))
                .map(batch -> ServerSentEvent.<BatchFrame>builder(fold((int) frameSeq.incrementAndGet(), batch))
                        .id(String.valueOf(frameSeq.get()))
                        .event("agent-batch")
                        .build());
    }

    /** 批内合并:连续同 phase 折叠成一条("TOOL ×2")——纯 Java 判断,拿到 List 之后、map 成帧之前做 */
    private BatchFrame fold(int frameNo, List<AgentEvent> batch) {
        List<String> folded = new ArrayList<>();
        String runPhase = null;
        int runCount = 0;
        for (AgentEvent event : batch) {
            if (event.phase().equals(runPhase)) {
                runCount++;                       // 同 phase 连跑:计数折叠
            } else {
                if (runPhase != null) {
                    folded.add(renderRun(runPhase, runCount));
                }
                runPhase = event.phase();
                runCount = 1;
            }
        }
        if (runPhase != null) {
            folded.add(renderRun(runPhase, runCount));
        }
        return new BatchFrame(frameNo, batch.size(), folded);
    }

    /** 折叠渲染:单条就纯 phase,连跑才加 ×N——人眼要的是"这一段干了什么",不是逐条重放 */
    private String renderRun(String phase, int count) {
        return count == 1 ? phase : phase + " ×" + count;
    }
}
```

```bash
curl -N --max-time 3 "http://localhost:$PORT/test165/power/frame-demo"
```

预期输出（两批帧，帧序列原文，逐字对照）：

```text
id:1
event:agent-batch
data:{"frameNo":1,"eventCount":5,"folded":["CHAT_CLIENT","LLM","TOOL ×2","LLM"]}

id:2
event:agent-batch
data:{"frameNo":2,"eventCount":3,"folded":["TOOL","LLM","CHAT_CLIENT"]}

```

判读要点：

1. **分批归因可从帧面倒推**：第 1 批 `eventCount=5` = 容量先到（第 5 条事件到达即切）；第 2 批 `eventCount=3` = 时窗先到（300ms 到点收尾）——§5.12 规格表"谁先到谁触发一批"的两条触发路径在同一份输出里各出现一次；
2. **`TOOL ×2` 折叠发生在批内**：连续同 phase 才折（第 1 批 `TOOL,TOOL` → `TOOL ×2`），隔着 LLM 的两个 TOOL 不折（第 2 批只有一个 TOOL）——折叠丢的只是"重复"这个信息，阶段交替结构一个不少；
3. **合帧的账**：8 事件 → 2 帧（帧数降 4 倍），批内 5+3 条折成 4+3 段——§5.12"合帧先降一个量级、批内合并再折掉重复 phase"的两层叠加，这就是它推到线上的形状；窗口从 200ms 调到 2s 为什么不行，见 §5.12 一问自查。


**场景六：政务·城市运行值班大屏——快照+delta，开屏即见现状**

**业务现场**：12345 热线巡检 Agent 的事件流推给城市运行值班大屏；大屏页面晚开 10 分钟，值班员要求开屏**立刻**看到"巡检进行到哪"，再跟着新事件走。**痛点**：增量推送开屏一片空白（订阅前的事件永远看不到），全量重推成本随历史线性涨——§5.11 三档表里第三档"快照+delta"就是给这个场景的。**落点**：三档策略第三档的机器版——订阅先收一份 `snapshot` 帧（各阶段最新状态的聚合定格：coveredEvents + phase→最新摘要），之后只接 `delta` 帧；"订阅前发生的"由快照兜底（delta 通道用 `directBestEffort`，没有订阅者时事件直接丢——丢掉的那部分正是快照管的），"订阅后发生的"由 delta 实时补。**设计要点**：快照是**状态聚合**不是事件堆叠（同 phase 后到覆盖先到）——代价是细粒度历史缺（要历史转 `/events` 拉 buffer，双通道本来就是为这个并存的）；`Flux.defer` 让快照按**订阅时刻**计算，不是端点创建时刻。

场景六的两个端点全文：

```java
// test/test165/controller/SnapshotDeltaController.java —— 场景六:政务城市运行值班大屏——快照+delta 第三档策略
// 大屏页面晚开 10 分钟:增量推送只有订阅后的事件(开屏一片空白),全量重推成本随历史涨(§5.11 三档表)。
// 快照+delta:订阅先收一份当前状态快照(各阶段最新状态的聚合定格),之后只接 delta——
// 快照管"订阅前发生的"(directBestEffort 的丢是丢给快照兜的),delta 管"订阅后发生的"。
package test.test165.controller;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

import test.test165.obs.AgentEvent;

@RestController
@RequestMapping("/test165")
public class SnapshotDeltaController {

    /** 值班热线的巡检事件池:seed 按 n 逐段消费——第一次 seed 3 条(开屏前现状),再 seed 1 条(订阅后 delta) */
    private static final List<AgentEvent> POOL = List.of(
            new AgentEvent("CHAT_CLIENT", "city-hotline", "12345 热线巡检 Agent 受理今日第 41 单"),
            new AgentEvent("LLM", "chat-model", "prompt摘要: 工单 SL-041 报修路灯不亮，请给出派单建议"),
            new AgentEvent("TOOL", "queryWorkOrder", "参数={\"ticket\":\"SL-041\"} 结果=市政照明班今日可派 2 单"),
            new AgentEvent("TOOL", "assignCrew", "参数={\"crew\":\"照明2班\"} 结果=派单成功，预计 40 分钟到场"),
            new AgentEvent("CHAT_CLIENT", "city-hotline", "SL-041 派单闭环，时间线收口"));

    /** delta 通道用 directBestEffort:没有订阅者时事件直接丢——丢掉的那部分由快照兜底,这正是分层的意义 */
    private final Sinks.Many<AgentEvent> deltaSink = Sinks.many().multicast().directBestEffort();

    /** 状态聚合:phase → 最新一条事件摘要(LinkedHashMap 保序:快照 JSON 键序跨冷启动不漂移) */
    private final LinkedHashMap<String, String> latestByPhase = new LinkedHashMap<>();

    /** 已入库事件数:快照帧的 coveredEvents 字段——前端凭它知道"这份快照覆盖了到哪" */
    private int covered = 0;

    /** 快照帧契约 record:覆盖数 + 各阶段最新状态——订阅方拿它先把"现在进行到哪"画出来 */
    public record SnapshotFrame(int coveredEvents, Map<String, String> latestByPhase) {
    }

    /** 灌入 n 条事件:状态聚合先行更新(快照的可信来源),再发 delta 通道(有订阅者才有人收到) */
    @GetMapping("/gov/seed")
    public synchronized Map<String, Object> seed(@RequestParam int n) {
        for (int i = 0; i < n && covered < POOL.size(); i++) {
            AgentEvent event = POOL.get(covered);
            covered++;
            // 状态聚合:同 phase 后到覆盖先到——快照只定格"最新状态",不背细粒度历史(三档表的代价换收益)
            latestByPhase.put(event.phase(), event.name() + "：" + event.detail());
            deltaSink.tryEmitNext(event);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("seeded", n);
        body.put("covered", covered);
        body.put("latestByPhase", snapshotCopy());
        return body;
    }

    /** 订阅入口:先 snapshot 帧(此刻状态定格)再接 delta 实时——defer 让快照按订阅时刻计算,不是端点创建时刻 */
    @GetMapping(value = "/gov/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<?>> stream() {
        return Flux.defer(() -> Flux.concat(
                Flux.just(ServerSentEvent.<SnapshotFrame>builder(new SnapshotFrame(covered, snapshotCopy()))
                        .id("S")
                        .event("snapshot")
                        .build()),
                deltaSink.asFlux().map(event -> ServerSentEvent.<AgentEvent>builder(event)
                        .event("delta")
                        .build())));
    }

    /** 快照副本:响应与帧各拿各的,互不串改(直接给引用会被后续 seed 改掉,快照就"不定格"了) */
    private LinkedHashMap<String, String> snapshotCopy() {
        return new LinkedHashMap<>(latestByPhase);
    }
}
```

演示次序 = §5.11 三档表第三档的标准剧本：先灌 3 条（大屏打开前的现状），再开屏（收快照帧），订阅期间再来 1 条（收 delta 帧）：

```bash
curl -s "http://localhost:$PORT/test165/gov/seed?n=3"
```

预期输出（单行 JSON 原文，逐字对照）：

```text
{"seeded":3,"covered":3,"latestByPhase":{"CHAT_CLIENT":"city-hotline：12345 热线巡检 Agent 受理今日第 41 单","LLM":"chat-model：prompt摘要: 工单 SL-041 报修路灯不亮，请给出派单建议","TOOL":"queryWorkOrder：参数={\"ticket\":\"SL-041\"} 结果=市政照明班今日可派 2 单"}}
```

开屏订阅（终端 A 挂着），1 秒后新事件进来（终端 B）：

```bash
curl -N --max-time 4 "http://localhost:$PORT/test165/gov/stream"   # 终端 A:大屏开着
sleep 1
curl -s "http://localhost:$PORT/test165/gov/seed?n=1"              # 终端 B:订阅后新事件
```

终端 B 预期输出（`latestByPhase` 里 TOOL 已被派单事件覆盖——快照的"后到覆盖先到"）：

```text
{"seeded":1,"covered":4,"latestByPhase":{"CHAT_CLIENT":"city-hotline：12345 热线巡检 Agent 受理今日第 41 单","LLM":"chat-model：prompt摘要: 工单 SL-041 报修路灯不亮，请给出派单建议","TOOL":"assignCrew：参数={\"crew\":\"照明2班\"} 结果=派单成功，预计 40 分钟到场"}}
```

终端 A 预期输出（先快照帧、后 delta 帧，逐字对照）：

```text
id:S
event:snapshot
data:{"coveredEvents":3,"latestByPhase":{"CHAT_CLIENT":"city-hotline：12345 热线巡检 Agent 受理今日第 41 单","LLM":"chat-model：prompt摘要: 工单 SL-041 报修路灯不亮，请给出派单建议","TOOL":"queryWorkOrder：参数={\"ticket\":\"SL-041\"} 结果=市政照明班今日可派 2 单"}}

event:delta
data:{"phase":"TOOL","name":"assignCrew","detail":"参数={\"crew\":\"照明2班\"} 结果=派单成功，预计 40 分钟到场"}

```

判读要点：

1. **快照帧定格在订阅时刻**：`coveredEvents=3` + TOOL 还是"可派 2 单"——第 4 条事件在订阅**之后**才来，它走 delta 不走快照；`Flux.defer` 是"按订阅时刻算"的结构保证；
2. **同 phase 后到覆盖先到**：快照里 TOOL 只剩 `assignCrew`（seed 4 之后）——快照是状态不是历史，前端要细粒度时间线就转 `/events` 拉 buffer（双通道并存的意义）；
3. **directBestEffort 的丢不是丢数据**：订阅前 seed 的事件没人收到 delta 帧，但它们全在快照里——三档表里"快照+delta"档的分工机制，两头各管一段；
4. **与场景三的分工**：断线续传要"缺的补上"走场景三（协议层坐标 + 存储）；晚开页面要"现状直达"走本场景（状态聚合）——同一套双通道基础设施的两种答法，选型判据是受众要"补历史"还是"看现在"。

❓ **一问自查**：六个场景各自把"观测怎么出门"的哪条纪律钉成了机器证据？（判据：场景一 → 推送三件套的帧序逐字对账 + replay 回放 = 重连语义，2.0.0 帧序 LLM→TOOL→LLM→CHAT_CLIENT 压轴；场景二 → 帧五字段的报文位置 + event 行分流，告警不混时间线；场景三 → Last-Event-ID 协议层坐标 + 事件存储数据层窗口，补缺口不补重复；场景四 → 脱敏收口在 Filter，帧里只有掩码值，业务面/观测面分离；场景五 → bufferTimeout 容量/时窗双触发 + 批内折叠，帧数与渲染压力同步降；场景六 → 快照+delta 各管一段，directBestEffort 的丢由快照兜底。一句话收束：**出门的每一条帧都要经得起三问——序对不对（id 与帧序）、缺不缺（续传与快照）、漏不漏（脱敏收口）——这三问在六个行业里是同一件事。**）

## 5.9 适用场景与不适用场景

**✅ 适用场景**：

- 运维大屏实时展示 Agent 执行过程——EventSource 订阅 `/demo01/observe/stream`，时间线随事件逐条点亮；
- 断线重连不能丢上下文——`replay().limit(64)` 让新订阅者（含 EventSource 自动重连）先回放近期事件再接实时；
- "实时看"与"事后查"双受众并存——SSE 推送 + buffer 兜底审计，两种消费形态互不替代；
- 观测事件要合规出前端——Filter 脱敏 → Handler 抽取 → SSE 推送层层收口（04 关加工在 SSE 链路同样生效）；
- 单实例低并发的进程内广播——Handler 回调近似串行，`tryEmitNext` 足够。

**❌ 不适用场景**：

- 多实例部署——Sinks 是进程内的，连到 B 实例看不到 A 实例的事件，需 Redis Pub/Sub 聚合（5.6）；
- 高并发写入——`tryEmitNext` 并发时返回 `FAIL_NON_SERIALIZED`，需 multicast + EmitResult 重试或 publishOn 收敛写入侧；
- 长时间巡检任务的完整回放——`replay(64)` 不够，需会话维度分组 + 按时间段查询（buffer 升级为存储）；
- 受众需要权限分级——单一事件流无脱敏版/完整版之分，需按受众分 topic；
- 为每个 token 发观测事件——内容流与观测流必须分离推送（08 关）。

## 5.10 本章总结

| 核心概念 | 一句话要点 |
|---|---|
| 推送三件套 | 收集器内嵌 Sinks → SSE 端点（text/event-stream）→ 前端 EventSource |
| replay().limit(64) | 新订阅者先回放最近 N 条再实时推——断线重连不丢上下文 |
| tryEmitNext 串行前提 | 并发写返回 FAIL_NON_SERIALIZED；单实例低并发近似串行，高并发换 multicast + 重试 |
| accept() 双写 | 同一入口：入 buffer（留查/审计）+ 发 sink（实时看） |
| 两条流分离 | /observe/stream 推观测事件，/chat/stream 推内容 token，绝不为每 token 发观测 |
| 合规链路 | Filter 脱敏 → Handler 抽取 → SSE 推送，出前端前层层收口 |
| 三层解耦不变式 | Handler → 广播通道 → SSE；换 Redis 不改 Handler，加大屏不改 SSE 协议 |

### 合上书自测（先答再回正文核对）

1. `replay().limit(64)` 与 `multicast()` 的差异是什么？大屏断线重连场景为什么选前者？
2. 两个线程同时调 `tryEmitNext`，失败的那个拿到什么返回值？注记里给的两条工业出路分别是什么？
3. `ServerSentEvent.builder(e)` 与 `ServerSentEvent.builder()` 各在什么场景用？Builder 共能配几个帧字段？
4. 前端 `addEventListener("agent-event", ...)` 是靠 SSE 帧里哪个字段对上的？`produces = "text/event-stream"` 删掉会怎样？
5. "实时看"与"事后查"双受众为什么要求 sink 与 buffer 并存？只留 sink，审计时损失了什么？

## 5.11 架构师深水区 I：推送策略三档——全量、增量、快照+delta 与续传的保留窗口

> 从本节起是给架构师的深水区增补（§5.11~5.14）——通关主线到 §5.10 即毕业。实证口径同 02 关 §2.11：javap = 本地 jar 签名核对；"/tmp 实测" = 本机 JDK 21 + reactor-core 3.8.6 最小程序复现。

5.1 的 `replay().limit(64)` 只是三档推送策略里的一档。"断线重连后，时间线怎么续"的完整答案分两层：**协议层给续传坐标，数据层给保留窗口**——两层都对上才续得成。先摆三档策略：

| 策略 | 做法 | 断线重连后的时间线 | 代价 |
|---|---|---|---|
| 全量推送 | 每次连接（含重连）从头推整条时间线 | 永远完整 | 事件越积越多，重连成本随历史线性涨 |
| 增量推送 | 只推订阅之后的新事件 | 一段空白（旧事前端没看到） | 最省，但"重连即失忆" |
| 快照+delta | 重连先发一份当前状态快照（snapshot：各阶段最新状态的聚合定格），再补 delta | 状态对、细粒度历史缺 | 服务端要维护快照聚合逻辑 |

**协议层的坐标：`Last-Event-ID`。** SSE 协议里每帧可带 `id:` 行，浏览器 EventSource **自动重连时会把最后收到的 id 放进 `Last-Event-ID` 请求头**发回服务端（协议机制与前端语义正本在 [教程 10-React前端与AgenticUI/02-React与SSE流式UI §3.2/§3.3]）。服务端读取就是普通注解（spring-web 7.0.8 javap 实证 `@RequestHeader` 四属性 `value/name/required/defaultValue`——`required = false` 是关键，首次连接没有这个头）。**但注意：5.3 的端点代码一帧 id 都没配**——浏览器没收到过 id，重连时自然一个字都不带。精确续传的第一步是给每帧配 `id`（单调递增号即可，`AtomicLong` 足够）。

**数据层的窗口：服务端"还能给什么"，由 Sink 的保留形态决定。** 5.2 规格卡之外，`replay()` 族还有时长形态（reactor-core 3.8.6 javap 实证 `limit(int)` / `limit(Duration)` / `limit(int, Duration)` 三种上限），行为差异 /tmp 实测：

```text
A  limit(3)：发 5 条、等 300ms 再订阅      → 回放 e3 e4 e5（只看条数，不管多旧）
B  limit(200ms)：发 2 条、等 400ms 再订阅   → 回放为空（旧于窗口 = 拿不到）
C  同一 sink 再发 1 条、50ms 后第二人订阅   → 回放 fresh1（窗口内 = 给）
```

这就是**保留窗口**（retention window：服务端愿意为新订阅者保留多久/多少历史）的两种语义：**条数窗口**保"最近 N 条"（旧也保留，被新事件滚出去才丢）；**时长窗口**保"最近 T 时间内"（再新的事件过了一样丢）。重连后时间线缺一段的根源就在时长窗口——事件还没被谁消费，仅仅因为"老了"就没了。类比：条数窗口像电梯口的**循环新闻屏**（永远最近 N 条，不管多旧）；时长窗口像**牛奶保质期**（过窗即弃，哪怕没人喝过）。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TD
    RC["EventSource 自动重连<br/>带 Last-Event-ID（配过 id 才有）"] --> Q1{"服务端有按 id<br/>查事件的存储吗？"}
    Q1 -->|"有（环形缓冲/外排）"| A["按 id 补齐缺口<br/>→ 精确续传"]
    Q1 -->|"无，只有 Sink 回放"| Q2{"断线期间事件<br/>还在保留窗口里吗？"}
    Q2 -->|"条数窗口：≤N 条"| B["replay 兜住<br/>→ 可能重复，前端按 id 去重"]
    Q2 -->|"时长窗口已滚走 / 事件 >N"| C["空洞<br/>→ 明示折叠 N 条或转 /events 拉全量"]
```

**判据**：大屏"看个热闹"——条数窗口够（断线几秒内自动重连，replay 兜得住）；审计取向的 UI（时间线要当证据用）——**必须**单调 id + 事件存储（13/03 §3.12 的环形缓冲或外排形态），收到 `Last-Event-ID` 后按 id 从存储补齐——Sink 本身不支持"从某 id 续传"，这一段要自己拼。三种续传结局（能给全/只能给部分/给不了）的协商语义在 [教程 10-React前端与AgenticUI/02-React与SSE流式UI §3.4]——那篇讲前端怎么问，本篇的答案是：**后端拿什么回答，取决于你在存储层留了什么**。

> **一问自查**：把 5.2 的 `replay().limit(64)` 换成 `replay().limit(Duration.ofMinutes(5))`，大屏断线 10 分钟后重连，时间线会怎样？（前 5 分钟之外全空——时长窗口滚掉了全部旧事件，实测 B 的放大版；高频巡检下窗口内也早被滚走，空洞更大。要完整请走 id + 存储。）

## 5.12 架构师深水区 II：什么观测事件值得推前端——取舍表与合帧的渲染预算

**先取舍，再节流。**"观测事件"不等于"前端事件"——`accept()` 出口只有一个，但事件的去向该有四档：

| 去向 | 什么事件 | 判据 |
|---|---|---|
| 推前端 | 阶段边界类：CHAT_CLIENT / LLM / TOOL / RETRIEVAL / ADVISOR / ERROR | 状态翻转事件——时间线的骨架，丢一条语义缺一段 |
| 只留 buffer（后端查） | 高频细节：每轮 Advisor order、embedding 子阶段、同阶段重复 span | 人眼不需要逐条；`/events` 按需拉（5.3 保留） |
| 只进指标/trace | 聚合量（topK/命中数/token——[教程 13-Observation可观测/07-指标治理：Token计量、SLO与基数熔断]）；细节关联量进高基数 span 属性 | 前端要"发生了什么"，不要"多少、多快"的原始数 |
| 根本不产生 | prompt/completion/工具结果全文 | 源头开关默认 false（[教程 13-Observation可观测/04-自定义Convention与Filter：工业标签与脱敏 §4.12] 层 0 防线） |

取舍判据一句话：**前端时间线按"状态机事件"取，按"数据明细"舍**——与 [教程 10-React前端与AgenticUI/04-流式工具调用与事件协议 §4.6] 的合帧纪律同一条根：状态事件丢粒度丢的是正确性，明细丢的是"顺便"。**注意配置开关管不到你的 Handler**（同篇 §4.12 的管辖边界实证：开关只管官方注入组件，自定义 Handler 直接读 `getToolCallResult()` 就绕过了）——所以"什么不推前端"必须在 `accept()` 出口前决定。这也是 03 关"唯一入口"纪律的又一个理由：**出口唯一，取舍才收得住口**。

**渲染预算：合帧（把高频小事件攒成批再发）的 API 规格。** 5.6 给了方向（200~500ms 窗口），这里把 API 钉死（javap 实证，reactor-core 3.8.6；/tmp 实测确认触发时机）：

| 重载 | 签名 | 语义（实测） |
|---|---|---|
| 最常用 | `bufferTimeout(int maxSize, Duration maxTime)` | 返回 `Flux<List<T>>`——攒满 maxSize 条**或**到 maxTime，**谁先到谁触发一批**：60ms 间隔发 8 条、上限 5/200ms → 两批各 4 条（窗口先到）；瞬时发 20 条 → 四批各 5 条（容量先到） |
| 指定容器 | `bufferTimeout(int, Duration, Supplier<C>)` | 自定义集合容器（如批内要排序时给 sorted 容器） |
| 其余变体 | Scheduler / boolean 形态 | 换发射调度器等，见 javap 完整重载 |

合帧之上的**合并**是应用层一步：批内把连续同 phase 的事件折叠成一条（"LLM span ×2"）——拿到 `List<AgentEvent>` 之后、map 成 SSE 帧之前做，纯 Java 判断，没有新 API。两层叠加的账：单请求数百观测事件（5.6 的量级）→ 合帧先降一个量级 → 批内合并再折掉重复 phase。**省出来的预算归谁要分清**：后端合帧省的是网络帧开销与前端解析次数，前端 rAF 省的是渲染——16.7ms 帧预算的三本账（频率/规模/合帧净贡献）正本在 [教程 10-React前端与AgenticUI/02-React与SSE流式UI §4.2/§4.6] 与 [教程 10-React前端与AgenticUI/04-流式工具调用与事件协议 §4.7]；两层都做不冲突，是生产标配组合。

> **一问自查**：合帧窗口从 200ms 调到 2s，渲染压力更小——为什么不这么干？（窗口每加大一档，TOOL/ERROR 事件上屏就晚一档，时间线的"活着感"与状态事件延迟是直接代价；窗口是测出来的极值点，不是越大越好——10/04 §4.7 的同图对比法。）

## 5.13 架构师深水区 III：生产事故反查三例——"观测→前端"一段的专属盲区

（承接 [教程 13-Observation可观测/01-读懂输出：span树与观测生命周期] §1.11 的反查风格，聚焦本篇这一段；每例按症状→根因→第一动作→防复发。）

**事故① 大屏一开，业务接口跟着变慢（观测吞吐 > 推送吞吐）**

- **症状**：SSE 大屏接入后 `/chat` p95 爬升；订阅者越多越明显；极端时出现内存爬坡。
- **根因**：背压（backpressure：下游消费不过来时，上下游对"怎么办"的约定）没拍板。三处高频失守点：① 逐条推送无合帧——帧数=事件数，网络与前端解析被打爆；② sink 选了无界缓冲形态（[教程 13-Observation可观测/03-自定义Handler：收集Agent阶段事件流 §3.12] 表第一行的 List/无界 onBackpressureBuffer）——消费端慢，积压全堆在进程内，慢动作 OOM；③ 合帧/序列化做在了 accept() 所在的请求线程上——onStop 在请求路径同步执行（同篇 §3.11 坑② 的机制），推送侧越重，业务请求陪绑越重。
- **第一动作**：止血——推送链加 `bufferTimeout` 合帧、sink 换 `directBestEffort`（慢订阅者丢自己的，不拖请求线程）；再看丢弃率——缓冲满丢弃率 >0 即生产 > 消费，按 5.6 判据降事件粒度。
- **防复发**：上线前跑一遍 13/03 §3.12 的形态决策图，把"慢了丢谁"写成显式答案；事件生产率（事件/秒）与推送吞吐（帧/秒）各留一个指标，剪刀差即告警。

**事故② 大屏出现明文敏感参数（脱敏层缺失）**

- **症状**：安全巡检从 SSE 端点抓到手机号/工艺配方明文；或现场人员在大屏看到不该看的工具参数。
- **根因**：脱敏收口错层——只在"某一个 Handler"里截断（比如只改了调试用的打印 Handler），而 `AgentEventCollector` 直接读原始字段；且指望 `spring.ai.tools.observations.include-content=false` 兜底——开关管不到直接读字段的 Handler（[教程 13-Observation可观测/04-自定义Convention与Filter：工业标签与脱敏 §4.12] 管辖边界）。
- **第一动作**：止血——下线该 SSE 端点或摘掉对应 Handler Bean；根治——脱敏挪到 Filter 层（04 关 §4.3 范式）：Filter 在所有 Handler 消费前执行，一次改写，SSE/console/审计拿到的都是脱敏后内容。
- **防复发**：SSE 端点按"消费面"登记进脱敏回归测试（[教程 13-Observation可观测/10-观测测试与跨服务传播：TestObservationRegistry与trace透传 §10.1]——正常样本断言不变、敏感样本断言已脱）；新增 Handler 必须声明"读哪些字段、过没过 Filter"。对照：5.5 步骤 5 的"脱敏回归"正是这件事——Filter 加工对 SSE 链路生效是**测出来的**，不是设计出来的。

**事故③ 断线重连后时间线重复或空洞**

- **症状**：网络闪断自动重连后，同一段事件出现两遍；或时间线中间缺一块，前后对不上。
- **根因二选一**：**重复** = 前端把 replay 回放与本地已有事件直接 append——replay 不认识"你已经收过哪些"，没有 id 就没有去重依据；**空洞** = 事件早于保留窗口（§5.11 实测 B 的放大版）——时长窗口滚走、或条数窗口被高频事件挤出，服务端"想补也补不出"。
- **第一动作**：重复按 id 幂等去重（前端 UI 状态恢复正道在 [教程 10-React前端与AgenticUI/02-React与SSE流式UI §3.5]）；空洞先按 §3.4 的三种续传结局与服务端协商——给不了就让前端明示"已折叠 N 条历史"，或转 `/events` 拉全量（5.3 本来就是双通道）。
- **防复发**：事件带单调 id（§5.11 第一步）；把"保留窗口多大、断多久会空洞"写进端点文档——那是 SLA 承诺，不是实现细节。

> **一问自查**：三例的共同结构是什么？（提示：都是"生产侧/存储侧的默认行为"与"消费侧的假设"没对齐——背压没约定、脱敏没收口、窗口没承诺；三份对齐动作分别在 13/03 §3.12、13/04 §4.12、本篇 §5.11。）

## 5.14 架构师深水区 IV：分工地图——本篇管"观测怎么出门"

| 要深挖 | 正本 | 分工边界 |
|---|---|---|
| EventSource 写法 / rAF 合帧 / Last-Event-ID 前端代码 | [教程 10-React前端与AgenticUI/02-React与SSE流式UI] | 前端实现层；本篇管服务端推送策略与保留窗口 |
| 事件协议 / 帧粒度 / 合帧量化账 | [教程 10-React前端与AgenticUI/04-流式工具调用与事件协议 §4.6-4.7] | 协议层（业务事件 Thought/Tool/Token）；本篇管**观测**事件的取舍 |
| 时间线与打字机并轨的 UI 设计 | [教程 10-React前端与AgenticUI/03-Agentic-UI设计] | 双流体验设计；本篇供它数据形状 |
| 收集形态与背压丢失语义 | [教程 13-Observation可观测/03-自定义Handler：收集Agent阶段事件流 §3.12] | 形态决策正本；本篇是"选完形态之后，推送侧怎么落" |
| 脱敏三层防线与开关管辖边界 | [教程 13-Observation可观测/04-自定义Convention与Filter：工业标签与脱敏 §4.12] | 脱敏纪律正本；本篇管"前端这一层消费面"的落地 |
| 多实例事件聚合与开销总账 | [教程 13-Observation可观测/12-综合实战：工业巡检Agent可观测闭环] §12.11-12.12 | 收官视角的正本；5.6 表只是路标 |

**下一篇**：[教程 13-Observation可观测/06-Trace链路：traceId贯穿HTTP、LLM、工具与日志]——把所有观测用 traceId 串成一条跨阶段链路。

## 变更史

- **2026-11-21 企业级应用场景补充**：新增 §5.8 企业级应用场景（15 行行业速查总表〔制造工控运维大屏/电商客服工单协作屏/物流干线调度监控/医保结算审核监控大屏/电网变电站高频巡检/政务城市运行值班大屏/轨道交通车载诊断/银行跨境汇款审核/机场地服调度/冷链仓储温控巡检/水产养殖投喂监控/油气管线巡线机器人/供热管网巡检问答/港口集装箱闸口调度/全行业观测出前端方案评审——行业+落点组合与 00-04 关场景节零重复，视角 = 观测出门到前端的行业现场：帧序对账/帧字段与 event 分流/Last-Event-ID 续传/脱敏出屏/合帧渲染预算/快照+delta〕+ 6 场景 × test165 单 Boot 工程一次冷启按序 curl 全跑完：①制造运维大屏——真观测总线帧序列 curl -N 逐字对账（实测帧序 LLM→TOOL→LLM→CHAT_CLIENT，2.0.0 工具循环在 advisor 层、chatClient 压轴——00 关场景六闭合账本同源；TOOL 结果带引号 = DefaultToolCallResultConverter JSON 序列化实证；两轮 prompt摘要相同 = Prompt.getContents() 不拼工具响应文本实证）+ 重连回放逐字节相同 = replay(64) 断线重连语义 + 1 张订阅-回放-重连时序图；②电商客服协作屏——帧五字段全量（comment 帧/id 单调递增/首帧 retry:5000/event 行 phase-alert 分流），前端按 event 行两路 addEventListener；③物流调度监控——Last-Event-ID 精确续传（-H 模拟浏览器自动重连带头，required=false 首连兼容，按 id 从存储补缺口 3、4）+ 无头对照组全量 1..4；④医保审核大屏——容器级字段判据脱敏 Filter（姓名留首字/手机号 3+4/凭证号全掩/LinkedHashMap 保序重建）在 stop 中段改写，收集器与 SSE 帧同源只见掩码值（maskedConfirmed/rawNeverSeenByPipeline 双机器断言），answer 业务面原文/帧观测面掩码值同场对照，场景一纯文本工具被 startsWith("{") 闸门放行 = JSON 边界；⑤电网变电站高频巡检——bufferTimeout(5,300ms) 容量/时窗双触发各现一帧（8 事件→2 帧 5+3）+ 批内连续同 phase 折叠（TOOL ×2）；⑥政务值班大屏——快照+delta 第三档策略：订阅先收 snapshot 帧（coveredEvents+phase→最新摘要聚合定格，Flux.defer 按订阅时刻计算）再接 delta 帧，delta 通道 directBestEffort 的丢由快照兜底；全部零真实 LLM——FakeChatModel 剧本桩只覆写 call(Prompt) 唯一 abstract〔javap 实证〕+ getOptions() 返回 DefaultToolCallingChatOptions（不覆写工具池静默丢弃）；实跑取证：六次冷启动（57165/57207/57244/57448/57476/57494）+ 重复订阅/重复触发输出逐字节一致；15 个 java 块（启动类 1/公共件 6+工具 2/控制器 6）+pom/yaml 共 17 个源码块与 /tmp/test165 盘上文件程序化逐字节 diff 全 MATCH，7 份 curl -N 帧捕获 + 5 份 JSON 输出与文档输出块逐字对账；铁律 0 javap 补证：ChatClient.builder 五参重载（含 ToolCallingAdvisor.Builder）/ServerSentEvent.Builder 五方法（id/event/retry/comment/data）/ObservationFilter.map 函数式/ToolCallbacks.from(Object...)/bufferTimeout 四重载/Sinks.MulticastSpec.directBestEffort（directBestEffort 在 multicast() 之下非 ManySpec 直下）/Prompt.getContents 返回 String；**实证新知两条**：⑴ Sinks 直发通道正确路径是 Sinks.many().multicast().directBestEffort()（ManySpec 直下无 direct 方法，首编实抓）；⑵ Map.of 键序未定义在 SSE demo 第四次冷启动复踩（seed 响应键序翻转）——响应 Map 一律 LinkedHashMap 的 15 夹口径三度半复踩，本次写进场景三代码注释；**SSE 报文格式实证**：字段行冒号后无空格（event:agent-event）、帧字段写出行序 = id→event→retry→data、retry 值为毫秒（5s→retry:5000）、comment 行以": "前缀紧凑输出——帧格式与正文 §5.3 规格卡/05 夹 08 篇 ServerSentEvent.format() 实证互证；原 §5.8-5.13 顺移 §5.9-5.14（篇内自引 4 处定点同步：深水区引言 range 锚 §5.10~5.13→§5.11~5.14 与「到 §5.9 即毕业」→§5.10、事故③两处 §5.10→§5.11、一问自查「本篇 §5.10」→§5.11）；跨篇对本篇引用同步 12 篇 3 处（三形态残留扫描补抓：知识地图表 range 锚「| 05 | §5.10-5.13 |」→§5.11-5.14、自检问 12 全形锚 §5.10→§5.11、开销总账表缩写形「（05 §5.11）」→§5.12，逐处读语境核实均指本篇深水区）；篇尾补建变更史（本篇原无）
