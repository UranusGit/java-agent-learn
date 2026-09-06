# 08-多 Agent 评估与调优

> **定位**：给平台装上**评估面**。前七篇把编排引擎做到了"可运营"（版本化、可补偿、可续跑、可跨组织），但有一个问题始终没回答：**协作质量好不好？** 路由准确率在 [00-需求分析与架构设计 §1.2] 定了 ≥90% 的目标却从未实测；并行度是拍脑袋定的；模板/Prompt 改一版，靠肉眼抽查判断有没有变差。本篇补齐四个能力——**协作质量度量**（完成率 / Token 效率，经事件总线旁路采集）、**群体反思**（独立评审互评 + 交叉冲突检测）、**金标任务集回归**（官方 Evaluator + 路由准确率闸门）、**编排拓扑实验**（并行度三组对照 / 角色增减借 06 篇灰度做 A/B）。**本篇组织 = 步骤流**：7 个步骤，每步一小段代码（每块 ≤50 行）+ `✅ 立即验证`（完整 curl + 预期输出原文 + 一行失败排查，内联本步）。**抄完一步、跑一步、看到效果，再进下一步**。所有类只在被使用的步骤出现（铁律五零提前）。

> **学习态口径**：金标库 / Token 台账 / 反思台账 / 实验记录**全部内存实现**（`ConcurrentHashMap` append-only），与 00 篇 §3.2 的学习态总口径一致；PostgreSQL 持久化、Prometheus 端点、CI 集成放 §10 生产态蓝图。回归闸门学习态经**管理端点**手动触发（`blocked` 字段即闸门判定），生产态由 CI 调同一端点阻断合入——闸门语义不变，触发方式升级。

> **读者画像**：已完成迭代一~三与 05-07，平台功能闭环，现在要回答"这套多 Agent 协作到底好不好、改动有没有劣化"的开发者与团队负责人。

> **前置阅读**：[05-核心代码讲解](05-核心代码讲解.md)（AgentExecutor 执行全貌）、[06-DAG工作流编排深化](06-DAG工作流编排深化.md)（步骤 2 的模板灰度切流——本篇步骤 7 的 A/B 实验设施）。

> **关联锚点**：「遇到阻塞？→ [教程 08-架构师进阶/03-自我反思与Agent评估]、[教程 08-架构师进阶/07-数据飞轮与持续改进]、[教程 04-企业级架构主干/02-全链路可观测性]；想深入？→ [附录 05-SpringAI2-API基准]」

> **API 真实性**：本篇全部 Spring AI 元素已对本地 2.0.0 jar 逐一 javap 实证（基线 [附录 05-SpringAI2-API基准]）：
> - **Evaluator 体系两层包名**：接口层 `org.springframework.ai.evaluation.Evaluator` / `EvaluationRequest` / `EvaluationResponse` 在 **spring-ai-commons** jar；实现层 `org.springframework.ai.chat.evaluation.RelevancyEvaluator` / `FactCheckingEvaluator` 在 **spring-ai-client-chat** jar。`EvaluationRequest(String userText, String responseContent)` 构造真实；`EvaluationResponse.isPass()` / `getScore()`（float）/ `getFeedback()` 真实。
> - **RelevancyEvaluator**：构造器 `RelevancyEvaluator(ChatClient.Builder)` 与静态 `builder()`（Builder 的 `chatClientBuilder(ChatClient.Builder)` → `build()`）双形态均真实；`FactCheckingEvaluator.forBespokeMinicheck(ChatClient.Builder)` 真实。构造基于 **`ChatClient.Builder`**，不是 `ChatModel`。
> - **Token 采集链**：`ChatClient.StreamResponseSpec.chatResponse()` → `Flux<ChatResponse>` 真实；`ChatResponse.getMetadata().getUsage()` → `Usage` 真实；`Usage.getPromptTokens()/getCompletionTokens()` 返回 **`Integer`（包装类型，可能为 null）**、`getTotalTokens()` 为 default 方法返回 `Integer`；`Generation.getOutput()` → `AssistantMessage`、`getText()` 真实。
> - **流式 usage 开关**：`OpenAiChatOptions.StreamOptions`（record：`includeObfuscation/includeUsage/additionalProperties`）与 `OpenAiChatOptions.Builder.streamOptions(...)` 真实存在——**OpenAI 协议流式默认不返回 usage**，不开 `includeUsage(true)` 则 `getUsage()` 恒为 null（初学者必踩坑，步骤 2 处理）。
> - Micrometer `Counter.increment(double)` / `MeterRegistry.counter(...)` 为真实 API。

---

## 1. 四问

| 问 | 答 |
|----|----|
| **新增了什么需求** | ① 协作质量不可度量——完成率是唯一被看过的数，Token/耗时没有任何计量；② 路由准确率目标 ≥90%（[00 §1.2]）从未实测，五维评分的权重从未校准；③ 模板/Prompt/模型改动上线凭肉眼抽查，无回归手段；④ 并行度、是否保留 MERGE 节点、要不要加前置 reviewer——拓扑决策全靠感觉 |
| **影响了哪些模块** | 新增 `service/evaluation/` 子域包：`GoldenTask`/`GoldenTaskStore`（金标考卷）、`CollaborationMetricsCollector`（事件总线 + Token 流 → Micrometer）、`TokenLedger`（任务级 Token 台账）、`GroupReflectionService` + `ReflectionReport`/`ReflectionLedger`（群体反思）、`GoldenRegressionRunner`（回归闸门）、`TopologyExperimentStore`（实验记录）；新增 `controller/EvaluationController`（评估面统一出口）；`TaskStateStore` 增量 `EvalEvent` 旁路总线；`AgentExecutor` 升级 Token 感知（`chatResponse()` 双取）；`DagEngine` 并行度参数化；`application-demo02.yaml` 增量 |
| **架构如何演进** | 执行面（编排引擎）之上增加**评估面**：事件旁路采集（不改执行链路）→ 指标 → 群体反思 → 金标回归 → 拓扑实验 → 结论回写执行面配置。评估面与执行面分离，是 [教程 04-企业级架构主干/00-管控分离架构] 思想在质量维度的再次应用 |
| **上一版痛点是什么** | ① 指标缺失：出事故只能翻日志，无法回答"这个月协作质量趋势"；② 无回归：06 的模板 v2 灰度只有完成率对照，没有质量维度的对照；③ 无互评：三个翻译 Agent 输出风格漂移、两个分析节点结论矛盾，没人发现；④ 拓扑参数不可实验：改并发要改代码重编译 |

### 1.1 本节核对（四问）

一句话核对：四问"上一版痛点"四条分别由步骤 3（指标）/步骤 5（回归）/步骤 4（互评）/步骤 6-7（拓扑实验）解决，与 §8 验收对照逐行对应。

---

## 2. 目标与量化验收

| # | 目标 | 验收标准 |
|---|------|---------|
| 1 | 指标面 | 任务终态计数与 Token 计量全部进 Micrometer，`/actuator/metrics` 可查（步骤 3） |
| 2 | Token 效率 | 任务级 `tokens/task` 台账可查，TopN 高耗任务可定位到 taskId 与 Agent（步骤 3） |
| 3 | 群体反思 | 任务完成后自动反思，产出 `ReflectionReport`（RubricScore + 冲突标注）；冲突任务可按标签检索（步骤 4） |
| 4 | 路由准确率 | 金标考卷首次实测，五维评分 Top1 命中预期 Agent ≥ 90%（步骤 5） |
| 5 | 金标回归 | 注入坏考卷使路由准确率劣化超过阈值时 `blocked=true`（闸门语义可演练）（步骤 5） |
| 6 | 拓扑实验 | 并行度 4/8/16 三组对照跑通，拐点判定有据；角色增减实验借 06 灰度切流完成 A/B；实验结论落台账可检索（步骤 7） |

**本篇明确不做**：在线自动调参（权重自动学习——先有人工实验闭环）、影子流量全量复制（成本翻倍，借灰度切流替代）、模型微调评估（聚焦编排与 Prompt 层）。

### 2.1 本节核对（验收可测性）

| # | 核对项 | PASS 判据 |
|---|--------|----------|
| 1 | 六条验收 | 每条都有本篇步骤落点：#1/#2→步骤 3、#3→步骤 4、#4/#5→步骤 5、#6→步骤 7 |
| 2 | "明确不做"清单 | 本篇无自动调参/影子流量/微调评估实现，与清单一致 |
| 3 | API 实证口径 | 文首声明的 Evaluator/Usage 链均标注 javap 实证，正文无未实证 Spring AI API |

---

## 3. 本篇建成的结构总览

> **代码按步骤逐步出现，不要提前抄**（铁律五）。每个目录/文件的一句话用途（铁律九）：

```
demo.demo02
├── controller/
│   └── EvaluationController.java         # 步骤 1 建、步骤 3/4/5/7 增量：评估面统一 HTTP 出口（/demo02/evaluation/**）
├── service/
│   ├── evaluation/                        # 评估面子域（本篇新建）：与执行面靠事件旁路解耦，可整体下线
│   │   ├── GoldenTask.java                # 步骤 1：金标考卷 record（任务 + 预期 Agent + 参考答案）
│   │   ├── GoldenTaskStore.java           # 步骤 1：金标库（内存 append-only；生产态 PG，§10）
│   │   ├── TokenLedger.java               # 步骤 3：任务级 Token 台账（TopN 高耗定位）
│   │   ├── CollaborationMetricsCollector.java # 步骤 3：订阅事件总线 + Token 流 → Micrometer
│   │   ├── ReflectionReport.java          # 步骤 4：反思报告 + RubricScore 量表（entity 目标类型）
│   │   ├── GroupReflectionService.java    # 步骤 4：独立评审互评 + 跨节点冲突检测（LLM-as-Judge）
│   │   ├── ReflectionLedger.java          # 步骤 4：反思台账（冲突检索出口）
│   │   ├── GoldenRegressionRunner.java    # 步骤 5：金标回归闸门（路由准确率 + RelevancyEvaluator）
│   │   └── TopologyExperimentStore.java   # 步骤 7：拓扑实验台账（"为什么并发是 8"的检索出口）
│   ├── engine/                            # 编排引擎子域（03/04/06 篇已建）：本篇只做两处增量
│   │   ├── TaskStateStore.java            # 步骤 3 增量：EvalEvent 旁路总线 + allEvents()（前篇类，整方法替换）
│   │   └── DagEngine.java                 # 步骤 6 增量：MAX_CONCURRENCY 常量 → 配置字段（前篇类，整段替换）
│   └── agent/
│       └── AgentExecutor.java             # 步骤 2 整类替换：chatResponse() 双取 + Token 归因流（前篇类）
└── src/main/resources/
    └── application-demo02.yaml            # 步骤 3/5/6 增量：metrics 暴露 / 回归阈值 / 并行度
```

> 评估类全部落在 `service/evaluation/` 一个子域包里不是偶然：**评估面可整体下线**（ADR 002-19 的可回滚声明）——删掉这个包 + 两处旁路增量，执行面零感知。

---

## 4. 步骤流（抄一步、跑一步）

> 前置条件：01-07 篇的代码处于终态（`demo.demo02` 包根、端口 8081、profile `demo02`、三个 Agent 已注册、编排引擎可跑）。重启应用确认基线正常：

```bash
curl -s http://localhost:8081/actuator/health | grep -o UP
# 预期输出：UP
```

失败排查：不通 → 回 01 篇把基线跑通再进本篇。

---

### 步骤 1：金标任务集（评估的"考卷"）

**三问**：①干什么——`GoldenTask` 是一道考卷：一个真实任务 + 人工标注的预期（该路由给谁、该产出什么能力、参考答案长什么样）；`GoldenTaskStore` 是考卷库。②为什么此刻——步骤 5 的回归闸门要用它测路由准确率与产出相关性，考卷必须先于阅卷存在；且它企业自持（不是公开 benchmark）——只有自家任务分布上的考卷才能代表自家质量。③为什么这么写——(a) 考卷 record 不可变：人工标注是事实陈述，运行中不该被程序篡改；(b) `ConcurrentHashMap` + 同 taskId 覆盖 = 幂等注册（"改期望值"等于重新出卷），学习态零持久化依赖（生产态 PG 见 §10）；(c) `source` 字段记录考卷来源（真实流量/冲突裁决/人工编写）——步骤 4 的人工冲突裁决**必须回流成考卷**（同一坑不允许人工裁决第二次），这个字段就是回流通道的登记处。

`demo/demo02/service/evaluation/GoldenTask.java`（新建）：

```java
package demo.demo02.service.evaluation;

/** 金标考卷：从真实流量挑出的代表性任务 + 人工标注的预期行为（评估的"标准答案"）。 */
public record GoldenTask(
        String taskId,              // 考卷编号（幂等注册键）
        String task,                // 任务描述（真实流量改写脱敏）
        String expectedAgentId,     // 首节点应路由到的 Agent
        String expectedCapability,  // 拆解/路由应命中的能力标签
        String referenceAnswer,     // 参考答案（RelevancyEvaluator 的相关性判据）
        String source) {            // 来源：真实流量 / 冲突裁决 / 人工编写
}
```

`demo/demo02/service/evaluation/GoldenTaskStore.java`（新建）：

```java
package demo.demo02.service.evaluation;

import org.springframework.stereotype.Service;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** 金标库（学习态内存版）：企业自持资产，只增不删；生产态 PostgreSQL（§10），签名不变。 */
@Service
public class GoldenTaskStore {

    private final Map<String, GoldenTask> tasks = new ConcurrentHashMap<>();

    /** 幂等注册：同 taskId 覆盖（改期望值 = 重新出卷）。 */
    public GoldenTask register(GoldenTask task) {
        tasks.put(task.taskId(), task);
        return task;
    }

    public List<GoldenTask> findAll() {
        return tasks.values().stream()
                .sorted(Comparator.comparing(GoldenTask::taskId))
                .toList();
    }

    public int count() {
        return tasks.size();
    }
}
```

`demo/demo02/controller/EvaluationController.java`（新建；评估面的统一出口，后续步骤增量生长）：

```java
package demo.demo02.controller;

import demo.demo02.service.evaluation.GoldenTask;
import demo.demo02.service.evaluation.GoldenTaskStore;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** 评估面统一 HTTP 出口：金标 / Token 台账 / 反思 / 回归 / 实验（随步骤增量生长）。 */
@RestController
@RequestMapping("/demo02/evaluation")
public class EvaluationController {

    private final GoldenTaskStore goldenTasks;

    public EvaluationController(GoldenTaskStore goldenTasks) {
        this.goldenTasks = goldenTasks;
    }

    /** 注册响应：带回当前考卷总数。 */
    public record RegisterResult(String status, int goldenCount) {}

    @PostMapping("/golden")
    public RegisterResult registerGolden(@RequestBody GoldenTask task) {
        goldenTasks.register(task);
        return new RegisterResult("registered", goldenTasks.count());
    }

    @GetMapping("/golden")
    public List<GoldenTask> golden() {
        return goldenTasks.findAll();
    }
}
```

**✅ 立即验证**（重启应用后，注册 3 道考卷——能力标签与 03 篇 yaml 的三个 Agent 对齐）：

```bash
curl -s -X POST http://localhost:8081/demo02/evaluation/golden \
  -H "Content-Type: application/json" \
  -d '{"taskId":"g-001","task":"调研 AI Agent 框架的发展趋势并输出要点","expectedAgentId":"research-agent","expectedCapability":"research","referenceAnswer":"要点应覆盖框架生态、模型接入与工具集成三方面","source":"人工编写"}'
# 预期输出：{"status":"registered","goldenCount":1}

curl -s -X POST http://localhost:8081/demo02/evaluation/golden \
  -H "Content-Type: application/json" \
  -d '{"taskId":"g-002","task":"把这份产品说明翻译成英文","expectedAgentId":"translator-agent","expectedCapability":"translation","referenceAnswer":"忠实原文的流畅专业译文","source":"真实流量"}'

curl -s -X POST http://localhost:8081/demo02/evaluation/golden \
  -H "Content-Type: application/json" \
  -d '{"taskId":"g-003","task":"帮我写一段简洁的产品公告","expectedAgentId":"general-assistant","expectedCapability":"writing","referenceAnswer":"语气正式、篇幅短、含核心信息","source":"人工编写"}'
# 预期输出：{"status":"registered","goldenCount":3}

curl -s http://localhost:8081/demo02/evaluation/golden | grep -o '"taskId":"[^"]*"'
# 预期输出：
# ["taskId":"g-001" … ]  →  "taskId":"g-001" / "taskId":"g-002" / "taskId":"g-003"（三行）
```

失败排查：404 → `EvaluationController` 没被扫到（启动类是否在 `demo.demo02` 包根）；注册 200 但清单空 → POST body 字段名与 record 组件名不一致（kebab-case 不会自动转，JSON 键用驼峰 `expectedAgentId`）。

---

### 步骤 2：Token 感知执行器（评估面的数据源头）

**三问**：①干什么——给 `AgentExecutor` 装"用量仪表"：流式调用的每个 chunk 里藏着 Token 元数据（`ChatResponse.getMetadata().getUsage()`），本步把它双取出来，连同"谁在为哪个任务的哪个节点干活"一起发进归因流。②为什么此刻——指标面（步骤 3）的 Token 维度只有这里产得出数据：`Usage` 元数据只在拿到 `ChatResponse` 的那一层可见，`stream().content()` 只剩纯文本。③为什么这么写——三个关键决策：(a) **双取不双跑**——`chatResponse()` 与 `content()` 是同一底层流的两种消费视图，换用前者不增加任何额外 LLM 调用；(b) **归因标签由编排链路传入**（`Attribution(taskId, nodeId)` 重载）而非在执行器里猜——执行器不该知道编排上下文，旧三参 `execute` 委托新重载传 null，对话/委派调用零改动；(c) **必须开 `streamOptions.includeUsage(true)`**——OpenAI 协议流式响应默认不带 usage（javap 实证该开关真实存在），不开则仪表永远读零，这是本步最大的坑。

`demo/demo02/service/agent/AgentExecutor.java` **整类替换为**（02 篇步骤 4 终态 + Token 感知；一个类分三段连续展示，先抄第一段——字段、归因模型与构造器）：

```java
package demo.demo02.service.agent;

import demo.demo02.model.AgentDefinition;
import demo.demo02.model.SessionMessage;
import demo.demo02.service.agent.tool.ToolRegistry;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.stereotype.Service;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

import java.util.List;

/** Agent 执行器：构建 ChatClient + 流式调用。08 篇升级：chatResponse() 双取文本与 Token 元数据。 */
@Service
public class AgentExecutor {

    /** 滑动窗口：Prompt 只带最近 N 条历史（02 篇既有）。 */
    private static final int MAX_HISTORY_MESSAGES = 6;

    private final ChatClient.Builder chatClientBuilder;
    private final ToolRegistry toolRegistry;

    /** 08 篇新增：Token 归因流（CollaborationMetricsCollector 订阅，步骤 3）。 */
    private final Sinks.Many<TokenUsage> usageSink =
            Sinks.many().multicast().onBackpressureBuffer();

    /**
     * 08 篇新增：归因标签——哪个任务的哪个节点在执行。
     * 编排链路传真实值；对话 / 委派等非编排调用走旧三参重载（归因 null，usage 仍计量、不进任务台账）。
     */
    public record Attribution(String taskId, String nodeId) {}

    /** 08 篇新增：Token 用量事件（taskId/nodeId 为 null = 非编排调用）。 */
    public record TokenUsage(String taskId, String nodeId, String agentId,
                             Integer promptTokens, Integer completionTokens) {}

    public AgentExecutor(ChatClient.Builder chatClientBuilder, ToolRegistry toolRegistry) {
        this.chatClientBuilder = chatClientBuilder;
        this.toolRegistry = toolRegistry;
    }
```

第二段（同一个类，紧接上文继续抄）：执行方法与归因流出口。

```java
    /** 02 篇三参形态保留：对话 / 委派调用零改动（委托四参，归因 null）。 */
    public Flux<String> execute(AgentDefinition agent, String userMessage,
                                List<SessionMessage> history) {
        return execute(agent, userMessage, history, null);
    }

    /** 08 篇新增：带归因的执行（编排引擎在步骤 2 改调本重载）。 */
    public Flux<String> execute(AgentDefinition agent, String userMessage,
                                List<SessionMessage> history, Attribution attribution) {
        var spec = buildClient(agent).prompt()
                .system(agent.systemPrompt())
                .messages(toSpringMessages(trim(history)))   // 历史注入（02 篇既有）
                .user(userMessage);
        List<Object> tools = toolRegistry.resolveTools(agent.toolBeanNames());
        if (!tools.isEmpty()) {
            spec = spec.tools(tools.toArray());
        }
        return spec.stream()
                .chatResponse()                    // Flux<ChatResponse>：文本 + 元数据双取（真实方法）
                .doOnNext(resp -> recordUsage(resp, agent, attribution))
                .map(resp -> resp.getResult().getOutput().getText());
    }

    /** 08 篇新增：Token 归因流出口（步骤 3 的采集器订阅）。 */
    public Flux<TokenUsage> usageEvents() {
        return usageSink.asFlux();
    }

    /**
     * 08 篇新增：Usage 探针（javap 实证）——getMetadata().getUsage() 的
     * getPromptTokens()/getCompletionTokens() 返回 Integer（可能 null，逐项判空）。
     */
    private void recordUsage(ChatResponse resp, AgentDefinition agent, Attribution at) {
        var usage = resp.getMetadata() == null ? null : resp.getMetadata().getUsage();
        if (usage == null || usage.getTotalTokens() == null || usage.getTotalTokens() == 0) {
            return;    // 流式未开 includeUsage 或本 chunk 未携带：静默跳过
        }
        usageSink.tryEmitNext(new TokenUsage(
                at == null ? null : at.taskId(),
                at == null ? null : at.nodeId(),
                agent.agentId(),
                usage.getPromptTokens(), usage.getCompletionTokens()));
    }
```

第三段（同一个类，紧接上文继续抄）：窗口裁剪、消息映射与客户端构建（前两样与 02 篇一致；`buildClient` 末尾新增 `streamOptions`）。

```java
    /** 滑动窗口：只保留最近 N 条（存储侧保留全量，02 篇既有）。 */
    private List<SessionMessage> trim(List<SessionMessage> history) {
        if (history == null || history.size() <= MAX_HISTORY_MESSAGES) {
            return history;
        }
        return history.subList(history.size() - MAX_HISTORY_MESSAGES, history.size());
    }

    /** 自定义消息 → Spring AI 消息（按角色映射，02 篇既有）。 */
    private List<Message> toSpringMessages(List<SessionMessage> history) {
        return history.stream().<Message>map(msg -> switch (msg.role()) {
            case "assistant" -> new AssistantMessage(msg.content());
            default -> new UserMessage(msg.content());
        }).toList();
    }

    private ChatClient buildClient(AgentDefinition agent) {
        var builder = chatClientBuilder.defaultSystem(agent.systemPrompt());
        if (agent.modelConfig() != null) {
            var config = agent.modelConfig();
            builder = builder.defaultOptions(OpenAiChatOptions.builder()
                    .model(config.model())
                    .temperature(config.temperature())
                    .maxTokens(config.maxTokens())
                    // 08 篇新增：流式返回 usage——OpenAI 协议流式默认不带（javap 实证该开关），
                    // 不开它 chatResponse() 双取到的 Usage 恒为 null，Token 指标永远读零
                    .streamOptions(OpenAiChatOptions.StreamOptions.builder()
                            .includeUsage(true).build()));
        }
        return builder.build();
    }
}
```

在 `demo/demo02/service/engine/DagEngine.java` 的 `executeWith` 方法**整方法替换为**（04 篇 v2 打点版终态 + 归因实参；唯一改动 = `executor.execute(...)` 多传 `Attribution`——若 06 篇已演化本方法，在 06 篇终态上做同一处替换即可）：

```java
    /** v2：选中 Agent 后的执行窗口——打点包住 RUNNING 落账、分派消息与 LLM 全程（08 篇加归因实参）。 */
    private Flux<DagEvent> executeWith(DagDefinition dag, DagNode node, AgentDefinition agent) {
        long start = System.currentTimeMillis();
        loadMonitor.taskStarted(agent.agentId());
        return store.updateNodeStatus(dag.taskId(), node.nodeId(),
                        NodeStatus.RUNNING, agent.agentId())
                .flatMapMany(updated -> bus.send(assign(dag, node, agent))
                        .then(executor.execute(agent, prompt(dag, node), List.of(),
                                new AgentExecutor.Attribution(dag.taskId(), node.nodeId())))
                        .collectList()
                        .flatMapMany(tokens -> succeed(dag, node, agent,
                                String.join("", tokens), start))
                        .onErrorResume(ex -> fail(dag, node, ex, agent, start)));
    }
```

**✅ 立即验证**（重启应用——本步验证"执行链路零回归"：Token 数据的 HTTP 出口在步骤 3 建，这里先确认仪表装上没把车开坏）：

```bash
curl -s -N -X POST "http://localhost:8081/demo02/agents/general-assistant/chat/stream" \
  -H "Content-Type: application/json" \
  -d '{"sessionId":"s-eval2","message":"用一句话介绍你自己"}' | head -3
# 预期输出：SSE 流照常出 token 事件（AgentExecutor 换双取后对话无感知）

curl -s -X POST http://localhost:8081/demo02/orchestrate \
  -H "Content-Type: application/json" \
  -d '{"task":"帮我调研 AI Agent 框架的发展趋势，写一份中文报告","params":{}}'
# 预期输出：{"taskId":"…","dagId":"…","nodeCount":…,"edgeCount":…,"status":"ACCEPTED"}
```

失败排查：编译错 → `StreamOptions` 的 import 漏了（`org.springframework.ai.openai.OpenAiChatOptions` 的嵌套类，无需单独 import，用 `OpenAiChatOptions.StreamOptions` 引用）；对话 500 → 整类替换时漏抄了 `trim`/`toSpringMessages`/`buildClient` 三段之一。

---

### 步骤 3：全局事件总线与协作指标

**三问**：①干什么——两件事：`TaskStateStore` 每次发事件时多推一份**带 taskId 的旁路副本**进全局总线；`CollaborationMetricsCollector` 订阅这条总线与 Token 归因流，把事件翻译成 Micrometer 指标、把 usage 聚合成任务台账。②为什么此刻——前两步数据源头就位（终态事件、usage 事件），但都是"各任务的私有流"（SSE 订阅要知道 taskId）；评估面要的是**全局视野**，且绝不能侵入执行链路（ADR 002-19）。③为什么这么写——(a) 旁路载荷用 `EvalEvent(taskId, event)` 包装而不是给 `DagEvent` 加字段：`DagEvent` 是执行面的公共语言，为评估面加字段就是侵入；而 `emit` 方法签名里 taskId 现成；(b) `@PostConstruct` 订阅早于一切请求，multicast 总线不会丢事件；(c) 指标命名 `evaluation.*` 前缀 + 低基数 tag（outcome/agent/kind）——**taskId 绝不做 Micrometer tag**（每个任务一个新 tag 会撑爆指标注册表），任务明细进 `TokenLedger` 台账，指标看趋势、台账查明细，各司其职；(d) 节点耗时不另建 Timer——`DagNode` 的 `startedAt/completedAt` 已随任务快照可查（`GET /demo02/tasks/{id}`），再建一套就是重复台账。

`demo/demo02/service/store/TaskStateStore.java` 的**三处增量**（前篇类；04/06 篇可能给字段区加过东西，三处锚点——`eventSinks` 字段、`emit` 方法、类末尾——始终存在）：

第一处：`eventSinks` 字段之后**新增两个字段与一个嵌套 record**：

```java
    /** 08 篇新增：旁路载荷——taskId + 原始事件（DagEvent 本体没有 taskId，评估面归因需要它）。 */
    public record EvalEvent(String taskId, DagEvent event) {}

    /** 08 篇新增：全局事件总线——全部任务的旁路事件副本（评估面订阅，可整体下线）。 */
    private final Sinks.Many<EvalEvent> globalEvents =
            Sinks.many().multicast().onBackpressureBuffer();
```

第二处：`emit` 方法**整方法替换为**（原方法体 + 最后一行双发）：

```java
    private void emit(String taskId, DagEvent event) {
        Sinks.Many<DagEvent> sink = eventSinks.get(taskId);
        if (sink != null) {
            sink.tryEmitNext(event);
        }
        globalEvents.tryEmitNext(new EvalEvent(taskId, event));   // 08 篇新增：旁路评估面
    }
```

第三处：类末尾**新增方法**（作为类的完整新成员整段照抄）：

```java
    /** 08 篇新增：评估面订阅入口——进程内全部任务的旁路事件（带 taskId 归因）。 */
    public Flux<EvalEvent> allEvents() {
        return globalEvents.asFlux();
    }
```

`demo/demo02/service/evaluation/TokenLedger.java`（新建）：

```java
package demo.demo02.service.evaluation;

import demo.demo02.service.agent.AgentExecutor;

import org.springframework.stereotype.Service;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Token 任务台账（内存 append-only）：usage 事件按任务聚合，TopN 高耗定位（生产态明细表，§10）。 */
@Service
public class TokenLedger {

    /** 任务级聚合：一个任务所有节点的 Token 总账。 */
    public record TaskTokenStats(String taskId, long promptTokens,
                                 long completionTokens, int usageCount) {}

    /** taskId → [prompt 总数, completion 总数, 事件数]（数组省一个聚合 record）。 */
    private final Map<String, long[]> byTask = new ConcurrentHashMap<>();

    /** 追加一条 usage（taskId 为 null = 非编排调用，不进台账）。 */
    public void record(AgentExecutor.TokenUsage usage) {
        if (usage.taskId() == null) {
            return;
        }
        byTask.compute(usage.taskId(), (k, agg) -> {
            long[] cur = agg != null ? agg : new long[3];
            cur[0] += usage.promptTokens() == null ? 0 : usage.promptTokens();
            cur[1] += usage.completionTokens() == null ? 0 : usage.completionTokens();
            cur[2]++;
            return cur;
        });
    }

    /** TopN 高耗任务（prompt+completion 总量降序）。 */
    public List<TaskTokenStats> topTasks(int limit) {
        return byTask.entrySet().stream()
                .map(e -> new TaskTokenStats(e.getKey(), e.getValue()[0],
                        e.getValue()[1], (int) e.getValue()[2]))
                .sorted(Comparator.comparingLong((TaskTokenStats s) ->
                        s.promptTokens() + s.completionTokens()).reversed())
                .limit(limit)
                .toList();
    }
}
```

`demo/demo02/service/evaluation/CollaborationMetricsCollector.java`（新建；一个类分两段连续展示，先抄第一段）：

```java
package demo.demo02.service.evaluation;

import demo.demo02.model.DagEvent;
import demo.demo02.service.agent.AgentExecutor;
import demo.demo02.service.store.TaskStateStore;

import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;

import org.springframework.stereotype.Component;

/**
 * 协作质量指标采集器：订阅全局事件总线 + Token 归因流 → Micrometer 与台账。
 * 指标：evaluation.task.outcome{outcome=completed|failed} Counter；
 *       evaluation.tokens{agent=…, kind=prompt|completion} Counter（值 = Token 数）。
 * 旁路纪律：只订阅、不回写——评估面下线（删本类）执行面零感知（ADR 002-19）。
 */
@Slf4j
@Component
public class CollaborationMetricsCollector {

    private final TaskStateStore stateStore;
    private final AgentExecutor executor;
    private final TokenLedger tokenLedger;
    private final MeterRegistry registry;

    public CollaborationMetricsCollector(TaskStateStore stateStore, AgentExecutor executor,
                                         TokenLedger tokenLedger, MeterRegistry registry) {
        this.stateStore = stateStore;
        this.executor = executor;
        this.tokenLedger = tokenLedger;
        this.registry = registry;
    }

    /** 双流旁路订阅：@PostConstruct 早于一切请求，multicast 总线不会丢事件。 */
    @PostConstruct
    public void subscribe() {
        stateStore.allEvents().subscribe(this::onEvent);
        executor.usageEvents().subscribe(this::onUsage);
    }
```

第二段（同一个类，紧接上文继续抄）：事件翻译与 Token 计量。

```java
    private void onEvent(TaskStateStore.EvalEvent eval) {
        switch (eval.event().type()) {
            case TASK_COMPLETED -> outcome("completed");
            case TASK_FAILED -> outcome("failed");
            default -> { /* DAG_CREATED / NODE_* 暂不计量；06 篇补偿类事件也落 default */ }
        }
    }

    private void outcome(String outcome) {
        registry.counter("evaluation.task.outcome", "outcome", outcome).increment();
    }

    private void onUsage(AgentExecutor.TokenUsage usage) {
        // Micrometer 只留低基数维度；任务明细进台账（taskId 高基数，绝不做指标 tag）
        if (usage.promptTokens() != null && usage.promptTokens() > 0) {
            registry.counter("evaluation.tokens", "agent", usage.agentId(), "kind", "prompt")
                    .increment(usage.promptTokens());
        }
        if (usage.completionTokens() != null && usage.completionTokens() > 0) {
            registry.counter("evaluation.tokens", "agent", usage.agentId(), "kind", "completion")
                    .increment(usage.completionTokens());
        }
        tokenLedger.record(usage);
    }
}
```

在 `demo/demo02/controller/EvaluationController.java` 做两处增量：字段区与构造器**整段替换为**（新增 `TokenLedger` 注入）：

```java
    private final GoldenTaskStore goldenTasks;
    private final TokenLedger tokenLedger;                       // 本步新增

    public EvaluationController(GoldenTaskStore goldenTasks, TokenLedger tokenLedger) {
        this.goldenTasks = goldenTasks;
        this.tokenLedger = tokenLedger;
    }
```

类末尾**新增方法**（作为类的完整新成员整段照抄；import 区补 `demo.demo02.service.evaluation.TokenLedger`、`org.springframework.web.bind.annotation.RequestParam`）：

```java
    /** TopN 高耗任务台账（?limit=N，默认 5）。 */
    @GetMapping("/tokens")
    public List<TokenLedger.TaskTokenStats> tokens(
            @RequestParam(defaultValue = "5") int limit) {
        return tokenLedger.topTasks(limit);
    }
```

在 `src/main/resources/application-demo02.yaml` 的 `management` 段**整段替换为**（把 `metrics` 加进暴露列表——01 篇建的两出口扩为三出口）：

```yaml
management:
  endpoints:
    web:
      exposure:
        include: health,env,metrics   # 08 篇新增 metrics：指标面验证出口
```

**✅ 立即验证**（重启应用，提交一个链式任务并等它跑完）：

```bash
curl -s -X POST http://localhost:8081/demo02/orchestrate \
  -H "Content-Type: application/json" \
  -d '{"task":"调研 AI Agent 框架的发展趋势，写一份中文报告，然后把报告翻译成英文","params":{}}'
# 预期输出：{"taskId":"5c7e…","dagId":"dag-…","nodeCount":3,"edgeCount":2,"status":"ACCEPTED"}
# 等约 30-60 秒（3 节点执行完，可用 SSE 流观察 task_completed），然后：
curl -s http://localhost:8081/actuator/metrics/evaluation.task.outcome
# 预期输出：
# {"name":"evaluation.task.outcome","description":null,"baseUnit":null,"measurements":[{"statistic":"COUNT","value":1.0}],"availableTags":[{"tag":"outcome","values":["completed"]}]}

curl -s "http://localhost:8081/actuator/metrics/evaluation.tokens?tag=kind:prompt"
# 预期输出：COUNT 值 > 0（具体数随模型回复长度浮动，如 1358.0），availableTags 含 agent 维度

curl -s "http://localhost:8081/demo02/evaluation/tokens?limit=3"
# 预期输出（taskId 为真实 UUID；token 数随回复浮动；usageCount = 节点数 3）：
# [{"taskId":"5c7e…","promptTokens":1306,"completionTokens":1187,"usageCount":3}]
```

失败排查：`evaluation.task.outcome` 404 → yaml 的 `metrics` 没加进 exposure；指标 404 但 health 正常 → collector 没被扫到或 `allEvents()` 没接（回查三处增量）；Token 恒 0 → 步骤 2 的 `includeUsage(true)` 没加（流式默认无 usage）；台账空但指标有值 → usage 事件里 taskId 为 null（编排引擎还在调旧三参 `execute`，回查步骤 2 的 `executeWith` 替换）。
