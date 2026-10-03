# 项目 07：跨国多租户 SaaS Agent 平台 — 07-SLO 与容量规划：SLI 计量、错误预算与发布冻结

> **定位**：把"感觉稳定"变成"承诺可兑现"——四类 SLI 计量埋点（可用性 / TTFT / 流完整性 / 活跃连接）、错误预算燃烧率双窗口评估、**预算冻结 → 灰度发布被拒**的联动闭环、SSE 长连接的容量三维模型。**学习态口径**：SLI 数据源 = 进程内 Micrometer（`/actuator/metrics` 出口）+ 内存快照差分窗口；Prometheus 窗口查询、k6 压测、HPA 全部保留为 §8「生产态升级」蓝图。**pom.xml 零新依赖**（actuator 与 metrics 暴露在 00/04 篇已就位）。
>
> **本篇组织 = 步骤流**：6 个步骤，每步一小段代码（≤50 行/块，整类替换除外）+ `✅ 立即验证`（完整 curl + 预期输出原文 + 一行失败排查，内联本步）。**抄完一步、跑一步、看到效果，再进下一步**。所有类只在被使用的步骤出现。
>
> **前篇契约速览**（本篇直接消费的 01-06 篇产物；包位与类型以各篇终态为准）：
>
> | 前篇产物 | 形态 | 本篇消费点 |
> |---------|------|-----------|
> | 06 篇终态 `ChatService` | `doFinally` 全信号收尾（归因/回账/落流水/发布观测四口同点）+ Prompt 灰度 system + 三参 resolve | 步骤 1 整类替换：织入 SLI 埋点；步骤 2 再替换：织入连接 Gauge |
> | 00/04 篇 actuator | `management.endpoints.web.exposure.include: health,metrics,configprops` | 全篇 SLI 读数的验证出口（`/actuator/metrics`） |
> | 06 篇灰度 `ReleaseService` / `ReleaseController` | `demo.demo07.gray`：指针推进（`POST /demo07/gray/releases/advance`）+ 门禁评估 | 步骤 5 织入预算冻结门禁（`advance` 首行 `assertNotFrozen`） |
> | 05 篇 `BillingExceptionHandler` | `@RestControllerAdvice` + `@Order(-1)` 的 409 映射 | 步骤 5 同款纪律：`SloExceptionHandler` |
>
> 「遇到阻塞？→ [教程 04-企业级架构主干/13-部署与运维 §容量规划]、[教程 04-企业级架构主干/10-容错与弹性设计]、[教程 08-架构师进阶/04-Agent性能优化]；API 真实性以 [附录 05-SpringAI2-API基准] 为准」

---

## 1. 四问

| 问 | 答 |
|----|----|
| **新增了什么需求** | ① SLI/SLO/错误预算体系落地为代码 ② 对话链路 SLI 计量埋点 ③ 错误预算燃烧率双窗口评估 + 调度 ④ 预算冻结与灰度发布联动（预算 = 发布许可证）⑤ SSE 活跃连接指标（容量第一维的出口） |
| **影响了哪些模块** | 新增 `slo` 模块（计量 / 预算 / 门禁 / 出口端点）；对话链路 `ChatService` 两步增量织入埋点；06 篇灰度推进首行织入门禁。**pom.xml 零变化** |
| **架构如何演进** | "感觉稳定" → **数字化的 SLI/SLO + 预算驱动的发布纪律**：稳定性与迭代速度的冲突不再靠吵架，靠燃烧率数字裁决；容量从"再挂两台" → 三维建模 |
| **上一版痛点是什么** | 06 篇 §8：指标门禁评估的是"本次发布"的质量，平台整体的稳定水位没有承诺、没有预算、没有"烧穿了就停发"的机制；容量靠感觉，SSE 长连接的容量特性与传统 Web 完全不同 |

### 1.1 本节核对（四问）

- [ ] 五件新增需求（SLI 埋点 / 预算评估 / 冻结联动 / 连接指标 / 容量建模）能在 §4-§5 各步骤找到落点
- [ ] "架构演进"答案（数字化 SLI/SLO + 预算驱动发布纪律）与步骤 1（埋点）、步骤 3（评估）、步骤 5（冻结联动）的实现一致
- [ ] 06 篇痛点（平台级稳定无承诺）与本篇对策（SLO + 错误预算）能对应

## 2. SLO 体系：SLI 口径与错误预算

### 2.1 四类 SLI 与 SLO 承诺

| SLI | 定义（本篇代码口径） | SLO（Enterprise 档） | 错误预算 |
|-----|---------------------|---------------------|---------|
| 可用性 | 成功收尾的对话流占比（`sli.availability`，outcome 分 success/failure） | 99.9%/月 | 43.2 分钟等价错误量 |
| 首字延迟（TTFT） | 请求进入 → 第一个 token 到达（`sli.ttft`） | P95 < 2.5s，95% 请求达标 | 与发布门禁联动 |
| 流完整性 | 流启动后未中断占比（`sli.stream`，phase 分 started/broken） | 中断率 < 0.5% | — |
| 活跃连接 | 当前未收尾的 SSE 流数（`sse.connections.active` Gauge） | 容量观测（单实例设计线 5k） | HPA 扩缩信号（§8） |

**TTFT 进 SLI 的意义（ADR-220）**：对话场景"请求 200 但 8 秒才出首字"在客户体验上等于不可用——SaaS 的可用性承诺必须含延迟维度，否则 SLA 变成文字游戏。

**一次对话流的 SLI 记账矩阵**（埋点的全部规则就这一张表，步骤 1 按它写代码）：

| 流收尾信号 | 可用性 | 流完整性 | 活跃连接 |
|-----------|--------|---------|---------|
| `ON_COMPLETE`（自然完成） | success +1 | — | -1 |
| `CANCEL`（客户端断开） | —（不计成也不计败） | broken +1 | -1 |
| `ON_ERROR`（平台故障） | failure +1 | broken +1 | -1 |

**口径边界（照抄前必读，两句话）**：① SLI 只埋在对话流（`doChat`）内——配额 429、高峰降级等**业务边界拒绝**发生在流启动之前，不进 SLI：SLO 承诺的是平台故障面，不是商业规则的执行力度（生产态可另列"含降级的客户体验 SLI"）。② TTFT 记在**首帧**不记流尾——记在流结束的"TTFT"实为总时长，是初学者最常见的埋点错位。

**错误预算（Error Budget）**：月度 SLO 99.9% 意味着每月允许 0.1% 的错误率（30 天 × 24h × 60min × 0.1% ≈ 43.2 分钟等价错误量）。**燃烧率（burn rate）= 窗口实际错误率 ÷ 预算错误率**：燃烧率 1.0 = 按预算速度匀速消耗（月末恰好烧完）；燃烧率 14.4 = 1 小时烧掉 2% 月预算（Google SRE 多窗口告警的标准判据）。本篇采用**双窗口判冻**：

| 窗口 | 判冻线 | 含义 |
|------|--------|------|
| 1h | burn rate > 14.4 | 1h 内烧掉 2% 月预算 → 快速燃烧，立即冻结 |
| 6h | burn rate > 6.0 | 6h 内烧掉 5% 月预算 → 慢性燃烧，同样冻结 |

```mermaid
flowchart LR
    SUB["调度每分钟采样<br/>(学习态: 内存快照差分)"] --> EVAL["燃烧率评估<br/>1h/6h 双窗口"]
    EVAL -->|"双窗口均低于判冻线"| NORMAL["正常发布节奏<br/>(灰度照常推进)"]
    EVAL -->|"任一窗口烧穿"| FREEZE["frozen = true<br/>冻结一切非紧急发布"]
    FREEZE -->|"灰度推进请求"| GATE["assertNotFrozen<br/>409 RELEASE_FROZEN"]
    GATE -->|"窗口滚动<br/>燃烧率回落"| RECOVER["frozen = false<br/>自动解冻"] --> NORMAL

    style FREEZE fill:#ffebee
    style GATE fill:#ffebee
```

**错误预算 = 发布许可证（ADR-238）**：预算烧光时，一切非紧急变更冻结（**包括灰度推进**——这正是步骤 5 要织进 06 篇发布链路的门禁）。它把"稳定性 vs 迭代速度"的无限争吵，变成一个数字决策：想发版？先让燃烧率降回来。

### 2.2 本节核对（SLO 体系）

- [ ] 记账矩阵三行（完成/断开/错误）各自的计数组合能背出——步骤 1 的 `doFinally` 就是它的代码化
- [ ] "业务边界拒绝不进 SLI"的口径理由能说清（SLO 承诺平台故障面，不是商业规则执行）
- [ ] 燃烧率 14.4/6.0 与"2% / 5% 月预算"的换算关系能复述

## 3. 动手前：前置设施确认（2 分钟）与本篇新增结构

本篇**零新依赖**。动手前先确认 05/06 篇终态在位（本篇在其上叠加）：

```bash
# ① 06 篇终态 ChatService（步骤 1 的替换基线：doFinally 四口同点 + Prompt 灰度 system + 三参 resolve）
grep -n "prompts.effective\|releaseMonitor.record" demo/demo07/chat/service/ChatService.java
# ② metrics 出口已暴露（04 篇配置；本篇全部 SLI 读数走这里）
grep -n "include: health,metrics" src/main/resources/application-demo07.yaml
# ③ 06 篇灰度推进（步骤 5 织入门禁的宿主；以 06 篇终态为准）
grep -n "public void advance" demo/demo07/gray/service/ReleaseService.java
```

预期：① 有 `prompts.effective` 与 `releaseMonitor.record` 命中（SLI 收尾正是织在同一个 `doFinally`）；② 有命中；③ 能定位到 06 篇的推进方法。缺任何一条 → 先回到对应篇补齐再进本篇。

本篇结束时你会建成的结构总览（**代码按步骤逐步出现，不要提前抄**；每目录一句话用途）：

```
demo/demo07
├── slo/                              # 本篇新增：SLO 域（SLI 计量 → 预算评估 → 冻结门禁）
│   ├── service/                      # SLO 业务：SliMeter（SLI 计量）、SseConnectionGauge（连接 Gauge）、
│   │                                 #   BudgetWindow（快照差分窗口）、ErrorBudgetService（燃烧率判定）、
│   │                                 #   ErrorBudgetScheduler（分钟调度）、BudgetGate（发布门禁）
│   └── controller/                   # SLO HTTP 壳：SloController（/demo07/slo 出口）+
│                                     #   SloExceptionHandler（409 冻结映射，@Order(-1) 同 05 篇纪律）
├── chat/service/ChatService.java     # 06 篇终态两步整类替换：步骤 1 织 SLI 埋点、步骤 2 织连接 Gauge
└── gray/service/ReleaseService.java  # 06 篇终态：步骤 5 在 advance 首行织入 assertNotFrozen
```

> **为什么 slo 域没有 config 子包**：全部类用 `@Service`/`@Component`/`@RestController` 组件扫描装配即可，没有自定义 Bean 装配需求——config 按需才建（能晚则晚，同 03 篇 quota / 05 篇 billing 的裁定）。`@EnableScheduling` 直接标在调度类上，不为它单开配置类。

---

## 4. 步骤流（抄一步、跑一步）

### 步骤 1：SLI 计量埋点——SliMeter 挂进对话链路

**为什么**（先答三问）：①这一步加的是什么？——`SliMeter`：四类 SLI 中前三类（可用性 / TTFT / 流完整性）的**唯一计量点**，Micrometer counter/timer 落地，`/actuator/metrics` 直出。②为什么此刻需要？——SLO 的第一原则是**先有 SLI 才有 SLO**：没有埋点，99.9% 只是一句营销话术；而埋点必须长在对话链路的收尾点上（05 篇 `doFinally` 已经是全信号收尾点——归因/回账/落流水都在那，SLI 记账同点织入，一次改对三处复用）。③为什么这么写？——三个细节：**TTFT 记首帧**（`acc` 还为空时的那个 token 就是第一个字，计时起点在 `chat()` 入口——客户视角是"我发出请求"，不是"模型开始吐字"）；**CANCEL 不计失败**（客户端主动断开不是平台故障，但它确实中断了流——进流完整性不进可用性，见 §2.1 记账矩阵）；**counter 带 outcome/phase 标签**（一个 meter 名两个维度，`/actuator/metrics?tag=` 直查，不用建两套指标）。

`demo/demo07/slo/service/SliMeter.java`（新文件）：

```java
package demo.demo07.slo.service;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

import org.springframework.stereotype.Component;

import java.time.Duration;

/** SLI 计量：可用性 / 首字延迟 / 流完整性三类（对话链路 doFinally 是唯一写入点，§2.1 记账矩阵）。 */
@Component
public class SliMeter {

    private final Counter success;
    private final Counter failure;
    private final Timer ttft;
    private final Counter streamStarted;
    private final Counter streamBroken;

    public SliMeter(MeterRegistry registry) {
        this.success = registry.counter("sli.availability", "outcome", "success");
        this.failure = registry.counter("sli.availability", "outcome", "failure");
        this.ttft = registry.timer("sli.ttft");
        this.streamStarted = registry.counter("sli.stream", "phase", "started");
        this.streamBroken = registry.counter("sli.stream", "phase", "broken");
    }

    /** 流自然完成：可用性成功 +1。 */
    public void recordSuccess() {
        success.increment();
    }

    /** 流内平台故障：可用性失败 +1（业务 4xx 拒绝不算，§2.1 口径）。 */
    public void recordFailure() {
        failure.increment();
    }

    /** 首字延迟：请求进入 → 第一个 token 到达。 */
    public void recordTtft(long millis) {
        ttft.record(Duration.ofMillis(millis));
    }

    /** 流启动（订阅建立）：此后中断才计 broken。 */
    public void recordStreamStarted() {
        streamStarted.increment();
    }

    /** 流中断（取消或错误；自然完成不算）。 */
    public void recordStreamBroken() {
        streamBroken.increment();
    }
}
```

在 `demo/demo07/chat/service/ChatService.java` **整类替换为**（06 篇终态为基线，织入 SLI 埋点。**基线声明**：①本类以 06 篇终态为准——05 篇的配额闸门 → 路由 → 按池选模型 → `doFinally` 收尾之上，叠了 06 篇步骤 3 的 Prompt 灰度 system（`.system(prompts.effective(tenantId))`）、步骤 4 的发布观测上报（`releaseMonitor.record`）与 `TenantCanary` 注入、步骤 6 的三参 resolve（灰度覆盖按租户批次生效）；②`doFinally` 里已有归因/回账/落流水/发布观测四行，SLI 收尾**追加在同一个块内**，不另设收尾点。若你的 06 篇终态在细节上与此基线不同，以本类完整代码为准——SLI 埋点见注释「本步新增」行）：

```java
package demo.demo07.chat.service;

import demo.demo07.billing.service.UsageLedger;
import demo.demo07.gray.service.PromptTemplateRegistry;
import demo.demo07.gray.service.ReleaseMonitor;
import demo.demo07.gray.service.TenantCanary;
import demo.demo07.identity.Plan;
import demo.demo07.quota.service.QuotaGuard;
import demo.demo07.routing.ModelRoute;
import demo.demo07.routing.ModelPreferenceStore;
import demo.demo07.routing.PeakDegradeException;
import demo.demo07.routing.TenantModelRouter;
import demo.demo07.routing.UsageAttributionMeter;
import demo.demo07.slo.service.SliMeter;
import demo.demo07.tenant.AuthContext;
import demo.demo07.tenant.AuthContextFilter;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.stereotype.Service;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.SignalType;

import java.util.UUID;

/** 对话业务：配额闸门 → 路由 → 按池选模型 → 归因/回账/落流水/发布观测/SLI 收尾。 */
@Service
public class ChatService {

    private final ChatClient.Builder chatClientBuilder;
    private final QuotaGuard quotaGuard;
    private final TenantModelRouter router;
    private final ModelPreferenceStore preferences;
    private final UsageAttributionMeter attribution;
    private final UsageLedger usageLedger;
    private final PromptTemplateRegistry prompts;
    private final TenantCanary canary;
    private final ReleaseMonitor releaseMonitor;
    private final SliMeter sli;

    public ChatService(ChatClient.Builder chatClientBuilder, QuotaGuard quotaGuard,
                       TenantModelRouter router, ModelPreferenceStore preferences,
                       UsageAttributionMeter attribution, UsageLedger usageLedger,
                       PromptTemplateRegistry prompts, TenantCanary canary,
                       ReleaseMonitor releaseMonitor, SliMeter sli) {
        this.chatClientBuilder = chatClientBuilder;
        this.quotaGuard = quotaGuard;
        this.router = router;
        this.preferences = preferences;
        this.attribution = attribution;
        this.usageLedger = usageLedger;
        this.prompts = prompts;
        this.canary = canary;
        this.releaseMonitor = releaseMonitor;
        this.sli = sli;
    }

    public Flux<String> chat(String sessionId, String message) {
        return Flux.deferContextual(ctx -> {
            long startMs = System.currentTimeMillis();   // 本步新增：TTFT 起点 = 请求进入（订阅时刻）
            AuthContext auth = ctx.get(AuthContextFilter.AUTH_CONTEXT_KEY);
            // 闸门与路由消费 Plan 枚举、配额账本键是 UUID（03 篇）；AuthContext 里两者均为 String（01 篇）——入口一次转换
            Plan plan = Plan.valueOf(auth.plan());
            UUID tenantUuid = UUID.fromString(auth.tenantId());
            long estimated = estimateTokens(message);
            StringBuilder acc = new StringBuilder();
            return Mono.fromSupplier(() -> quotaGuard.authorize(
                            tenantUuid, plan, sessionId, estimated))
                    .flatMapMany(receipt -> router.resolve(
                                    plan, auth.tenantId(),        // 06 篇步骤 6：三参——灰度覆盖按租户批次生效
                                    preferences.preferenceOf(auth.tenantId()))
                            .flatMapMany(route -> route.degraded()
                                    ? Flux.error(new PeakDegradeException())
                                    : doChat(route, auth.tenantId(), tenantUuid, plan,
                                            sessionId, message, estimated, acc, startMs)));
        });
    }

    private Flux<String> doChat(ModelRoute route, String tenantId, UUID tenantUuid, Plan plan,
                                String sessionId, String message, long estimated,
                                StringBuilder acc, long startMs) {
        // 按路由结论现取现建客户端：defaultOptions 只收 Builder（基线 §33 javap 实证，传成品编译不过）
        ChatClient client = chatClientBuilder.clone()
                .defaultOptions(OpenAiChatOptions.builder().model(route.model()))
                .build();
        return client.prompt()
                .system(prompts.effective(tenantId))       // 06 篇步骤 3：system 行接 Prompt 灰度指针
                .user(message)
                .advisors(a -> a.param(ChatMemory.CONVERSATION_ID,
                        tenantId + ":" + sessionId))       // 02/03 篇：租户前缀键隔离
                .stream()
                .content()
                .doOnSubscribe(s -> sli.recordStreamStarted())   // 本步新增：流启动即计数
                .doOnNext(token -> {                             // 本步新增：首帧记 TTFT（acc 还空 = 第一个字）
                    if (acc.isEmpty()) {
                        sli.recordTtft(System.currentTimeMillis() - startMs);
                    }
                })
                .doOnNext(acc::append)
                .doFinally(signal -> {
                    // 全信号（完成/取消/错误）：归因（口①）→ 回账 → 落流水（口②）→ 发布观测——同点、同一对数字
                    long output = estimateTokens(acc.toString());
                    attribution.record(tenantId, plan.name(), route, estimated, output);
                    quotaGuard.complete(tenantUuid, sessionId, estimated, output);
                    // 计量事实落 append-only 流水；断连按已有拼接计量（complete=false 标记丢失）
                    usageLedger.append(tenantId, sessionId, route.model(),
                            estimated, output, signal == SignalType.ON_COMPLETE);
                    releaseMonitor.record(tenantId, signal == SignalType.ON_COMPLETE,
                            estimated + output);                 // 06 篇步骤 4：发布观测上报（门禁数据源）
                    // 本步新增：SLI 收尾——按 §2.1 记账矩阵，与上面各口同点
                    if (signal == SignalType.ON_COMPLETE) {
                        sli.recordSuccess();
                    } else {
                        sli.recordStreamBroken();
                        if (signal == SignalType.ON_ERROR) {
                            sli.recordFailure();
                        }
                    }
                });
    }

    private long estimateTokens(String text) {
        // 粗估：约 3 字符/token（中文 1 字≈1 token、英文 4 字符≈1 token 的折中）；生产态从 usage 元数据取真值
        return text.length() / 3 + 1;
    }
}
```

**✅ 立即验证**（注册 + 登录 + 一轮对话 + 三类指标逐一读数；沿用 05 篇的账号）：

```bash
TOKEN=$(curl -s -X POST http://localhost:8081/demo07/auth/login -H "Content-Type: application/json" \
  -d '{"email":"a@acme.io","password":"s3cret-Pass"}' | sed 's/.*"token":"\([^"]*\)".*/\1/')

curl -s -N -X POST http://localhost:8081/demo07/chat -H "Authorization: Bearer $TOKEN" \
  -H "Content-Type: application/json" -d '{"sessionId":"slo1","message":"用一句话介绍你自己"}' > /dev/null

curl -s "http://localhost:8081/actuator/metrics/sli.availability"
# 预期输出（success 采到 1 次；ttft/stream 同法）：
# {"name":"sli.availability","description":null,"baseUnit":null,"measurements":[{"statistic":"COUNT","value":1.0}],"availableTags":[{"tag":"outcome","values":["success"]}]}

curl -s "http://localhost:8081/actuator/metrics/sli.ttft" | grep -o '"statistic":"COUNT","value":[0-9.]*'
# 预期输出："statistic":"COUNT","value":1.0（TTFT 有了采样；TOTAL_TIME/MAX 随实际首字延迟）

curl -s "http://localhost:8081/actuator/metrics/sli.stream?tag=phase:broken"
# 预期输出：measurements 里 value 为 0.0（这轮流自然完成，没有中断）
```

#### 失败排查

`sli.availability` 404 → SliMeter 没被扫到（启动类在 `demo.demo07` 包根？）；对话后仍 0 → `doFinally` 的 SLI 收尾块漏抄（回查「本步新增」三处）。

---

### 步骤 2：活跃连接 Gauge——容量第一维的指标出口

**为什么**（三问）：①这是什么？——`SseConnectionGauge`：当前**未收尾**的 SSE 流数量，Micrometer Gauge（Gauge 与 counter 的本质区别：counter 只增，Gauge 反映**瞬时值**——连接断了会回落）。②为什么此刻需要？——SSE 平台的容量第一维是**并发连接数**（§5 三维模型）：它不是 CPU/RPS 能反映的——连接常驻内存与文件描述符，CPU 可能很闲而连接即将耗尽。没有这个 Gauge，扩容（§8 HPA）与容量水位都是盲飞。③为什么这么写？——**inc/dec 必须同点对称**：inc 挂 `doOnSubscribe`（订阅建立 = 连接建立），dec 挂 `doFinally`（完成/取消/错误全信号唯一收尾点）——不对称就是连接泄漏，而这个 Gauge 正是泄漏的探测出口（流结束后读数不回落 = 泄漏）。AtomicInteger + Gauge.builder 的注册方式是 Micrometer 观测可变值的标准形态（lambda 取值，非快照拷贝）。

`demo/demo07/slo/service/SseConnectionGauge.java`（新文件）：

```java
package demo.demo07.slo.service;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;

import org.springframework.stereotype.Component;

import java.util.concurrent.atomic.AtomicInteger;

/** SSE 活跃连接 Gauge：容量第一维（连接数）的瞬时值出口；§8 HPA 以它为扩缩信号。 */
@Component
public class SseConnectionGauge {

    private final AtomicInteger active = new AtomicInteger();

    public SseConnectionGauge(MeterRegistry registry) {
        Gauge.builder("sse.connections.active", active, AtomicInteger::get)
                .description("当前活跃 SSE 流数量")
                .register(registry);
    }

    /** 流订阅建立：连接 +1（ChatService 的 doOnSubscribe 调用）。 */
    public void inc() {
        active.incrementAndGet();
    }

    /** 流收尾（完成/取消/错误全信号）：连接 -1（ChatService 的 doFinally 调用）。 */
    public void dec() {
        active.decrementAndGet();
    }
}
```

在 `demo/demo07/chat/service/ChatService.java` **整类替换为**（本步新增：`SseConnectionGauge` 注入与连接计数两行；其余与步骤 1 一致）：

```java
package demo.demo07.chat.service;

import demo.demo07.billing.service.UsageLedger;
import demo.demo07.gray.service.PromptTemplateRegistry;
import demo.demo07.gray.service.ReleaseMonitor;
import demo.demo07.gray.service.TenantCanary;
import demo.demo07.identity.Plan;
import demo.demo07.quota.service.QuotaGuard;
import demo.demo07.routing.ModelRoute;
import demo.demo07.routing.ModelPreferenceStore;
import demo.demo07.routing.PeakDegradeException;
import demo.demo07.routing.TenantModelRouter;
import demo.demo07.routing.UsageAttributionMeter;
import demo.demo07.slo.service.SliMeter;
import demo.demo07.slo.service.SseConnectionGauge;
import demo.demo07.tenant.AuthContext;
import demo.demo07.tenant.AuthContextFilter;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.stereotype.Service;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.SignalType;

import java.util.UUID;

/** 对话业务：配额闸门 → 路由 → 按池选模型 → 归因/回账/落流水/发布观测/SLI 收尾。 */
@Service
public class ChatService {

    private final ChatClient.Builder chatClientBuilder;
    private final QuotaGuard quotaGuard;
    private final TenantModelRouter router;
    private final ModelPreferenceStore preferences;
    private final UsageAttributionMeter attribution;
    private final UsageLedger usageLedger;
    private final PromptTemplateRegistry prompts;
    private final TenantCanary canary;
    private final ReleaseMonitor releaseMonitor;
    private final SliMeter sli;
    private final SseConnectionGauge connections;

    public ChatService(ChatClient.Builder chatClientBuilder, QuotaGuard quotaGuard,
                       TenantModelRouter router, ModelPreferenceStore preferences,
                       UsageAttributionMeter attribution, UsageLedger usageLedger,
                       PromptTemplateRegistry prompts, TenantCanary canary,
                       ReleaseMonitor releaseMonitor, SliMeter sli,
                       SseConnectionGauge connections) {
        this.chatClientBuilder = chatClientBuilder;
        this.quotaGuard = quotaGuard;
        this.router = router;
        this.preferences = preferences;
        this.attribution = attribution;
        this.usageLedger = usageLedger;
        this.prompts = prompts;
        this.canary = canary;
        this.releaseMonitor = releaseMonitor;
        this.sli = sli;
        this.connections = connections;
    }

    public Flux<String> chat(String sessionId, String message) {
        return Flux.deferContextual(ctx -> {
            long startMs = System.currentTimeMillis();
            AuthContext auth = ctx.get(AuthContextFilter.AUTH_CONTEXT_KEY);
            // 闸门与路由消费 Plan 枚举、配额账本键是 UUID（03 篇）；AuthContext 里两者均为 String（01 篇）——入口一次转换
            Plan plan = Plan.valueOf(auth.plan());
            UUID tenantUuid = UUID.fromString(auth.tenantId());
            long estimated = estimateTokens(message);
            StringBuilder acc = new StringBuilder();
            return Mono.fromSupplier(() -> quotaGuard.authorize(
                            tenantUuid, plan, sessionId, estimated))
                    .flatMapMany(receipt -> router.resolve(
                                    plan, auth.tenantId(),        // 06 篇步骤 6：三参——灰度覆盖按租户批次生效
                                    preferences.preferenceOf(auth.tenantId()))
                            .flatMapMany(route -> route.degraded()
                                    ? Flux.error(new PeakDegradeException())
                                    : doChat(route, auth.tenantId(), tenantUuid, plan,
                                            sessionId, message, estimated, acc, startMs)));
        });
    }

    private Flux<String> doChat(ModelRoute route, String tenantId, UUID tenantUuid, Plan plan,
                                String sessionId, String message, long estimated,
                                StringBuilder acc, long startMs) {
        // 按路由结论现取现建客户端：defaultOptions 只收 Builder（基线 §33 javap 实证，传成品编译不过）
        ChatClient client = chatClientBuilder.clone()
                .defaultOptions(OpenAiChatOptions.builder().model(route.model()))
                .build();
        return client.prompt()
                .system(prompts.effective(tenantId))       // 06 篇步骤 3：system 行接 Prompt 灰度指针
                .user(message)
                .advisors(a -> a.param(ChatMemory.CONVERSATION_ID,
                        tenantId + ":" + sessionId))       // 02/03 篇：租户前缀键隔离
                .stream()
                .content()
                .doOnSubscribe(s -> {                      // 本步新增：连接 +1（与 doFinally 的 -1 同点对称）
                    connections.inc();
                    sli.recordStreamStarted();
                })
                .doOnNext(token -> {                       // 首帧记 TTFT（acc 还空 = 第一个字）
                    if (acc.isEmpty()) {
                        sli.recordTtft(System.currentTimeMillis() - startMs);
                    }
                })
                .doOnNext(acc::append)
                .doFinally(signal -> {
                    connections.dec();                     // 本步新增：连接 -1（全信号出口，防泄漏）
                    // 全信号（完成/取消/错误）：归因（口①）→ 回账 → 落流水（口②）→ 发布观测——同点、同一对数字
                    long output = estimateTokens(acc.toString());
                    attribution.record(tenantId, plan.name(), route, estimated, output);
                    quotaGuard.complete(tenantUuid, sessionId, estimated, output);
                    // 计量事实落 append-only 流水；断连按已有拼接计量（complete=false 标记丢失）
                    usageLedger.append(tenantId, sessionId, route.model(),
                            estimated, output, signal == SignalType.ON_COMPLETE);
                    releaseMonitor.record(tenantId, signal == SignalType.ON_COMPLETE,
                            estimated + output);           // 06 篇步骤 4：发布观测上报（门禁数据源）
                    // SLI 收尾——按 §2.1 记账矩阵，与上面各口同点
                    if (signal == SignalType.ON_COMPLETE) {
                        sli.recordSuccess();
                    } else {
                        sli.recordStreamBroken();
                        if (signal == SignalType.ON_ERROR) {
                            sli.recordFailure();
                        }
                    }
                });
    }

    private long estimateTokens(String text) {
        // 粗估：约 3 字符/token（中文 1 字≈1 token、英文 4 字符≈1 token 的折中）；生产态从 usage 元数据取真值
        return text.length() / 3 + 1;
    }
}
```

**✅ 立即验证**（连接数是瞬时值：流进行中读到 1、流结束后回落 0——两个时刻各读一次）：

```bash
TOKEN=$(curl -s -X POST http://localhost:8081/demo07/auth/login -H "Content-Type: application/json" \
  -d '{"email":"a@acme.io","password":"s3cret-Pass"}' | sed 's/.*"token":"\([^"]*\)".*/\1/')

# 后台发起长对话（长消息拉长流，留给下一步读数的时间窗）
(curl -s -N -X POST http://localhost:8081/demo07/chat -H "Authorization: Bearer $TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"sessionId":"g1","message":"写一篇 300 字的短文介绍秋天的湖面"}' > /dev/null &)

sleep 3
curl -s "http://localhost:8081/actuator/metrics/sse.connections.active"
# 预期输出（流进行中）：
# {"name":"sse.connections.active","description":"当前活跃 SSE 流数量","baseUnit":null,"measurements":[{"statistic":"VALUE","value":1.0}],"availableTags":[]}

sleep 15
curl -s "http://localhost:8081/actuator/metrics/sse.connections.active" | grep -o '"value":[0-9.]*'
# 预期输出："value":0.0（流已收尾，dec 全信号释放——不回落 = 连接泄漏，本 Gauge 就是它的探测出口）
```

#### 失败排查

流进行中仍 0 → `doOnSubscribe` 的 inc 漏抄；流结束后不回落 → `doFinally` 首行 dec 漏抄（这就是生产事故里的连接泄漏形态，趁学习态养成"inc/dec 同点对称"的肌肉记忆）。

---

### 步骤 3：错误预算——燃烧率双窗口评估器 + 分钟调度

**为什么**（三问）：①这是什么？——两个类各管一段：`BudgetWindow` 是**纯数据结构**（累计读数的快照队列 + 双窗口差分，零业务判定）；`ErrorBudgetService` 是**业务决策**（拿窗口燃烧率对照判冻线，翻转 frozen 开关）。②为什么此刻需要？——有了步骤 1 的 SLI 计数，"稳定性有没有达标"还差一层换算：counter 是**只增的累计值**，而燃烧率问的是"**最近 1h/6h** 烧得多快"——差分窗口就是把累计值变成窗口值的桥。③为什么这么写？——三个细节：**窗口 = 快照差分**（counter 不可减，Micrometer 的标准约束；每分钟采一份 `(时刻, 累计总数, 累计失败)` 快照，窗口用量 = 两份快照的差）；**判冻线 14.4/6.0 是 Google SRE 多窗口告警的标准值**（1h 烧 2% 月预算 / 6h 烧 5%，双窗口同时看：单看 1h 会被瞬时抖动打爆，单看 6h 对快速故障太迟钝）；**数据结构与决策分层**（BudgetWindow 不懂"冻结"，ErrorBudgetService 不懂"队列"——改判冻阈值只动一处，测窗口算法不碰业务开关）。

`demo/demo07/slo/service/BudgetWindow.java`（新文件）：

```java
package demo.demo07.slo.service;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;

/**
 * 燃烧率窗口：SliMeter 累计读数的快照队列 + 窗口差分（纯数据结构，不含业务判定）。
 * counter 只增不清——窗口用量 = 两份快照差分；过期快照（>7h）出队省内存。
 */
class BudgetWindow {

    /** 一份累计读数快照（时刻 + 可用性总请求数 + 失败数，均为进程启动以来的累计值）。 */
    record Snapshot(Instant at, long total, long failures) {}

    private static final Duration RETAIN = Duration.ofHours(7);   // 6h 窗口 + 1h 余量

    private final Deque<Snapshot> snapshots = new ArrayDeque<>();

    /** 采样一份当前累计读数（入队尾），顺带清理过期快照。 */
    synchronized void sample(long total, long failures) {
        snapshots.addLast(new Snapshot(Instant.now(), total, failures));
        Instant staleLine = Instant.now().minus(RETAIN);
        while (!snapshots.isEmpty() && snapshots.peekFirst().at().isBefore(staleLine)) {
            snapshots.removeFirst();
        }
    }

    /** 燃烧率 = 窗口错误率 ÷ 预算错误率；基点 = 窗口边界前最后一份快照（窗口不满退化为最早一份）。 */
    synchronized double burnRateOf(Duration length, double budgetRate) {
        Snapshot now = snapshots.peekLast();
        if (now == null) {
            return 0.0;
        }
        Instant cutoff = Instant.now().minus(length);
        Snapshot base = snapshots.peekFirst();
        for (Snapshot s : snapshots) {
            if (!s.at().isAfter(cutoff)) {
                base = s;
            } else {
                break;
            }
        }
        long dTotal = now.total() - base.total();
        long dFail = now.failures() - base.failures();
        return dTotal <= 0 ? 0.0 : (dFail / (double) dTotal) / budgetRate;
    }
}
```

`demo/demo07/slo/service/ErrorBudgetService.java`（新文件）：

```java
package demo.demo07.slo.service;

import org.springframework.stereotype.Service;

import java.time.Duration;

/**
 * 错误预算：月度 SLA 99.9% → 预算错误率 0.1%；燃烧率 = 窗口错误率 ÷ 预算错误率。
 * 双窗口判冻（Google SRE 多窗口口径）：1h 窗口 > 14.4（2% 月预算）或 6h 窗口 > 6.0（5% 月预算）→ 冻结。
 */
@Service
public class ErrorBudgetService {

    static final double BUDGET_RATE = 0.001;    // 1 - 99.9%，≈ 43.2 分钟/月
    static final double BURN_ALERT_1H = 14.4;
    static final double BURN_ALERT_6H = 6.0;

    private final SliMeter sli;
    private final BudgetWindow window = new BudgetWindow();
    private volatile boolean frozen = false;
    private volatile double burn1h = 0.0;
    private volatile double burn6h = 0.0;

    public ErrorBudgetService(SliMeter sli) {
        this.sli = sli;
    }

    /** 采样当前累计读数并重评双窗口（调度每分钟一跑；步骤 4 的演练端点即时触发）。 */
    public synchronized void evaluate() {
        window.sample((long) sli.availabilityTotal(), (long) sli.availabilityFailures());
        burn1h = window.burnRateOf(Duration.ofHours(1), BUDGET_RATE);
        burn6h = window.burnRateOf(Duration.ofHours(6), BUDGET_RATE);
        frozen = burn1h > BURN_ALERT_1H || burn6h > BURN_ALERT_6H;
    }

    public boolean isFrozen() {
        return frozen;
    }

    public double burn1h() {
        return burn1h;
    }

    public double burn6h() {
        return burn6h;
    }
}
```

`demo/demo07/slo/service/SliMeter.java` **类末尾（`recordStreamBroken` 方法之后）整段追加**（错误预算的差分数据源——两个累计读数；本步即被 `ErrorBudgetService.evaluate` 消费）：

```java
    /** 可用性累计读数：总请求数（success + failure，进程启动以来）——窗口差分的数据源。 */
    public double availabilityTotal() {
        return success.count() + failure.count();
    }

    /** 可用性累计读数：失败数。 */
    public double availabilityFailures() {
        return failure.count();
    }
```

`demo/demo07/slo/service/ErrorBudgetScheduler.java`（新文件；`@Scheduled` 跑在 Spring 自己的调度线程池——**不占 Netty EventLoop**，与 WebFlux 铁律不冲突）：

```java
package demo.demo07.slo.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** 错误预算评估调度：每分钟采样重评一次；结构化日志行 = 本能力的 grep 验证出口。 */
@Component
@EnableScheduling
public class ErrorBudgetScheduler {

    private static final Logger log = LoggerFactory.getLogger(ErrorBudgetScheduler.class);

    private final ErrorBudgetService budget;

    public ErrorBudgetScheduler(ErrorBudgetService budget) {
        this.budget = budget;
    }

    @Scheduled(fixedDelay = 60_000)
    public void run() {
        budget.evaluate();
        log.info("slo.budget.evaluated burn1h={} burn6h={} frozen={}",
                String.format("%.1f", budget.burn1h()),
                String.format("%.1f", budget.burn6h()), budget.isFrozen());
    }
}
```

**✅ 立即验证**（调度是后台能力，验证走 grep 日志出口 + 重启后等两轮）：重启应用（新类生效），等约 2 分钟后：

```bash
grep "slo.budget.evaluated" logs/application.log | tail -2
# 预期输出（每分钟一行；燃烧率 0 = 窗口内无失败，frozen=false）：
# ... INFO ... slo.budget.evaluated burn1h=0.0 burn6h=0.0 frozen=false
# ... INFO ... slo.budget.evaluated burn1h=0.0 burn6h=0.0 frozen=false
```

#### 失败排查

日志无行 → `@EnableScheduling` 漏标（调度根本没启动）；日志文件路径不同 → 用应用控制台直接看，或 `grep -r "slo.budget" /path/to/logs/`。

---

### 步骤 4：SLO 出口端点——预算视图 / 演练注入 / 复位

**为什么**（三问）：①这是什么？——`SloController` 三个端点：`GET /demo07/slo/budget`（冻结状态 + 双窗口燃烧率的**接口可观察出口**）、`POST /demo07/slo/budget/drill`（故障注入演练）、`POST /demo07/slo/budget/reset`(演练复位)。②为什么此刻需要？——步骤 3 的评估每 60s 才跑一轮、窗口要 1h/6h 才自然填满，**没法演示"烧穿→冻结→恢复"的完整闭环**；drill 在两份快照之间注入一个"错误率 1/3 的演练窗口"，让冻结联动秒级可见。③为什么这么写？——三个细节：**drill 先落基线快照再注入**（差分必须有基点：先 `evaluate()` 落注入前读数，再注入 `n` 次失败 + `2n` 次成功——真实窗口里失败总是混在成功里，错误率 1/3 远超判冻线，与真实故障形态同构）；**reset 清窗口不清 counter**（Micrometer counter 只增不清——但差分从新快照起算，燃烧率自然归零；这正是"指标是累计值、窗口是差分"的教学点）；**SLI 读数不在这里重复建设**（`/actuator/metrics` 已是 SLI 出口，controller 只补"预算决策"这个没有天然出口的能力）。

`demo/demo07/slo/service/ErrorBudgetService.java` **类末尾（`burn6h` 方法之后）整段追加**（演练入口；消费点 = 本步的 SloController）：

```java
    // ===== 步骤 4 追加：演练入口（冻结联动的验证手段；生产态由真实故障驱动，§8）=====

    /** 故障注入演练：先落基线快照，再注入 n 次失败 + 2n 次成功（错误率 1/3 的演练窗口）并重评。 */
    public synchronized void drill(int failures) {
        evaluate();
        for (int i = 0; i < failures; i++) {
            sli.recordFailure();
        }
        for (int i = 0; i < failures * 2; i++) {
            sli.recordSuccess();
        }
        evaluate();
    }

    /** 演练复位：清窗口差分基线——counter 只增不清，但下轮采样起差分归零，燃烧率回落、冻结解除。 */
    public synchronized void reset() {
        window.clear();
        evaluate();
    }
```

`demo/demo07/slo/service/BudgetWindow.java` **类末尾（`burnRateOf` 方法之后）整段追加**（被上面的 `reset` 消费）：

```java
    /** 演练复位：清空队列（下一次 sample 重新差分，燃烧率归零）。 */
    synchronized void clear() {
        snapshots.clear();
    }
```

`demo/demo07/slo/controller/SloController.java`（新文件，最薄壳：只做参数接收与转发）：

```java
package demo.demo07.slo.controller;

import demo.demo07.slo.service.ErrorBudgetService;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** SLO 域 HTTP 出口：预算视图 / 演练注入 / 复位（SLI 读数走 /actuator/metrics，不重复建设）。 */
@RestController
@RequestMapping("/demo07/slo")
public class SloController {

    private final ErrorBudgetService budget;

    public SloController(ErrorBudgetService budget) {
        this.budget = budget;
    }

    /** 错误预算视图：冻结状态 + 双窗口燃烧率 + 判冻线（发布纪律的接口可观察出口）。 */
    public record BudgetView(boolean frozen, double burn1h, double burn6h,
                             double alert1h, double alert6h) {}

    @GetMapping("/budget")
    public BudgetView budget() {
        return view();
    }

    /** 故障注入演练：注入 n 次失败 + 2n 次成功并即时重评（failures=0 即纯重评）。 */
    @PostMapping("/budget/drill")
    public BudgetView drill(@RequestParam(defaultValue = "3") int failures) {
        budget.drill(failures);
        return view();
    }

    /** 演练复位：清窗口基线，燃烧率回落、冻结解除（验证"预算恢复 → 解冻"半边）。 */
    @PostMapping("/budget/reset")
    public BudgetView reset() {
        budget.reset();
        return view();
    }

    private BudgetView view() {
        return new BudgetView(budget.isFrozen(), budget.burn1h(), budget.burn6h(),
                ErrorBudgetService.BURN_ALERT_1H, ErrorBudgetService.BURN_ALERT_6H);
    }
}
```

**✅ 立即验证**（烧穿 → 冻结 → 复位 → 解冻，四连 curl）：

```bash
curl -s http://localhost:8081/demo07/slo/budget
# 预期输出（初始：未冻结、燃烧率 0）：
# {"frozen":false,"burn1h":0.0,"burn6h":0.0,"alert1h":14.4,"alert6h":6.0}

curl -s -X POST "http://localhost:8081/demo07/slo/budget/drill?failures=3"
# 预期输出（演练窗口错误率 1/3 → 燃烧率 ≈333，远超判冻线 14.4 → 冻结；数字随历史读数微偏）：
# {"frozen":true,"burn1h":333.3,"burn6h":333.3,"alert1h":14.4,"alert6h":6.0}

curl -s -X POST http://localhost:8081/demo07/slo/budget/reset
# 预期输出（窗口清零 → 差分归零 → 解冻）：
# {"frozen":false,"burn1h":0.0,"burn6h":0.0,"alert1h":14.4,"alert6h":6.0}

curl -s "http://localhost:8081/actuator/metrics/sli.availability?tag=outcome:failure" | grep -o '"value":[0-9.]*'
# 预期输出："value":3.0（演练注入的失败在 counter 里留痕——只增不清，这是演练读数混入真实读数的提醒）
```

#### 失败排查

drill 后 `frozen` 仍 false → drill 里首个基线 `evaluate()` 漏抄（差分无基点，燃烧率恒 0）；`burn1h` 巨大但 `frozen` false → 判冻行漏抄（回查 `evaluate` 的 `frozen = ...`）。

---

### 步骤 5：预算 = 发布许可证——BudgetGate 织入灰度推进

**为什么**（三问）：①这是什么？——`BudgetGate`（冻结则抛异常的门禁）+ `SloExceptionHandler`（异常 → 409 的全局映射），以及 06 篇灰度推进方法首行的一行织入。②为什么此刻需要？——步骤 3/4 造出了"frozen 开关"，但**没有消费方的开关只是状态**：冻结的真实约束力来自发布链路——06 篇的灰度推进（指针推向下一批租户）必须先过这道门，"错误预算 = 发布许可证"才从口号变成机制（ADR-238）。③为什么这么写？——三个细节：**门禁在 service 首行而非 controller**（任何调用路径都绕不过——controller 只有一个入口，service 是唯一业务收口，同 05 篇 `InvoiceService.generate` 首行 `assertClean` 的先例）；**409 而非 403**（语义是"当前状态冲突——预算烧穿了，等恢复再试"，不是"你没权限"；响应体带 `releaseId` 与双窗口燃烧率读数——被拒请求对照判冻线自证"为什么被冻"）；**异常类型静态嵌套在 BudgetGate 内**（它是门禁语义的一部分，跟随门禁类走，同 03 篇闸门异常的归属习惯）。

`demo/demo07/slo/service/BudgetGate.java`（新文件）：

```java
package demo.demo07.slo.service;

import org.springframework.stereotype.Component;

/** 预算冻结门禁：冻结期间一切非紧急发布（含灰度推进）被拒——错误预算 = 发布许可证（ADR-238）。 */
@Component
public class BudgetGate {

    private final ErrorBudgetService budget;

    public BudgetGate(ErrorBudgetService budget) {
        this.budget = budget;
    }

    /** 冻结则抛 BudgetFrozenException（由 SloExceptionHandler 映射 409 RELEASE_FROZEN）。 */
    public void assertNotFrozen(String releaseId) {
        if (budget.isFrozen()) {
            throw new BudgetFrozenException(releaseId);
        }
    }

    /** 冻结拒绝异常：携带被拦的 releaseId，供 409 响应回显定位。 */
    public static class BudgetFrozenException extends RuntimeException {

        private final String releaseId;

        public BudgetFrozenException(String releaseId) {
            super("error budget exhausted, release frozen: " + releaseId);
            this.releaseId = releaseId;
        }

        public String releaseId() {
            return releaseId;
        }
    }
}
```

`demo/demo07/slo/controller/SloExceptionHandler.java`（新文件，409 全局映射；`@Order(-1)` 先于 Spring 默认错误处理，03/05 篇同款纪律。**409（状态冲突——等预算恢复再试）而非 403（无权限）**；响应体带 releaseId 与双窗口燃烧率读数——被拒的请求能自证"为什么被冻"）：

```java
package demo.demo07.slo.controller;

import demo.demo07.slo.service.BudgetGate;
import demo.demo07.slo.service.ErrorBudgetService;

import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** 预算冻结 409 映射：携带双窗口燃烧率——被拒请求可对照判冻线（alert1h/alert6h，见 GET /budget）自证原因。 */
@RestControllerAdvice
@Order(-1)
public class SloExceptionHandler {

    private final ErrorBudgetService budget;

    public SloExceptionHandler(ErrorBudgetService budget) {
        this.budget = budget;
    }

    public record FrozenRejection(String code, String releaseId,
                                  double burn1h, double burn6h, String message) {}

    @ExceptionHandler(BudgetGate.BudgetFrozenException.class)
    public ResponseEntity<FrozenRejection> handleFrozen(BudgetGate.BudgetFrozenException ex) {
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(new FrozenRejection("RELEASE_FROZEN", ex.releaseId(),
                        budget.burn1h(), budget.burn6h(), ex.getMessage()));
    }
}
```

在 `demo/demo07/gray/service/ReleaseService.java` **织入**（06 篇终态为宿主。**基线声明**：以下两块以 06 篇终态的 `ReleaseService` 为准——若你手上的 06 篇在后续步骤演化过该类，织入规则不变：`BudgetGate` 注入 + `advance` 方法**首行**一行门禁，其余代码保持 06 篇原样）：

**① 类头部**（新增字段 + 显式构造器；原类无显式构造器，组件扫描改走它注入门禁；import 补 `demo.demo07.slo.service.BudgetGate`）：

```java
    private final BudgetGate budgetGate;

    public ReleaseService(BudgetGate budgetGate) {
        this.budgetGate = budgetGate;
    }
```

**② `advance` 方法整方法替换为**（本步新增：首行门禁——烧穿即拒；其余与 06 篇终态一致）：

```java
    /** 推进：把新版本对某批次生效（灰度放大 = 批次集合扩大；compute 原子合并，并发推进不丢批次）。 */
    public void advance(String releaseId, String version, CanaryBatch batch) {
        budgetGate.assertNotFrozen(releaseId);   // 本步新增：预算冻结门禁——错误预算 = 发布许可证（ADR-238）
        if (BASELINE.equals(version)) {
            throw new IllegalArgumentException("advance 的目标版本不能是 baseline（回滚请用 rollback）");
        }
        releases.compute(releaseId, (k, current) -> {
            Set<CanaryBatch> batches = current == null
                    ? ConcurrentHashMap.newKeySet()
                    : new HashSet<>(current.enabledBatches());
            batches.add(batch);
            return new ReleaseState(version, Set.copyOf(batches));
        });
        log.info("gray.release.advance release={} version={} batch={}", releaseId, version, batch);
    }
```

> **为什么门禁织在 service 首行而不是 ReleaseController**：controller 只有一个 HTTP 入口，但 service 是业务唯一收口——未来任何新调用路径（管理批处理、自动推进器）都绕不过首行门禁。同 05 篇 `InvoiceService.generate` 首行 `assertClean` 的先例。回滚（`rollback`）**不设门禁**：回滚是恢复动作，预算烧穿时恰恰更需要它。

**✅ 立即验证**（端到端闭环：烧穿 → 灰度推进被 409 → 复位 → 推进放行；`prompt`/`v2`/`PILOT` 沿用 06 篇验证口径）：

```bash
TOKEN=$(curl -s -X POST http://localhost:8081/demo07/auth/login -H "Content-Type: application/json" \
  -d '{"email":"a@acme.io","password":"s3cret-Pass"}' | sed 's/.*"token":"\([^"]*\)".*/\1/')

curl -s -X POST "http://localhost:8081/demo07/slo/budget/drill?failures=3" | grep -o '"frozen":[a-z]*'
# 预期输出："frozen":true

curl -s -o /dev/null -w "advance=%{http_code}\n" -X POST "http://localhost:8081/demo07/gray/releases/advance" \
  -H "Authorization: Bearer $TOKEN" -H "Content-Type: application/json" \
  -d '{"releaseId":"prompt","version":"v2","batch":"PILOT"}'
# 预期输出：advance=409（预算烧穿，非紧急发布被冻结）

curl -s -X POST "http://localhost:8081/demo07/gray/releases/advance" \
  -H "Authorization: Bearer $TOKEN" -H "Content-Type: application/json" \
  -d '{"releaseId":"prompt","version":"v2","batch":"PILOT"}'
# 预期输出（409 响应体：错误码 + 被拦的 releaseId + 双窗口燃烧率——对照 alert1h=14.4 自证"为什么被冻"）：
# {"code":"RELEASE_FROZEN","releaseId":"prompt","burn1h":333.3,"burn6h":333.3,"message":"error budget exhausted, release frozen: prompt"}

curl -s -X POST http://localhost:8081/demo07/slo/budget/reset | grep -o '"frozen":[a-z]*'
# 预期输出："frozen":false

curl -s -o /dev/null -w "advance=%{http_code}\n" -X POST "http://localhost:8081/demo07/gray/releases/advance" \
  -H "Authorization: Bearer $TOKEN" -H "Content-Type: application/json" \
  -d '{"releaseId":"prompt","version":"v2","batch":"PILOT"}'
# 预期输出：advance=200（预算恢复，发布许可证重新生效；响应体为推进后的指针状态）
```

#### 失败排查

drill 后 advance 仍 200 → 织入行漏抄（回查 `advance` 首行）；409 但响应体非 RELEASE_FROZEN → 命中了别的 409（对账冻结 05 篇 `BILLING_FROZEN` 也走 409——看 code 字段区分）。

---

### 步骤 6：验收收口（冒烟 + 人工核对清单）

**为什么**：本篇的 SLO 语义（埋点 → 窗口 → 冻结 → 门禁 → 恢复）是一条链，任何一环断裂都该在重启后的冒烟里暴露。学习态不引入 JUnit/mvn test（验证只走接口三出口），形态 = 一组可重复执行的 curl 冒烟 + 一份人工核对清单。

```bash
# ===== SLO 冒烟矩阵（重启应用后，内存清空，从头执行）=====
TOKEN=$(curl -s -X POST http://localhost:8081/demo07/auth/login -H "Content-Type: application/json" \
  -d '{"email":"a@acme.io","password":"s3cret-Pass"}' | sed 's/.*"token":"\([^"]*\)".*/\1/')

# 1. 一轮对话 → SLI 三出口有数
curl -s -N -X POST http://localhost:8081/demo07/chat -H "Authorization: Bearer $TOKEN" \
  -H "Content-Type: application/json" -d '{"sessionId":"sm-slo","message":"hi"}' > /dev/null
curl -s "http://localhost:8081/actuator/metrics/sli.availability" | grep -o '"value":[0-9.]*' | head -1
# 预期输出："value":1.0
curl -s "http://localhost:8081/actuator/metrics/sli.ttft" | grep -o '"statistic":"COUNT","value":[0-9.]*'
# 预期输出："statistic":"COUNT","value":1.0

# 2. 断流（2 秒后强制断开）→ broken +1
curl -s -N --max-time 2 -X POST http://localhost:8081/demo07/chat -H "Authorization: Bearer $TOKEN" \
  -H "Content-Type: application/json" -d '{"sessionId":"sm-brk","message":"写一篇 300 字的短文"}' > /dev/null
curl -s "http://localhost:8081/actuator/metrics/sli.stream?tag=phase:broken" | grep -o '"value":[0-9.]*'
# 预期输出："value":1.0（CANCEL：broken 记账、可用性不记——§2.1 矩阵第二行）

# 3. 演练烧穿 → 灰度被拒 → 复位 → 放行
curl -s -X POST "http://localhost:8081/demo07/slo/budget/drill?failures=3" | grep -o '"frozen":[a-z]*'
curl -s -o /dev/null -w "advance=%{http_code}\n" -X POST "http://localhost:8081/demo07/gray/releases/advance" \
  -H "Authorization: Bearer $TOKEN" -H "Content-Type: application/json" \
  -d '{"releaseId":"prompt","version":"v2","batch":"PILOT"}'
curl -s -X POST http://localhost:8081/demo07/slo/budget/reset | grep -o '"frozen":[a-z]*'
curl -s -o /dev/null -w "advance=%{http_code}\n" -X POST "http://localhost:8081/demo07/gray/releases/advance" \
  -H "Authorization: Bearer $TOKEN" -H "Content-Type: application/json" \
  -d '{"releaseId":"prompt","version":"v2","batch":"PILOT"}'
# 预期输出四连："frozen":true → advance=409 → "frozen":false → advance=200
echo "预期：availability=1.0 / ttft COUNT=1.0 / broken=1.0 / frozen:true → 409 → false → 200"
```

**人工核对清单**（验收前过一遍，违反任意一条即回改）：

- [ ] SLI 埋点只在对话流 `doChat` 内（配额 429 / 高峰降级等业务拒绝不进 SLI，§2.1 口径）
- [ ] TTFT 记在首帧（`acc.isEmpty()` 分支）且起点是 `chat()` 入口——不是流结束的总时长
- [ ] `connections.inc()`（doOnSubscribe）与 `connections.dec()`（doFinally）同点对称
- [ ] `BudgetWindow` 纯差分零业务判定；判冻线只集中在 `ErrorBudgetService` 常量
- [ ] 灰度推进方法首行必过 `assertNotFrozen`（service 层收口，非 controller）
- [ ] 冻结响应 409 + `RELEASE_FROZEN`（非 403），响应体带双窗口燃烧率；`SloExceptionHandler` 带 `@Order(-1)`
- [ ] 全部端点带 `/demo07` 前缀；pom.xml 与 06 篇终态一致（零新依赖）；无 JUnit 测试目录与 `mvn test` 步骤

**✅ 立即验证**：上面的冒烟命令即本步验证（全绿 = 埋点、差分、冻结、门禁、恢复在运行期全部成立）。

#### 失败排查

`broken=0` → `--max-time` 太长流已自然完成（调到 1 秒重试）；`frozen:true` 但 `advance=200` → 门禁织入位置错了（是否织在了 controller 而漏了 service？回查步骤 5）。

---

## 5. 容量规划：SSE 长连接的三维模型

传统 Web 容量按 RPS 建模；SSE 平台的容量是**三维**的——三个维度吃的是不同资源、扩容响应也完全不同：

| 维度 | 资源瓶颈 | 建模口径 | 扩容手段 |
|------|---------|---------|---------|
| 并发连接数 | 文件描述符 / 每连接常驻内存 | 单实例 5k 连接（Netty + 4GB 堆经验值；压测定真值，§8） | HPA 横向扩实例（`sse.connections.active` 为信号，§8） |
| Token 吞吐 | LLM 供应商侧限速（RPM/TPM）+ 网关 CPU | 供应商 TPM 配额 × 安全系数 0.7 | **应用扩容无效**（ADR-222）——多 Key 池 / 多供应商分摊 |
| 工具并发 | 工具下游连接池 / 数据库 | 池大小 ÷ 平均工具并发占比 | 调池参数 / 工具服务独立扩容 |

```mermaid
flowchart TB
    LOAD["流量上升"] --> C1{"瓶颈在哪一维?"}
    C1 -->|"连接数逼近单实例设计线"| HPA["HPA 横向扩实例<br/>(应用层可解, §8)"]
    C1 -->|"Token 吞吐逼近供应商 TPM"| TPM["应用扩容无效<br/>429 照来——多 Key 池/多供应商分摊<br/>(ADR-222, 隐藏维度)"]
    C1 -->|"工具下游池打满"| POOL["调池参数 / 工具服务独立扩容"]
    HPA & TPM & POOL --> CAP["容量报告: 三维各记一个天花板数据点"]

    style TPM fill:#ffebee
```

**供应商 TPM 是水平扩不掉的天花板（ADR-222）**：应用层扩到 20 实例，供应商 TPM 满了照样 429——这是容量规划最容易漏的隐藏维度。压测时（§8）要刻意把 TPM 压到限流点，把"应用已扩容但仍 429"的数据点记进容量报告。供应商配额治理（多 Key 池、多供应商分摊）→ [教程 05-Observation可观测/11-深度整合：SpringAI2与Observation的完整结合面 §4 多供应商冗余 / §API Key 池]。

**学习态能做什么**：三维中的连接维度已经有实时出口（步骤 2 的 `sse.connections.active`）——本机开多个终端同时挂着对话流，读数随之上涨回落，这就是"连接是常驻资源"的体感实验；吞吐与工具两维需要压测工具与 K8s 环境，全量留 §8。

### 5.1 本节核对（容量三维）

- [ ] 三维各自的资源瓶颈与扩容手段能对号入座（连接→HPA、TPM→供应商治理、工具→池参数）
- [ ] "供应商 TPM 水平扩不掉"的机理能讲清（限速在供应商侧，与应用实例数无关）
- [ ] 步骤 2 的 Gauge 在三维模型中的位置（连接维度的瞬时值出口 + §8 HPA 的扩缩信号）

## 6. 验收标准（v7 收口）

| # | 验收项 | 标准 |
|---|--------|------|
| 1 | SLI 可观测 | `sli.availability` / `sli.ttft` / `sli.stream` / `sse.connections.active` 四个出口 `/actuator/metrics` 有数（步骤 1/2） |
| 2 | 预算评估自动化 | 调度每分钟产出 `slo.budget.evaluated` 日志行（步骤 3） |
| 3 | 冻结联动闭环 | drill 烧穿 → 灰度推进 409 → reset 解冻 → 推进 200（步骤 5/6 冒烟四连） |
| 4 | 容量基线（生产态） | 容量报告含三维天花板数据点：单实例连接上限 / 供应商 TPM / 工具池（§8 压测后补齐） |
| 5 | SLA 兑现 | 连续两个月 SLO 达成（内部试运行），具备签约底气（运营窗口） |

> 本表即全篇回归口径：§4 步骤 6 的冒烟通过后逐条对照本表复核（项 4 依赖 §8 生产态压测，项 5 需两个月试运行窗口）。

## 7. 本迭代的 ADR

| # | 决策 | 理由 |
|---|------|------|
| ADR-220 | TTFT 进 SLI | 对话场景的可用性含延迟维度，纯成功率 SLA 无意义（"200 但 8 秒才出首字"= 体验不可用） |
| ADR-221 | HPA 用连接数不用 CPU | SSE 常驻连接下 CPU 无法反映真实负载（连接逼近 fd 上限时 CPU 可能很闲） |
| ADR-222 | 供应商 TPM 列为一等容量约束 | 限速在供应商侧，应用扩容解决不了——多 Key 池/多供应商分摊才是解法 |
| ADR-238 | 错误预算 = 发布许可证 | 双窗口燃烧率判冻，把"稳定性 vs 迭代速度"的冲突变成数字决策 |

### 7.1 本节核对（ADR 与痛点衔接）

- [ ] ADR-220/221/222/238 分别对应步骤 1（TTFT 首帧埋点）、§5（连接维度建模）、§5（TPM 天花板）、步骤 5（门禁织入）
- [ ] 冻结判据（14.4/6.0）与 §2.1 双窗口表的"2% / 5% 月预算"换算一致
- [ ] §9 痛点（Enterprise 要数据驻留）与 v8 形成因果衔接（§9 为收束章，不另设验证）

## 8. 生产态升级：Prometheus 窗口查询 + k6 压测 + HPA（蓝图，学习态不执行）

学习态的三个"教学替身"在生产态各有真身——本节给出完整蓝图，**需时再引入**（依赖均标注，不实际修改 pom.xml）：

**① SLI 窗口查询：内存快照 → Prometheus**。`BudgetWindow` 的分钟级内存快照在生产态换为 Prometheus 窗口聚合查询（`sum(rate(sli_availability_total{outcome="failure"}[1h])) / sum(rate(sli_availability_total[1h]))` 形态的燃烧率表达式，1h/6h 双窗口），评估结果仍写回 `ErrorBudgetService` 的 frozen 开关——门禁与消费方零改动，只换数据源。需在 pom.xml 添加依赖：

```xml
<!-- Prometheus 指标暴露（/actuator/prometheus 抓取端点） -->
<dependency>
    <groupId>io.micrometer</groupId>
    <artifactId>micrometer-registry-prometheus</artifactId>
</dependency>
```

并在 `application-demo07.yaml` 的 `management.endpoints.web.exposure.include` 中追加 `prometheus`。演练端点（drill/reset）在生产态收敛进管理面或移除——冻结由真实故障驱动。

**② SSE 容量压测：k6 阶梯爬坡**（SSE 场景专用模型——连接保持 + TTFT 断言；k6 不原生支持流式分帧读取，TTFT 用响应计时近似，精确断首帧用自研流式压测器/oha）：

```javascript
// k6 SSE 压测：真实对话模式——建连 → 读流 → 断言 → 保持到 done
// SSE 两坑：客户端超时按"整个流时长"设（非单请求）；必须断言帧到达（否则挂在代理缓冲上压了个寂寞）
import http from 'k6/http';
import { check, sleep } from 'k6';
import { Trend } from 'k6/metrics';

const ttft = new Trend('sse_ttft', true);

export const options = {
  scenarios: {
    sustained_conversations: {
      executor: 'ramping-vus',
      startVUs: 100,
      stages: [
        { duration: '5m', target: 2000 },    // 阶梯爬升到目标并发
        { duration: '30m', target: 2000 },   // 持续段：观察连接稳定性与内存
        { duration: '2m', target: 0 },
      ],
      gracefulRampDown: '30s',
    },
  },
  thresholds: {
    'sse_ttft': ['p(95)<2500'],              // 与 SLO 直接挂钩（ADR-220）
    'http_req_failed': ['rate<0.001'],
  },
};

export default function () {
  const res = http.post('http://localhost:8081/demo07/chat',
    JSON.stringify({ sessionId: `load-${__VU}`, message: '写一篇 200 字的短文' }),
    {
      headers: {
        'Content-Type': 'application/json',
        'Authorization': `Bearer ${__ENV.TOKEN}`,
      },
      timeout: '120s',                        // 整个流时长（教程 01-WebFlux与响应式编程/00-WebFlux从零入门 §10.1）
    });
  ttft.add(res.timings.waiting);              // 近似 TTFT（等待首字节）
  check(res, {
    'status 200': (r) => r.status === 200,
    'has sse frame': (r) => r.body && r.body.includes('data:'),
  });
  sleep(1);
}
```

压测断言清单：① thresholds 全过（TTFT P95 < 2.5s 即 SLO 本身）；② 持续段无 OOM / fd 耗尽（单实例连接 ≤ 5k 设计线，`sse.connections.active` 读数即水位）；③ 刻意压到供应商 TPM 限流点，记录"应用已扩容但 429 出现"的数据点（ADR-222 的容量报告输入）；④ ramp-down 后 Gauge 回落、`sli.stream` broken 占比不异常升高（无 zombie 连接）。k6 安装与脚本运行见 [k6 官方文档](https://k6.io/docs/)；Google SRE 错误预算与多窗口告警见 [The SRE Book §Alerting on SLOs](https://sre.google/workbook/implementing-slos/)。

**③ 连接数驱动的 HPA**（基于 `sse.connections.active` 自定义指标——由 Prometheus Adapter 提供给 K8s；ADR-221：SSE 场景 CPU 低但连接高，CPU 信号失真）：

```yaml
apiVersion: autoscaling/v2
kind: HorizontalPodAutoscaler
metadata:
  name: saas-app-hpa
spec:
  scaleTargetRef:
    apiVersion: apps/v1
    kind: Deployment
    name: saas-app
  minReplicas: 3
  maxReplicas: 20
  metrics:
    - type: Pods
      pods:
        metric:
          name: sse_connections_active       # 来自 sse.connections.active（Prometheus Adapter 转换）
        target:
          type: AverageValue
          averageValue: "3000"               # 单实例 5k 上限留安全余量
```

K8s 自定义指标扩缩见 [Kubernetes 官方文档](https://kubernetes.io/docs/tasks/run-application/horizontal-pod-autoscale/)。压测爬升场景的验收口径：自动扩容后 TTFT P95 仍不超 SLO（验收表项 4）。

## 9. v7 的痛点

第一份 Enterprise 合同的法务批注回来："客户数据（含对话内容）不得离开欧盟。"当前平台是单区域部署——**数据驻留从"路线图项"变成"签约阻塞项"**。SLO 给了稳定性承诺，但驻留合规是另一类承诺：宁可慢，不可违。→ [08-全球数据驻留.md](08-全球数据驻留.md)
