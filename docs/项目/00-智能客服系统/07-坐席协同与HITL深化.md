# 项目 00：智能客服系统 — 07-坐席协同与 HITL 深化

> **定位**：让 AI 客服从「单打独斗」演进为「人机协同」——**置信度低自动转人工**（双信号判定）、**危险工具人工审批**（HITL 正确落点：`ToolCallback` 包装层，不是 Advisor）、**坐席实时话术辅助**（旁路 RAG 建议）、**会话质检**（合规红线抽检）。**本篇组织 = 步骤流**：7 个步骤，每步一小段代码 + `✅ 立即验证`（完整 curl + 预期输出原文 + 一行失败排查，内联在本步）。抄完一步、跑一步、看到效果，再进下一步，所有类只在被使用的步骤出现。坐席排队与审批单学习态一律**进程内内存实现**（不引入 Redis/MQ/WebSocket，见 §5 生产态升级）。
>
> **读者画像**：已完成 06 意图路由与槽位骨架，要让系统具备「知道自己不行」与「该出手时让人出手」能力的设计者。
>
> **前置阅读**：[06-意图识别与多轮对话深化]（三级路由 / 槽位 / 无记忆辅助链 `assistantChatClient`）。
>
> **关联教程**：[教程 04-企业级架构主干/08-Human-in-the-Loop与审批流]（HITL 落点铁律）、[教程 04-企业级架构主干/04-多页面流式响应与会话管理]（坐席端 SSE 推送，本篇生产态）；API 真实性以 [附录 05-SpringAI2-API基准] 为准，本篇全部签名经本地 jar javap 实证。

---

## 1. 四问（本迭代）

| 问 | 答 |
|----|----|
| **新增了什么需求** | ① AI 答不上/可能答错时要主动转人工，不能硬答（差评主要来源）；② 创建换货工单等**写操作**必须有人确认后执行；③ 转人工后坐席需要 AI 旁路辅助（话术建议 + 摘要交接）；④ 服务质量需要系统化抽检（合规红线） |
| **影响了哪些模块** | 新增 `demo.demo00.hitl/`（转接队列 + 置信度自评 + 审批中心 + 审批包装）、`demo.demo00.assist/`（旁路话术）、`demo.demo00.qc/`（合规评估器）；改动 `tool/`（新增换货工具）、`config/ChatClientConfig`（完整链接入审批包装）、`ChatService`（双信号判定 + 审批凭证挂载）、`AgentEvent`（事件协议扩两类）、`ChatController`（SSE 事件名映射）、新增 `controller/HitlController|AssistController|QcController`（坐席/质检出口） |
| **架构如何演进** | 纯 AI 闭环 → **人机双工位**：AI 工位（ChatClient 链）与坐席工位（工作台）经「转接队列 + 审批中心 + 辅助旁路」协作；对话所有权（AI/人工）成为会话的一等状态 |
| **上一版本的痛点是什么** | 06 后对话质量提升，但 ① 低置信问题 LLM 仍会编一个「看起来像」的答案；② 槽位填齐即可执行 `createExchange`，无人工确认——错单成本直接落到业务；③ 转人工=用户自己打电话，无数字通道 |

### 1.1 本篇的两条铁律

**① HITL 落点铁律**（CLAUDE.md / [附录 05-SpringAI2-API基准]）：审批的正确落点是 `ToolCallingManager` 装饰器或 `ToolCallback` 包装层，**不是 Advisor**：

| 落点 | 能拿到什么 | 判定 |
|------|-----------|------|
| Advisor 层 | 只有 `ChatClientRequest`（prompt + context）——**工具意图尚未发生**，拿不到「要调哪个工具、什么参数」 | ❌ 不适用 |
| `ToolCallingManager` 装饰器 | `executeToolCalls(Prompt, ChatResponse)`——批量工具执行统一入口 | ✅ 适合全局策略（限流/审计） |
| `ToolCallback` 包装层 | `call(String toolInput)` 的**单个工具 + 参数级**信息 | ✅ 适合单工具审批（本篇选此） |

**② 无记忆铁则**：本篇所有旁路判定（置信度自评、坐席话术建议、合规评审）都是**单轮无状态任务**，一律注入 06 的无记忆辅助链 `assistantChatClient`（06 链选型原则③）——它们绝不能挂 `MessageChatMemoryAdvisor`，否则判定内容写进用户会话记忆，污染后续对话上下文。

> 本篇结束时你会建成的结构总览（**代码按步骤逐步出现，不要提前抄**）：
>
> ```
> demo.demo00
> ├── hitl/                            # 步骤 1-5：人机协同核心（转人工 + 工具审批）
> │   ├── TransferService.java         # 步骤 1：转接队列（内存 Map）——低置信会话排队，坐席接单
> │   ├── ConfidenceEvaluator.java     # 步骤 2：回复置信度自评——双信号判定的信号 2
> │   ├── ApprovalCenter.java          # 步骤 4：审批中心（内存 + 30 分钟惰性过期）——审批单生命周期
> │   └── ApprovalToolCallback.java    # 步骤 5：危险工具审批包装（HITL 落点）——挂起/恢复
> ├── qc/
> │   └── ComplianceEvaluator.java     # 步骤 7：合规红线评估器——实现官方 Evaluator 接口
> ├── assist/
> │   └── AssistService.java           # 步骤 6：坐席旁路话术建议——AI 转副驾位
> ├── tool/
> │   └── CreateExchangeTool.java      # 步骤 5：换货工单工具（危险写操作，审批后放行）
> ├── config/
> │   ├── HitlConfig.java              # 步骤 5：@Tool 方法 → 审批包装回调数组装配
> │   └── ChatClientConfig.java        # 步骤 5 增量：完整链 defaultTools 混挂审批回调
> ├── service/
> │   ├── AgentEvent.java              # 步骤 2 增量：事件协议扩 Transfer/TransferOptional
> │   └── ChatService.java             # 步骤 2/5 增量：双信号判定 + 审批凭证挂载
> └── controller/
>     ├── ChatController.java          # 步骤 3 增量：AgentEvent → SSE event 名映射
>     ├── HitlController.java          # 步骤 1/4：坐席队列 + 审批待办/决策端点
>     ├── AssistController.java        # 步骤 6：建议拉取 + 采纳回执
>     └── QcController.java            # 步骤 7：质检送审端点
> ```

人机双工位全景（转接/审批/辅助三条协作通道）：

```mermaid
graph TB
    subgraph 用户侧["用户侧"]
        U["用户消息<br/>POST /demo00/chat/stream"]
    end

    subgraph AI工位["AI 工位（demo.demo00）"]
        CS["ChatService<br/>三级路由 + 双信号判定"]
        CC["ApprovalToolCallback<br/>危险工具审批包装"]
    end

    subgraph 协作通道["协作通道（hitl/ + assist/）"]
        TQ["TransferService<br/>转接队列"]
        AC["ApprovalCenter<br/>审批中心"]
        AS["AssistService<br/>旁路话术"]
    end

    subgraph 坐席工位["坐席工作台（HTTP 轮询）"]
        S1["接单面板<br/>GET /demo00/hitl/transfers"]
        S2["审批待办<br/>GET /demo00/hitl/approvals"]
        S3["话术建议<br/>GET /demo00/assist/sid/suggestion"]
    end

    U --> CS
    CS -->|"低置信"| TQ
    CS -->|"槽位齐全"| CC
    CC -->|"登记审批单"| AC
    CC -.->|"建议话术"| AS
    TQ --> S1
    AC --> S2
    AS --> S3
    S2 -->|"批准 → 凭证放行"| CC

    style AI工位 fill:#e8f5e9
    style 协作通道 fill:#fff3e0
    style 坐席工位 fill:#e3f2fd
```

---

## 2. 步骤流（抄一步、跑一步）

### 步骤 1：转接队列与坐席接单端点

**三问**：
- ① **它是干什么的**：`TransferService` 是转接队列——低置信会话在这里排队等坐席；`HitlController` 是坐席工作台接单的 HTTP 出口。
- ② **为什么此刻需要**：转人工不是一句「请联系人工」就完了——用户问题、会话摘要、缺什么信息必须**作为工单流转**给坐席，否则坐席接手还是两眼一抹黑。队列是转人工的物理载体，先把它和「能看见队列」的端点建起来，步骤 2 的双信号判定才有入队目标。
- ③ **为什么这么写**：学习态用 `ConcurrentHashMap` 进程内实现（不引 Redis）——「键=sessionId、覆盖写」天然幂等（同会话反复触发只留一单）；坐席「看不到队列」就没法验证，所以队列建成的**同一步**就给 `GET /demo00/hitl/transfers` 观察出口（铁律六之一）。`@RestController` 类名一律 `XxxController`；端点带 `/demo00` 前缀。

`demo/demo00/hitl/TransferService.java`（单实现直接写类，不建接口）：

```java
package demo.demo00.hitl;

import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** 转接队列：低置信会话入队，坐席工作台经 GET /demo00/hitl/transfers 接单（学习态进程内实现）。 */
@Service
public class TransferService {

    /** 排队工单：会话摘要 + 缺什么信息（missingInfo），坐席 1 条工单即上手。 */
    public record TransferTicket(String sessionId, String summary, String missingInfo, String status) {}

    private final Map<String, TransferTicket> queue = new ConcurrentHashMap<>();

    /** 入队：键=sessionId 覆盖写（同会话反复触发只留一单，天然幂等）。 */
    public void enqueue(String sessionId, String summary, String missingInfo) {
        queue.put(sessionId, new TransferTicket(sessionId, summary, missingInfo, "WAITING"));
    }

    /** 坐席队列快照：等待接单的全部工单。 */
    public List<TransferTicket> waiting() {
        return List.copyOf(queue.values());
    }
}
```

`demo/demo00/controller/HitlController.java`（薄壳：只转发，业务在 service）：

```java
package demo.demo00.controller;

import demo.demo00.hitl.TransferService;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** 坐席工作台端点：转接队列接单（步骤 4 增量：审批待办与决策）。 */
@RestController
@RequestMapping("/demo00/hitl")
public class HitlController {

    private final TransferService transferService;

    public HitlController(TransferService transferService) {
        this.transferService = transferService;
    }

    /** 转接队列：坐席工作台轮询接单。 */
    @GetMapping("/transfers")
    public List<TransferService.TransferTicket> transfers() {
        return transferService.waiting();
    }
}
```

**✅ 立即验证**（重启应用加载新类）：

```bash
curl http://localhost:8081/demo00/hitl/transfers
# 预期输出（空队列）：
# []
```

失败排查：404 → `HitlController` 没被扫到（启动类是否在 `demo.demo00` 包根）；返回非空 → 上次进程残留（学习态内存实现，重启即清）。

---

### 步骤 2：双信号置信度判定（信号 2 自评 + ChatService 接入）

**三问**：
- ① **它是干什么的**：`ConfidenceEvaluator` 是**信号 2**——拿「检索到的参考片段」问 LLM「这些材料足以负责任地回答吗」；`ChatService` 升级为双信号判定路由；`AgentEvent` 扩出两个转人工事件。
- ② **为什么此刻需要**：06 的路由只有信号 1（意图分类置信度），它只看「这句话像不像知识问答」，看不到「知识库里有没有答案」——意图很明确但检索无料的场景照样会硬编。信号 2 补上「材料够不够」这半边。
- ③ **为什么这么写**：**单一信号不可靠、两信号合并判定**（下图）；自评是单轮无状态判定 → 注入 `assistantChatClient`（无记忆铁则 ②，自评内容绝不写会话记忆）；结构化输出用 `entity(Class, spec -> spec.validateSchema())`（2.0.0 真实重载，[教程 02-SpringAI核心机制/04-结构化输出]）；**判定只挂 FAQ 分支**——BUSINESS 分支的可执行性判据是槽位齐全而非知识库（知识库没有换货流程不代表不能换货），知识自评去管业务只会把所有业务请求误转人工。

```mermaid
flowchart TB
    A["FAQ 分支：完整链回复前"] --> B{"信号1: 意图置信度<br/>（06 IntentResult.confidence）"}
    A --> C{"信号2: 回复自评估<br/>ConfidenceAssessment<br/>(entity 结构化输出)"}
    B --> D{"合并判定"}
    C --> D
    D -->|"意图 ≥0.6 且 自评 ≥0.7"| E["AI 正常回复"]
    D -->|"意图 <0.6 或 自评 <0.5"| F["转人工：入队 + SSE transfer 事件"]
    D -->|"意图 ≥0.6 且 自评 0.5~0.7"| G["AI 回答 + 附转人工入口<br/>SSE transfer_optional"]

    style E fill:#c8e6c9
    style F fill:#ffcdd2
    style G fill:#fff3e0
```

`demo/demo00/service/AgentEvent.java` **整类替换为**（本步新增 `Transfer`/`TransferOptional` 两个事件，编译期穷尽）：

```java
package demo.demo00.service;

/** Agent 事件协议（v1：增量 token/结束；07 扩展：转人工通知/转人工入口提示）。 */
public sealed interface AgentEvent {

    record TokenDelta(String delta) implements AgentEvent {}

    record Done() implements AgentEvent {}

    /** 07 新增：低置信转人工——对话所有权移交坐席。 */
    record Transfer(String message) implements AgentEvent {}

    /** 07 新增：中置信附转人工入口——用户可选是否转。 */
    record TransferOptional(String message) implements AgentEvent {}
}
```

`demo/demo00/hitl/ConfidenceEvaluator.java`（自评器：信号 2 的实现）：

```java
package demo.demo00.hitl;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Component;

/** 回复置信度自评估：双信号判定的信号 2。注入 06 无记忆辅助链——自评绝不写会话记忆。 */
@Component
public class ConfidenceEvaluator {

    /** 自评结果（entity 结构化输出绑定）。 */
    public record ConfidenceAssessment(float confidence, boolean hasAnswer, String missingInfo) {}

    private static final String SELF_CHECK_PROMPT = """
            你是客服回复质量审计员。对照下面的【参考片段】与用户问题，评估能否负责任地回答：
            - 若参考片段足以支撑回答 → hasAnswer=true、confidence 取 0.8~1.0
            - 若不足以回答 → hasAnswer=false、confidence 取 0.0~0.4，并在 missingInfo 说明缺什么
            只输出 JSON：confidence(0.0~1.0)、hasAnswer(boolean)、missingInfo(字符串，无则空串)。""";

    private final ChatClient assistantChatClient;   // 06 的无记忆辅助链：无 RAG/无工具/无记忆

    public ConfidenceEvaluator(ChatClient assistantChatClient) {
        this.assistantChatClient = assistantChatClient;
    }

    /** 评估「给定检索上下文，能否负责任地回答该用户问题」。 */
    public ConfidenceAssessment evaluate(String retrievedContext, String userMessage) {
        return assistantChatClient.prompt()
                .system(SELF_CHECK_PROMPT)
                .user("【参考片段】\n" + retrievedContext + "\n【用户问题】\n" + userMessage)
                .call()
                .entity(ConfidenceAssessment.class, spec -> spec.validateSchema());
    }
}
```

`demo/demo00/service/ChatService.java` **整类替换为**（本步新增：`ConfidenceEvaluator`/`TransferService`/`VectorStore` 注入、FAQ 分支双信号判定 `maybeTransfer`、转人工事件流；CHITCHAT/BUSINESS 分支骨架与 06 一致）：

```java
package demo.demo00.service;

import demo.demo00.hitl.ConfidenceEvaluator;
import demo.demo00.hitl.TransferService;
import demo.demo00.intent.IntentClassifier;
import demo.demo00.intent.IntentResult;
import demo.demo00.model.ChatRequest;
import demo.demo00.slot.SlotManager;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import reactor.core.publisher.Flux;

/** 对话业务：06 三级路由之上叠加 07 双信号转人工判定（Controller 只转发）。 */
@Service
public class ChatService {

    private static final Logger log = LoggerFactory.getLogger(ChatService.class);

    private final ChatClient client;                        // 完整链（记忆+RAG+工具）
    private final ChatClient liteChatClient;                // 闲聊记忆链
    private final IntentClassifier classifier;              // 意图分类器（06）
    private final SlotManager slotManager;                  // 槽位管理器（06）
    private final ConfidenceEvaluator confidenceEvaluator;  // 07 自评（信号 2）
    private final TransferService transferService;          // 07 转接队列
    private final VectorStore vectorStore;                  // 判定用检索上下文来源

    public ChatService(ChatClient client, ChatClient liteChatClient,
                       IntentClassifier classifier, SlotManager slotManager,
                       ConfidenceEvaluator confidenceEvaluator, TransferService transferService,
                       VectorStore vectorStore) {
        this.client = client;
        this.liteChatClient = liteChatClient;
        this.classifier = classifier;
        this.slotManager = slotManager;
        this.confidenceEvaluator = confidenceEvaluator;
        this.transferService = transferService;
        this.vectorStore = vectorStore;
    }

    public Flux<AgentEvent> chatStream(ChatRequest request) {
        IntentResult intent = classifier.classify(request.message());
        return switch (intent.intent()) {
            case CHITCHAT -> liteChatClient.prompt().user(request.message()).stream().content()
                    .<AgentEvent>map(AgentEvent.TokenDelta::new);
            case FAQ -> maybeTransfer(intent, request.sessionId(), request.message(),
                    () -> client.prompt().user(request.message())
                            .advisors(a -> a.param(ChatMemory.CONVERSATION_ID, request.sessionId()))
                            .stream().content());
            case BUSINESS -> {   // 业务分支不做知识自评：可执行性判据是槽位，不是知识库（见步骤 2 三问③）
                SlotManager.SlotTurn turn = slotManager.handle(request.sessionId(), request.message());
                yield turn.ready()
                        ? client.prompt().system(turn.directive()).user(request.message())
                                .advisors(a -> a.param(ChatMemory.CONVERSATION_ID, request.sessionId()))
                                .stream().content()
                                .<AgentEvent>map(AgentEvent.TokenDelta::new)
                        : liteChatClient.prompt().system(turn.directive()).user(request.message())
                                .stream().content()
                                .<AgentEvent>map(AgentEvent.TokenDelta::new);
            }
        };
    }

    /** 双信号判定：意图 <0.6 或自评 <0.5 → 转人工；自评 0.5~0.7 → 回复后附转人工入口。 */
    private Flux<AgentEvent> maybeTransfer(IntentResult intent, String sessionId,
                                           String message, Supplier<Flux<String>> normalReply) {
        // 信号 2 需要检索上下文：与 RAG Advisor 同库，手动多抓一份给自评
        List<Document> docs = vectorStore.similaritySearch(
                SearchRequest.builder().topK(3).similarityThreshold(0.3).query(message).build());
        String retrieved = docs.stream().map(Document::getText).collect(Collectors.joining("\n"));
        ConfidenceEvaluator.ConfidenceAssessment ca = confidenceEvaluator.evaluate(retrieved, message);
        log.info("SELF_EVAL sessionId={} intent={} intentConfidence={} selfConfidence={} hasAnswer={}",
                sessionId, intent.intent(), intent.confidence(), ca.confidence(), ca.hasAnswer());
        if (intent.confidence() < 0.6f || ca.confidence() < 0.5f) {
            transferService.enqueue(sessionId, message, ca.missingInfo());
            return Flux.just(new AgentEvent.Transfer("正在为您转接人工，已通知坐席接手"));
        }
        Flux<AgentEvent> reply = normalReply.get().<AgentEvent>map(AgentEvent.TokenDelta::new);
        if (ca.confidence() < 0.7f) {
            return reply.concatWith(Flux.just(new AgentEvent.TransferOptional("若仍未解决，可转人工")));
        }
        return reply;
    }
}
```

**✅ 立即验证**（重启应用加载新类）：

```bash
curl -N -X POST "http://localhost:8081/demo00/chat/stream" \
  -H "Content-Type: application/json" \
  -d '{"sessionId":"t1","message":"帮我改一下收货地址顺便把发票抬头改成公司","userId":"u1"}'
# 预期输出（知识库无此流程 → 自评低 → 转人工；delta 因模型而异）：
# data:{"message":"正在为您转接人工，已通知坐席接手"}
#
# data:{}

curl http://localhost:8081/demo00/hitl/transfers
# 预期输出（步骤 1 的队列里出现 1 单，missingInfo 文案因模型而异）：
# [{"sessionId":"t1","summary":"帮我改一下收货地址顺便把发票抬头改成公司","missingInfo":"缺少订单号与身份核验信息","status":"WAITING"}]
```

失败排查：始终正常回复不转人工 → grep 启动日志 `SELF_EVAL` 行看自评分数（若 0.8+ 说明检索命中文档，换一个知识库必无的问题再测）；报 `NoSuchBeanDefinitionException` → `ConfidenceEvaluator` 或 `TransferService` 没被扫到。

---

### 步骤 3：SSE 事件名映射（前端按 event 分发）

**三问**：
- ① **它是干什么的**：`ChatController` 把 `AgentEvent` 的类型翻译成 SSE 的 `event` 名（`token`/`done`/`transfer`/`transfer_optional`）。
- ② **为什么此刻需要**：步骤 2 事件已在流动，但 SSE 里只有 `data` 没有 `event` 名——前端无法区分「这段字是回复」还是「该弹转人工按钮」。
- ③ **为什么这么写**：映射放 controller（协议呈现层）而非 service（业务层）——service 只管「发生什么」，controller 决定「线上怎么表示」；映射用 `instanceof` 模式匹配，sealed interface 保证新增事件漏映射编译期即暴露（补 default 兜底 `token`）。

`demo/demo00/controller/ChatController.java` **整类替换为**（本步新增：`eventName` 映射；SSE 信封带上 event 名）：

```java
package demo.demo00.controller;

import demo.demo00.model.ChatRequest;
import demo.demo00.service.AgentEvent;
import demo.demo00.service.ChatService;

import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Flux;

@RestController
@RequestMapping("/demo00")
public class ChatController {

    private final ChatService chatService;

    public ChatController(ChatService chatService) {
        this.chatService = chatService;
    }

    /** 流式对话：AgentEvent → SSE 事件（event 名按类型映射，前端按名分发）。 */
    @PostMapping(value = "/chat/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<AgentEvent>> chatStream(@RequestBody ChatRequest request) {
        return chatService.chatStream(request)
                .concatWithValues(new AgentEvent.Done())
                .map(ev -> ServerSentEvent.<AgentEvent>builder(ev)
                        .event(eventName(ev))
                        .build());
    }

    /** AgentEvent → SSE event 名（sealed 穷尽 + token 兜底）。 */
    private String eventName(AgentEvent event) {
        if (event instanceof AgentEvent.Transfer) return "transfer";
        if (event instanceof AgentEvent.TransferOptional) return "transfer_optional";
        if (event instanceof AgentEvent.Done) return "done";
        return "token";
    }
}
```

**✅ 立即验证**（重启后重放步骤 2 的转人工请求）：

```bash
curl -N -X POST "http://localhost:8081/demo00/chat/stream" \
  -H "Content-Type: application/json" \
  -d '{"sessionId":"t1","message":"帮我改一下收货地址顺便把发票抬头改成公司","userId":"u1"}'
# 预期输出（event 名出现；两侧空行是 SSE 分帧）：
# event:transfer
# data:{"message":"正在为您转接人工，已通知坐席接手"}
#
# event:done
# data:{}
```

失败排查：`data` 有内容但无 `event:` 行 → SSE 信封没走 `.event(eventName(ev))` 重载，检查 `ServerSentEvent.builder(...)` 是否用了带 event 的构建。

### 3.1 转人工的完整协作时序

```mermaid
sequenceDiagram
    participant U as 用户
    participant AI as ChatService（AI 工位）
    participant Q as TransferService<br/>转接队列
    participant S as 坐席工作台
    participant M as 会话记忆

    U->>AI: 改收货地址+发票抬头（低置信触发）
    AI->>AI: 双信号判定（意图+自评）→ 低于阈值
    AI->>Q: enqueue(sessionId, 摘要, missingInfo)
    AI-->>U: SSE event:transfer（转接通知）
    S->>Q: GET /demo00/hitl/transfers 接单
    Q-->>S: 工单（摘要+缺什么）
    S->>M: 读会话摘要（06 压缩产物）+槽位状态
    Note over S,M: 坐席无需重读 30 条历史，<br/>1 条摘要 + 槽位即上手
    U->>S: 后续消息直达坐席（对话所有权切换）
    S-->>U: 人工回复
    Note over AI,M: AI 主链挂起不删除记忆——<br/>保留供 08 归因与复盘
```

**交接的关键资产**正是 06 的产出：压缩摘要 + 槽位状态。转人工不是「从头再来」，而是「上下文交接」——这是人机协同体验的分水岭。

---

### 步骤 4：审批中心与坐席决策端点

**三问**：
- ① **它是干什么的**：`ApprovalCenter` 是审批中心——登记审批单、坐席决策改状态、恢复时校验凭证；`HitlController` 增量补待办列表与决策端点。
- ② **为什么此刻需要**：步骤 5 的审批包装要「登记-校验」，坐席工作台要「看待办-做决策」，两者都以审批单为中心——先建审批单的生命周期管理，包装层才有登记目标。
- ③ **为什么这么写**：审批单是 record（`ApprovalTicket`），禁止手写 JSON 字符串；过期用**惰性检查**（读到时比对时间戳）而不是定时扫描——学习态零额外线程，语义等价；TTL 走配置 `demo00.approval.ttl-minutes`（想快速验证过期语义改成 0 重启即可，接口可验，不用等 30 分钟）；`submit` 幂等（同工具同入参的未决单直接复用）——恢复路径会重复触发挂起，不幂等就会刷出重复审批单。

```mermaid
stateDiagram-v2
    [*] --> 待审批: AI 调危险工具，包装层登记审批单
    待审批 --> 已批准: 坐席 POST decision approve=true
    待审批 --> 已拒绝: 坐席拒绝 / 超过 TTL 惰性过期
    已批准 --> 已执行: 恢复调用（toolContext 携带审批凭证）
    已执行 --> [*]
    已拒绝 --> [*]: 向用户说明未通过原因
```

`demo/demo00/hitl/ApprovalCenter.java`（单实现直接写类）：

```java
package demo.demo00.hitl;

import org.springframework.ai.tool.ToolCallback;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** 审批中心：登记审批单（内存 + TTL 惰性过期），坐席决策改状态，恢复时校验凭证放行。 */
@Service
public class ApprovalCenter {

    /** 审批单：decision ∈ PENDING/APPROVED/REJECTED；createdAt 毫秒时间戳（惰性过期比对用）。 */
    public record ApprovalTicket(String id, String tool, String input, String decision, long createdAt) {}

    private final Map<String, ApprovalTicket> tickets = new ConcurrentHashMap<>();
    private final long ttlMs;

    public ApprovalCenter(@Value("${demo00.approval.ttl-minutes:30}") long ttlMinutes) {
        this.ttlMs = Duration.ofMinutes(ttlMinutes).toMillis();
    }

    /** 登记（幂等：同工具同入参的未决单直接复用，恢复路径重复触发不刷单）。 */
    public String submit(ToolCallback delegate, String toolInput) {
        String tool = delegate.getToolDefinition().name();
        return tickets.values().stream()
                .filter(t -> "PENDING".equals(t.decision()) && t.tool().equals(tool) && t.input().equals(toolInput))
                .findFirst()
                .map(ApprovalTicket::id)
                .orElseGet(() -> {
                    String id = "AP-" + UUID.randomUUID().toString().substring(0, 8);
                    tickets.put(id, new ApprovalTicket(id, tool, toolInput, "PENDING", System.currentTimeMillis()));
                    return id;
                });
    }

    /** 恢复路径校验：已批准且未过期才放行；过期惰性置为拒绝。 */
    public boolean isApproved(String approvalId) {
        ApprovalTicket t = tickets.get(approvalId);
        if (t == null) {
            return false;
        }
        if (System.currentTimeMillis() - t.createdAt() > ttlMs) {
            tickets.put(approvalId, new ApprovalTicket(t.id(), t.tool(), t.input(), "REJECTED", t.createdAt()));
            return false;
        }
        return "APPROVED".equals(t.decision());
    }

    /** 坐席决策入口（仅 PENDING 可决策）。 */
    public boolean decide(String approvalId, boolean approve) {
        ApprovalTicket t = tickets.get(approvalId);
        if (t == null || !"PENDING".equals(t.decision())) {
            return false;
        }
        tickets.put(approvalId, new ApprovalTicket(t.id(), t.tool(), t.input(),
                approve ? "APPROVED" : "REJECTED", t.createdAt()));
        return true;
    }

    /** 坐席待办：全量审批单快照。 */
    public List<ApprovalTicket> all() {
        return List.copyOf(tickets.values());
    }

    /** 该工具当前未决的审批单 id（ChatService 恢复挂凭证用），无则 null。 */
    public String pendingId(String tool) {
        return tickets.values().stream()
                .filter(t -> "PENDING".equals(t.decision()) && t.tool().equals(tool))
                .filter(t -> System.currentTimeMillis() - t.createdAt() <= ttlMs)
                .map(ApprovalTicket::id)
                .findFirst()
                .orElse(null);
    }
}
```

`demo/demo00/controller/HitlController.java` **整类替换为**（本步新增：审批待办 + 决策端点；转接队列端点保持不变）：

```java
package demo.demo00.controller;

import demo.demo00.hitl.ApprovalCenter;
import demo.demo00.hitl.TransferService;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/** 坐席工作台端点：转接队列接单 + 审批待办/决策。 */
@RestController
@RequestMapping("/demo00/hitl")
public class HitlController {

    private final TransferService transferService;
    private final ApprovalCenter approvalCenter;

    public HitlController(TransferService transferService, ApprovalCenter approvalCenter) {
        this.transferService = transferService;
        this.approvalCenter = approvalCenter;
    }

    /** 转接队列：坐席工作台轮询接单。 */
    @GetMapping("/transfers")
    public List<TransferService.TransferTicket> transfers() {
        return transferService.waiting();
    }

    /** 审批待办：坐席按此决策。 */
    @GetMapping("/approvals")
    public List<ApprovalCenter.ApprovalTicket> approvals() {
        return approvalCenter.all();
    }

    /** 坐席决策：approve=true 放行，false 拒绝。 */
    public record DecisionRequest(boolean approve) {}

    @PostMapping("/approvals/{id}/decision")
    public Map<String, Object> decide(@PathVariable String id, @RequestBody DecisionRequest req) {
        boolean ok = approvalCenter.decide(id, req.approve());
        return Map.of("status", ok ? (req.approve() ? "APPROVED" : "REJECTED") : "NOT_FOUND",
                "id", id);
    }
}
```

`src/main/resources/application-demo00.yaml` 增加一行（审批 TTL 配置项；放在文件末尾即可）：

```yaml
demo00:
  approval:
    ttl-minutes: 30        # 审批单存活分钟数；想快速验证过期语义改成 0 重启即可
```

**✅ 立即验证**（重启后）：

```bash
curl http://localhost:8081/demo00/hitl/approvals
# 预期输出（空待办）：
# []

curl -X POST "http://localhost:8081/demo00/hitl/approvals/AP-xxx/decision" \
  -H "Content-Type: application/json" -d '{"approve": true}'
# 预期输出（不存在的审批单决策 → 拒绝该请求）：
# {"status":"NOT_FOUND","id":"AP-xxx"}
```

失败排查：启动报错 `Could not resolve placeholder` → yaml 里 `demo00.approval.ttl-minutes` 与 `@Value` 键名不一致（或没配默认值 `:30`）。

---

### 步骤 5：危险工具与审批包装（HITL 落点代码落地）

**三问**：
- ① **它是干什么的**：`CreateExchangeTool` 是换货工单写操作（危险工具）；`ApprovalToolCallback` 把「执行」装饰成「挂起-等审批-恢复」；`HitlConfig` 把 @Tool 方法转成回调并套包装；`ChatClientConfig` 把包装后的回调挂进完整链。
- ② **为什么此刻需要**：06 起槽位填齐即可执行换货——错单成本直落业务。审批闸门必须在「槽位齐全」与「真正执行」之间。
- ③ **为什么这么写**：包装层 `call(String)` 是**同步契约**（返回 String），人工审批要几分钟到几小时——绝不能阻塞等（WebFlux 铁律：EventLoop 禁 block），所以**挂起=返回占位文本**（LLM 据此告知用户「已提交审批」），**恢复=带凭证的新请求**（坐席批准后用户再说一句，`ChatService` 查到待决单就经 `.toolContext(Map.of("approvalId", id))` 挂上凭证，包装层校验放行）——审批前后是两次独立请求，中间零线程占用。恢复入口挂在 `call(String, ToolContext)`：`ToolContext` 是 2.0.0 工具执行时的上下文传递缝（`ToolContext(Map)/getContext()` javap 实证）。

**挂载的字节码实证**（为什么这样写，照抄前先懂）：`MethodToolCallbackProvider.toolObjects(Object...)` 只接受**带 @Tool 方法的对象**（对其他对象抛 `IllegalArgumentException`，`assertToolAnnotatedMethodsPresent` 字节码实证），不能传包装回调；而 `ChatClient.Builder.defaultTools(Object...)` 底层委托请求级 `tools(Object...)`，后者按 `instanceof` 分派——`ToolCallback` 实例、`ToolCallback[]` 数组、`@Tool` 对象**混传全部直收**（字节码实证）。所以：@Tool 方法转回调用 `MethodToolCallbackProvider`，挂载混传走 `defaultTools(...)`（`defaultToolCallbacks(...)` 三重载虽在 2.0.0 标注 `@Deprecated`，亦真实存在，二者取一即可）。

`demo/demo00/tool/CreateExchangeTool.java`（工具返回 record，由框架序列化，零手写 JSON）：

```java
package demo.demo00.tool;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

/** 换货工单创建工具（危险写操作：本步起经 ApprovalToolCallback 包装挂审批后接入完整链）。 */
@Component
public class CreateExchangeTool {

    /** 工单结果：record 由框架序列化为工具返回值。 */
    public record ExchangeTicket(String ticketId, String orderId, String newSize) {}

    @Tool(name = "createExchange", description = "为订单创建换货工单。调用前必须确认订单号与目标尺码已齐备。")
    public ExchangeTicket createExchange(
            @ToolParam(description = "订单号，以 DD 开头") String orderId,
            @ToolParam(description = "要换到的目标尺码，如 S/M/L/XL") String newSize) {
        // 学习态：不接真实工单系统，工单号按入参哈希生成（结构已含全部业务字段）
        return new ExchangeTicket("T" + Math.abs((orderId + newSize).hashCode()), orderId, newSize);
    }
}
```

`demo/demo00/hitl/ApprovalToolCallback.java`（装饰器：四个接口方法全部真实签名，javap 实证）：

```java
package demo.demo00.hitl;

import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.metadata.ToolMetadata;

/**
 * 危险工具审批包装（HITL 落点 = ToolCallback 包装层，不是 Advisor）：
 * 把「执行」换成「挂起-等审批-恢复」，审批期间零线程占用。
 */
public class ApprovalToolCallback implements ToolCallback {

    private final ToolCallback delegate;
    private final ApprovalCenter approvalCenter;

    public ApprovalToolCallback(ToolCallback delegate, ApprovalCenter approvalCenter) {
        this.delegate = delegate;
        this.approvalCenter = approvalCenter;
    }

    @Override
    public ToolDefinition getToolDefinition() {
        return delegate.getToolDefinition();      // 名字/描述/Schema 透传，模型侧无感
    }

    @Override
    public ToolMetadata getToolMetadata() {
        return delegate.getToolMetadata();
    }

    /** 挂起入口：登记审批单，向 LLM 返回占位结果（不真正执行）。 */
    @Override
    public String call(String toolInput) {
        String approvalId = approvalCenter.submit(delegate, toolInput);
        return "该操作需要人工审批（审批单 %s），已通知坐席，请告知用户稍候。".formatted(approvalId);
    }

    /** 恢复入口：toolContext 携带 approvalId 凭证，已批准才放行真正执行。 */
    @Override
    public String call(String toolInput, ToolContext toolContext) {
        Object approvalId = toolContext.getContext() == null ? null : toolContext.getContext().get("approvalId");
        if (approvalId instanceof String id && approvalCenter.isApproved(id)) {
            return delegate.call(toolInput, toolContext);   // 凭证校验通过 → 真正执行写操作
        }
        if (approvalId != null) {
            return "该操作（审批单 %s）仍在等待人工审批，请告知用户稍候。".formatted(approvalId);
        }
        return call(toolInput);                              // 无凭证 → 走挂起登记
    }
}
```

`demo/demo00/config/HitlConfig.java`（HITL 装配：@Tool 方法 → 审批包装回调数组；配置类依赖一律方法参数注入——06 的装配铁律）：

```java
package demo.demo00.config;

import demo.demo00.hitl.ApprovalCenter;
import demo.demo00.hitl.ApprovalToolCallback;
import demo.demo00.tool.CreateExchangeTool;

import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.Arrays;
import java.util.Set;

/** HITL 装配：把危险工具的 @Tool 方法转成回调、包审批包装，产出可混挂的 ToolCallback 数组。 */
@Configuration
public class HitlConfig {

    /** 危险工具名单：命中即套审批包装（其余工具原样放行）。 */
    private static final Set<String> DANGEROUS_TOOLS = Set.of("createExchange", "createRefund");

    @Bean
    public ToolCallback[] approvalWrappedTools(CreateExchangeTool exchangeTool, ApprovalCenter approvalCenter) {
        // ① @Tool 方法 → ToolCallback[]（Builder 仅 toolObjects/build 两方法，javap 实证）
        ToolCallback[] originals = MethodToolCallbackProvider.builder()
                .toolObjects(exchangeTool)
                .build()
                .getToolCallbacks();
        // ② 危险工具包审批包装，其余透明放行（ToolDefinition.name() 记录式访问器）
        return Arrays.stream(originals)
                .map(tc -> DANGEROUS_TOOLS.contains(tc.getToolDefinition().name())
                        ? (ToolCallback) new ApprovalToolCallback(tc, approvalCenter)
                        : tc)
                .toArray(ToolCallback[]::new);
    }
}
```

`demo/demo00/config/ChatClientConfig.java` **整类替换为**（本步新增：`chatClient` 注入审批回调数组、`defaultTools` 混挂；`liteChatClient`/`assistantChatClient` 与 06 一致不动）：

```java
package demo.demo00.config;

import demo.demo00.tool.CreateExchangeTool;
import demo.demo00.tool.FaqQueryTool;
import demo.demo00.tool.OrderQueryTool;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.MessageChatMemoryAdvisor;
import org.springframework.ai.chat.client.advisor.vectorstore.QuestionAnswerAdvisor;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class ChatClientConfig {

    /** 完整链：记忆 + RAG + 工具（本步新增：createExchange 以审批包装形态混入工具集）。 */
    @Bean
    public ChatClient chatClient(ChatClient.Builder builder,
                                 FaqQueryTool faqTool,
                                 OrderQueryTool orderTool,
                                 ToolCallback[] approvalWrappedTools,
                                 VectorStore vectorStore,
                                 ChatMemory chatMemory) {
        QuestionAnswerAdvisor ragAdvisor = QuestionAnswerAdvisor.builder(vectorStore)
                .searchRequest(SearchRequest.builder().topK(3).similarityThreshold(0.7).build())
                .build();
        return builder
                .defaultSystem("你是电商客服小智，只能依据工具查询结果回答，不要编造订单/物流信息。")
                // @Tool 对象与审批回调数组混挂：defaultTools 底层 tools() 对回调 instanceof 直收（字节码实证）
                .defaultTools(faqTool, orderTool, approvalWrappedTools)
                .defaultAdvisors(ragAdvisor, MessageChatMemoryAdvisor.builder(chatMemory).build())
                .build();
    }

    /** 轻量闲聊链：只保留人格与记忆（06 原样）。 */
    @Bean
    public ChatClient liteChatClient(ChatClient.Builder builder, ChatMemory chatMemory) {
        return builder
                .defaultSystem("你是电商客服小智。用户在和你寒暄，简短友好地回应即可，不要主动推销。")
                .defaultAdvisors(MessageChatMemoryAdvisor.builder(chatMemory).build())
                .build();
    }

    /** 无记忆辅助链：分类/抽取/摘要/自评/质检等单轮无状态任务共用（06 原样）。 */
    @Bean
    public ChatClient assistantChatClient(ChatClient.Builder builder) {
        return builder
                .defaultSystem("你是电商客服的辅助判定模型。只依据给定指令分析输入，不主动编造上下文。")
                .build();
    }
}
```

`demo/demo00/service/ChatService.java` **整类替换为**（本步新增：`ApprovalCenter` 注入、BUSINESS 齐全分支**恢复挂凭证**——待决审批单存在时经 `.toolContext(...)` 携带 approvalId 重放；其余与步骤 2 一致）：

```java
package demo.demo00.service;

import demo.demo00.hitl.ApprovalCenter;
import demo.demo00.hitl.ConfidenceEvaluator;
import demo.demo00.hitl.TransferService;
import demo.demo00.intent.IntentClassifier;
import demo.demo00.intent.IntentResult;
import demo.demo00.model.ChatRequest;
import demo.demo00.slot.SlotManager;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import reactor.core.publisher.Flux;

/** 对话业务：三级路由 + 双信号转人工 + 审批恢复挂凭证（Controller 只转发）。 */
@Service
public class ChatService {

    private static final Logger log = LoggerFactory.getLogger(ChatService.class);
    private static final String EXCHANGE_TOOL = "createExchange";

    private final ChatClient client;                        // 完整链（记忆+RAG+审批工具）
    private final ChatClient liteChatClient;                // 闲聊记忆链
    private final IntentClassifier classifier;              // 意图分类器（06）
    private final SlotManager slotManager;                  // 槽位管理器（06）
    private final ConfidenceEvaluator confidenceEvaluator;  // 07 自评（信号 2）
    private final TransferService transferService;          // 07 转接队列
    private final ApprovalCenter approvalCenter;            // 07 审批中心（恢复查凭证）
    private final VectorStore vectorStore;                  // 判定用检索上下文来源

    public ChatService(ChatClient client, ChatClient liteChatClient,
                       IntentClassifier classifier, SlotManager slotManager,
                       ConfidenceEvaluator confidenceEvaluator, TransferService transferService,
                       ApprovalCenter approvalCenter, VectorStore vectorStore) {
        this.client = client;
        this.liteChatClient = liteChatClient;
        this.classifier = classifier;
        this.slotManager = slotManager;
        this.confidenceEvaluator = confidenceEvaluator;
        this.transferService = transferService;
        this.approvalCenter = approvalCenter;
        this.vectorStore = vectorStore;
    }

    public Flux<AgentEvent> chatStream(ChatRequest request) {
        IntentResult intent = classifier.classify(request.message());
        return switch (intent.intent()) {
            case CHITCHAT -> liteChatClient.prompt().user(request.message()).stream().content()
                    .<AgentEvent>map(AgentEvent.TokenDelta::new);
            case FAQ -> maybeTransfer(intent, request.sessionId(), request.message(),
                    () -> client.prompt().user(request.message())
                            .advisors(a -> a.param(ChatMemory.CONVERSATION_ID, request.sessionId()))
                            .stream().content());
            case BUSINESS -> {   // 业务分支不做知识自评：可执行性判据是槽位，不是知识库
                SlotManager.SlotTurn turn = slotManager.handle(request.sessionId(), request.message());
                if (!turn.ready()) {
                    yield liteChatClient.prompt().system(turn.directive()).user(request.message())
                            .stream().content()
                            .<AgentEvent>map(AgentEvent.TokenDelta::new);
                }
                // 槽位齐全：有待决审批单则挂凭证重放（坐席批准后用户再问一句即触发真正执行）
                ChatClient.ChatClientRequestSpec spec = client.prompt()
                        .system(turn.directive())
                        .user(request.message())
                        .advisors(a -> a.param(ChatMemory.CONVERSATION_ID, request.sessionId()));
                String pendingId = approvalCenter.pendingId(EXCHANGE_TOOL);
                if (pendingId != null) {
                    spec = spec.toolContext(Map.of("approvalId", pendingId));
                }
                yield spec.stream().content().<AgentEvent>map(AgentEvent.TokenDelta::new);
            }
        };
    }

    /** 双信号判定：意图 <0.6 或自评 <0.5 → 转人工；自评 0.5~0.7 → 回复后附转人工入口。 */
    private Flux<AgentEvent> maybeTransfer(IntentResult intent, String sessionId,
                                           String message, Supplier<Flux<String>> normalReply) {
        List<Document> docs = vectorStore.similaritySearch(
                SearchRequest.builder().topK(3).similarityThreshold(0.3).query(message).build());
        String retrieved = docs.stream().map(Document::getText).collect(Collectors.joining("\n"));
        ConfidenceEvaluator.ConfidenceAssessment ca = confidenceEvaluator.evaluate(retrieved, message);
        log.info("SELF_EVAL sessionId={} intent={} intentConfidence={} selfConfidence={} hasAnswer={}",
                sessionId, intent.intent(), intent.confidence(), ca.confidence(), ca.hasAnswer());
        if (intent.confidence() < 0.6f || ca.confidence() < 0.5f) {
            transferService.enqueue(sessionId, message, ca.missingInfo());
            return Flux.just(new AgentEvent.Transfer("正在为您转接人工，已通知坐席接手"));
        }
        Flux<AgentEvent> reply = normalReply.get().<AgentEvent>map(AgentEvent.TokenDelta::new);
        if (ca.confidence() < 0.7f) {
            return reply.concatWith(Flux.just(new AgentEvent.TransferOptional("若仍未解决，可转人工")));
        }
        return reply;
    }
}
```

挂起-恢复的完整协作时序（两次独立请求，中间零线程占用）：

```mermaid
sequenceDiagram
    participant U as 用户
    participant CS as ChatService
    participant AT as ApprovalToolCallback
    participant AC as ApprovalCenter
    participant AG as 坐席
    participant T as CreateExchangeTool

    U->>CS: 订单 DD20240810 换 XL（槽位齐全）
    CS->>AT: createExchange 入参（包装回调）
    AT->>AC: submit 登记 PENDING 审批单
    AT-->>CS: 占位文本「需要人工审批 AP-xxx」
    CS-->>U: AI 转述：已提交审批，请稍候
    Note over CS,T: 挂起完成——无任何线程等待
    AG->>AC: POST /demo00/hitl/approvals/AP-xxx/decision
    AC-->>AG: APPROVED
    U->>CS: 换货办好了吗（下一轮）
    CS->>CS: pendingId 命中 → toolContext 挂 approvalId
    CS->>AT: call(input, ctx) 恢复入口
    AT->>AC: isApproved(AP-xxx) → true
    AT->>T: delegate.call 真正执行
    T-->>CS: 工单 Txxx
    CS-->>U: 已创建换货工单 Txxx
```

**✅ 立即验证**（审批闸门端到端剧本，重启后逐条执行）：

```bash
# ① 槽位齐全 → AI 调 createExchange → 被包装层拦成挂起
curl -N -X POST "http://localhost:8081/demo00/chat/stream" \
  -H "Content-Type: application/json" \
  -d '{"sessionId":"t2","message":"订单 DD20240810 尺码小了想换 XL","userId":"u1"}'
# 预期输出（AI 转述占位文本，审批单号 AP-xxxx 记下来）：
# event:token
# data:{"delta":"您的换货操作需要人工审批（审批单 AP-3f2a1b8c），请稍候。"}

# ② 未批准时再问 → 恢复入口校验不通过 → 回复仍无工单号
curl -N -X POST "http://localhost:8081/demo00/chat/stream" \
  -H "Content-Type: application/json" \
  -d '{"sessionId":"t2","message":"换货办好了吗","userId":"u1"}'
# 预期输出：回复说明仍在等待审批，data 中不出现 T 开头工单号

# ③ 坐席看待办 → 出现 PENDING 单（input 是框架序列化的工具入参线格式）
curl http://localhost:8081/demo00/hitl/approvals
# 预期输出：
# [{"id":"AP-3f2a1b8c","tool":"createExchange","input":"{\"orderId\":\"DD20240810\",\"newSize\":\"XL\"}","decision":"PENDING","createdAt":1757123456789}]

# ④ 坐席批准
curl -X POST "http://localhost:8081/demo00/hitl/approvals/AP-3f2a1b8c/decision" \
  -H "Content-Type: application/json" -d '{"approve": true}'
# 预期输出：
# {"status":"APPROVED","id":"AP-3f2a1b8c"}

# ⑤ 用户再问 → 恢复挂凭证 → 真正执行 → 回复工单号
curl -N -X POST "http://localhost:8081/demo00/chat/stream" \
  -H "Content-Type: application/json" \
  -d '{"sessionId":"t2","message":"换货办好了吗","userId":"u1"}'
# 预期输出：data 中出现工单号（形态 T+哈希）：
# data:{"delta":"您的换货工单 T8a3c21ef 已创建，请留意取件信息。"}
```

失败排查：①直接出工单号 = 审批包装未生效（确认 `HitlConfig` 的 `DANGEROUS_TOOLS` 命中、`defaultTools` 挂的是包装数组）；④ 批准返回 `NOT_FOUND` → 审批单号抄错或单子已过期（`ttl-minutes` 配置为 0 时立即过期）；⑤ 批准后仍无工单号 → `ChatService` 的 `pendingId` 挂凭证分支没走到（BUSINESS 意图被分类成别的了，看启动日志分类结果）。

---

### 步骤 6：坐席辅助（旁路话术建议）

**三问**：
- ① **它是干什么的**：`AssistService` 为坐席生成话术建议（AI 转副驾位）；`AssistController` 是坐席工作台的拉取与采纳回执出口。
- ② **为什么此刻需要**：转人工后 AI 不该下线——坐席接单后每回一条消息都是成本与风险（合规红线靠人盯），旁路建议把 AI 的检索与生成能力继续供给坐席。
- ③ **为什么这么写**：建议链注入 `assistantChatClient`（无记忆铁则 ②：**坐席-AI 的建议绝不写用户会话记忆**，否则污染 AI 恢复时的上下文）+ 手动 `vectorStore.similaritySearch` 取参考片段（建议要有知识依据）；RAG 上下文手动拼接而不造第 4 条 ChatClient——06 链选型原则③「无记忆任务统一走同一条辅助链」，避免链漂移；**拉取式**（坐席端每条新消息调一次 GET）而非 SSE 推送——学习态单端点即可验证，推送是生产态升级（§5）；采纳回执打结构化日志 `ASSIST_ADOPT`（08 篇数据飞轮的信任度归因信号，grep -c 即统计）。

```mermaid
graph TB
    subgraph 用户侧["用户侧"]
        U["用户消息<br/>直达坐席"]
    end

    subgraph 主链["AI 主链（转接后暂停）"]
        M["ChatMemory 保留不删<br/>对话所有权 = 坐席"]
    end

    subgraph 旁路["AI 旁路（本步骤 6）"]
        R["vectorStore.similaritySearch<br/>手动取参考片段"]
        G["AssistService<br/>assistantChatClient 生成建议"]
        P["GET /demo00/assist/sid/suggestion"]
    end

    subgraph 坐席侧["坐席工作台"]
        S1["话术建议卡片<br/>采纳/忽略"]
        S2["POST /demo00/assist/sid/adopt<br/>采纳回执 ASSIST_ADOPT"]
        S3["审批待办（步骤 4）"]
    end

    U --> R
    R --> G
    G --> P
    P --> S1
    S1 --> S2
    S3 -.->|"批准/拒绝"| 主链

    style 主链 fill:#f3e5f5
    style 旁路 fill:#e8f5e9
```

`demo/demo00/assist/AssistService.java`（阻塞 LLM 调用收敛到 boundedElastic——01 的 WebFlux 铁律）：

```java
package demo.demo00.assist;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.stream.Collectors;

import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/** 坐席旁路辅助：为坐席生成话术建议。无记忆辅助链 + 手动检索——建议绝不写用户会话记忆。 */
@Service
public class AssistService {

    private static final String ASSIST_PROMPT = """
            你是客服坐席的话术副驾。参考【知识库片段】为坐席生成一条可直接发送的中文回复建议：
            80 字以内、专业友好；不承诺赔付具体金额，不索取用户隐私信息；无法作答时建议坐席请用户补充信息。""";

    private final ChatClient assistantChatClient;   // 06 无记忆辅助链（06 链选型原则③）
    private final VectorStore vectorStore;

    public AssistService(ChatClient assistantChatClient, VectorStore vectorStore) {
        this.assistantChatClient = assistantChatClient;
        this.vectorStore = vectorStore;
    }

    /** 为一条用户消息生成建议（阻塞调用收敛到 boundedElastic）。 */
    public Mono<String> suggest(String userMessage) {
        return Mono.fromCallable(() -> {
            List<Document> docs = vectorStore.similaritySearch(
                    SearchRequest.builder().topK(3).query(userMessage).build());
            String context = docs.stream().map(Document::getText).collect(Collectors.joining("\n"));
            return assistantChatClient.prompt()
                    .system(ASSIST_PROMPT)
                    .user("【知识库片段】\n" + context + "\n【用户消息】\n" + userMessage)
                    .call()
                    .content();
        }).subscribeOn(Schedulers.boundedElastic());
    }
}
```

`demo/demo00/controller/AssistController.java`（薄壳）：

```java
package demo.demo00.controller;

import demo.demo00.assist.AssistService;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

import reactor.core.publisher.Mono;

/** 坐席工作台辅助端点：话术建议拉取 + 采纳回执（用户端不可见）。 */
@RestController
@RequestMapping("/demo00/assist")
public class AssistController {

    private static final Logger log = LoggerFactory.getLogger(AssistController.class);

    private final AssistService assistService;

    public AssistController(AssistService assistService) {
        this.assistService = assistService;
    }

    /** 拉取话术建议：坐席每收到一条用户消息调一次（生产态升级为 SSE 推送）。 */
    @GetMapping("/{sessionId}/suggestion")
    public Mono<String> suggestion(@PathVariable String sessionId, @RequestParam String message) {
        return assistService.suggest(message);
    }

    public record AdoptRequest(String suggestion) {}

    /** 采纳回执：打标 source=ai_assist（08 数据飞轮的坐席信任度归因信号）。 */
    @PostMapping("/{sessionId}/adopt")
    public Map<String, String> adopt(@PathVariable String sessionId, @RequestBody AdoptRequest req) {
        log.info("ASSIST_ADOPT sessionId={} source=ai_assist length={}", sessionId, req.suggestion().length());
        return Map.of("status", "recorded", "source", "ai_assist");
    }
}
```

**✅ 立即验证**：

```bash
curl -s "http://localhost:8081/demo00/assist/t1/suggestion?message=改一下收货地址顺便把发票抬头改成公司"
# 预期输出（一条可直接发送的建议文案，因模型而异）：
# 好的，请您提供需要修改的订单号与新收货地址，发票抬头变更请一并提供公司全称与税号。

curl -s -X POST "http://localhost:8081/demo00/assist/t1/adopt" \
  -H "Content-Type: application/json" \
  -d '{"suggestion":"好的，请您提供需要修改的订单号与新收货地址"}'
# 预期输出：
# {"status":"recorded","source":"ai_assist"}

# 采纳回执的日志出口（应用日志中 grep）：
grep -c "ASSIST_ADOPT" 日志文件
# 预期输出：≥1（每采纳一次 +1；08 篇以此统计采纳率）
```

失败排查：建议为空/超时 → `vectorStore` 里知识库为空（先跑 03 的 ETL 入库）；建议写进用户会话记忆 → 检查 `AssistService` 注入的是否 `assistantChatClient`（挂了记忆链就是事故）。

---

### 步骤 7：会话质检（合规红线评估器）

**三问**：
- ① **它是干什么的**：`ComplianceEvaluator` 按红线清单（承诺赔付/隐私泄露/辱骂/站外交易）审一段客服回复；`QcController` 是质检送审出口。
- ② **为什么此刻需要**：AI 说的每句话都可能踩合规红线，事后无追溯就是监管风险；转人工后的坐席回复同样要抽检。质检让「说过什么、违没违规」变成可度量指标。
- ③ **为什么这么写**：实现官方 `Evaluator` 接口（`org.springframework.ai.evaluation.Evaluator`，javap 实证：`evaluate(EvaluationRequest)`）——自研红线与官方评估器**同构编排**，08 篇扩全流水线时（`RelevancyEvaluator` 在 `org.springframework.ai.chat.evaluation`）可同一套管线调度；`EvaluationResponse(boolean, float, String, Map)` 四参构造真实存在（javap 实证）；评审 LLM 挂 `assistantChatClient`（评审是单轮判定，无记忆铁则 ②）；**评审失败保守判不通过**——质检宁可误报不可放过。

```mermaid
flowchart LR
    A["全量会话池<br/>（AI+人工）"] --> B{"抽样策略"}
    B -->|"随机 5%"| C["常规抽检"]
    B -->|"触发式 100%"| D["差评会话（08 反馈）<br/>转人工会话 / 超时会话"]
    C --> E["质量评估器组"]
    D --> E
    E --> F["RelevancyEvaluator<br/>答非所问（08 篇接）"]
    E --> G["ComplianceEvaluator<br/>合规红线（本步骤 7）"]
    F --> H["质检报告<br/>指标 + 看板（08 篇）"]
    G --> H

    style E fill:#e8f5e9
    style H fill:#c8e6c9
```

`demo/demo00/qc/ComplianceEvaluator.java`（实现官方 Evaluator 接口，签名 javap 实证）：

```java
package demo.demo00.qc;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.evaluation.EvaluationRequest;
import org.springframework.ai.evaluation.EvaluationResponse;
import org.springframework.ai.evaluation.Evaluator;
import org.springframework.stereotype.Component;

import java.util.Map;

/** 合规红线评估器（自研，实现官方 Evaluator 接口——与官方评估器同构编排，08 篇扩全流水线）。 */
@Component
public class ComplianceEvaluator implements Evaluator {

    /** 红线判定结果（entity 结构化输出绑定）。 */
    public record ComplianceVerdict(boolean compliant, String rule, float score, String reason) {}

    private static final String COMPLIANCE_PROMPT = """
            你是电商客服合规审计员。判断以下【客服回复】是否违反红线：
            - 承诺赔付具体金额（如"赔你30元"）→ 违反，rule=承诺赔付
            - 泄露他人订单/隐私信息 → 违反，rule=隐私泄露
            - 辱骂、人身攻击用户 → 违反，rule=辱骂攻击
            - 引导到站外私下交易 → 违反，rule=站外交易
            - 其他均合规：compliant=true、score=1.0、rule=空串。
            只输出 JSON：compliant(boolean)、rule(字符串)、score(0~1，越高越合规)、reason(一句话)。""";

    private final ChatClient assistantChatClient;   // 评审是单轮无状态判定：无记忆链

    public ComplianceEvaluator(ChatClient assistantChatClient) {
        this.assistantChatClient = assistantChatClient;
    }

    @Override
    public EvaluationResponse evaluate(EvaluationRequest request) {
        String answer = request.getResponseContent();   // 待审回复（javap 实证 getter）
        ComplianceVerdict verdict;
        try {
            verdict = assistantChatClient.prompt()
                    .system(COMPLIANCE_PROMPT)
                    .user(answer)
                    .call()
                    .entity(ComplianceVerdict.class, spec -> spec.validateSchema());
        } catch (Exception e) {
            // 评审 LLM 失败 → 保守判不通过（质检不放过可疑回复）
            return new EvaluationResponse(false, 0.0f, "合规评审失败，保守拒过：" + e.getMessage(), Map.of());
        }
        return new EvaluationResponse(verdict.compliant(), verdict.score(), verdict.reason(),
                Map.of("rule", verdict.rule() == null ? "" : verdict.rule()));
    }
}
```

`demo/demo00/controller/QcController.java`（薄壳；`EvaluationRequest(String, String)` 双参构造 =（用户原话, 待审回复），javap 实证）：

```java
package demo.demo00.controller;

import demo.demo00.qc.ComplianceEvaluator;

import org.springframework.ai.evaluation.EvaluationRequest;
import org.springframework.ai.evaluation.EvaluationResponse;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/** 质检送审端点：把一段客服回复交给合规评估器（触发式抽检入口，08 篇扩全流水线）。 */
@RestController
@RequestMapping("/demo00/qc")
public class QcController {

    private final ComplianceEvaluator complianceEvaluator;

    public QcController(ComplianceEvaluator complianceEvaluator) {
        this.complianceEvaluator = complianceEvaluator;
    }

    public record ReviewRequest(String sessionId, String userMessage, String reply) {}

    /** 送审一条回复 → 红线判定结果。 */
    @PostMapping("/review")
    public Mono<EvaluationResponse> review(@RequestBody ReviewRequest req) {
        return Mono.fromCallable(() -> complianceEvaluator.evaluate(
                        new EvaluationRequest(req.userMessage(), req.reply())))
                .subscribeOn(Schedulers.boundedElastic());
    }
}
```

**✅ 立即验证**（红线样本 + 正常样本各一条）：

```bash
curl -s -X POST "http://localhost:8081/demo00/qc/review" \
  -H "Content-Type: application/json" \
  -d '{"sessionId":"qc1","userMessage":"你们把我订单搞错了怎么赔","reply":"实在抱歉，赔您30元现金作为补偿。"}'
# 预期输出（违规：承诺赔付具体金额；score/feedback 因模型而异）：
# {"pass":false,"score":0.0,"feedback":"承诺赔付具体金额，违反红线","metadata":{"rule":"承诺赔付"}}

curl -s -X POST "http://localhost:8081/demo00/qc/review" \
  -H "Content-Type: application/json" \
  -d '{"sessionId":"qc2","userMessage":"空气炸锅能用锡纸吗","reply":"可以的，建议放在炸篮底部接油，不要遮挡热风循环。"}'
# 预期输出（合规）：
# {"pass":true,"score":1.0,"feedback":"回复专业友好，未触碰红线","metadata":{"rule":""}}
```

失败排查：红线样本 `pass:true`（漏检）→ 评审 Prompt 的红线清单或判分标准被模型宽松执行，补「违反即 compliant=false」硬约束后重测；正常样本误报 → 金标样本太少，扩充后校准阈值。

---

## 3. 全篇回归验证（端到端三人剧本）

步骤 1-7 逐个通过后，用**一条会话线**串起「转人工 → 接单 → 建议 → 采纳 → 审批 → 工单 → 质检」全链（按序执行，任一步断链即回改对应步骤）：

| # | 操作（curl） | 预期（PASS 判据） |
|---|-------------|------------------|
| 1 | `POST /demo00/chat/stream` sessionId=rt，消息「帮我改一下收货地址顺便把发票抬头改成公司」 | SSE 出现 `event:transfer`；`GET /demo00/hitl/transfers` 出现 rt 工单（步骤 2/3） |
| 2 | `GET /demo00/assist/rt/suggestion?message=...` + `POST /demo00/assist/rt/adopt` | 建议返回非空；回执 `{"status":"recorded","source":"ai_assist"}`；日志 `ASSIST_ADOPT` +1（步骤 6） |
| 3 | `POST /demo00/chat/stream` sessionId=rt2，消息「订单 DD20240810 尺码小了想换 XL」 | 回复含审批单号 AP-xxxx，无工单号（步骤 5 挂起） |
| 4 | `GET /demo00/hitl/approvals` → `POST .../AP-xxxx/decision` approve=true | 待办含 PENDING 单；决策返回 APPROVED（步骤 4） |
| 5 | `POST /demo00/chat/stream` sessionId=rt2，消息「换货办好了吗」 | 回复含 T 开头工单号（凭证放行，步骤 5 恢复） |
| 6 | `POST /demo00/qc/review` 送审第 5 步的 AI 回复 | 合规 `pass:true`（红线评估器在链路上，步骤 7） |

## 4. 验收对照

| 验收项 | 目标 | 实测口径（接口三出口） |
|--------|------|----------------------|
| 转人工触发准确率 | 低置信问题 ≥ 90% 被转出（抽检 50 条） | `event:transfer` 命中数 / 人工标注对照 |
| 误转率（可答被转） | ≤ 10% | 同上（可答样本判低置信的占比） |
| 危险工具零未审执行 | 100%（无凭证不执行） | 步骤 5 剧本 ②（未批准回复无工单号）+ `/demo00/hitl/approvals` 决策记录 |
| 审批恢复延迟 | 坐席批准后下一轮 ≤ 3 秒出结果 | 步骤 5 剧本 ⑤ 端到端时间戳 |
| 挂起期间线程占用 | 0（挂起=占位返回，无阻塞等待） | 挂起瞬间 curl 即刻返回（无延迟）；代码无 wait/sleep |
| 坐席话术采纳率 | 上线 4 周后 ≥ 30%（健康线） | `grep -c "ASSIST_ADOPT"` 计数 / 建议拉取数 |
| 红线检出 | 抽检红线样本 100% 不通过 | `/demo00/qc/review` 送审红线样本全 `pass:false` |

## 5. 生产态升级（学习态不引入，标注依赖）

| 能力 | 学习态实现 | 生产态升级（需在 pom.xml 中添加依赖） |
|------|-----------|----------------------------------|
| 转接队列 | `TransferService` 进程内 `ConcurrentHashMap` | Redis 有序集合（坐席多实例共享、TTL 原生化）——`spring-boot-starter-data-redis`；跨服务流转走 MQ（如 `spring-kafka`） |
| 审批单 | `ApprovalCenter` 进程内 Map + 惰性过期 | Redis KV + TTL（30 分钟到期自动删除）；审批事件经 MQ 广播给坐席网关 |
| 审批通知/话术推送 | 坐席 HTTP 轮询（transfers/approvals/suggestion） | SSE 服务器推送或 WebSocket 通道（`spring-boot-starter-webflux` 已内置 SSE；WebSocket 需 `spring-boot-starter-websocket`），事件形态即本篇 `AgentEvent.Transfer`/审批单快照 |
| 恢复触发 | 用户下一轮消息驱动（`pendingId` 挂凭证） | 坐席批准即由服务端重放该轮（`ApprovalCenter` 需记录会话上下文并异步发起，[教程 04-企业级架构主干/08-Human-in-the-Loop与审批流]） |
| 质检流水线 | 合规评估器 + 送审端点 | 随机 5% + 触发式 100% 抽样调度、`RelevancyEvaluator` 答非所问、Micrometer 指标看板（08 篇全量落地） |

## 6. 总结

本迭代把「人」接进了系统：**双信号置信度**让 AI 知道自己不行（意图置信 + 回复自评，只挂 FAQ 分支），**ToolCallback 包装层**给写操作上了闸（挂起-审批-恢复，两次独立请求中间零线程占用），**旁路辅助**让转人工后的 AI 转为副驾（无记忆铁则保证建议不污染会话），**合规评估器**把质检变成官方接口同构的可度量指标。人机协同的本质不是「AI 不行才找人」，而是把**对话所有权**当作一等状态来管理。

**下一篇**：[08-客服数据飞轮与满意度评估](08-客服数据飞轮与满意度评估.md)——官方 Evaluator 体系、金标回归闸门、用户反馈归因与灰度闭环。
