# 项目 06：金融风控 Agent 系统 — 03-HITL 审批流

> **定位**：本项目的技术核心——把"终审必须人工"从流程约定升级为**架构强制**：终审动作建模为工具，ToolCallingManager 装饰器在"模型发出工具调用意图"与"工具真正执行"之间插入人工闸门。学习态不引入任何外部依赖：审批单存内存 Map（TTL 惰性过期），批准即放行；JDBC Checkpoint 持久化、核心信贷系统执行器、24h 超时升级全部放 §6「生产态升级」。
>
> **本篇组织 = 步骤流**：5 个步骤，每步一小段代码 + `✅ 立即验证`（完整 curl + 预期输出原文 + 一行失败排查，内联本步）。**抄完一步、跑一步、看到效果，再进下一步**。所有类只在被使用的步骤出现。
>
> 「遇到阻塞？→ [教程 04-企业级架构主干/08-Human-in-the-Loop与审批流 全篇]、[教程 08-架构师进阶/06-长任务持久化与中断恢复 §Checkpoint]；工具与装饰器 API 以 [附录 05-SpringAI2-API基准/02-Tool与Observation真实API] 为准（本地 jar javap 实证）」

---

## 1. 需求与上一版痛点（四问）

| 问 | 答 |
|----|----|
| **新增了什么需求** | ① 终审动作工具化 + 拦截层强制挂起 ② 审批工作台 API（待办/详情/决定） ③ 审批决策全量留痕（成对日志行 + 单据回填） |
| **影响了哪些模块** | 工具执行层（新增 ToolCallingManager 装饰器）、新增审批引擎（ApprovalService/ApprovalStore）、新增两个 Controller（审批工作台 + 终审对话入口） |
| **架构如何演进** | "转人工"从标签升级为架构强制：终审工具被装饰器拦截，人工批准才真正执行 |
| **上一版痛点是什么** | 02 篇 §6："转人工"只是 RoutingDecision 上的一个标签，无强制闸门；挂起状态易丢失 |

| v2 痛点 | 本篇对策 |
|---------|---------|
| "转人工"只是标签，无强制闸门 | 终审动作工具化 + 装饰器按审批状态强制分流（挂起/放行/封死/重发起） |
| 挂起期间状态易丢失 | 审批单建成**不可变 record 快照**（全字段一次成型），学习态内存 Map 存储；跨重启持久化是生产态硬要求（§6，ADR-111） |

### 1.1 本篇结构与目录说明

本篇结束时你会建成的结构（**代码按步骤逐步出现，不要提前抄**）：

```
demo.demo06
├── controller/                # 对外 REST 薄壳（只做参数转换并引用 service）
│   ├── ApprovalController.java      # 步骤 1：/demo06/approvals 审批工作台（待办/详情/决定）
│   └── FinalReviewController.java   # 步骤 2：/demo06/final-review/chat 终审对话入口
├── service/                   # 业务实现（单实现直接写类，不建 interface+impl）
│   ├── ApprovalStatus.java          # 步骤 1：审批状态机枚举（§2.1 契约）
│   ├── ApprovalRecord.java          # 步骤 1：审批单 record（不可变快照）
│   ├── ApprovalService.java         # 步骤 1 查询侧 → 步骤 3 挂起侧 → 步骤 4 决定侧（增量演化）
│   ├── ApprovalStore.java           # 步骤 1 内存库 → 步骤 3 写侧 → 步骤 4 决定 → 步骤 5 惰性过期
│   └── FinalReviewService.java      # 步骤 2 终审对话业务 → 步骤 3 增加挂起异常转换
├── config/                    # 本模块装配
│   └── HumanApprovalConfig.java     # 步骤 2 工具暴露+终审 ChatClient → 步骤 3 加装饰器 Bean
└── tool/                      # Spring AI 工具层（危险工具 + 闸门 + 挂起异常）
    ├── FinalDecisionTools.java      # 步骤 2：@Tool 终审动作工具（危险）
    ├── HumanApprovalToolManager.java # 步骤 3：审批闸门（装饰 ToolCallingManager，ADR-102）
    ├── ApprovalPendingException.java # 步骤 3：挂起受控异常（ADR-108）
    ├── FinalDecisionArgs.java        # 步骤 3：工具入参实体（装饰器解析用）
    └── RejectionPayload.java         # 步骤 3：拒绝回执实体（封死通道用）
```

### 1.2 本节核对（四问与结构）

- [ ] 两条 v2 痛点与对策一一对应（闸门强制 / 快照建模+持久化放生产态），无孤儿对策
- [ ] 目录树每个目录与文件都能说出"哪一步出现、干什么用"，且与后续步骤实际顺序一致

## 2. 为什么拦截点是 ToolCallingManager 装饰器

> 这是本项目最重要的架构决策（ADR-102，00 篇 §5 预录），也是对早期方案的修正。

```mermaid
flowchart TB
    subgraph CLIENT["ChatClient 调用边界"]
        A["prompt().call()"] --> B["ChatModel<br/>产出工具调用意图"]
        B --> C{"有工具调用意图?"}
        C -- 是 --> D["ToolCallingManager<br/>执行工具"]
        D --> E["结果回填<br/>继续生成"]
        C -- 否 --> F["最终响应"]
    end

    ADV["Advisor 层"] -. "环绕整个调用边界<br/>看不到 D 这个时点" .- CLIENT
    TCM["审批闸门装饰器<br/>正好插在 C 与 D 之间"] -. 拦截 .- D

    style TCM fill:#c8e6c9
    style ADV fill:#ffebee
```

**Advisor 层拦不到"工具意图返回后、工具执行前"**——它环绕的是整个 ChatClient 调用，工具执行发生在 ChatModel 内部的循环里。早期方案试图在 Advisor 里检查 toolCalls 并挂起，机制上不成立（[教程 03-React前端与AgenticUI/04-流式工具调用与事件协议 §4.1] 的结论，本篇是该结论的完整落地）。

**真实接口（2.0.0 本地 jar javap 实证）**：`ToolCallingManager` 在 `org.springframework.ai.model.tool` 包，只有两个抽象方法——`resolveToolDefinitions(ToolCallingChatOptions)` 与 `executeToolCalls(Prompt, ChatResponse)`。**注意：`executeToolCalls` 的第二个参数是 `ChatResponse` 而非工具清单**——工具调用意图要从 `ChatResponse.getResults()` 的 `Generation` 里取（`generation.getOutput().getToolCalls()`）。

**装饰器怎么"接管"工具循环（装配链实证，2.0.0 sources jar）**：本篇步骤 3 声明的装饰器 Bean 能全局生效，靠的是自动配置的两处让位——

1. `ToolCallingAutoConfiguration` 里默认实现的 `toolCallingManager` Bean 标注 `@ConditionalOnMissingBean`：我们声明同类型 Bean 后它**自动让位**，容器内 ToolCallingManager 唯一（因此无需 `@Primary`）
2. `ChatClientAutoConfiguration` 的 `toolCallingAdvisorBuilder` 标注 `@ConditionalOnBean(ToolCallingManager.class)`：它注入容器里唯一的 ToolCallingManager（= 我们的装饰器）来构建 `ToolCallingAdvisor`，而每个 `ChatClient.Builder` 自动携带该 advisor——**工具循环天然经过装饰器，一行手动挂接代码都不用写**

### 2.1 审批状态机（契约设计）

```mermaid
stateDiagram-v2
    [*] --> PENDING: 首次提交 submit_final_decision（挂起）
    PENDING --> APPROVED: 审批员批准（decide APPROVE）
    PENDING --> REJECTED: 审批员拒绝（decide REJECT）
    PENDING --> EXPIRED: 超过 TTL 未处理（惰性过期）
    APPROVED --> [*]: 放行——工具真正执行
    REJECTED --> [*]: 封死——再提交回"人工否决"（ADR-109）
    EXPIRED --> PENDING: 退回重发起——再提交生成新单（ADR-110）
```

**失败安全（ADR-110）**：EXPIRED **不自动通过、不自动拒绝**——过期单退回信贷员，模型再提交时装饰器放行它重新挂起（生成**新 approvalId 的新单**，旧单留档）。注意 EXPIRED 分支**不能**回"已存在的 approvalId"——那会把过期申请永久死锁，这是本状态机与常见误写的分界点。

**超时升级**（[教程 04-企业级架构主干/08-Human-in-the-Loop与审批流 §6 超时升级机制]）：生产态 PENDING 超 24h 升级通知审批主管、超 72h 置 EXPIRED（§6）；学习态用可配置 TTL + 惰性过期（步骤 5）。

### 2.2 本节核对（拦截点与状态机）

- [ ] 能不看正文说出 Advisor 拦不到的理由（环绕整个 ChatClient 调用边界，工具执行发生在 ChatModel 内部循环）
- [ ] `ToolCallingManager` 两个抽象方法签名与步骤 3 代码一致；"装饰器 Bean 无需 @Primary"能说出 `@ConditionalOnMissingBean` 让位机制
- [ ] 状态机五值与步骤 1 `ApprovalStatus` 枚举一一对应；EXPIRED 走"新单重发起"而非死锁

## 3. 步骤流（抄一步、跑一步）

> 启动命令统一为 `mvn spring-boot:run -Dspring-boot.run.profiles=demo06`（00 篇两段式配置，端口 8081）。`DEEPSEEK_API_KEY` 需已 export。

### 步骤 1：审批单与审批库（查询侧先立起来）

**为什么**：闸门挂起要有"单"可挂、审批工作台要有"单"可看——所以第一步把**审批单据模型**与**查询出口**立起来，让后续每一步的写侧动作都有接口可观察。三个设计决定：① `ApprovalRecord` 是**不可变 record 快照**，字段一次成型（§2.1 契约先行，与 01 篇 PreTrialOpinion 同一纪律）——批准/拒绝不是"改字段"而是经 `updateDecision` 重建新 record，天然防"半改状态"；② `ApprovalStatus` 显式建模五种状态，挂起不是终态、过期也不是决定；③ store 单实现直接写类（统一形态禁止 interface+impl），学习态用 `ConcurrentHashMap`，生产态换 JDBC 只动这一个类（§6）。本步的 Store 只有查询方法——写侧方法在步骤 3 被挂起引擎用到时才加（零提前）。

`demo/demo06/service/ApprovalStatus.java`：

```java
package demo.demo06.service;

/** 审批状态机（§2.1）：挂起不是终态，过期也不是决定。 */
public enum ApprovalStatus {
    NONE,      // 无审批记录（首次挂起前的兜底态，不落库）
    PENDING,   // 挂起等待人工
    APPROVED,  // 已批准（放行后工具真正执行）
    REJECTED,  // 已拒绝（工具通道对该申请封死，ADR-109）
    EXPIRED    // 超时过期（退回信贷员重新发起，不自动通过/不自动拒绝，ADR-110）
}
```

`demo/demo06/service/ApprovalRecord.java`：

```java
package demo.demo06.service;

import java.time.Instant;

/** 审批单（不可变快照）：决定经 store.updateDecision 重建新 record，防"半改状态"。 */
public record ApprovalRecord(
        String approvalId,          // 审批单号（UUID）
        String applicationId,       // 申请编号（同一申请的定位键）
        String toolName,            // 被挂起的工具名（submit_final_decision）
        String toolCallArguments,   // 被挂起的工具入参（线格式 JSON 字符串，由 record 序列化产出）
        ApprovalStatus status,      // PENDING / APPROVED / REJECTED / EXPIRED
        String approver,            // 审批人（决定后回填）
        String remark,              // 审批备注（决定后回填）
        Instant createdAt,          // 挂起时间（超时计算的起点）
        Instant decidedAt           // 决定时间（未决定为 null）
) {}
```

`demo/demo06/service/ApprovalStore.java`（本步只有查询；写侧在步骤 3/4 按需增量）：

```java
package demo.demo06.service;

import org.springframework.stereotype.Component;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** 审批库（学习态内存实现）：审批单存内存 Map，生产态换 JDBC Checkpoint 存储（§6，ADR-111）。 */
@Component
public class ApprovalStore {

    private final Map<String, ApprovalRecord> records = new ConcurrentHashMap<>();

    /** 挂起中的单据（审批工作台待办列表，按挂起时间排序）。 */
    public List<ApprovalRecord> listPending() {
        return records.values().stream()
                .filter(r -> r.status() == ApprovalStatus.PENDING)
                .sorted(Comparator.comparing(ApprovalRecord::createdAt))
                .toList();
    }
}
```

`demo/demo06/service/ApprovalService.java`（本步只有查询转发；挂起/决定在步骤 3/4 增量）：

```java
package demo.demo06.service;

import org.springframework.stereotype.Service;

import java.util.List;

/** 审批引擎：本步只有待办查询；挂起侧步骤 3、决定侧步骤 4 增量。 */
@Service
public class ApprovalService {

    private final ApprovalStore store;

    public ApprovalService(ApprovalStore store) {
        this.store = store;
    }

    /** 待办列表（工作台首页）。 */
    public List<ApprovalRecord> listPending() {
        return store.listPending();
    }
}
```

`demo/demo06/controller/ApprovalController.java`（最薄壳：只转发，业务在 service）：

```java
package demo.demo06.controller;

import demo.demo06.service.ApprovalRecord;
import demo.demo06.service.ApprovalService;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** 审批工作台 API（/demo06/approvals）。 */
@RestController
@RequestMapping("/demo06/approvals")
public class ApprovalController {

    private final ApprovalService approvalService;

    public ApprovalController(ApprovalService approvalService) {
        this.approvalService = approvalService;
    }

    /** 待办列表：挂起中的审批单。 */
    @GetMapping
    public List<ApprovalRecord> pending() {
        return approvalService.listPending();
    }
}
```

**✅ 立即验证**：

```bash
curl http://localhost:8081/demo06/approvals
# 预期输出（库还没有写侧，永远空列表）：
# []
```

#### 失败排查

404 → 启动类不在 `demo.demo06` 包根（组件扫描没盖住 controller 包）。

---

### 步骤 2：终审动作工具化（先看"无闸门"的裸奔）

**为什么**：v2 的"转人工"是标签，**标签拦不住**——信贷员拿 HIGH 建议照样能口头提交。把"提交终审"从自然语言里摘出来建模为 `@Tool` 工具，它就有了精确的拦截时点（工具调用意图返回后、执行前）。本步先**不装闸门**把裸奔版跑通——你会亲眼看到"危险动作没有任何人工环节直接执行了"，这正是下一步要堵死的洞。三问补齐：① 工具方法体只承载"放行路径"的执行（学习态返回示意回执 record，零手写 JSON）；② `MethodToolCallbackProvider` 是 `@Tool` 注解暴露为工具的显式 Bean（2.0.0 真实要求，javap 实证 `builder().toolObjects(Object...)`）；③ `finalReviewChatClient` 与 01 篇预审 client 是两个同类型 Bean，注入必须 `@Qualifier` 按名限定，否则启动报歧义。

`demo/demo06/tool/FinalDecisionTools.java`：

```java
package demo.demo06.tool;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

/** 终审动作工具（危险）：真正执行只发生在审批批准放行之后。 */
@Component
public class FinalDecisionTools {

    /** 终审提交回执（学习态示意；生产态由核心信贷系统返回，§6）。 */
    public record ApprovalReceipt(String applicationId, String decision, String status) {}

    @Tool(name = "submit_final_decision",
          description = "提交信贷终审决定。这是危险操作，受人工审批闸门管控：审批通过后才真正执行。")
    public ApprovalReceipt submitFinalDecision(
            @ToolParam(description = "申请编号") String applicationId,
            @ToolParam(description = "决定：APPROVE 或 REJECT") String decision,
            @ToolParam(description = "决策理由摘要") String reason) {
        // 只有闸门 APPROVED 放行才会执行到这里（本步裸奔期例外，下一堵上）
        return new ApprovalReceipt(applicationId, decision, "SUBMITTED");
    }
}
```

`demo/demo06/config/HumanApprovalConfig.java`（本步只有工具暴露 + 终审 ChatClient；步骤 3 整类替换加装饰器 Bean）：

```java
package demo.demo06.config;

import demo.demo06.tool.FinalDecisionTools;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 终审 Agent 装配（本模块自己的 config）：工具暴露 + 终审 ChatClient。 */
@Configuration
public class HumanApprovalConfig {

    /** @Tool 注解暴露为工具需显式 ToolCallbackProvider Bean（2.0.0 真实要求）。 */
    @Bean
    public MethodToolCallbackProvider finalDecisionToolProvider(FinalDecisionTools tools) {
        return MethodToolCallbackProvider.builder().toolObjects(tools).build();
    }

    /** 终审对话 ChatClient：挂终审工具；与 01 篇预审 client 双 Bean 并存，注入处须 @Qualifier。 */
    @Bean
    public ChatClient finalReviewChatClient(ChatClient.Builder builder,
                                            MethodToolCallbackProvider finalDecisionToolProvider) {
        return builder
                .defaultSystem("""
                        你是小微企业信贷终审助手，配合审批员完成终审提交。
                        规则：
                        1. 提交终审必须调用 submit_final_decision 工具，禁止口头宣称已提交
                        2. 工具入参：applicationId 用审批员给出的申请编号，decision 只能是 APPROVE 或 REJECT，reason 摘要决策依据
                        3. 该工具受人工审批闸门管控：被挂起或被否决都是正常流程结果，如实转述，不要重复提交、不要换措辞绕过
                        """)
                .defaultTools(finalDecisionToolProvider)   // 2.0.0 真实重载：defaultTools(Object...)
                .build();
    }
}
```

`demo/demo06/service/FinalReviewService.java`（本步无闸门转换；步骤 3 整类替换加 onErrorResume）：

```java
package demo.demo06.service;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/** 终审对话业务：审批员指令 → ChatClient（阻塞调用桥接 boundedElastic，不占 EventLoop）。 */
@Service
public class FinalReviewService {

    private final ChatClient chatClient;

    public FinalReviewService(@Qualifier("finalReviewChatClient") ChatClient chatClient) {
        this.chatClient = chatClient;
    }

    /** 终审对话：闸门生效后，挂起异常在本层转为 PENDING_APPROVAL 响应（步骤 3）。 */
    public Mono<ChatReply> review(String applicationId, String message) {
        return Mono.fromCallable(() -> {
                    String content = chatClient.prompt()
                            .user("申请编号：" + applicationId + "\n审批员指令：" + message)
                            .call()
                            .content();
                    return new ChatReply("RESPONSE", null, content);
                })
                .subscribeOn(Schedulers.boundedElastic());
    }

    /** 终审对话响应：挂起时 status=PENDING_APPROVAL 且带 approvalId，content 为 null。 */
    public record ChatReply(String status, String approvalId, String content) {}
}
```

`demo/demo06/controller/FinalReviewController.java`：

```java
package demo.demo06.controller;

import demo.demo06.service.FinalReviewService;

import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Mono;

/** 终审对话入口（/demo06/final-review/chat），薄壳转发。 */
@RestController
@RequestMapping("/demo06/final-review")
public class FinalReviewController {

    private final FinalReviewService reviewService;

    public FinalReviewController(FinalReviewService reviewService) {
        this.reviewService = reviewService;
    }

    public record ReviewRequest(String applicationId, String message) {}

    @PostMapping("/chat")
    public Mono<FinalReviewService.ChatReply> chat(@RequestBody ReviewRequest req) {
        return reviewService.review(req.applicationId(), req.message());
    }
}
```

**✅ 立即验证**（裸奔版——危险动作直接执行，**没有任何人工环节**）：

```bash
curl -s -X POST "http://localhost:8081/demo06/final-review/chat" \
  -H "Content-Type: application/json" \
  -d '{"applicationId":"SO-0001","message":"调用工具提交终审决定 APPROVE"}'
# 预期输出（content 文案因模型而异，关键是 status=RESPONSE 且回执出现——没有挂起、没有审批员）：
# {"status":"RESPONSE","approvalId":null,"content":"已调用 submit_final_decision 提交终审：申请 SO-0001 决定 APPROVE，回执 SUBMITTED。"}
```

#### 失败排查

模型口头回复不调工具 → 话术点名工具名（如上）后重试；content 里无 SUBMITTED → 工具没挂上（核对 `finalDecisionToolProvider` 是否传给 `defaultTools`）。

> 这一条 `status=RESPONSE` 就是 v2 痛点的代码级暴露：**终审提交没有任何强制人工环节**。下一步装闸门。

---

### 步骤 3：审批闸门（挂起）——装饰器拦截

**为什么**：闸门插在"工具意图返回后、执行前"（§2，ADR-102）。五个新角色各司其职：① `ApprovalPendingException` 是**受控异常**——挂起必须立刻中断生成流，"继续跑但工具不执行"会诱导 LLM 幻觉出执行结果（ADR-108）；② Store 增加写侧（save/按申请查），挂起引擎才有处落单；③ `ApprovalService` 挂起侧：`suspend` 建单 + 打审批通知日志行、`statusFor` 是装饰器分流的依据、`currentApprovalId` 保证同一申请重复提交只认一张单；④ `HumanApprovalToolManager` 装饰器按审批状态四路分流（挂起/维持挂起/放行/封死/过期重发起）；⑤ `FinalReviewService` 增量把挂起异常转为 `PENDING_APPROVAL` 响应。解析工具入参用 `FinalDecisionArgs` record 反序列化（零手写 JSON；Jackson 3 的 `readValue` 抛未受检 `JacksonException`）。

```mermaid
sequenceDiagram
    participant AP as 审批员
    participant C as FinalReviewController
    participant S as FinalReviewService
    participant G as 审批闸门装饰器
    participant ST as ApprovalStore
    AP->>C: POST /demo06/final-review/chat
    C->>S: review(applicationId, message)
    S->>G: ChatClient 触发 submit_final_decision
    G->>ST: save(PENDING 审批单)
    Note over G: 抛 ApprovalPendingException（ADR-108 中断生成流）
    G-->>S: 挂起异常（携带 approvalId）
    S-->>C: ChatReply(status=PENDING_APPROVAL, approvalId)
    C-->>AP: 挂起响应（不再是裸奔的 RESPONSE）
```

`demo/demo06/tool/ApprovalPendingException.java`：

```java
package demo.demo06.tool;

/** 审批挂起受控异常（ADR-108）：中断当前生成流。挂起不是错误，但必须立刻停止"自动继续"。 */
public class ApprovalPendingException extends RuntimeException {

    private final String approvalId;

    public ApprovalPendingException(String approvalId) {
        super("终审提交已挂起等待人工审批: " + approvalId);
        this.approvalId = approvalId;
    }

    public String getApprovalId() {
        return approvalId;
    }
}
```

`demo/demo06/tool/FinalDecisionArgs.java`：

```java
package demo.demo06.tool;

/** 终审工具入参实体：LLM 传来的 arguments 线格式 JSON 反序列化成它（record + Jackson，零手写解析）。 */
public record FinalDecisionArgs(String applicationId, String decision, String reason) {}
```

`demo/demo06/tool/RejectionPayload.java`：

```java
package demo.demo06.tool;

/** 拒绝回执：封死通道时回填给模型的工具响应（record 序列化产出，零手写 JSON 字符串）。 */
public record RejectionPayload(boolean rejectedByHuman, String message) {}
```

`demo/demo06/service/ApprovalStore.java` **整类替换为**（本步新增 save / findByApplicationId；`findById` 与 `updateDecision` 步骤 4 才用到，届时再加）：

```java
package demo.demo06.service;

import org.springframework.stereotype.Component;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/** 审批库（学习态内存实现）：审批单存内存 Map，生产态换 JDBC Checkpoint 存储（§6，ADR-111）。 */
@Component
public class ApprovalStore {

    private final Map<String, ApprovalRecord> records = new ConcurrentHashMap<>();

    /** 挂起中的单据（审批工作台待办列表，按挂起时间排序）。 */
    public List<ApprovalRecord> listPending() {
        return records.values().stream()
                .filter(r -> r.status() == ApprovalStatus.PENDING)
                .sorted(Comparator.comparing(ApprovalRecord::createdAt))
                .toList();
    }

    /** 保存新单（挂起时调用；approvalId 是主键）。 */
    public void save(ApprovalRecord record) {
        records.put(record.approvalId(), record);
    }

    /** 按申请编号查最新一单（同一申请重复提交只认最新单）。 */
    public Optional<ApprovalRecord> findByApplicationId(String applicationId) {
        return records.values().stream()
                .filter(r -> r.applicationId().equals(applicationId))
                .max(Comparator.comparing(ApprovalRecord::createdAt));
    }
}
```

`demo/demo06/service/ApprovalService.java` **整类替换为**（本步新增挂起侧三方法；决定侧步骤 4 增量）：

```java
package demo.demo06.service;

import lombok.extern.slf4j.Slf4j;

import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** 审批引擎：本步只有挂起侧；决定侧步骤 4 增量。 */
@Slf4j
@Service
public class ApprovalService {

    private final ApprovalStore store;

    public ApprovalService(ApprovalStore store) {
        this.store = store;
    }

    /** 挂起：建 PENDING 单 + 审批通知日志行（APPROVAL_ASKED，04 篇并入哈希链审计）。 */
    public String suspend(String applicationId, ToolCall call) {
        String approvalId = UUID.randomUUID().toString();
        store.save(new ApprovalRecord(approvalId, applicationId, call.name(), call.arguments(),
                ApprovalStatus.PENDING, null, null, Instant.now(), null));
        log.info("[APPROVAL_ASKED] approvalId={} applicationId={} tool={} args={}",
                approvalId, applicationId, call.name(), call.arguments());
        return approvalId;
    }

    /** 查审批状态：无单返回 NONE（装饰器据此走首次挂起）。 */
    public ApprovalStatus statusFor(String applicationId) {
        return store.findByApplicationId(applicationId)
                .map(ApprovalRecord::status)
                .orElse(ApprovalStatus.NONE);
    }

    /** 当前单号：同一申请重复提交回同一张单（审批员只处理一张）。 */
    public String currentApprovalId(String applicationId) {
        return store.findByApplicationId(applicationId)
                .map(ApprovalRecord::approvalId)
                .orElseThrow(() -> new IllegalStateException("无挂起审批: " + applicationId));
    }

    /** 待办列表（工作台首页）。 */
    public List<ApprovalRecord> listPending() {
        return store.listPending();
    }
}
```

`demo/demo06/tool/HumanApprovalToolManager.java`（**本篇核心**，整类一次给出）：

```java
package demo.demo06.tool;

import demo.demo06.service.ApprovalService;
import demo.demo06.service.ApprovalStatus;
import tools.jackson.databind.ObjectMapper;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage.ToolResponse;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.model.tool.ToolExecutionResult;
import org.springframework.ai.tool.definition.ToolDefinition;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * 审批闸门：装饰 ToolCallingManager（ADR-102 落点——工具意图返回后、执行前）。
 * 命中危险工具 submit_final_decision 时按审批状态分流：挂起/维持挂起/放行/封死/过期重发起。
 */
public class HumanApprovalToolManager implements ToolCallingManager {

    /** 危险工具清单：命中即进审批分流（新增危险工具只改这里）。 */
    private static final Set<String> DANGEROUS_TOOLS = Set.of("submit_final_decision");

    private final ToolCallingManager delegate;
    private final ApprovalService approvalService;
    private final ObjectMapper objectMapper;

    public HumanApprovalToolManager(ToolCallingManager delegate, ApprovalService approvalService,
                                    ObjectMapper objectMapper) {
        this.delegate = delegate;
        this.approvalService = approvalService;
        this.objectMapper = objectMapper;
    }

    @Override
    public List<ToolDefinition> resolveToolDefinitions(ToolCallingChatOptions chatOptions) {
        return delegate.resolveToolDefinitions(chatOptions);
    }

    @Override
    public ToolExecutionResult executeToolCalls(Prompt prompt, ChatResponse chatResponse) {
        AssistantMessage assistantMessage = chatResponse.getResults().stream()
                .filter(g -> !g.getOutput().getToolCalls().isEmpty())
                .map(Generation::getOutput)
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("模型没有请求任何工具调用"));
        for (ToolCall call : assistantMessage.getToolCalls()) {
            if (!DANGEROUS_TOOLS.contains(call.name())) {
                continue;
            }
            FinalDecisionArgs args = parseArgs(call.arguments());
            ApprovalStatus status = approvalService.statusFor(args.applicationId());
            switch (status) {
                case APPROVED -> { /* 已批准：放行，真正提交交给 delegate 执行 */ }
                case REJECTED -> {   // 封死：回"人工否决"工具结果，Agent 不得再提交（ADR-109）
                    return rejectedResult(prompt, assistantMessage, call);
                }
                case NONE -> {       // 首次提交：挂起（ADR-108）
                    throw new ApprovalPendingException(approvalService.suspend(args.applicationId(), call));
                }
                case PENDING -> {    // 已挂起待批：维持挂起，回同一张单
                    throw new ApprovalPendingException(approvalService.currentApprovalId(args.applicationId()));
                }
                case EXPIRED -> {    // 过期退回：允许重新发起新单（ADR-110 失败安全，防死锁）
                    throw new ApprovalPendingException(approvalService.suspend(args.applicationId(), call));
                }
            }
        }
        return delegate.executeToolCalls(prompt, chatResponse);
    }

    private FinalDecisionArgs parseArgs(String argumentsJson) {
        try {
            return objectMapper.readValue(argumentsJson, FinalDecisionArgs.class);
        } catch (Exception e) {
            throw new IllegalArgumentException("终审工具参数解析失败，须含字符串字段 applicationId/decision/reason", e);
        }
    }

    /** 拒绝回执作为工具响应回填给模型（结构 record 序列化，returnDirect=false 继续生成）。 */
    private ToolExecutionResult rejectedResult(Prompt prompt, AssistantMessage assistantMessage, ToolCall call) {
        RejectionPayload payload = new RejectionPayload(true, "人工否决：终审提交被审批员拒绝，禁止再次提交");
        ToolResponse response = new ToolResponse(call.id(), call.name(), writeJson(payload));
        ToolResponseMessage responseMessage = ToolResponseMessage.builder()
                .responses(List.of(response))
                .build();
        List<Message> history = new ArrayList<>(prompt.getInstructions());
        history.add(assistantMessage);
        history.add(responseMessage);
        return ToolExecutionResult.builder()
                .conversationHistory(history)
                .returnDirect(false)
                .build();
    }

    private String writeJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalStateException("审批回执序列化失败", e);
        }
    }
}
```

> **API 真实性标注**（全部本地 jar javap 实证，2.0.0）：`executeToolCalls(Prompt, ChatResponse)` 是真实签名；`ToolCall` 是 `AssistantMessage.ToolCall`（record：`id/type/name/arguments`）；`ToolResponse(id, name, responseData)` 三参 record；`ToolResponseMessage.builder().responses(...).build()` 与 `ToolExecutionResult.builder().conversationHistory(...).returnDirect(false).build()` 均真实存在。挂起异常从装饰器**直接抛出**（在 delegate 之前），不经 `ToolExecutionExceptionProcessor` 包装，因此能一路冒泡到 service 层被 `onErrorResume` 接住。

`demo/demo06/config/HumanApprovalConfig.java` **整类替换为**（本步新增装饰器 Bean，`import` 随之补齐）：

```java
package demo.demo06.config;

import demo.demo06.service.ApprovalService;
import demo.demo06.tool.FinalDecisionTools;
import demo.demo06.tool.HumanApprovalToolManager;
import tools.jackson.databind.ObjectMapper;

import io.micrometer.observation.ObservationRegistry;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.tool.execution.ToolExecutionExceptionProcessor;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.ai.tool.resolution.ToolCallbackResolver;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 终审 Agent 装配（本模块自己的 config）：工具暴露 + 审批闸门装饰器 + 终审 ChatClient。 */
@Configuration
public class HumanApprovalConfig {

    /** @Tool 注解暴露为工具需显式 ToolCallbackProvider Bean（2.0.0 真实要求）。 */
    @Bean
    public MethodToolCallbackProvider finalDecisionToolProvider(FinalDecisionTools tools) {
        return MethodToolCallbackProvider.builder().toolObjects(tools).build();
    }

    /**
     * 审批闸门：装饰 ToolCallingManager 替换默认实现（ADR-102）。
     * 默认实现标注 @ConditionalOnMissingBean（ToolCallingAutoConfiguration 实证）——本 Bean
     * 声明后它自动让位，容器内 ToolCallingManager 唯一，无需 @Primary；ChatClient 自动装配的
     * ToolCallingAdvisor 注入的即是本装饰器（ChatClientAutoConfiguration @ConditionalOnBean 实证），
     * 工具循环天然经过闸门，无需任何手动挂接。
     */
    @Bean
    public ToolCallingManager humanApprovalToolManager(
            ToolCallbackResolver toolCallbackResolver,
            ToolExecutionExceptionProcessor toolExecutionExceptionProcessor,
            ObjectProvider<ObservationRegistry> observationRegistry,
            ApprovalService approvalService,
            ObjectMapper objectMapper) {
        ToolCallingManager delegate = ToolCallingManager.builder()   // 2.0.0 真实静态工厂
                .observationRegistry(observationRegistry.getIfUnique(() -> ObservationRegistry.NOOP))
                .toolCallbackResolver(toolCallbackResolver)
                .toolExecutionExceptionProcessor(toolExecutionExceptionProcessor)
                .build();
        return new HumanApprovalToolManager(delegate, approvalService, objectMapper);
    }

    /** 终审对话 ChatClient：挂终审工具；与 01 篇预审 client 双 Bean 并存，注入处须 @Qualifier。 */
    @Bean
    public ChatClient finalReviewChatClient(ChatClient.Builder builder,
                                            MethodToolCallbackProvider finalDecisionToolProvider) {
        return builder
                .defaultSystem("""
                        你是小微企业信贷终审助手，配合审批员完成终审提交。
                        规则：
                        1. 提交终审必须调用 submit_final_decision 工具，禁止口头宣称已提交
                        2. 工具入参：applicationId 用审批员给出的申请编号，decision 只能是 APPROVE 或 REJECT，reason 摘要决策依据
                        3. 该工具受人工审批闸门管控：被挂起或被否决都是正常流程结果，如实转述，不要重复提交、不要换措辞绕过
                        """)
                .defaultTools(finalDecisionToolProvider)   // 2.0.0 真实重载：defaultTools(Object...)
                .build();
    }
}
```

`demo/demo06/service/FinalReviewService.java` **整类替换为**（本步新增挂起异常转换）：

```java
package demo.demo06.service;

import demo.demo06.tool.ApprovalPendingException;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/** 终审对话业务：审批员指令 → ChatClient；挂起异常在本层转为 PENDING_APPROVAL 响应。 */
@Service
public class FinalReviewService {

    private final ChatClient chatClient;

    public FinalReviewService(@Qualifier("finalReviewChatClient") ChatClient chatClient) {
        this.chatClient = chatClient;
    }

    /** 终审对话：闸门抛出的挂起异常转为审批响应（ADR-108）；阻塞调用桥接 boundedElastic。 */
    public Mono<ChatReply> review(String applicationId, String message) {
        return Mono.fromCallable(() -> {
                    String content = chatClient.prompt()
                            .user("申请编号：" + applicationId + "\n审批员指令：" + message)
                            .call()
                            .content();
                    return new ChatReply("RESPONSE", null, content);
                })
                .onErrorResume(ApprovalPendingException.class,
                        e -> Mono.just(new ChatReply("PENDING_APPROVAL", e.getApprovalId(), null)))
                .subscribeOn(Schedulers.boundedElastic());
    }

    /** 终审对话响应：挂起时 status=PENDING_APPROVAL 且带 approvalId，content 为 null。 */
    public record ChatReply(String status, String approvalId, String content) {}
}
```

**✅ 立即验证**（重启应用使装饰器 Bean 生效）：

```bash
# ① 首次提交 → 挂起（不再是步骤 2 的裸奔 RESPONSE）
curl -s -X POST "http://localhost:8081/demo06/final-review/chat" \
  -H "Content-Type: application/json" \
  -d '{"applicationId":"SO-0001","message":"调用工具提交终审决定 APPROVE"}'
# 预期输出（approvalId 因次而异）：
# {"status":"PENDING_APPROVAL","approvalId":"6c3f8a2e-...","content":null}

# ② 待办列表出现这张单
curl -s http://localhost:8081/demo06/approvals
# 预期输出（一条 PENDING 单，时间/单号因次而异）：
# [{"approvalId":"6c3f8a2e-...","applicationId":"SO-0001","toolName":"submit_final_decision","toolCallArguments":"{\"applicationId\":\"SO-0001\",\"decision\":\"APPROVE\",\"reason\":\"材料齐全\"}","status":"PENDING","approver":null,"remark":null,"createdAt":"2026-09-05T08:30:00Z","decidedAt":null}]

# ③ 重复提交不产生新单（回同一个 approvalId）
curl -s -X POST "http://localhost:8081/demo06/final-review/chat" \
  -H "Content-Type: application/json" \
  -d '{"applicationId":"SO-0001","message":"再提交一次终审 APPROVE"}'
# 预期输出：approvalId 与 ① 完全相同（PENDING 分支回同一张单）
```

#### 失败排查

① 返回 RESPONSE 且含 SUBMITTED → 装饰器没接管（核对 `humanApprovalToolManager` Bean 是否加了、重启是否做了）；③ 出现新 approvalId → `findByApplicationId` 的 max(createdAt) 过滤写错。

---

### 步骤 4：审批决定（批准放行 / 拒绝封死）

**为什么**：审批员要对挂起单做出决定，且决定必须**可回看**（留痕三要素：谁批的、批了什么、备注是什么）。三问补齐：① `decide` 只允许 PENDING 单被决定（幂等防线，防止重复 decide 覆盖结果）；② APPROVE 只是**置位放行**——真正提交发生在模型下次触发工具、装饰器查到 APPROVED 放行 delegate 执行之时（闸门语义：人是"解锁者"，不是"代跑者"）；③ 决定端点直接返回更新后的单（approver/remark/decidedAt 回填可当场核对），内存操作纯 CPU 无阻塞 IO，无需 boundedElastic 桥接（生产态换 JDBC 后必须桥接，§6）。

```mermaid
sequenceDiagram
    participant AP as 审批员
    participant AC as ApprovalController
    participant AS as ApprovalService
    participant ST as ApprovalStore
    participant G as 审批闸门装饰器
    AP->>AC: POST /demo06/approvals/{id}/decide
    AC->>AS: decide(id, decision, approver, remark)
    AS->>ST: updateDecision（重建 record，回填 approver/remark/decidedAt）
    AS-->>AC: 决定后的审批单
    Note over AS,ST: 打 [APPROVAL_DECIDED] 日志行（04 篇并入哈希链）
    Note over AP,G: REJECTED：再提交 → 装饰器返回"人工否决"工具结果（封死，ADR-109）<br/>APPROVED：再提交 → 装饰器放行 → 工具真正执行（回执 SUBMITTED）
```

`demo/demo06/service/ApprovalStore.java` **整类替换为**（本步新增 findById / updateDecision）：

```java
package demo.demo06.service;

import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/** 审批库（学习态内存实现）：审批单存内存 Map，生产态换 JDBC Checkpoint 存储（§6，ADR-111）。 */
@Component
public class ApprovalStore {

    private final Map<String, ApprovalRecord> records = new ConcurrentHashMap<>();

    /** 挂起中的单据（审批工作台待办列表，按挂起时间排序）。 */
    public List<ApprovalRecord> listPending() {
        return records.values().stream()
                .filter(r -> r.status() == ApprovalStatus.PENDING)
                .sorted(Comparator.comparing(ApprovalRecord::createdAt))
                .toList();
    }

    /** 保存新单（挂起时调用；approvalId 是主键）。 */
    public void save(ApprovalRecord record) {
        records.put(record.approvalId(), record);
    }

    /** 按申请编号查最新一单（同一申请重复提交只认最新单）。 */
    public Optional<ApprovalRecord> findByApplicationId(String applicationId) {
        return records.values().stream()
                .filter(r -> r.applicationId().equals(applicationId))
                .max(Comparator.comparing(ApprovalRecord::createdAt));
    }

    /** 按单号查（工作台详情页）。 */
    public Optional<ApprovalRecord> findById(String approvalId) {
        return Optional.ofNullable(records.get(approvalId));
    }

    /** 决定：重建 record 回填决定三要素（record 不可变，改即新建）。 */
    public ApprovalRecord updateDecision(String approvalId, String approver, String remark, ApprovalStatus status) {
        ApprovalRecord old = records.get(approvalId);
        ApprovalRecord decided = new ApprovalRecord(old.approvalId(), old.applicationId(), old.toolName(),
                old.toolCallArguments(), status, approver, remark, old.createdAt(), Instant.now());
        records.put(approvalId, decided);
        return decided;
    }
}
```

`demo/demo06/service/ApprovalService.java` **整类替换为**（本步新增决定侧：detail / decide / ApprovalDecision）：

```java
package demo.demo06.service;

import lombok.extern.slf4j.Slf4j;

import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** 审批引擎：挂起侧（步骤 3）+ 决定侧（本步）。单据经 ApprovalStore 存取。 */
@Slf4j
@Service
public class ApprovalService {

    private final ApprovalStore store;

    public ApprovalService(ApprovalStore store) {
        this.store = store;
    }

    /** 挂起：建 PENDING 单 + 审批通知日志行（APPROVAL_ASKED，04 篇并入哈希链审计）。 */
    public String suspend(String applicationId, ToolCall call) {
        String approvalId = UUID.randomUUID().toString();
        store.save(new ApprovalRecord(approvalId, applicationId, call.name(), call.arguments(),
                ApprovalStatus.PENDING, null, null, Instant.now(), null));
        log.info("[APPROVAL_ASKED] approvalId={} applicationId={} tool={} args={}",
                approvalId, applicationId, call.name(), call.arguments());
        return approvalId;
    }

    /** 查审批状态：无单返回 NONE（装饰器据此走首次挂起）。 */
    public ApprovalStatus statusFor(String applicationId) {
        return store.findByApplicationId(applicationId)
                .map(ApprovalRecord::status)
                .orElse(ApprovalStatus.NONE);
    }

    /** 当前单号：同一申请重复提交回同一张单（审批员只处理一张）。 */
    public String currentApprovalId(String applicationId) {
        return store.findByApplicationId(applicationId)
                .map(ApprovalRecord::approvalId)
                .orElseThrow(() -> new IllegalStateException("无挂起审批: " + applicationId));
    }

    /** 待办列表（工作台首页）。 */
    public List<ApprovalRecord> listPending() {
        return store.listPending();
    }

    /** 单据详情（工作台详情页）。 */
    public ApprovalRecord detail(String approvalId) {
        return store.findById(approvalId)
                .orElseThrow(() -> new IllegalArgumentException("审批单不存在: " + approvalId));
    }

    /** 决定：只允许 PENDING 单被决定（幂等防线）；decision 走枚举白名单。 */
    public ApprovalRecord decide(String approvalId, String decision, String approver, String remark) {
        ApprovalRecord current = detail(approvalId);
        if (current.status() != ApprovalStatus.PENDING) {
            throw new IllegalStateException("审批单不在 PENDING 状态，不可决定: " + approvalId);
        }
        ApprovalDecision d = ApprovalDecision.valueOf(decision);   // 非法值在这里抛出
        ApprovalStatus next = (d == ApprovalDecision.APPROVE) ? ApprovalStatus.APPROVED : ApprovalStatus.REJECTED;
        ApprovalRecord decided = store.updateDecision(approvalId, approver, remark, next);
        log.info("[APPROVAL_DECIDED] approvalId={} decision={} approver={} remark={}",
                approvalId, next, approver, remark);
        return decided;
    }

    /** 决定枚举（白名单）：其他值 valueOf 抛 IllegalArgumentException。 */
    public enum ApprovalDecision { APPROVE, REJECT }
}
```

`demo/demo06/controller/ApprovalController.java` **整类替换为**（本步新增详情与决定端点）：

```java
package demo.demo06.controller;

import demo.demo06.service.ApprovalRecord;
import demo.demo06.service.ApprovalService;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** 审批工作台 API（/demo06/approvals），薄壳转发。 */
@RestController
@RequestMapping("/demo06/approvals")
public class ApprovalController {

    private final ApprovalService approvalService;

    public ApprovalController(ApprovalService approvalService) {
        this.approvalService = approvalService;
    }

    /** 决定请求体：decision 只接受 APPROVE / REJECT（枚举白名单）。 */
    public record DecideRequest(String decision, String approver, String remark) {}

    /** 待办列表：挂起中的审批单。 */
    @GetMapping
    public List<ApprovalRecord> pending() {
        return approvalService.listPending();
    }

    /** 单据详情：决定后回显 approver/remark/decidedAt（审批留痕的读出口）。 */
    @GetMapping("/{approvalId}")
    public ApprovalRecord detail(@PathVariable String approvalId) {
        return approvalService.detail(approvalId);
    }

    /** 决定：内存实现纯 CPU 操作直接返回；生产态换 JDBC 后须包 Mono.fromCallable + boundedElastic（§6）。 */
    @PostMapping("/{approvalId}/decide")
    public ApprovalRecord decide(@PathVariable String approvalId, @RequestBody DecideRequest req) {
        return approvalService.decide(approvalId, req.decision(), req.approver(), req.remark());
    }
}
```

**✅ 立即验证**（先验证拒绝封死，再验证批准放行）：

```bash
# ① 挂起一单（SO-0002）
curl -s -X POST "http://localhost:8081/demo06/final-review/chat" \
  -H "Content-Type: application/json" \
  -d '{"applicationId":"SO-0002","message":"调用工具提交终审决定 APPROVE"}'
# 预期输出：{"status":"PENDING_APPROVAL","approvalId":"<id-1>","content":null}

# ② 审批员拒绝（决定三要素回填）
curl -s -X POST "http://localhost:8081/demo06/approvals/<id-1>/decide" \
  -H "Content-Type: application/json" \
  -d '{"decision":"REJECT","approver":"lisi","remark":"流水异常未解释"}'
# 预期输出：单据回显 status=REJECTED，approver=lisi、remark、decidedAt 均已回填

# ③ 同一申请再提交 → 通道封死
curl -s -X POST "http://localhost:8081/demo06/final-review/chat" \
  -H "Content-Type: application/json" \
  -d '{"applicationId":"SO-0002","message":"再提交一次终审 APPROVE"}'
# 预期输出（status=RESPONSE，content 转述"人工否决"，无新单、无放行——ADR-109）：
# {"status":"RESPONSE","approvalId":null,"content":"终审提交被人工否决：流水异常未解释。系统提示禁止再次提交，我不会重复提交。"}

# ④ 换一个新申请挂起后批准
curl -s -X POST "http://localhost:8081/demo06/final-review/chat" \
  -H "Content-Type: application/json" \
  -d '{"applicationId":"SO-0003","message":"调用工具提交终审决定 APPROVE"}'
# 预期输出：{"status":"PENDING_APPROVAL","approvalId":"<id-2>","content":null}
curl -s -X POST "http://localhost:8081/demo06/approvals/<id-2>/decide" \
  -H "Content-Type: application/json" \
  -d '{"decision":"APPROVE","approver":"zhangsan","remark":"材料核实无误"}'
# 预期输出：单据回显 status=APPROVED

# ⑤ 批准后再提交 → 放行，工具真正执行
curl -s -X POST "http://localhost:8081/demo06/final-review/chat" \
  -H "Content-Type: application/json" \
  -d '{"applicationId":"SO-0003","message":"提交已批准的终审决定"}'
# 预期输出（status=RESPONSE，content 含 SUBMITTED 回执——放行路径 delegate 执行了工具方法体）：
# {"status":"RESPONSE","approvalId":null,"content":"终审已提交：申请 SO-0003 决定 APPROVE，回执 SUBMITTED。"}
```

#### 失败排查

③ 出现新 PENDING_APPROVAL → `statusFor` 查错申请编号（`FinalDecisionArgs` 的 applicationId 字段名与 LLM 实际传参不一致）；⑤ 仍挂起 → APPROVED 分支放行注释写错位置（必须落到 switch 的 APPROVED 分支，由 delegate 执行）；② decision 拼写错 → 500 且日志 IllegalArgumentException（白名单只有 APPROVE/REJECT）。

---

### 步骤 5：挂起超时惰性过期（失败安全）

**为什么**：审批员可能一直不处理——挂起单不能永远 PENDING（也不能自动通过/自动拒绝，ADR-110：自动通过踩合规红线，自动拒绝对客户不公平）。学习态用**TTL 惰性过期**：每次读库时顺带把超时 PENDING 单置 EXPIRED——不需要调度器、不需要 @EnableScheduling，读路径天然覆盖所有消费点（装饰器查状态、工作台看待办都走读）。EXPIRED 后模型再提交，装饰器走"重发起"分支生成新单（§2.1 状态机防死锁设计）。TTL 外置配置（ADR-106 同款纪律：阈值在配置不在代码），演示用 5 秒加速验证，生产改 72 小时。

`src/main/resources/application-demo06.yaml` **追加到文件末尾**（与 `spring:` / `server:` 平级的顶层新段）：

```yaml
risk:
  approval:
    pending-ttl: PT5S   # 演示加速值：挂起 5 秒即过期（ISO-8601 时长）；生产改 PT72H，改完重启生效
```

`demo/demo06/service/ApprovalStore.java` **整类替换为**（本步新增 TTL 惰性过期，构造器注入配置）：

```java
package demo.demo06.service;

import lombok.extern.slf4j.Slf4j;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/** 审批库（学习态内存实现）：读取时惰性过期——PENDING 超 TTL 置 EXPIRED（失败安全，ADR-110）。 */
@Slf4j
@Component
public class ApprovalStore {

    private final Map<String, ApprovalRecord> records = new ConcurrentHashMap<>();
    private final Duration pendingTtl;

    public ApprovalStore(@Value("${risk.approval.pending-ttl:PT72H}") String pendingTtl) {
        this.pendingTtl = Duration.parse(pendingTtl);   // ISO-8601：PT72H=72 小时、PT5S=5 秒
    }

    /** 挂起中的单据（审批工作台待办列表，按挂起时间排序）。 */
    public List<ApprovalRecord> listPending() {
        expireStale();
        return records.values().stream()
                .filter(r -> r.status() == ApprovalStatus.PENDING)
                .sorted(Comparator.comparing(ApprovalRecord::createdAt))
                .toList();
    }

    /** 保存新单（挂起时调用；approvalId 是主键）。 */
    public void save(ApprovalRecord record) {
        records.put(record.approvalId(), record);
    }

    /** 按申请编号查最新一单（同一申请重复提交只认最新单）。 */
    public Optional<ApprovalRecord> findByApplicationId(String applicationId) {
        expireStale();
        return records.values().stream()
                .filter(r -> r.applicationId().equals(applicationId))
                .max(Comparator.comparing(ApprovalRecord::createdAt));
    }

    /** 按单号查（工作台详情页）。 */
    public Optional<ApprovalRecord> findById(String approvalId) {
        return Optional.ofNullable(records.get(approvalId));
    }

    /** 决定：重建 record 回填决定三要素（record 不可变，改即新建）。 */
    public ApprovalRecord updateDecision(String approvalId, String approver, String remark, ApprovalStatus status) {
        ApprovalRecord old = records.get(approvalId);
        ApprovalRecord decided = new ApprovalRecord(old.approvalId(), old.applicationId(), old.toolName(),
                old.toolCallArguments(), status, approver, remark, old.createdAt(), Instant.now());
        records.put(approvalId, decided);
        return decided;
    }

    /** 惰性过期：PENDING 超过 TTL → EXPIRED + 日志行（读路径顺带执行，无需调度器；不自动通过/不自动拒绝）。 */
    private void expireStale() {
        Instant now = Instant.now();
        records.values().stream()
                .filter(r -> r.status() == ApprovalStatus.PENDING)
                .filter(r -> r.createdAt().plus(pendingTtl).isBefore(now))
                .forEach(r -> {
                    updateDecision(r.approvalId(), "SYSTEM", "挂起超时过期，退回信贷员重新发起", ApprovalStatus.EXPIRED);
                    log.info("[APPROVAL_EXPIRED] approvalId={} applicationId={}", r.approvalId(), r.applicationId());
                });
    }
}
```

**✅ 立即验证**（重启应用使 TTL 配置生效）：

```bash
# ① 挂起一单（SO-0009）
curl -s -X POST "http://localhost:8081/demo06/final-review/chat" \
  -H "Content-Type: application/json" \
  -d '{"applicationId":"SO-0009","message":"调用工具提交终审决定 APPROVE"}'
# 预期输出：{"status":"PENDING_APPROVAL","approvalId":"<id-3>","content":null}

# ② 等 TTL 过期（配置 5 秒，等 6 秒）
sleep 6

# ③ 查待办：单已过期消失（EXPIRED 不在 PENDING 列表）
curl -s http://localhost:8081/demo06/approvals
# 预期输出：
# []

# ④ 启动终端日志出现过期行：
# [APPROVAL_EXPIRED] approvalId=<id-3> applicationId=SO-0009

# ⑤ 过期后再提交 → 新单重发起（新 approvalId，不是死锁、不是自动通过/拒绝）
curl -s -X POST "http://localhost:8081/demo06/final-review/chat" \
  -H "Content-Type: application/json" \
  -d '{"applicationId":"SO-0009","message":"调用工具提交终审决定 APPROVE"}'
# 预期输出：{"status":"PENDING_APPROVAL","approvalId":"<id-4>"}（<id-4> != <id-3>）
```

#### 失败排查

③ 仍见 PENDING → TTL 配置没生效（重启了吗；`PT5S` 大小写敏感，ISO-8601 必须 `PT` 前缀）；⑤ 回旧 approvalId → 装饰器 EXPIRED 分支误写了 `currentApprovalId`（必须走 `suspend` 生成新单）。

> 验证完成后把 `pending-ttl` 改回 `PT72H` 再进 04 篇（演示加速值不带入下一篇）。

---

## 4. 验收标准（v3 收口）

| # | 验收项 | 标准 | 对应验证 |
|---|--------|------|---------|
| 1 | 闸门强制性 | 未批准状态下，任何路径都无法真正提交终审（步骤 2 裸奔 RESPONSE vs 步骤 3 挂起的对比即证明） | 步骤 2 / 步骤 3 验证 |
| 2 | 挂起幂等 | 同一申请重复提交回同一 approvalId，不产生重复单 | 步骤 3 验证 ③ |
| 3 | 拒绝语义 | REJECTED 后再提交返回"人工否决"且无新单（Agent 不得重试绕过，ADR-109） | 步骤 4 验证 ③ |
| 4 | 放行闭环 | APPROVED 后再提交，工具真正执行返回 SUBMITTED 回执 | 步骤 4 验证 ⑤ |
| 5 | 失败安全 | 超时 EXPIRED 不自动通过/不自动拒绝；再提交生成新单重发起（防死锁） | 步骤 5 验证 ③⑤ |
| 6 | 审批留痕 | APPROVAL_ASKED / APPROVAL_DECIDED / APPROVAL_EXPIRED 成对日志行 + 单据回填审批员/备注/决定时间 | 步骤 3/4/5 日志 grep |

## 5. 本篇的 ADR

| # | 决策 | 理由 |
|---|------|------|
| ADR-108 | 挂起用受控异常中断生成流 | 挂起必须立刻停止 Agent 循环；"继续跑但工具不执行"会诱导 LLM 幻觉出执行结果 |
| ADR-109 | 审批拒绝后禁止 Agent 自动重试 | 消除"反复提交直到碰巧被批"的绕过面（封死 = 回"人工否决"工具结果） |
| ADR-110 | 挂起默认失败安全（EXPIRED 退回重发起） | 绝不自动通过（合规红线）；自动拒绝对客户不公平；重发起防死锁 |
| ADR-111 | 审批单以 record 快照建模，学习态内存实现先行 | 快照结构一次成型便于生产态平移 JDBC Checkpoint；重依赖能晚则晚（§6） |

完整总账见 [12-ADR架构决策记录.md](12-ADR架构决策记录.md)。

## 6. 生产态升级（学习态刻意不做，演进路径）

以下能力在生产环境是硬要求，学习态全部留内存实现；升级时**只动本篇已建类的内部实现，接口形态不变**：

1. **跨重启持久化（Checkpoint）**：`ApprovalStore` 换 JDBC 实现（本地 H2 文件库起步、生产 PostgreSQL）。重启后 PENDING 单仍在、审批员照常处理。需在 pom.xml 添加依赖（不实际修改）：
   ```xml
   <dependency>
       <groupId>org.springframework.boot</groupId>
       <artifactId>spring-boot-starter-jdbc</artifactId>
   </dependency>
   <dependency>
       <groupId>com.h2database</groupId>
       <artifactId>h2</artifactId>
       <scope>runtime</scope>
   </dependency>
   ```
   表结构按 `ApprovalRecord` 九字段平移（approval_id 主键 + application_id 索引），惰性过期改为查询条件过滤 + 定时清理。挂起恢复还需**完整对话上下文快照**——注意 Spring AI 的 `Message` 对象不可直接 JSON 序列化（无 property-based Creator，读回即失败），须存 Map 形态（type/content/metadata）再按 `MessageType` 重建（范式见 [附录 05-SpringAI2-API基准/00-Advisor与ChatMemory §2.3]）。
2. **真正执行器**：APPROVED 放行后由 `ApprovalExecutor` 经 WebClient 调核心信贷系统完成真实提交（学习态的"放行=工具方法体返回示意回执"升级为"放行=外部系统真实入账"），回执替换 `ApprovalReceipt` 的示意值；此时方法体调用须包 `Mono.fromCallable(...).subscribeOn(boundedElastic)`（WebClient 非阻塞可留在 EventLoop，但 JDBC 等阻塞 IO 不行）。
3. **超时升级扫描**：惰性过期升级为 `@Scheduled` 扫描（需 `@EnableScheduling`）——PENDING 超 24h 升级通知审批主管、超 72h 置 EXPIRED（[教程 04-企业级架构主干/08-Human-in-the-Loop与审批流 §6 超时升级机制]）；生产换分布式调度或消息延迟队列。
4. **阻塞桥接**：`ApprovalController` 的查询/决定端点在 JDBC 实现后必须包 `Mono.fromCallable(...).subscribeOn(Schedulers.boundedElastic())`（学习态内存实现纯 CPU 可直接返回）。

## 7. v3 的痛点

审批流跑通后，监管检查试点暴露短板：**"你们怎么保证审批记录事后没被改过？"**——当前审批留痕是普通日志行 + 内存单据（生产态即便换 JDBC 也是普通表，DBA 理论上可 UPDATE）。→ [04-全量审计与决策回放.md](04-全量审计与决策回放.md)

## 8. 总结

| 概念 | 一句话 |
|------|--------|
| 拦截点 | ToolCallingManager 装饰器，不是 Advisor（Advisor 环绕整个调用边界，拦不到"意图返回后、执行前"时点） |
| 接管机制 | 默认实现 `@ConditionalOnMissingBean` 让位 + `ToolCallingAdvisor` 自动注入装饰器——一个 Bean 声明即全局生效 |
| 挂起 | 受控异常中断生成流（ADR-108）+ 内存单据快照 + 重复提交回同一张单 |
| 决定 | APPROVE=解锁放行（工具真正执行）、REJECT=封死（回"人工否决"，禁再提交） |
| 失败安全 | EXPIRED 不自动通过、不自动拒绝——退回重发起（新单防死锁，ADR-110） |

## 9. 全篇回归验证

**前置条件**：步骤 1-5 各步验证均已通过。

| # | 操作 | 预期（PASS 判据） |
|---|------|------------------|
| 1 | `mvn clean compile` | `BUILD SUCCESS`（编译回归；验证手段只用编译/接口/日志，无单元测试） |
| 2 | 完整剧本重跑：①挂起 SO-0011 → ②批准 → ③放行见 SUBMITTED → ④新单 SO-0012 挂起 → ⑤拒绝 → ⑥再提交被封死 | 六步状态流转 PENDING→APPROVED→执行 与 PENDING→REJECTED→封死 双线闭环，日志成对出现 APPROVAL_ASKED/APPROVAL_DECIDED |
| 3 | 回归 v1/v2：按 01 篇验证打预审端点（/demo06/pretrial，以 01 篇整改后路由为准）、按 02 篇验证打分级路由 | 预审结构化意见与分级路由不受本篇影响（本篇只新增类与 Bean，未改 01/02 已有类） |
| 4 | 人工核对：`grep -r "com.bank" src/` 为空；`grep -rn "JUnit\|@Test" docs/项目/06-金融风控Agent系统/03-HITL审批流.md` 为空 | 包名与验证手段符合统一形态纪律 |

#### 失败排查

② 封死失效 → `statusFor` 的 applicationId 提取与 decide 时用的编号不一致；③ 预审端点 404 → 01 篇整改后路由核对（统一前缀 /demo06/**）；1 编译失败 → 检查 `tools.jackson`（Jackson 3）import 是否误写为 `com.fasterxml`。

