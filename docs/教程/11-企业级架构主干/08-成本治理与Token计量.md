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
        return Ordered.LOWEST_PRECEDENCE;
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
        double diff = windowCost - mean;
        mean += alpha * diff;                                        // 基线向本次成本移动
        variance = (1 - alpha) * (variance + alpha * diff * diff);   // 方差的 EWMA 更新
        samples++;
        if (samples < warmupWindows || mean <= 0) return Severity.NORMAL;
        double std = Math.sqrt(variance);
        double z = std < 1e-9 ? (windowCost > mean ? 99 : 0) : (windowCost - mean) / std;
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


## 8. 适用场景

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


## 9. 本章总结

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


## 10. 交叉引用

**上一篇**：[07-多租户隔离与资源治理](07-多租户隔离与资源治理.md) — 多租户的资源配额（Token 限额）依赖本篇的计量体系提供数据支撑。

**下一篇**：[09-Human-in-the-Loop与审批流](09-Human-in-the-Loop与审批流.md) — 危险操作审批流也需要考虑 Token 成本（审批等待期间不消耗 Token）。

**相关阅读**：
- [06-历史记录持久化与合规](06-历史记录持久化与合规.md) — 审计日志中的 Token 消耗数据是成本归因的数据源。
- [10-灰度发布与版本管理](10-灰度发布与版本管理.md) — 灰度发布需要对比新旧模型的成本效率。
- [04-记忆与会话管理](../00-Agent基础与核心/04-记忆与会话管理.md) — 记忆窗口大小直接影响输入 Token 消耗。
