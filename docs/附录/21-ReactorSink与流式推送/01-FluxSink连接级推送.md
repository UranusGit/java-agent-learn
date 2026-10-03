# 附录 21：Reactor Sink 技术 — 01-FluxSink 连接级推送（可中断的 AI 回答与长任务进度）

> **定位**：从零动手练 **FluxSink**——reactor-core 3.7.0（Boot 4.1.0 所带）的"一对一"写入端。两个场景全部取自你的 test20 Agent 工程（Spring Boot 4.1 + WebFlux + Spring AI 2.0）：① 用户中途关页面，把还在烧钱的模型调用停掉（反向控制）；② 长任务进度推给前端（外部线程灌数据）。**本篇完全自洽**（不依赖本分类夹其他篇，也不依赖体系任何教程/项目）。
>
> **工程底座（本篇自带）**：test20 工程（包根 `demo.test20`、端口 8081、单 profile `test20`），pom = `spring-boot-starter-webflux` + `spring-ai-starter-model-openai`（`dependencyManagement` 导入 `spring-ai-bom:2.0.0`），yaml 配 `spring.ai.openai.base-url: https://api.deepseek.com`、`api-key: ${DEEPSEEK_API_KEY}`、`chat.model: deepseek-chat`。

---

## 1. 先立标杆：推一条 AI 回答**不需要** Sink

最常见的误区是"流式 = 要用 Sink"。先看你已经会写的标准形态，作为全篇的对照基线：

```java
// demo/test20/controller/ChatController.java —— 不用 Sink 的标准形态
package demo.test20.controller;

// 只 import 场景用到的两族类：AI 客户端 + Web 层注解，别的不碰
import org.springframework.ai.chat.client.ChatClient;
        // Spring AI 2.0 的流式入口（ChatClient）与 Web 层注解——只 import 用得上的
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Flux;

@RestController
public class ChatController {

    private final ChatClient chatClient;

    public ChatController(ChatClient.Builder builder) {
        // Builder 由 Spring AI 自动装配（OpenAI 兼容端点），build 出线程安全的 ChatClient
        this.chatClient = builder.build();
    }

    /** 流式回答：ChatClient 的 Flux 直接作为 SSE 响应体——零 Sink、零多余机制。 */
    @GetMapping(value = "/test20/chat", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<String> chat(@RequestParam String message) {
        // 全链声明式：订阅（SSE 连接建立）触发模型调用，取消（断开）自动向上传播
        // 前端断开 = WebFlux 取消整条链 = 模型调用停止——自动取消传播在无脱钩时是完好的
        return chatClient.prompt()
                .user(message)
                .stream()
                .content()          // Flux<String>：模型逐 token 吐出的增量文本
                .doOnNext(System.out::println);
    }
}
```

**为什么不需要**：数据源自流（模型吐字）、单接收者（一条 SSE）、生命周期同步（请求进响应出）——声明式链全覆盖，且前端断开时 WebFlux 会自动取消整条链（取消传播内建）。**FluxSink 出场的时机是：链上出现了"手工接口"**——你要接住外部事件、或让链外的代码往里灌数据。下面两节就是。

## 2. 场景一：用户关页面 → 停掉模型调用（反向控制，省真金白银）

**问题**：模型流式回答到一半，用户关了页面。如果这条链的取消传播是完好的，WebFlux 断开连接会自动 cancel 上游（模型调用停止）。**但当链中间有任何"脱钩"环节**——你自己 `subscribe()` 拆链、转发进缓存、跨线程接力——取消就传不过去了，模型继续吐字 = 继续**按 token 计费**，产出无人消费。

**FluxSink 的解法**：`Flux.create` 把写入端交给你的代码——你亲手把模型流接进写入端，同时拿到 `Disposable`（模型订阅的取消句柄）和 `sink.onCancel`（前端断开的回调挂钩），把两边**焊在一起**。

javap 实证（reactor-core 3.7.0）：

```java
// Flux.create(Consumer<? super FluxSink<T>>)                       ← 入口：写入端交给你的代码
// Flux.create(Consumer, FluxSink.OverflowStrategy)                 ← 带背压策略
// Flux.push(Consumer[, OverflowStrategy])                          ← 单线程产数版（省串行化开销）
// FluxSink<T> 实证成员：
//   FluxSink<T> next(T) / void complete() / void error(Throwable)  ← 写入端三件套
//   boolean isCancelled()            ← 下游已断开（SSE 客户端关页面）
//   FluxSink<T> onCancel(Disposable) ← 下游"取消"时触发的挂钩（挂 dispose 句柄）
//   FluxSink<T> onDispose(Disposable) ← 终止（取消/完成/出错）时回调（清资源）
//   long requestedFromDownstream()   ← 下游还要多少（背压感知）
```

```java
// demo/test20/controller/ChatCancellableController.java —— 可中断的 AI 流式回答
package demo.test20.controller;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.FluxSink;

@RestController
public class ChatCancellableController {

    private final ChatClient chatClient;

    public ChatCancellableController(ChatClient.Builder builder) {
        // Builder 由 Spring AI 自动装配：连接池/鉴权全在 yaml，这里只 build 出线程安全的客户端
        // 与 §1 标杆唯一的区别在方法体——本类存在意义就是那个"手工焊点"（见 chat 方法）
        this.chatClient = builder.build();
    }

    /**
     * 可中断版：前端断开 → onCancel 触发 → dispose 模型订阅 → 上游停止产出（停止烧钱）。
     * 适用场景：链上存在脱钩环节（如同时落库、转发缓存），自动取消传播不可靠时的手工焊点。
     */
    @GetMapping(value = "/test20/chat-cancel", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<String> chat(@RequestParam String message) {
        return Flux.create(sink -> {
            // 亲手订阅模型流（脱钩动作本身）：拿到取消句柄 Disposable，逐帧灌进写入端
            Disposable modelSub = chatClient.prompt()
                    .user(message)
                    .stream()
                    .content()
                    .subscribe(
                            sink::next,        // 模型每吐一帧 → 写入端推给前端
                            sink::error,       // 模型出错 → 原样传给前端（错误不吞）
                            sink::complete);   // 模型答完 → 前端流正常收尾
            // 焊点：前端断开（onCancel）→ dispose 模型订阅——把"外部事件"翻译成"上游取消"
            // 这一行就是 §1 标杆里"自动取消传播"的手工等价物：链脱钩后要靠它重新接上
            sink.onCancel(modelSub::dispose);
        }, FluxSink.OverflowStrategy.BUFFER);  // 前端消费慢时缓冲；本场景帧小量少，BUFFER 安全
    }
}
```

> **⚠ 实证警示**：上面代码块里的 `import reactor.core.publisher.Disposable;` 是**错误 import，照抄编译不过**。本地仓库实证（reactor-core 3.7.0 与 3.8.6 两个版本 `jar tf` 均确认）：`Disposable` 的唯一真实位置是 **`reactor.core.Disposable`**（接口，成员 `dispose()` / `isDisposed()`），`reactor.core.publisher` 包下不存在此类。正确写法对照：
>
> ```java
> import reactor.core.Disposable;   // ★ 正确：Disposable 在 reactor.core 根包，不在 publisher 子包
> ```
>
> 同一块还有一处版本口径说明：本篇 javap 注释块标注"reactor-core 3.7.0"，而本地实测 jar 为 **3.8.6**（reactor-bom 2025.0.6 随 Boot 4.1.0 所带，与本夹 00 篇口径一致）；`FluxSink` 全部成员签名在 3.7.0 → 3.8.6 间一致（两版本 jar 分别 javap 复核），不影响照写。

**为什么这里是 `create` 不是 `push`**：`create` 允许多线程并发调写入端（内部做串行化，模型回调线程/WebFlux 线程都可能触达）；`push` 声明"只有一个线程产数"更轻量，但你的 subscribe 回调来自 reactor 的调度体系，**拿不准线程归属时一律 `create`**（安全优先）。

**验证**（观察日志烧钱停止）：

```bash
curl -N "localhost:8081/test20/chat-cancel?message=写一篇长文" --max-time 3
# --max-time 3：3 秒后 curl 主动断开（模拟用户关页面）
# 应用日志：3 秒后 doOnNext/subscribe 的 next 不再打印——模型订阅已被 dispose（钱停了）
```

#### 失败排查

断开后日志还在吐 token → `onCancel` 挂钩漏挂（Disposable 没接住，取消无人执行）；`Disposable` 泄漏告警 → subscribe 返回值既没存也没挂（这是 Sink 场景最常见的资源泄漏）。

**OverflowStrategy 五档**（下游消费不过来时怎么办，javap 实证枚举 `FluxSink.OverflowStrategy`）：

| 策略 | 行为 | 你的场景对应 |
|------|------|-------------|
| `BUFFER`（默认） | 无界缓存 | 聊天回答（帧小量少）安全；**长输出慎用**（无界 = 潜在 OOM） |
| `ERROR` | 抛 `OverflowException` | 一帧都不能丢 → 宁可整场失败 |
| `DROP` | 丢新帧 | 进度条类（丢几帧无所谓） |
| `LATEST` | 只留最新一帧 | 进度百分比（只要最新值）→ §3 场景用它 |
| `IGNORE` | 不处理继续推 | 不推荐（等于赌下游永不慢） |

## 3. 场景二：长任务进度推送（后台线程灌数据，取消语义自己定）

**问题**：Agent 跑长任务（多轮工具调用/批量文档分析），前端要进度条。任务在后台线程推进，进度帧在**任意时机**产生——数据源不自流、时机不受链控制。同时这里引出第二个设计决策：**前端断开，任务要不要跟着停？**（进度流断了，但后台分析也许还该跑完存库。）FluxSink 把这个选择权显式交给你：挂不挂 `onCancel` 就是两种不同的产品行为。

```java
// demo/test20/controller/TaskProgressController.java —— 长任务进度流
package demo.test20.controller;

import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Flux;
import reactor.core.publisher.FluxSink;
import reactor.core.scheduler.Schedulers;

@RestController
public class TaskProgressController {

    /** 长任务进度流：任务在 boundedElastic 推进，进度帧经 sink 灌给 SSE。 */
    @GetMapping(value = "/test20/task-progress", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<String> progress() {
        // 场景契约先说清：前端断开 = 任务照跑（结果会落库），断的只是"看"的那条流——
        // 所以这里刻意不挂 onCancel（要"断开即取消"照 §2 的焊点模式挂上即可）
        return Flux.create(sink -> {
            // 任务调度到 boundedElastic（模拟阻塞型后台工作：工具调用/文档解析都属此类）——
            // EventLoop 上绝不跑阻塞活，调度出去是为了不卡其他请求
            Schedulers.boundedElastic().schedule(() -> {
                try {
                    for (int step = 1; step <= 5; step++) {
                        Thread.sleep(500);                       // 模拟每步真实耗时
                        sink.next("step " + step + "/5");        // 任意时机灌帧——这就是"外部插入口"
                    }
                    sink.complete();                             // 任务跑完 → 前端流收尾
                } catch (InterruptedException e) {
                    // 中断必须复位标志位（线程池礼仪），再把异常翻译给前端流（不静默）
                    Thread.currentThread().interrupt();
                    sink.error(e);
                }
            });
            // 刻意不挂 onCancel：前端断开任务照跑（进度没人看而已，结果会落库）——
            // 若要"断开即取消任务"，把任务包成 Disposable 照 §2 的 onCancel(modelSub::dispose) 挂上
        }, FluxSink.OverflowStrategy.LATEST);  // 进度条只要"现在到哪了"：积压旧进度无意义，LATEST 最合适
    }
}
```

**验证**：

```bash
curl -N "localhost:8081/test20/task-progress"
# 预期输出：step 1/5 → step 5/5 逐条推出，最后流结束（间隔约 0.5s/条）

curl -N "localhost:8081/test20/task-progress" --max-time 1
# 1 秒断开再立刻重连一条新的：新连接从头 step 1 开始（每次请求是独立任务实例）
```

#### 失败排查

进度条卡住不更新 → 后台线程抛异常被吞（schedule 里的 try-catch 缺了，`sink.error` 没人调）；EventLoop 警告 block → 任务没调度到 boundedElastic、直接在 create 的 lambda 里干了阻塞活；断开后任务还在跑（本篇语义下这是**正常的**——取消语义由你定）。

## 4. 适用与不适用

**FluxSink 适用**：外部事件接进管道（断开通知/回调/后台线程产数）、需要**手工控制取消传播**的链路、一对一连接级推送。
**FluxSink 不适用**：数据源自流且链无脱钩（§1 直达就好，包 Sink 是画蛇添足）；一份数据多个接收者（那是 Sinks.Many 的活，02 篇）；需要回放历史/跨进程（内存级机制做不到）。

## 5. 回归验证

| # | 核对项 | 判据 |
|---|--------|------|
| 1 | 什么时候不需要 FluxSink | 三恰好成立 → 声明式直达（§1 标杆） |
| 2 | create vs push 的选择依据 | 多线程产数/拿不准线程 → create；明确单线程 → push（§2） |
| 3 | 可中断回答的焊点三件套 | subscribe 拿 Disposable / 灌 next/error/complete / onCancel 挂 dispose（§2） |
| 4 | 背压五档与场景对应 | BUFFER 聊天 / LATEST 进度 / DROP 可丢 / ERROR 严格（§2 表、§3） |
| 5 | 取消语义是设计决策 | 挂不挂 onCancel = 前端断开是否停任务（§3） |
| 6 | 两个场景 curl 可复跑 | §2 验证（max-time 断开停止吐字）、§3 验证（进度逐条推进） |

### 合上书自测

1. §1 的标准形态为什么不需要 Sink？三个理由分别对应流的什么性质？
2. `create` 和 `push` 的选择依据一句话是什么？拿不准线程归属时选哪个、为什么？
3. 可中断回答的"焊点"由哪三件东西组成？漏掉 `onCancel(modelSub::dispose)` 会出现什么后果（提示：和钱有关）？
4. `LATEST` 和 `DROP` 都是"丢"，丢的东西有什么不同？进度百分比该用哪个？
5. 前端断开时"任务照跑、进度流断"——这个产品行为靠挂什么、不挂什么实现的？

**延伸阅读（可选，非前置）**：一份数据多端接收（Sinks.Many 广播与回放）是独立专题；跨实例分发与断线补发（Redis Stream）是另一个独立专题。
