# 附录 21：Reactor Sink 技术 — 02-SinksMany 多端广播（一场 AI 回答，PC/手机/投屏同看）

> **定位**：从零动手练 **Sinks.Many**——reactor-core 3.7.0（Boot 4.1.0 所带）的"一对多"广播阀门。场景全部取自你的 test20 Agent 工程（Spring Boot 4.1 + WebFlux + Spring AI 2.0）：**一场模型回答让多端同时看**（PC 发问、手机接着看、会议投屏全组看），以及半路加入看回放。**本篇完全自洽**（不依赖本分类夹其他篇，也不依赖体系任何教程/项目）。
>
> **工程底座（本篇自带）**：test20 工程（包根 `demo.test20`、端口 8081、单 profile `test20`），pom = `spring-boot-starter-webflux` + `spring-ai-starter-model-openai`（`dependencyManagement` 导入 `spring-ai-bom:2.0.0`），yaml 配 `spring.ai.openai.base-url: https://api.deepseek.com`、`api-key: ${DEEPSEEK_API_KEY}`、`chat.model: deepseek-chat`。

---

## 1. 从零说起：为什么"多端同看"是冷流做不到的

先看冷流的坑——最直觉的多端写法是**每个端都自己调一次模型**：

```java
// 每个 SSE 订阅都触发一次 chatClient 调用：3 个端 = 3 次模型调用、3 份 token 费、3 份不同内容
// 冷流的语义：Flux 默认"每个订阅者独立跑一遍上游"——这正是一问一答合适、多端同看致命的原因
@GetMapping(value = "/chat", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
public Flux<String> chat(@RequestParam String message) {
    return chatClient.prompt().user(message).stream().content();   // 冷流：订阅即执行
}
```

**冷流语义**：Flux 默认"每个订阅者独立跑一遍上游"——对 HTTP 请求这正合适（一人一答），对"同看一场"是灾难：内容不同步（三个模型调用采样各不相同）、成本翻倍、而且"投屏加入时回答已过半"根本表达不了。

**Sinks.Many 的解法**：造一个**可共享的阀门**——模型流只订阅**一次**（灌进阀门），N 个端订阅阀门的 `asFlux()`，同一场内容同时分发。一句话：**把"模型调用次数"和"观看人数"解耦**。

```mermaid
flowchart LR
    Q["用户提问一次"] --> M["ChatClient 流<br/>（只订阅一次，烧一份钱）"]
    M -->|"逐帧灌入"| S["Sinks.Many 阀门<br/>（每轮一个）"]
    S -->|"asFlux"| A["PC 端 SSE"]
    S -->|"asFlux"| B["手机端 SSE"]
    S -->|"asFlux"| C["投屏端 SSE"]
```

## 2. API 地图（javap 实证，reactor-core 3.7.0）

```java
// Sinks.many() → ManySpec，两大族：
//   multicast()  广播（不回放）：onBackpressureBuffer() / directAllOrNothing() / directBestEffort()
//   replay()     广播 + 回放：all() / latest() / latestOrDefault(v) / limit(n) / limit(Duration)
// Sinks.Many<T> 实证成员：
//   EmitResult tryEmitNext(T)             ← 非阻塞尝试推：返回结果码，成败自己判
//   void emitNext(T, EmitFailureHandler)  ← 推 + 失败处理策略（推荐入口）
//   EmitResult tryEmitComplete() / tryEmitError(Throwable)
//   void emitComplete(EmitFailureHandler) / emitError(Throwable, EmitFailureHandler)
//   int currentSubscriberCount()          ← 在线订阅者数（健康出口）
//   Flux<T> asFlux()                      ← 下游订阅端：订阅几次就有几个接收者
// EmitResult 实证：OK / FAIL_TERMINATED / FAIL_OVERFLOW / FAIL_CANCELLED / FAIL_NON_SERIALIZED / FAIL_ZERO_SUBSCRIBER
// EmitFailureHandler 实证：FAIL_FAST（静态常量）/ busyLooping(Duration)
```

三大支的全重载规格落表（javap 实证，reactor-core 3.8.6；全部方法返回 `Sinks.Many<T>`）：

| Spec | 方法（全重载） | 语义 |
|------|----------------|------|
| `unicast()` | `onBackpressureBuffer()` / `onBackpressureBuffer(Queue)` / `onBackpressureBuffer(Queue, Disposable)` / `onBackpressureError()` | **单订阅者**（第二个订阅者直接被拒）；自带缓冲可换自定义队列 |
| `multicast()` | `onBackpressureBuffer()` / `onBackpressureBuffer(int)` / `onBackpressureBuffer(int, boolean)` / `directAllOrNothing()` / `directBestEffort()` | 多订阅者直播；`onBackpressureBuffer(int, boolean)` 的 boolean = 自动取消（缓冲溢出时是否取消上游） |
| `replay()` | `all()` / `all(int)` / `latest()` / `latestOrDefault(T)` / `limit(int)` / `limit(Duration)` / `limit(Duration, Scheduler)` / `limit(int, Duration)` / `limit(int, Duration, Scheduler)` | 广播 + 新订阅者先回放历史（缓存上限由重载指定） |

`Sinks.Many` 接口成员规格（与上面 API 地图逐条对应）：

| 成员 | 签名 | 返回值/空值 | 失败语义 |
|------|------|-------------|----------|
| `tryEmitNext(T)` | T | `EmitResult` 结果码 | **不抛异常**，成败由你判 |
| `tryEmitComplete()` / `tryEmitError(Throwable)` | — / Throwable | `EmitResult` | 同上 |
| `emitNext(T, EmitFailureHandler)` | T + 处理器 | void | handler 返回 false（不重试）时**抛 `EmissionException`**（javadoc 实证 `@throws`） |
| `emitComplete(EmitFailureHandler)` / `emitError(Throwable, EmitFailureHandler)` | 同上 | void | 同上 |
| `currentSubscriberCount()` | 无参 | int（可为 0） | 在线订阅者数——健康监控出口 |
| `asFlux()` | 无参 | `Flux<T>`（每次订阅都是新接收者） | 下游订阅端 |

`EmitResult` 除六个枚举常量外还有四个实证成员：`isSuccess()` / `isFailure()` / `orThrow()` / `orThrowWithCause(Throwable)`——后两个把"判码-抛错"一步做掉，逐个判断的场景可直接用。`EmitFailureHandler.FAIL_FAST` 的真身是 `(signalType, emission) -> false`（sources 实证：任何失败立即返回不重试）→ 触发 `emit*` 抛 `EmissionException`；`busyLooping(Duration)` 则对 `FAIL_NON_SERIALIZED` 忙等重试到截止时间。

**tryEmitNext vs emitNext 的选择**：`tryEmitNext` 返回结果码**由你决定失败怎么办**（适合"弱端拒收不影响别人"的循环里逐个推）；`emitNext` 传 `EmitFailureHandler` 由策略处理（`FAIL_FAST` = 失败当场抛异常）。**大多数业务场景用 `emitNext + FAIL_FAST`**——失败可见好过静默吞。

**multicast 两个 direct 变体的分界**：

| 变体 | 行为 | 你的场景对应 |
|------|------|-------------|
| `directBestEffort()` | 某订阅者消费不动 → **只丢它的**，别人照常 | 多端直播（慢手机不拖垮 PC/投屏）——**首选** |
| `directAllOrNothing()` | 任一订阅者消费不动 → 全体一起失败 | 所有端步调必须一致（协同标注同价行情类） |

**replay 族的回放语义**：新订阅者加入时先**回放历史**再接直播——`all()` 全量、`latest()` 最后一帧、`limit(n)`/`limit(Duration)` 窗口。"半路加入看已播内容"的进程内实现就是它。

### 基础案例：最小广播三步（与 Agent 工程无关，纯看机制）

读懂上面规格后，先用与业务无关的三步把广播机制跑通（可直接贴进任意 main/测试方法观察输出）：

```java
// reactor-core 3.8.6 —— 最小广播：建阀门 → 订阅两次 → 灌帧
Sinks.Many<String> sink = Sinks.many().multicast().directBestEffort();   // ① 造阀门
sink.asFlux().subscribe(v -> System.out.println("A 收到: " + v));        // ② 观众 A 上线
sink.asFlux().subscribe(v -> System.out.println("B 收到: " + v));        // ② 观众 B 上线
sink.tryEmitNext("hello");                                               // ③ 灌一帧：A、B 同时收到
System.out.println(sink.tryEmitNext("world"));                           // 再灌一帧并看结果码：打印 OK
System.out.println(sink.currentSubscriberCount());                       // 在线观众数：打印 2
```

把这个基础案例改两处就能看到失败语义：先 `tryEmitComplete()` 再 `tryEmitNext("x")` 会返回 `FAIL_TERMINATED`；把 `directBestEffort()` 换成 `replay().all()` 再加一个迟到的第三订阅者，它会先收到 hello/world 再接直播——§3 的直播间就是这套机制套上 Agent 语境。

## 3. 完整实现：Agent 直播间（提问一次，多端同看）

```java
// demo/test20/push/AgentRoomBroadcaster.java —— 一场回答多端同看
package demo.test20.push;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Agent 直播间：每个提问轮次开一场（一个 Sinks.Many），模型流只订阅一次灌入阀门，多端订阅同一场。
 * 契约：轮次回答完 complete 并清房（Sinks 终止后不可复用——新提问开新房）。
 */
@Component
public class AgentRoomBroadcaster {

    private final ChatClient chatClient;

    // roundId → 本轮广播器。ConcurrentHashMap：ask/watch 来自不同请求线程
    private final Map<String, Sinks.Many<String>> rooms = new ConcurrentHashMap<>();

    public AgentRoomBroadcaster(ChatClient.Builder builder) {
        this.chatClient = builder.build();
    }

    /** 发起提问：开新房 + 模型流灌入（只订阅一次），返回 roundId 给各端订阅。 */
    public String ask(String message) {
        String roundId = "r-" + System.currentTimeMillis();
        // directBestEffort：多端直播首选——慢端丢帧只影响它自己，不拖累其他端
        Sinks.Many<String> sink = Sinks.many().multicast().directBestEffort();
        rooms.put(roundId, sink);
        chatClient.prompt().user(message).stream().content()
                .subscribe(
                        // tryEmitNext：弱端拒收（结果码非 OK）也不影响模型流继续——直播语义
                        chunk -> sink.tryEmitNext(chunk),
                        err -> { sink.tryEmitError(err); rooms.remove(roundId); },
                        () -> { sink.tryEmitComplete(); rooms.remove(roundId); });  // 答完收房
        return roundId;
    }

    /** 任意端看直播。半路加入想看已播内容 → 建房改用 Sinks.many().replay().all()（§4）。 */
    public Flux<String> watch(String roundId) {
        return Optional.ofNullable(rooms.get(roundId))
                .map(Sinks.Many::asFlux)
                // 房已散（答完清房）：给前端明确信号而不是空流悬挂——空流会让前端一直转圈
                .orElse(Flux.just("[round ended]"));
    }

    /** 在线端数：监控/对账出口（投屏前先看一眼有几个观众）。 */
    public int viewers(String roundId) {
        return Optional.ofNullable(rooms.get(roundId))
                .map(Sinks.Many::currentSubscriberCount).orElse(0);
    }
}
```

```java
// demo/test20/controller/AgentRoomController.java —— curl 即验
package demo.test20.controller;

import demo.test20.push.AgentRoomBroadcaster;
// 只 import 被调用的业务类与 Web 层注解：壳对 Reactor 广播细节零依赖
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Flux;

@RestController
@RequestMapping("/test20/agent-room")
public class AgentRoomController {

    private final AgentRoomBroadcaster broadcaster;

    public AgentRoomController(AgentRoomBroadcaster broadcaster) {
        // 壳只做参数转换：提问与广播逻辑全在 Broadcaster
        this.broadcaster = broadcaster;
    }

    /** 发起提问：立刻返回 roundId（模型流在后台跑，不阻塞这次 HTTP 响应）。 */
    @PostMapping("/ask")
    public String ask(@RequestParam String message) {
        // ask 与 watch 是两个端点：发起者拿到 roundId 后（转发给其他端），大家再各自订阅同一场
        return broadcaster.ask(message);
    }

    /** 任意端看直播：多端各 curl 一份 = 同时看同一场模型输出。 */
    @GetMapping(value = "/{roundId}", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<String> watch(@PathVariable String roundId) {
        // asFlux() 出来的 Flux 直接作为 SSE 响应体：这条连接就是阀门的一个订阅者，广播时自动收到帧
        return broadcaster.watch(roundId);
    }
}
```

**验证**（双终端同看一场）：

```bash
# 终端 3：发起提问（立刻拿到 roundId）
curl -s -X POST "localhost:8081/test20/agent-room/ask?message=介绍下RedisStream"
# 预期输出：r-1726489200000（立刻返回——回答在后台流式进行中）

# 终端 1/2：趁模型还在吐字时订阅（模拟 PC + 手机）
curl -N "localhost:8081/test20/agent-room/r-1726489200000" &
curl -N "localhost:8081/test20/agent-room/r-1726489200000" &
# 预期输出：两个终端逐字相同、进度同步——模型只被调用了一次（对比冷流省 2 份钱）
```

#### 失败排查

两个端内容不同步 → 某处又直连了一次 ChatClient（**广播的铁前提：模型流只 subscribe 一次**，全部帧只从 Sinks 阀门出去）；`watch` 立刻收到 `[round ended]` → 房已答完清房（半路加入场景看 §4 回放）；推帧报 `FAIL_TERMINATED` → 对已 complete 的 Sinks 再推（终止后不可复用，代码要保证清房后不再持有写入路径）。

## 4. 半路加入：replay 变体（"我从中间开始看"）

`directBestEffort` 不回放——**加入之前灌入的帧，新订阅者收不到**。要"半路加入看已播内容"，建房时换 `replay()` 族：

```java
// 建房处的唯一改动：multicast().directBestEffort() → replay().all()
// replay = 广播 + 新订阅者先回放历史再接直播（进程内实现，全在内存）
Sinks.Many<String> sink = Sinks.many().replay().all();
// 变体（javap 实证）：all() 全量回放 / latest() 只回最后一帧 /
//   latestOrDefault(v) 无历史给默认值 / limit(n) 只回最近 n 帧 / limit(Duration) 只回时间窗内的
```

**选型判断**：聊天回答类内容一帧几个字，半路加入从中间看没有意义——**用户体验上更好的是"直接从头看"**，`replay().all()` 恰好免费提供（回放 = 逐帧补齐）。而 `limit(200)` 这类窗口变体适合"历史只保最近 N 条防内存膨胀"的长直播。

**本篇反复出现的边界提醒**：replay 的"回放"是**进程内存级**的——实例重启、房已清（本篇 ask 完就清房）、多实例部署时另一实例上没有这场房，回放都不成立。**跨重启/跨实例的补看，真相源必须落在 Redis Stream / 数据库**——Sink 只负责"此刻这个进程里在线的端"。

## 5. 适用与不适用

**Sinks.Many 适用**：一份数据流多个接收者（直播/同看）、进程内扇出解耦（产数方不关心几个观众）、半路加入回放（replay 族）。
**Sinks.Many 不适用**：一问一答的单连接流（冷流直达即可，别引入阀门）；跨实例广播（Sinks 只在本进程内存里）；可靠投递（无确认语义，弱端拒收就是拒收——要可靠走落地日志 + 补拉）。

## 6. 回归验证

| # | 核对项 | 判据 |
|---|--------|------|
| 1 | 冷流为什么做不了多端同看 | 每订阅者独立跑上游 = N 次模型调用 N 份内容（§1） |
| 2 | 广播的铁前提 | 模型流只 subscribe 一次，帧只从阀门出（§3 排查） |
| 3 | directBestEffort vs directAllOrNothing | 弱端只丢自己 vs 全体一致；多端直播选前者（§2 表） |
| 4 | tryEmitNext vs emitNext 的取舍 | 结果码自查 vs FAIL_FAST 当场抛；多数场景后者（§2） |
| 5 | replay 族的回放语义与边界 | 半路加入补历史；进程内存级，跨重启失效（§4） |
| 6 | 双终端 curl 可复跑 | §3 验证：逐字相同、进度同步、只烧一份钱 |

### 合上书自测

1. 冷流为什么做不了"多端同看一场"？三个症状分别对应冷流的哪条语义？
2. 广播的铁前提是什么？违反它的代码长什么样、后果是什么？
3. `directBestEffort` 与 `directAllOrNothing` 各押注了什么？慢端拒收时两个变体各自的行为？
4. `tryEmitNext` 返回 `FAIL_ZERO_SUBSCRIBER` 时帧去哪了？这在你的直播场景里算故障还是正常分支？
5. 房间为什么"答完必须清房"？`FAIL_TERMINATED` 是在什么操作之后必然出现的？
6. 半路加入想"从头看"，建房处改哪一行？它的内存边界是什么？

**延伸阅读（可选，非前置）**：连接级一对一推送与取消控制（FluxSink）是独立专题；跨实例分发与断线补发（Redis Stream + 落地日志）是另一个独立专题。
