# 成本治理与Token计量
> **定位**：讲透 Spring AI 2.0 的 Token 计量指标体系、按租户/用户/会话的成本归因方案、预算上限与硬闸/软闸边界、成本异常检测、模型路由降本，以及 Token 效率优化技巧。读完这篇，你能让 Agent 平台的成本变得可监控、可归因、可优化。
>
> **读者画像**：正在构建多租户或多用户的 Agent 系统，需要把 LLM 调用成本控制在可预测的范围内。
>
> **前置阅读**：[07-多租户隔离与资源治理](07-多租户隔离与资源治理.md)。


## 1. 为什么 Token 是 Agent 最需要治理的资源

LLM 的计费单位是 Token。与传统应用不同，Agent 的每次交互都直接产生成本——而且成本与对话质量、上下文长度、工具调用次数**高度相关**。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    subgraph 成本失控路径["Agent 成本失控的三条路径"]
        P1["对话轮数增长<br/>用户越多 → 调用越多"] --> COST["费用飙升"]
        P2["上下文膨胀<br/>历史越长 → 输入 Token 越多"] --> COST
        P3["模型滥用<br/>简单任务也用 GPT-4 级模型"] --> COST
    end

    COST --> R1["账单超预算"]
    COST --> R2["毛利被侵蚀"]
    COST --> R3["无法扩客"]

    style COST fill:#ffcdd2
    style R1 fill:#fff9c4
```

在 SaaS 产品中，LLM 成本通常占运营成本的 30%-60%。如果不做治理，这个比例会随用户增长而恶化——因为每个用户的每次对话都在花钱，而用户并不为此单独付费。

成本治理的核心目标是：**让每一分 Token 花费都可归因、可预测、可优化**。


## 2. Spring AI 2.0 的 Token 计量指标体系

> **与 13 夹的分工**：本篇用 **Advisor 载体**做按会话/租户的成本归因（§3 的 TokenMetering Advisor——业务维度归因的正本）；[教程 13-Observation可观测/07-指标治理：Token计量、SLO与基数熔断] 用 **ObservationHandler + MeterRegistry 载体**做指标治理与 SLO（平台维度治理的正本）。两边各管一个维度，互不展开对方载体。

### 2.1 gen_ai.client.token.usage 指标

Spring AI 2.0 遵循 OpenTelemetry GenAI 语义规范，自动暴露 `gen_ai.client.token.usage` 指标。该指标通过 Micrometer 集成，自动注入到 Actuator 的 `/actuator/metrics` 端点。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    subgraph 指标体系["gen_ai.client.token.usage 指标维度"]
        M["Meter: gen_ai.client.token.usage"]
        M --> T1["Tag: gen_ai.operation.name<br/>chat / stream"]
        M --> T2["Tag: gen_ai.system<br/>openai / anthropic / ollama"]
        M --> T3["Tag: gen_ai.request.model<br/>gpt-4o / deepseek-chat"]
        M --> T4["Tag: gen_ai.response.model<br/>实际返回的模型"]
        M --> T5["Tag: gen_ai.token.type<br/>input / output / total"]

        MEASURE["Measurement"]
        M --> MEASURE
        MEASURE --> V1["value: Token 数量"]
        MEASURE --> V2["statistic: SUM"]
    end

    style M fill:#e3f2fd
    style MEASURE fill:#c8e6c9
```

### 2.2 启用指标

```yaml
# application.yml
management:
  endpoints:
    web:
      exposure:
        include: health,info,metrics,prometheus
  metrics:
    distribution:
      percentiles-histogram:
        gen_ai.client.token.usage: true
    tags:
      application: my-agent-app

spring:
  ai:
    chat:
      observations:
        # 观测属性前缀 spring.ai.chat.observations（javap 实证 ChatObservationProperties）
        # 真实键为 log-prompt / log-completion / include-error-logging，无 include-prompt-content
        log-prompt: false       # 出于隐私，不记录 Prompt 内容
        log-completion: false   # 出于隐私，不记录补全内容
```

**配置键规格**（`ChatObservationProperties` 默认值经本地 sources 实证，前缀 `spring.ai.chat.observations`）——这张表回答"上面 yaml 里每个键是什么类型、不配会怎样"：

| 配置键 | 类型 | 默认值 | 作用 |
|--------|------|--------|------|
| `management.endpoints.web.exposure.include` | Set\<String\> | 仅 `health` | 暴露哪些 Actuator 端点——不配 `metrics,prometheus`，Token 指标就没有查询出口 |
| `management.metrics.distribution.percentiles-histogram.gen_ai.client.token.usage` | Boolean | `false` | 为 Token 指标开启百分位直方图；不开则只有总量，无法算 P95/P99 分位 |
| `management.metrics.tags.application` | String | 无 | 全局公共 tag；多应用共享一套 Prometheus 时用于区分数据来源 |
| `spring.ai.chat.observations.log-prompt` | Boolean | `false` | 把 Prompt 原文记入观测数据（隐私敏感，成本治理场景保持默认即可） |
| `spring.ai.chat.observations.log-completion` | Boolean | `false` | 把补全原文记入观测数据（同上） |
| `spring.ai.chat.observations.include-error-logging` | Boolean | `false` | 出错时在观测数据中附带错误日志（排障时临时打开） |

### 2.3 从 ChatResponse 中读取 Token 用量

除了 Micrometer 自动暴露的指标，每次 LLM 调用的 `ChatResponse` 也携带精确的 Token 用量：

```java
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.metadata.Usage;

public class TokenUsageExample {

    public void processResponse(ChatResponse response) {
        Usage usage = response.getMetadata().getUsage();

        long promptTokens = usage.getPromptTokens();      // 输入 Token
        long completionTokens = usage.getCompletionTokens(); // 输出 Token
        long totalTokens = usage.getTotalTokens();         // 总 Token

        System.out.printf("Input: %d, Output: %d, Total: %d%n",
                promptTokens, completionTokens, totalTokens);
    }
}
```

**`Usage` 接口规格**（javap 实证 spring-ai-model 2.0.0，`org.springframework.ai.chat.metadata.Usage`）——这张表回答"每个方法返回什么类型、什么情况下会拿到 null"：

| 方法 | 返回类型 | 语义 | 空值情况 |
|------|---------|------|---------|
| `getPromptTokens()` | `Integer` | 输入（Prompt）Token 数 | 供应商未返回时可能为 null——直接赋给 `long` 会拆箱 NPE，计费代码须判空 |
| `getCompletionTokens()` | `Integer` | 输出（补全）Token 数 | 同上 |
| `getTotalTokens()` | `Integer`（default 方法） | 默认实现 = prompt + completion（任一为 null 按 0 计，javap 字节码确认）；部分供应商实现会覆盖为服务端真实 total | — |
| `getNativeUsage()` | `Object` | 供应商原生用量对象（形态随供应商各异） | 可能返回 null，仅调试用，勿用于计费 |
| `getCacheReadInputTokens()` | `Long`（default 方法） | 命中 Prompt Cache 的输入 Token 数（如 Anthropic cache read）——§6.2 的缓存成本核算取这个值 | 不支持的供应商无数据（null） |
| `getCacheWriteInputTokens()` | `Long`（default 方法） | 写入 Prompt Cache 的输入 Token 数（如 Anthropic cache write） | 同上 |

注意返回类型是**包装类型**而不是 `long`：上面的示例代码能跑，是因为当前供应商总会填充数值；一旦换成不回传用量的供应商（或流式中间 chunk），`usage.getPromptTokens()` 返回 null，`long promptTokens = ...` 一行就会抛 NPE。生产计费路径一律先判空再拆箱。

### 2.4 流式响应的 Token 计量

流式响应的 Token 用量在最后一个 chunk 中返回。需要在流完成时聚合：

```java
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.memory.ChatMemory;
import reactor.core.publisher.Mono;

public class StreamingTokenMeter {

    private final ChatClient chatClient;

    public Mono<TokenUsageRecord> chatWithMetering(String userMessage,
                                                    String conversationId) {
        return chatClient.prompt()
                .user(userMessage)
                .advisors(a -> a.param(ChatMemory.CONVERSATION_ID, conversationId))
                .stream()
                .chatResponse()
                .reduce(new TokenUsageRecord(), (acc, response) -> {
                    // 聚合输出文本
                    var content = response.getResult().getOutput().getText();
                    if (content != null) {
                        acc.appendContent(content);
                    }
                    // 在最后一个 chunk 中获取 Token 用量
                    var usage = response.getMetadata().getUsage();
                    if (usage.getTotalTokens() > 0) {
                        acc.setUsage(usage);
                    }
                    return acc;
                });
    }
}
```


## 3. 按租户/用户/会话的成本归因

### 3.1 成本归因流程

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    subgraph 归因链["成本归因全链路"]
        R["LLM 请求<br/>tenantId/userId/conversationId"] --> A["TokenMeteringAdvisor<br/>拦截并记录"]
        A --> L["LLM 调用<br/>返回 Token 用量"]
        L --> M["成本计算<br/>Token × 单价"]
        M --> S1["写入 Redis<br/>实时配额扣减"]
        M --> S2["写入时序库<br/>成本报表"]
        M --> S3["发送告警<br/>阈值监控"]
    end

    style A fill:#e3f2fd
    style M fill:#c8e6c9
    style S1 fill:#fff9c4
```

### 3.2 TokenMetering Advisor

这是成本归因的核心组件——在每次 LLM 调用前后拦截，记录 Token 消耗并归因到正确的租户、用户和会话：

```java
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.*;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.support.UsageCalculator;   // ★ 本步新增：2.0.0 的官方 usage 累计工具（javap 实证）
import org.springframework.core.Ordered;
import reactor.core.publisher.Flux;

import java.util.concurrent.atomic.AtomicReference;       // ★ 本步新增：流式多帧累计的线程安全容器

/**
 * Token 计量 Advisor：记录每次 LLM 调用的 Token 消耗并归因到租户/用户/会话。
 */
public class TokenMeteringAdvisor implements CallAdvisor, StreamAdvisor {

    private final TokenMeteringService meteringService;

    public TokenMeteringAdvisor(TokenMeteringService meteringService) {
        this.meteringService = meteringService;
    }

    @Override
    public String getName() {
        return "TokenMeteringAdvisor";
    }

    @Override
    public int getOrder() {
        // 在 MemoryAdvisor 之后执行（先注入上下文再计量）
        // ★ 不能返回 LOWEST_PRECEDENCE：终端 ChatModelCallAdvisor 的 order 就是它，
        //   同序时终端先入链、排在你前面并直接返回模型响应——你的 Advisor 永远不执行且不报错
        return Ordered.LOWEST_PRECEDENCE - 1000;
    }

    @Override
    public ChatClientResponse adviseCall(ChatClientRequest request,
                                       CallAdvisorChain chain) {
        long startTime = System.nanoTime();
        ChatClientResponse response = chain.nextCall(request);
        long duration = System.nanoTime() - startTime;

        Usage usage = response.chatResponse().getMetadata().getUsage();
        var record = buildRecord(request, usage, duration);
        meteringService.record(record);

        return response;
    }

    @Override
    public Flux<ChatClientResponse> adviseStream(ChatClientRequest request,
                                               StreamAdvisorChain chain) {
        long startTime = System.nanoTime();
        // 流式响应按帧到达，每帧都可能带 Usage——2.0.0 没有 UsageAccumulator 类
        // （那是 2.0.1+ 才有的），用官方 UsageCalculator + AtomicReference 自己累计：
        // updateAndGet 保证多帧并发到达时累计不丢（SSE 帧回调可能在不同线程触发）
        var cumulative = new AtomicReference<Usage>();

        return chain.nextStream(request)
                .doOnNext(response -> {
                    var usage = response.chatResponse().getMetadata().getUsage();
                    // getTotalTokens() 返回 Integer 可为 null——供应商未上报时直接 >0 拆箱 NPE 会打断 SSE 链，
                    // 与 §4.3 硬闸的判空口径保持一致
                    Integer totalTokens = usage == null ? null : usage.getTotalTokens();
                    if (totalTokens != null && totalTokens > 0) {
                        // getCumulativeUsage(上一帧累计, 本帧完整响应)：官方 2.0.0 累计入口
                        cumulative.updateAndGet(prev ->
                                prev == null ? usage
                                             : UsageCalculator.getCumulativeUsage(prev, response.chatResponse()));
                    }
                })
                .doOnComplete(() -> {
                    long duration = System.nanoTime() - startTime;
                    var record = buildRecord(request, cumulative.get(),
                            duration);
                    meteringService.record(record);
                });
    }

    private TokenUsageRecord buildRecord(ChatClientRequest request, Usage usage,
                                          long durationNanos) {
        var ctx = request.context();  // Map<String,Object>：单参 get + 强转
        return new TokenUsageRecord(
                (String) ctx.get("tenantId"),
                (String) ctx.get("userId"),
                (String) ctx.get(ChatMemory.CONVERSATION_ID),
                // 2.0 ChatClientRequest 无 chatOptions()：模型信息从 prompt().getOptions() 取
                request.prompt().getOptions() != null
                        ? request.prompt().getOptions().getModel()
                        : "default",
                usage.getPromptTokens(),
                usage.getCompletionTokens(),
                usage.getTotalTokens(),
                durationNanos,
                java.time.LocalDateTime.now()
        );
    }
}
```

### 3.3 成本计算

不同模型的价格不同，需要按模型查表计算：

```java
@Service
public class CostCalculator {

    /**
     * 模型价格表（每百万 Token 美元）
     */
    private static final Map<String, ModelPricing> PRICING = Map.of(
        // 价格表为示例对比数据——本体系主线是 DeepSeek（见 pom/教程01）
        // GPT/Claude 仅作成本对比参照，生产价格以供应商实时报价为准
        "gpt-4o", new ModelPricing(2.50, 10.00),
        "gpt-4o-mini", new ModelPricing(0.15, 0.60),
        "deepseek-chat", new ModelPricing(0.14, 0.28),
        "claude-sonnet-4", new ModelPricing(3.00, 15.00),
        "claude-haiku-3.5", new ModelPricing(0.80, 4.00)
    );

    /**
     * 根据模型和 Token 用量计算费用（美元）。
     */
    public BigDecimal calculate(String modelId, long inputTokens,
                                 long outputTokens) {
        ModelPricing pricing = PRICING.getOrDefault(modelId,
                new ModelPricing(1.0, 2.0));  // 默认价格
        BigDecimal inputCost = BigDecimal.valueOf(inputTokens)
                .multiply(BigDecimal.valueOf(pricing.inputPerMillion()))
                .divide(BigDecimal.valueOf(1_000_000), 6, RoundingMode.HALF_UP);
        BigDecimal outputCost = BigDecimal.valueOf(outputTokens)
                .multiply(BigDecimal.valueOf(pricing.outputPerMillion()))
                .divide(BigDecimal.valueOf(1_000_000), 6, RoundingMode.HALF_UP);
        return inputCost.add(outputCost);
    }

    private record ModelPricing(double inputPerMillion, double outputPerMillion) {}
}
```

### 3.4 多维成本报表

```java
@Service
public class CostReportService {

    private final TokenUsageRepository repository;
    private final CostCalculator costCalculator;

    /**
     * 按租户汇总月度成本。
     */
    public Map<String, TenantCostSummary> monthlyReportByTenant(YearMonth month) {
        var records = repository.findByMonth(month);
        return records.stream()
                .collect(Collectors.groupingBy(
                        TokenUsageRecord::tenantId,
                        Collectors.collectingAndThen(
                                Collectors.toList(),
                                list -> {
                                    BigDecimal totalCost = list.stream()
                                            .map(r -> costCalculator.calculate(
                                                    r.modelId(),
                                                    r.inputTokens(),
                                                    r.outputTokens()))
                                            .reduce(BigDecimal.ZERO, BigDecimal::add);
                                    long totalTokens = list.stream()
                                            .mapToLong(TokenUsageRecord::totalTokens)
                                            .sum();
                                    return new TenantCostSummary(totalCost,
                                            totalTokens, list.size());
                                })));
    }
}
```


## 4. 预算上限与告警

### 4.1 告警机制

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    subgraph 告警层级["预算告警三级机制"]
        L1["50% 预算<br/>INFO 日志<br/>不通知用户"] --> S1["运维仪表盘显示"]
        L2["80% 预算<br/>WARN 告警<br/>通知管理员"] --> S2["邮件/Slack 通知"]
        L3["100% 预算<br/>ERROR 告警<br/>触发降级"] --> S3["切换小模型<br/>+ 用户提示"]
    end

    style L1 fill:#c8e6c9
    style L2 fill:#fff9c4
    style L3 fill:#ffcdd2
```

### 4.2 预算检查 Advisor

```java
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.core.Ordered;

public class BudgetGuardAdvisor implements CallAdvisor {

    private final TokenQuotaService quotaService;
    private final ModelDowngradeService downgradeService;

    // final 字段必须在构造器初始化；由 §4.3 硬闸之后、模型调用之前的 @Bean/配置类装配
    public BudgetGuardAdvisor(TokenQuotaService quotaService,
                              ModelDowngradeService downgradeService) {
        this.quotaService = quotaService;
        this.downgradeService = downgradeService;
    }

    // Advisor 接口义务（javap 实证）：getName() 抽象、getOrder() 继承自 Ordered 同为抽象
    @Override
    public String getName() { return "BudgetGuardAdvisor"; }

    @Override
    public int getOrder() {
        // 软闸（降级）排在 §4.3 硬闸（HP+60）之后：先由硬闸拒绝彻底超支的请求，
        // 软闸只处理"还有预算但走廉价通道"的降级，且都在模型调用之前
        return Ordered.HIGHEST_PRECEDENCE + 70;
    }

    @Override
    public ChatClientResponse adviseCall(ChatClientRequest request,
                                       CallAdvisorChain chain) {
        String tenantId = (String) request.context().get("tenantId"); // Spring AI 2.0.0：context() 是 Map，取值后强转
        int estimatedTokens = estimateTokens(request);

        if (!quotaService.canConsume(tenantId, estimatedTokens)) {
            // 预算不足——降级到更便宜的模型
            ChatClientRequest downgraded = downgradeModel(request);
            return chain.nextCall(downgraded);
        }

        return chain.nextCall(request);
    }

    private ChatClientRequest downgradeModel(ChatClientRequest original) {
        // 从 gpt-4o 降级到 gpt-4o-mini
        var downgradedOptions = OpenAiChatOptions.builder()
                .model("gpt-4o-mini")
                .build();
        // 2.0 ChatClientRequest.Builder 无 from()/chatOptions()：
        // 用 mutate() 以新 Prompt（携带降级后的 Options）重建请求
        return original.mutate()
                .prompt(new Prompt(original.prompt().getInstructions(), downgradedOptions))
                .build();
    }

    private int estimateTokens(ChatClientRequest request) {
        // 粗略估算：每个英文单词约 1.3 个 Token，中文约 1-2 个 Token
        // 2.0 ChatClientRequest 无 messages()：消息从 prompt().getInstructions() 取
        int messageTokens = request.prompt().getInstructions().stream()
                .mapToInt(m -> (int) (m.getText().length() * 0.5))
                .sum();
        return messageTokens + 500;  // 预留输出空间
    }
}
```

### 4.3 预算硬闸：降级与拒绝的边界

§4.2 的 `BudgetGuardAdvisor` 是**软闸**：预算不足时换成小模型继续服务。软闸适合"质量可以降一档"的场景，但它处理不了"额度已经用完、再花就是超支"——这时候必须有一道**硬闸**：不再降级、不再调用模型，直接拒绝。软硬两道闸不是二选一，而是同一预算链上的两道门。

| 场景 | 默认动作 | 判据 | 例外 |
|------|---------|------|------|
| B 端 SLA 客户 | 先软闸降级，合同额度耗尽才硬闸 | 合同里写明了额度与超量计费；超量前必须通知客户成功团队 | 紧急工单可由管理员签发一次性额度 |
| C 端免费用户 | 接近上限软闸，触顶硬闸 | 体验可以降，成本必须封顶；给出明确的额度刷新时间与升级入口 | 无 |
| 内部批处理 | 硬闸按"批"生效，不是按"请求" | 整批有预算上限；超限应暂停/排队/续跑，而不是逐条拒绝 | 高优先级批次可抢占低优先级预算 |
| 安全敏感场景 | 直接硬闸 fail-closed | 异常消费可能意味着密钥泄露、Prompt 注入刷量或攻击 | 安全事件处置优先于业务连续性 |

硬闸有三个实现要点。第一，**fail-closed**：硬闸的定义不是"永远拒绝"，而是"**无法证明还有预算时不允许花钱**"——配额服务超时、Redis 不可达、返回值解析失败，一律按耗尽处理。这与限流器"短时 fail-open 保可用"的取舍相反，因为 LLM 调用一旦发出，Token 就真的花掉了，事后无法撤销。第二，**先预占再调用**：把"查余额"和"扣额度"合成一个原子动作，否则并发请求会同时读到"还有余额"然后一起放行；调用结束后按实际用量多退少补，调用失败则释放预占。第三，**流式请求的中途耗尽**：预占时按"输入估算 + `maxTokens` 输出上限"算最坏情况；真要中途耗尽，只能按约定收尾（发结束事件 + 截断原因），已经生成的 Token 收不回来，必须如实记入超额并告警。

**与 HITL 审批预算的分工**（详见 [09-Human-in-the-Loop与审批流](09-Human-in-the-Loop与审批流.md)）：硬闸负责"自动判定、立即拒绝"；审批流负责"人不批准就不放行"的高价值例外。两者衔接的正确形态是硬闸返回 `REQUIRE_APPROVAL`（或一张一次性额度凭证），审批通过后凭证被硬闸校验并核销——审批 UI、审批人路由、审计留痕归 09 篇，硬闸只认"有没有合法凭证"。

```java
// 硬闸只回答"还有没有预算"；模型降级仍交给 §4.2 的软闸
// import: org.springframework.core.Ordered（getOrder 用）
public class HardBudgetGateAdvisor implements CallAdvisor {
    // 预占服务负责原子扣减与失败释放，避免并发请求同时穿透余额检查
    private final BudgetReservationService reservations;
    public HardBudgetGateAdvisor(BudgetReservationService reservations) {
        this.reservations = reservations;
    }
    @Override
    public String getName() { return "HardBudgetGateAdvisor"; }

    @Override
    public int getOrder() {
        // 硬闸是预算链第一道门：先于软闸 BudgetGuardAdvisor（HP+70）与业务 advisor，
        // 彻底超支的请求在这里就被拒绝，根本不进降级与模型调用
        return Ordered.HIGHEST_PRECEDENCE + 60;
    }

    @Override
    public ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain) {
        String tenantId = (String) request.context().get("tenantId");
        // 预占按最坏情况算：输入估算 + 输出上限，不能只估输入
        int estimate = (int) (request.prompt().getContents().length() * 1.5);
        // 查余额与扣额度是一个原子动作；并发下不能"都查到有余额再一起放行"
        Optional<BudgetReservationService.Reservation> reservation = reservations.tryReserve(
                tenantId, (String) request.context().get("requestId"), estimate);
        if (reservation.isEmpty()) {
            // fail-closed：无法证明还有预算时按耗尽处理——Token 花出去收不回来
            return reject(request, "今日预算已耗尽，请明日再试或联系管理员提升额度");
        }
        try {
            ChatClientResponse response = chain.nextCall(request);
            // 按真实用量结算：多退少补；拿不到 Usage 时按预占额记满，宁保守勿超支
            reservations.commit(reservation.get(), actualTokens(response));
            return response;
        } catch (RuntimeException e) {
            reservations.release(reservation.get());   // 调用失败必须释放预占，否则预算被永久吃掉
            throw e;
        }
    }

    // 拒绝也走正常响应通道：SSE 才能优雅收尾，而不是抛 5xx
    private ChatClientResponse reject(ChatClientRequest request, String message) {
        // 与软闸一致：构造正常响应而非抛异常，让 SSE 流优雅收尾
        ChatResponse response = ChatResponse.builder()
                .generations(List.of(new Generation(new AssistantMessage(message)))).build();
        return ChatClientResponse.builder().chatResponse(response).context(request.context()).build();
    }

    // 用量缺失时返回 0，由 commit 按预占额兜底，避免误退预算
    private int actualTokens(ChatClientResponse response) {
        if (response.chatResponse() == null || response.chatResponse().getMetadata() == null) return 0;
        Usage usage = response.chatResponse().getMetadata().getUsage();
        Integer total = usage == null ? null : usage.getTotalTokens(); // getTotalTokens() 可返回 null
        return total == null ? 0 : total;                              // 拿不到按 0 记，commit 侧兜底
    }
}
```

### 4.4 成本异常检测：从阈值告警到基线偏离

§4.1 的三级固定阈值（50%/80%/100%）回答的是"这个月还剩多少"，回答不了"**今天这个数正常吗**"。固定阈值有三种典型失灵：业务量本身有峰谷（周一上午本来就是周五凌晨的 5 倍）、新租户入驻或促销会让总量合法抬升、而真正的异常有时是**缓慢漂移**——上下文每周涨 10%，直到月底才撞上 80% 红线，此时钱已经花完。异常检测要补的正是这块：**和它自己的历史比，而不是和一条固定线比**。

| 信号 | 计算方式 | 捕捉什么 | 盲区 |
|------|---------|---------|------|
| 同比/环比 | 今日同时段 vs 昨日/上周同刻 | 突发流量、故障后的异常恢复 | 挡不住"新常态"和缓慢漂移 |
| 移动基线（EWMA） | 均值与方差的指数加权，算 z-score | 缓慢漂移、渐变式回归 | 需要冷启动窗口；极端突刺会污染基线 |
| 单租户突增 | 租户成本 ÷ 自身历史基线 | 单租户滥用、密钥泄露、异常调用 | 低量租户分母太小，噪声大 |

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    A["成本异常信号：EWMA z-score / 环比 / 单租户突增"] --> B{"总量是否偏离基线？"}
    B -->|"否"| O["记录但不告警<br/>（避免毛刺误报）"]
    B -->|"是"| C["按租户下钻：谁贡献了增量？"]
    C --> D{"是否单租户突增？"}
    D -->|"否"| E["全局因素：新租户入驻 / 促销 / 调价"]
    D -->|"是"| F["按模型 / Agent / 工具下钻"]
    F --> G["定位到具体调用形态<br/>（长上下文 / 工具循环 / 重复调用）"]
    G --> H["动作：限流 / 硬闸 / 通知租户 / 修复 Prompt"]
```

四维下钻的顺序有讲究：**先租户定"谁"，再模型/Agent/工具定"为什么"**。只按租户报警，运维只知道"某客户贵了"；只按模型报警，又不知道是哪个客户把模型用出了异常形态。两个维度拼起来，才能落到"某租户的某 Agent 在循环调用某工具、每轮都带 5 万 Token 上下文"这种可修复的结论。误报控制与检测本身同样重要：**季节性**用同一 weekday/时段的基线，不要拿凌晨和周一比；**批量任务**要有白名单 + 时间窗 + 工单号，并为它们单独建基线；**短期毛刺**要求"连续 2 个窗口超阈"或"3 个窗口里 2 个超阈"才升级；**新租户/促销/调价**属于已知事件，打标后抑制 24 小时并重置该租户基线；**最小金额地板**（如日成本低于 5 美元不报）避免低量噪声淹没真信号。

```java
public final class CostAnomalyDetector {
    public enum Severity { NORMAL, WARN, CRITICAL }
    private final double alpha;        // 平滑系数：0.2 ≈ 3 个窗口的半衰期（ln0.5 / ln0.8）
    private final int warmupWindows;   // 冷启动窗口数：样本不足时不判定，避免开局误报
    private double mean;               // EWMA 基线：近期成本的"正常水位"
    private double variance;           // EWMA 方差：用于把偏差标准化成 z-score
    private int samples;

    public CostAnomalyDetector(double alpha, int warmupWindows) {
        this.alpha = alpha; this.warmupWindows = warmupWindows;
    }
    /** 输入一个统计窗口的成本（如每小时/每天），返回异常等级；纯 JDK，无外部依赖 */
    public Severity observe(double windowCost) {
        if (samples == 0) { mean = windowCost; variance = 0; samples = 1; return Severity.NORMAL; }
        // 先用"更新前的基线"打分：异常检测的标准姿势是拿 t-1 的模型判 t 的样本。
        // 若先更新再打分，本次异常会把基线和方差一起拉大、z 被自己稀释
        //（实测：5 个窗口稳定 100、第 6 个窗口 400，先更新再打分只算出 2σ，恰好放过要抓的突刺）
        double std = Math.sqrt(variance);
        double z = std < 1e-9 ? (windowCost > mean ? 99 : 0) : (windowCost - mean) / std;
        // 打分之后再更新基线：异常样本照常进模型，基线才追得上新常态
        double diff = windowCost - mean;
        mean += alpha * diff;                                        // 基线向本次成本移动
        variance = (1 - alpha) * (variance + alpha * diff * diff);   // 方差的 EWMA 更新
        samples++;
        if (samples < warmupWindows || mean <= 0) return Severity.NORMAL;
        if (z >= 5) return Severity.CRITICAL;   // 5σ：先限流/硬闸再排查，别等账单
        if (z >= 3) return Severity.WARN;       // 3σ：通知负责人并启动四维下钻
        return Severity.NORMAL;
    }
}
```

判据别只看 z-score，还要叠加绝对增量与业务事件：**z 高但增量只有几十美元**，多半是低量租户噪声；**z 不高但单位成本连续三周上涨**，往往是 Prompt 或缓存退化的早期信号。组合判定：`z ≥ 3` 且日增量 > 50 美元 → WARN，通知负责人并启动租户→模型/Agent/工具下钻；`z ≥ 5` 或连续 2 个窗口 `z ≥ 3` → CRITICAL，自动收紧限流/软闸并 page 值班；单租户成本 > 自身基线 3 倍且 > 100 美元 → 按租户隔离排查泄露与刷量；每请求成本环比 +30% 持续 3 天 → 检查 Prompt 膨胀、模型切换、Prompt Cache 命中率。

### 4.5 优雅降级

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    subgraph 降级策略["Token 超限时的优雅降级"]
        Q["用户请求"] --> C{"预算检查"}
        C -->|充足| A1["正常调用大模型"]
        C -->|接近上限| A2["切换小模型<br/>+ 降低 max_tokens"]
        C -->|已超限| A3["返回预算不足提示<br/>+ 建议升级套餐"]
    end

    style C fill:#fff9c4
    style A2 fill:#ffe0b2
    style A3 fill:#ffcdd2
```

```java
@Service
public class GracefulDegradationService {

    /**
     * 根据预算状态返回降级后的模型选择。
     */
    public DegradationResult evaluate(String tenantId) {
        QuotaStatus status = quotaService.getStatus(tenantId);

        return switch (status.tier()) {
            case NORMAL -> new DegradationResult("gpt-4o", false, null);
            case WARNING -> new DegradationResult("gpt-4o-mini", false,
                    "响应质量可能因预算管控略有降低");
            case EXCEEDED -> new DegradationResult(null, true,
                    "今日 AI 额度已用完，请明天再试或升级套餐");
        };
    }

    public record DegradationResult(
            String modelId,      // null 表示完全拒绝
            boolean rejected,    // true 表示拒绝请求
            String userMessage   // 向用户展示的提示
    ) {}
}
```


## 5. 模型路由策略

### 5.1 为什么要路由

同一个 Agent 不需要每次都用最强模型。简单任务（寒暄、FAQ）用小模型就足够，复杂任务（多步推理、代码生成）才需要大模型。合理路由能降低 50%-70% 的成本。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    subgraph 模型路由["按任务复杂度路由模型"]
        Q["用户请求"] --> CLS["意图分类<br/>（小模型快速分类）"]
        CLS --> S1{"复杂度"}
        S1 -->|简单| M1["gpt-4o-mini<br/>$0.15/1M input<br/>FAQ / 寒暄 / 翻译"]
        S1 -->|中等| M2["deepseek-chat<br/>$0.14/1M input<br/>摘要 / 分类 / 检索"]
        S1 -->|复杂| M3["gpt-4o<br/>$2.50/1M input<br/>推理 / 代码 / 分析"]
    end

    style M1 fill:#c8e6c9
    style M2 fill:#fff9c4
    style M3 fill:#ffcdd2
```

### 5.2 路由实现

路由器的完整工程实现（小模型意图分类 → 复杂度分档 → 模型注册表路由，含降级链与多 ChatClient 装配）是 [教程 11-企业级架构主干/13-模型路由与降级] 的正本，本篇不重复代码。成本治理视角只需记住两条：**分类器必须用小模型**（用大模型做分类等于把省下的钱又花回去）；**每次路由决策本身要计量**（分类调用的 Token 也计入该次会话的成本归因，否则报表会系统性低估 5%-10%）。

### 5.3 成本效益分析

| 路由策略 | 月成本（100 万次请求） | 平均延迟 | 质量满意度 |
|---------|----------------------|---------|-----------|
| 全部用 GPT-4o | $25,000 | 3.2s | 92% |
| 全部用 GPT-4o-mini | $1,500 | 1.1s | 74% |
| 智能路由（60% mini / 30% medium / 10% GPT-4o） | $5,200 | 1.6s | 89% |

智能路由以 21% 的成本达到了全大模型 97% 的质量满意度。


## 6. Token 效率优化

### 6.1 优化方向

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    subgraph 优化方向["Token 效率四大优化方向"]
        O1["Prompt 压缩<br/>精简 System Message<br/>移除冗余示例"] --> R1["输入 Token -30%"]
        O2["记忆窗口调优<br/>缩小 maxMessages<br/>压缩历史消息"] --> R2["输入 Token -40%"]
        O3["输出控制<br/>限制 max_tokens<br/>结构化输出代替长文"] --> R3["输出 Token -25%"]
        O4["缓存复用<br/>Prompt Caching<br/>相同前缀不重复计费"] --> R4["总成本 -50%"]
    end

    style O1 fill:#e3f2fd
    style O2 fill:#c8e6c9
    style O3 fill:#fff9c4
    style O4 fill:#ffe0b2
```

### 6.2 Prompt Caching

部分模型供应商（如 Anthropic Claude）支持 Prompt Caching——相同前缀的 Prompt 只计算一次费用，后续调用以极低价格复用。Spring AI 通过 ChatOptions 传递缓存控制参数：

```java
import org.springframework.ai.chat.client.ChatClient;

// ⚠ 修正: systemSpec.cacheLevel("aggressive") 是虚构 API——Prompt Caching
// 不在 SystemSpec 上配置，而是按供应商在消息级设置（Anthropic 的 cache_control
// 需要构造 Message 时声明，见教程 15-架构师进阶/02-Prompt缓存与KVCache §供应商差异）
// 正确姿势（示意）: 在 ChatModelRequest 构造时按供应商配置缓存断点，
// 或直接依赖供应商默认缓存策略；业务侧控制的是 System Prompt 前缀稳定性
// 示意：claudeModel 为注入的 ChatModel（此处不引入 Anthropic 专属 API）
ChatClient client = ChatClient.builder(claudeModel)
        .defaultSystem("你是企业级客服助手。以下是企业知识库：\n"
                      + knowledgeBaseService.getFullKnowledgeBase())
        .build();

// 后续调用中，System Message + 知识库（可能上万 Token）
// 只在首次全价计算，后续调用缓存价格仅为 1/10
String answer = client.prompt()
        .user("帮我查退货政策")
        .call()
        .content();
```

### 6.3 记忆窗口优化

```java
// 不要盲目使用默认的 maxMessages=20
// 根据实际场景调优——客服场景通常 10 条就够
ChatMemory chatMemory = MessageWindowChatMemory.builder()
        .maxMessages(10)  // 从 20 降到 10，输入 Token 减少约 50%
        .build();
```

### 6.4 结构化输出代替长文

```java
// 不好的做法：让 LLM 写一段长文
String verbose = client.prompt()
        .user("分析这个订单的问题并给出建议")
        .call()
        .content();
// 输出可能 500+ Token

// 好的做法：结构化输出
record OrderAnalysis(String rootCause, String suggestion, 
                     int priority) {}

OrderAnalysis concise = client.prompt()
        .user("分析这个订单的问题并给出建议")
        .call()
        .entity(OrderAnalysis.class);
// 输出通常 100-150 Token
```


## 7. 成本仪表盘

### 7.1 关键监控指标

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    subgraph 成本仪表盘["成本治理仪表盘核心指标"]
        C1["实时指标"]
        C1 --> M1["当前小时 Token 消耗"]
        C1 --> M2["活跃租户实时成本"]
        C1 --> M3["模型分布占比"]

        C2["趋势指标"]
        C2 --> M4["日/周/月成本趋势"]
        C2 --> M5["每用户平均成本"]
        C2 --> M6["成本/收入比"]

        C3["预警指标"]
        C3 --> M7["预算使用率 TOP 10 租户"]
        C3 --> M8["异常用量告警"]
        C3 --> M9["模型路由命中率"]
    end

    style C1 fill:#e3f2fd
    style C2 fill:#c8e6c9
    style C3 fill:#fff9c4
```

### 7.2 Prometheus + Grafana 集成

```java
@Configuration
public class CostMetricsConfig {

    @Bean
    public MeterRegistryCustomizer<MeterRegistry> costMetricsTags() {
        return registry -> {
            // 为 gen_ai.client.token.usage 添加自定义标签
            registry.config().commonTags(
                "application", "agent-platform",
                "environment", "${spring.profiles.active:default}"
            );
        };
    }
}
```

在 Grafana 中，可以用以下 PromQL 查询实时成本：

```promql
# 每租户每小时 Token 消耗
sum(rate(gen_ai_client_token_usage_total{tenant_id=~"$tenant"}[1h])) by (tenant_id, gen_ai_token_type)

# 模型分布占比
sum by (gen_ai_request_model) (rate(gen_ai_client_token_usage_total[5m]))
```


## 8. 企业级应用场景

> **本节做什么**：前文讲透了计量的机制（usage 读取、Advisor 归因、预算软硬闸、异常检测、路由与缓存优化）；本节把这些机制装进真实企业的业务现场——每个行业"什么需求逼出成本治理"、用本篇哪个形态接住、demo 跑起来什么读数。与 §9「适用/不适用」的分工：那边是"要不要做成本治理"的选型判断题，本节是"做的时候各行业长什么样"的行业现场题。
>
> **demo 口径**：六个场景共用一个 **test117 纯 Java 小工程**（不是 Boot 工程）——成本计量全是"输入 → 算账 → 出数"的确定性逻辑，没有 HTTP 面，因此用 `mvn compile exec:java` 直跑、控制台看读数。**零联网、零真实 LLM**：场景一的模型是桩、场景二的流式帧是手工构造、其余四个是纯 JDK 计算，所有预期输出都是 /tmp 实跑原文，逐字可复现。

### 8.1 场景速查总表（按行业）

| 行业/业务线 | 现场：什么需求 | 卡点：为什么常规做不到 | 落点：本篇哪个形态接住 |
|---|---|---|---|
| AI SaaS·多租户计费 | 每个租户独立预算，月底按用量出账单 | 用量散在各调用方日志里，聚合口径对不齐 | §3.2 计量 Advisor + §3.4 按租户报表（场景一） |
| AI SaaS·FinOps 月度对账 | 财务问"这些 Token 数字从哪来、怎么验" | 面板看不见原始计数，只能信人嘴 | §2.1 gen_ai 指标 + SimpleMeterRegistry 读回（场景二） |
| 金融·预算风控 | 额度花完必须立刻停，不能"先花再说" | 先查余额再调用的方案在并发下集体穿透 | §4.3 预占式硬闸 + fail-closed（场景三） |
| 在线教育·免费额度 | 免费用户额度将尽时降级而不是断服 | 只有"允许/拒绝"两档，没有中间态 | §4.2 / §4.5 软闸三档（场景四） |
| 电商·大促值班 | 晚 8 点成本突增，要分清是流量还是异常 | 固定阈值挡不住峰谷，也发现不了缓慢漂移 | §4.4 基线偏离检测（场景五） |
| 跨境电商·多模型混用 | 同一平台跑三家模型，要按模型出对账单 | 各家计价单位不同，人工折算必错 | §3.3 单价表 + §5.3 成本对照（场景六） |
| 内容平台·长 System Prompt | 知识库上万 Token，每次调用全价重算 | 不知道缓存能省多少、命中率低在哪 | §6.2 Prompt Caching 成本核算（场景六） |
| 研发平台·模型路由 | 简单任务也用大模型，成本下不来 | 不敢降级——没有量化对比说服业务方 | §5.1 / §5.3 路由策略与成本效益表（场景六） |
| 企业 IT·部门预算 | 每个部门的 Agent 有独立月度额度 | 按人/按部门归因在网关层就丢了 | §3.1 归因链 + 四维台账（场景一） |
| 游戏·单用户滥用 | 个别账号一夜刷爆预算 | 没有按用户维度的成本突增检测 | §4.4 单租户突增信号 |
| 政务·私有化内网 | 内网没有 Prometheus/Grafana，成本照样要管 | 以为指标必须依赖外部基建 | §7 指标出口（SimpleMeterRegistry 即本地出口，场景二） |
| 医疗·合规与计量 | 对话内容不能留，但用量必须可审计 | 把"记账"和"存内容"混成一件事 | §2.3 usage 只有数字、无内容；台账只存计量字段（场景一） |
| 物流·批量任务 | 一批任务有整体预算，超了要暂停而不是逐条拒绝 | 按请求硬闸会把批次切成碎片 | §4.3 硬闸按"批"生效的边界 |
| 客服 SaaS·上下文膨胀 | 每请求成本缓慢上涨，月底才发现 | 总成本没超标，单位成本早已翻倍 | §4.4 每请求成本环比信号 |
| 律所·供应商切换 | 换模型前要算清楚省多少、质量差多少 | 没有统一的成本口径做横向比较 | §3.3 价格表 + §5.3 效益分析（场景六） |

### 8.2 重点场景 × 基础 demo：照抄就能跑

六个落地形态，全部是自包含的最小实践件：一个 pom + 六个落地的 main 类，不依赖文档之外任何已有工程。

> **demo 工程约定**：包根 `test.test117`，纯 Java main（无 Spring Boot 启动类、无 `application.yml`、不占端口），跑法一律
> `mvn compile exec:java -Dexec.mainClass=test.test117.<场景类名>`。
> 工程号本身可以换（本篇 = **test117**），包名与文件路径逐字自洽这一条不能破。
> 启动时控制台会先出现三行 `SLF4J(W): No SLF4J providers were found.` —— 这是 Spring AI 的日志门面没配实现时的提示，**与业务输出无关**，下文预期输出块不再重复这三行。

`pom.xml` 全文（空目录起步包——依赖只引"计量要用到的三件"，不引 starter、不引自动装配）：

```xml
<?xml version="1.0" encoding="UTF-8"?>
<!-- 企业级场景 demo 工程：六个场景全是成本计量与预算决策逻辑，没有 HTTP 面 → 纯 Java main + exec:java 直跑 -->
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 http://maven.apache.org/xsd/maven-4.0.0.xsd">
    <modelVersion>4.0.0</modelVersion>

    <groupId>test</groupId>
    <artifactId>test117</artifactId>
    <version>1.0.0</version>
    <packaging>jar</packaging>

    <properties>
        <!-- 本体系编译目标 Java 21 -->
        <maven.compiler.source>21</maven.compiler.source>
        <maven.compiler.target>21</maven.compiler.target>
        <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
        <!-- 默认主类；逐场景运行时用 -Dexec.mainClass 覆盖 -->
        <exec.mainClass>test.test117.S1AttributionLedgerMain</exec.mainClass>
    </properties>

    <dependencies>
        <!-- 场景一：ChatClient + 自定义 Advisor（计量挂在顾问链上，不引 starter、不碰自动装配） -->
        <dependency>
            <groupId>org.springframework.ai</groupId>
            <artifactId>spring-ai-client-chat</artifactId>
            <version>2.0.0</version>
        </dependency>
        <!-- 场景一/二：Usage/ChatResponse/ChatResponseMetadata 等模型层类型（显式声明，不靠传递依赖） -->
        <dependency>
            <groupId>org.springframework.ai</groupId>
            <artifactId>spring-ai-model</artifactId>
            <version>2.0.0</version>
        </dependency>
        <!-- 场景二：SimpleMeterRegistry 当确定性指标出口（版本随 Boot 4.1.0 的 micrometer.version=1.17.0） -->
        <dependency>
            <groupId>io.micrometer</groupId>
            <artifactId>micrometer-core</artifactId>
            <version>1.17.0</version>
        </dependency>
    </dependencies>

    <build>
        <plugins>
            <!-- 跑法：mvn compile exec:java -Dexec.mainClass=test.test117.S1AttributionLedgerMain -->
            <plugin>
                <groupId>org.codehaus.mojo</groupId>
                <artifactId>exec-maven-plugin</artifactId>
                <version>3.6.4</version>
            </plugin>
        </plugins>
    </build>
</project>
```

工程目录树（六个场景六个文件，骨架互相独立）：

```text
test117/
├── pom.xml                                        # 依赖三件套 + exec 插件（上面已给全文）
└── src/main/java/test/test117/
    ├── S1AttributionLedgerMain.java               # 场景一：四维归因台账 + 月度账单（ChatClient + 计量 Advisor）
    ├── S2MetricOutletMain.java                    # 场景二：流式用量聚合 + SimpleMeterRegistry 指标出口
    ├── S3HardGateMain.java                        # 场景三：预算硬闸，原子预占 + 多退少补 + fail-closed
    ├── S4SoftGateMain.java                        # 场景四：预算软闸三档，降级模型 + 输出上限收紧
    ├── S5AnomalyMain.java                         # 场景五：成本异常检测，EWMA 基线 + z-score
    └── S6SavingsMain.java                         # 场景六：降本核算台，模型路由分布 + Prompt 缓存折扣
```

**场景一：AI SaaS·四维归因台账与月度账单——"这笔钱到底该记在谁头上"**

- **业务现场**：平台有三家租户，运营月底要出账单：谁用了多少 Token、该收多少钱。财务只认明细，不认"总量乘以均价"。
- **痛点**：用量要么没记，要么散落在各 Controller 的日志里——同一次对话的记忆注入、工具循环、重试分支各记各的，账单永远对不齐。
- **落点**：§3.2 的计量 Advisor 作为**唯一收口点**（所有调用都穿链）、§3.3 的单价表把 Token 翻译成钱、§3.4 的按租户聚合出账单。demo 用桩模型固定每次用量，账单数字因此逐字可核对。

> **实证坑（本篇 §3.2 原代码照抄必炸的静默错误）**：计量 Advisor 的 `getOrder()` 不能返回 `Ordered.LOWEST_PRECEDENCE`。顾问链的终端是 `ChatModelCallAdvisor`，它的 order **就是** `LOWEST_PRECEDENCE`；同序时终端先被压入链、排在你的 Advisor 前面，而终端直接返回模型响应——**你的 Advisor 永远不会被调用，且不报任何错**（demo 第一版实测台账为空，正是这个原因）。正确取值是 `Ordered.LOWEST_PRECEDENCE - 1000`：既在最内层，又严格排在终端之前。§3.2 已按此修正。

```java
// test/test117/S1AttributionLedgerMain.java —— 场景一：SaaS 计费对账，三维归因台账 + 月度账单
package test.test117;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.core.Ordered;

/**
 * 场景一：AI SaaS 平台月末对账——每次调用一条台账，按租户/用户/会话/模型四维归因，再汇总成月度账单。
 * 桩模型按请求的模型档位返回固定用量（零联网、零 token 消耗），账单数字全部可复现。
 * 归因链路的顺序是：Advisor 拦截 → 读 usage → 计价 → 入台账 → 聚合报表，本类把五步串成一个 main。
 */
public class S1AttributionLedgerMain {

    /** 六次调用 → 台账 → 账单：跑完直接得到"谁用了多少、该收多少钱" */
    public static void main(String[] args) {
        // 归因台账：每次调用追加一条（生产环境 = 写时序库/数仓，见正文 §3.1 归因链的 S2 分支）
        List<TokenUsageRecord> ledger = new ArrayList<>();   // 明细（事实表）
        CostCalculator calculator = new CostCalculator();    // 计价器：把 token 翻译成钱

        // 桩模型 + 计量 Advisor 挂默认链：Advisor 是成本的"收口点"——所有调用都要穿过它
        // 生产环境这里换真模型 + 真 Advisor，计量代码一行不用改（差别只在 usage 的来源）
        ChatClient client = ChatClient.builder(new FakeChatModel())
                .defaultAdvisors(new MeteringAdvisor(ledger))
                .build();

        // 三家租户 × 六次调用：acme 混用两档模型，globex 全走便宜档，initech 单次大模型
        chat(client, "acme", "u-1", "conv-101", "deepseek-chat", "查一下订单 8001 的物流状态");
        chat(client, "acme", "u-1", "conv-101", "deepseek-chat", "继续：如果延迟了帮我催一下");
        chat(client, "acme", "u-2", "conv-102", "gpt-4o", "把上季度销售数据做个归因分析");
        chat(client, "globex", "u-9", "conv-201", "deepseek-chat", "退货政策是什么？");
        chat(client, "globex", "u-9", "conv-201", "deepseek-chat", "那运费谁承担？");
        chat(client, "initech", "u-7", "conv-301", "gpt-4o", "帮我审一遍这份合同条款");

        // 台账是"事实表"：一次调用一行，任何维度报表都从它派生——先有明细，再有账单
        System.out.println("== 归因台账（每次调用一条，时间列省略以保持输出可复现） ==");
        int no = 1;
        for (TokenUsageRecord r : ledger) {
            System.out.printf("[%d] 租户=%-7s 用户=%-3s 会话=%-8s 模型=%-13s 输入=%4d 输出=%3d 合计=%4d 费用=$%s%n",
                    no++, r.tenantId(), r.userId(), r.conversationId(), r.modelId(),
                    r.inputTokens(), r.outputTokens(), r.totalTokens(),
                    calculator.calculate(r.modelId(), r.inputTokens(), r.outputTokens()).toPlainString());
        }

        // 月度账单：按租户分组后做三维汇总（费用 / Token / 调用次数），与正文 §3.4 的聚合骨架同款。
        // collectingAndThen 的第二参是"组内归约"：分组只负责分桶，真正的算账发生在这里
        Map<String, TenantCostSummary> bill = ledger.stream().collect(Collectors.groupingBy(
                TokenUsageRecord::tenantId,
                Collectors.collectingAndThen(Collectors.toList(), list -> new TenantCostSummary(
                        list.stream()
                                .map(r -> calculator.calculate(r.modelId(), r.inputTokens(), r.outputTokens()))
                                .reduce(BigDecimal.ZERO, BigDecimal::add),
                        list.stream().mapToLong(TokenUsageRecord::totalTokens).sum(),
                        list.size()))));

        System.out.println();
        System.out.println("== 月度账单（按租户汇总，费用降序） ==");
        bill.entrySet().stream()
                .sorted(Map.Entry.<String, TenantCostSummary>comparingByValue(
                        Comparator.comparing(TenantCostSummary::totalCost).reversed()))
                .forEach(e -> System.out.printf("%-8s 调用=%d 次 Token=%5d 费用=$%s%n",
                        e.getKey(), e.getValue().calls(), e.getValue().totalTokens(),
                        e.getValue().totalCost().toPlainString()));

        // 总计行不是"再查一次库"，而是把已算好的租户汇总再归约一层——同一份口径算到底，报表才对得上
        BigDecimal grandCost = bill.values().stream()
                .map(TenantCostSummary::totalCost).reduce(BigDecimal.ZERO, BigDecimal::add);
        long grandTokens = bill.values().stream().mapToLong(TenantCostSummary::totalTokens).sum();
        long grandCalls = bill.values().stream().mapToLong(TenantCostSummary::calls).sum();
        System.out.printf("%-8s 调用=%d 次 Token=%5d 费用=$%s%n", "合计", grandCalls, grandTokens,
                grandCost.toPlainString());
    }

    /** 一次带归因参数的调用：租户/用户/会话经 Advisor 参数进 context，模型档位经 options 进 Prompt */
    private static void chat(ChatClient client, String tenantId, String userId,
                             String conversationId, String model, String message) {
        // content() 只是取值语法糖，底层仍会跑完整条 Advisor 链——计量 Advisor 因此一定会被触发
        client.prompt()
                .user(message)
                // options() 收 Builder 不收成品——与正文 §3.2 的请求构造口径一致
                .options(ChatOptions.builder().model(model))
                .advisors(a -> a.param("tenantId", tenantId)
                        .param("userId", userId)
                        // 会话维度直接复用 Spring AI 的会话键——与记忆 Advisor 共用同一把钥匙，不另造字段
                        .param(ChatMemory.CONVERSATION_ID, conversationId))
                .call()
                .content();
    }

    /** 桩模型：按请求档位回固定用量（deepseek-chat 900/250，gpt-4o 1200/400），读数确定可对账 */
    static class FakeChatModel implements ChatModel {

        @Override
        public ChatResponse call(Prompt prompt) {
            // 请求里带的模型名决定这份"假账单"的档位——归因维度里的 modelId 也就有了真实来源。
            // 真模型这里返回的是供应商真实 usage，本 demo 用固定值换来"账单逐字可核对"

            String model = prompt.getOptions() != null && prompt.getOptions().getModel() != null
                    ? prompt.getOptions().getModel() : "deepseek-chat";
            DefaultUsage usage = switch (model) {
                case "gpt-4o" -> new DefaultUsage(1200, 400);
                default -> new DefaultUsage(900, 250);          // deepseek-chat 档
            };
            return ChatResponse.builder()
                    .generations(List.of(new Generation(new AssistantMessage("（桩模型固定回复）"))))
                    // 用量必须放进 metadata.usage——计费 Advisor 从这里读，换成真实供应商时同位置同类型
                    .metadata(ChatResponseMetadata.builder().model(model).usage(usage).build())
                    .build();
        }
    }

    /**
     * 计量 Advisor（正文 §3.2 TokenMeteringAdvisor 的 call 侧骨架）：拦截调用、读用量、按四维归因入账。
     * 它是"一次调用只记一笔"的唯一位置——散落在各 Controller 里记账，迟早会漏（工具循环、重试分支都会绕过）。
     */
    static class MeteringAdvisor implements CallAdvisor {

        private final List<TokenUsageRecord> ledger;

        MeteringAdvisor(List<TokenUsageRecord> ledger) {
            this.ledger = ledger;
        }

        @Override
        public String getName() {
            // 名字会进 Advisor 观测的 advisorName 属性——排障时靠它区分链上每个顾问
            return "MeteringAdvisor";
        }

        @Override
        public int getOrder() {
            // 排在链最内层、但必须严格小于 LOWEST_PRECEDENCE：终端模型调用顾问（ChatModelCallAdvisor）
            // 的 order 就是 LOWEST_PRECEDENCE，同值时它先被压栈、排在你前面——你的 advisor 永远轮不到执行
            return Ordered.LOWEST_PRECEDENCE - 1000;
        }

        @Override
        public ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain) {
            ChatClientResponse response = chain.nextCall(request);
            var usage = response.chatResponse().getMetadata().getUsage();
            var ctx = request.context();   // .advisors(a -> a.param(...)) 传入的归因参数全在这个 Map 里

            ledger.add(new TokenUsageRecord(
                    (String) ctx.get("tenantId"),
                    (String) ctx.get("userId"),
                    (String) ctx.get(ChatMemory.CONVERSATION_ID),
                    // Spring AI 2.0 的 ChatClientRequest 没有 chatOptions()：模型档位从 prompt().getOptions() 取
                    request.prompt().getOptions() != null
                            ? request.prompt().getOptions().getModel() : "default",
                    // 判空纪律（正文 §2.3）：接口返回包装类型，供应商不回传时可能是 null，入账前统一兜 0
                    nvl(usage == null ? null : usage.getPromptTokens()),
                    nvl(usage == null ? null : usage.getCompletionTokens()),
                    nvl(usage == null ? null : usage.getTotalTokens())));
            return response;
        }

        /** 包装类型 → 基本类型的统一兜底：三个 getter 都可能是 null，三处各写一遍判空容易漏 */
        private static int nvl(Integer v) {
            return v == null ? 0 : v;   // 兜 0 而不是抛异常：计量出错不能打断业务调用
        }
    }

    /**
     * 台账记录：正文 §3.2 TokenUsageRecord 的字段子集（时间列在 demo 里省略，保证输出逐字可复现）。
     * 生产里这一行会落成数仓表的一行：租户/用户/会话三列是归因维度，模型与 token 三列是计价输入。
     */
    record TokenUsageRecord(String tenantId, String userId, String conversationId, String modelId,
                            int inputTokens, int outputTokens, int totalTokens) {
    }

    /** 按租户的月度汇总（正文 §3.4 TenantCostSummary 同款三维）——费用、用量、调用次数缺一不可 */
    record TenantCostSummary(BigDecimal totalCost, long totalTokens, long calls) {
    }

    /** 单价表 + 计费（正文 §3.3 CostCalculator 同款：每百万 Token 美元价，BigDecimal 6 位 HALF_UP） */
    static class CostCalculator {

        // 单价只放 demo 用到的两档；生产价格以供应商实时报价为准，且应放配置中心而非硬编码
        private static final Map<String, ModelPricing> PRICING = Map.of(
                "gpt-4o", new ModelPricing(2.50, 10.00),
                "deepseek-chat", new ModelPricing(0.14, 0.28));

        /** 输入/输出分开计价：输出单价普遍是输入的 2-10 倍，混算会把"输出优化"的收益算丢 */
        BigDecimal calculate(String modelId, long inputTokens, long outputTokens) {
            // 未知模型兜底价：宁可高估（预算闸按高估算才安全），不可低估成"看起来便宜"
            ModelPricing pricing = PRICING.getOrDefault(modelId, new ModelPricing(1.0, 2.0));
            // 先按整数乘、再除 100 万：全程 BigDecimal，避免 double 在"分"级别上的累计误差
            BigDecimal inputCost = BigDecimal.valueOf(inputTokens)
                    .multiply(BigDecimal.valueOf(pricing.inputPerMillion()))
                    .divide(BigDecimal.valueOf(1_000_000), 6, RoundingMode.HALF_UP);
            BigDecimal outputCost = BigDecimal.valueOf(outputTokens)
                    .multiply(BigDecimal.valueOf(pricing.outputPerMillion()))
                    .divide(BigDecimal.valueOf(1_000_000), 6, RoundingMode.HALF_UP);
            return inputCost.add(outputCost);
        }

        /** 单价对：输入/输出分开存——两者差价可达数十倍，合成一个数就算不准账 */
        private record ModelPricing(double inputPerMillion, double outputPerMillion) {
        }
    }
}
```

✅ **跑一下**（编译并运行场景一）：

```bash
mvn compile exec:java -Dexec.mainClass=test.test117.S1AttributionLedgerMain
```

预期输出（六条明细 + 三行租户账单 + 一行合计，逐字复现）：

```text
== 归因台账（每次调用一条，时间列省略以保持输出可复现） ==
[1] 租户=acme    用户=u-1 会话=conv-101 模型=deepseek-chat 输入= 900 输出=250 合计=1150 费用=$0.000196
[2] 租户=acme    用户=u-1 会话=conv-101 模型=deepseek-chat 输入= 900 输出=250 合计=1150 费用=$0.000196
[3] 租户=acme    用户=u-2 会话=conv-102 模型=gpt-4o        输入=1200 输出=400 合计=1600 费用=$0.007000
[4] 租户=globex  用户=u-9 会话=conv-201 模型=deepseek-chat 输入= 900 输出=250 合计=1150 费用=$0.000196
[5] 租户=globex  用户=u-9 会话=conv-201 模型=deepseek-chat 输入= 900 输出=250 合计=1150 费用=$0.000196
[6] 租户=initech 用户=u-7 会话=conv-301 模型=gpt-4o        输入=1200 输出=400 合计=1600 费用=$0.007000

== 月度账单（按租户汇总，费用降序） ==
acme     调用=3 次 Token= 3900 费用=$0.007392
initech  调用=1 次 Token= 1600 费用=$0.007000
globex   调用=2 次 Token= 2300 费用=$0.000392
合计       调用=6 次 Token= 7800 费用=$0.014784
```

读数三判据：① 台账按**调用序**逐条落账，一条不多一条不少——六次调用六条记录，是"收口点只有一个"的直接证据；② acme 混用两档模型，费用 0.007392 = 两次 deepseek（0.000196×2）+ 一次 gpt-4o（0.007000），**单价差异在账单上被如实放大**；③ 合计行 0.014784 = 三家租户费用之和，与明细逐条相加一致——报表口径从明细一路算到底，不存在"汇总时另算一套"的偏差。**失败排查**：台账为空 → 计量 Advisor 的 `getOrder()` 返回了 `LOWEST_PRECEDENCE`（见上面实证坑）；台账有记录但模型列是 `default` → 请求没带 `.options(...)`。

**场景二：FinOps 指标出口·流式用量聚合与 Counter 读回——"面板上的数字从哪来、怎么验"**

- **业务现场**：财务和运维共用一块成本面板，月底对账时双方各执一词——必须能拿出"原始计数器读数"做第三方。
- **痛点**：流式响应的用量不是一个数，而是一串帧里"偶尔出现"的字段；更常见的是把每次调用的 `conversationId` 塞进指标标签，直接把时序库基数打爆。
- **落点**：§2.4 的帧级聚合（`UsageCalculator.getCumulativeUsage`）+ §2.1 的指标名与标签分工（租户是低基数，可进标签；会话是高基数，只进台账/Trace）+ §7 的"指标出口"——`SimpleMeterRegistry` 与 `/actuator/metrics` 是同一份数据的两个出口。

> **实证口径**：`UsageCalculator.getCumulativeUsage(Usage, ChatResponse)` 的形参名是 `(currentUsage, previousChatResponse)`，但源码语义就是"两份 usage 相加"（`promptTokens/completionTokens/totalTokens` 逐项累加，缓存读写字段也累加）；折叠调用时把"已有累计"放第一参、把"本帧完整响应"放第二参即可。无用量帧的 `metadata.usage` 是 `EmptyUsage`（总量恒 0，**不是 null**），所以判据写成 `totalTokens != null && totalTokens > 0` 就能安全跳过中间帧。

```java
// test/test117/S2MetricOutletMain.java —— 场景二：流式用量聚合 + SimpleMeterRegistry 指标出口自证
package test.test117;

import java.util.List;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.support.UsageCalculator;

/**
 * 场景二：FinOps 的"数据面自证"——流式响应的用量怎么聚合、聚合完往哪写、写进去怎么读回来。
 * 全程离线：帧是手工构造的 ChatResponse，指标出口是进程内的 SimpleMeterRegistry（与 /actuator/metrics 同一份数据）。
 */
public class S2MetricOutletMain {

    // 指标名照 gen_ai 语义约定：真实框架的 Token Counter 就是这个名字（正文 §2.1）
    private static final String TOKEN_USAGE = "gen_ai.client.token.usage";

    public static void main(String[] args) {
        // 本场景两段：先把"流式帧怎么合成一次调用的用量"跑通，再把结果写进指标出口并读回
        // SimpleMeterRegistry 是进程内实现：与 Boot 装配的注册表同一套 API，只是导出端换成了内存读数
        SimpleMeterRegistry registry = new SimpleMeterRegistry();

        // 一次流式调用的 4 帧：前两帧各带一半用量，第三帧没有用量（多数供应商只在最后一帧给），第四帧收尾
        List<ChatResponse> frames = List.of(
                frame(new DefaultUsage(60, 20)),
                frame(new DefaultUsage(60, 20)),
                frame(null),                         // 无用量帧 → 框架兜底成 EmptyUsage（总量 0）
                frame(new DefaultUsage(36, 0)));

        System.out.println("== 帧级用量聚合（UsageCalculator.getCumulativeUsage） ==");
        Usage acc = null;                            // 累计值：从 null 开始，首帧直接落为初值
        int i = 1;
        for (ChatResponse f : frames) {
            Usage frameUsage = f.getMetadata().getUsage();
            System.out.printf("帧%d 本帧=(输入%s, 输出%s) ", i++, frameUsage.getPromptTokens(), frameUsage.getCompletionTokens());
            // 判空 + >0 双条件：无用量帧（EmptyUsage 总量 0）不进累计，与正文 §2.4 的判据一致
            if (frameUsage.getTotalTokens() != null && frameUsage.getTotalTokens() > 0) {
                // 参数顺序是 (已有累计, 本帧的完整响应)：两者用量相加，多帧折叠即得整次调用的总量
                acc = acc == null ? frameUsage : UsageCalculator.getCumulativeUsage(acc, f);
                System.out.printf("→ 累计=(输入%d, 输出%d) 总=%d%n",
                        acc.getPromptTokens(), acc.getCompletionTokens(), acc.getTotalTokens());
            } else {
                System.out.printf("→ 跳过，累计保持 (输入%d, 输出%d) 总=%d%n",
                        acc.getPromptTokens(), acc.getCompletionTokens(), acc.getTotalTokens());
            }
        }

        // 累计结果写进指标出口：一次流式调用记三笔（input/output/total），标签带租户与 token 类型
        record(registry, "acme", acc);
        // 同一租户再来一次非流式调用（一帧就给全量）——验证 Counter 是累加而不是覆盖
        record(registry, "acme", new DefaultUsage(44, 10));
        // 另一个租户：只走便宜档、调用量更大，账单报表靠标签区分
        record(registry, "globex", new DefaultUsage(900, 250));

        System.out.println();
        System.out.println("== 指标出口（SimpleMeterRegistry 读回 Counter，单位=Token） ==");
        // 按租户逐个读回：仪表盘上"租户成本排行"卡片取的就是这份按标签聚合的数据
        for (String tenant : List.of("acme", "globex")) {
            System.out.printf("%-7s 输入=%.1f 输出=%.1f 合计=%.1f%n", tenant,
                    count(registry, tenant, "input"),
                    count(registry, tenant, "output"),
                    count(registry, tenant, "total"));
        }
        System.out.printf("全租户  输入=%.1f 输出=%.1f 合计=%.1f（同标签族跨租户求和）%n",
                sum(registry, "input"), sum(registry, "output"), sum(registry, "total"));
    }

    /** 只覆写两处必需字段：文本内容与 usage——流式帧的真实形状就是"内容碎片 + 偶尔出现的用量"
     *  （文本用固定串：本场景只关心计量，不关心模型说了什么） */
    private static ChatResponse frame(Usage usage) {
        var builder = ChatResponse.builder()
                .generations(List.of(new Generation(new AssistantMessage("片段"))));
        if (usage != null) {
            builder.metadata(ChatResponseMetadata.builder().usage(usage).build());
        }
        // 不设 metadata 时框架给的是空 metadata，其 usage 是 EmptyUsage（总量恒 0）——不会返回 null
        // 这正是"无用量帧"能安全穿过的原因：判空条件写成 totalTokens != null && > 0 就够了
        return builder.build();
    }

    /** 写指标：一帧累计值拆成 input/output/total 三档，低基数租户标签可安全进指标 */
    private static void record(SimpleMeterRegistry registry, String tenantId, Usage usage) {
        increment(registry, tenantId, "input", usage.getPromptTokens());
        increment(registry, tenantId, "output", usage.getCompletionTokens());
        increment(registry, tenantId, "total", usage.getTotalTokens());
    }

    private static void increment(SimpleMeterRegistry registry, String tenantId, String type, Integer tokens) {
        // Counter 名字 + 标签组合唯一确定一个计量器：同组合再次获取拿到的是同一个实例，计数自然累加
        Counter counter = registry.counter(TOKEN_USAGE,
                "gen_ai.token.type", type,
                "tenant_id", tenantId);
        counter.increment(tokens == null ? 0 : tokens);
    }

    /** 读回单个租户的某一档——等价于 /actuator/metrics/gen_ai.client.token.usage?tag=... 的读数
     *  （生产用 PromQL 做同一件事，见正文 §7.2） */
    private static double count(SimpleMeterRegistry registry, String tenantId, String type) {
        Counter counter = registry.find(TOKEN_USAGE)
                .tag("tenant_id", tenantId)
                .tag("gen_ai.token.type", type)
                .counter();
        return counter == null ? 0 : counter.count();
    }

    /** 跨租户求和：同标签族的所有 Counter 相加——仪表盘"全平台总量"卡片的取数方式 */
    private static double sum(SimpleMeterRegistry registry, String type) {
        return registry.find(TOKEN_USAGE).tag("gen_ai.token.type", type)
                .counters().stream().mapToDouble(Counter::count).sum();
    }
}
```

✅ **跑一下**：

```bash
mvn compile exec:java -Dexec.mainClass=test.test117.S2MetricOutletMain
```

预期输出（四帧聚合结果 + 两个租户的 Counter 读回 + 跨租户求和）：

```text
== 帧级用量聚合（UsageCalculator.getCumulativeUsage） ==
帧1 本帧=(输入60, 输出20) → 累计=(输入60, 输出20) 总=80
帧2 本帧=(输入60, 输出20) → 累计=(输入120, 输出40) 总=160
帧3 本帧=(输入0, 输出0) → 跳过，累计保持 (输入120, 输出40) 总=160
帧4 本帧=(输入36, 输出0) → 累计=(输入156, 输出40) 总=196

== 指标出口（SimpleMeterRegistry 读回 Counter，单位=Token） ==
acme    输入=200.0 输出=50.0 合计=250.0
globex  输入=900.0 输出=250.0 合计=1150.0
全租户  输入=1100.0 输出=300.0 合计=1400.0（同标签族跨租户求和）
```

读数三判据：① 帧 1+2+4 = (156,40)，帧 3 被跳过——**中间帧没有用量是常态，判空条件写错就会把"0"当成一次真实计量**；② acme 的读数是 250 而不是 196：流式那次（156,40）之后又追加了一次非流式调用（44,10），**同名同标签的 Counter 天然累加**，这正是仪表盘"当前小时消耗"卡片的取数方式；③ 全租户 1400 = acme 250 + globex 1150，按 `gen_ai.token.type` 标签族跨租户求和即可。**失败排查**：读回全是 0 → 计数器名字或标签键写错（标签是键值对，`tenant_id` 少一个下划线就是另一个计量器）；想加 `conversation_id` 标签 → 停手，会话是高基数，进台账或 Trace，不进指标。

**场景三：金融预算风控·预占式硬闸——"20 个请求同时进来，预算只够 6 个"**

- **业务现场**：租户日预算 6000 Token，晚高峰同一秒涌进 20 个请求，每个按最坏情况要 1000。风控要求：**宁可拒绝，不能超支**。
- **痛点**：教科书式的"先查余额、再调用、后扣减"在并发下会集体穿透——20 个线程同时读到"还有 6000"，然后一起放行，花掉 20000。
- **落点**：§4.3 的三个实现要点一次演示完：**原子预占**（查余额与扣额度合成一个 CAS 动作）、**先预占再调用**（按最坏情况算，结算时多退少补）、**fail-closed**（配额服务不可用时按耗尽处理）。demo 用 20 线程齐步走复现并发窗口，成功数稳定为 6。

```mermaid
sequenceDiagram
    autonumber
    participant T as 请求线程（20 个并发）
    participant G as BudgetReservationService
    participant B as 额度存储（AtomicLong / Redis）
    participant M as 模型调用

    T->>G: tryReserve(acme, req-N, 1000)
    G->>B: CAS 读余额并原子扣减
    alt 扣减成功（前 6 个）
        B-->>G: 余额 -1000
        G-->>T: Reservation 凭证
        T->>M: 发起模型调用（实际用量 600）
        M-->>T: 响应 + usage=600
        T->>G: commit(凭证, 600)
        G->>B: 退还 400（多退少补）
    else 余额不足（后 14 个）
        B-->>G: 剩余 < 1000
        G-->>T: Optional.empty（拒绝，不进模型调用）
    end
```

读图抓两个点：① **扣减在模型调用之前**——预占失败连模型都不碰，钱一分不花；② **commit 只做"差额调整"**——预占按最坏情况、结算按真实用量，两者之差退还，额度因此是流动的而不是一次扣死。

```java
// test/test117/S3HardGateMain.java —— 场景三：多租户预算硬闸，原子预占 + 多退少补 + fail-closed
package test.test117;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 场景三：预算硬闸的并发正确性——20 个请求同时打进来，预算只够 6 个，
 * 不做原子预占会"都查到有余额，然后一起放行"；做了预占则刚好放行 6 个。
 * 结算阶段按真实用量多退少补；配额服务不可用时 fail-closed（按耗尽处理）。
 */
public class S3HardGateMain {

    public static void main(String[] args) throws Exception {
        // 单租户日预算 6000 token；每个请求按最坏情况预占 1000（输入估算 + 输出上限）。
        // 预占按最坏情况算：只估输入的话，输出一超长就直接击穿预算
        BudgetReservationService reservations = new BudgetReservationService(6_000);
        int concurrentRequests = 20;

        // 用 CountDownLatch 把 20 个线程卡在同一起跑线——并发窗口越集中，"先查后扣"的穿透越容易复现
        // 用与请求数等量的线程池，保证 20 个请求真正同时冲进来——线程不够会把并发窗口拉长，穿透反而难复现
        ExecutorService pool = Executors.newFixedThreadPool(concurrentRequests);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger reserved = new AtomicInteger();
        AtomicInteger rejected = new AtomicInteger();
        // 只有预占成功的请求才有凭证；阶段二凭这些凭证结算，失败请求不留任何额度痕迹
        List<Reservation> granted = new ArrayList<>();
        List<String> rejectReasons = java.util.Collections.synchronizedList(new ArrayList<>());

        List<Future<?>> futures = new ArrayList<>();
        for (int n = 0; n < concurrentRequests; n++) {
            String requestId = "req-" + n;
            futures.add(pool.submit(() -> {
                start.await();                                        // 齐步走
                Optional<Reservation> r = reservations.tryReserve("acme", requestId, 1_000);
                if (r.isPresent()) {
                    reserved.incrementAndGet();
                    synchronized (granted) {
                        granted.add(r.get());                         // 先收集，结算放到第二阶段
                    }
                } else {
                    rejected.incrementAndGet();
                    rejectReasons.add(reservations.lastRejectReason());
                }
                return null;
            }));
        }
        // 发令后立刻等全部任务结束：结算必须等预占阶段全部完成，否则会出现"边扣边退"的时序噪声
        start.countDown();
        for (Future<?> f : futures) {
            f.get(10, TimeUnit.SECONDS);
        }
        pool.shutdown();                                              // 线程池用完即关，避免 demo 进程挂住

        System.out.println("== 阶段一：20 个请求并发预占（预算 6000，单请求预占 1000） ==");
        System.out.printf("预占成功=%d 拒绝=%d 剩余=%d%n", reserved.get(), rejected.get(), reservations.remaining());
        System.out.println("拒绝原因（全部同一条）=" + rejectReasons.get(0));

        // 阶段二：每个成功请求按真实用量 600 结算——预占 1000 退 400，多退少补。
        // 顺序上是"先全部预占、再统一结算"：真实系统里同样是预占先于调用、结算晚于返回
        System.out.println();
        System.out.println("== 阶段二：按真实用量 600 结算（多退少补） ==");
        granted.forEach(r -> reservations.commit(r, 600));
        System.out.printf("结算完成：6 × 600 = %d，剩余=%d%n", granted.size() * 600, reservations.remaining());

        // 阶段三：结算释放出的额度可以继续放行——证明预占不是"死锁额度"。
        // 预占-结算闭环的收益就在这里：额度是流动的，不是一次扣死后等日终清零
        System.out.println();
        System.out.println("== 阶段三：结算后再来一笔 1000 ==");
        Optional<Reservation> again = reservations.tryReserve("acme", "req-after-settle", 1_000);
        System.out.printf("预占结果=%s 剩余=%d%n", again.isPresent() ? "成功" : "拒绝", reservations.remaining());

        // 阶段四：配额服务不可用——fail-closed，无法证明还有预算时一律按耗尽处理。
        // 注意与限流器的 fail-open 相反：LLM 调用发出去 Token 就真花了，事后撤不回来
        System.out.println();
        System.out.println("== 阶段四：配额服务不可用（fail-closed） ==");
        reservations.setAvailable(false);
        Optional<Reservation> failClosed = reservations.tryReserve("acme", "req-fail-closed", 1_000);
        System.out.printf("预占结果=%s 原因=%s%n",
                failClosed.isPresent() ? "成功" : "拒绝", reservations.lastRejectReason());
    }

    /** 预占凭证：一份额度从"预占"到"结算/释放"全程带着它，防止重复结算 */
    record Reservation(String tenantId, String requestId, int reservedTokens) {
    }

    /** 纯内存版配额服务：生产把 AtomicLong 换成 Redis Lua 原子扣减，语义不变 */
    static class BudgetReservationService {

        // 剩余额度（生产 = Redis 里的租户余额）；AtomicLong 的 CAS 在这里就是"原子扣减"的最简替身
        private final AtomicLong remaining;
        private final Map<String, Reservation> open = new ConcurrentHashMap<>();  // 在途预占：requestId → 凭证
        private volatile boolean available = true;               // 配额存储可用性（模拟 Redis 不可达）
        private volatile String lastRejectReason = "";

        BudgetReservationService(long dailyBudget) {
            this.remaining = new AtomicLong(dailyBudget);
        }

        /**
         * 查余额与扣额度合成一个原子动作：CAS 循环保证并发下不会"都查到够，然后一起扣成负数"。
         * 返回 empty 表示拒绝——调用方据此 fail-closed，不再调用模型。
         */
        Optional<Reservation> tryReserve(String tenantId, String requestId, int estimate) {
            if (!available) {
                lastRejectReason = "预算服务不可用，按耗尽处理（fail-closed）";
                return Optional.empty();
            }
            while (true) {
                long current = remaining.get();
                if (current < estimate) {
                    lastRejectReason = "今日预算不足（剩余额度不够本次预占）";
                    return Optional.empty();
                }
                // CAS 成功才真正扣减；失败说明别的线程刚改过余额，重读再来
                if (remaining.compareAndSet(current, current - estimate)) {
                    Reservation reservation = new Reservation(tenantId, requestId, estimate);
                    open.put(requestId, reservation);            // 在途台账：崩溃恢复时据此释放
                    return Optional.of(reservation);
                }
            }
        }

        /** 结算：实际用量少于预占 → 退还差额；多于预占 → 补扣（这里 demo 只演示前一种） */
        void commit(Reservation reservation, int actualTokens) {
            if (open.remove(reservation.requestId()) == null) {
                return;                                          // 已被结算/释放过——幂等，防重复退款
            }
            remaining.addAndGet(reservation.reservedTokens() - actualTokens);
        }

        /** 失败释放：调用抛异常时额度必须原样退回，否则预算被永久吃掉
         *  （本 demo 没触发异常分支，但生产这条路径必须存在——它与 commit 的幂等语义成对） */
        void release(Reservation reservation) {
            if (open.remove(reservation.requestId()) != null) {
                remaining.addAndGet(reservation.reservedTokens());
            }
        }

        long remaining() {
            return remaining.get();
        }

        void setAvailable(boolean available) {
            this.available = available;
        }

        String lastRejectReason() {
            return lastRejectReason;
        }
    }
}
```

✅ **跑一下**：

```bash
mvn compile exec:java -Dexec.mainClass=test.test117.S3HardGateMain
```

预期输出（四个阶段：并发预占 / 结算 / 结算后放行 / fail-closed）：

```text
== 阶段一：20 个请求并发预占（预算 6000，单请求预占 1000） ==
预占成功=6 拒绝=14 剩余=0
拒绝原因（全部同一条）=今日预算不足（剩余额度不够本次预占）

== 阶段二：按真实用量 600 结算（多退少补） ==
结算完成：6 × 600 = 3600，剩余=2400

== 阶段三：结算后再来一笔 1000 ==
预占结果=成功 剩余=1400

== 阶段四：配额服务不可用（fail-closed） ==
预占结果=拒绝 原因=预算服务不可用，按耗尽处理（fail-closed）
```

读数四判据：① **成功数恰好 6**（6000 ÷ 1000），多一个就说明扣减不是原子的；② 结算后剩余 2400 = 6000 − 6×600，多退少补按真实用量收口；③ 结算释放的额度能被后续请求继续用（1400 = 2400 − 1000），证明预占不是"死锁额度"；④ 存储不可用时直接拒绝且原因明确——**fail-closed 是硬闸与限流器最本质的区别**（限流器 fail-open 保可用，硬闸 fail-closed 保成本）。**失败排查**：成功数大于 6 → 用了"先 get 再 set"而不是 CAS；报 `IllegalMonitorStateException` 之类 → 别在预占临界区里加锁做 I/O，真实系统把 CAS 换成 Redis Lua 或 `SETNX`。

**场景四：在线教育免费额度·软闸三档——"额度将尽时降级，不是断服"**

- **业务现场**：免费用户每月 10 万 Token，运营要求"用到 50% 提醒、80% 降档、100% 停止"，且降档时用户仍能正常提问。
- **痛点**：只有"允许/拒绝"两档的闸门，要么花超、要么在 80% 时就把用户挡在门外，体验断崖。
- **落点**：§4.2 软闸（预算不足时换便宜模型继续服务）与 §4.5 三档评估合并成一张决策表：档位决定"调不调、用哪个模型、允许生成多少"。判据里的边界一律取 **≥**——80% 正好触线就该降级。

```java
// test/test117/S4SoftGateMain.java —— 场景四：预算软闸，三档评估 + 降级模型 + 输出上限收紧
package test.test117;

import java.util.List;

/**
 * 场景四：软闸决策台——同一个预算链上，50% 提醒、80% 降级、100% 拒绝三档怎么落成一次具体决策。
 * 判据全部来自"已用/预算"比例，纯计算、可复现；生产把这份表接到配额服务的状态查询上即可。
 */
public class S4SoftGateMain {

    public static void main(String[] args) {
        // 五个租户刻意覆盖四档边界：30%（正常）、60%（过 50% 提醒线）、80%（正好触降级线）、90%、100%
        List<TenantUsage> tenants = List.of(
                new TenantUsage("acme", 30_000, 100_000),
                new TenantUsage("umbrella", 60_000, 100_000),
                new TenantUsage("globex", 90_000, 100_000),
                new TenantUsage("hooli", 80_000, 100_000),
                new TenantUsage("initech", 100_000, 100_000));

        System.out.println("== 软闸三档评估（50% 提醒 / 80% 降级 / 100% 拒绝） ==");
        System.out.printf("%-9s %-9s %-8s %-11s %-9s %s%n",
                "租户", "已用/预算", "使用率", "档位", "模型", "用户提示");
        // 逐租户评估：真实系统里这份快照来自配额服务，评估本身是纯函数——同样的输入永远同样的决策
        for (TenantUsage t : tenants) {
            DegradationResult r = evaluate(t);
            System.out.printf("%-9s %-9s %-8s %-11s %-9s %s%n",
                    t.tenantId(),
                    t.usedTokens() + "/" + t.budgetTokens(),
                    String.format("%.1f%%", t.usedTokens() * 100.0 / t.budgetTokens()),
                    r.tier(),
                    r.modelId() == null ? "(不调用)" : r.modelId(),
                    r.notice());
        }

        System.out.println();
        System.out.println("== 决策附带参数（降级时同时收紧输出上限） ==");
        for (TenantUsage t : tenants) {
            DegradationResult r = evaluate(t);
            System.out.printf("%-9s rejected=%s maxTokens=%d%n",
                    t.tenantId(), r.rejected(), r.maxTokens());
        }
    }

    /**
     * 三档评估：比例决定档位，档位决定"调不调、用哪个模型、允许生成多少"。
     * 注意边界取"≥"：80% 正好触线就该降级，只有 > 才会漏掉整整一个百分点的窗口。
     */
    static DegradationResult evaluate(TenantUsage usage) {
        double ratio = usage.usedTokens() / (double) usage.budgetTokens();
        if (ratio >= 1.0) {
            // 彻底超支：不再调用模型——硬闸语义，花出去的钱收不回来
            return new DegradationResult("EXCEEDED", null, 0, true,
                    "今日 AI 额度已用完，请明天再试或升级套餐");
        }
        if (ratio >= 0.8) {
            // 接近上限：换便宜模型 + 收紧输出上限（输出 Token 单价通常是输入的数倍到数十倍）
            // 两个动作叠加才有效：只换模型不收输出，长回答照样能把额度烧穿
            return new DegradationResult("WARNING", "gpt-4o-mini", 512, false,
                    "响应质量可能因预算管控略有降低");
        }
        if (ratio >= 0.5) {
            // 过半：不降级，只提醒——留出运营介入（提额/通知客户）的窗口
            return new DegradationResult("NORMAL", "gpt-4o", 4096, false,
                    String.format("预算已使用 %.1f%%，请注意", ratio * 100));
        }
        return new DegradationResult("NORMAL", "gpt-4o", 4096, false, "-");
    }

    /** 租户用量快照：生产里来自配额服务（Redis/DB），demo 直接给静态值 */
    record TenantUsage(String tenantId, long usedTokens, long budgetTokens) {
    }

    /** 决策结果：档位 + 模型（null=不调用）+ 输出上限 + 是否拒绝 + 给用户看的提示
     *  拒绝与降级都走"正常返回"而不是抛异常——调用方据此组装响应，SSE 也能优雅收尾 */
    record DegradationResult(String tier, String modelId, int maxTokens,
                             boolean rejected, String notice) {
    }
}
```

✅ **跑一下**：

```bash
mvn compile exec:java -Dexec.mainClass=test.test117.S4SoftGateMain
```

预期输出（五租户覆盖四档边界 + 决策附带参数）：

```text
== 软闸三档评估（50% 提醒 / 80% 降级 / 100% 拒绝） ==
租户        已用/预算     使用率      档位          模型        用户提示
acme      30000/100000 30.0%    NORMAL      gpt-4o    -
umbrella  60000/100000 60.0%    NORMAL      gpt-4o    预算已使用 60.0%，请注意
globex    90000/100000 90.0%    WARNING     gpt-4o-mini 响应质量可能因预算管控略有降低
hooli     80000/100000 80.0%    WARNING     gpt-4o-mini 响应质量可能因预算管控略有降低
initech   100000/100000 100.0%   EXCEEDED    (不调用)     今日 AI 额度已用完，请明天再试或升级套餐

== 决策附带参数（降级时同时收紧输出上限） ==
acme      rejected=false maxTokens=4096
umbrella  rejected=false maxTokens=4096
globex    rejected=false maxTokens=512
hooli     rejected=false maxTokens=512
initech   rejected=true maxTokens=0
```

读数三判据：① **60% 仍是 NORMAL 但带提醒**——50% 线不改变行为、只触发运营动作（提额/通知），这是"提醒"与"降级"的分工；② **80% 的 hooli 与 90% 的 globex 同为 WARNING**——边界取 ≥，正好 80% 就降档，不会漏掉一个百分点；③ 降档同时把 `maxTokens` 从 4096 收到 512，**模型与输出上限两个动作叠加**才真正省钱（输出单价是输入的数倍）。**失败排查**：80% 仍是 NORMAL → 判据写成了 `>`；降级后成本没降 → 只换了模型没收紧输出，长回答照样烧。

**场景五：电商大促值班·基线偏离检测——"今天这个数正常吗"**

- **业务现场**：大促期间成本每天都在动，值班同学需要的不是"还剩多少预算"，而是"此刻的曲线是不是出事了"。
- **痛点**：固定阈值（50%/80%/100%）回答不了"今天这个数正常吗"；而单纯的同比在缓慢漂移面前完全失效——每周涨 10%，直到月底撞线才发现。
- **落点**：§4.4 的 EWMA 基线 + z-score：拿 **t-1 时刻的基线**给 t 时刻的样本打分，3σ 通知、5σ 止损。demo 喂一条 10 个窗口的成本序列，第 6 个窗口是 4 倍突刺。

> **实证修正（本篇 §4.4 原代码的判分顺序缺陷）**：原实现是"先更新基线、再算 z"。这会让**异常样本自己把基线和方差拉大**——5 个窗口稳定在 100、第 6 个窗口冲到 400 时，更新后的均值已是 160、标准差 120，z 只有 2.0，**恰好放过它要抓的那次突刺**（/tmp 实跑取证）。正确顺序是：先用旧基线算 z、再更新基线——这是异常检测的标准姿势（拿 t-1 的模型判 t 的样本），§4.4 已按此修正。

```java
// test/test117/S5AnomalyMain.java —— 场景五：成本异常检测，EWMA 基线 + z-score 偏离
package test.test117;

/**
 * 场景五：从"固定阈值"升级到"和它自己的历史比"——同样花 400 美元，
 * 对一条长期 100 的基线是 5σ 事故，对新租户的第一天只是正常水位。
 * 本 demo 喂一条 10 个统计窗口的成本序列（单位：美元），逐窗口打印基线、z 值与异常等级。
 */
public class S5AnomalyMain {

    public static void main(String[] args) {
        // alpha=0.2 的平滑强度 ≈ 3 个窗口的半衰期；warmup=5 表示前 5 个窗口只建基线、不判定
        CostAnomalyDetector detector = new CostAnomalyDetector(0.2, 5);

        // 前五个窗口是平稳水位 100；第六个窗口突刺到 400；随后回落并缓慢抬升（模拟 Prompt 每周变长的漂移）
        double[] windowCosts = {100, 100, 100, 100, 100, 400, 120, 130, 150, 190};

        System.out.println("== 成本异常检测（EWMA 基线，单位=美元/窗口） ==");
        System.out.printf("%-6s %-10s %-10s %-8s %s%n", "窗口", "成本", "基线", "z", "等级");
        for (int i = 0; i < windowCosts.length; i++) {
            CostAnomalyDetector.Severity severity = detector.observe(windowCosts[i]);
            System.out.printf("%-6d %-10.1f %-10.2f %-8.2f %s%n",
                    i + 1, windowCosts[i], detector.baseline(), detector.lastZ(), severity);
        }

        System.out.println();
        System.out.println("判读：z>=3 进入 WARN（通知负责人并做租户下钻），z>=5 进入 CRITICAL（先限流/硬闸再排查）");
    }

    /**
     * 成本异常检测器：纯 JDK 实现，无外部依赖。
     * 基线不是"一条固定线"，而是随每窗口成本缓慢移动的指数加权均值——所以它能捕捉"缓慢漂移"。
     */
    static class CostAnomalyDetector {

        enum Severity { NORMAL, WARN, CRITICAL }

        private final double alpha;          // 平滑系数：0.2 ≈ 3 个窗口的半衰期（ln0.5 / ln0.8）
        private final int warmupWindows;     // 冷启动窗口数：样本不足时不判定，避免开局误报
        private double mean;                 // EWMA 基线：近期成本的"正常水位"
        private double variance;             // EWMA 方差：把偏差标准化成 z-score
        private int samples;
        private double lastZ;                // 最近一次判定的 z 值：demo 打印用，生产写入告警事件
        private double lastBaseline;         // 本次打分所用的基线（更新前的值）——打印用，保持"基线 vs z"自洽

        CostAnomalyDetector(double alpha, int warmupWindows) {
            this.alpha = alpha;
            this.warmupWindows = warmupWindows;
        }

        /** 输入一个统计窗口的成本（如每小时/每天），返回异常等级 */
        Severity observe(double windowCost) {
            if (samples == 0) {
                // 第一个样本直接定初值：没有历史时任何"偏离"都无从谈起
                mean = windowCost;
                variance = 0;
                samples = 1;
                lastZ = 0;
                lastBaseline = mean;
                return Severity.NORMAL;
            }
            // 先用"更新前的基线"打分——异常检测的标准姿势：拿 t-1 时刻的模型判 t 时刻的样本。
            // 若先更新再打分，本次异常会把基线和方差一起拉大，z 被自己稀释（5 倍突刺也只能算出 2σ）。
            lastBaseline = mean;
            double std = Math.sqrt(variance);
            // 方差为 0（成本的完全平稳期）时 z 无定义：用 99/0 两档代替，避免除零
            double z = std < 1e-9 ? (windowCost > mean ? 99 : 0) : (windowCost - mean) / std;
            lastZ = z;

            // 打分之后再更新基线：异常样本照常进模型（否则基线永远追不上新常态）
            double diff = windowCost - mean;
            mean += alpha * diff;                                        // 基线向本次成本移动（缓慢跟随）
            variance = (1 - alpha) * (variance + alpha * diff * diff);   // 方差的 EWMA 更新
            samples++;
            if (samples < warmupWindows || mean <= 0) {
                lastZ = 0;
                return Severity.NORMAL;                                  // 冷启动期只建基线、不报警
            }
            if (z >= 5) {
                return Severity.CRITICAL;   // 5σ：先限流/硬闸止损，再排查
            }
            if (z >= 3) {
                return Severity.WARN;       // 3σ：通知负责人并启动"租户→模型/工具"四维下钻
            }
            return Severity.NORMAL;
        }

        /** 本次打分所用的基线（更新前的 EWMA 均值） */
        double baseline() {
            return lastBaseline;
        }

        double lastZ() {
            return lastZ;
        }
    }
}
```

✅ **跑一下**：

```bash
mvn compile exec:java -Dexec.mainClass=test.test117.S5AnomalyMain
```

预期输出（10 个窗口逐一打分，基线列为打分时使用的旧值）：

```text
== 成本异常检测（EWMA 基线，单位=美元/窗口） ==
窗口     成本         基线         z        等级
1      100.0      100.00     0.00     NORMAL
2      100.0      100.00     0.00     NORMAL
3      100.0      100.00     0.00     NORMAL
4      100.0      100.00     0.00     NORMAL
5      100.0      100.00     0.00     NORMAL
6      400.0      100.00     99.00    CRITICAL
7      120.0      160.00     -0.33    NORMAL
8      130.0      152.00     -0.20    NORMAL
9      150.0      147.60     0.02     NORMAL
10     190.0      148.08     0.48     NORMAL

判读：z>=3 进入 WARN（通知负责人并做租户下钻），z>=5 进入 CRITICAL（先限流/硬闸再排查）
```

读数三判据：① 窗口 6 的 400 美元在旧基线 100 上被判 **CRITICAL**——同样的绝对金额，在平稳基线上是事故，在新租户第一天只是水位；② 窗口 7 回落 120 却算出 **负 z**，说明基线已被突刺抬高到 160（方差也被撑大）——这就是正文说的"极端突刺会污染基线"；③ 窗口 8~10 缓慢抬升未被判异常，**此时真正的风险是漂移而不是突刺**，生产上要靠"连续 2 个窗口超阈"+已知事件打标重置基线来兜。**失败排查**：突刺没报 → 先检查是不是把基线更新写在了打分前面（本篇修正的那处）；方差为 0 时 z 输出 99 → 这是"完全平稳期任何偏离都算极端"的兜底，属预期行为。

**场景六：跨境电商/律所·降本核算台——"路由能省多少、缓存能省多少"**

- **业务现场**：供应商要涨价，业务方问"换便宜模型能省多少、质量差多少"；知识库团队问"缓存到底值不值得做"。
- **痛点**：没有统一口径的估算，降本要么停留在"感觉便宜了"，要么被一句"会不会影响质量"顶回来。
- **落点**：§5.3 的成本效益分析 + §6.2 的 Prompt Caching 计价规则，合成一张可审计的对照表：同一批请求（月 100 万次、平均输入 1200 / 输出 400）在四种模型分布下的成本，以及长系统提示开启缓存前后的差额。

```java
// test/test117/S6SavingsMain.java —— 场景六：降本核算台，模型路由分布 vs Prompt 缓存折扣
package test.test117;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * 场景六：把"路由能省多少 / 缓存能省多少"算成一张可审计的账单——
 * 财务不接受"感觉便宜了"，只接受"同样 100 万次请求，从 $7000 降到 $1036"。
 * 纯计算场景：单价表 + 调用分布进，成本对照表出。
 */
public class S6SavingsMain {

    private static final BigDecimal MILLION = BigDecimal.valueOf(1_000_000);
    // 三个口径常量固定下来，换业务量只改这里——成本核算最怕"每次算法不同"
    private static final long REQUESTS = 1_000_000L;      // 月请求量：100 万次
    private static final long AVG_INPUT = 1_200L;         // 平均输入 Token/次
    private static final long AVG_OUTPUT = 400L;          // 平均输出 Token/次

    public static void main(String[] args) {
        // A 段回答"路由能省多少"：同一批请求，换不同模型分布，成本差多少倍
        System.out.println("== A. 模型路由降本（月 100 万次，平均输入 1200 / 输出 400 Token） ==");
        System.out.println("策略 | 单次成本 | 月成本 | 相对全 gpt-4o");

        // 先算三条"纯策略"的单次成本，路由策略再由它们按流量占比加权得到
        BigDecimal perGpt4o = cost("gpt-4o", AVG_INPUT, AVG_OUTPUT);
        BigDecimal perMini = cost("gpt-4o-mini", AVG_INPUT, AVG_OUTPUT);
        BigDecimal perDeepseek = cost("deepseek-chat", AVG_INPUT, AVG_OUTPUT);

        // 智能路由：60% 简单请求走 mini、30% 中等走 deepseek、10% 复杂请求才上 gpt-4o
        BigDecimal perRouted = perMini.multiply(new BigDecimal("0.60"))
                .add(perDeepseek.multiply(new BigDecimal("0.30")))
                .add(perGpt4o.multiply(new BigDecimal("0.10")))
                .setScale(6, RoundingMode.HALF_UP);            // 加权后统一到 6 位，和单价表的精度对齐

        printRow("全部用 gpt-4o（不路由）", perGpt4o, perGpt4o);
        printRow("全部用 gpt-4o-mini（质量兜不住）", perMini, perGpt4o);
        printRow("全部用 deepseek-chat", perDeepseek, perGpt4o);
        printRow("智能路由（60% mini / 30% deepseek / 10% gpt-4o）", perRouted, perGpt4o);

        // 节省比例 = 1 - 路由成本 / 全大模型成本；用 4 位小数再乘 100，避免 double 舍入带来的 0.1% 抖动
        BigDecimal saveRate = BigDecimal.ONE
                .subtract(perRouted.divide(perGpt4o, 4, RoundingMode.HALF_UP))
                .multiply(BigDecimal.valueOf(100));
        System.out.printf("%n结论：路由后成本 = 全大模型的 %.1f%%，省下 %.1f%%%n",
                perRouted.divide(perGpt4o, 4, RoundingMode.HALF_UP).multiply(BigDecimal.valueOf(100)).doubleValue(),
                saveRate.doubleValue());

        // B 段回答"缓存能省多少"：输入侧命中缓存的部分按 1/10 计价，输出侧不受影响
        System.out.println();
        System.out.println("== B. Prompt 缓存折扣（claude-sonnet-4，月 10 万次，每次输入 12000 其中 9600 命中缓存） ==");
        long calls = 100_000L;
        long inputTokens = 12_000L;
        // 命中缓存的前缀（System Prompt + 知识库）：占比 80% 是长系统提示场景的典型值
        long cachedTokens = 9_600L;
        long freshTokens = inputTokens - cachedTokens;
        long outputTokens = 400L;

        BigDecimal sonnetIn = new BigDecimal("3.00");
        BigDecimal sonnetOut = new BigDecimal("15.00");
        // 缓存读取按 1/10 单价计费——这是供应商侧的定价规则，业务侧要做的是"让前缀稳定、提高命中率"
        BigDecimal cacheReadPrice = sonnetIn.multiply(new BigDecimal("0.10"));

        // 两种算法只差"输入侧怎么计价"：输出侧完全相同——这也是排查缓存收益时要盯输入的原因
        BigDecimal noCachePerCall = tokenCost(inputTokens, sonnetIn)
                .add(tokenCost(outputTokens, sonnetOut));
        BigDecimal cachePerCall = tokenCost(cachedTokens, cacheReadPrice)
                .add(tokenCost(freshTokens, sonnetIn))
                .add(tokenCost(outputTokens, sonnetOut));

        System.out.printf("无缓存：单次 $%s → 月 $%s%n",
                noCachePerCall.toPlainString(), scale2(noCachePerCall, calls).toPlainString());
        System.out.printf("有缓存：单次 $%s → 月 $%s%n",
                cachePerCall.toPlainString(), scale2(cachePerCall, calls).toPlainString());
        BigDecimal monthlySave = scale2(noCachePerCall, calls).subtract(scale2(cachePerCall, calls));
        BigDecimal savePct = monthlySave
                .divide(scale2(noCachePerCall, calls), 4, RoundingMode.HALF_UP)
                .multiply(BigDecimal.valueOf(100));
        System.out.printf("节省：$%s（%.1f%%）%n", monthlySave.toPlainString(), savePct.doubleValue());
    }

    /** 打印一行策略对照：单次成本、按月放大、占全大模型成本的百分比
     *  月度金额保留 2 位（财务口径的分），单次成本保留 6 位（单价表的精度） */
    private static void printRow(String name, BigDecimal perCall, BigDecimal baselinePerCall) {
        BigDecimal monthly = perCall.multiply(BigDecimal.valueOf(REQUESTS)).setScale(2, RoundingMode.HALF_UP);
        BigDecimal pct = perCall.divide(baselinePerCall, 4, RoundingMode.HALF_UP)
                .multiply(BigDecimal.valueOf(100));
        System.out.printf("%s | $%s | $%s | %.1f%%%n",
                name, perCall.toPlainString(), monthly.toPlainString(), pct.doubleValue());
    }

    /** 单次调用成本 = 输入成本 + 输出成本；单价单位是"每百万 Token 美元" */
    private static BigDecimal cost(String modelId, long inputTokens, long outputTokens) {
        Pricing p = switch (modelId) {
            case "gpt-4o" -> new Pricing(new BigDecimal("2.50"), new BigDecimal("10.00"));
            case "gpt-4o-mini" -> new Pricing(new BigDecimal("0.15"), new BigDecimal("0.60"));
            case "deepseek-chat" -> new Pricing(new BigDecimal("0.14"), new BigDecimal("0.28"));
            default -> new Pricing(BigDecimal.ONE, BigDecimal.valueOf(2));
        };
        return tokenCost(inputTokens, p.inputPerMillion())
                .add(tokenCost(outputTokens, p.outputPerMillion()));
    }

    /** Token 数 × 单价 ÷ 100 万，保留 6 位小数——先除后加会放大舍入误差，这里逐项保留再相加 */
    /** 单价表统一走这个函数：所有策略的计价口径完全相同，数字才具有可比性 */
    private static BigDecimal tokenCost(long tokens, BigDecimal pricePerMillion) {
        return BigDecimal.valueOf(tokens)
                .multiply(pricePerMillion)
                .divide(MILLION, 6, RoundingMode.HALF_UP);
    }

    /** 单次成本 × 调用次数，按月保留 2 位（财务口径的分） */
    private static BigDecimal scale2(BigDecimal perCall, long calls) {
        return perCall.multiply(BigDecimal.valueOf(calls)).setScale(2, RoundingMode.HALF_UP);
    }

    /** 单价对：输入与输出各一档——只存一个"平均单价"会在输入输出比例变化时失真 */
    record Pricing(BigDecimal inputPerMillion, BigDecimal outputPerMillion) {
    }
}
```

✅ **跑一下**：

```bash
mvn compile exec:java -Dexec.mainClass=test.test117.S6SavingsMain
```

预期输出（路由四档对照 + 缓存前后对照）：

```text
== A. 模型路由降本（月 100 万次，平均输入 1200 / 输出 400 Token） ==
策略 | 单次成本 | 月成本 | 相对全 gpt-4o
全部用 gpt-4o（不路由） | $0.007000 | $7000.00 | 100.0%
全部用 gpt-4o-mini（质量兜不住） | $0.000420 | $420.00 | 6.0%
全部用 deepseek-chat | $0.000280 | $280.00 | 4.0%
智能路由（60% mini / 30% deepseek / 10% gpt-4o） | $0.001036 | $1036.00 | 14.8%

结论：路由后成本 = 全大模型的 14.8%，省下 85.2%

== B. Prompt 缓存折扣（claude-sonnet-4，月 10 万次，每次输入 12000 其中 9600 命中缓存） ==
无缓存：单次 $0.042000 → 月 $4200.00
有缓存：单次 $0.016080 → 月 $1608.00
节省：$2592.00（61.7%）
```

读数三判据：① 路由成本 = 60%×mini + 30%×deepseek + 10%×gpt-4o = **全大模型的 14.8%**，但质量不是 14.8%——因为 90% 的流量本来就只需要小模型，这条要靠 §5.3 的满意度列一起评估，不能只看钱；② "全用 mini" 只要 6% 成本，**但它是错误答案**——对照表的用途正是把"便宜但不可用"和"贵一点但兜得住"摆在一起；③ 缓存把单次输入成本从 0.036 压到 0.01008（9600 Token 按 1/10 计价），**输出成本一分没省**——所以缓存的收益只跟"前缀有多长、命中率有多高"有关。**失败排查**：数字和这里不同 → 单价表被改过（生产单价放配置中心，不硬编码）；缓存收益算成 90% → 只把命中部分乘了 1/10、漏算了未命中的部分。

❓ **一问自查**：场景三的硬闸为什么必须先预占再调用、而且预占要按"输入估算 + 输出上限"算最坏情况？如果先调用后扣费，并发下会发生什么？fail-open 与 fail-closed 在这里为什么不能选前者？


> **融合子节读法**：下面三个子节把 06 夹（RedisReactive 技术）03 篇的知识按本篇的成本治理视角融进来——一个「Redis 融合底座」是教学深度知识块（是什么/机制与 API 规格/坑与边界，规格全部照 06 夹 spring-data-redis 4.1.0 javap 实证基线转写），两个「融合重点场景」是行业现场 + 可照抄的自包含 demo（test200 / test201）。06 夹不再单独学：这里的覆盖口径是知识点一个不少；要追原始展开（更多场景、更多结构）按各处深读锚点进 06 夹对应篇。

### Redis 融合底座（源：教程 06 夹 03-Bitmap与HyperLogLog与GEO）：成本账本的省内存结构——打点、独立用户、边界

**是什么、解决什么**：成本治理的一切报表（§3 归因台账聚合出账单、§7 成本仪表盘的卡片）落到底层存储都要回答三个计数问题——**谁今天调用过**（逐人布尔）、**多少独立付费用户**（只要量级）、**这些数字占多少内存**（账本自身的成本）。06 夹 03 篇给的三种"省内存的极端选择"正好各接一岗：**调用打点 → Bitmap（省到 bit）、独立用户 → HyperLogLog（恒定内存换误差）、位置检索 → GEO（本篇把它当"什么时候不用"的边界教材）**。系统学全三种 → [教程 06-RedisReactive技术/03-Bitmap与HyperLogLog与GEO]。

**三种省内存的极端选择**（照 06 夹 §1 转写）——三个常见需求，第一个直觉方案都不约而同地错：

| 需求 | 直觉方案 | 为什么错 |
|------|---------|---------|
| "记录每个用户今天有没有调用过" | Set 存用户 ID 集合 | 1 亿用户 × 平均 20 字节 ID ≈ 数 GB；布尔信息 1 bit 就够——Set 用百倍内存存了冗余 |
| "统计今天有多少独立付费用户" | Set 收集全部再 SCARD | 只要**数量**不要名单——全量收集就是浪费 |
| "找到离用户最近的边缘节点" | 自己算经纬度距离 | 半径检索/距离排序让 Redis 用 geohash 做，自己算每次都是 O(N) 全扫 |

三者分别对应 **Bitmap（省到 bit）、HyperLogLog（恒定内存换误差）、GEO（位置编码进有序集合）**。共同特点：**用精度或灵活性换内存/速度**——选它们之前先问：我到底需要多准？

**Bitmap：调用打点账（bit 级的布尔阵列）**。一个 key 之下是**可按偏移量寻址的 bit 阵列**：key = 维度（某一天），offset = 对象编号（用户 ID），值 0/1——1 亿用户的一天 ≈ 12MB。**offset 必须是紧凑数字 ID**：拿 UUID 当 offset 是本结构最常见的误用（内存与最大 offset 成正比，坑②见下）；反过来"某人累计签到了多少天"就把方向反过来（key = 用户、offset = 天数），3650 天也才 456 字节/用户——选方向看问题的主语是"某天谁"还是"某人累计"。[教程 06-RedisReactive技术/03-Bitmap与HyperLogLog与GEO §2]

| 方法（`ReactiveValueOperations`） | 返回类型 | 语义与边界 |
|---|---|---|
| `setBit(K, long offset, boolean)` | `Mono<Boolean>` | **返回"旧值"**——业务语义直接写在返回值里：旧值 false = 这个位原来是 0 = **本次是首次**（判首次要取反！）；旧值 true = 今天已打过。一次调用同时完成"写入"与"是否首次"，没有"先 get 再 set"的并发竞态 |
| `getBit(K, long offset)` | `Mono<Boolean>` | 读指定位（逐人判定） |
| `bitField(K, BitFieldSubCommands)` | `Mono<List<Long>>` | **例外**：BITFIELD 在模板层直用、无需逃生口（bitCount / bitPos 才不在模板层） |

**bitCount 与逃生口：响应式覆盖不全时的标准姿势**。统计"今天多少人调用过"需要 `BITCOUNT`，但 javap 实证**模板层没有它**——命令在底座 `ReactiveStringCommands` 上（`bitCount(ByteBuffer)` 全键计数 / `bitCount(ByteBuffer, long, long)` 字节区间计数；`bitPos(ByteBuffer, boolean, Range<Long>)` 同在底座）。从模板到底座的桥是逃生口（javap 实证）：`execute(ReactiveRedisCallback)` → 回调接口 `doInRedis(ReactiveRedisConnection)` 拿到底座连接直编响应式链；execute 返回 `Flux<T>`，单值命令取 `.next()` 即结果。判断顺序：**先查模板 → 没有 → 查底座 commands 接口 → execute 包起来**——底座同样返回 Mono/Flux，响应式纪律一条不破。key 序列化走模板自己的口径：`redis.getSerializationContext().getKeySerializationPair().write(key)`——网上常见写法 `getStringSerializer().serialize(key)` **在响应式模板上编译不过**（那是同步版 `RedisTemplate` 的方法，响应式模板上没有）。[教程 06-RedisReactive技术/03-Bitmap与HyperLogLog与GEO §2.2]

**HyperLogLog：独立付费用户账（恒定内存换一个带误差的计数）**。HLL 回答"**来过多少个不同的东西**"——只要数量，不要名单：不管 add 一万还是一亿个元素，单个 key 恒定约 12KB（官方口径的密集编码档；本仓 Redis 8.8 实测：3 人时 112 字节〔稀疏编码，小基数更省〕、2000 人起进入 14376 字节的恒定档、2 万人仍不变——"恒定"的精确含义是**进入密集编码后不再随基数增长**）；代价是结果为**估算值**（官方口径标准误差约 0.81%）且**永远取不回成员**。[教程 06-RedisReactive技术/03-Bitmap与HyperLogLog与GEO §3]

| 方法（`ReactiveHyperLogLogOperations`） | 返回类型 | 语义与边界 |
|---|---|---|
| `add(K, V...)` | `Mono<Long>` | PFADD；可变参一次登记一批。**返回 0/1 = "本次是否改动了内部寄存器"**（协议语义），不是新增个数——新元素撞进已占寄存器时也返回 0，**不能当"是否首次"的精确判据**（那是 Bitmap/Set 的岗位） |
| `size(K...)` | `Mono<Long>` | PFCOUNT 估算基数；**多 key = 现场合并**（on-the-fly：当场把多把 HLL 合成临时的再数，结果不落盘不缓存，官方明说别滥用——高峰期别每请求都跨大量 key 合并） |
| `union(K destKey, K... src)` | `Mono<Boolean>` | PFMERGE 落盘：合并结果写进 destKey，**之后复读不再付合并成本**；会覆盖 destKey 旧值（同一周报 key 反复 union 只留最后一次）；值拷贝非引用（删源日 key 不影响落盘 key） |

**选型分叉：HLL 还是 Set？**（照 06 夹 §3.2）——Set 拿**精确基数 + 完整名单**（SISMEMBER 精确判定），内存与成员数成正比；HLL 拿**估算基数（±0.81%）**，恒定内存，拿不到成员、判不了"某人来过吗"。一句话：**报表用 HLL，名单用 Set，防重用 Bitmap**——三种"去重"各有岗位。

**GEO：位置存取与半径检索（底层是有序集合）——本篇的边界教材**。GEO 把**经纬度编码成 52 bit 分数**塞进有序集合：member 是资源标识、score 是 geohash 位置——天然继承 ZSet 的 member 唯一（重复 add = 更新位置），并解锁按距离检索。它在本篇的岗位是"什么时候不用"的边界教材：**成本账本没有位置维度**——调用打点、独立计数、预算闸门都不是空间问题，硬往里塞 GEO 就是把位置检索当锤子敲所有钉子；GEO 真正上岗的地方是 06 夹说的**边缘推理节点就近调度**（推理请求路由到最近的 GPU 节点，把"门店"换回"节点"）。三条规格先立此存照，真要用时再深读：① `Point(经度, 纬度)`——与地理习惯（纬度,经度）相反，写反了检索结果会漂到海里；② 参考点 `GeoReference.fromCoordinate(Point)` / `fromCoordinate(lon, lat)` / `fromMember(T)`——**没有 fromPoint**（javap 实证）；③ 距离与排序**都要显式要**：`search` 不带 args 的重载不发 WITHDIST，`GeoResult.getDistance()` 恒为 0、顺序不按距离（实测复现）——就近检索的标准形态 = `GeoSearchCommandArgs.newGeoSearchArgs().includeDistance().sortAscending()`（+ `limit(n)` 在 Redis 端裁剪）；半径单位常量在**枚举 `Metrics`** 上（`Metrics.KILOMETERS`——接口 `Metric` 没有常量，写 `Metric.KILOMETERS` 编不过）。[教程 06-RedisReactive技术/03-Bitmap与HyperLogLog与GEO §4]

**三种结构选型速查**（照 06 夹 §5 转写，成本语境）：

| 你要回答的问题 | 结构 | 为什么不是别的 |
|---------------|------|---------------|
| "某用户某天**做没做**调用"（逐人判定） | Bitmap | Set 能答但内存 ×100；HLL 答不了（无成员） |
| "今天**多少人**调用过"（精确总量） | Bitmap `bitCount`（逃生口） | Set 的 SCARD 同样对但内存贵 |
| "大概**多少不同的付费用户**来过"（只要量级） | HyperLogLog | 恒定内存对上亿量级；Set/Bitmap 做不到恒定内存 |
| "这些天**合起来**大概多少人" | HLL `size(多 key)` | 跨 key 并集是 HLL 招牌；Set 合并要 SUNIONSTORE 落盘大 key |
| "找**附近的**边缘节点/网点" | GEO | 位置检索是本职；自己编码 geohash 等于重造它 |

**共同的边界**：三者都是"取向极端"的结构——Bitmap 只存布尔、HLL 只有量级、GEO 只有二维位置。需求往"要名单/要精确/要多维"移半步，就回 06 夹 02 篇基础结构（本夹 07 篇融合子节有五种结构全表）。

**适用与不适用**（照 06 夹 §6）：**适用**——布尔打点（签到/活跃/已读/调用打点/风控标记）、量级报表（UV/独立会话数）、位置检索（就近/半径圈选）——一切"**要内存极致**且**能接受精度取向**"的计数与检索。**不适用**——要成员名单（回 Set）、要精确报表值（回 Set）、三维以上或室内定位（GEO 只有经纬度）、按位反查成员列表（Bitmap 反查要遍历位，等价全量扫——那是 Set 的活）。**生产态提示**：日 key 补 `expire`（报表要留 90 天就配 90 天，防冷 key 堆积）；用户 ID 稀疏先做号段映射；HLL 上报表前与业务约定"估算值"口径，**计费/审计禁用**。

**新手第一坑 ×3（官方命令口径逐条实证）**（照 06 夹 §10 转写；Redis 语义证据 = 官方命令文档，Java 签名证据 = 本地 spring-data-redis 4.1.0 jar javap）：

- **坑① 把 HLL 的 0.81% 当"精度问题"忽略——计费/对账用它就是事故**。官方 [PFCOUNT 文档](https://redis.io/docs/latest/commands/pfcount/)原话：结果 **not exact**, approximated with a standard error of **0.81%**。量化账：日活 100 万的报表，0.81% ≈ **±8100 的波动带**——UV 看板里它是"恒定内存换来的合理代价"，**计费、配额、对账、审计里它就是 8100 笔说不清的账**。判据一句话：**这个数字错 1%，会有人来找你吗？**会——就别用 HLL（回 Set 精确数，或 Bitmap + bitCount 精确总量）。这与本篇 §4.3 硬闸"按真实用量结算"直接互锁：预占/结算口径一律精确计数，估算结构只能进看板。两条更隐蔽的官方口径顺带收进认知：**PFCOUNT 技术上是写命令**（会把上次算出的基数缓存进结构尾部 8 字节——只读副本路由、审计"谁动了数据"要心里有数）；**多 key PFCOUNT 是现场合并**（结果不缓存、官方明说 should not be abused——高频复读的周报走 `union` 落盘，别在高峰期每请求都跨三天合并）。类比：HLL 像商场门口的**人流感应器**——"今天大概进来 3.2 万人"它说得很好；但你要按人头发赠品，它既数不准也认不出人。
- **坑② SETBIT 的 offset 是"位"不是字节——内存账差 8 倍，上限 512MB**。官方 SETBIT 文档把单位与上限一次说死：offset 上限 2^32 位（**bitmap 最大 512MB**）。内存账示范：offset 10000001 位 = ⌈10000001 ÷ 8⌉ = 1250001 字节 ≈ 1.2MB——把位当字节会算成 10MB，高估 8 倍。本仓实测给了更直观的一眼账：给一个"只服务了一个用户"的日 key 在 offset 10000001 打一个位，MEMORY USAGE 立刻从 576 字节顶到 **2621504 字节**——**内存随最大 offset 走，不随打点人数走**（大 ID 直接当 offset = 变相踩这条红线，ID 稀疏先做号段映射）。官方分配警示：对空 key 一上来 SETBIT 末位，Redis 要**一次性分配全部中间内存**，可能阻塞服务器一段时间（首次分配后同 key 不再有此开销）。单位还会**翻面**：BITCOUNT 的 `start end` 区间默认是**字节**索引（Redis 7.0 起才有 `BIT` 修饰符切到位索引）——同一族命令，SETBIT 按位、BITCOUNT 默认按字节。类比：位偏移像**酒店的床位号**——offset 是"第 N 个床位"，一个房间（字节）住 8 个床位（位）；把床位号当房间号报预算，数字直接错 8 倍。
- **坑③ GEO 半径检索默认不排序、不带距离——"就近"要自己组合出来**。官方 GEORADIUS 文档原话：默认返回 **unsorted** items（GEOSEARCH 是它的后继命令，排序语义继承）。把默认顺序当业务语义 = 在赌实现细节，"就近"必须显式组合：

| 你要的语义 | Redis 命令组合 | spring-data-redis 侧 |
|---|---|---|
| 附近 N 家，由近到远 | `ASC` + `COUNT n`（不加 ANY）+ `WITHDIST` | `sortAscending()` + `limit(n)` + `includeDistance()` |
| 只要最近的 1 家 | `ASC COUNT 1` | `sortAscending().limit(1)` |
| 矩形圈选（不排序） | `BYBOX 宽 高 单位`（轴对齐矩形，与圆形半径互斥二选一） | `search(key, ref, BoundingBox[, args])` 重载 |

三个细节补齐认知：`COUNT n ANY` 快但官方明说结果可能乱序——要就近排序就别加 ANY；不带任何 `WITH*` 只回**成员名**（"getDistance() 恒 0"的命令层根源就在这）；`BYBOX` 是边与经纬线平行的矩形圈选。类比：不带 ASC 的 GEOSEARCH 像把**整本通讯录复印给你**——人都在里面，谁离你最近要自己挨个看。

**一句话选型速查（含不适用列）**（照 06 夹 §11 明细表转写）——深一层的选型还要答"**什么情况下它不适用、退回哪**"：红线在选型时划掉，比上线后返工便宜：

| 场景一句话 | 选 | 一句话理由 | 不适用/红线 | 退回到 |
|---|---|---|---|---|
| 计数去重，只要量级（UV/独立付费用户/独立会话） | HLL | 恒定内存对任意量级 | **计费/对账/审计**（±0.81%，坑①） | Set（精确+名单）/ Bitmap+bitCount（精确总量） |
| 逐人布尔判定（调用打点/签到/已读/风控标记） | Bitmap | O(1) 位读写 + setBit 返回旧值 | ID 稀疏（内存随最大 offset 走，坑②）；要反查名单 | Set |
| 精确当日/当月总量 | Bitmap bitCount | 内存 = maxId/8 | 区间统计按字节口径算（坑②） | Set SCARD（内存贵但对） |
| 附近的人/门店/边缘节点 | GEO | 半径检索 + 距离排序是本职 | **跨实例分片**：底层是单 key 的 ZSet，Redis Cluster 按 key 的 hash slot 整体落在一个实例 | 按地理业务边界（城市/省份）拆多 key，检索先路由再合并，跨 key"全城就近"自己在外层算 |
| 事件留底、断线重放、消费组确认 | 06 夹 04 篇 Stream | 会流动的事件流 | 本篇三结构都是"静态计数/位置"，装不下时间序 | — |

总判据一句话：**先问要什么答案（布尔/量级/名单/位置/事件流），再问能容忍什么（误差/内存/无序）**——两个答案都落定，结构只剩一个。落到成本治理的账本设计：**打点/结算要精确 → Bitmap；看板要量级 → HLL；预算扣减要原子 → String INCR（本夹 07 篇融合子节的原子预扣三步配方）；位置调度才找 GEO**。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    Q{"成本账本要的是什么答案？"} -->|"谁今天调用过（逐人布尔）"| B["Bitmap 打点账<br/>setBit 判首次 + bitCount 精确总量"]
    Q -->|"多少独立用户（只要量级）"| H["HLL 独立账<br/>恒定内存估算 ±0.81%"]
    Q -->|"要名单 / 要精确 / 计费结算"| S["结算走 Bitmap 精确数<br/>名单回 Set（坑①红线）"]
    Q -->|"边缘节点谁最近（位置检索）"| G["GEO 就近调度<br/>半径检索 + ASC 排序"]
    Q -->|"会流动、要重放的事件"| ST["Stream → 06 夹 04 篇"]
```

读图引导：这张选型图回答"成本账本的计数需求按什么轴分叉"——第一刀是要什么答案（布尔/量级/名单/位置/事件流），第二刀是能容忍什么（误差/内存/无序）。落到本篇：打点账与结算账都要精确所以归 Bitmap，看板账只要量级所以归 HLL，GEO 只在"就近调度"成立时才进场——成本账本本身没有它的格子。

深读锚点：三种省内存的极端选择 → [教程 06-RedisReactive技术/03-Bitmap与HyperLogLog与GEO §1]；Bitmap 与逃生口 → §2；HyperLogLog 与选型分叉 → §3；GEO 与检索组合 → §4；三种结构选型速查 → §5；适用与不适用 → §6；新手第一坑 ×3 → §10；一句话选型速查（含不适用列）→ §11；行业现场（签到/UV 双口径/附近门店/周报合并）→ §12。

### 融合重点场景（Redis 落地）：成本报表三本账——打点账、独立账、内存账一眼对齐（test200）

- **业务现场**：Agent 平台的运营大屏挂着三张卡片：今日有多少用户调用过（活跃打点）、多少独立付费用户（UV 量级）、以及工程例会常被问的一句"这些账本 key 自己吃多少内存"。三张卡片的数据源都是 §3 归因台账之外的**轻量实时计数**——逐条扫台账太重，需要一个随调用落一笔的 Redis 面。
- **痛点**：直觉方案全错——活跃打点用 Set 存"今天调用过的用户 ID"（布尔事实用百倍内存）；独立用户也建 Set（只要数量不要名单，全量收集纯浪费）；"内存账"靠背官方数字（1 亿用户 12MB、HLL 12KB）从没亲眼见过 key 的真实字节数，ID 稀疏的坑（大 ID 当 offset）上线半年才炸出来。
- **落点**：融合底座三岗的现场版——打点账 = Bitmap（`setBit` 返回旧值一次完成写入与判重，`bitCount` 走逃生口出精确总量）；独立账 = HLL（`add` 登记去重、`size` 出估算）；内存账 = `MEMORY USAGE`（不在任何 operations、响应式 `ReactiveServerCommands` 也没有对应方法〔javap 实证〕——Lua 脚本一个往返取回：`RedisScript.of(String, Class)` 定型 + `execute(RedisScript<T>, List<K>, List<?>>)` → `Flux<T>` 取 `.next()`，两个签名都经本地 jar javap 实证）。
- **设计要点**：键三段 `test200:report:{bits|paid}:<日期>`（应用域前缀分域 + 日 key 滚动）；TTL = 报表保留期 35 天（留多久补多久，日 key 刷新无害）；打点账 offset = 用户数字 ID（紧凑是前提）；`lab/sparse` 端点现场演示大 ID 当 offset 的内存爆账（坑②眼见为实）；`lab/dense` 端点一次 PFADD 两千人现场看"恒定档"与估算误差。

**demo 约定**（test200 与 test201 两个 demo 同口径）：包根 `test.test200`、启动类 `ApplicationTest200`、路由前缀 `/test200/**`、profile 名与配置文件名 `application-test200.yaml` 逐字一致；端口写 `0` 随机分配，启动日志找 `Netty started on port <端口>` 后替换 curl 里的数字。**零 LLM 实跑**：三本账全在 Redis，OpenAI/MCP 族自动配置已排除，不需要任何模型密钥。**前置两件**：工程需含 `spring-boot-starter-webflux` 与 `spring-boot-starter-data-redis-reactive` 两个依赖（本仓全家桶 pom 都已带）；本地 Redis 用 06 夹 00 篇 §2.1 的容器（已在跑则跳过），验活 `docker exec redis redis-cli -a root PING`。

端口样本（实测那一次是 58514，你重启后会变）：

```text
2026-11-30T21:30:37.983+08:00  INFO 96902 --- [test200] [           main] o.s.boot.reactor.netty.NettyWebServer    : Netty started on port 58514 (http)
```

目录树（demo 只有两件套 + yaml，全文全给）：

```text
src/main/java/test/test200/
├── ApplicationTest200.java              # 启动类：挂 profile test200（本节给出全文）
└── controller/
    └── CostReportController.java        # 三本账出口：打点账 + 独立账 + 内存账（本节给出全文）
src/main/resources/
└── application-test200.yaml             # profile 配置（下面给出全文）
```

```java
// test/test200/ApplicationTest200.java —— 启动类：profile 与配置文件名逐字自洽
package test.test200;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 教程 11 夹 08 篇·Redis 融合场景 demo（test200）
 * 场景：成本报表三本账——Bitmap 调用打点账（BITCOUNT 逃生口）+ HLL 独立付费用户账 + MEMORY USAGE 内存账
 */
@SpringBootApplication
public class ApplicationTest200 {
    public static void main(String[] args) {
        SpringApplication application = new SpringApplication(ApplicationTest200.class);
        application.setAdditionalProfiles("test200");   // 挂上 application-test200.yaml
        application.run(args);
    }
}
```

`src/main/resources/application-test200.yaml`（全文照抄；exclude 清单 = 把与本 demo 无关的自动配置关掉——全家桶工程里 OpenAI 八件（含 2.1.0 的 ResponsesChat / Decision）、JDBC 三件、Security/OAuth2 八件、MCP 七件都在无关族里，类不在 classpath 时 Boot 对 exclude 静默忽略；**DataRedis 两件绝不排除**——`ReactiveStringRedisTemplate` 正是它们装配的 Bean，本 demo 的主角）：

```yaml
server:
  # 端口写 0 = 系统随机分配：启动日志里看 Netty started on port <端口>，curl 用这个端口
  port: 0
spring:
  application:
    # 应用名出现在启动日志里，便于确认起的是哪个 demo
    name: test200
  ai:
    openai:
      # 密钥一律环境变量占位，禁止落明文；本 demo 零 LLM 实跑（OpenAI 自动配置已全部排除），此键平时不会被消费——
      # 哪天把某个 OpenAI 自动配置从 exclude 挪回 classpath，第一件事就是给这个环境变量赋真值
      api-key: ${MODEL_API_KEY}
  data:
    redis:
      # 本 demo 的主角就是 Redis：06 夹 00 篇 §2.1 的本地容器（docker 容器名 redis，端口 6379）
      host: ${REDIS_HOST:localhost}
      port: 6379
      # 对齐容器 --requirepass root；真实凭证一律走环境变量，不落明文
      password: ${REDIS_PASSWORD:root}
  autoconfigure:
    # 关掉与本 demo 无关的自动配置（全家桶工程里 OpenAI/JDBC/Security/MCP 依赖都在，不排除则上下文起不来或要密钥）。
    # 注意：DataRedis 两个自动配置绝不能出现在这份清单里——ReactiveStringRedisTemplate 正是它们装配的 Bean。
    exclude:
      # ---- OpenAI 全家（spring-ai 2.1.0 契合本仓 pom）：本 demo 不调 LLM，真模型自动配置必须关（不关会因缺 api-key 启动失败）----
      - org.springframework.ai.model.openai.autoconfigure.OpenAiChatAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiResponsesChatAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiDecisionAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiEmbeddingAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiImageAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiAudioSpeechAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiAudioTranscriptionAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiModerationAutoConfiguration
      # ---- JDBC：本 demo 只连 Redis，不连关系库 ----
      - org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceInitializationAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration
      # ---- 安全：demo 端点不做鉴权（全家桶带 security starter，默认链会拦业务端点）----
      - org.springframework.boot.security.autoconfigure.SecurityAutoConfiguration
      - org.springframework.boot.security.autoconfigure.UserDetailsServiceAutoConfiguration
      - org.springframework.boot.security.autoconfigure.ReactiveUserDetailsServiceAutoConfiguration
      - org.springframework.boot.security.autoconfigure.web.reactive.ReactiveWebSecurityAutoConfiguration
      - org.springframework.boot.security.autoconfigure.actuate.web.reactive.ReactiveManagementWebSecurityAutoConfiguration
      - org.springframework.boot.security.oauth2.server.resource.autoconfigure.OAuth2ResourceServerAutoConfiguration
      - org.springframework.boot.security.oauth2.server.resource.autoconfigure.reactive.ReactiveOAuth2ResourceServerAutoConfiguration
      - org.springframework.boot.security.oauth2.server.resource.autoconfigure.web.reactive.ReactiveOAuth2ResourceServerWebSecurityAutoConfiguration
      # ---- MCP：本 demo 不接 MCP 工具 ----
      - org.springframework.ai.mcp.client.common.autoconfigure.McpClientAutoConfiguration
      - org.springframework.ai.mcp.client.common.autoconfigure.McpToolCallbackAutoConfiguration
      - org.springframework.ai.mcp.client.common.autoconfigure.StdioTransportAutoConfiguration
      - org.springframework.ai.mcp.client.common.autoconfigure.annotations.McpClientAnnotationScannerAutoConfiguration
      - org.springframework.ai.mcp.server.webflux.autoconfigure.McpServerSseWebFluxAutoConfiguration
      - org.springframework.ai.mcp.server.webflux.autoconfigure.McpServerStreamableHttpWebFluxAutoConfiguration
      - org.springframework.ai.mcp.server.webflux.autoconfigure.McpServerStatelessWebFluxAutoConfiguration
```

```java
// test/test200/controller/CostReportController.java —— 成本报表三本账：打点账（Bitmap）+ 独立账（HLL）+ 内存账（MEMORY USAGE）
package test.test200.controller;

import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.LocalDate;
import java.util.List;

/**
 * 成本报表三本账（正文 §3 成本归因台账的 Redis 承载面）：
 * ① 打点账 = Bitmap：谁今天调用过（逐人布尔、精确到人，setBit 返回旧值一次完成写入与判重）；
 * ② 独立账 = HyperLogLog：多少独立付费用户（只要量级，恒定内存换 ±0.81% 估算）；
 * ③ 内存账 = MEMORY USAGE（模板层没有这条命令，Lua 脚本一个往返取回字节数）。
 * 全链 Mono 直返——WebFlux 铁律：EventLoop 上禁 block。
 */
@RestController
@RequestMapping("/test200")
public class CostReportController {

    /** 打点账与独立账都是日 key：一天一把，日期进 key 天然滚动（月报要留多久，TTL 就配多久） */
    private static final Duration RETENTION = Duration.ofDays(35);   // 月报保留期 35 天（06 夹 §6 生产态提示：留多久补多久）

    private final ReactiveStringRedisTemplate redis;

    public CostReportController(ReactiveStringRedisTemplate redis) {
        this.redis = redis;
    }

    /**
     * MEMORY USAGE 不在任何 operations 里——但 Redis 脚本命令能到：单 key 一个往返返回字节数。
     * RedisScript 静态定型一次（SHA1 缓存后每次只传摘要）；脚本单值响应也回 Flux，取 .next() 即结果。
     */
    private static final RedisScript<Long> MEMORY_USAGE =
            RedisScript.of("return redis.call('MEMORY', 'USAGE', KEYS[1])", Long.class);

    /** 打点账 key：test200:report:bits:<日期>——应用域前缀分域 + 日 key 滚动 */
    private String bitsKey() {
        return "test200:report:bits:" + LocalDate.now();
    }

    /** 独立账 key：test200:report:paid:<日期> */
    private String paidKey() {
        return "test200:report:paid:" + LocalDate.now();
    }

    /**
     * 账一·调用打点（Bitmap）：offset = 用户数字 ID（紧凑是前提），setBit 返回"旧值"。
     * 判首次要取反：旧值 false = 这个位原来是 0 = 本次调用是今天第一次；旧值 true = 今天已打过。
     * 一次调用同时完成写入与判重，没有"先 get 再 set"的并发竞态（防重复赠送、防重复计提醒都靠这一个返回值）。
     */
    @PostMapping("/report/track")
    public Mono<String> track(@RequestParam long userId) {
        return redis.opsForValue().setBit(bitsKey(), userId, true)
                .flatMap(oldBit -> redis.expire(bitsKey(), RETENTION)   // 保留期 TTL：日 key 内容只属于今天，刷新无害
                        .map(ok -> "用户 " + userId + " → " + (!oldBit ? "今日首次调用，已打点（旧位 0 → 1）"
                                : "今日已打过点，重复打点被返回旧值拦下")));
    }

    /**
     * 账二·独立付费用户（HyperLogLog）：PFADD 登记访客，HLL 内部去重，同一用户刷一百次基数不动。
     * 注意 add 的返回 0/1 = "本次是否改动了内部寄存器"——不能当"是否首次"的精确判据（那是账一 Bitmap 的岗位）。
     */
    @PostMapping("/report/payvisit")
    public Mono<String> payvisit(@RequestParam String userId) {
        return redis.opsForHyperLogLog().add(paidKey(), userId)
                .flatMap(delta -> redis.expire(paidKey(), RETENTION)
                        .map(ok -> "付费用户 " + userId + " 已登记，PFADD 返回 " + delta
                                + "（返回 0/1 = 本次是否改动了内部寄存器，不是新增个数——新元素撞进已占寄存器时也返回 0，"
                                + "所以不能当『首次』判据，那是账一 Bitmap 的岗位）"));
    }

    /**
     * 三本账对齐读数：① 打点账 BITCOUNT = 今日调用过的用户数（精确）——模板层没有 bitCount，
     * 走 execute(ReactiveRedisCallback) 逃生口直连底座 stringCommands()；
     * ② 独立账 size = 独立付费用户数（≈ 估算，小量级时与精确值一致）；
     * ③ 内存账 MEMORY USAGE 两个 key 各取字节数——眼见内存账，不靠背数。
     */
    @GetMapping("/report/daily")
    public Mono<String> daily() {
        // 逃生口三步：execute 给底座连接 → stringCommands().bitCount → key 序列化走模板自己的口径
        //（getSerializationContext().getKeySerializationPair().write(key)——响应式模板没有 getStringSerializer()）
        Mono<Long> callers = redis.execute(connection ->
                        connection.stringCommands()
                                .bitCount(redis.getSerializationContext()
                                        .getKeySerializationPair()
                                        .write(bitsKey())))
                .next()                                             // execute 返回 Flux，单值命令取第一个元素即结果
                .defaultIfEmpty(0L);
        Mono<Long> uv = redis.opsForHyperLogLog().size(paidKey());  // size 多 key 形态 = 跨 key 并集估算（本处单 key）
        // MEMORY USAGE：key 不存在时脚本返回空，.next() 得空 Mono——按 0 处理（不存在就不占内存）
        Mono<Long> bitsMem = redis.execute(MEMORY_USAGE, List.of(bitsKey()), List.of()).next().defaultIfEmpty(0L);
        Mono<Long> paidMem = redis.execute(MEMORY_USAGE, List.of(paidKey()), List.of()).next().defaultIfEmpty(0L);
        return Mono.zip(callers, uv, bitsMem, paidMem)
                .map(t -> "三本账对齐——"
                        + "① 打点账：今日调用过 " + t.getT1() + " 人（BITCOUNT 精确）；"
                        + "② 独立账：独立付费用户 ≈ " + t.getT2() + "（HLL 估算）；"
                        + "③ 内存账：打点账 " + t.getT3() + " 字节 / 独立账 " + t.getT4() + " 字节（MEMORY USAGE，随 Redis 版本浮动）");
    }

    /**
     * 量级实验：一次 PFADD 登记两千个合成用户——HLL 从稀疏编码转密集编码后，
     * MEMORY USAGE 稳定在 ~14KB 一档，再加人也不动（这就是"恒定内存换估算"的内存账）；PFCOUNT 同时给出眼见的估算误差。
     */
    @PostMapping("/lab/dense")
    public Mono<String> dense() {
        String[] ids = new String[2000];                        // add 是可变参：两千人一次网络往返登记完
        for (int i = 1; i <= 2000; i++) {
            ids[i - 1] = "u-" + i;
        }
        return redis.opsForHyperLogLog().add("test200:lab:hll:dense", ids)
                .flatMap(delta -> redis.execute(MEMORY_USAGE, List.of("test200:lab:hll:dense"), List.of()).next()
                        .flatMap(bytes -> redis.opsForHyperLogLog().size("test200:lab:hll:dense")
                                .map(uv -> "两千人量级实验：登记 2000 人（PFADD 返回 " + delta + "），"
                                        + "MEMORY USAGE = " + bytes + " 字节（密集编码恒定档），"
                                        + "PFCOUNT ≈ " + uv + " ——真值 2000，差值就是 ±0.81% 的眼见形态")))
                .switchIfEmpty(Mono.just("dense key 不存在（PFADD 未生效？）"));
    }

    /**
     * 坑②现场：把大 ID 直接当 offset——内存随【最大 offset】走而不是随打点人数走：
     * offset 10000001 一个位就把日 key 从几百字节顶到 MB 级（一次性分配中间全部内存）。
     */
    @PostMapping("/lab/sparse")
    public Mono<String> sparse(@RequestParam long userId) {
        return redis.opsForValue().setBit(bitsKey(), userId, true)
                .flatMap(oldBit -> redis.execute(MEMORY_USAGE, List.of(bitsKey()), List.of()).next()
                        .map(bytes -> "把 " + userId + " 直接当 offset 打点后：打点账 MEMORY USAGE = " + bytes
                                + " 字节——内存随最大 offset 走而不是随打点人数走，一个位就把日 key 顶上 MB 级"
                                + "（大 ID 当 offset 就是这条红线，ID 稀疏先做号段映射）"));
    }

    /** 清场：删掉本 demo 全部 key，重复演示从干净账本开始（delete 返回实际删掉的个数，不存在的 key 不计数） */
    @PostMapping("/admin/reset")
    public Mono<String> reset() {
        return redis.delete(bitsKey(), paidKey(), "test200:lab:hll:dense")
                .map(n -> "已清场（删掉 " + n + " 个 key）——重复演示从干净账本开始");
    }
}
```

✅ **跑一下**（先清场，再按顺序打点 → 登记 → 对齐读数 → 两个实验 → 清场）：

```bash
PORT=58514   # 换成你启动日志里的端口
curl -s -X POST "http://localhost:$PORT/test200/admin/reset"; echo
curl -s -X POST "http://localhost:$PORT/test200/report/track?userId=1001"; echo
curl -s -X POST "http://localhost:$PORT/test200/report/track?userId=1002"; echo
curl -s -X POST "http://localhost:$PORT/test200/report/track?userId=2003"; echo
curl -s -X POST "http://localhost:$PORT/test200/report/track?userId=1001"; echo
curl -s -X POST "http://localhost:$PORT/test200/report/payvisit?userId=u-1001"; echo
curl -s -X POST "http://localhost:$PORT/test200/report/payvisit?userId=u-1002"; echo
curl -s -X POST "http://localhost:$PORT/test200/report/payvisit?userId=u-1003"; echo
curl -s -X POST "http://localhost:$PORT/test200/report/payvisit?userId=u-1001"; echo
curl -s "http://localhost:$PORT/test200/report/daily"; echo
curl -s -X POST "http://localhost:$PORT/test200/lab/dense"; echo
curl -s -X POST "http://localhost:$PORT/test200/lab/sparse?userId=10000001"; echo
curl -s -X POST "http://localhost:$PORT/test200/admin/reset"; echo
```

预期输出（计数与字节量均为实测原文；MEMORY USAGE 字节量随 Redis 版本/分配器/键名长度浮动，倍数关系是稳定的）：

```text
已清场（删掉 0 个 key）——重复演示从干净账本开始
用户 1001 → 今日首次调用，已打点（旧位 0 → 1）
用户 1002 → 今日首次调用，已打点（旧位 0 → 1）
用户 2003 → 今日首次调用，已打点（旧位 0 → 1）
用户 1001 → 今日已打过点，重复打点被返回旧值拦下
付费用户 u-1001 已登记，PFADD 返回 1（返回 0/1 = 本次是否改动了内部寄存器，不是新增个数——新元素撞进已占寄存器时也返回 0，所以不能当『首次』判据，那是账一 Bitmap 的岗位）
付费用户 u-1002 已登记，PFADD 返回 1（返回 0/1 = 本次是否改动了内部寄存器，不是新增个数——新元素撞进已占寄存器时也返回 0，所以不能当『首次』判据，那是账一 Bitmap 的岗位）
付费用户 u-1003 已登记，PFADD 返回 1（返回 0/1 = 本次是否改动了内部寄存器，不是新增个数——新元素撞进已占寄存器时也返回 0，所以不能当『首次』判据，那是账一 Bitmap 的岗位）
付费用户 u-1001 已登记，PFADD 返回 0（返回 0/1 = 本次是否改动了内部寄存器，不是新增个数——新元素撞进已占寄存器时也返回 0，所以不能当『首次』判据，那是账一 Bitmap 的岗位）
三本账对齐——① 打点账：今日调用过 3 人（BITCOUNT 精确）；② 独立账：独立付费用户 ≈ 3（HLL 估算）；③ 内存账：打点账 576 字节 / 独立账 112 字节（MEMORY USAGE，随 Redis 版本浮动）
两千人量级实验：登记 2000 人（PFADD 返回 1），MEMORY USAGE = 14376 字节（密集编码恒定档），PFCOUNT ≈ 2001 ——真值 2000，差值就是 ±0.81% 的眼见形态
把 10000001 直接当 offset 打点后：打点账 MEMORY USAGE = 2621504 字节——内存随最大 offset 走而不是随打点人数走，一个位就把日 key 顶上 MB 级（大 ID 当 offset 就是这条红线，ID 稀疏先做号段映射）
已清场（删掉 3 个 key）——重复演示从干净账本开始
```

读数四判据：① 前三次 track 都是"首次"、第四次 1001 是"已打过点"——**判首次靠的是 setBit 返回的旧值取反**（demo 第一版曾把条件写反，三次打点全部报"重复"——这个返回值语义就是最容易踩的第一个坑）；② u-1001 重复登记时 PFADD 返回 0，与三个新用户的 1 对照——**它数的是"寄存器有没有被改动"，不是新增个数**；③ dense 实验里 MEMORY USAGE 停在 14376 字节（2000 人与 2 万人同一档）而 PFCOUNT ≈ 2001——**恒定内存与 ±0.81% 误差同框眼见**；④ sparse 实验里一个位把日 key 从 576 字节顶到 2621504 字节——**内存随最大 offset 走**，坑②的"位账本"不用背数字，跑一遍就记住。

**redis-cli 对照出口**（三本账写进 Redis 的真相，全部实测取证；`<今日>` 换成当天日期）：

```bash
docker exec redis redis-cli -a root BITCOUNT test200:report:bits:<今日>    # → 3（与 ① 同源同数）
docker exec redis redis-cli -a root GETBIT test200:report:bits:<今日> 1001  # → 1（该位已置；0 = 没打过点）
docker exec redis redis-cli -a root PFCOUNT test200:report:paid:<今日>      # → 3（与 ② 同源同数）
docker exec redis redis-cli -a root MEMORY USAGE test200:report:bits:<今日> # → 576（打点账字节量）
docker exec redis redis-cli -a root MEMORY USAGE test200:report:paid:<今日> # → 112（独立账字节量，小基数稀疏编码）
```

失败排查：track 的首次/重复判反了 → 忘了对返回旧值取反（旧值 false 才是"本次首次"）；bitCount 编译找不到 → 在模板层找的，它在底座 `stringCommands()`；daily 内存账是 0 → 先打点再读（key 不存在不占内存，脚本返回空按 0 兜底）；PFCOUNT 与真值差几十 → 正常（±0.81% 估算承诺内，量级小时才近似精确）。

### 融合重点场景（Redis 落地）：成本月报双口径——看板走 HLL、结算走 Bitmap，周报 PFMERGE 落盘（test201）

- **业务现场**：营销活动月报要同时给两方交数：运营看板要"活动独立参与用户"（量级、趋势，差 0.8% 没人追究）；财务结算要"参与人数"（精确到人，错一人都有人找）。同一份访问事件、两种精度承诺。
- **痛点**：一套结构满足不了两种承诺——全用 Set 精确数，亿级曝光的内存与写入扛不住；全用 HLL 图省事，结算差 0.81% 就是事故（坑①的判据：**这个数字错 1%，会有人来找你吗？**）。月报还要跨天合并：现场合并（size 多 key）每次都付合并成本，可高频复读的周报不能每个访问者都付一次。
- **落点**：融合底座"一句话选型速查"里"计数去重"一行的**退回列落成代码**——看板口径 HLL `add/size`（日 key 一天一把），结算口径 Bitmap `setBit` + 逃生口 bitCount（月账 offset = 数字用户 ID，同一用户刷一百次也只占 1 位，天然防重复计数）；周报合并 = `union`（PFMERGE 语义）落盘一把可复读的 key，对照 `size` 多 key 现场合并——高频复读走落盘、临时查询走现场，一对 API 各有岗位。
- **设计要点**：双 key 双口径各记各的（`test201:ledger:hll:<日>` 看板账 / `test201:ledger:bill` 结算账）——**不是冗余，是承诺不同**；两条链在同一端点里喂同一批事件（差在承诺而不是差在数据）；demo 用 d1/d2/d3 模拟三个日 key（生产上是日期后缀）；结算账 TTL 35 天（月报保留期，留多久补多久）；union 会覆盖 destKey（同一周报 key 反复 union 只留最后一次）、落盘是值拷贝（删日 key 不影响周报 key）。

目录树与跑法（test201 与 test200 同口径：包根 `test.test201` / 启动类 `ApplicationTest201` / 路由 `/test201/**` / `application-test201.yaml`；yaml 与 test200 全文一致仅 `name` 换成 test201，Redis 自动配置同样**不能排除**。端口样本 58598，以你的启动日志为准）：

```text
src/main/java/test/test201/
├── ApplicationTest201.java              # 启动类：挂 profile test201（本节给出全文）
└── controller/
    └── CostLedgerController.java        # 双口径出口：看板账 + 结算账 + 周报合并（本节给出全文）
src/main/resources/
└── application-test201.yaml             # profile 配置（与 test200 同款，name: test201）
```

```java
// test/test201/ApplicationTest201.java —— 启动类：profile 与配置文件名逐字自洽
package test.test201;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 教程 11 夹 08 篇·Redis 融合场景 demo（test201）
 * 场景：成本月报双口径——看板走 HLL（量级 ±0.81% 可接受）、结算走 Bitmap（精确到人），周报 PFMERGE 落盘可复读
 */
@SpringBootApplication
public class ApplicationTest201 {
    public static void main(String[] args) {
        SpringApplication application = new SpringApplication(ApplicationTest201.class);
        application.setAdditionalProfiles("test201");   // 挂上 application-test201.yaml
        application.run(args);
    }
}
```

```java
// test/test201/controller/CostLedgerController.java —— 成本月报双口径：看板账（HLL）+ 结算账（Bitmap）+ 周报合并（PFMERGE）
package test.test201.controller;

import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Mono;

import java.time.Duration;

/**
 * 成本月报双口径（坑① 的正面落法：同一份访问事件、两种精度承诺，各记各的账）：
 * ① 看板账 = HyperLogLog 日 key（PV 随便刷、内存恒定，UV 是 ±0.81% 估算——看板要量级与趋势，够用）；
 * ② 结算账 = Bitmap 月账（offset = 数字用户 ID，一人一位，BITCOUNT 是精确值——财务一分钱对不上都是事故）。
 * 周报把三个日 key 合并成一把可复读的 key：union（PFMERGE 语义）落盘 vs size 多 key 现场合并，一对 API 各有岗位。
 * 全链 Mono 直返——WebFlux 铁律：EventLoop 上禁 block。
 */
@RestController
@RequestMapping("/test201")
public class CostLedgerController {

    /** demo 用 d1/d2/d3 模拟三个日 key（生产上是日期后缀）；结算账是月账——保留期 35 天，月报要留多久 TTL 就配多久 */
    private static final Duration RETENTION = Duration.ofDays(35);

    private final ReactiveStringRedisTemplate redis;

    public CostLedgerController(ReactiveStringRedisTemplate redis) {
        this.redis = redis;
    }

    /**
     * 一次访问事件、两个口径各记一笔——这不是冗余，是承诺不同：
     * 看板账 PFADD（重复访问不涨基数，量级大也只占一把 key）；结算账 SETBIT（数字 ID 当 offset，同一用户刷一百次也只占 1 位）。
     * 两条链喂同一批事件源，两本账才"差在承诺"而不是"差在数据"。
     */
    @PostMapping("/ledger/visit")
    public Mono<String> visit(@RequestParam String day, @RequestParam long userId) {
        String hllKey = "test201:ledger:hll:" + day;
        String billKey = "test201:ledger:bill";
        return redis.opsForHyperLogLog().add(hllKey, String.valueOf(userId))      // 看板账：PFADD
                .then(redis.opsForValue().setBit(billKey, userId, true))          // 结算账：SETBIT（offset = 数字 ID）
                .then(redis.expire(hllKey, RETENTION))                            // 写完补 TTL：保留期固定收尾
                .then(redis.expire(billKey, RETENTION))
                .map(ok -> "用户 " + userId + "（" + day + "）已双口径记账——看板账 " + hllKey
                        + " ＋ 结算账 " + billKey + "（offset=" + userId + "，重复访问只占同一位）");
    }

    /**
     * 双口径对照：看板口径 = size 多 key 现场合并（on-the-fly，即用即抛）；结算口径 = BITCOUNT（逃生口，精确值）。
     * 小量级时两本账恰好相等——差别在量级上限与承诺：UV 涨到亿级，看板账仍是恒定内存的估算，结算账仍是精确值。
     */
    @GetMapping("/ledger/daily")
    public Mono<String> daily() {
        Mono<Long> board = redis.opsForHyperLogLog()
                .size("test201:ledger:hll:d1", "test201:ledger:hll:d2", "test201:ledger:hll:d3");   // 现场合并：不落盘
        // 结算口径走逃生口：模板层没有 bitCount——execute 给底座连接，key 序列化走模板自己的口径
        Mono<Long> bill = redis.execute(connection ->
                        connection.stringCommands()
                                .bitCount(redis.getSerializationContext()
                                        .getKeySerializationPair()
                                        .write("test201:ledger:bill")))
                .next()                                           // execute 返回 Flux，单值命令取第一个元素即结果
                .defaultIfEmpty(0L);
        return Mono.zip(board, bill)
                .map(t -> "双口径对照——看板口径（HLL 三日现场合并）≈ " + t.getT1()
                        + " ／ 结算口径（Bitmap BITCOUNT）= " + t.getT2()
                        + "。小量级恰好相等；差别在承诺：看板 ±0.81% 可接受，结算差一分钱都是事故"
                        + "（坑①判据：这个数字错 1% 会有人来找吗？会 → 结算禁用 HLL）");
    }

    /**
     * 周报合并：union（PFMERGE 语义）把三个日 key 落盘成一把周报 key——
     * 高频复读的报表走落盘（复读不再付合并成本），临时查询走 size 现场合并（即用即抛）。
     * 注意 union 会覆盖 destKey 旧值：同一周报 key 反复 union 只留最后一次；落盘是值拷贝，删日 key 不影响周报 key。
     */
    @PostMapping("/ledger/week")
    public Mono<String> week() {
        return redis.opsForHyperLogLog().union("test201:ledger:hll:week",
                        "test201:ledger:hll:d1", "test201:ledger:hll:d2", "test201:ledger:hll:d3")
                .flatMap(ok -> redis.opsForHyperLogLog().size("test201:ledger:hll:week")
                        .flatMap(fromDisk -> redis.opsForHyperLogLog()
                                .size("test201:ledger:hll:d1", "test201:ledger:hll:d2", "test201:ledger:hll:d3")
                                .map(onTheFly -> "周报合并——union 落盘 = " + ok
                                        + "；周报 key 复读（PFMERGE 结果，可反复读）= " + fromDisk
                                        + "；三日现场合并（on-the-fly，即用即抛）= " + onTheFly)));
    }

    /** 清场：删掉本 demo 全部 key，重复演示从干净账本开始（delete 返回实际删掉的个数，不存在的 key 不计数） */
    @PostMapping("/admin/reset")
    public Mono<String> reset() {
        return redis.delete("test201:ledger:hll:d1", "test201:ledger:hll:d2", "test201:ledger:hll:d3",
                        "test201:ledger:hll:week", "test201:ledger:bill")
                .map(n -> "已清场（删掉 " + n + " 个 key）——重复演示从干净账本开始");
    }
}
```

✅ **跑一下**（七次访问喂同一批事件源 → 双口径对照 → 周报合并 → 清场）：

```bash
PORT=58598   # 换成你启动日志里的端口
curl -s -X POST "http://localhost:$PORT/test201/admin/reset"; echo
curl -s -X POST "http://localhost:$PORT/test201/ledger/visit?day=d1&userId=1001"; echo
curl -s -X POST "http://localhost:$PORT/test201/ledger/visit?day=d1&userId=1002"; echo
curl -s -X POST "http://localhost:$PORT/test201/ledger/visit?day=d2&userId=1002"; echo
curl -s -X POST "http://localhost:$PORT/test201/ledger/visit?day=d2&userId=1003"; echo
curl -s -X POST "http://localhost:$PORT/test201/ledger/visit?day=d3&userId=1001"; echo
curl -s -X POST "http://localhost:$PORT/test201/ledger/visit?day=d3&userId=1003"; echo
curl -s -X POST "http://localhost:$PORT/test201/ledger/visit?day=d3&userId=1004"; echo
curl -s "http://localhost:$PORT/test201/ledger/daily"; echo
curl -s -X POST "http://localhost:$PORT/test201/ledger/week"; echo
curl -s -X POST "http://localhost:$PORT/test201/admin/reset"; echo
```

预期输出（判定全为协议级确定，实测原文；重复运行时首个 reset 那行删掉的个数会变成 5）：

```text
已清场（删掉 0 个 key）——重复演示从干净账本开始
用户 1001（d1）已双口径记账——看板账 test201:ledger:hll:d1 ＋ 结算账 test201:ledger:bill（offset=1001，重复访问只占同一位）
用户 1002（d1）已双口径记账——看板账 test201:ledger:hll:d1 ＋ 结算账 test201:ledger:bill（offset=1002，重复访问只占同一位）
用户 1002（d2）已双口径记账——看板账 test201:ledger:hll:d2 ＋ 结算账 test201:ledger:bill（offset=1002，重复访问只占同一位）
用户 1003（d2）已双口径记账——看板账 test201:ledger:hll:d2 ＋ 结算账 test201:ledger:bill（offset=1003，重复访问只占同一位）
用户 1001（d3）已双口径记账——看板账 test201:ledger:hll:d3 ＋ 结算账 test201:ledger:bill（offset=1001，重复访问只占同一位）
用户 1003（d3）已双口径记账——看板账 test201:ledger:hll:d3 ＋ 结算账 test201:ledger:bill（offset=1003，重复访问只占同一位）
用户 1004（d3）已双口径记账——看板账 test201:ledger:hll:d3 ＋ 结算账 test201:ledger:bill（offset=1004，重复访问只占同一位）
双口径对照——看板口径（HLL 三日现场合并）≈ 4 ／ 结算口径（Bitmap BITCOUNT）= 4。小量级恰好相等；差别在承诺：看板 ±0.81% 可接受，结算差一分钱都是事故（坑①判据：这个数字错 1% 会有人来找吗？会 → 结算禁用 HLL）
周报合并——union 落盘 = true；周报 key 复读（PFMERGE 结果，可反复读）= 4；三日现场合并（on-the-fly，即用即抛）= 4
已清场（删掉 5 个 key）——重复演示从干净账本开始
```

读数三判据：① 七次访问、四个独立用户——双口径都读出 **4**：小量级时两本账恰好相等，**差别不在今天的数字，在量级上限**（UV 涨到亿级，看板账仍是恒定内存的估算、结算账仍是精确值）；② union 落盘 = true 且周报 key 复读 = 4——**PFMERGE 的可复读形态**，之后每访问一次周报都直接读 key，不再付"跨三天现场合并"的成本；③ 末尾 reset 删掉 5 个 key = 三个日 key + 周报 key + 结算账——demo 的全部账本一清二白。**失败排查**：双口径数字长期对不上 → 两条链没喂同一批事件（漏记一个口径——差在数据不在精度，回 visit 端点对账）；周报复读是 0 → union 的 destKey 与复读 key 拼得不一致；现场合并读出 5 → 把两个 size 相加了（那是次数和不是独立数，独立数永远 ≤ 次数和）。

**redis-cli 对照出口**（双口径与合并写进 Redis 的真相，全部实测取证）：

```bash
docker exec redis redis-cli -a root PFCOUNT test201:ledger:hll:week        # → 4（PFMERGE 落盘结果，与复读同源）
docker exec redis redis-cli -a root PFCOUNT test201:ledger:hll:d1          # → 2（落盘后源日 key 仍在——值拷贝非引用）
docker exec redis redis-cli -a root BITCOUNT test201:ledger:bill           # → 4（结算口径精确值）
docker exec redis redis-cli -a root MEMORY USAGE test201:ledger:hll:week   # → 96（小基数稀疏编码；涨到两千人级进 14376 恒定档）
```

❓ **融合子节一问自查**：三问一起答——① test201 的看板账与结算账为什么"小量级时数字恰好相等"还要各记一本？（差别在承诺不在今天的数字：看板 ±0.81% 可接受、结算必须精确到人——坑①判据）② test200 的 track 端点判"首次"为什么要对 setBit 的返回值**取反**？（它返回的是旧值：旧位 0 = 本次是首次）③ dense 实验里 2000 人与 2 万人的 MEMORY USAGE 为什么停在同一个 14376 字节？（"恒定"的精确含义 = 进入密集编码后不再随基数增长——小基数时是更省的稀疏编码）。三问都答得出，这一节才算合上。


## 9. 适用场景

### 适用场景

- **多租户 SaaS 平台**：每个租户有独立预算，需要精确归因和配额管控
- **高流量 C 端 AI 应用**：Token 成本直接影响毛利，必须做模型路由和优化
- **企业内部 Agent 平台**：需要给部门/团队设置 Token 预算上限
- **按量计费的 AI 服务**：需要实时计量用户消耗并生成账单
- **模型供应商切换评估**：通过成本归因对比不同供应商的性价比

### 不适用场景

- **低流量内部工具**：月度 Token 消耗在百美元以下，治理成本 > 收益
- **原型 / 概念验证阶段**：优先验证功能正确性，成本优化为辅
- **对延迟极度敏感的场景**：模型路由引入的额外分类调用可能增加延迟


## 10. 本章总结

| 概念 | 一句话 |
|------|--------|
| **gen_ai.client.token.usage** | Spring AI 2.0 自动暴露的 Token 计量指标，通过 Micrometer 集成 |
| **成本归因** | 每次 LLM 调用的 Token 消耗精确归因到租户/用户/会话 |
| **TokenMeteringAdvisor** | 拦截 LLM 调用，记录 Token 用量和调用元数据 |
| **预算三级告警** | 50% 提醒 → 80% 告警 → 100% 降级 |
| **模型路由** | 简单任务用小模型、复杂任务用大模型，降低 50%-70% 成本 |
| **优雅降级** | 预算超限时自动切换便宜模型或返回友好提示 |
| **Prompt Caching** | 相同前缀只计费一次，长 System Message 的成本降低 90% |
| **Token 效率优化** | 窗口调优 + 结构化输出 + Prompt 压缩 |

### 合上书自测

不看正文，口头回答（答不上来就翻回对应小节）：

1. `Usage.getPromptTokens()` 的返回类型是 `long` 还是 `Integer`？这个差异在哪种供应商行为下会让计费代码抛 NPE？（§2.3 规格表）
2. 流式响应里 Token 用量出现在哪个 chunk？聚合时用什么条件判定"这条 chunk 携带了用量"？（§2.4）
3. 预算三级告警的阈值与动作分别是什么？对照 §4.5 的三档评估结果说明：系统在什么情况下降级到小模型、什么情况下才彻底拒绝？（§4.1 / §4.5）
4. 模型路由为什么要先用小模型做一次复杂度分类？这次分类自身怎么做到"几乎免费"？（§5.2）
5. 想在 Grafana 里算单次调用 Token 数的 P95，yaml 里必须打开哪个配置键？不开的话损失了什么能力？（§2.2 配置键表）


## 11. 交叉引用

**上一篇**：[07-多租户隔离与资源治理](07-多租户隔离与资源治理.md) — 多租户的资源配额（Token 限额）依赖本篇的计量体系提供数据支撑。

**下一篇**：[09-Human-in-the-Loop与审批流](09-Human-in-the-Loop与审批流.md) — 危险操作审批流也需要考虑 Token 成本（审批等待期间不消耗 Token）。

**相关阅读**：
- [06-历史记录持久化与合规](06-历史记录持久化与合规.md) — 审计日志中的 Token 消耗数据是成本归因的数据源。
- [10-灰度发布与版本管理](10-灰度发布与版本管理.md) — 灰度发布需要对比新旧模型的成本效率。
- [04-记忆与会话管理](../00-Agent基础与核心/04-记忆与会话管理.md) — 记忆窗口大小直接影响输入 Token 消耗。


## 变更史

- **2026-11-14 企业级应用场景补充**：新增 §8 企业级应用场景（15 行行业速查总表 + 6 个重点场景 test117 纯 Java demo 工程〔六个自包含 main 类，`mvn compile exec:java` 直跑，六场景全部确定性 /tmp 实跑原文取证、零 LLM 实跑：四维归因台账与月度账单〔ChatClient + 计量 Advisor + 桩模型，221 行〕/ 流式用量聚合与 SimpleMeterRegistry 指标出口〔119 行〕/ 并发预占式硬闸 20 请求仅放行 6〔162 行〕/ 软闸三档与降级输出收紧〔79 行〕/ EWMA 基线偏离检测〔97 行〕/ 路由与 Prompt 缓存降本核算〔120 行〕，文档 7 个代码块与 /tmp 盘上文件逐字节 diff 7/7 MATCH〕；原 §8/§9/§10 顺移为 §9/§10/§11）；**顺带铁律 0 修正两处**——§3.2 `TokenMeteringAdvisor.getOrder()` 原返回 `Ordered.LOWEST_PRECEDENCE`，与终端 `ChatModelCallAdvisor` 同序、稳定排序下排在终端之后，**永远不被执行且不报错**（demo 第一版台账为空的实跑取证），改 `LOWEST_PRECEDENCE - 1000`；§4.4 `CostAnomalyDetector.observe` 原「先更新基线再算 z」会让异常样本稀释自己的 z 值（5 倍突刺只算出 2σ、被放过），改为先用旧基线打分再更新（/tmp 实跑对照取证）；全库外部引用均为篇级或落在 §6.2 及以前（§指标体系 / §Token 计量 / §计量归因），零改挂。

- **2026-11-30 Redis 知识融合（06 夹 03 篇 → 本篇）**：§8 末尾追加三个融合子节（既有内容零改动零重编号）——「Redis 融合底座（源：教程 06 夹 03-Bitmap与HyperLogLog与GEO）：成本账本的省内存结构——打点、独立用户、边界」（三种省内存的极端选择表 / Bitmap 打点账：setBit 返回旧值取反判首次 + bitField 模板层例外 + bitCount 逃生口 execute→stringCommands 与序列化上下文三步〔getStringSerializer 响应式编译不过〕/ HLL 独立账：add 返回 0/1 寄存器语义 + size 多 key 现场合并别滥用 + union PFMERGE 落盘可复读 + 报表/名单/防重三岗位 / GEO 边界教材：底层 ZSet·Point 经度在前·fromCoordinate/fromMember 无 fromPoint·includeDistance/sortAscending 显式要·Metrics 枚举 + 选型速查表 + 适用与不适用 + 新手第一坑 ×3〔HLL ±0.81% 计费事故·PFCOUNT 写命令·位/字节 ÷8·512MB 上限·GEO 默认乱序〕+ 一句话选型速查含不适用列与退回列 + 选型决策图）+ 两个融合重点场景 demo（test200 成本报表三本账：Bitmap 打点 + BITCOUNT 逃生口 + HLL UV + MEMORY USAGE Lua 眼见内存账 + 两千人恒定档实验 + 大 offset 2621504 字节红线实验；test201 成本月报双口径：看板 HLL vs 结算 Bitmap + union PFMERGE 周报落盘 vs size 现场合并）——两工程 /tmp 全家桶 pom 真机实跑取证（port 0、Redis 自动配置不排除、零 LLM、redis-cli 对照出口、demo 键跑后清理）。实证新沉淀：**MEMORY USAGE 无响应式 API**（ReactiveServerCommands javap 无 memoryUsage——Lua `RedisScript.of + execute(script, keys, args)` 一个往返取回）；**setBit 返回旧值判首次必须取反**（本 demo 第一版条件写反、三次打点全报"重复"的实跑对照）；**PFADD 返回 0/1 = 寄存器是否被改动**（非新增个数——新元素撞已占寄存器也返 0，u-1001 重复登记返 0 实测）；**HLL 稀疏/密集编码两档实测**（3 人 112 字节稀疏 → 2000 人起 14376 字节密集恒定档、2 万不变；PFCOUNT 2000 真值 ≈ 2001 眼见 ±0.81%）；大 ID 当 offset 一个位把 576 字节日 key 顶到 2621504 字节（坑②眼见账）。四个 java 块与 /tmp 盘上文件逐字节一致，全 classpath 整体 javac 0 错误。
