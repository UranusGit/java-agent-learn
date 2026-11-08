# 08-多 Agent 评估与调优

> **定位**：给平台装上**评估面**。前七篇把编排引擎做到了"可运营"（版本化、可补偿、可续跑、可跨组织），但有一个问题始终没回答：**协作质量好不好？** 路由准确率在 [00-需求分析与架构设计 §1.2] 定了 ≥90% 的目标却从未实测；并行度是拍脑袋定的；模板/Prompt 改一版，靠肉眼抽查判断有没有变差。本篇补齐四个能力——**协作质量度量**（完成率 / Token 效率，经事件总线旁路采集）、**群体反思**（独立评审互评 + 交叉冲突检测）、**金标任务集回归**（官方 Evaluator + 路由准确率闸门）、**编排拓扑实验**（并行度三组对照 / 角色增减借 06 篇灰度做 A/B）。**本篇组织 = 步骤流**：7 个步骤，每步一小段代码（每块 ≤50 行）+ `✅ 立即验证`（完整 curl + 预期输出原文 + 一行失败排查，内联本步）。**抄完一步、跑一步、看到效果，再进下一步**。所有类只在被使用的步骤出现（铁律五零提前）。

> **学习态口径**：金标库 / Token 台账 / 反思台账 / 实验记录**全部内存实现**（`ConcurrentHashMap` append-only），与 00 篇 §3.2 的学习态总口径一致；PostgreSQL 持久化、Prometheus 端点、CI 集成放 §10 生产态蓝图。回归闸门学习态经**管理端点**手动触发（`blocked` 字段即闸门判定），生产态由 CI 调同一端点阻断合入——闸门语义不变，触发方式升级。

> **读者画像**：已完成迭代一~三与 05-07，平台功能闭环，现在要回答"这套多 Agent 协作到底好不好、改动有没有劣化"的开发者与团队负责人。

> **前置阅读**：[05-核心代码讲解](05-核心代码讲解.md)（AgentExecutor 执行全貌）、[06-DAG工作流编排深化](06-DAG工作流编排深化.md)（步骤 2 的模板灰度切流——本篇步骤 7 的 A/B 实验设施）。

> **关联锚点**：「遇到阻塞？→ [教程 15-架构师进阶/10-自我反思与Agent评估]、[教程 15-架构师进阶/15-数据飞轮与持续改进]、[教程 11-企业级架构主干/03-全链路可观测性]；想深入？→ [教程 23-SpringAI2-API基准]」

> **API 真实性**：本篇全部 Spring AI 元素已对本地 2.0.0 jar 逐一 javap 实证（基线 [教程 23-SpringAI2-API基准]）：
> - **Evaluator 体系两层包名**：接口层 `org.springframework.ai.evaluation.Evaluator` / `EvaluationRequest` / `EvaluationResponse` 在 **spring-ai-commons** jar；实现层 `org.springframework.ai.chat.evaluation.RelevancyEvaluator` / `FactCheckingEvaluator` 在 **spring-ai-client-chat** jar。`EvaluationRequest(String userText, String responseContent)` 构造真实；`EvaluationResponse.isPass()` / `getScore()`（float）/ `getFeedback()` 真实。
> - **RelevancyEvaluator**：构造器 `RelevancyEvaluator(ChatClient.Builder)` 与静态 `builder()`（Builder 的 `chatClientBuilder(ChatClient.Builder)` → `build()`）双形态均真实；`FactCheckingEvaluator.forBespokeMinicheck(ChatClient.Builder)` 真实。构造基于 **`ChatClient.Builder`**，不是 `ChatModel`。
> - **Token 采集链**：`ChatClient.StreamResponseSpec.chatResponse()` → `Flux<ChatResponse>` 真实；`ChatResponse.getMetadata().getUsage()` → `Usage` 真实；`Usage.getPromptTokens()/getCompletionTokens()` 返回 **`Integer`（包装类型，可能为 null）**、`getTotalTokens()` 为 default 方法返回 `Integer`；`Generation.getOutput()` → `AssistantMessage`、`getText()` 真实。
> - **流式 usage 开关**：`OpenAiChatOptions.StreamOptions`（record：`includeObfuscation/includeUsage/additionalProperties`）与 `OpenAiChatOptions.Builder.streamOptions(...)` 真实存在。**默认值口径（OpenAiChatModel 源码 L820-842 实证）**：2.0.0 适配层对流式请求**默认已注入 `includeUsage(true)`**；只有显式传了 `streamOptions` 才按你的值走——显式建 `StreamOptions` 却不给 `includeUsage(true)` 反而会把默认开启关掉（`getUsage()` 恒 null，步骤 2 处理）。
> - Micrometer `Counter.increment(double)` / `MeterRegistry.counter(...)` 为真实 API。


## 1. 四问

| 问 | 答 |
|----|----|
| **新增了什么需求** | ① 协作质量不可度量——完成率是唯一被看过的数，Token/耗时没有任何计量；② 路由准确率目标 ≥90%（[00 §1.2]）从未实测，五维评分的权重从未校准；③ 模板/Prompt/模型改动上线凭肉眼抽查，无回归手段；④ 并行度、是否保留 MERGE 节点、要不要加前置 reviewer——拓扑决策全靠感觉 |
| **影响了哪些模块** | 新增 `service/evaluation/` 子域包：`GoldenTask`/`GoldenTaskStore`（金标考卷）、`CollaborationMetricsCollector`（事件总线 + Token 流 → Micrometer）、`TokenLedger`（任务级 Token 台账）、`GroupReflectionService` + `ReflectionReport`/`ReflectionLedger`（群体反思）、`GoldenRegressionRunner`（回归闸门）、`TopologyExperimentStore`（实验记录）；新增 `controller/EvaluationController`（评估面统一出口）；`TaskStateStore` 增量 `EvalEvent` 旁路总线；`AgentExecutor` 升级 Token 感知（`chatResponse()` 双取）；`DagEngine` 并行度参数化；`application-demo02.yaml` 增量 |
| **架构如何演进** | 执行面（编排引擎）之上增加**评估面**：事件旁路采集（不改执行链路）→ 指标 → 群体反思 → 金标回归 → 拓扑实验 → 结论回写执行面配置。评估面与执行面分离，是 [教程 11-企业级架构主干/00-管控分离架构] 思想在质量维度的再次应用 |
| **上一版痛点是什么** | ① 指标缺失：出事故只能翻日志，无法回答"这个月协作质量趋势"；② 无回归：06 的模板 v2 灰度只有完成率对照，没有质量维度的对照；③ 无互评：三个翻译 Agent 输出风格漂移、两个分析节点结论矛盾，没人发现；④ 拓扑参数不可实验：改并发要改代码重编译 |

### 1.1 本节核对（四问）

一句话核对：四问"上一版痛点"四条分别由步骤 3（指标）/步骤 5（回归）/步骤 4（互评）/步骤 6-7（拓扑实验）解决，与 §8 验收对照逐行对应。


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


## 4. 步骤流（抄一步、跑一步）

> 前置条件：01-07 篇的代码处于终态（`demo.demo02` 包根、端口 8081、profile `demo02`、三个 Agent 已注册、编排引擎可跑）。重启应用确认基线正常：

```bash
curl -s http://localhost:8081/actuator/health | grep -o UP
# 预期输出：UP
```

失败排查：不通 → 回 01 篇把基线跑通再进本篇。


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


### 步骤 2：Token 感知执行器（评估面的数据源头）

**三问**：①干什么——给 `AgentExecutor` 装"用量仪表"：流式调用的每个 chunk 里藏着 Token 元数据（`ChatResponse.getMetadata().getUsage()`），本步把它双取出来，连同"谁在为哪个任务的哪个节点干活"一起发进归因流。②为什么此刻——指标面（步骤 3）的 Token 维度只有这里产得出数据：`Usage` 元数据只在拿到 `ChatResponse` 的那一层可见，`stream().content()` 只剩纯文本。③为什么这么写——三个关键决策：(a) **双取不双跑**——`chatResponse()` 与 `content()` 是同一底层流的两种消费视图，换用前者不增加任何额外 LLM 调用；(b) **归因标签由编排链路传入**（`Attribution(taskId, nodeId)` 重载）而非在执行器里猜——执行器不该知道编排上下文，旧三参 `execute` 委托新重载传 null，对话/委派调用零改动；(c) **`streamOptions.includeUsage(true)` 显式锁死**——2.0.0 适配层对流式请求默认已注入 `includeUsage(true)`（OpenAiChatModel 源码 L840-841），但一旦显式传 `streamOptions` 就按你的值走：不带 `includeUsage(true)` 反而会把默认开启关掉，仪表读零——本步显式写出来既是教学点也是防御。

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
                    // 08 篇新增：显式声明 streamOptions——注意 2.0.0 适配层对流式请求默认已注入
                    // includeUsage(true)（源码 L840-841）；显式传了 streamOptions 就按你的值走，
                    // 此处必须带上 includeUsage(true)，否则反而把默认开启关掉、Usage 恒 null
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

失败排查：`evaluation.task.outcome` 404 → yaml 的 `metrics` 没加进 exposure；指标 404 但 health 正常 → collector 没被扫到或 `allEvents()` 没接（回查三处增量）；Token 恒 0 → 供应商/网关没回 usage 尾帧（usage 只随最后一个 chunk 到达），先 curl 直连供应商核对，再查是否显式传了不含 `includeUsage(true)` 的 `streamOptions`——2.0.0 流式默认已开 usage，只有显式 `streamOptions` 能关掉它；台账空但指标有值 → usage 事件里 taskId 为 null（编排引擎还在调旧三参 `execute`，回查步骤 2 的 `executeWith` 替换）。


### 步骤 4：群体反思（独立评审互评 + 冲突检索）

**三问**：①干什么——任务完成后自动请一位**独立评审**（LLM-as-Judge，与执行 Agent 无隶属关系，避免自评偏置）：逐节点按量表打分 + 跨节点比对找冲突，产出结构化的 `ReflectionReport` 落台账；冲突任务可按标签检索。②为什么此刻——步骤 3 的指标只数得出"完成了没有"，回答不了"完成得好不好、两个分析节点是不是在互相打架"；反思的两个输入恰好都在步骤 3 就位：旁路总线给触发时机（TASK_COMPLETED），`findDag` 给评审材料（各节点产出）。③为什么这么写——(a) **一个评审员看全部节点**而不是每节点一个评审员：冲突是"跨节点"现象，单节点评审永远看不见；(b) 产出结构用 `entity(ReflectionReport.class)` 约束（javap 实证 `CallResponseSpec.entity(Class<T>)` 真实重载，[教程 23-SpringAI2-API基准]，03 篇 `DagPlan` 同款机制）——schema 由 record 定义、格式指令由转换器自动注入，代码里不写格式示例更不写 JSON 字面量；(c) **模型输出不当真值**：taskId 以快照回填、null 清单归零——LLM 漏一个字段不该变成 NPE；(d) 评审失败只记日志不外抛：反思挂了不能拖死旁路事件总线（旁路纪律，ADR 002-19）。

`demo/demo02/service/evaluation/ReflectionReport.java`（新建）：

```java
package demo.demo02.service.evaluation;

import java.util.List;

/**
 * 反思报告：独立评审的结构化产出（entity 目标类型——schema 由本 record 定义）。
 * taskId 由服务端按快照回填，不信任模型输出。
 */
public record ReflectionReport(
        String taskId,
        List<RubricScore> scores,       // 逐节点量表打分（节点数 × 维度数）
        List<Conflict> conflicts,       // 跨节点冲突（可为空清单）
        String summary) {               // 整体评语

    /** 量表项：一个节点在一个维度上的得分与一句理由。 */
    public record RubricScore(String nodeId, String dimension, int score, String reason) {}

    /** 冲突标注：tag 取固定词表（事实冲突/口径冲突/结论相反/风格漂移），台账按 tag 检索。 */
    public record Conflict(String nodeA, String nodeB, String tag, String issue) {}
}
```

`demo/demo02/service/evaluation/GroupReflectionService.java`（新建；一个类分三段连续展示，先抄第一段——评审指令与依赖）：

```java
package demo.demo02.service.evaluation;

import demo.demo02.model.DagDefinition;
import demo.demo02.model.DagNode;
import demo.demo02.model.EventType;
import demo.demo02.model.NodeStatus;
import demo.demo02.service.store.TaskStateStore;

import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Service;

import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.List;
import java.util.stream.Collectors;

/**
 * 群体反思服务：订阅 TASK_COMPLETED → 独立评审（量表打分 + 跨节点冲突检测）→ 反思台账。
 * 旁路纪律：只订阅、不回写——本类删除后执行面零感知（ADR 002-19）。
 */
@Slf4j
@Service
public class GroupReflectionService {

    /** 评审指令：量表维度与冲突标签词表固定；产出结构由 entity(ReflectionReport.class) 约束。 */
    private static final String JUDGE_PROMPT = """
            你是多 Agent 协作平台的独立评审员，与执行任务的 Agent 无隶属关系（避免自评偏置）。
            下面是同一次编排任务里各节点的产出（行首为节点号、执行 Agent 与子任务描述）。请完成三件事：
            一、逐节点按准确性/完整性/一致性三个维度打 1-5 分，每个打分附一句理由；
            二、跨节点找冲突——两个节点结论互相矛盾、口径不一致或风格明显漂移的，各标注一个冲突标签
            （标签只能取：事实冲突、口径冲突、结论相反、风格漂移）并说明冲突内容；没有冲突就给空清单；
            三、给一段不超过三句话的整体评语。
            各节点产出：
            %s
            """;

    private final TaskStateStore stateStore;
    private final ReflectionLedger ledger;
    private final ChatClient judgeClient;

    public GroupReflectionService(TaskStateStore stateStore, ReflectionLedger ledger,
                                  ChatClient.Builder chatClientBuilder) {
        this.stateStore = stateStore;
        this.ledger = ledger;
        this.judgeClient = chatClientBuilder.build();
    }
```

第二段（同一个类，紧接上文继续抄）：订阅与反思入口。

```java
    /** 订阅任务终态：TASK_COMPLETED 触发反思；concatMap 串行消费，对 API 配额友好。 */
    @PostConstruct
    public void subscribe() {
        stateStore.allEvents()
                .filter(e -> e.event().type() == EventType.TASK_COMPLETED)
                .concatMap(e -> reflect(e.taskId())
                        .onErrorResume(ex -> {
                            log.error("[REFLECTION] taskId={} 反思失败：{}",
                                    e.taskId(), ex.toString());
                            return Mono.empty();   // 反思失败不外抛：旁路不能拖死事件总线
                        }))
                .subscribe();
    }

    /** 对一个已完成任务做反思：读快照 → 阻塞评审搬离 EventLoop → 落台账 + 结构化日志。 */
    public Mono<ReflectionReport> reflect(String taskId) {
        return stateStore.findDag(taskId)
                .flatMap(dag -> Mono.fromCallable(() -> judge(dag))
                        .subscribeOn(Schedulers.boundedElastic()))
                .doOnNext(report -> {
                    ledger.save(report);
                    log.info("[REFLECTION] taskId={} scoreItems={} conflicts={} summary={}",
                            taskId, report.scores().size(), report.conflicts().size(),
                            report.summary());
                });
    }
```

第三段（同一个类，紧接上文继续抄）：组卷送审与防御性归一。

```java
    /** 组卷 + 送审：只带真实完成的节点（SKIPPED/COMPENSATED 无产出，不进评审）。 */
    private ReflectionReport judge(DagDefinition dag) {
        String transcript = dag.nodes().stream()
                .filter(n -> n.status() == NodeStatus.DONE && n.result() != null)
                .map(this::line)
                .collect(Collectors.joining("\n"));
        ReflectionReport judged = judgeClient.prompt()
                .user(JUDGE_PROMPT.formatted(transcript))
                .call()
                .entity(ReflectionReport.class);   // schema 由 record 定义，格式指令由转换器注入
        return new ReflectionReport(dag.taskId(),
                judged.scores() == null ? List.of() : judged.scores(),
                judged.conflicts() == null ? List.of() : judged.conflicts(),
                judged.summary());                 // taskId 以快照为准；清单 null 归零（不信任模型输出）
    }

    /** 单节点一行：节点号 + 执行 Agent + 子任务描述 + 产出（超 400 字截断，防评审上下文膨胀）。 */
    private String line(DagNode node) {
        String output = node.result().length() <= 400
                ? node.result() : node.result().substring(0, 400) + "…（截断）";
        return "节点 " + node.nodeId() + "（" + node.assignedAgentId()
                + "，" + node.description() + "）：" + output;
    }
}
```

`demo/demo02/service/evaluation/ReflectionLedger.java`（新建）：

**三问**：①干什么——反思报告的家：按任务保留最新一份，清单与标签检索出口。②为什么此刻——`GroupReflectionService` 本步就要落账，controller 本步就要出查询端点。③为什么这么写——同任务覆盖（重跑任务 = 报告刷新）与金标库的"幂等注册"同一习惯；`ConcurrentHashMap` 学习态口径（生产态 PG，§5）。

```java
package demo.demo02.service.evaluation;

import org.springframework.stereotype.Service;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** 反思台账（内存 append-only）：按任务保留最新报告，冲突检索出口（生产态 PG，§5）。 */
@Service
public class ReflectionLedger {

    private final Map<String, ReflectionReport> reports = new ConcurrentHashMap<>();

    /** 同任务重复反思覆盖（重跑任务 = 报告刷新）。 */
    public void save(ReflectionReport report) {
        reports.put(report.taskId(), report);
    }

    public List<ReflectionReport> findAll() {
        return reports.values().stream()
                .sorted(Comparator.comparing(ReflectionReport::taskId))
                .toList();
    }
}
```

在 `demo/demo02/controller/EvaluationController.java` 做两处增量：字段区与构造器**整段替换为**（新增 `ReflectionLedger` 注入；import 区补 `demo.demo02.service.evaluation.ReflectionLedger` 与 `demo.demo02.service.evaluation.ReflectionReport`）：

```java
    private final GoldenTaskStore goldenTasks;
    private final TokenLedger tokenLedger;
    private final ReflectionLedger reflectionLedger;             // 本步新增

    public EvaluationController(GoldenTaskStore goldenTasks, TokenLedger tokenLedger,
                                ReflectionLedger reflectionLedger) {
        this.goldenTasks = goldenTasks;
        this.tokenLedger = tokenLedger;
        this.reflectionLedger = reflectionLedger;
    }
```

类末尾**新增方法**（作为类的完整新成员整段照抄）：

```java
    /** 反思台账：全部报告；?conflictTag= 按冲突标签检索（验收 #3 的出口）。 */
    @GetMapping("/reflections")
    public List<ReflectionReport> reflections(
            @RequestParam(required = false) String conflictTag) {
        return reflectionLedger.findAll().stream()
                .filter(r -> conflictTag == null || r.conflicts().stream()
                        .anyMatch(c -> conflictTag.equals(c.tag())))
                .toList();
    }
```

**✅ 立即验证**（重启应用——本步新增三个类与 controller 增量生效；提交一个"立场对立"的两节点任务）：

```bash
curl -s -X POST http://localhost:8081/demo02/orchestrate \
  -H "Content-Type: application/json" \
  -d '{"task":"分两个节点完成：节点一给出本产品支持七天无理由退货的三条理由；节点二给出本产品不支持七天无理由退货的三条理由","params":{}}'
# 预期输出：{"taskId":"8a41…","dagId":"dag-…","nodeCount":2,"edgeCount":1,"status":"ACCEPTED"}

# 任务跑完（SSE 可见 task_completed）后再等约 10 秒（反思是完成后的一次额外 LLM 调用），看控制台日志：
# INFO … [REFLECTION] taskId=8a41… scoreItems=6 conflicts=1 summary=两个节点的结论互相矛盾…
# （scoreItems = 节点数 2 × 维度数 3；conflicts ≥ 1 即对立立场被逮到）

curl -s http://localhost:8081/demo02/evaluation/reflections | grep -o '"tag":"[^"]*"'
# 预期输出："tag":"结论相反"   （或"口径冲突"——标签落在词表内即 PASS）

curl -s "http://localhost:8081/demo02/evaluation/reflections?conflictTag=结论相反" | grep -c '"taskId"'
# 预期输出：1   （按标签命中刚才那条）

curl -s "http://localhost:8081/demo02/evaluation/reflections?conflictTag=风格漂移"
# 预期输出：[]   （本任务没有风格漂移类冲突——检索语义：按标签过滤，查无返回空清单）

# ④ 裁决回流：人工裁决这次冲突后，把它沉淀成考卷（步骤 1 的 source 字段在这里兑现——同一坑不裁决第二次）。
#    expectedCapability 取 qa（仅通用助手具备，路由探针无歧义；考卷在步骤 5 的回归里消费）
curl -s -X POST http://localhost:8081/demo02/evaluation/golden \
  -H "Content-Type: application/json" \
  -d '{"taskId":"g-004","task":"分两个节点完成：节点一给出本产品支持七天无理由退货的三条理由；节点二给出本产品不支持七天无理由退货的三条理由","expectedAgentId":"general-assistant","expectedCapability":"qa","referenceAnswer":"明确指出两条理由链互斥，并给出统一后的正确口径","source":"冲突裁决"}'
# 预期输出：{"status":"registered","goldenCount":1}   （重启后金标库已清零——学习态口径；生产态 PG 后不丢，§5）
```

失败排查：`[REFLECTION]` 日志不出现 → 任务没到 TASK_COMPLETED（先看任务终态）或 service 没被扫到；`conflicts` 恒空 → 对立观点被拆进了同一个节点（单节点无"跨节点"冲突可言），把任务描述里"两个节点"的措辞再强化重试；GET 404 → controller 的字段区替换没做（`reflectionLedger` 注入缺失）。

群体反思的完整旅程（含"裁决回流"——冲突的人工裁决要回流成金标考卷，步骤 1 的 `source` 字段就是回流通道的登记处）：

```mermaid
sequenceDiagram
    participant DE as DagEngine/StateStore
    participant GR as GroupReflectionService
    participant LLM as DeepSeek（独立评审）
    participant RL as ReflectionLedger
    participant OP as 运营者
    participant GT as GoldenTaskStore

    DE->>GR: EvalEvent(taskId, TASK_COMPLETED)
    GR->>DE: findDag(taskId)
    DE-->>GR: 快照（各节点 DONE + result）
    GR->>GR: 组卷（DONE 节点产出，400 字截断）
    GR->>LLM: 评审指令 + 全节点产出（entity=ReflectionReport）
    LLM-->>GR: 量表打分 + 冲突标注 + 评语
    GR->>GR: taskId 按快照回填、null 清单归零
    GR->>RL: save(report)
    GR-->>GR: log [REFLECTION] taskId=… conflicts=N
    OP->>RL: GET /reflections?conflictTag=…（按标签检索冲突）
    Note over OP,GT: 人工复核冲突并裁决后，回流为新考卷（同一坑不裁决第二次）
    OP->>GT: POST /demo02/evaluation/golden（source=冲突裁决）
```

「遇到阻塞？→ [教程 15-架构师进阶/10-自我反思与Agent评估](../../教程/15-架构师进阶/10-自我反思与Agent评估.md)」——本步是 Reflection 模式在协作维度的落地：评审对象不是单 Agent 的一次输出，而是一次协作的全部节点产出。


### 步骤 5：金标回归闸门（路由准确率 + 官方 Evaluator）

**三问**：①干什么——`GoldenRegressionRunner` 对金标库逐题跑**双探针**：路由探针（五维评分的 Top1 是否命中考卷的 `expectedAgentId`）+ 相关性探针（官方 `RelevancyEvaluator` 判中选 Agent 的实做产出是否切题）；汇总出 `routeAccuracy` 与 `blocked` 闸门判定，经管理端点手动触发。②为什么此刻——考卷（步骤 1）与采集面（步骤 3）早已就位，[00 §1.2] 定的"路由准确率 ≥90%"至今没被实测过；闸门是防劣化的最后防线：模板/Prompt/评分权重任何改动，跑一轮回归就知道有没有变差。③为什么这么写——(a) 路由探针直接带考卷的 `expectedCapability` 调 `AgentRouter.route`，**绕开拆解随机性**——闸门聚焦"给定能力需求，评分路由是否选对人"（[00 §1.2] 的路由准确率口径正是"自动选择正确 Agent"），拆解质量由步骤 4 反思与 06 篇模板机制保障；(b) 相关性用 `RelevancyEvaluator`（构造基于 `ChatClient.Builder`，篇首已实证）——评审器可插拔：要判"是否符合参考答案"可换 `FactCheckingEvaluator.forBespokeMinicheck`（篇首已实证），闸门结构不变；(c) **空考卷按阻断处理**（fail-safe：无法证明不劣化 = 不放行，与 04 篇审批 fail-safe 同哲学）；(d) 逐题串行（`concatMap`）：每题约 2-4 次 LLM 调用（评分候选 ×1 + 实做 ×1 + 评审 ×1），串行对配额友好且耗时可预期；(e) 小样本提醒：3-5 道考卷下 ≥90% 实际要求全命中——考卷集要随真实流量持续扩容，步骤 4 的回流通道就是扩容方式。

`demo/demo02/service/evaluation/GoldenRegressionRunner.java`（新建；一个类分四段连续展示，先抄第一段——报告模型）：

```java
package demo.demo02.service.evaluation;

import demo.demo02.service.agent.AgentExecutor;
import demo.demo02.service.engine.AgentRouter;

import lombok.extern.slf4j.Slf4j;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.evaluation.RelevancyEvaluator;
import org.springframework.ai.evaluation.EvaluationRequest;
import org.springframework.ai.evaluation.EvaluationResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 金标回归闸门：每道考卷双探针——①路由探针（五维评分 Top1 是否命中预期 Agent）
 * ②相关性探针（官方 RelevancyEvaluator 判实做产出是否切题）。
 * blocked 即闸门判定：学习态经管理端点手动触发，生产态 CI 调同一端点（语义不变，触发升级）。
 */
@Slf4j
@Service
public class GoldenRegressionRunner {

    /** 一次回归的汇总报告：items 逐题明细，blocked 即闸门判定（空考卷按阻断处理）。 */
    public record RegressionReport(String runId, int total, int routeHits, int relevancyPasses,
                                   double routeAccuracy, boolean blocked,
                                   List<Item> items, LocalDateTime finishedAt) {

        /** 单道考卷的探针结果。 */
        public record Item(String taskId, String expectedAgentId, String routedAgentId,
                           boolean routeHit, boolean relevancyPass, String feedback) {}
    }
```

第二段（同一个类，紧接上文继续抄）：依赖、阈值配置与最近报告出口。

```java
    private final GoldenTaskStore goldenTasks;
    private final AgentRouter router;
    private final AgentExecutor executor;
    private final RelevancyEvaluator relevancyEvaluator;
    private final double routeAccuracyThreshold;
    private final AtomicReference<RegressionReport> latestReport = new AtomicReference<>();

    public GoldenRegressionRunner(GoldenTaskStore goldenTasks, AgentRouter router,
                                  AgentExecutor executor, ChatClient.Builder chatClientBuilder,
                                  @Value("${evaluation.route-accuracy-threshold:0.9}")
                                  double routeAccuracyThreshold) {
        this.goldenTasks = goldenTasks;
        this.router = router;
        this.executor = executor;
        // 评审器构造基于 ChatClient.Builder（javap 实证）：与执行/拆解共用同一模型坐标，零新依赖
        this.relevancyEvaluator = new RelevancyEvaluator(chatClientBuilder);
        this.routeAccuracyThreshold = routeAccuracyThreshold;
    }

    /** 最近一次报告（GET 出口；从未跑过返回 null，端点表现为 404）。 */
    public RegressionReport latest() {
        return latestReport.get();
    }
```

第三段（同一个类，紧接上文继续抄）：回归主流程与双探针。

```java
    /** 跑一轮回归：考卷逐题串行（concatMap，对 API 配额友好），汇总出闸门判定。 */
    public Mono<RegressionReport> run() {
        String runId = "reg-" + UUID.randomUUID().toString().substring(0, 8);
        return Flux.fromIterable(goldenTasks.findAll())
                .concatMap(this::probeOne)
                .collectList()
                .map(items -> summarize(runId, items))
                .doOnNext(report -> latestReport.set(report));
    }

    /** 单道考卷：路由探针（五维评分 Top1）→ 让中选 Agent 实做考卷任务 → 相关性探针。 */
    private Mono<RegressionReport.Item> probeOne(GoldenTask task) {
        return router.route(task.expectedCapability(), task.task())
                .flatMap(agent -> executor.execute(agent, task.task(), List.of())
                        .collectList()
                        .map(tokens -> String.join("", tokens))
                        .flatMap(answer -> judge(task, agent.agentId(), answer)))
                .onErrorResume(ex -> Mono.just(new RegressionReport.Item(
                        task.taskId(), task.expectedAgentId(), null, false, false,
                        "探针失败: " + ex.getMessage())));
    }
```

第四段（同一个类，紧接上文继续抄）：相关性评审与闸门汇总。

```java
    /** 相关性探针：RelevancyEvaluator 是阻塞 LLM 调用，搬离 EventLoop（与 AgentRouter 同纪律）。 */
    private Mono<RegressionReport.Item> judge(GoldenTask task, String routedAgentId,
                                              String answer) {
        return Mono.fromCallable(() -> {
                    EvaluationResponse eval = relevancyEvaluator.evaluate(
                            new EvaluationRequest(task.task(), answer));
                    return new RegressionReport.Item(task.taskId(), task.expectedAgentId(),
                            routedAgentId, routedAgentId.equals(task.expectedAgentId()),
                            eval.isPass(), eval.getFeedback());
                })
                .subscribeOn(Schedulers.boundedElastic());
    }

    /** 汇总出闸门判定：空考卷按阻断处理（fail-safe：无法证明不劣化 = 不放行）。 */
    private RegressionReport summarize(String runId, List<RegressionReport.Item> items) {
        int hits = (int) items.stream().filter(RegressionReport.Item::routeHit).count();
        int passes = (int) items.stream().filter(RegressionReport.Item::relevancyPass).count();
        double accuracy = items.isEmpty() ? 0.0 : (double) hits / items.size();
        boolean blocked = items.isEmpty() || accuracy < routeAccuracyThreshold;
        log.info("[REGRESSION] run={} total={} routeHits={} relevancyPasses={} accuracy={} blocked={}",
                runId, items.size(), hits, passes, accuracy, blocked);
        return new RegressionReport(runId, items.size(), hits, passes,
                Math.round(accuracy * 10000) / 10000.0, blocked, items, LocalDateTime.now());
    }
}
```

在 `src/main/resources/application-demo02.yaml` 文件末尾**追加**一个顶级段（与 `agent`/`server` 平级；回归阈值出配置，不改代码即可调闸门松紧）：

```yaml
evaluation:
  route-accuracy-threshold: 0.9   # 08 篇步骤 5：路由准确率闸门线（blocked 判定；00 §1.2 的 ≥90%）
```

在 `demo/demo02/controller/EvaluationController.java` 做两处增量：字段区与构造器**整段替换为**（新增 `GoldenRegressionRunner` 注入；import 区补 `demo.demo02.service.evaluation.GoldenRegressionRunner` 与 `reactor.core.publisher.Mono`）：

```java
    private final GoldenTaskStore goldenTasks;
    private final TokenLedger tokenLedger;
    private final ReflectionLedger reflectionLedger;
    private final GoldenRegressionRunner regressionRunner;       // 本步新增

    public EvaluationController(GoldenTaskStore goldenTasks, TokenLedger tokenLedger,
                                ReflectionLedger reflectionLedger,
                                GoldenRegressionRunner regressionRunner) {
        this.goldenTasks = goldenTasks;
        this.tokenLedger = tokenLedger;
        this.reflectionLedger = reflectionLedger;
        this.regressionRunner = regressionRunner;
    }
```

类末尾**新增两个方法**（作为类的完整新成员整段照抄）：

```java
    /** 手动触发一轮金标回归（同步返回报告；5 道考卷约 2-4 分钟，逐题 2-4 次 LLM 调用）。 */
    @PostMapping("/regression")
    public Mono<GoldenRegressionRunner.RegressionReport> regression() {
        return regressionRunner.run();
    }

    /** 最近一次回归报告（重启即失——学习态内存口径；从未跑过为 404）。 */
    @GetMapping("/regression")
    public Mono<GoldenRegressionRunner.RegressionReport> lastRegression() {
        return Mono.justOrEmpty(regressionRunner.latest());
    }
```

**✅ 立即验证**（重启应用；金标库是内存的，重启已清零——先重新注册步骤 1 的三道考卷与步骤 4 回流的 g-004，再注入一道"标注事故"坏考卷，看闸门拦住它，然后修正放行）：

```bash
# ① 重新注册 g-001/g-002/g-003（curl 与步骤 1 逐字相同）与 g-004（curl 与步骤 4 ④相同），goldenCount 依次 1/2/3/4

# ② 注入坏考卷：task 与 g-001 相同，但 expectedAgentId 标成了不具备 research 能力的翻译官（模拟人工标注事故）
curl -s -X POST http://localhost:8081/demo02/evaluation/golden \
  -H "Content-Type: application/json" \
  -d '{"taskId":"g-005","task":"调研 AI Agent 框架的发展趋势并输出要点","expectedAgentId":"translator-agent","expectedCapability":"research","referenceAnswer":"要点应覆盖框架生态、模型接入与工具集成三方面","source":"人工编写"}'
# 预期输出：{"status":"registered","goldenCount":5}

# ③ 跑回归（约 2-4 分钟，耐心等 curl 返回）
curl -s -X POST http://localhost:8081/demo02/evaluation/regression
# 预期输出（feedback 原文随评审模型浮动；判据 = routeAccuracy=0.8 且 blocked=true）：
# {"runId":"reg-6b1f…","total":5,"routeHits":4,"relevancyPasses":5,"routeAccuracy":0.8,"blocked":true,
#  "items":[{"taskId":"g-001","expectedAgentId":"research-agent","routedAgentId":"research-agent","routeHit":true,"relevancyPass":true,"feedback":"Yes, …"},
#           {"taskId":"g-002",…},{"taskId":"g-003",…},{"taskId":"g-004",…},
#           {"taskId":"g-005","expectedAgentId":"translator-agent","routedAgentId":"research-agent","routeHit":false,"relevancyPass":true,"feedback":"Yes, …"}],
#  "finishedAt":"2026-09-06T10:41:12"}
# 注意 g-005：相关性照样通过（答案本身切题），但路由不达标照样阻断——两个探针各管各的维度

# ④ 修正考卷（幂等覆盖——改期望值 = 重新出卷；标注修正即"裁决回流"的一次实弹）
curl -s -X POST http://localhost:8081/demo02/evaluation/golden \
  -H "Content-Type: application/json" \
  -d '{"taskId":"g-005","task":"调研 AI Agent 框架的发展趋势并输出要点","expectedAgentId":"research-agent","expectedCapability":"research","referenceAnswer":"要点应覆盖框架生态、模型接入与工具集成三方面","source":"冲突裁决"}'

# ⑤ 再跑一轮（约 2-4 分钟）
curl -s -X POST http://localhost:8081/demo02/evaluation/regression | grep -o '"routeAccuracy":[0-9.]*\|"blocked":[a-z]*'
# 预期输出："routeAccuracy":1.0
#           "blocked":false
```

失败排查：全部 `routeHit=false` → 看日志有无 `[ROUTE_FALLBACK]`（评分超时/异常降级后 Top1 未必是语义最优——先修评分再谈闸门）；g-003 偶发落给 `copywriter-agent` → writing 能力三候选的语义评分波动（04 篇步骤 3 的正题/对照组设计），把考卷措辞改得更"正式公文向"或复核标注——不稳定的考卷本身就是回归该抓的标注质量问题；`blocked` 恒 false → 阈值配置没生效（`/actuator/env` 查 `evaluation.route-accuracy-threshold`）；`relevancyPasses=0` → 评审调用失败（看日志异常与模型对评审模板的兼容性）。

回归闸门的判定链：

```mermaid
flowchart TB
    subgraph 逐题双探针["逐题双探针（concatMap 串行，对 API 配额友好）"]
        T["GoldenTask 考卷"] --> R{"探针一：五维评分<br/>Top1 = expectedAgentId ?"}
        R -->|"命中"| A1["routeHit = true"]
        R -->|"落空"| A0["routeHit = false"]
        A1 --> X["让中选 Agent 实做考卷任务"]
        A0 --> X
        X --> J{"探针二：RelevancyEvaluator<br/>产出对任务是否相关"}
        J -->|"isPass"| B1["relevancyPass = true"]
        J -->|"不通过"| B0["relevancyPass = false + feedback"]
    end
    A0 --> S["汇总 routeAccuracy = hits ÷ total<br/>（空考卷直接判阻断）"]
    B1 --> S
    B0 --> S
    S --> G{"routeAccuracy ≥ 0.9 ?"}
    G -->|"是"| OK["blocked = false：放行"]
    G -->|"否"| NO["blocked = true：阻断<br/>（学习态人工处置，生产态 CI 阻断合入）"]
```

「遇到阻塞？→ [教程 15-架构师进阶/10-自我反思与Agent评估](../../教程/15-架构师进阶/10-自我反思与Agent评估.md)、[教程 15-架构师进阶/15-数据飞轮与持续改进](../../教程/15-架构师进阶/15-数据飞轮与持续改进.md)」——回归闸门是数据飞轮的"质量刹车"：没有它，Prompt/模板/权重的每次改动都是在裸奔。


### 步骤 6：并行度参数化（拓扑的"旋钮"）

**三问**：①干什么——把 `DagEngine` 写死的 `MAX_CONCURRENCY = 10` 常量换成配置项 `engine.max-concurrency`，拓扑实验不用再改代码重编译。②为什么此刻——步骤 7 的三组对照实验要逐组拨这个值；四问痛点④"改并发要改代码重编译"的解法就是参数化，这一步也是 [09-ADR架构决策记录] ADR 002-09（并发上限参数化）"参数化"半句的兑现——"校准到拐点"半句在步骤 7。③为什么这么写——(a) 配置项作为**第 13 个构造参数**注入而不是字段 `@Value`：与 04 篇 `AgentRouter` 的 `agent.routing.timeout-seconds` 同款习惯——配置也是依赖，显式列在构造器里可测可审；(b) 默认值 10 = 03 篇以来的既有行为，参数化本身零行为变更（可回滚：删掉 yaml 键即回默认）；(c) 拐点存在的物理原因现在就能说清：并行节点数与 LLM API 配额双重约束——并发低于节点数时多波排队，并发达到节点数后只剩 API 吞吐约束，再往上纯添风险。

`demo/demo02/service/engine/DagEngine.java` 的并行度常量**整段替换为**（常量退场，字段上位；import 区补 `org.springframework.beans.factory.annotation.Value`）：

```java
    /** 并行节点上限（08 篇步骤 6 参数化，原 MAX_CONCURRENCY 常量）：防同时打爆 LLM API 配额。 */
    private final int maxConcurrency;
```

构造器**整段替换为**（v7 十二参 → 十三参；其余十二个赋值逐字保留）：

```java
    public DagEngine(AgentRouter router, AgentExecutor executor, TaskStateStore store,
                     MessageBus bus, AgentLoadMonitor loadMonitor,
                     AgentPerformanceTracker performanceTracker,
                     ApprovalGateway approvalGateway, ConditionEvaluator conditionEvaluator,
                     ObjectMapper objectMapper, BlueprintInflater inflater,
                     SagaCoordinator sagaCoordinator, SideEffectStore sideEffects,
                     @Value("${engine.max-concurrency:10}") int maxConcurrency) {
        this.router = router;
        this.executor = executor;
        this.store = store;
        this.bus = bus;
        this.loadMonitor = loadMonitor;
        this.performanceTracker = performanceTracker;
        this.approvalGateway = approvalGateway;
        this.conditionEvaluator = conditionEvaluator;
        this.objectMapper = objectMapper;
        this.inflater = inflater;
        this.sagaCoordinator = sagaCoordinator;
        this.sideEffects = sideEffects;
        this.maxConcurrency = maxConcurrency;
    }
```

`dispatch` 方法**整方法替换为**（06 篇 v4 终态原样，唯一改动 = 并发闸门实参换配置字段）：

```java
    private Flux<DagEvent> dispatch(DagDefinition dag) {
        List<DagNode> ready = findReadyNodes(dag);
        if (ready.isEmpty()) {
            if (allDone(dag)) {
                return Flux.just(new DagEvent(dag.dagId(), null,
                        EventType.TASK_COMPLETED, "all nodes done"));
            }
            if (anyFailed(dag)) {
                return Flux.just(new DagEvent(dag.dagId(), null,
                        EventType.TASK_FAILED, "task failed"));
            }
            return Flux.empty();   // 有节点在跑，等它的完成回调再调度
        }
        return Flux.fromIterable(ready)
                .flatMap(node -> tryClaim(dag, node)
                                .flatMapMany(ok -> ok
                                        ? executeNode(dag, node)
                                        : Flux.<DagEvent>empty()),
                        maxConcurrency);
    }
```

在 `src/main/resources/application-demo02.yaml` 文件末尾**追加**一个顶级段（与 `agent`/`server` 平级）：

```yaml
engine:
  max-concurrency: 10   # 08 篇步骤 6：并行度旋钮（默认 10 保持旧行为；步骤 7 实验按 4/8/16 逐组修改后重启）
```

**✅ 立即验证**（三组对照协议——每组：改 `engine.max-concurrency` → 重启 → 提交同一个多分支并行任务 → 读任务快照的 `startedAt` 聚类形态。实验任务要有 ≥5 个并行节点，"分别……各一份"的措辞是拆解出并行分支的关键）：

```bash
curl -s -X POST http://localhost:8081/demo02/orchestrate -H "Content-Type: application/json" \
  -d '{"task":"把这句产品口号——天生耐冷——分别翻译成日语、德语、法语、西班牙语、韩语，五种语言各输出一份","params":{}}'
# 预期输出：{"taskId":"…","dagId":"…","nodeCount":5,"edgeCount":0,"status":"ACCEPTED"}
# （nodeCount 5~6 随拆解浮动：并行节点数 ≥5 即可做实验；记下 taskId，任务跑完后：）

curl -s http://localhost:8081/demo02/tasks/<taskId> | grep -o '"startedAt":"[^"]*"'
# c=4 组预期输出（5 行时间戳，其中 4 行几乎相同、1 行晚约一个节点时长——4+1 两波）：
# "startedAt":"2026-09-06T11:02:01.183"
# "startedAt":"2026-09-06T11:02:01.201"
# "startedAt":"2026-09-06T11:02:01.214"
# "startedAt":"2026-09-06T11:02:01.229"
# "startedAt":"2026-09-06T11:02:31.476"
```

三组对照的读数方法与判据（时间戳与墙钟随模型延迟浮动；"墙钟" = 最大 `completedAt` − 最小 `startedAt`，肉眼归并即可）：

| 组 | max-concurrency | `startedAt` 聚类形态 | 墙钟形态 | 判读 |
|----|-----------------|---------------------|---------|------|
| c4 | 4 | 4+1 两波 | ≈2× 单节点时长 | 并发不足，排队 |
| c8 | 8 | 5 行同波 | ≈1× 单节点时长 | 一波跑完 |
| c16 | 16 | 5 行同波 | 与 c8 持平 | 无收益，只剩配额风险 |

判据：**c8 与 c16 墙钟持平且明显小于 c4 → 拐点在 4→8 之间**。把三组实测数字抄下来——步骤 7 的实验台账要用。验证完把 `max-concurrency` 拨回 8（初判拐点值）重启，再进步骤 7。

失败排查：`nodeCount` < 5 → 拆解没并行（任务描述缺"分别……各一份"的并行措辞，或命中了模板——回 06 篇看 `templateVersion`）；三组聚类形态全一样 → `max-concurrency` 没生效（`/actuator/env` 查 `engine.max-concurrency`，确认构造器与 `dispatch` 两处替换都做了）；c16 组大量节点 FAILED → 单 API key 限流（429）——这正是"并发上限"的物理证据，降回 8 重跑。


### 步骤 7：拓扑实验台账与灰度 A/B（角色增减）

**三问**：①干什么——`TopologyExperimentStore` 给拓扑决策立"为什么"的存档处（问题 → 分组观测 → 结论，ADR 风格的最小实验记录）；角色增减实验**不新建任何执行路径**——借 06 篇 ADR 002-14 的模板灰度切流：v2 模板加一个合规审核节点就是"角色增"，CANARY 切流天然形成 A/B 两组。②为什么此刻——步骤 6 产出了三组观测数据，没有台账它们就散落在终端滚动缓冲区里；三个月后有人问"为什么并发是 8"、"为什么要加合规审核角色"，台账是唯一能答题的地方（这也是 00 篇"每个项目绑定演进决策记录"规范在数据侧的落点）。③为什么这么写——(a) 实验记录是"机器观测 + 人工结论"的混合体：平台供数（快照/指标/台账），人下结论——**在线自动调参是本篇明确不做的事**（§2"明确不做"清单）；(b) 幂等登记（同 `experimentId` 覆盖）= 实验可修订，与金标库"改期望值 = 重新出卷"同一习惯；(c) `kind` 字段区分实验类型（PARALLELISM / ROLE_CHANGE），检索按类型过滤。

`demo/demo02/service/evaluation/TopologyExperimentStore.java`（新建）：

```java
package demo.demo02.service.evaluation;

import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** 拓扑实验台账：拓扑决策的"为什么"存档处（内存 append-only；生产态 PG，§5）。 */
@Service
public class TopologyExperimentStore {

    /** 一次拓扑实验：问题 → 分组观测 → 结论（ADR 风格的最小实验记录）。 */
    public record TopologyExperiment(
            String experimentId,          // 实验编号（幂等注册键）
            String kind,                  // PARALLELISM / ROLE_CHANGE
            String question,              // 实验要回答的问题（如"并发拐点在哪"）
            Map<String, String> groups,   // 组名 → 观测值（如 "c4" → "wall=118s,waves=2"）
            String conclusion,            // 结论 + 判据（依据哪组数据）
            String decidedBy,             // 决策人/团队
            LocalDateTime createdAt) {}   // 服务端盖章

    private final Map<String, TopologyExperiment> experiments = new ConcurrentHashMap<>();

    /** 幂等登记：同 experimentId 覆盖（补测数据后重发 = 修订实验）；createdAt 服务端盖章。 */
    public TopologyExperiment register(TopologyExperiment experiment) {
        TopologyExperiment stamped = new TopologyExperiment(experiment.experimentId(),
                experiment.kind(), experiment.question(), experiment.groups(),
                experiment.conclusion(), experiment.decidedBy(), LocalDateTime.now());
        experiments.put(stamped.experimentId(), stamped);
        return stamped;
    }

    public List<TopologyExperiment> findAll() {
        return experiments.values().stream()
                .sorted(Comparator.comparing(TopologyExperiment::experimentId))
                .toList();
    }
}
```

在 `demo/demo02/controller/EvaluationController.java` 做两处增量：字段区与构造器**整段替换为**（新增 `TopologyExperimentStore` 注入；import 区补 `demo.demo02.service.evaluation.TopologyExperimentStore` 与 `java.util.Map`）：

```java
    private final GoldenTaskStore goldenTasks;
    private final TokenLedger tokenLedger;
    private final ReflectionLedger reflectionLedger;
    private final GoldenRegressionRunner regressionRunner;
    private final TopologyExperimentStore experimentStore;       // 本步新增

    public EvaluationController(GoldenTaskStore goldenTasks, TokenLedger tokenLedger,
                                ReflectionLedger reflectionLedger,
                                GoldenRegressionRunner regressionRunner,
                                TopologyExperimentStore experimentStore) {
        this.goldenTasks = goldenTasks;
        this.tokenLedger = tokenLedger;
        this.reflectionLedger = reflectionLedger;
        this.regressionRunner = regressionRunner;
        this.experimentStore = experimentStore;
    }
```

类末尾**新增三个成员**（两个方法 + 一个请求 record，整段照抄）：

```java
    /** 登记拓扑实验结论（幂等：同 experimentId 覆盖 = 实验修订）。 */
    @PostMapping("/experiments")
    public TopologyExperimentStore.TopologyExperiment registerExperiment(
            @RequestBody RegisterExperimentRequest request) {
        return experimentStore.register(new TopologyExperimentStore.TopologyExperiment(
                request.experimentId(), request.kind(), request.question(),
                request.groups(), request.conclusion(), request.decidedBy(), null));
    }

    /** 实验台账（?kind=PARALLELISM / ROLE_CHANGE 过滤）。 */
    @GetMapping("/experiments")
    public List<TopologyExperimentStore.TopologyExperiment> experiments(
            @RequestParam(required = false) String kind) {
        return experimentStore.findAll().stream()
                .filter(e -> kind == null || e.kind().equals(kind))
                .toList();
    }

    /** 登记请求体：createdAt 由服务端盖章，请求方不填（record 反序列化，零手写 JSON）。 */
    public record RegisterExperimentRequest(String experimentId, String kind, String question,
                                            Map<String, String> groups, String conclusion,
                                            String decidedBy) {}
```

**✅ 立即验证**（重启应用——本步新增台账类生效；随后两件事：把步骤 6 的对照结论落账，再借 06 篇灰度做一次角色增减 A/B）：

```bash
# ① 并行度实验落账（groups 里的观测值换成你步骤 6 的实测数字）
curl -s -X POST http://localhost:8081/demo02/evaluation/experiments \
  -H "Content-Type: application/json" \
  -d '{"experimentId":"exp-001","kind":"PARALLELISM","question":"并行度 4/8/16 的墙钟拐点在哪？","groups":{"c4":"wall=64s,waves=2(4+1)","c8":"wall=33s,waves=1","c16":"wall=33s,waves=1"},"conclusion":"拐点在 4→8 之间：并行节点 5 个，并发 ≥5 后无收益只剩配额风险；校准值取 8（回写 engine.max-concurrency）","decidedBy":"platform-team"}'
# 预期输出：{"experimentId":"exp-001","kind":"PARALLELISM","question":"并行度 4/8/16 的墙钟拐点在哪？","groups":{…},"conclusion":"…","decidedBy":"platform-team","createdAt":"2026-09-06T11:20:15"}

# ② 角色增减 A/B：借 06 篇模板灰度。重启后模板库已清零，按 06 篇步骤 1/2 的 curl 重新注册
#    monthly-release-report v1（ACTIVE，3 节点）与 v2（CANARY，+合规前置审核节点=角色增，canaryPercent=50）

# ③ 提交 6 次命中任务（约 3-6 分钟跑完）
for i in 1 2 3 4 5 6; do
  curl -s -X POST http://localhost:8081/demo02/orchestrate -H "Content-Type: application/json" \
    -d '{"task":"帮我生成本月产品发布报告","params":{}}' | grep -o '"taskId":"[^"]*"'
done
# 预期输出：6 行 taskId

# ④ 分组对照：逐任务读 templateVersion 与节点数（6 样本下 4/2 或 3/3 分配都正常——哈希切流，样本越大越接近 50%）
curl -s http://localhost:8081/demo02/tasks/<taskIdA> | grep -o '"templateVersion":[0-9]*'
# 预期输出："templateVersion":1   （或 2；v1 组 nodeCount=3，v2 组 nodeCount=4 多一个合规审核角色）
curl -s http://localhost:8081/demo02/tasks/<taskIdA> | grep -c '"status":"DONE"'
# 预期输出：3   （v1 组；v2 组为 4——两组完成率都应为 100%，出现 FAILED 先查 Agent 而不是急着下结论）

# ⑤ 角色实验结论落账
curl -s -X POST http://localhost:8081/demo02/evaluation/experiments \
  -H "Content-Type: application/json" \
  -d '{"experimentId":"exp-002","kind":"ROLE_CHANGE","question":"增加合规前置审核角色是否值得？","groups":{"v1(3节点)":"wall=95s,DONE=3/3","v2(4节点)":"wall=128s,DONE=4/4,新增合规审核"},"conclusion":"v2 多一个角色约 +35% 墙钟，换来合规前置把关；发布报告属合规敏感场景，值得——v2 转 ACTIVE，v1 保留可回滚","decidedBy":"platform-team"}'

# ⑥ 台账检索
curl -s "http://localhost:8081/demo02/evaluation/experiments?kind=PARALLELISM" | grep -o '"experimentId":"[^"]*"'
# 预期输出："experimentId":"exp-001"   （kind 过滤只命中并行度实验）
curl -s http://localhost:8081/demo02/evaluation/experiments | grep -c '"experimentId"'
# 预期输出：2
```

失败排查：6 个任务全走 v1 或全走 v2 → `canaryPercent` 没传 50（回查 06 篇注册 curl）或模板没注册成 CANARY 状态；`templateVersion` 键不存在 → 任务没命中模板走了 LLM 兜底（对照 `matchHint` 措辞）；实验登记 400 → `groups` 的 JSON 键值结构对不上 `Map<String, String>`（键值都必须是字符串）。

实验闭环的最后一步——**结论回写执行面配置**：把 exp-001 的校准值写进 `application-demo02.yaml`（`engine.max-concurrency: 8`），把 exp-002 的结论写进模板库（v2 转 ACTIVE、v1 转 DEPRECATED 或降 `canaryPercent`）。评估面的产出以配置变更的形式回到执行面——这正是定位里说的"结论回写执行面配置"，也是 [教程 11-企业级架构主干/10-灰度发布与版本管理](../../教程/11-企业级架构主干/10-灰度发布与版本管理.md) 的完整循环：实验 → 对照 → 落账 → 回写。


## 5. 生产态升级（本篇零落地，全部标注依赖）

### 5.1 评估台账 → PostgreSQL

- 现状：金标考卷、反思报告、回归报告、实验记录全在 `ConcurrentHashMap`——重启清零、多实例不共享，"考卷资产"与"决策存档"经不起时间考验。
- 生产态：四张表 + `JdbcClient`（签名与各 Store 一致，只换实现）；`ReflectionReport`/`RegressionReport`/`TopologyExperiment` 整体由 `ObjectMapper.writeValueAsString` 序列化为 TEXT 列，读取侧 `readValue` 还原——线格式由 record 结构定义（与 06 篇 §6.1 模板库同一手法）。金标库跨实例共享后，步骤 5 的"重启清零重注册"负担消失；`regression_report` 按次留档后，回归准确率可以画趋势线（"缓慢劣化"才看得见）。
- 需在 pom.xml 添加依赖：

```xml
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-jdbc</artifactId>
</dependency>
<dependency>
    <groupId>org.postgresql</groupId>
    <artifactId>postgresql</artifactId>
    <scope>runtime</scope>
</dependency>
```

- 配套 DDL（金标库示意——其余三张表 `reflection_report` / `regression_report` / `topology_experiment` 同构：业务键主键 + 序列化 TEXT 列 + created_at）：

```sql
CREATE TABLE IF NOT EXISTS golden_task (
    task_id             VARCHAR(64) PRIMARY KEY,
    task                TEXT NOT NULL,
    expected_agent_id   VARCHAR(64) NOT NULL,
    expected_capability VARCHAR(64) NOT NULL,
    reference_answer    TEXT,
    source              VARCHAR(32),
    updated_at          TIMESTAMP DEFAULT NOW()
);
```

### 5.2 指标面 → Prometheus

- 现状：`evaluation.*` 指标只能逐个 curl `/actuator/metrics` 查看；且旁路订阅基于进程内 Sinks——多实例部署时每个实例只看得到自己的事件。
- 生产态：加 Prometheus 注册表，`/actuator/prometheus` 一次暴露全部指标，抓取端聚合后多实例视野自动合一（ADR 002-19 取舍的原话：指标本来就要进 Prometheus，旁路架构不为多实例付额外代价）；台账类（金标/反思/实验）仍必须落 PG（§5.1）才能跨实例——**指标看趋势、台账查明细**的分工不变。
- 需在 pom.xml 添加依赖：

```xml
<dependency>
    <groupId>io.micrometer</groupId>
    <artifactId>micrometer-registry-prometheus</artifactId>
</dependency>
```

- 配套变更：exposure 列表加 `prometheus`；抓取端（Prometheus Server）侧配置：

```yaml
scrape_configs:
  - job_name: demo02
    metrics_path: /actuator/prometheus
    static_configs:
      - targets: ["localhost:8081"]
```

### 5.3 回归闸门 → CI 集成

- 现状：回归靠人手动 `POST /demo02/evaluation/regression`，`blocked=true` 之后靠人自觉不放行。
- 生产态：CI 在合入前对 staging 实例调**同一个端点**，解析 `blocked` 字段非 false 即阻断合入——闸门语义完全不变，只是触发方式从"人记得跑"升级为"流水线必跑"；再加一条 nightly 定时任务防"缓慢劣化"（每次改动都不劣化、半年累计劣化的经典陷阱）。回归历史落 §5.1 的 `regression_report` 表，趋势曲线进代码评审材料。
- 流水线示意（GitHub Actions，生产态蓝图不落地；GitLab/Jenkins 同理）：

```yaml
name: golden-regression-gate
on:
  pull_request:
jobs:
  regression:
    runs-on: ubuntu-latest
    steps:
      - uses: actions/checkout@v4
      - name: 部署 staging 并触发回归（按各团队部署方式实现）
      - name: 读闸门判定，blocked 即失败
        run: |
          result=$(curl -s -X POST http://staging:8081/demo02/evaluation/regression)
          echo "$result"
          if echo "$result" | grep -q '"blocked":true'; then
            echo "::error::金标回归劣化超阈值（blocked=true），阻断合入"
            exit 1
          fi
```


## 6. 验收标准（对照 §2）

| # | 验收项 | 标准 | 落点 |
|---|--------|------|------|
| 1 | 指标面 | `evaluation.task.outcome` / `evaluation.tokens` 在 `/actuator/metrics` 可查且随任务正确计数 | 步骤 3 |
| 2 | Token 效率 | `GET /demo02/evaluation/tokens` 返回任务级台账，TopN 可定位 taskId 与 usageCount | 步骤 3 |
| 3 | 群体反思 | TASK_COMPLETED 后 `[REFLECTION]` 日志 + 台账可查；`?conflictTag=` 检索命中冲突任务 | 步骤 4 |
| 4 | 路由准确率 | 金标考卷首测 `routeAccuracy=1.0`（小样本下 ≥90% 即全命中，[00 §1.2]） | 步骤 5 |
| 5 | 金标回归 | 注入坏考卷 `routeAccuracy=0.8` → `blocked=true`；修正考卷后 `blocked=false`（闸门语义可演练） | 步骤 5 |
| 6 | 拓扑实验 | 4/8/16 三组对照完成、`startedAt` 聚类形态支撑拐点判定；角色增减经灰度切流完成 A/B 分组；结论落 `/demo02/evaluation/experiments` 可按 kind 检索 | 步骤 6-7 |

**冷启动备忘**：学习态全部台账在内存——重启后金标考卷、反思报告、实验记录、模板清零，按对应步骤的 curl 重注册（金标 g-001~003 步骤 1、模板 06 篇步骤 1/2）；生产态 PG（§5.1）后此负担消失。

**人工核对清单**（静态纪律，验收前过一遍，违反任意一条即回改）：

- [ ] 评估类全部在 `service/evaluation/` 单包；执行面只有两处旁路增量（`executeWith` 归因实参、`emit` 双发）——删包即整体下线
- [ ] 无 JUnit / `mvn test`；验证全走 curl / 日志 / actuator 三出口
- [ ] Java 代码零手写 JSON 字符串（报告/考卷/实验全部 record + Jackson；curl 里的字面量不算）
- [ ] 阻塞都有归属：回归的 `evaluate`、反思的 `entity` 调用均在 `boundedElastic`；事件订阅链无任何 block
- [ ] 无 PostgreSQL / Redis / Prometheus 落地代码（§5 全为蓝图，`JdbcClient` 零 import）
- [ ] Micrometer tag 无高基数维度（taskId 只进台账，绝不进指标 tag）
- [ ] `@RestController` 类名以 `Controller` 结尾，端点全带 `/demo02` 前缀


## 7. 痛点回顾与决策沉淀（ADR 002-19）

四问的四条痛点与本篇落点的对账：

| 痛点（§1） | 本篇落点 | 决策归属 |
|-----------|---------|---------|
| 指标缺失，出事故只能翻日志 | 步骤 3 指标面 + Token 台账 | ADR 002-19（旁路采集） |
| 无互评，风格漂移/结论矛盾没人发现 | 步骤 4 群体反思 + 冲突检索 + 裁决回流 | ADR 002-19（旁路订阅 + 金标自持） |
| 无回归，改动上线凭肉眼抽查 | 步骤 5 金标回归闸门 | ADR 002-19（劣化阻断，阈值可配） |
| 拓扑参数不可实验，改并发要改代码 | 步骤 6 参数化 + 步骤 7 三组对照与灰度 A/B | ADR 002-09（并发上限参数化——"参数化"半句在本篇兑现）+ ADR 002-19（实验借 002-14 灰度切流） |

### ADR 002-19：评估面旁路独立——事件总线采集、金标自持、劣化闸门

- **决策**：评估面独立成 `service/evaluation/` 子域，经 `emit()` 双发的全局事件总线旁路订阅（零侵入执行链路）；金标考卷企业自持（真实流量脱敏 + 冲突裁决回流）；路由准确率劣化超阈值即 `blocked=true`（阈值可配）；拓扑实验借 ADR 002-14 的灰度切流做 A/B（本篇定位与步骤 1-7）
- **备选**：A 在 DagEngine 里直接埋点（评估代码侵入执行面，两套演进节奏互相拖累）；B 公开 benchmark 当金标（不覆盖自家任务分布）；C 全量影子流量对照（成本翻倍）
- **取舍理由**：旁路订阅基于进程内 Sinks，多实例部署时指标要经 Micrometer 聚合（本来就要进 Prometheus，无额外代价）；换来评估面可整体下线而不动执行面一行。评估面是 ADR 002-00 管控分离思想在质量维度的复用
- **可回滚**：删 `service/evaluation/` 包 + 两处旁路增量（`executeWith` 归因实参、`emit` 双发），执行面零感知；不注册任何考卷时回归端点返回空考卷阻断（fail-safe），不误伤

> 编号衔接 07 篇（止于 ADR 002-18）；本篇止于 002-19，09 篇补录 002-20。全格式详解与四层依赖图见 [09-ADR架构决策记录](09-ADR架构决策记录.md) §5.11——按 00 篇阅读顺序总览的建议，**读完本篇立即复盘 09 最佳**：刚跑通的五个步骤正是 002-19 每个备选方案被拒理由的实证材料。


## 8. 本篇代码回顾与下一篇

| 文件 | 职责 | 新增/升级 | 步骤 |
|------|------|----------|------|
| `service/evaluation/GoldenTask.java` / `GoldenTaskStore.java` | 金标考卷 + 考卷库（幂等注册，source 回流通道） | 新增 | 1 |
| `service/agent/AgentExecutor.java` | `chatResponse()` 双取 + Token 归因流 + `includeUsage` | 升级 | 2 |
| `service/engine/DagEngine.java`（executeWith） | 归因实参传入执行器 | 升级 | 2 |
| `service/store/TaskStateStore.java` | `EvalEvent` 旁路总线 + `allEvents()` | 升级 | 3 |
| `service/evaluation/TokenLedger.java` | 任务级 Token 台账（TopN 定位） | 新增 | 3 |
| `service/evaluation/CollaborationMetricsCollector.java` | 双流订阅 → Micrometer 指标 + 台账 | 新增 | 3 |
| `service/evaluation/ReflectionReport.java` / `GroupReflectionService.java` / `ReflectionLedger.java` | 群体反思三件套（量表 + 冲突 + 检索） | 新增 | 4 |
| `service/evaluation/GoldenRegressionRunner.java` | 回归闸门（路由 + 相关性双探针，blocked 判定） | 新增 | 5 |
| `service/engine/DagEngine.java` | 并行度参数化（十三参构造器 + dispatch） | 升级 | 6 |
| `service/evaluation/TopologyExperimentStore.java` | 拓扑实验台账（问题/观测/结论） | 新增 | 7 |
| `controller/EvaluationController.java` | 评估面统一出口（金标/台账/反思/回归/实验） | 新增+增量 | 1/3/4/5/7 |
| `application-demo02.yaml` | metrics 暴露 / 回归阈值 / 并行度 | 升级 | 3/5/6 |

本篇把平台从"可运营"推进到"可度量"：采集（步骤 3）→ 反思（步骤 4）→ 回归（步骤 5）→ 实验（步骤 6-7）→ 结论回写执行面配置，评估面全程旁路、可整体下线。至此 [00 §1.2] 的六项量化指标里，路由准确率首次有了实测出口，完成率有了趋势口径——**协作质量从"感觉"变成了"数字"**。

**下一篇** [09-ADR架构决策记录](09-ADR架构决策记录.md) 把 00-08 九篇里散落的全部演进决策（002-00 ~ 002-19 + 补录 002-20）沉淀为一份可检索的决策资产：每条决策的上下文、备选方案、取舍理由与可回滚性——三个月后改造这台平台时，先查"当时为什么这么定"，再动手。
