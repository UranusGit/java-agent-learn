# 03-多 Agent 编排

> **定位**：从单 Agent 跨越到多 Agent 协作——三个专业化 Agent 上线、DAG 数据模型与任务状态仓、LLM 任务拆解器、Agent 间消息总线、DAG 并行编排引擎、SSE 全程事件流、并行加速实测。**本篇组织 = 步骤流**：7 个步骤，每步一小段代码 + `✅ 立即验证`（完整 curl + 预期输出原文 + 一行失败排查，内联在本步）。**抄完一步、跑一步、看到效果，再进下一步**。所有类只在被使用的步骤出现（铁律五零提前）。
>
> **统一形态**（与 [00-需求分析与架构设计 §3.2/§7] 一致）：单一 Spring Boot 工程、包根 `demo.demo02`、启动类 `ApplicationDemo02`、**单应用、端口 8081、单 profile `demo02`**（`application-demo02.yaml`）；包内传统分层 `controller/` + `service/`（`engine/`、`agent/`、`store/` 三个子域包）+ `model/` + `config/`；REST 路由统一前缀 `/demo02/**`。
>
> **读者画像**：已跑通 [02-单Agent工具链](02-单Agent工具链.md)（Agent 已具备工具调用与状态管理），现在要引入第二、第三个 Agent 并让它们协作。
>
> **前置阅读**：[01-最小Demo搭建](01-最小Demo搭建.md)、[02-单Agent工具链](02-单Agent工具链.md)。
>
> **关联教程**：[教程 00-基础与核心/09-多Agent协作](../../教程/00-基础与核心/09-多Agent协作.md)、[教程 04-企业级架构主干/00-管控分离架构](../../教程/04-企业级架构主干/00-管控分离架构.md)、[教程 08-架构师进阶/02-Agent工作流编排](../../教程/08-架构师进阶/02-Agent工作流编排.md)。
>
> **API 真实性**：结构化输出用 `entity(Class)`（`CallResponseSpec.entity(Class<T>)` 真实重载，见 [附录 05-SpringAI2-API基准]）；Jackson 统一 **tools.jackson 3.x**（Boot 4.1 自动装配，`JsonProcessingException` 已删除，未受检异常为 `tools.jackson.core.JacksonException`）；事件流用 reactor `Sinks`；LLM 阻塞调用一律包 `Mono.fromCallable(...).subscribeOn(Schedulers.boundedElastic())`。存储/消息**学习态全内存**（`ConcurrentHashMap` + `Sinks` + 内存收件箱），Redis/PostgreSQL 是生产态蓝图（§7）。

---

## 1. 四问

| 问 | 答 |
|----|----|
| **新增了什么需求** | 注册多个专业化 Agent；Agent 间通过消息总线互通；把自然语言任务由 LLM 拆解为 DAG 并并行执行；全程 SSE 可观察 |
| **影响了哪些模块** | `application-demo02.yaml` 追加两个 Agent 定义；新增 `ResearchAgentTools`、DAG 系模型（`DagDefinition`/`DagNode`/`DagEdge`/`DagPlan` 等）、`TaskStateStore`、`TaskParser`、`MessageBus`、`DagEngine`、`TaskController`、`MessageController`、`OrchestrateController`、`OrchestrateSseController` |
| **架构如何演进** | 从「单 Agent 对话」演进为「编排层（Parser/DagEngine）+ Agent 执行层 + 状态/消息基础设施」：任务 → LLM 拆解为 DAG → 就绪节点并行调度 → 快照与事件全程可查 |
| **上一版痛点是什么** | ① 单 Agent 提示词膨胀、工具过多、选择准确率下降 ② 无法并行，复杂任务串行耗时长 ③ 任务没有全局视图，卡在哪一步看不到 |

### 1.1 与 02 篇的衔接

02 篇结束时你只有一个 `general-assistant`（含工具与会话）。本篇做三件事：**把"一个全能 Agent"拆成"多个专长 Agent"**（各带自己的 system prompt / temperature / 工具集）；**给它们装一条消息总线**（谁领了任务、谁交了结果，流水可查）；**在它们之上放一个编排引擎**（LLM 把大任务拆成 DAG，引擎按依赖关系并行调度）。前两篇的 `AgentRegistry`、`AgentExecutor`、`AgentProperties` 全部复用，零重写。

---

## 2. 目标与量化验收

| # | 目标 | 验收（全部可 curl/看日志） |
|---|------|--------------------------|
| 1 | 多 Agent 注册 | 3 个专业化 Agent 注册进内存注册中心，`GET /demo02/agents` 可列出（步骤 1） |
| 2 | 任务拆解 | 链式任务被 LLM 拆为 3 节点 2 边 DAG，能力标签全部命中已注册 Agent（步骤 3） |
| 3 | 消息总线 | 手动投递消息后收件箱可查 + 控制台 `[MSG]` 日志可 grep（步骤 4）；编排时每节点产出 TASK_ASSIGN/TASK_RESULT 消息（步骤 5） |
| 4 | 编排执行 | 提交即返回 taskId，执行异步进行；任务快照全节点 DONE；SSE 事件序列 `dag_created → node_started/node_completed 成对 → task_completed`（步骤 5/6） |
| 5 | 并行加速 | 两个无依赖翻译节点 `startedAt` 秒级接近，总耗时 ≈ 最长单节点，对比链式任务加速比 ≥ 2x（步骤 7） |

**本篇明确不做**：智能路由评分（步骤 5 只做"按能力取第一个"，策略化在 04 篇）、审批网关与 `BLOCKED` 状态（04 篇）、Redis/PostgreSQL 持久化与断点恢复（§7 生产态升级 + 06 篇）。

---

## 3. 本篇建成的结构总览

代码按步骤逐步出现，**不要提前抄**——树里每个目录都标注了它出现在哪一步、为什么此刻创建（铁律九）：

```
demo.demo02/
├── controller/                          # 对外 REST/SSE 端点（/demo02/**），最薄壳只转发
│   ├── OrchestrateController.java       # 步骤 3 建 v1（拆解闭环）→ 步骤 5 整类替换挂引擎
│   ├── OrchestrateSseController.java    # 步骤 6：SSE 全程事件流
│   ├── TaskController.java              # 步骤 2：任务 DAG 快照查询（状态仓的接口出口）
│   └── MessageController.java           # 步骤 4：消息投递 + 收件箱查询（消息总线的接口出口）
├── service/
│   ├── engine/                          # 编排引擎子域（本篇新建）
│   │   ├── TaskParser.java              # 步骤 3：LLM 任务拆解（entity 结构化输出）
│   │   └── DagEngine.java               # 步骤 5：DAG 并行调度引擎
│   ├── agent/                           # Agent 域子包（01/02 篇已有 AgentRegistry/AgentExecutor 等）
│   │   ├── tool/ResearchAgentTools.java # 步骤 1：研究员工具集（@Tool）
│   │   ├── AgentMessage.java            # 步骤 4：消息协议 record
│   │   ├── MessageType.java             # 步骤 4：消息类型枚举
│   │   └── MessageBus.java              # 步骤 4：进程内消息总线（内存收件箱）
│   └── store/
│       └── TaskStateStore.java          # 步骤 2：DAG 快照 + 事件流（内存版）
├── model/                               # record/enum 数据模型（随用随建）
│   ├── DagDefinition/DagNode/DagEdge    # 步骤 2：DAG 静态结构 + 执行状态
│   ├── NodeStatus/EventType/DagEvent    # 步骤 2：状态机 + 事件载荷
│   └── OrchestrateRequest/DagPlan       # 步骤 3：提交请求 + LLM 拆解契约
└── config/                              # 01 篇已有 AgentProperties/AgentAutoRegistration，本篇零新增
```

---

## 4. 步骤流（抄一步、跑一步）

### 步骤 1：三个专业化 Agent 上线

**三问**：①这一步干什么——把"一个全能 Agent"换成"三个专长 Agent"（通用/研究员/翻译官），每个有自己的 system prompt、temperature 和工具集。②为什么此刻——编排的前提是有多个可调度的执行者；只有一个 Agent 时 DAG 拆解毫无意义。③为什么这么写——Agent 的差异全部收敛在**配置**（`agent.definitions`）而非代码：新增一个 Agent = 加一段 yaml +（可选）一个工具 Bean，Java 代码零改动，这是注册中心+自动注册（01 篇已建）换来的红利。

`src/main/resources/application-demo02.yaml`（在 `agent.definitions` 列表尾部追加两条，`general-assistant` 保持 01 篇原样不动）：

```yaml
    - agent-id: research-agent
      name: 研究员 Agent
      description: 深度分析问题，撰写研究报告，擅长逻辑推理
      system-prompt: |
        你是一个专业研究员。你的职责是深入分析问题，
        搜集信息，撰写结构化的研究报告。
        你的分析要全面、客观、有数据支撑。
      capabilities: [research, analysis, writing]
      tool-bean-names: [researchAgentTools]
      model-config:
        model: deepseek-chat
        temperature: 0.3
        max-tokens: 4096

    - agent-id: translator-agent
      name: 翻译官 Agent
      description: 多语言翻译，保持语义和语气的准确性
      system-prompt: |
        你是一个专业翻译官。你的职责是在不同语言之间准确翻译。
        翻译要忠实原文、表达自然、保留专业术语。
      capabilities: [translation, localization]
      tool-bean-names: []
      model-config:
        model: deepseek-chat
        temperature: 0.2
        max-tokens: 4096
```

不同 Agent 用不同 temperature，这是"专长"的第一层含义：

| Agent | temperature | 理由 |
|-------|-------------|------|
| 通用助手（01 篇已有） | 0.7 | 兼顾灵活性和准确性 |
| 研究员 | 0.3 | 需要严谨，减少发散 |
| 翻译官 | 0.2 | 需要忠实，几乎不需要创造性 |

`demo/demo02/service/agent/tool/ResearchAgentTools.java`（新建）：

**三问**：①干什么——研究员的专属工具：检索行业资讯。②为什么此刻——`research-agent` 的 `tool-bean-names` 引用了 `researchAgentTools`，yaml 写了名字就必须有这个 Bean，否则 02 篇的 `ToolRegistry.resolveTools` 解析为空、研究员退化成纯 LLM。③为什么这么写——`@Tool` 注解 + `@Component`，Bean 名 `researchAgentTools` 与配置里的名字严格一致（Spring 默认 Bean 名 = 类名首字母小写）；02 篇已实现的"按 agent 定义自动绑定工具"机制直接生效，编排引擎不需要为工具写任何代码。

```java
package demo.demo02.service.agent.tool;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

/** 研究员工具集：Bean 名 researchAgentTools 与 agent.definitions 的 tool-bean-names 对应。 */
@Component
public class ResearchAgentTools {

    @Tool(description = "模拟检索最新行业资讯，返回相关文章的标题与摘要")
    public String searchWeb(@ToolParam(description = "检索关键词") String keyword) {
        // 生产替换为真实搜索 API / 向量检索
        return "【资讯】2026 年 Agent 架构趋势：" + keyword
                + " 相关的最新资料显示，多智能体协作与可观测性是核心方向。";
    }
}
```

**✅ 立即验证**：重启应用（01 篇的 `AgentAutoRegistration` 会在启动时把三条定义自动注册进内存注册中心），然后：

```bash
curl -s http://localhost:8081/demo02/agents
```

预期输出（节选，`agentId` 三个全在即 PASS；字段以 01 篇 `AgentDefinition` 为准）：

```
[{"agentId":"general-assistant","name":"通用助手",…},{"agentId":"research-agent","name":"研究员 Agent",…},{"agentId":"translator-agent","name":"翻译官 Agent",…}]
```

#### 失败排查

列表只有 1 个 → yaml 缩进错（`agent.definitions` 的列表项要两格缩进对齐）或 profile 未生效（启动日志端口不是 8081）。

> 「遇到阻塞？→ [教程 00-基础与核心/09-多Agent协作](../../教程/00-基础与核心/09-多Agent协作.md)」

---

### 步骤 2：DAG 数据模型与任务状态仓

**三问**：①干什么——定义编排的通用语言（DAG：节点=子任务、边=依赖）和一个状态仓（记住每个任务拆成了什么样、每个节点跑到哪）。②为什么此刻——后续的拆解器要产出 DAG、引擎要推进状态、接口要查询状态，语言必须先定；状态仓是它们共享的"黑板"。③为什么这么写——模型全部是不可变 record + 枚举（Java 21 record 天然线程安全，状态推进用"整体替换快照"而非原地改字段）；状态仓学习态用 `ConcurrentHashMap` 存快照、`Sinks` 做事件流，**方法签名保持 `Mono/Flux` 响应式**——生产态换 Redis 实现时上层零改动（ADR 002-10）。

先建六个模型文件（每个几行，全部是纯数据）。

`demo/demo02/model/DagDefinition.java`：

```java
package demo.demo02.model;

import java.util.List;
import java.util.Map;

/** DAG 定义：一个编排任务的完整静态结构 + 全局上下文。 */
public record DagDefinition(
        String dagId,
        String taskId,
        List<DagNode> nodes,
        List<DagEdge> edges,
        Map<String, Object> globalContext) {}
```

`demo/demo02/model/DagNode.java`：

```java
package demo.demo02.model;

import java.time.LocalDateTime;

/** DAG 节点：一个子任务及其执行状态；status/result/时间戳由 TaskStateStore 推进。 */
public record DagNode(
        String nodeId,
        String description,
        String requiredCapability,
        NodeStatus status,
        String result,
        String assignedAgentId,
        LocalDateTime startedAt,
        LocalDateTime completedAt) {}
```

> 与 [00-需求分析与架构设计 §5.2] 设计稿的差异：`type`（节点类型）、`config`、`retryCount` 三个字段**本篇没有消费者**（审批类型 04 篇引入、重试 06 篇引入），按铁律五不提前建，届时增量加字段。

`demo/demo02/model/DagEdge.java`：

```java
package demo.demo02.model;

/** DAG 边：前驱 → 后继的依赖（后继要消费前驱的产出）。条件表达式 06 篇条件分支时新增。 */
public record DagEdge(String from, String to) {}
```

`demo/demo02/model/NodeStatus.java`：

```java
package demo.demo02.model;

/** 节点执行状态。BLOCKED（等待人工审批）04 篇随审批网关新增。 */
public enum NodeStatus { PENDING, RUNNING, DONE, FAILED }
```

`demo/demo02/model/DagEvent.java`：

```java
package demo.demo02.model;

/** 编排事件：SSE 事件流与过程日志的统一载荷。 */
public record DagEvent(String dagId, String nodeId, EventType type, String data) {}
```

`demo/demo02/model/EventType.java`：

```java
package demo.demo02.model;

/** 事件类型。SSE 的 event 名 = 枚举名小写（步骤 6）。 */
public enum EventType {
    DAG_CREATED, NODE_STARTED, NODE_COMPLETED, NODE_FAILED, TASK_COMPLETED, TASK_FAILED
}
```

`demo/demo02/service/store/TaskStateStore.java`（新建；一个类分两段连续展示，先抄第一段）：

**三问**：①干什么——编排的"记分牌"：存每个任务的 DAG 快照（谁 PENDING/DONE），并把每次状态变化广播成事件。②为什么此刻——步骤 3 的接口要查快照、步骤 5 的引擎要推进状态、步骤 6 的 SSE 要订事件，它是三方共享的唯一真相源。③为什么这么写——`Mono.fromCallable`/`fromRunnable` 包内存操作：语义上仍是响应式（生产态把方法体换成 Redis 读写，签名不动，ADR 002-10）；快照用不可变 record 整体替换而非原地改字段，无锁竞争。

第一段：快照读写与状态推进。

```java
package demo.demo02.service.store;

import demo.demo02.model.DagDefinition;
import demo.demo02.model.DagEvent;
import demo.demo02.model.DagNode;
import demo.demo02.model.EventType;
import demo.demo02.model.NodeStatus;

import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/** DAG 实时状态仓：学习态=内存快照 + 进程内事件流；生产态=Redis 快照（§7），签名不变。 */
@Service
public class TaskStateStore {

    /** 任务 ID → 当前 DAG 快照（不可变 record 整体替换，无锁竞争）。 */
    private final Map<String, DagDefinition> dagSnapshots = new ConcurrentHashMap<>();

    /** 任务 ID → 事件流（第二段初始化）。 */
    private final Map<String, Sinks.Many<DagEvent>> eventSinks = new ConcurrentHashMap<>();

    /** 首次保存 DAG 快照，并发出 DAG_CREATED 事件。 */
    public Mono<Void> saveDag(DagDefinition dag) {
        return Mono.fromRunnable(() -> {
            dagSnapshots.put(dag.taskId(), dag);
            emit(dag.taskId(), new DagEvent(dag.dagId(), null, EventType.DAG_CREATED,
                    "nodes=" + dag.nodes().size() + ", edges=" + dag.edges().size()));
        });
    }

    /** 读取任务当前快照；不存在返回空 Mono（接口层转 404）。 */
    public Mono<DagDefinition> findDag(String taskId) {
        return Mono.defer(() -> Mono.justOrEmpty(dagSnapshots.get(taskId)));
    }

    /** 节点开始执行：置 RUNNING、记 assignedAgentId 与 startedAt，发 NODE_STARTED。 */
    public Mono<DagDefinition> updateNodeStatus(String taskId, String nodeId,
                                                NodeStatus status, String agentId) {
        return Mono.fromCallable(() -> {
            DagDefinition updated = withNode(dagSnapshots.get(taskId), nodeId,
                    n -> new DagNode(n.nodeId(), n.description(), n.requiredCapability(),
                            status, n.result(), agentId, LocalDateTime.now(), n.completedAt()));
            dagSnapshots.put(taskId, updated);
            emit(taskId, new DagEvent(updated.dagId(), nodeId, EventType.NODE_STARTED, agentId));
            return updated;
        });
    }

    /** 节点出结果：result + 终态 + completedAt，发 NODE_COMPLETED / NODE_FAILED。 */
    public Mono<DagDefinition> updateNodeResult(String taskId, String nodeId,
                                                String result, NodeStatus status) {
        return Mono.fromCallable(() -> {
            DagDefinition updated = withNode(dagSnapshots.get(taskId), nodeId,
                    n -> new DagNode(n.nodeId(), n.description(), n.requiredCapability(),
                            status, result, n.assignedAgentId(), n.startedAt(), LocalDateTime.now()));
            dagSnapshots.put(taskId, updated);
            emit(taskId, new DagEvent(updated.dagId(), nodeId,
                    status == NodeStatus.FAILED ? EventType.NODE_FAILED : EventType.NODE_COMPLETED,
                    result));
            return updated;
        });
    }
```

第二段（同一个类，紧接上文继续抄）：事件流订阅与不可变更新。

```java
    /** SSE 订阅出口（步骤 6 OrchestrateSseController 调用）。 */
    public Flux<DagEvent> subscribeDagEvents(String taskId) {
        return eventSinks.computeIfAbsent(taskId,
                k -> Sinks.many().replay().all()).asFlux();
    }

    private void emit(String taskId, DagEvent event) {
        Sinks.Many<DagEvent> sink = eventSinks.get(taskId);
        if (sink != null) {
            sink.tryEmitNext(event);
        }
    }

    /** 不可变更新：替换一个节点，重建整份快照。 */
    private DagDefinition withNode(DagDefinition dag, String nodeId,
                                   Function<DagNode, DagNode> updater) {
        List<DagNode> nodes = dag.nodes().stream()
                .map(n -> n.nodeId().equals(nodeId) ? updater.apply(n) : n)
                .toList();
        return new DagDefinition(dag.dagId(), dag.taskId(), nodes, dag.edges(), dag.globalContext());
    }
}
```

> 第二段开头的 `subscribeDagEvents` 用了 `Sinks.many().replay().all()`——**晚到的订阅者先收到该任务全部历史事件，再实时跟进**："提交完再开 SSE"不丢事件，断线重连也天然成立（生产态要加缓冲上限，见 §7）。

`demo/demo02/controller/TaskController.java`（新建）：

**三问**：①干什么——状态仓的 HTTP 出口：查任意任务的 DAG 快照。②为什么此刻——步骤 2 的立即验证靠它（curl 一下就知道仓活着）；步骤 3/5 拆解与执行的产物都通过它观察。③为什么这么写——`Mono.justOrEmpty` 空转 `404`，而不是返回 `null` 或 200+空体：**任务不存在是明确的 HTTP 语义**，前端不用猜。

```java
package demo.demo02.controller;

import demo.demo02.model.DagDefinition;
import demo.demo02.service.store.TaskStateStore;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

@RestController
@RequestMapping("/demo02/tasks")
public class TaskController {

    private final TaskStateStore store;

    public TaskController(TaskStateStore store) {
        this.store = store;
    }

    /** 查询任务的 DAG 快照（节点状态/结果/时间戳）；404 = 任务不存在。 */
    @GetMapping("/{taskId}")
    public Mono<ResponseEntity<DagDefinition>> task(@PathVariable String taskId) {
        return store.findDag(taskId)
                .map(ResponseEntity::ok)
                .defaultIfEmpty(ResponseEntity.notFound().build());
    }
}
```

**✅ 立即验证**：编译并重启应用，然后查一个不存在的任务：

```bash
curl -s -o /dev/null -w "%{http_code}\n" http://localhost:8081/demo02/tasks/no-such-task
```

预期输出：

```
404
```

#### 失败排查

500 且日志有 `NoSuchBeanDefinitionException` → `TaskStateStore` 没被扫到（启动类是否在 `demo.demo02` 包根）；404 变 405 → 路径写错（`/demo02/tasks/{taskId}` 是 GET）。

---

### 步骤 3：任务拆解器（LLM → DAG）

**三问**：①干什么——把"帮我调研 X 再写报告再翻译"这句自然语言，交给 LLM 拆成结构化的 DAG（每个子任务带能力标签，子任务间带依赖边）。②为什么此刻——有了多个 Agent（步骤 1）和 DAG 语言（步骤 2），中间缺一个"翻译官"：人只说目标，拆解器产出执行计划。这是编排与执行分离（ADR 002-00）的第一半。③为什么这么写——三个关键决策：(a) LLM 只产出**最小契约** `DagPlan`（节点三字段 + 边两字段），dagId/status/时间戳等元数据由 `enrich` 补齐——让 LLM 编 UUID 或填状态既浪费 token 又不可靠；(b) 结构化输出用 `entity(DagPlan.class)`，Spring AI 的转换器会**自动把 DagPlan 的字段结构注入提示词**，所以 PARSE_PROMPT 里不写任何输出格式示例（代码零手写 JSON，格式说明也不会漂移）；(c) `.call()` 是阻塞调用，必须包 `Mono.fromCallable(...).subscribeOn(Schedulers.boundedElastic())`，否则拆解一次就卡死一个 EventLoop 线程（WebFlux 铁律）。

`demo/demo02/model/OrchestrateRequest.java`（新建）：

```java
package demo.demo02.model;

import java.util.Map;

/** 编排提交请求。本篇形态：task + params；policy/requireApproval 04 篇随审批网关新增字段。 */
public record OrchestrateRequest(String task, Map<String, Object> params) {}
```

`demo/demo02/model/DagPlan.java`（新建）：

```java
package demo.demo02.model;

import java.util.List;

/** LLM 拆解产物最小契约（entity(DagPlan.class) 的目标类型）；元数据由 TaskParser.enrich 补齐。 */
public record DagPlan(List<PlannedNode> nodes, List<PlannedEdge> edges) {

    public record PlannedNode(String nodeId, String description, String requiredCapability) {}

    public record PlannedEdge(String from, String to) {}
}
```

`demo/demo02/service/engine/TaskParser.java`（新建）：

```java
package demo.demo02.service.engine;

import demo.demo02.model.AgentDefinition;
import demo.demo02.model.DagDefinition;
import demo.demo02.model.DagEdge;
import demo.demo02.model.DagNode;
import demo.demo02.model.DagPlan;
import demo.demo02.model.NodeStatus;
import demo.demo02.model.OrchestrateRequest;
import demo.demo02.service.agent.AgentRegistry;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/** LLM 任务拆解器：自然语言 → DagPlan（结构化输出）→ 补齐元数据的 DagDefinition。 */
@Service
public class TaskParser {

    /** 拆解规则。不写输出格式示例——entity(DagPlan.class) 的转换器会自动注入字段结构。 */
    private static final String PARSE_PROMPT = """
            你是一个任务编排规划师。把用户的任务拆解为 2-6 个子任务：
            1. 每个子任务只需要一种能力，requiredCapability 必须从可用能力列表中选择；
            2. 无依赖关系的子任务之间不要加依赖边（它们可以并行执行）；
            3. 有产出物依赖的子任务之间必须加边（后继要用前驱的结果）。

            可用能力列表：{capabilities}
            用户任务：{task}
            """;

    private final ChatClient chatClient;
    private final AgentRegistry agents;

    public TaskParser(ChatClient.Builder chatClientBuilder, AgentRegistry agents) {
        this.chatClient = chatClientBuilder.build();
        this.agents = agents;
    }

    public Mono<DagDefinition> parse(OrchestrateRequest request, String taskId) {
        return agents.findAll()
                .flatMapIterable(AgentDefinition::capabilities)
                .distinct()
                .collectList()
                .flatMap(caps -> Mono.fromCallable(() -> chatClient.prompt()
                                .user(PARSE_PROMPT
                                        .replace("{capabilities}", caps.toString())
                                        .replace("{task}", request.task()))
                                .call()
                                .entity(DagPlan.class))
                        .subscribeOn(Schedulers.boundedElastic()))
                .map(plan -> enrich(plan, taskId, request));
    }

    /** 补齐元数据：dagId、taskId、节点默认 PENDING。 */
    private DagDefinition enrich(DagPlan plan, String taskId, OrchestrateRequest request) {
        List<DagNode> nodes = plan.nodes().stream()
                .map(n -> new DagNode(n.nodeId(), n.description(), n.requiredCapability(),
                        NodeStatus.PENDING, null, null, null, null))
                .toList();
        List<DagEdge> edges = plan.edges() == null
                ? List.<DagEdge>of()
                : plan.edges().stream()
                        .map(e -> new DagEdge(e.from(), e.to()))
                        .toList();
        return new DagDefinition("dag-" + UUID.randomUUID().toString().substring(0, 8),
                taskId, nodes, edges,
                request.params() != null ? request.params() : Map.of());
    }
}
```

> 能力列表从注册中心实时拉取（`agents.findAll()`）再注入提示词——这是防"能力幻觉"的关键：LLM 只能从已注册能力里选，`findByCapability` 才一定命中。

`demo/demo02/controller/OrchestrateController.java`（新建，v1 只拆解不执行）：

**三问**：①干什么——编排入口。②为什么 v1 先不接引擎——把"LLM 拆得对不对"单独验证掉：拆解质量有问题（能力标签幻觉、依赖画错）时，先排除引擎因素再排查；这是"拆解与执行分离"在调试层面的直接好处。③为什么这么写——taskId 由服务端生成 UUID，它是后续 SSE 追踪与快照查询的唯一钥匙。

```java
package demo.demo02.controller;

import demo.demo02.model.OrchestrateRequest;
import demo.demo02.service.engine.TaskParser;
import demo.demo02.service.store.TaskStateStore;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

import java.util.UUID;

@RestController
@RequestMapping("/demo02/orchestrate")
public class OrchestrateController {

    private final TaskParser parser;
    private final TaskStateStore store;

    public OrchestrateController(TaskParser parser, TaskStateStore store) {
        this.parser = parser;
        this.store = store;
    }

    /** 提交响应：taskId 是 SSE 追踪与快照查询的唯一钥匙。 */
    public record TaskResponse(String taskId, String dagId,
                               int nodeCount, int edgeCount, String status) {}

    /** v1（本步）：只拆解并保存快照，不执行——先把"拆得对不对"验证掉。 */
    @PostMapping
    public Mono<ResponseEntity<TaskResponse>> submit(@RequestBody OrchestrateRequest request) {
        String taskId = UUID.randomUUID().toString();
        return parser.parse(request, taskId)
                .flatMap(dag -> store.saveDag(dag).thenReturn(dag))
                .map(dag -> ResponseEntity.ok(new TaskResponse(taskId, dag.dagId(),
                        dag.nodes().size(), dag.edges().size(), "PARSED")));
    }
}
```

**✅ 立即验证**：

```bash
curl -s -X POST http://localhost:8081/demo02/orchestrate \
  -H "Content-Type: application/json" \
  -d '{"task":"帮我调研 AI Agent 框架的发展趋势，写一份中文报告，然后把报告翻译成英文","params":{}}'
```

预期输出（taskId 为 UUID、dagId 为 `dag-`+8 位随机，每次不同；节点数 2-6 之间）：

```
{"taskId":"3f2c8a90-1d4b-4c2e-9f0a-7e5b6a8c9d01","dagId":"dag-7b1e2c3d","nodeCount":3,"edgeCount":2,"status":"PARSED"}
```

用返回的 taskId 查快照（节点应全为 PENDING、能力标签 research/writing/translation、边按依赖串联）：

```bash
curl -s http://localhost:8081/demo02/tasks/3f2c8a90-1d4b-4c2e-9f0a-7e5b6a8c9d01
```

预期输出（节选，`description` 文案因模型而异）：

```
{"dagId":"dag-7b1e2c3d","taskId":"3f2c8a90-…","nodes":[{"nodeId":"node-1","description":"调研 AI Agent 框架的发展趋势","requiredCapability":"research","status":"PENDING","result":null,"assignedAgentId":null,"startedAt":null,"completedAt":null},{"nodeId":"node-2",…},{"nodeId":"node-3",…}],"edges":[{"from":"node-1","to":"node-2"},{"from":"node-2","to":"node-3"}],"globalContext":{}}
```

#### 失败排查

500 且日志提示转换失败 → LLM 输出不符合 DagPlan 结构（确认 PARSE_PROMPT 与 `entity(DagPlan.class)` 原样照抄，格式指令由转换器注入，不要自己在 prompt 里补格式示例）；`requiredCapability` 出现列表外的标签 → `{capabilities}` 替换没生效。

> 「遇到阻塞？→ [教程 00-基础与核心/02-ChatClient与对话模型](../../教程/00-基础与核心/02-ChatClient与对话模型.md)、[附录 05-SpringAI2-API基准]」

---

### 步骤 4：Agent 间消息总线（进程内收件箱）

编排引擎和 Agent 各干各的，谁也不知道对方干到哪——需要一个**消息总线**。三种可选模式对比：

```mermaid
graph TB
    subgraph direct["直接调用（同步）"]
        D1["编排引擎"] -->|方法调用| D2["Agent"]
        D3["简单直接<br/>但编排与执行耦合"]
    end

    subgraph blackboard["共享状态（黑板模式）"]
        S1["Agent A"] -->|写入| S2["共享黑板"]
        S3["Agent B"] -->|读取| S2
        S4["松耦合<br/>但需要锁机制"]
    end

    subgraph bus["消息总线（异步）"]
        M1["发送方"] -->|投递| M2["MessageBus 收件箱"]
        M2 -->|查询| M3["接收方"]
        M4["完全解耦<br/>过程可观察"]
    end

    style direct fill:#ffcdd2
    style blackboard fill:#fff3e0
    style bus fill:#c8e6c9
```

| 决策 | 理由 |
|------|------|
| 解耦 | 发送方不需要知道接收方的存在，由编排引擎决定路由 |
| 可观察 | 每条消息落收件箱 + 打日志，"谁领了活、谁交了活"全程可查 |
| 可演进 | 学习态进程内收件箱；多实例部署时换成 Redis Pub/Sub，收发两端签名不变（§7） |

`demo/demo02/service/agent/AgentMessage.java`（新建）：

**三问**：①干什么——Agent 间通信的标准消息信封。②为什么此刻——下一步的总线与引擎都以它为载荷，先定契约。③为什么这么写——五个字段全部有本篇消费者：`sourceAgentId`/`targetAgentId` 定收发双方、`taskId` 关联编排任务、`type` 区分分派与回执、`payload` 携带子任务描述或结果文本；不设 `messageId`/`timestamp`——请求-响应关联与持久化时间戳是 07 篇（A2A 委托）的需求，届时增量加。

```java
package demo.demo02.service.agent;

/** Agent 间消息信封（学习态最小形态；messageId/timestamp 07 篇按需新增）。 */
public record AgentMessage(
        String sourceAgentId,
        String targetAgentId,
        String taskId,
        MessageType type,
        String payload) {}
```

`demo/demo02/service/agent/MessageType.java`（新建）：

```java
package demo.demo02.service.agent;

/** 消息类型。本篇只保留有两个真实消费者的值，其余随 04/07 篇增量新增。 */
public enum MessageType {
    TASK_ASSIGN,      // 任务分派（编排引擎 → Agent）
    TASK_RESULT       // 任务回执（Agent → 编排引擎）
}
```

`demo/demo02/service/agent/MessageBus.java`（新建）：

**三问**：①干什么——点对点投递：按 `targetAgentId` 把消息投进对应收件箱，并打结构化日志。②为什么此刻——下一步的引擎每执行一个节点都发 TASK_ASSIGN/TASK_RESULT，本步先用管理接口把总线本身验证通。③为什么这么写——收件箱用"容量截断的 Deque"而非无限 List：长任务平台上消息只增不减会吃光内存，留最近 20 条足够"看清过程"；每条消息一行 `[MSG]` 日志，这是本篇验证总线流动的第二个出口（grep 日志）。

```java
package demo.demo02.service.agent;

import lombok.extern.slf4j.Slf4j;

import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;

/** Agent 间消息总线：学习态=进程内存收件箱；生产态=Redis Pub/Sub 跨实例互通（§7）。 */
@Service
@Slf4j
public class MessageBus {

    /** 单个收件箱容量上限：留最近 20 条，防长任务消息堆积。 */
    private static final int INBOX_CAPACITY = 20;

    /** 收件箱：Agent ID → 最近消息（新的在前插入查询结果）。 */
    private final Map<String, Deque<AgentMessage>> inboxes = new ConcurrentHashMap<>();

    /** 点对点投递：进目标收件箱 + 打 [MSG] 日志（验证出口之一）。 */
    public Mono<Void> send(AgentMessage message) {
        return Mono.fromRunnable(() -> {
            Deque<AgentMessage> inbox = inboxes.computeIfAbsent(
                    message.targetAgentId(), k -> new ConcurrentLinkedDeque<>());
            inbox.addLast(message);
            while (inbox.size() > INBOX_CAPACITY) {
                inbox.pollFirst();
            }
            log.info("[MSG] from={} to={} type={} taskId={} payload={}",
                    message.sourceAgentId(), message.targetAgentId(),
                    message.type(), message.taskId(), message.payload());
        });
    }

    /** 查询某 Agent 收件箱（最早的最前），MessageController 的数据出口。 */
    public List<AgentMessage> inboxOf(String agentId) {
        return List.copyOf(inboxes.getOrDefault(agentId, new ConcurrentLinkedDeque<>()));
    }
}
```

`demo/demo02/controller/MessageController.java`（新建）：

**三问**：①干什么——总线的两个 HTTP 出口：手动投一条消息（外部系统触发 Agent 的管理入口，编排引擎也走同一个 `send` 通道）、查某 Agent 的收件箱。②为什么此刻——总线是纯内存组件，没有出口就"看不见"；有了这对端点，步骤 4 立即可验证，步骤 5 引擎发的消息也能回头查。③为什么这么写——`type` 用 `MessageType.valueOf` 反序列化枚举，非法值直接 500 暴露问题（学习态不做宽容处理，错误越早炸越好）。

```java
package demo.demo02.controller;

import demo.demo02.service.agent.AgentMessage;
import demo.demo02.service.agent.MessageBus;
import demo.demo02.service.agent.MessageType;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/demo02/messages")
public class MessageController {

    private final MessageBus bus;

    public MessageController(MessageBus bus) {
        this.bus = bus;
    }

    /** 手动投递请求：type 取 MessageType 枚举名。 */
    public record SendMessageRequest(String sourceAgentId, String targetAgentId,
                                     String type, String payload) {}

    /** 投递消息（外部触发入口；编排引擎走同一 send 通道）。 */
    @PostMapping
    public Mono<Map<String, String>> send(@RequestBody SendMessageRequest req) {
        AgentMessage message = new AgentMessage(req.sourceAgentId(), req.targetAgentId(),
                "manual", MessageType.valueOf(req.type()), req.payload());
        return bus.send(message)
                .thenReturn(Map.of("status", "sent", "to", req.targetAgentId()));
    }

    /** 查询某 Agent 的收件箱。 */
    @GetMapping
    public List<AgentMessage> inbox(@RequestParam String agentId) {
        return bus.inboxOf(agentId);
    }
}
```

**✅ 立即验证**：重启应用后，手动给研究员发一条消息，再查它的收件箱：

```bash
curl -s -X POST http://localhost:8081/demo02/messages \
  -H "Content-Type: application/json" \
  -d '{"sourceAgentId":"human","targetAgentId":"research-agent","type":"TASK_ASSIGN","payload":"手动投递的测试消息"}'
```

预期输出：

```
{"status":"sent","to":"research-agent"}
```

```bash
curl -s "http://localhost:8081/demo02/messages?agentId=research-agent"
```

预期输出：

```
[{"sourceAgentId":"human","targetAgentId":"research-agent","taskId":"manual","type":"TASK_ASSIGN","payload":"手动投递的测试消息"}]
```

同时应用控制台日志出现一行：

```
INFO ... [MSG] from=human to=research-agent type=TASK_ASSIGN taskId=manual payload=手动投递的测试消息
```

#### 失败排查

POST 500 → `type` 不是枚举名（只接受 `TASK_ASSIGN`/`TASK_RESULT`）；GET 空数组 `[]` → 投递与查询的 `agentId` 不一致（收件箱按目标 ID 分桶）。

---

### 步骤 5：DAG 编排引擎（并行调度闭环）

**三问**：①干什么——把拆好的 DAG 真正跑起来：反复找出"所有前驱已 DONE 的 PENDING 节点"，并行执行它们，节点完成后重新调度，直到全部 DONE 或出现 FAILED。②为什么此刻——拆解（步骤 3）与通信（步骤 4）就绪，最后一块拼图是调度；至此"提交 → 拆解 → 并行执行 → 可查询"闭环。③为什么这么写——四个关键点：(a) **事件驱动而非同步拓扑排序**——`schedule` 找就绪节点用 `flatMap(…, MAX_CONCURRENCY)` 并行执行，每个节点完成后的回调里重新调度，引擎不阻塞等待任何 LLM；(b) **claimed 集合防重**——两条并行分支同时完成时，同一下游节点会被两次 `schedule` 看到，`claimed.add()` 的原子性保证它只被认领一次；(c) **路由内联最简版**——按能力取第一个匹配（`findByCapability(...).next()`），评分策略留给 04 篇的 `AgentRouter`；(d) 失败节点置 FAILED 后再调度一次收敛终态（下游永远无法就绪 + 无 RUNNING → TASK_FAILED），避免任务悬挂。

引擎按能力路由前，先给 `AgentRegistry` 补一个按能力检索的方法（01 篇只有 `register`/`findById`/`findAll`——本步才被 DagEngine 消费，所以本步才出现，铁律五）。`demo/demo02/service/agent/AgentRegistry.java` **整类替换**（新增 `findByCapability`，其余不变）：

```java
package demo.demo02.service.agent;

import demo.demo02.model.AgentDefinition;

import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/** Agent 注册中心（内存版）：本步新增 findByCapability——引擎按能力路由的最简查询。 */
@Service
public class AgentRegistry {

    private final Map<String, AgentDefinition> agents = new ConcurrentHashMap<>();

    public void register(AgentDefinition agent) {
        agents.put(agent.agentId(), agent);
    }

    public Optional<AgentDefinition> findById(String agentId) {
        return Optional.ofNullable(agents.get(agentId));
    }

    public List<AgentDefinition> findAll() {
        return List.copyOf(agents.values());
    }

    /** 本步新增：按能力取候选（线性扫描即可，能力索引见 §7 生产态升级）。 */
    public List<AgentDefinition> findByCapability(String capability) {
        return agents.values().stream()
                .filter(a -> a.capabilities().contains(capability))
                .toList();
    }
}
```

> 以你工程里 01/02 篇终态的 `AgentDefinition` 字段名为准——若能力字段不叫 `capabilities()`（或类型不是 `List<String>`），只改 `findByCapability` 内这一行过滤。

`demo/demo02/service/engine/DagEngine.java`（新建；本篇最大的类，分两段连续展示，先抄第一段）：

第一段：类骨架、字段、调度循环与防重认领。

```java
package demo.demo02.service.engine;

import demo.demo02.model.AgentDefinition;
import demo.demo02.exception.AgentNotFoundException;
import demo.demo02.model.DagDefinition;
import demo.demo02.model.DagEvent;
import demo.demo02.model.DagNode;
import demo.demo02.model.EventType;
import demo.demo02.model.NodeStatus;
import demo.demo02.service.agent.AgentExecutor;
import demo.demo02.service.agent.AgentMessage;
import demo.demo02.service.agent.AgentRegistry;
import demo.demo02.service.agent.MessageBus;
import demo.demo02.service.agent.MessageType;
import demo.demo02.service.store.TaskStateStore;

import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/** DAG 执行引擎：找就绪节点 → flatMap 并行执行 → 完成回调重新调度；claimed 防并行重复认领。 */
@Service
public class DagEngine {

    /** 并行节点上限：防同时打爆 DeepSeek API。 */
    private static final int MAX_CONCURRENCY = 10;

    private final AgentRegistry agents;
    private final AgentExecutor executor;
    private final TaskStateStore store;
    private final MessageBus bus;

    /** 已认领节点（taskId:nodeId）：并行分支同时完成时，同一下游只被执行一次。 */
    private final Set<String> claimed = ConcurrentHashMap.newKeySet();

    public DagEngine(AgentRegistry agents, AgentExecutor executor,
                     TaskStateStore store, MessageBus bus) {
        this.agents = agents;
        this.executor = executor;
        this.store = store;
        this.bus = bus;
    }

    /** 执行 DAG：保存初始快照（全节点 PENDING），开始调度。 */
    public Flux<DagEvent> execute(DagDefinition dag) {
        return store.saveDag(dag).thenMany(Flux.defer(() -> schedule(dag)));
    }

    /** 调度一批就绪节点；无就绪且无运行中 → 发任务终态事件。 */
    private Flux<DagEvent> schedule(DagDefinition dag) {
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
                        MAX_CONCURRENCY);
    }

    /** 认领：add 返回 false = 已被其他分支认领，本次跳过。 */
    private Mono<Boolean> tryClaim(DagDefinition dag, DagNode node) {
        return Mono.fromCallable(() -> claimed.add(dag.taskId() + ":" + node.nodeId()));
    }
```

第二段（同一个类，紧接上文继续抄）：单节点执行、结果落账与终态收敛。

```java
    /** 执行单节点：路由 → RUNNING → 发分派消息 → 执行 → 回执 → 重新调度。 */
    private Flux<DagEvent> executeNode(DagDefinition dag, DagNode node) {
        return agents.findByCapability(node.requiredCapability()).next()
                .switchIfEmpty(Mono.error(new AgentNotFoundException(
                        "capability:" + node.requiredCapability())))
                .flatMapMany(agent -> store
                        .updateNodeStatus(dag.taskId(), node.nodeId(),
                                NodeStatus.RUNNING, agent.agentId())
                        .flatMapMany(updated -> bus.send(assign(dag, node, agent))
                                .then(executor.execute(agent, prompt(dag, node), List.of()))
                                .collectList()
                                .flatMapMany(tokens ->
                                        complete(dag, node, agent, String.join("", tokens)))
                                .onErrorResume(ex -> fail(dag, node, ex))));
    }

    /** 节点成功：记结果、发回执消息与 NODE_COMPLETED，然后调度下一批。 */
    private Flux<DagEvent> complete(DagDefinition dag, DagNode node,
                                    AgentDefinition agent, String result) {
        return store.updateNodeResult(dag.taskId(), node.nodeId(), result, NodeStatus.DONE)
                .flatMapMany(updated -> bus.send(
                                new AgentMessage(agent.agentId(), "orchestrator",
                                        dag.taskId(), MessageType.TASK_RESULT, preview(result)))
                        .thenMany(Flux.concat(
                                Flux.just(new DagEvent(dag.dagId(), node.nodeId(),
                                        EventType.NODE_COMPLETED, preview(result))),
                                schedule(updated))));
    }

    /** 节点失败：置 FAILED、发 NODE_FAILED，再调度一次以收敛 TASK_FAILED 终态。 */
    private Flux<DagEvent> fail(DagDefinition dag, DagNode node, Throwable ex) {
        return store.updateNodeResult(dag.taskId(), node.nodeId(),
                        "ERROR: " + ex.getMessage(), NodeStatus.FAILED)
                .flatMapMany(updated -> Flux.concat(
                        Flux.just(new DagEvent(dag.dagId(), node.nodeId(),
                                EventType.NODE_FAILED, ex.getMessage())),
                        schedule(updated)));
    }

    /** 就绪节点：PENDING 且所有前驱 DONE。 */
    private List<DagNode> findReadyNodes(DagDefinition dag) {
        Set<String> done = dag.nodes().stream()
                .filter(n -> n.status() == NodeStatus.DONE)
                .map(DagNode::nodeId)
                .collect(Collectors.toSet());
        return dag.nodes().stream()
                .filter(n -> n.status() == NodeStatus.PENDING)
                .filter(n -> dag.edges().stream()
                        .filter(e -> e.to().equals(n.nodeId()))
                        .allMatch(e -> done.contains(e.from())))
                .toList();
    }

    private String prompt(DagDefinition dag, DagNode node) {
        StringBuilder sb = new StringBuilder();
        sb.append("子任务编号：").append(node.nodeId()).append('\n');
        sb.append("子任务描述：").append(node.description()).append('\n');
        if (dag.globalContext() != null && !dag.globalContext().isEmpty()) {
            sb.append("全局上下文：").append(dag.globalContext()).append('\n');
        }
        sb.append("请直接给出该子任务的结果。");
        return sb.toString();
    }

    private AgentMessage assign(DagDefinition dag, DagNode node, AgentDefinition agent) {
        return new AgentMessage("orchestrator", agent.agentId(),
                dag.taskId(), MessageType.TASK_ASSIGN, node.description());
    }

    private String preview(String result) {
        return result.length() <= 80 ? result : result.substring(0, 80) + "…";
    }

    private boolean allDone(DagDefinition dag) {
        return dag.nodes().stream().allMatch(n -> n.status() == NodeStatus.DONE);
    }

    private boolean anyFailed(DagDefinition dag) {
        return dag.nodes().stream().anyMatch(n -> n.status() == NodeStatus.FAILED);
    }
}
```

> 两点说明：① `tryClaim` 的键是 `taskId:nodeId`——多个任务并存时各自的 `node-1` 互不干扰（LLM 为每个任务独立生成的 nodeId 可能撞名）；② `preview` 只把节点结果截 80 字进事件与消息——完整结果在快照里，SSE 流保持轻量。

`demo/demo02/controller/OrchestrateController.java`（**整类替换**，v2 挂上引擎）：

```java
package demo.demo02.controller;

import demo.demo02.model.EventType;
import demo.demo02.model.OrchestrateRequest;
import demo.demo02.service.engine.DagEngine;
import demo.demo02.service.engine.TaskParser;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

import java.util.UUID;

@RestController
@RequestMapping("/demo02/orchestrate")
public class OrchestrateController {

    private final TaskParser parser;
    private final DagEngine engine;

    public OrchestrateController(TaskParser parser, DagEngine engine) {
        this.parser = parser;
        this.engine = engine;
    }

    /** 提交响应：taskId 是 SSE 追踪与快照查询的唯一钥匙。 */
    public record TaskResponse(String taskId, String dagId,
                               int nodeCount, int edgeCount, String status) {}

    /** v2（本步替换）：拆解后异步执行、立即返回——进度追踪走 /{taskId}/stream（下一步）。 */
    @PostMapping
    public Mono<ResponseEntity<TaskResponse>> submit(@RequestBody OrchestrateRequest request) {
        String taskId = UUID.randomUUID().toString();
        return parser.parse(request, taskId)
                .flatMap(dag -> {
                    engine.execute(dag)
                            .takeUntil(e -> e.type() == EventType.TASK_COMPLETED
                                    || e.type() == EventType.TASK_FAILED)
                            .subscribe();   // 异步执行：终态事件后 takeUntil 自然结束订阅
                    return Mono.just(new TaskResponse(taskId, dag.dagId(),
                            dag.nodes().size(), dag.edges().size(), "ACCEPTED"));
                })
                .map(ResponseEntity::ok);
    }
}
```

> **为什么从 v1 的"同步返回拆解结果"改成"提交即返回"**：同步语义下 POST 要阻塞到任务终态，taskId 才回到客户端——而 SSE 追踪需要先有 taskId 才能开流，"先开流再提交"就变成了死锁。提交与追踪分离（提交秒回、进度走 SSE）是生产编排平台的标准形态，也让下一步的验证序列真正可操作。

**✅ 立即验证**：重启应用，提交一个链式任务并记住返回的 taskId：

```bash
curl -s -X POST http://localhost:8081/demo02/orchestrate \
  -H "Content-Type: application/json" \
  -d '{"task":"帮我调研 AI Agent 框架的发展趋势，写一份中文报告，然后把报告翻译成英文","params":{}}'
```

预期输出（status 从 v1 的 PARSED 变为 ACCEPTED，且**立即返回**不等执行完）：

```
{"taskId":"8a4d2e11-6f3c-4b7a-8d29-5c1e0f9a2b34","dagId":"dag-2f8a1c6e","nodeCount":3,"edgeCount":2,"status":"ACCEPTED"}
```

等约 20-40 秒（3 个节点逐个执行）后查快照：

```bash
curl -s http://localhost:8081/demo02/tasks/8a4d2e11-6f3c-4b7a-8d29-5c1e0f9a2b34
```

预期输出（节选）：三个节点全 `"status":"DONE"`，`assignedAgentId` 分别为 `research-agent`/`research-agent`/`translator-agent`（按能力路由），`startedAt`/`completedAt` 有值，`result` 是模型产出文本：

```
{"dagId":"dag-2f8a1c6e",…,"nodes":[{"nodeId":"node-1","description":"调研…","requiredCapability":"research","status":"DONE","result":"2026 年 AI Agent 框架呈现三大趋势…","assignedAgentId":"research-agent","startedAt":"2026-09-06T10:00:01.234","completedAt":"2026-09-06T10:00:09.567"},{…},{"nodeId":"node-3",…,"assignedAgentId":"translator-agent",…}]}
```

再 grep 消息日志（编排引擎发的 TASK_ASSIGN/TASK_RESULT 全在）：

```bash
# 应用控制台日志：
# 预期出现 6 行（3 节点 × 分派+回执），形态如下：
# [MSG] from=orchestrator to=research-agent type=TASK_ASSIGN taskId=8a4d2e11-… payload=调研…
# [MSG] from=research-agent to=orchestrator type=TASK_RESULT taskId=8a4d2e11-… payload=2026 年 AI Agent…
```

#### 失败排查

快照节点一直 PENDING/RUNNING → 日志找异常（多半是 `AgentNotFoundException`：LLM 给的能力标签没命中任何 Agent——回查步骤 3 的能力列表注入）；POST 卡住不返回 → `subscribe()` 前的链路被改成了阻塞调用（确认拆解在 TaskParser 的 `boundedElastic` 上）。

一次提交的完整旅程（各组件协作全景）：

```mermaid
sequenceDiagram
    participant U as 用户
    participant C as OrchestrateController
    participant TP as TaskParser
    participant DE as DagEngine
    participant AR as AgentRegistry
    participant MB as MessageBus
    participant AE as AgentExecutor
    participant SS as TaskStateStore

    U->>C: POST /demo02/orchestrate（立即返回 taskId）
    C->>TP: parse(task)
    TP->>TP: LLM 拆解（entity(DagPlan)）
    TP-->>C: DagDefinition
    C->>DE: execute(dag)（异步订阅）
    DE->>SS: saveDag → dag_created

    rect rgb(255, 243, 224)
        Note over DE,AE: 每个就绪节点（flatMap 并行，上限 10）
        DE->>AR: findByCapability(capability)
        AR-->>DE: 匹配的 Agent
        DE->>MB: send(TASK_ASSIGN)
        DE->>AE: execute(agent, prompt)
        AE-->>DE: 结果文本
        DE->>MB: send(TASK_RESULT)
        DE->>SS: updateNodeStatus / updateNodeResult
        DE->>DE: 完成回调 → schedule(下一批就绪节点)
    end

    DE->>SS: 全部 DONE → TASK_COMPLETED
    U->>C: GET /demo02/orchestrate/{taskId}/stream
    C-->>U: dag_created → node_started/node_completed 成对 → task_completed
```

> 「遇到阻塞？→ [教程 08-架构师进阶/02-Agent工作流编排](../../教程/08-架构师进阶/02-Agent工作流编排.md)、[教程 08-架构师进阶/08-响应式错误处理](../../教程/08-架构师进阶/08-响应式错误处理.md)」

---

### 步骤 6：SSE 全程事件流

**三问**：①干什么——给编排任务接一个"直播镜头"：每个节点启动/完成、任务终态，实时推给前端。②为什么此刻——步骤 5 闭了执行环，但用户只能靠轮询快照看进度；多 Agent 协作最需要过程可见（哪个 Agent 在干活、干到哪、谁失败）。③为什么这么写——控制器与 00 篇 §5.3 设计稿逐字一致（`event` 名 = 事件类型小写、`data` = `DagEvent` 序列化）；事件流用步骤 2 的 `replay().all()` 语义，**任何时刻连上都从 `dag_created` 开始回放**，前端刷新页面/断线重连不丢事件。

`demo/demo02/controller/OrchestrateSseController.java`（新建）：

```java
package demo.demo02.controller;

import demo.demo02.model.DagEvent;
import demo.demo02.service.store.TaskStateStore;

import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

@RestController
public class OrchestrateSseController {

    private final TaskStateStore stateStore;
    private final ObjectMapper objectMapper;

    public OrchestrateSseController(TaskStateStore stateStore, ObjectMapper objectMapper) {
        this.stateStore = stateStore;
        this.objectMapper = objectMapper;
    }

    /** SSE 全程追踪：event 名 = 事件类型小写；data = DagEvent 序列化。 */
    @GetMapping(value = "/demo02/orchestrate/{taskId}/stream",
                produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<String>> streamTask(@PathVariable String taskId) {
        return stateStore.subscribeDagEvents(taskId)
                .map(event -> ServerSentEvent.<String>builder()
                        .event(event.type().name().toLowerCase())
                        .data(toJson(event))
                        .build());
    }

    private String toJson(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (JacksonException e) {   // Jackson 3：未受检异常（JsonProcessingException 已删除）
            throw new IllegalStateException("事件序列化失败", e);
        }
    }
}
```

**✅ 立即验证**：提交一个新任务拿到 taskId 后（执行还在进行时）开流——因为 replay 语义，连早已经跑完的任务也能看到全程：

```bash
curl -N http://localhost:8081/demo02/orchestrate/8a4d2e11-6f3c-4b7a-8d29-5c1e0f9a2b34/stream
```

预期输出（事件序列；`data` 里 `nodeId` 为 `null` 的是任务级事件，`result` 文案因模型而异）：

```
event:dag_created
data:{"dagId":"dag-2f8a1c6e","nodeId":null,"type":"DAG_CREATED","data":"nodes=3, edges=2"}

event:node_started
data:{"dagId":"dag-2f8a1c6e","nodeId":"node-1","type":"NODE_STARTED","data":"research-agent"}

event:node_completed
data:{"dagId":"dag-2f8a1c6e","nodeId":"node-1","type":"NODE_COMPLETED","data":"2026 年 AI Agent 框架呈现三大趋势：多智能体协作成为主流范式…"}

event:node_started
data:{"dagId":"dag-2f8a1c6e","nodeId":"node-2","type":"NODE_STARTED","data":"research-agent"}

event:node_completed
data:{"dagId":"dag-2f8a1c6e","nodeId":"node-2","type":"NODE_COMPLETED","data":"《AI Agent 框架发展报告》第一章…"}

event:node_started
data:{"dagId":"dag-2f8a1c6e","nodeId":"node-3","type":"NODE_STARTED","data":"translator-agent"}

event:node_completed
data:{"dagId":"dag-2f8a1c6e","nodeId":"node-3","type":"NODE_COMPLETED","data":"AI Agent Framework Development Report, Chapter 1…"}

event:task_completed
data:{"dagId":"dag-2f8a1c6e","nodeId":null,"type":"TASK_COMPLETED","data":"all nodes done"}
```

#### 失败排查

连上无输出 → taskId 打错（先 GET /demo02/tasks/{taskId} 确认存在）；事件只有 dag_created 后挂住 → 任务没在执行（重新提交一次再开流）。

> 「遇到阻塞？→ [教程 02-SpringAI核心机制/06-SSE流式通信](../../教程/02-SpringAI核心机制/06-SSE流式通信.md)、[教程 01-WebFlux与响应式编程/03-Sinks详解](../../教程/01-WebFlux与响应式编程/03-Sinks详解.md)」

---

### 步骤 7：并行加速实测（量化验收）

**三问**：①干什么——用一对对照任务实测并行收益：任务 A（两个独立翻译节点，无依赖）vs 任务 B（三节点纯链式）。②为什么此刻——并行调度是本篇的核心卖点，必须量化验证而不是口头宣称。③为什么这么看——加速比只取决于 DAG 结构：无依赖节点才会并行，纯链式永远串行；所以拆解器规则 2（"无依赖不加边"）直接决定系统吞吐。

对照实验的两个任务：

```bash
# 任务 A：可并行（两个独立翻译子任务）
curl -s -X POST http://localhost:8081/demo02/orchestrate \
  -H "Content-Type: application/json" \
  -d '{"task":"把这句话分别翻译成英文和日文，各出一份：Spring AI 2.0 让 Java 工程师也能构建生产级多 Agent 系统","params":{}}'
# 记下返回的 taskIdA

# 任务 B：纯链式（调研 → 写报告 → 翻译，同步骤 5 的任务）
curl -s -X POST http://localhost:8081/demo02/orchestrate \
  -H "Content-Type: application/json" \
  -d '{"task":"帮我调研 AI Agent 框架的发展趋势，写一份中文报告，然后把报告翻译成英文","params":{}}'
# 记下返回的 taskIdB
```

两个任务完成后，对比快照里的时间戳：

```bash
curl -s http://localhost:8081/demo02/tasks/<taskIdA>
curl -s http://localhost:8081/demo02/tasks/<taskIdB>
```

预期判据（PASS 判据）：

| # | 判据 | 说明 |
|---|------|------|
| 1 | 任务 A 拆出 2 个 `requiredCapability` 均为 `translation` 的节点且**无边**（若拆成 1 个节点，在任务描述里更强调"分别/各出一份"后重试） | 拆解规则 2 生效 |
| 2 | 任务 A 两个节点的 `startedAt` 时间差在秒级内 | `flatMap` 并行生效；串行则差一个节点的执行时长 |
| 3 | 任务 A 总耗时（首 startedAt → 末 completedAt）≈ 单节点时长 | 并行收益兑现 |
| 4 | 任务 B 总耗时 ≈ 三节点之和（约 20-40 秒），且明显长于任务 A | 链式无并行，作对照组 |
| 5 | A 的耗时 / B 的耗时换算到同节点数后加速比 ≥ 2x | §2 验收 #5 |

执行时间线的理想形态（示意，时间因模型响应而异）：

```mermaid
timeline
    title 任务 A 执行时间线（两个翻译节点并行）
    t0 : node-1 英译启动 与 node-2 日译启动（同时）
    t6s : node-1 英译完成
    t8s : node-2 日译完成 → task_completed（总耗时 ≈ 最长单节点）
```

> 「遇到阻塞？→ [教程 01-WebFlux与响应式编程/06-线程模型与调度器](../../教程/01-WebFlux与响应式编程/06-线程模型与调度器.md)」

---

## 5. 验收标准（对照 §2）

| # | 验收项 | 标准 | 落点 |
|---|--------|------|------|
| 1 | 多 Agent 注册 | `/demo02/agents` 列出 3 个 Agent，temperature 与 yaml 一致（0.7/0.3/0.2） | 步骤 1 |
| 2 | 任务拆解 | 链式任务拆出 3 节点 2 边，能力标签全部命中已注册 Agent | 步骤 3 |
| 3 | 消息总线 | 手动投递后收件箱可查；编排任务产出 3 节点 × 2 条 = 6 行 `[MSG]` 日志 | 步骤 4/5 |
| 4 | 编排执行 | 提交秒回 ACCEPTED；快照全节点 DONE；SSE 事件序列 `dag_created → node_* 成对 → task_completed` | 步骤 5/6 |
| 5 | 并行加速 | 两个无依赖节点 startedAt 秒级接近，对比链式任务加速比 ≥ 2x | 步骤 7 |
| 6 | 部署形态 | 单 jar 单进程、8081、单 profile `demo02`、学习态零外部中间件 | 全篇 |

**全篇回归序列**（冷启动后按序执行，全部 PASS 即收口）：`GET /demo02/agents`（3 Agent）→ 步骤 4 手动消息收发 → 提交链式任务 → `GET /demo02/tasks/{taskId}` 全 DONE → SSE 回放全程事件 → 步骤 7 并行对照。

---

## 6. 已知边界（学习态的诚实清单）

跑通之后你会撞到这些边界——它们不是 bug，是学习态刻意的简化，也是 04/06/07 篇与 §7 生产态的演进入口：

1. **注册中心按能力检索是线性扫描**——`findByCapability` 遍历全部 Agent。3 个 Agent 无感；30 个、300 个时需要能力索引（§7 生产态升级 1）。
2. **路由是"取第一个匹配"**——两个 Agent 具备同一能力时永远命中先注册者，不看负载与历史成功率（04 篇 `AgentRouter` 策略化）。
3. **事件流按任务常驻内存**——`eventSinks` 每任务一个 replay Sink，事件不清理会缓慢膨胀；演示量级无感，长期运行需过期清理（§7 生产态升级 3）。
4. **无重试**——节点失败直接 FAILED 收敛 `TASK_FAILED`，`maxRetries` 等策略字段都还没进模型（06 篇重试与降级、[教程 08-架构师进阶/06-长任务持久化与中断恢复](../../教程/08-架构师进阶/06-长任务持久化与中断恢复.md)）。
5. **重启即失忆**——快照/收件箱全在内存，进程重启后任务与消息清零（§7 生产态升级 3）。
6. **拆解结果有随机性**——同一任务两次拆解的节点数/描述可能不同（LLM 特性）；生产要用金标回归闸门钉住拆解质量（[教程 08-架构师进阶/03-自我反思与Agent评估](../../教程/08-架构师进阶/03-自我反思与Agent评估.md)）。

---

## 7. 生产态升级（本篇零落地，全部标注依赖）

学习态用内存换来了"先跑通编排语义"；生产态按下面四条逐个换件，**每一处方法签名都不变，只换实现**——这就是步骤 2/4 的 store/bus 全部用响应式签名的原因。

### 7.1 注册中心 → Redis 能力索引（ADR 002-07）

- 现状：`findByCapability` 线性扫描内存 List。
- 生产态：Agent 本体存 `agent:def:{agentId}`（JSON），每个能力标签一个 Redis Set `agent:cap:{capability}` 收纳具备该能力的 Agent ID——路由 O(1) 取候选，且天然支持跨实例发现。
- 需在 pom.xml 添加依赖：

```xml
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-data-redis-reactive</artifactId>
</dependency>
```

- 实现要点：`RedisAgentRegistry` 与内存版实现同一套方法签名，`register` = 写本体 Key + 逐能力 `SADD`；`findByCapability` = `SMEMBERS` 后逐 ID 读本体；大 Key 量下用 `SCAN` 替代 `KEYS`（`KEYS` 阻塞 Redis）。概念代码，真实落地在 04 篇路由改造时一并给出。

### 7.2 消息总线 → Redis Pub/Sub（ADR 002-08）

- 现状：进程内收件箱，单实例有效；多实例部署时 Agent A 在实例 1、编排引擎在实例 2，消息不通。
- 生产态：`send` 同时 `ReactiveRedisTemplate.convertAndSend("agent:msg:" + targetAgentId, json)`；每实例启动时 `listenToChannel(...)` 订阅本实例 Agent 的频道，收到后投进本地收件箱。消息体经 Jackson 序列化（`AgentMessage` 是 record，线格式由序列化产出，不手写 JSON 字符串）。

### 7.3 状态持久化与断点恢复（ADR 002-10）

- 现状：快照在 `ConcurrentHashMap`，重启即失忆（§6 边界 5）。
- 生产态双层：**Redis 快照**（`dag:def:{taskId}`，编排热路径读写）+ **PostgreSQL 审计行**（`orchestration_task`/`dag_node` 两张表，任务与节点逐行落库，用于审计合规与全量重建）。恢复路径：启动时查"未完成任务" → 从 Redis 快照读回 DAG → 重新 `execute`（快照中已 DONE 的节点不重跑）。全量可靠恢复（从节点行重建 DAG）见 [教程 08-架构师进阶/06-长任务持久化与中断恢复](../../教程/08-架构师进阶/06-长任务持久化与中断恢复.md)。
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

### 7.4 重试与降级（ADR 002-09 的代价面）

- 现状：节点失败直接 `TASK_FAILED` 收敛，无重试（§6 边界 4）。
- 生产态：`DagNode` 增量加 `retryCount` 字段，`fail` 里按策略重试（指数退避）；重试耗尽走降级（换 Agent/换模型/跳过节点）。工具与节点必须幂等——重试不能产生重复副作用（00 篇 §8.2）。完整实现随 06 篇 Saga/断点续跑落地。

---

## 8. ADR 演进决策

### ADR 002-07：Agent 发现学习态用线性扫描，生产态升级 Redis 能力索引
- **决策**：学习态 `findByCapability` 直接遍历内存注册表；生产态 `agent:def:{agentId}` 本体 + `agent:cap:{capability}` Set 索引，路由 O(1) 取候选
- **取舍理由**：3 个 Agent 的扫描成本可忽略，先验证编排语义；读多写少的编排场景下，"写侧多一次 Set 写入"换"读侧 O(1)"只在 Agent 规模上来后才划算——不过早引入分布式组件（ADR 002-02 学习态口径）

### ADR 002-08：Agent 间通信学习态用进程内收件箱 + 结构化日志，弃直接调用与黑板模式
- **决策**：`MessageBus` 按 `targetAgentId` 分桶收件箱（容量截断）+ 每消息一行 `[MSG]` 日志；编排引擎与 Agent 间全部消息经总线，过程可查询
- **取舍理由**：直接调用使编排与执行紧耦合、黑板模式需要锁；进程内收件箱零网络开销且接口出口（GET /demo02/messages）+ 日志出口双验证；多实例时换 Redis Pub/Sub 只动实现不动签名

### ADR 002-09：DAG 引擎用「响应式事件驱动」而非「同步拓扑排序」
- **决策**：`findReadyNodes` 找就绪节点 → `flatMap(…, MAX_CONCURRENCY)` 并行执行 → 节点完成回调里重新调度；`claimed` 原子认领防并行分支重复执行同一节点；失败置 FAILED 后再调度一次以收敛 `TASK_FAILED`
- **取舍理由**：同步拓扑排序要阻塞等待节点完成，一个线程只能盯一个任务；响应式引擎不阻塞，可同时管理大量任务。代价是调试复杂度上升（[教程 08-架构师进阶/08-响应式错误处理](../../教程/08-架构师进阶/08-响应式错误处理.md)）

### ADR 002-10：编排提交与进度追踪分离——提交即返回 taskId，进度走 replay 事件流
- **决策**：POST 秒回 ACCEPTED、引擎异步执行；SSE 端点订阅 `Sinks.many().replay().all()` 事件流，晚到的订阅者先收到全部历史事件再实时跟进
- **取舍理由**：同步阻塞语义下"先开流再提交"是死锁（taskId 在提交前不可知）；分离后前端随时连上不丢事件、断线重连天然成立。代价是 replay Sink 按任务常驻内存，生产态要加过期清理（§7.3）

> 编号衔接 02 篇（止于 ADR 002-06）；04 篇起 ADR 002-11 继续。

---

## 9. 本篇代码回顾与下一篇

| 文件 | 职责 | 新增/升级 | 步骤 |
|------|------|----------|------|
| `application-demo02.yaml` | 追加 research/translator 两个 Agent 定义 | 升级 | 1 |
| `service/agent/tool/ResearchAgentTools.java` | 研究员工具（`@Tool searchWeb`） | 新增 | 1 |
| `model/DagDefinition` / `DagNode` / `DagEdge` | DAG 静态结构与执行状态 | 新增 | 2 |
| `model/NodeStatus` / `EventType` / `DagEvent` | 状态机 + 事件载荷 | 新增 | 2 |
| `service/store/TaskStateStore.java` | 内存快照 + replay 事件流 | 新增 | 2 |
| `controller/TaskController.java` | 任务快照查询（404 语义） | 新增 | 2 |
| `model/OrchestrateRequest` / `DagPlan` | 提交请求 + LLM 拆解契约 | 新增 | 3 |
| `service/engine/TaskParser.java` | LLM 拆解（`entity(DagPlan.class)` + `boundedElastic`） | 新增 | 3 |
| `controller/OrchestrateController.java` | 编排入口（v1 拆解 → v2 挂引擎） | 新增 | 3/5 |
| `service/agent/AgentMessage` / `MessageType` / `MessageBus.java` | 消息协议 + 进程内收件箱总线 | 新增 | 4 |
| `controller/MessageController.java` | 消息投递 + 收件箱查询 | 新增 | 4 |
| `service/engine/DagEngine.java` | DAG 并行调度引擎（claimed 防重） | 新增 | 5 |
| `controller/OrchestrateSseController.java` | SSE 全程事件流 | 新增 | 6 |

下一篇 [04-任务委派与路由](04-任务委派与路由.md) 将把"按能力取第一个"升级为策略化智能路由（评分/负载/历史成功率），并引入 Human-in-the-Loop 审批网关（`NodeType.APPROVAL` + `NodeStatus.BLOCKED` + `/demo02/tasks/{id}/approve`）。

