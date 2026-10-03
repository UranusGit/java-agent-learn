# 项目 06：金融风控 Agent 系统 — 01-最小 Demo：结构化预审闭环

> **定位**：最小预审 Agent——信贷材料文本输入，产出结构化预审意见（风险等级/理由/置信度）。本篇刻意不碰审批流与审计，先让预审能力本身立住。**本篇是全项目「学习态」的第一个业务迭代：包 `demo.demo06`、单应用、端口 8081、单 profile `demo06`**（与 [00-需求分析与架构设计 §4] 骨架一致）。
>
> **本篇组织 = 步骤流**：6 个步骤，每步一小段代码（≤50 行左右）+ `✅ 立即验证`（完整 curl + 预期输出原文 + 一行失败排查）。**抄完一步、跑一步、看到效果，再进下一步**。所有类只在被使用的步骤出现。
>
> 「遇到阻塞？→ [教程 02-SpringAI核心机制/04-结构化输出 §2]、[教程 00-基础与核心/02-ChatClient与对话模型]、[教程 01-WebFlux与响应式编程/06-线程模型与调度器]；API 真实性以 [附录 05-SpringAI2-API基准] 为准」

---

## 1. 四问（首迭代豁免）

| 问 | 答 |
|----|----|
| **新增了什么需求** | 一个最小可运行的预审 Agent：POST 材料文本 → 返回结构化预审意见 |
| **影响了哪些模块** | 全部（这是地基，无历史包袱） |
| **架构如何演进** | 单体单模块：Controller → Service → ChatClient → 结构化输出；无审批、无审计、无记忆 |
| **上一版痛点是什么** | **首迭代豁免**——v0 只有 00 篇工程骨架（可编译、无业务代码），驱动力是"预审能力本身还不存在" |

**本迭代明确不做**：不做上传/解析（材料以纯文本传入）、不做审批（意见直接返回）、不做审计（v4 再来）、不做多模型（v5 再来）。

### 1.1 本节核对（四问）

- [ ] 能不看正文说出本迭代"明确不做"的四件事（上传解析/审批/审计/多模型）分别推迟到哪一篇
- [ ] 四问中"上一版痛点=无业务能力"与 v0 只有骨架的起点一致，无引用不存在的版本

## 2. 本篇建成什么：结构总览

**为什么先设计输出再写代码**：结构化输出是整个系统的契约核心——审批工作台（v3）、审计回放（v4）、交叉验证比对（v5）全部消费这个结构。**输出 schema 是风控系统的 API**，所以步骤 2 先立契约，再写服务（步骤 3）、入口（步骤 4）。

本篇结束时你会建成的结构总览（**代码按步骤逐步出现，不要提前抄**）：

```
demo.demo06
├── ApplicationDemo06.java               # 00 篇已建：启动类，放包根让组件扫描覆盖全部子包（包根唯一 main）
├── controller/                          # 对外 REST 最薄壳：只做参数接收与转发，零业务逻辑
│   └── PreTrialController.java          # 步骤 4：POST /demo06/pretrial（材料→意见）；步骤 5 增 /review 复核出口
└── service/                             # 全部业务逻辑所在：单实现直接写真实业务类，禁止 interface+impl
    ├── PreTrialOpinion.java             # 步骤 2：结构化输出契约 record（风控系统的 API）
    ├── PreTrialService.java             # 步骤 3：entity 结构化输出 + validate 语义校验
    └── OpinionValidationException.java  # 步骤 3：语义校验失败异常（validate 抛出即消费）
```

> 本篇没有 `config/`：步骤内没有任何需要装配的 Bean（ChatClient 用注入 `ChatClient.Builder` 现取现建）。后续篇引入记忆/脱敏/审计等需要装配的能力时，`config/` 才会出现——零提前。

## 3. 动手前：工程基线确认（2 分钟）

00 篇 §4 已交付工程骨架（`pom.xml` / 两段式配置 / `ApplicationDemo06.java`），本篇在其上增量。确认三件事：

1. `pom.xml` 基线含 `spring-boot-starter-webflux` + `spring-ai-starter-model-openai`（无新增依赖，本篇全部用基线内依赖）
2. `application.yaml` 只有两段式骨架（`.env` 导入 + `active: demo06`）；模型/端口配置在 `application-demo06.yaml`（`base-url: https://api.deepseek.com`、`model: deepseek-chat`、`port: 8081`）
3. `DEEPSEEK_API_KEY` 已在 `.env` 或环境中 export

## 4. 步骤流（抄一步、跑一步）

### 步骤 1：骨架首跑（00 篇骨架第一次转起来）

**为什么**：骨架能编译 ≠ 能运行。启动一次验证三件事——profile 生效（端口 8081 而非默认 8080）、组件扫描正常（启动类在包根）、模型配置装载成功。这是后面每一步的地基。

```bash
mvn spring-boot:run
# （application.yaml 已 active: demo06；如需命令行显式覆盖，-Dspring-boot.run.profiles=demo06 等效）
```

**✅ 立即验证**：预期启动日志出现：

```
Started ApplicationDemo06 in 2.1 seconds
Netty started on port 8081
```

#### 失败排查

端口还是 8080 → profile 没生效，检查 `active: demo06` 与文件名 `application-demo06.yaml` 是否逐字一致；启动即报 api-key 占位解析失败 → `DEEPSEEK_API_KEY` 未 export。

---

### 步骤 2：输出契约 record（风控系统的 API 先行）

**三问**：①它是干什么的——`PreTrialOpinion` 是结构化输出的目标类型，步骤 3 的 `entity(PreTrialOpinion.class)` 立即消费它，v3 审批工作台/v4 回放/v5 比对也全部消费它；②为什么此刻需要——没有契约，下一步的结构化输出就没有落点；③为什么这么写——record + 嵌套 enum/record 让 Jackson 直接反序列化（Jackson 3 原生支持 record），字段即契约，编译期锁定，任何消费方改字段名都会立刻编译报错。

`demo/demo06/service/PreTrialOpinion.java`（放 service 包：它是预审业务的领域契约，同包 service 产出、controller 透出，两处直接复用）：

```java
package demo.demo06.service;

import java.util.List;

/**
 * 结构化预审意见 —— 与 entity(Class) 配合的结构化输出契约（教程 02-SpringAI核心机制/04-结构化输出 §2）。
 * 全项目消费方：审批工作台(v3)、审计回放(v4)、交叉验证比对(v5)。
 */
public record PreTrialOpinion(
        String applicationId,           // 关联申请编号
        RiskLevel riskLevel,            // LOW / MEDIUM / HIGH / REJECT_SUGGEST
        double confidence,              // 0.0-1.0 置信度
        List<RiskFactor> riskFactors,   // 风险因子明细
        List<String> missingMaterials,  // 材料缺失清单
        String summaryReason            // 一段人话总结（给审批员看的）
) {
    public enum RiskLevel {
        LOW, MEDIUM, HIGH, REJECT_SUGGEST
    }

    public record RiskFactor(
            String dimension,           // 经营稳定性/流水真实性/征信记录/行业风险
            String severity,            // low/medium/high
            String evidence,            // 材料中的依据（可回溯）
            String description
    ) {}
}
```

**✅ 立即验证**：重启应用（`mvn spring-boot:run`），预期日志与步骤 1 相同：

```
Started ApplicationDemo06 in 2.0 seconds
Netty started on port 8081
```

（record 不是 Bean，此步验证的是"新增契约类不破坏编译与装配"；真正的行为验证在步骤 4 的端到端 curl。）

#### 失败排查

启动报 `BeanCreationException` → 步骤 2 之外多写了别的类（本步只应有这一个文件）。

---

### 步骤 3：预审服务（结构化输出 + 分层信任）

**三问**：①它是干什么的——`PreTrialService` 是本应用唯一的对话业务：拼 Prompt、调模型、把自由文本变成 `PreTrialOpinion`、再做语义校验；②为什么此刻需要——契约已立（步骤 2），差一个生产者；③为什么这么写——两个易错点在这里集中处理：**阻塞桥接**（`chatClient.call()` 是阻塞调用，直接跑在 Netty EventLoop 上会卡死全线，必须 `Mono.fromCallable(...).subscribeOn(boundedElastic)` 切到弹性池，见 [教程 01-WebFlux与响应式编程/06-线程模型与调度器]）；**分层信任**（`entity(Class)` 只保证 JSON 可解析、不保证语义正确，confidence 越界、HIGH 等级却没有 high 因子支撑都是校验层必须拦的）。`ChatClient.Builder` 注入后现取现建，预审 System Prompt 写成常量——监管红线（只建议、不终审）固化在规则 3。

`demo/demo06/service/PreTrialService.java`（单实现直接写类，不建接口）：

```java
package demo.demo06.service;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/** 预审业务：材料文本 → 结构化预审意见（本应用唯一的对话业务所在）。 */
@Service
public class PreTrialService {

    /** 预审 System Prompt：规则 3 是监管红线（ADR-101：只建议、不终审）。 */
    private static final String PRETRIAL_SYSTEM = """
            你是小微企业信贷预审助手。根据信贷员提供的申请材料输出预审意见。
            规则：
            1. 每个风险因子必须引用材料中的具体证据，禁止臆造
            2. 材料不足以判断的维度，归入 missingMaterials 而不是猜测
            3. 你只做预审建议，终审由人工完成——输出中不得出现"批准"字样的最终决定
            """;

    private final ChatClient chatClient;

    public PreTrialService(ChatClient.Builder chatClientBuilder) {
        this.chatClient = chatClientBuilder.build();
    }

    public Mono<PreTrialOpinion> preTrial(String applicationId, String materialText) {
        return Mono.fromCallable(() -> chatClient.prompt()
                        .user(u -> u.text("""
                                申请编号：{appId}
                                申请材料：
                                {material}
                                """)
                                .param("appId", applicationId)
                                .param("material", materialText))
                        .call()
                        .entity(PreTrialOpinion.class))          // 结构化输出（教程 02-SpringAI核心机制/04 §2）
                .map(this::validate)
                .subscribeOn(Schedulers.boundedElastic());       // 阻塞段隔离到弹性池，绝不占 EventLoop
    }

    /** 分层信任：entity 只保证 JSON 可解析；语义由这里兜底（步骤 5 复核端点复用同一方法）。 */
    public PreTrialOpinion validate(PreTrialOpinion opinion) {
        if (opinion.confidence() < 0 || opinion.confidence() > 1) {
            throw new OpinionValidationException("confidence 越界: " + opinion.confidence());
        }
        if (opinion.riskLevel() == PreTrialOpinion.RiskLevel.HIGH && opinion.riskFactors().stream()
                .noneMatch(f -> "high".equals(f.severity()))) {
            throw new OpinionValidationException("HIGH 等级必须至少有一个 high 风险因子支撑");
        }
        return opinion;
    }
}
```

`demo/demo06/service/OpinionValidationException.java`（validate 抛出即消费）：

```java
package demo.demo06.service;

/** 结构化输出语义校验失败 —— 不能信任 LLM 输出的格式与数值范围。 */
public class OpinionValidationException extends RuntimeException {

    public OpinionValidationException(String message) {
        super(message);
    }
}
```

预审请求的完整线程旅程（EventLoop 只做订阅与响应组装，阻塞段全在弹性池）：

```mermaid
sequenceDiagram
    participant C as 信贷员 curl
    participant N as Netty EventLoop
    participant B as boundedElastic 弹性池
    participant L as DeepSeek

    C->>N: POST /demo06/pretrial 材料文本
    N->>B: preTrial 订阅即切换线程
    B->>L: 阻塞 HTTP 等待结构化 JSON
    L-->>B: JSON 文本
    B->>B: entity 反序列化 + validate 语义校验
    B-->>N: Mono 完成信号
    N-->>C: 200 预审意见 JSON
```

> **API 真实性标注**（本地 jar javap 实证）：`entity(Class)` 是 Spring AI 2.0.0 真实重载（`CallResponseSpec.entity(Class<T>)`）；`entity(Class, spec -> ...)` 同样真实，但 `EntityParamSpec` 仅有 `useProviderStructuredOutput()` 与 `validateSchema()` 两个方法——`maxAttempts()` 不存在，自动重试框架不内置（[附录 05-SpringAI2-API基准]）。本篇用最简 `entity(Class)`：对 DeepSeek（仅支持 `json_object` 一档）与 spec 变体效果差别不大。`.user(u -> u.text(...).param(...))` 的模板占位 `{appId}`/`{material}` 为 `PromptUserSpec.text/param` 真实签名。

最容易写错的三个姿势（对照）：

| # | 错误姿势 | 后果 | 正确姿势 |
|---|---------|------|---------|
| 1 | `chatClient.call()` 直接在 Netty 线程跑 | EventLoop 阻塞，全线卡死 | `Mono.fromCallable(...).subscribeOn(boundedElastic)` |
| 2 | `entity(PreTrialOpinion.class, spec -> spec.maxAttempts(3))` | `maxAttempts()` 不是 `EntityParamSpec` 的真实方法，编译不过 | `entity(PreTrialOpinion.class)`，或真实重载 `entity(Class, spec -> spec.useProviderStructuredOutput().validateSchema())` |
| 3 | 拿到 `entity()` 结果不校验直接用 | confidence 越界、HIGH 无 high 因子支撑仍被消费 | 业务层 `validate(...)` 兜底 |

**✅ 立即验证**：重启应用，预期启动日志无异常（`NoSuchBeanDefinitionException` 即 Builder 注入失败——检查 spring-ai-starter-model-openai 是否在 classpath）：

```
Started ApplicationDemo06 in 2.2 seconds
Netty started on port 8081
```

#### 失败排查

编译错在 `maxAttempts` → 用了臆造 API（回查上表第 2 行）；启动报 `NoUniqueBeanDefinitionException` → 容器里有多余 ChatClient Bean（本篇零 `@Bean ChatClient`，检查是否照抄了旧版资料）。

---

### 步骤 4：最薄壳入口（端到端 curl 打通）

**三问**：①它是干什么的——HTTP 入口，把材料文本交给 service、把意见透出给调用方；②为什么此刻需要——service 已就绪，差一个可 curl 的出口，预审闭环才算立住；③为什么这么写——Controller 是最薄壳（只做参数接收与转发，零业务逻辑）；校验失败不是 500 裸异常，而是 **422 + 结构化错误体**（`ValidationProblem` record 经 Jackson 序列化——`error` 说哪错了、`fix` 告诉怎么办），调用方拿到的永远是可解析的 JSON。路由前缀 `/demo06/**` 是全项目统一口径。

`demo/demo06/controller/PreTrialController.java`：

```java
package demo.demo06.controller;

import demo.demo06.service.OpinionValidationException;
import demo.demo06.service.PreTrialOpinion;
import demo.demo06.service.PreTrialService;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Mono;

@RestController
@RequestMapping("/demo06/pretrial")
public class PreTrialController {

    private final PreTrialService preTrialService;

    public PreTrialController(PreTrialService preTrialService) {
        this.preTrialService = preTrialService;
    }

    /** 材料文本 → 结构化预审意见（v1 不做上传/解析：材料以纯文本直传）。 */
    @PostMapping
    public Mono<PreTrialOpinion> pretrial(@RequestParam String applicationId,
                                          @RequestBody String materialText) {
        return preTrialService.preTrial(applicationId, materialText);
    }

    /** 校验失败的结构化出口（record + Jackson 序列化，代码里零手写 JSON）。 */
    public record ValidationProblem(String error, String fix) {}

    @ExceptionHandler(OpinionValidationException.class)
    public ResponseEntity<ValidationProblem> onInvalid(OpinionValidationException e) {
        return ResponseEntity.status(HttpStatus.UNPROCESSABLE_ENTITY)
                .body(new ValidationProblem(e.getMessage(), "模型输出未过语义校验：重试一次，或转人工预审"));
    }
}
```

**✅ 立即验证**（应用运行中，新起一个终端）：

```bash
curl -X POST "http://localhost:8081/demo06/pretrial?applicationId=SO-0001" \
  -H "Content-Type: text/plain" \
  -d "营业执照: 广州XX贸易有限公司，注册资本500万元，经营范围为纺织服装批发，成立满3年。流水: 公账月均回款 50 万元，年末 3 个月骤降至不足10万元。征信: 无逾期记录，负债率约45%，近期有1笔经营贷申请。"
```

预期输出（`PreTrialOpinion` 序列化，**字段结构必须与契约一致；各字段值因模型而异**）：

```json
{"applicationId":"SO-0001","riskLevel":"MEDIUM","confidence":0.72,"riskFactors":[{"dimension":"流水真实性","severity":"medium","evidence":"年末 3 个月骤降至不足10万元","description":"公账月均回款 50 万元，年末连续 3 个月骤降，现金流稳定性存疑"}],"missingMaterials":[],"summaryReason":"经营主体成立满 3 年且征信无逾期，但年末流水骤降需关注还款能力；建议进入人工详审。"}
```

再发一份缺失材料样本（只有营业执照、无流水无征信）：

```bash
curl -s -X POST "http://localhost:8081/demo06/pretrial?applicationId=SO-0002" \
  -H "Content-Type: text/plain" \
  -d "营业执照: 广州XX贸易有限公司，注册资本500万元，经营范围为纺织服装批发，成立满3年。" | grep -o "missingMaterials\":\[[^]]*\]"
# 预期输出（缺失维度归位，不臆造风险因子）：
# "missingMaterials":["流水","征信"]
```

#### 失败排查

404 → 启动类是否在 `demo.demo06` 包根（Controller 没被扫到）或路由漏了 `/demo06` 前缀；返回非 JSON → DeepSeek 偶发自由文本（System Prompt 约束被材料淹没），重试一次；响应迟迟不回且日志有 EventLoop 告警 → 漏了 `subscribeOn(Schedulers.boundedElastic())`。

---

### 步骤 5：意见复核出口（校验逻辑的接口可观察出口）

**三问**：①它是干什么的——接收一份预审意见、返回"过/不过"的复核结论，把 `validate` 从"LLM 链路里的暗桩"变成 curl 可验证、调用方可消费的端点（审批工作台 v3 展示意见前、审计回放 v4 复核历史意见，都会消费它）；②为什么此刻需要——`validate` 是纯内部逻辑，没有出口就无法按铁律用接口验证它（置信度越界/HIGH 无 high 因子由异常模型输出触发，没法靠普通材料 curl 稳定复现）；③为什么这么写——复用同一个 `validate` 方法（步骤 4 的 LLM 链路与本端点是同一套校验规则，不存在两套标准），异常在这里被翻译成 `ReviewVerdict` record 而不是 422——复核端点的语义是"我审了，结论是不通过"，不是请求出错。

在 `demo/demo06/controller/PreTrialController.java` **整类替换为**（新增 `ReviewVerdict` record + `review` 方法；其余与步骤 4 一致）：

```java
package demo.demo06.controller;

import demo.demo06.service.OpinionValidationException;
import demo.demo06.service.PreTrialOpinion;
import demo.demo06.service.PreTrialService;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Mono;

@RestController
@RequestMapping("/demo06/pretrial")
public class PreTrialController {

    private final PreTrialService preTrialService;

    public PreTrialController(PreTrialService preTrialService) {
        this.preTrialService = preTrialService;
    }

    /** 材料文本 → 结构化预审意见（v1 不做上传/解析：材料以纯文本直传）。 */
    @PostMapping
    public Mono<PreTrialOpinion> pretrial(@RequestParam String applicationId,
                                          @RequestBody String materialText) {
        return preTrialService.preTrial(applicationId, materialText);
    }

    /** 校验失败的结构化出口（record + Jackson 序列化，代码里零手写 JSON）。 */
    public record ValidationProblem(String error, String fix) {}

    @ExceptionHandler(OpinionValidationException.class)
    public ResponseEntity<ValidationProblem> onInvalid(OpinionValidationException e) {
        return ResponseEntity.status(HttpStatus.UNPROCESSABLE_ENTITY)
                .body(new ValidationProblem(e.getMessage(), "模型输出未过语义校验：重试一次，或转人工预审"));
    }

    /** 复核结论：pass + 一句理由（validate 的接口可观察出口）。 */
    public record ReviewVerdict(boolean pass, String reason) {}

    /** 提交一份预审意见做语义复核——confidence 越界 / HIGH 无 high 因子支撑在这里现形。 */
    @PostMapping("/review")
    public ReviewVerdict review(@RequestBody PreTrialOpinion opinion) {
        try {
            preTrialService.validate(opinion);
            return new ReviewVerdict(true, "通过语义校验");
        } catch (OpinionValidationException e) {
            return new ReviewVerdict(false, e.getMessage());
        }
    }
}
```

**✅ 立即验证**（重启应用后，三个样本各一发）：

```bash
# 样本 1：confidence 越界（1.5 不在 [0,1]）
curl -s -X POST "http://localhost:8081/demo06/pretrial/review" \
  -H "Content-Type: application/json" \
  -d '{"applicationId":"SO-TEST1","riskLevel":"LOW","confidence":1.5,"riskFactors":[],"missingMaterials":[],"summaryReason":"测试样本"}'
# 预期输出：
# {"pass":false,"reason":"confidence 越界: 1.5"}

# 样本 2：HIGH 等级但没有 high 风险因子支撑（唯一因子是 medium）
curl -s -X POST "http://localhost:8081/demo06/pretrial/review" \
  -H "Content-Type: application/json" \
  -d '{"applicationId":"SO-TEST2","riskLevel":"HIGH","confidence":0.9,"riskFactors":[{"dimension":"征信记录","severity":"medium","evidence":"近期有1笔经营贷申请","description":"测试描述"}],"missingMaterials":[],"summaryReason":"测试样本"}'
# 预期输出：
# {"pass":false,"reason":"HIGH 等级必须至少有一个 high 风险因子支撑"}

# 样本 3：合规意见（MEDIUM + medium 因子，数值均在界内）
curl -s -X POST "http://localhost:8081/demo06/pretrial/review" \
  -H "Content-Type: application/json" \
  -d '{"applicationId":"SO-TEST3","riskLevel":"MEDIUM","confidence":0.72,"riskFactors":[{"dimension":"流水真实性","severity":"medium","evidence":"年末 3 个月骤降至不足10万元","description":"现金流稳定性存疑"}],"missingMaterials":[],"summaryReason":"测试样本"}'
# 预期输出：
# {"pass":true,"reason":"通过语义校验"}
```

#### 失败排查

样本 1 返回 400 参数错误 → `confidence` 传成了字符串（JSON 数字不要加引号）；三个样本全 `pass:true` → 复用方法不是 `validate`（复核逻辑与 LLM 链路脱钩成两套标准了，回查整类替换是否漏改）。

---

### 步骤 6：验收自查（冒烟 + 人工核对清单）

**为什么**：此刻闭环是通的，但没有任何东西阻止下一个改动把它弄脏。学习态不引入测试框架（验证一律走接口三出口：curl / grep 日志 / 指标），改用**两项收口动作**：

① **启动即全量冒烟**：重启应用，下面的命令序列就是预审闭环健康度的接口证明——任何一处装配断裂（Bean 缺失/路由丢失/校验脱钩）都会在这一串里爆掉：

```bash
# 链路冒烟：端到端一份 + 缺失样本归位 + 复核三态
curl -s -o /dev/null -w "pretrial=%{http_code}\n" -X POST "http://localhost:8081/demo06/pretrial?applicationId=SO-SMOKE" \
  -H "Content-Type: text/plain" -d "营业执照: 成立满3年，注册资本500万元。流水: 月均回款50万元。征信: 无逾期。"
curl -s -X POST "http://localhost:8081/demo06/pretrial?applicationId=SO-SMOKE2" \
  -H "Content-Type: text/plain" -d "营业执照: 成立满3年。" | grep -c missingMaterials
curl -s -X POST "http://localhost:8081/demo06/pretrial/review" -H "Content-Type: application/json" \
  -d '{"applicationId":"SO-T","riskLevel":"LOW","confidence":1.5,"riskFactors":[],"missingMaterials":[],"summaryReason":"t"}'
# 预期输出（三行）：
# pretrial=200
# 1
# {"pass":false,"reason":"confidence 越界: 1.5"}
```

② **人工核对清单**（验收前过一遍，违反任意一条即回改）：

- [ ] 所有端点带 `/demo06` 前缀；`@RestController` 类名以 `Controller` 结尾
- [ ] Controller 只做参数接收与转发，业务逻辑全部在 `service/`
- [ ] service 单实现直接写真实业务类，无 interface+impl
- [ ] 代码里零手写 JSON 字符串（契约/错误体/复核结论全 record + Jackson；curl 命令里的 JSON 字面量不算）
- [ ] 阻塞调用全部隔离在 `boundedElastic`（EventLoop 上无 block）
- [ ] 全篇零 `src/test`（校验逻辑的验证走 `/review` 端点，不写单元测试）

**✅ 立即验证**：上面的冒烟命令即本步验证（三行全中 = 闭环在运行期成立）。

#### 失败排查

`pretrial=500` 且日志有 `NoSuchBeanDefinitionException` → 某注入无实现 Bean（回查步骤 3）；`grep -c missingMaterials` 为 0 → 缺失样本被臆造出了风险因子（回查 System Prompt 规则 2）。

---

## 5. 验收标准（v1 收口）

| # | 验收项 | 标准 |
|---|--------|------|
| 1 | 结构化成功率 | 100 份样本材料，JSON 解析 + 语义校验通过率 ≥ 95%（失败样本走 422 出口，不是 500） |
| 2 | 证据可回溯 | 抽检风险因子 evidence 字段能在材料原文中定位（步骤 4 断言 2） |
| 3 | 缺失归位 | 材料缺失的维度进 missingMaterials，不臆造风险因子（步骤 4 缺失样本 curl） |
| 4 | 无终审越权 | 输出中无"批准/拒绝"最终决定表述，只有建议等级（System Prompt 规则 3 + 人工抽检） |
| 5 | 校验可验证 | `/demo06/pretrial/review` 三样本（越界/不一致/合规）输出与预期逐字一致（步骤 5） |

## 6. 本迭代的 ADR 落点

v1 的关键取舍已在 00 篇预录 ADR 中定型，本迭代是它们的**首次代码落地**，不新开编号（保持 12 篇总账 101-136 连续闭合）：

| 关联 ADR | 在 v1 的落点 |
|----------|-------------|
| ADR-104（结构化结论比对） | 输出契约 `PreTrialOpinion` schema 先行（步骤 2）——v5 字段级比对与 v4 回放全部消费此契约 |
| ADR-101（终审人工） | System Prompt 规则 3「只做预审建议」（步骤 3）+ 验收项 4 的无越权核验 |

完整总账见 [12-ADR架构决策记录.md](12-ADR架构决策记录.md)。

## 7. v1 的痛点

跑通一周后，两类问题浮现：

1. **置信度是"自由心证"**——LLM 报 0.9 的建议照样出错，报 0.5 的有时很准。预审意见缺少**可操作的分级机制**：什么级别的建议可以进快速通道、什么级别必须转人工？——v2 解决
2. **没有人工环节**——信贷员直接拿 HIGH 建议当结论用，监管红线（终审必须人工）形同虚设——v3 的核心痛点

## 8. 总结

| 概念 | 一句话 |
|------|--------|
| 输出契约 | 先定义 PreTrialOpinion schema 再写代码——schema 是风控系统的 API |
| 结构化输出 | `entity(Class)` 真实重载（javap 实证）；`EntityParamSpec` 仅 `useProviderStructuredOutput()`/`validateSchema()`，无 `maxAttempts()` |
| 阻塞桥接 | `Mono.fromCallable(...).subscribeOn(boundedElastic)`，绝不阻塞 EventLoop |
| 分层信任 | 框架管格式（entity），业务管语义（validate）——且 validate 有 `/review` 接口出口，不是暗桩 |

## 9. 全篇回归验证

**前置条件**：步骤 1-6 各步验证均通过。

| # | 操作 | 预期（PASS 判据） |
|---|------|------------------|
| 1 | `mvn clean compile` | `BUILD SUCCESS`——契约/服务/入口三层无编译错误 |
| 2 | 步骤 6 冒烟序列连发 3 轮 | 三轮输出逐字一致——最小闭环稳定（跨请求一致性） |
| 3 | 缺失材料样本 + 完整材料样本混合发 | missingMaterials 归位与风险因子识别互不串扰（跨样本回归） |
| 4 | `/review` 三样本重放 | 越界/不一致/合规三态输出不变（校验规则未被后续改动漂移） |

#### 失败排查

①间歇性 JSON 解析失败 → DeepSeek 偶发非 JSON 输出，属验收项 1 的成功率统计范围，必要时收紧 System Prompt；②连发后线程数异常增长 → 确认 boundedElastic 桥接未丢；③review 结果与步骤 5 记录不一致 → 校验规则被本篇之后的改动漂移，回查 `validate` 方法。

→ [02-置信度与风险分级.md](02-置信度与风险分级.md)
