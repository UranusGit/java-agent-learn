# 项目 02：多 Agent 协作平台 — 06-DAG 工作流编排深化：模板版本化 + 条件/循环/子图 + Saga 补偿 + 断点续跑

> **定位**：在 03/04 篇的 DAG 引擎之上补齐四个生产级缺口——**工作流定义版本化与灰度**（同样的任务两次拆解结果不同 → 模板化）、**条件分支 / 有界循环 / 子图嵌套**（`DagEdge.condition` 一直定义了但引擎从不读取）、**失败重试与 Saga 补偿**（失败一刀切 FAILED、无回滚）、**断点续跑**（任务中断后只能整任务重跑）。读完这篇，你的 DAG 引擎具备"发布可复现、失败可回滚、中断可续跑"三个生产特征。**本篇组织 = 步骤流**：8 个步骤，每步一小段代码（每块 ≤50 行）+ `✅ 立即验证`（完整 curl + 预期输出原文 + 一行失败排查，内联本步）。**抄完一步、跑一步、看到效果，再进下一步**。所有类只在被使用的步骤出现（铁律五零提前）。
>
> **统一形态**（与 [00-需求分析与架构设计 §3.2/§7] 一致）：单一 Spring Boot 工程、包根 `demo.demo02`、启动类 `ApplicationDemo02`、**单应用、端口 8081、单 profile `demo02`**（`application-demo02.yaml`）；包内传统分层 `controller/` + `service/`（`engine/`、`agent/`、`store/` 三个子域包）+ `model/` + `config/`；REST 路由统一前缀 `/demo02/**`；Jackson 统一 **tools.jackson 3.x**。
>
> **读者画像**：已跑通 [04-任务委派与路由](04-任务委派与路由.md)（评分路由 + 委派 + 审批闭环正常），要把编排引擎从"能跑"升级到"可运营"的开发者。
>
> **前置阅读**：[03-多Agent编排](03-多Agent编排.md)、[04-任务委派与路由](04-任务委派与路由.md)、[05-核心代码讲解](05-核心代码讲解.md)（DagEngine/TaskStateStore 全貌复盘）。
>
> **关联教程**：[教程 08-架构师进阶/02-Agent工作流编排](../../教程/08-架构师进阶/02-Agent工作流编排.md)、[教程 08-架构师进阶/06-长任务持久化与中断恢复](../../教程/08-架构师进阶/06-长任务持久化与中断恢复.md)、[教程 08-架构师进阶/08-响应式错误处理](../../教程/08-架构师进阶/08-响应式错误处理.md)、[教程 04-企业级架构主干/09-灰度发布与版本管理](../../教程/04-企业级架构主干/09-灰度发布与版本管理.md)。
>
> **API 真实性**：本篇新增 API 面已全部对本地 jar `javap` 实证（仓库 `/Volumes/data/software/maven/repository`，基准 [附录 05-SpringAI2-API基准]）：SpEL 三件套 `SpelExpressionParser.parseExpression(String)` / `Expression.getValue(EvaluationContext, Class<T>)` / `StandardEvaluationContext.setVariable(String, Object)`（spring-expression，经 spring-context 传递依赖，**零新依赖**）；Reactor 重试三件套 `reactor.util.retry.Retry.backoff(long, Duration)` / `RetryBackoffSpec.filter(Predicate)` / `onRetryExhaustedThrow(BiFunction)` 与 `Retry.RetryExhaustedException`（reactor-core 3.5.20）；`reactor.core.Disposable#dispose()`（引擎订阅句柄）。Spring AI 侧仅复用已实证的 `ChatClient...call().content()`。Jackson 统一 **tools.jackson 3.x**（`tools.jackson.databind.ObjectMapper`，异常为未受检的 `JacksonException`）。

---

## 1. 四问

| 问 | 答 |
|----|----|
| **新增了什么需求** | ① 同类任务复现：发布报告每周都跑，不能每次让 LLM 即兴拆解；② 条件分支/循环/子图：巡检场景"看结果决定走哪条路、不达标重来"无法表达；③ 失败回滚：写报告+发通知的节点失败后，前面的写操作要有补偿；④ 中断续跑：任务被打断后从断点继续，不重跑已完成节点 |
| **影响了哪些模块** | `TaskParser`（模板匹配优先 + 灰度切流）、`DagEngine`（条件求值/循环护栏/子图递归/重试/补偿/中断续跑）、`TaskStateStore`（+`config` 透传、循环重置、SKIPPED/COMPENSATED 置位）、`TaskController`（+abort/resume）、`OrchestrateController`（改走引擎 run 入口）；新增 `WorkflowTemplate`/`DagBlueprint`/`TemplateMatch`、`WorkflowTemplateStore`、`WorkflowTemplateController`、`BlueprintInflater`、`ConditionEvaluator`、`SagaCoordinator`、`CompensationAction` 及两实现、`SideEffectStore`、`CompensationController`、`TaskRecoveryService`、`ConditionDebugController`；`NodeStatus`/`NodeType`/`EventType`/`DagNode`/`DagEdge` 枚举与字段扩展 |
| **架构如何演进** | 编排从「每次即兴生成」演进为「模板库 + 即兴兜底」双轨；节点生命周期从五态扩展为含 `SKIPPED`/`COMPENSATED` 的七态状态机；失败语义从"终态 FAILED"演进为"瞬时重试 → 永久补偿 → 不可补偿告警"三级；任务生命周期获得 abort/resume 两个显式控制点 |
| **上一版痛点是什么** | ① 同一任务两次提交拆出的 DAG 不同（节点数/顺序漂移），无法做回归对比；② `DagEdge` 的条件字段（00 篇 §5.2 设计稿）与 03 篇实现不一致，条件分支形同虚设；③ 04 篇 `fail` 直接置 FAILED，失败无重试无回滚；④ 任务中断（订阅消失）后无从恢复，已完成节点的工作白白重跑（LLM Token 白花） |

### 1.1 与 04 篇的衔接

04 篇结束时：五维评分路由 + 委派工具 + 审批网关全部闭环，`DagEngine` 已是 v3（审批分流），`TaskStateStore` 内存快照 + Sinks 事件流，`ApprovalGateway` 挂起等人工决策。04 篇「已知边界」第 4 条留了一个承诺：*审批单与 BLOCKED 节点在内存里，中断后成孤儿——06 篇断点续跑会重建挂起语义*。本篇步骤 7 兑现它。同时 03/04 篇两处注释（`DagEdge` 条件字段 06 篇新增、节点 `config` 06 篇引入）也在本篇兑现。前三篇的 `AgentRegistry`、`AgentExecutor`、`AgentRouter`、`MessageBus`、记分牌全部复用，只做增量演化。

**本篇学习态口径**（与 ADR 002-02 一致，生产态蓝图见 §6）：模板库、循环轮次、Saga 补偿记录、副作用登记、任务快照**全部进程内内存实现**——验证全部走 curl / 日志 / actuator 三出口；Redis/PostgreSQL 只出现在 §6 蓝图小节并标注依赖。

---

## 2. 目标与量化验收

| # | 目标 | 验收（全部可 curl / 看日志 / 查 actuator） |
|---|------|------------------------------------------|
| 1 | 工作流版本化 | "发布报告"模板注册后，同类任务 10/10 命中模板，拆解结果与模板逐节点一致；LLM 即兴路径仅兜底（→ 步骤 2） |
| 2 | 模板灰度 | CANARY 版本按 `taskId` 哈希切流约 20%，快照 `globalContext.templateVersion` 可分组对照（→ 步骤 2） |
| 3 | 条件分支 | 提交参数驱动分支：`risk=low` 时扩容分支节点 `SKIPPED`，`risk=high` 时归档分支 `SKIPPED`，无悬挂（→ 步骤 3） |
| 4 | 有界循环 | 质检恒 FAIL 时循环恰跑满 3 轮强制退出并标记 degraded；全局轮次预算封顶（→ 步骤 4） |
| 5 | Saga 补偿 | 无人具备的发布节点永久失败后，前序"写报告/发通知"节点按拓扑**逆序**补偿（`COMPENSATED`），无补偿动作的节点记 UNCOMPENSATED，补偿记录接口可查（→ 步骤 6） |
| 6 | 断点续跑 | 中断后续跑：DONE 节点零重跑（`startedAt/completedAt` 不变）、RUNNING 节点幂等重放、BLOCKED 审批孤儿重建挂起（→ 步骤 7） |

**本篇明确不做**：跨实例分布式锁（单实例为主）、模板可视化编辑器（只做 API 管理）、循环内的并行子图（循环体串行，简化收敛判断）、停滞相似度检测（依赖输出相似度度量，归 08 篇评估面）、进程重启后的真恢复（学习态内存快照重启即清零，§6 生产态蓝图）。

### 2.1 本节核对（验收可测性）

| # | 核对项 | PASS 判据 |
|---|--------|----------|
| 1 | 六条验收 | 每条都有本篇步骤落点：#1/#2→步骤 2、#3→步骤 3、#4→步骤 4、#5→步骤 6、#6→步骤 7 |
| 2 | "明确不做"清单 | 本篇无分布式锁、无编辑器、无循环内并行、无相似度检测、无 PG/Redis 落地代码，与清单一致 |

---

## 3. 本篇建成的结构总览

代码按步骤逐步出现，**不要提前抄**——树里每个目录/文件都标注它出现在哪一步、为什么此刻创建（铁律九）：

```
demo.demo02/
├── controller/                          # 对外 REST/SSE 端点（/demo02/**），最薄壳只转发
│   ├── WorkflowTemplateController.java  # 步骤 1 新增：模板注册 + 清单（/demo02/workflow-templates）
│   ├── ConditionDebugController.java    # 步骤 3 新增：SpEL 表达式求值调试端点（表达式错误可见）
│   ├── CompensationController.java      # 步骤 6 新增：补偿记录 + 副作用登记查询
│   ├── TaskController.java              # 03 篇已建 → 步骤 7 整类替换：+ abort/resume 端点
│   └── OrchestrateController.java       # 03 篇已建 → 步骤 7 整方法替换：submit 改走引擎 run 入口
├── service/
│   ├── engine/                          # 编排引擎子域（03/04 篇已建 TaskParser/DagEngine/AgentRouter/ApprovalGateway）
│   │   ├── BlueprintInflater.java       # 步骤 2 新增：蓝图 → 可执行 DagDefinition（模板与子图共用）
│   │   ├── ConditionEvaluator.java      # 步骤 3 新增：SpEL 边条件求值器
│   │   ├── CompensationAction.java      # 步骤 6 新增：补偿动作接口（真实两实现多态）
│   │   ├── ReportDraftCompensation.java # 步骤 6 新增：writing 节点补偿（删草稿）
│   │   ├── NotificationWithdrawCompensation.java # 步骤 6 新增：notification 节点补偿（撤通知）
│   │   ├── SagaCoordinator.java         # 步骤 6 新增：Saga 协调器（拓扑逆序补偿 + 记录）
│   │   ├── TaskParser.java              # 04 篇已建 → 步骤 2 整类替换：模板匹配优先 + 灰度切流
│   │   └── DagEngine.java               # 04 篇已建 → 步骤 3/4/5/6/7 逐段增量演化
│   ├── agent/                           # Agent 域子包（01-04 篇已有，本篇零改动）
│   └── store/
│       ├── WorkflowTemplateStore.java   # 步骤 1 新增：模板库（学习态内存；生产态 §6）
│       ├── SideEffectStore.java         # 步骤 6 新增：副作用登记处（补偿的对偶）
│       ├── TaskStateStore.java          # 03 篇已建 → 步骤 2/3/4/6/7 增量演化
│       └── TaskRecoveryService.java     # 步骤 7 新增：断点续跑（启动扫描 + resume）
├── model/                               # record/enum 数据模型（随用随建）
│   ├── WorkflowTemplate.java            # 步骤 1 新增：模板版本（ACTIVE/CANARY 多版本并存）
│   ├── DagBlueprint.java                # 步骤 1 新增：DAG 骨架（节点+边，无运行态）
│   ├── TemplateMatch.java               # 步骤 2 新增：意图分类结果（携带灰度决策后的版本）
│   ├── DagNode.java                     # 04 篇已建 → 步骤 2 整文件替换：+ config
│   ├── DagEdge.java                     # 03 篇已建 → 步骤 2 整文件替换：+ condition
│   ├── NodeStatus.java                  # 04 篇已建 → 步骤 3 +SKIPPED、步骤 6 +COMPENSATED
│   ├── EventType.java                   # 03 篇已建 → 步骤 3 +NODE_SKIPPED、步骤 6 +NODE_COMPENSATED
│   └── NodeType.java                    # 04 篇已建 → 步骤 5 +SUBTASK
└── config/                              # 装配/配置类（04 篇已建 RoutingConfig，本篇零改动）
```

> 与 [00-需求分析与架构设计 §5.2] 设计稿的三处刻意收敛：① 设计稿 `DagNode.retryCount` 字段**不引入**——重试次数由 SSE 的重复 `node_started` 事件与应用日志可观察（步骤 6），快照里的计数器没有真实消费者，按铁律五不建（04 篇预告的"retryCount 留 06 篇"以此口径兑现）；② 设计稿 `WorkflowTemplate.dagBlueprint` 为 JSON 字符串——学习态内存仓储**直接存 `DagBlueprint` 对象**，零序列化环节也零手写 JSON，生产态落库时才由 `ObjectMapper` 序列化为 TEXT 列（§6）；③ 设计稿 `ExecutionPolicy`（`OrchestrateRequest.policy`）不引入——重试上限从节点 `config.maxRetries` 读（节点级粒度比任务级更贴合作者意图），请求体保持 03/04 篇的三字段形态。

---

## 4. 步骤流（抄一步、跑一步）

### 步骤 1：模板库与注册端点（把"拆得对"沉淀成资产）

**三问**：①这一步干什么——建"可复用 DAG 骨架"的家：`WorkflowTemplate`（带版本的模板）、`DagBlueprint`（无运行态的骨架）、内存模板库与注册/清单端点。②为什么此刻——它是本篇四个能力（双轨拆解/灰度/确定性验证剧本/补偿剧本）的共同地基：没有模板，后面的条件/循环/补偿剧本都受 LLM 即兴拆解的随机性摆布。③为什么这么写——三个决策：(a) **模板与运行态彻底分离**——`DagBlueprint` 只有无运行态字段（status/result/时间戳全无），同一份蓝图可以被实例化一万次互不污染，这是"版本化"的本体；(b) **同名多版本并存**（ACTIVE 正式版 + CANARY 灰度版），切流决策留给步骤 2 的解析器，模板库只管存；(c) 学习态模板库用 `ConcurrentHashMap`（生产态 PostgreSQL + JdbcClient，§6 蓝图）——签名保持同步方法即可，模板读写不在编排热路径上。

`demo/demo02/model/DagBlueprint.java`（新建）：

```java
package demo.demo02.model;

import java.util.List;
import java.util.Map;

/**
 * DAG 骨架：与 DagDefinition 同构但剥离全部运行态（无 status/result/时间戳）。
 * 同一份蓝图可反复实例化为互不污染的运行实例（模板路径与子图路径共用）。
 */
public record DagBlueprint(List<BlueprintNode> nodes, List<BlueprintEdge> edges) {

    /** 骨架节点：config 携带循环/子图/补偿等声明（各能力步骤用到时才读对应键）。 */
    public record BlueprintNode(String nodeId, String description,
                                String requiredCapability, NodeType type,
                                Map<String, Object> config) {}

    /** 骨架边：condition 为 SpEL 表达式（null/空 = 无条件）。 */
    public record BlueprintEdge(String from, String to, String condition) {}
}
```

`demo/demo02/model/WorkflowTemplate.java`（新建）：

```java
package demo.demo02.model;

import java.time.LocalDateTime;

/**
 * 工作流模板：可复用的 DAG 骨架 + 版本与灰度元数据（无任何运行态字段）。
 * 同名模板多版本并存：ACTIVE 为正式版，CANARY 为灰度版（切流在 TaskParser，步骤 2）。
 */
public record WorkflowTemplate(
        String templateId,          // 模板唯一 ID（name-v版本，controller 派生）
        String name,                // 模板名（如 monthly-release-report）
        int version,                // 版本号（同名递增）
        DagBlueprint blueprint,     // 骨架本体（学习态内存存对象；生产态序列化为 TEXT，§6）
        String matchHint,           // 匹配提示：任务描述的典型样例（意图分类用）
        TemplateStatus status,      // DRAFT / ACTIVE / CANARY / DEPRECATED
        int canaryPercent,          // 灰度百分比 0-100（仅 CANARY 生效）
        String createdBy,
        LocalDateTime createdAt) {

    public enum TemplateStatus { DRAFT, ACTIVE, CANARY, DEPRECATED }
}
```

`demo/demo02/service/store/WorkflowTemplateStore.java`（新建）：

**三问**：①干什么——模板的家：按 templateId 存取、按"可用"（ACTIVE/CANARY）过滤。②为什么此刻——注册端点（本步）与解析器（步骤 2）都要读写它。③为什么这么写——`ConcurrentHashMap` + 排序输出（同名按版本升序，清单输出可预期）；`findUsable` 过滤掉 DRAFT/DEPRECATED——意图分类的候选面只暴露"敢用"的版本，草稿与废弃版天然不可达。

```java
package demo.demo02.service.store;

import demo.demo02.model.WorkflowTemplate;

import org.springframework.stereotype.Service;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** 工作流模板库：学习态=内存；生产态=PostgreSQL + JdbcClient（§6），方法签名不变。 */
@Service
public class WorkflowTemplateStore {

    private final Map<String, WorkflowTemplate> templates = new ConcurrentHashMap<>();

    /** 保存模板版本（同 templateId 覆盖——重复注册幂等）。 */
    public void save(WorkflowTemplate template) {
        templates.put(template.templateId(), template);
    }

    /** 可用模板（ACTIVE + CANARY）：意图分类的候选面（步骤 2 消费）。 */
    public List<WorkflowTemplate> findUsable() {
        return templates.values().stream()
                .filter(t -> t.status() == WorkflowTemplate.TemplateStatus.ACTIVE
                        || t.status() == WorkflowTemplate.TemplateStatus.CANARY)
                .sorted(Comparator.comparing(WorkflowTemplate::name)
                        .thenComparing(WorkflowTemplate::version))
                .toList();
    }

    /** 全部模板（清单端点用，DRAFT/DEPRECATED 也可见）。 */
    public List<WorkflowTemplate> findAll() {
        return templates.values().stream()
                .sorted(Comparator.comparing(WorkflowTemplate::name)
                        .thenComparing(WorkflowTemplate::version))
                .toList();
    }
}
```

`demo/demo02/controller/WorkflowTemplateController.java`（新建）：

**三问**：①干什么——模板的注册与清单出口（`POST /demo02/workflow-templates`、`GET /demo02/workflow-templates`）。②为什么此刻——模板库要有 HTTP 入口才能"资产化"：注册即沉淀，清单即盘点。③为什么这么写——(a) `templateId` 由服务端按 `name-v版本` 派生——人不填 ID，重名重版天然幂等覆盖；(b) 请求体里 `blueprint` 是**嵌套对象**，Jackson 反序列化直接产出 `DagBlueprint` record——线格式由 record 结构定义，代码零手写 JSON 字符串；(c) `canaryPercent`/`createdBy` 缺省归零/归 admin，curl 最小注册只填必要字段。

```java
package demo.demo02.controller;

import demo.demo02.model.WorkflowTemplate;
import demo.demo02.service.store.WorkflowTemplateStore;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/** 模板注册 + 清单：模板资产化的 HTTP 出口（步骤 2 起被解析器消费）。 */
@RestController
@RequestMapping("/demo02/workflow-templates")
public class WorkflowTemplateController {

    private final WorkflowTemplateStore store;

    public WorkflowTemplateController(WorkflowTemplateStore store) {
        this.store = store;
    }

    /** 注册模板版本（同名同版幂等覆盖）。 */
    @PostMapping
    public Map<String, String> register(@RequestBody RegisterTemplateRequest request) {
        WorkflowTemplate template = new WorkflowTemplate(
                request.name() + "-v" + request.version(), request.name(), request.version(),
                request.blueprint(), request.matchHint(), request.status(),
                request.canaryPercent() != null ? request.canaryPercent() : 0,
                request.createdBy() != null ? request.createdBy() : "admin",
                LocalDateTime.now());
        // blueprint 直接复用领域 record：Jackson 按字段名反序列化嵌套对象，零手写 JSON
        store.save(template);
        return Map.of("status", "registered", "templateId", template.templateId());
    }

    /** 模板清单（含 DRAFT/DEPRECATED，盘点用）。 */
    @GetMapping
    public List<WorkflowTemplate> list() {
        return store.findAll();
    }

    /** 注册请求体：blueprint 为嵌套对象，直接复用领域 record（record 反序列化，零手写 JSON）。 */
    public record RegisterTemplateRequest(String name, int version,
                                          WorkflowTemplate.TemplateStatus status,
                                          String matchHint, Integer canaryPercent,
                                          String createdBy, DagBlueprint blueprint) {}
}
```

> **为什么请求体能直接用领域 record**：`DagBlueprint` 的嵌套 record（`BlueprintNode`/`BlueprintEdge`）是 public 的纯数据结构，Jackson 3 按字段名反序列化嵌套 JSON 对象——线格式由 record 结构定义，controller 与 model 之间无需再建一层"holder"，与 04 篇 `SubmitApprovalRequest` 直接复用 `ApprovalDecision` 是同一习惯。

**✅ 立即验证**（重启应用——新 controller 与 store 生效）：

```bash
# ① 注册 v1 模板（发布报告：3 节点链式骨架）
curl -s -X POST http://localhost:8081/demo02/workflow-templates \
  -H "Content-Type: application/json" \
  -d '{"name":"monthly-release-report","version":1,"status":"ACTIVE",
       "matchHint":"生成本月产品发布报告 汇总本月数据并撰写发布报告",
       "blueprint":{"nodes":[
         {"nodeId":"node-1","description":"汇总本月产品数据","requiredCapability":"research"},
         {"nodeId":"node-2","description":"撰写发布报告","requiredCapability":"writing"},
         {"nodeId":"node-3","description":"质检发布要点","requiredCapability":"analysis"}],
       "edges":[{"from":"node-1","to":"node-2"},{"from":"node-2","to":"node-3"}]}}'
# 预期输出：
# {"status":"registered","templateId":"monthly-release-report-v1"}

# ② 重复注册同一版本 → 幂等覆盖，不报错
curl -s -X POST http://localhost:8081/demo02/workflow-templates \
  -H "Content-Type: application/json" \
  -d '{"name":"monthly-release-report","version":1,"status":"ACTIVE",
       "matchHint":"生成本月产品发布报告 汇总本月数据并撰写发布报告",
       "blueprint":{"nodes":[
         {"nodeId":"node-1","description":"汇总本月产品数据","requiredCapability":"research"},
         {"nodeId":"node-2","description":"撰写发布报告","requiredCapability":"writing"},
         {"nodeId":"node-3","description":"质检发布要点","requiredCapability":"analysis"}],
       "edges":[{"from":"node-1","to":"node-2"},{"from":"node-2","to":"node-3"}]}}' | grep -c registered
# 预期输出：1（幂等覆盖，清单仍只有一条 v1）

# ③ 清单盘点
curl -s http://localhost:8081/demo02/workflow-templates | grep -o '"templateId":"[a-z-]*v[0-9]"'
# 预期输出：["templateId":"monthly-release-report-v1"]   （只此一条）
```

#### 失败排查

404 → `WorkflowTemplateController` 没被扫到（启动类是否在 `demo.demo02` 包根）；400 反序列化失败 → 请求体 `blueprint` 的字段名与 record 不一致（`nodeId/requiredCapability` 逐字比对）。

---

### 步骤 2：拆解双轨——模板匹配优先 + 灰度切流

**三问**：①这一步干什么——`TaskParser` 升级为双轨：可用模板非空时先做一次轻量 LLM 意图分类，命中则由蓝图**确定性实例化** DAG（零漂移），未命中回落 LLM 即兴拆解；同一模板的 ACTIVE 与 CANARY 并存时按 `taskId` 哈希切流。②为什么此刻——模板库（步骤 1）就位，解析器是它的第一个也是最重要的消费者。③为什么这么写——(a) 意图分类是一次独立的小 LLM 调用（输出模板名或 NONE），与"拆解"解耦——分类错了顶多走兜底，不会产出错误 DAG；(b) **实例化交给独立的 `BlueprintInflater`**——模板路径与步骤 5 的子图路径共用同一个"蓝图 → 运行 DAG"组件，实例化规则只写一遍；(c) 灰度切流用 `taskId.hashCode() % 100` 落桶——同一任务重试永远落同一版本（哈希确定性），不同任务按比例分散；(d) `DagNode` 增加 `config` 字段、`DagEdge` 增加 `condition` 字段（03 篇注释预告的兑现）——record 加字段的代价是**所有构造点必须同步透传**，本步一并列出。

`demo/demo02/model/DagNode.java`（**整文件替换为**；本步新增 `config` 字段——蓝图实例化的透传消费者）：

```java
package demo.demo02.model;

import java.time.LocalDateTime;
import java.util.Map;

/** DAG 节点：一个子任务及其执行状态；type 决定执行分支，config 携带循环/子图/补偿声明（06 篇新增）。 */
public record DagNode(
        String nodeId,
        String description,
        String requiredCapability,
        NodeType type,
        Map<String, Object> config,
        NodeStatus status,
        String result,
        String assignedAgentId,
        LocalDateTime startedAt,
        LocalDateTime completedAt) {}
```

`demo/demo02/model/DagEdge.java`（**整文件替换为**；本步新增 `condition` 字段——03 篇注释"条件表达式 06 篇条件分支时新增"的兑现，引擎读取在步骤 3）：

```java
package demo.demo02.model;

/** DAG 边：前驱 → 后继的依赖；condition 为 SpEL 表达式（null/空 = 无条件，06 篇新增）。 */
public record DagEdge(String from, String to, String condition) {}
```

`demo/demo02/model/DagNode.java` 加字段的连锁改造——`demo/demo02/service/store/TaskStateStore.java` 的两个状态推进方法**各整方法替换为**（构造点透传 `n.config()`；方法其余逻辑与 04 篇终态一致）：

```java
    /** 节点开始执行：置状态、记 assignedAgentId 与 startedAt，发 NODE_STARTED。 */
    public Mono<DagDefinition> updateNodeStatus(String taskId, String nodeId,
                                                NodeStatus status, String agentId) {
        return Mono.fromCallable(() -> {
            DagDefinition updated = withNode(dagSnapshots.get(taskId), nodeId,
                    n -> new DagNode(n.nodeId(), n.description(), n.requiredCapability(),
                            n.type(), n.config(), status, n.result(), agentId,
                            LocalDateTime.now(), n.completedAt()));
            dagSnapshots.put(taskId, updated);
            emit(taskId, new DagEvent(updated.dagId(), nodeId, EventType.NODE_STARTED, agentId));
            return updated;
        });
    }
```

```java
    /** 节点出结果：result + 终态 + completedAt，发 NODE_COMPLETED / NODE_FAILED。 */
    public Mono<DagDefinition> updateNodeResult(String taskId, String nodeId,
                                                String result, NodeStatus status) {
        return Mono.fromCallable(() -> {
            DagDefinition updated = withNode(dagSnapshots.get(taskId), nodeId,
                    n -> new DagNode(n.nodeId(), n.description(), n.requiredCapability(),
                            n.type(), n.config(), status, result, n.assignedAgentId(),
                            n.startedAt(), LocalDateTime.now()));
            dagSnapshots.put(taskId, updated);
            emit(taskId, new DagEvent(updated.dagId(), nodeId,
                    status == NodeStatus.FAILED ? EventType.NODE_FAILED : EventType.NODE_COMPLETED,
                    result));
            return updated;
        });
    }
```

`demo/demo02/model/TemplateMatch.java`（新建）：

```java
package demo.demo02.model;

/** 模板意图分类结果：携带灰度决策后的最终模板版本（TaskParser.matchTemplate 产出）。 */
public record TemplateMatch(WorkflowTemplate template) {}
```

`demo/demo02/service/engine/BlueprintInflater.java`（新建）：

**三问**：①干什么——"蓝图 → 可执行 DAG"的唯一实例化器：补 status=PENDING、result/时间戳空、`type` 缺省 TASK。②为什么此刻——本步 `fromTemplate` 用它把模板变成运行 DAG，步骤 5 的子图递归还要用它把 `config.subDag` 变成子 DAG——实例化规则写两遍必然漂移。③为什么这么写——`dagId` 在这里生成（`dag-` + 8 位随机），调用方只给 taskId 与上下文——子图路径用"父taskId:节点ID"当 taskId，天然隔离状态空间（步骤 5 详述）。

```java
package demo.demo02.service.engine;

import demo.demo02.model.DagBlueprint;
import demo.demo02.model.DagDefinition;
import demo.demo02.model.DagEdge;
import demo.demo02.model.DagNode;
import demo.demo02.model.NodeStatus;
import demo.demo02.model.NodeType;

import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/** 蓝图实例化器：无运行态的 DagBlueprint 骨架 → 可执行的 DagDefinition（模板与子图共用）。 */
@Component
public class BlueprintInflater {

    /** taskId 充当状态空间的键（子图路径传"父taskId:节点ID"实现隔离）。 */
    public DagDefinition inflate(DagBlueprint blueprint, String taskId,
                                 Map<String, Object> context) {
        List<DagNode> nodes = blueprint.nodes() == null ? List.of() : blueprint.nodes().stream()
                .map(bn -> new DagNode(bn.nodeId(), bn.description(), bn.requiredCapability(),
                        bn.type() != null ? bn.type() : NodeType.TASK,
                        bn.config() != null ? bn.config() : Map.of(),
                        NodeStatus.PENDING, null, null, null, null))
                .toList();
        List<DagEdge> edges = blueprint.edges() == null ? List.of() : blueprint.edges().stream()
                .map(be -> new DagEdge(be.from(), be.to(), be.condition()))
                .toList();
        return new DagDefinition("dag-" + UUID.randomUUID().toString().substring(0, 8),
                taskId, nodes, edges, context != null ? context : Map.of());
    }
}
```

`demo/demo02/service/engine/TaskParser.java`（**整类替换为**；一个类分四段连续展示，先抄第一段。本步新增：模板库注入、意图分类 Prompt、`MATCH_PROMPT` 常量；`PARSE_PROMPT` 与 03/04 篇逐字一致）：

```java
package demo.demo02.service.engine;

import demo.demo02.model.AgentDefinition;
import demo.demo02.model.DagDefinition;
import demo.demo02.model.DagEdge;
import demo.demo02.model.DagNode;
import demo.demo02.model.DagPlan;
import demo.demo02.model.NodeStatus;
import demo.demo02.model.NodeType;
import demo.demo02.model.OrchestrateRequest;
import demo.demo02.model.TemplateMatch;
import demo.demo02.model.WorkflowTemplate;
import demo.demo02.service.agent.AgentRegistry;
import demo.demo02.service.store.WorkflowTemplateStore;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

/** LLM 任务拆解器（双轨）：模板匹配优先（确定性实例化），LLM 即兴兜底。 */
@Service
public class TaskParser {

    /** 审批网关节点的固定 ID（04 篇既有）。 */
    private static final String APPROVAL_NODE_ID = "approval-gate";

    /** 意图分类 Prompt：轻量调用，输出模板名或 NONE——分类错了顶多走兜底。 */
    private static final String MATCH_PROMPT = """
            判断用户任务是否命中下列工作流模板之一。
            %s

            用户任务：%s

            命中则只输出模板名，未命中只输出 NONE。
            """;

    /** 拆解规则（LLM 兜底路径用）。不写输出格式示例——entity(DagPlan.class) 的转换器会自动注入字段结构。 */
    private static final String PARSE_PROMPT = """
            你是一个任务编排规划师。把用户的任务拆解为 2-6 个子任务：
            1. 每个子任务只需要一种能力，requiredCapability 必须从可用能力列表中选择；
            2. 无依赖关系的子任务之间不要加依赖边（它们可以并行执行）；
            3. 有产出物依赖的子任务之间必须加边（后继要用前驱的结果）。

            可用能力列表：{capabilities}
            用户任务：{task}
            """;
```

第二段（同一个类，紧接上文继续抄）：字段、构造器与双轨入口。

```java
    private final ChatClient chatClient;
    private final AgentRegistry agents;
    private final WorkflowTemplateStore templates;     // 本步新增：模板库
    private final BlueprintInflater inflater;          // 本步新增：蓝图实例化器

    public TaskParser(ChatClient.Builder chatClientBuilder, AgentRegistry agents,
                      WorkflowTemplateStore templates, BlueprintInflater inflater) {
        this.chatClient = chatClientBuilder.build();
        this.agents = agents;
        this.templates = templates;
        this.inflater = inflater;
    }

    /** 双轨入口：有可用模板先意图分类，命中走模板实例化，否则 LLM 即兴拆解。 */
    public Mono<DagDefinition> parse(OrchestrateRequest request, String taskId) {
        List<WorkflowTemplate> usable = templates.findUsable();
        if (usable.isEmpty()) {
            return parseWithLlm(request, taskId);      // 无模板：全量走 LLM 拆解
        }
        return matchTemplate(request, usable, taskId)
                .flatMap(match -> match
                        .map(t -> Mono.just(fromTemplate(t, request, taskId)))
                        .orElseGet(() -> parseWithLlm(request, taskId)));
    }
```

第三段（同一个类，紧接上文继续抄）：意图分类与灰度切流。

```java
    /** LLM 意图分类：任务描述是否命中某模板（一次轻量调用）。阻塞调用包 boundedElastic。 */
    private Mono<Optional<TemplateMatch>> matchTemplate(OrchestrateRequest request,
                                                        List<WorkflowTemplate> usable,
                                                        String taskId) {
        String hintList = usable.stream()
                .map(t -> "- " + t.name() + "：" + t.matchHint())
                .collect(Collectors.joining("\n"));
        String prompt = MATCH_PROMPT.formatted(hintList, request.task());
        return Mono.fromCallable(() -> chatClient.prompt().user(prompt).call().content())
                .map(content -> resolveMatch(content, usable, taskId))
                .subscribeOn(Schedulers.boundedElastic());
    }

    /** 解析分类结果：取回复首行比对模板名；未命中/名称对不上 → empty（走 LLM 兜底）。 */
    private Optional<TemplateMatch> resolveMatch(String content, List<WorkflowTemplate> usable,
                                                 String taskId) {
        String name = content == null ? "NONE"
                : content.trim().lines().findFirst().orElse("NONE").trim();
        List<WorkflowTemplate> candidates = usable.stream()
                .filter(t -> name.equals(t.name()))
                .toList();
        if ("NONE".equals(name) || candidates.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(new TemplateMatch(resolveVersion(candidates, taskId)));
    }

    /** 灰度决策：同名 ACTIVE 与 CANARY 并存时按 taskId 哈希切流（同一任务永远落同一版本）。 */
    private WorkflowTemplate resolveVersion(List<WorkflowTemplate> candidates, String taskId) {
        WorkflowTemplate active = candidates.stream()
                .filter(t -> t.status() == WorkflowTemplate.TemplateStatus.ACTIVE)
                .findFirst().orElse(null);
        WorkflowTemplate canary = candidates.stream()
                .filter(t -> t.status() == WorkflowTemplate.TemplateStatus.CANARY)
                .findFirst().orElse(null);
        if (active == null) {
            return canary;                              // 只有 CANARY：无 ACTIVE 可退，直接用
        }
        if (canary == null) {
            return active;                              // 只有 ACTIVE：全量走正式版
        }
        return Math.abs(taskId.hashCode()) % 100 < canary.canaryPercent() ? canary : active;
    }
```

第四段（同一个类，紧接上文继续抄）：模板实例化与 LLM 兜底拆解（enrich 含 04 篇的审批节点追加，构造点已透传 config）。

```java
    /** 由模板实例化 DAG：蓝图补运行态 + templateVersion 注入上下文（SSE/快照可分组对照）。 */
    private DagDefinition fromTemplate(TemplateMatch match, OrchestrateRequest request,
                                       String taskId) {
        Map<String, Object> ctx = new HashMap<>(
                request.params() != null ? request.params() : Map.of());
        ctx.put("templateVersion", match.template().version());
        return inflater.inflate(match.template().blueprint(), taskId, ctx);
    }

    /** LLM 即兴拆解（兜底路径，03/04 篇原逻辑：entity(DagPlan) + enrich 补元数据/审批节点）。 */
    private Mono<DagDefinition> parseWithLlm(OrchestrateRequest request, String taskId) {
        List<String> caps = agents.findAll().stream()
                .flatMap(a -> a.capabilities().stream())
                .distinct()
                .collect(Collectors.toList());
        return Mono.fromCallable(() -> chatClient.prompt()
                        .user(PARSE_PROMPT
                                .replace("{capabilities}", caps.toString())
                                .replace("{task}", request.task()))
                        .call()
                        .entity(DagPlan.class))
                .subscribeOn(Schedulers.boundedElastic())
                .map(plan -> enrich(plan, taskId, request));
    }

    /** 补齐元数据：dagId、taskId、节点默认 PENDING；requireApproval 时末尾追加审批网关节点。 */
    private DagDefinition enrich(DagPlan plan, String taskId, OrchestrateRequest request) {
        List<DagNode> nodes = new ArrayList<>(plan.nodes().stream()
                .map(n -> new DagNode(n.nodeId(), n.description(), n.requiredCapability(),
                        NodeType.TASK, Map.of(), NodeStatus.PENDING, null, null, null, null))
                .toList());
        List<DagEdge> edges = new ArrayList<>(plan.edges() == null
                ? List.<DagEdge>of()
                : plan.edges().stream()
                        .map(e -> new DagEdge(e.from(), e.to(), null))
                        .toList());
        if (request.requireApproval()) {
            List<String> terminalIds = nodes.stream()
                    .map(DagNode::nodeId)
                    .filter(id -> edges.stream().noneMatch(e -> e.from().equals(id)))
                    .toList();
            terminalIds.forEach(id -> edges.add(new DagEdge(id, APPROVAL_NODE_ID, null)));
            nodes.add(new DagNode(APPROVAL_NODE_ID, "人工审批：把关本任务的产出后放行",
                    "human-approval", NodeType.APPROVAL, Map.of(), NodeStatus.PENDING,
                    null, null, null, null));
        }
        return new DagDefinition("dag-" + UUID.randomUUID().toString().substring(0, 8),
                taskId, List.copyOf(nodes), List.copyOf(edges),
                request.params() != null ? request.params() : Map.of());
    }
}
```

**✅ 立即验证**（重启应用——步骤 1 的模板仍在内存里，若重启过需重新注册）：

```bash
# ① 命中模板：同类任务走确定性实例化（拆解零漂移）
curl -s -X POST http://localhost:8081/demo02/orchestrate \
  -H "Content-Type: application/json" \
  -d '{"task":"帮我生成本月产品发布报告","params":{}}'
# 预期输出（nodeCount=3、edgeCount=2 与模板逐节点一致；LLM 即兴拆解的 2-6 漂移消失）：
# {"taskId":"8a4d2e11-…","dagId":"dag-2f8a1c6e","nodeCount":3,"edgeCount":2,"status":"ACCEPTED"}

curl -s http://localhost:8081/demo02/tasks/<taskId> \
  | grep -o '"description":"[^"]*"' | head -3
# 预期输出（与步骤 1 注册的蓝图逐字一致——这就是"可复现"）：
# ["description":"汇总本月产品数据","description":"撰写发布报告","description":"质检发布要点"]
curl -s http://localhost:8081/demo02/tasks/<taskId> | grep -o '"templateVersion":[0-9]*'
# 预期输出："templateVersion":1

# ② 长尾兜底：未命中任何 matchHint → 意图分类 NONE → LLM 即兴拆解
curl -s -X POST http://localhost:8081/demo02/orchestrate \
  -H "Content-Type: application/json" \
  -d '{"task":"帮我写一首关于秋天的藏头诗","params":{}}'
# 预期输出：正常 ACCEPTED（节点数 2-6 由 LLM 现拆——兜底分支活着）
```

```bash
# ③ 灰度切流：注册 v2 CANARY（新增"合规前置审核"节点，切流 20%）
curl -s -X POST http://localhost:8081/demo02/workflow-templates \
  -H "Content-Type: application/json" \
  -d '{"name":"monthly-release-report","version":2,"status":"CANARY","canaryPercent":20,
       "matchHint":"生成本月产品发布报告 汇总本月数据并撰写发布报告",
       "blueprint":{"nodes":[
         {"nodeId":"node-1","description":"汇总本月产品数据","requiredCapability":"research"},
         {"nodeId":"node-2","description":"撰写发布报告","requiredCapability":"writing"},
         {"nodeId":"node-3","description":"compliance:发布前置合规审核","requiredCapability":"analysis"},
         {"nodeId":"node-4","description":"质检发布要点","requiredCapability":"analysis"}],
       "edges":[{"from":"node-1","to":"node-2"},{"from":"node-2","to":"node-3"},
                {"from":"node-3","to":"node-4"}]}}' | grep -o '"status":"registered"'

# 连续 10 次同类提交并统计版本分布（哈希切流，约 2 个 v2）：
for i in $(seq 1 10); do
  curl -s -X POST http://localhost:8081/demo02/orchestrate -H "Content-Type: application/json" \
    -d '{"task":"帮我生成本月产品发布报告","params":{}}' | grep -o '"taskId":"[^"]*"'
done
# 把上面 10 行 taskId 逐个代入（或粘贴到 shell 变量批量跑）：
# curl -s http://localhost:8081/demo02/tasks/<taskId> | grep -o '"templateVersion":[0-9]*'
# 预期分布：10 个任务全部命中模板（0 个走 LLM 即兴），其中 v2 约 2 个（哈希切流，非精确 20%）
```

#### 失败排查

全部任务都走 LLM 兜底（nodeCount 漂移）→ 意图分类回复不是纯模板名（看应用日志 LLM 回复原文；`matchHint` 措辞与任务描述差距太大时模型容易答 NONE）；10 个全 v2 或全 v1 → `resolveVersion` 的哈希切流没接（检查 `canaryPercent` 是否传了 20）；快照 description 与模板不一致 → `fromTemplate` 没走 `inflater.inflate`（检查 parse 双轨分支）。

> 灰度的价值与"Prompt 版本灰度"同构：v2 模板加了"合规前置审核"节点，先切 20% 流量观察完成率/耗时，指标不劣化再全量——这是把 [教程 04-企业级架构主干/09-灰度发布与版本管理] 的思想从模型/Prompt 层搬到工作流定义层。长尾任务拆出的优质 DAG，人工确认后走步骤 1 的注册端点沉淀为新模板——"LLM 首拆 + 人工确认"就是模板的生产方式。

双轨决策全景：

```mermaid
flowchart TB
    REQ["POST /demo02/orchestrate<br/>{task}"] --> EMPTY{"模板库有<br/>可用模板?"}
    EMPTY -->|"无（冷启动）"| LLM["LLM 即兴拆解<br/>节点数 2-6 漂移"]
    EMPTY -->|"有"| MATCH{"意图分类<br/>命中模板名?"}
    MATCH -->|"NONE"| LLM
    MATCH -->|"命中"| HASH{"taskId 哈希<br/>落在 canaryPercent 内?"}
    HASH -->|"是"| CANARY["CANARY v2 实例化<br/>templateVersion=2"]
    HASH -->|"否"| ACTIVE["ACTIVE v1 实例化<br/>templateVersion=1"]
    LLM --> EXEC["DagEngine 执行"]
    CANARY --> EXEC
    ACTIVE --> EXEC

    style CANARY fill:#fff9c4
    style ACTIVE fill:#e8f5e9
    style LLM fill:#e3f2fd
```

---

### 步骤 3：条件分支——SpEL 让边条件真正生效

**三问**：①这一步干什么——引擎就绪判定从"前驱全 DONE"扩展为"前驱全 DONE **且**到我的每条边条件通过"；条件不通过的节点显式收敛为 `SKIPPED`（不是无限悬挂）。②为什么此刻——步骤 2 把带 `condition` 的边真正存进了 DAG，引擎读取条件是这条链的下一环。③为什么这么写——(a) 表达式引擎选 **SpEL**：Spring 自带（经 spring-context 传递依赖，零新依赖、已 javap 实证），`#outputs`/`#ctx` 两个变量分别读前驱产出与提交参数；(b) **调试端点先行**——表达式写错必须可见（解析异常原样返回，绝不静默放行），调试端点让"写错表达式会发生什么"变成一条 curl；(c) `SKIPPED` 走独立置位方法 `markNodeSkipped` 并发独立事件 `NODE_SKIPPED`——"为什么这个节点没跑"在 SSE 流里一眼可答，不需要翻配置。

`demo/demo02/model/NodeStatus.java`（**整文件替换为**；本步新增 `SKIPPED`，`COMPENSATED` 步骤 6 再加）：

```java
package demo.demo02.model;

/** 节点执行状态。SKIPPED = 前驱已终态但边条件不满足（显式跳过，06 篇新增）。 */
public enum NodeStatus { PENDING, RUNNING, DONE, FAILED, BLOCKED, SKIPPED }
```

`demo/demo02/model/EventType.java`（**整文件替换为**；本步新增 `NODE_SKIPPED`，`NODE_COMPENSATED` 步骤 6 再加）：

```java
package demo.demo02.model;

/** 事件类型。SSE 的 event 名 = 枚举名小写（03 篇步骤 6）。 */
public enum EventType {
    DAG_CREATED, NODE_STARTED, NODE_COMPLETED, NODE_FAILED, TASK_COMPLETED, TASK_FAILED,
    NODE_SKIPPED
}
```

`demo/demo02/service/engine/ConditionEvaluator.java`（新建）：

**三问**：①干什么——把一条边的 `condition` 字符串求值为 true/false：`#outputs['nodeId']` 读前驱产出、`#ctx['key']` 读提交参数。②为什么此刻——引擎本步的就绪判定与收敛扫描都要调它。③为什么这么写——(a) 空条件视为无条件通过——03/04 篇的所有既有 DAG（`condition=null`）行为零变化，向后兼容是演化的底线；(b) 表达式解析/求值异常**原样上抛**——"表达式错误必须可见"，谁包住它谁决定怎么呈现（调试端点返回 error 字段，引擎路径记 ERROR 日志并保守跳过）。

```java
package demo.demo02.service.engine;

import org.springframework.expression.Expression;
import org.springframework.expression.spel.standard.SpelExpressionParser;
import org.springframework.expression.spel.support.StandardEvaluationContext;

import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * 边条件求值器：SpEL 以 #outputs['nodeId'] 访问前驱产出、#ctx['key'] 访问提交参数。
 * 空条件视为无条件通过——兼容 03/04 篇所有既有 DAG。
 */
@Component
public class ConditionEvaluator {

    private final SpelExpressionParser parser = new SpelExpressionParser();

    /** 求值一条边条件。解析/求值异常原样上抛（表达式错误必须可见，禁止静默放行）。 */
    public boolean passes(String condition, Map<String, Object> nodeOutputs,
                          Map<String, Object> globalContext) {
        if (condition == null || condition.isBlank()) {
            return true;
        }
        StandardEvaluationContext ctx = new StandardEvaluationContext();
        ctx.setVariable("outputs", nodeOutputs == null ? Map.of() : nodeOutputs);
        ctx.setVariable("ctx", globalContext == null ? Map.of() : globalContext);
        Expression expr = parser.parseExpression(condition);
        Boolean result = expr.getValue(ctx, Boolean.class);
        return Boolean.TRUE.equals(result);
    }
}
```

`demo/demo02/controller/ConditionDebugController.java`（新建）：

**三问**：①干什么——条件表达式的 curl 调试台：任意表达式 + 任意 outputs/ctx → 求值结果或原始异常。②为什么此刻——步骤 4 的循环退出条件、以及你自己写模板的条件边，都需要一个"先试后用"的出口；这也是"内部状态看不到的能力先给接口出口"（铁律六之一）的直接应用。③为什么这么写——错误以 `error` 字段返回而非 500——调试台的价值就是把异常变成可读输出；`passed=false 且 error=null` 与 `error 非空` 是两种不同的"不通过"（业务不满足 vs 表达式坏了）。

```java
package demo.demo02.controller;

import demo.demo02.service.engine.ConditionEvaluator;

import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** 条件表达式调试台：模板作者"先试后用"的出口（表达式错误可见）。 */
@RestController
@RequestMapping("/demo02/conditions")
public class ConditionDebugController {

    private final ConditionEvaluator evaluator;

    public ConditionDebugController(ConditionEvaluator evaluator) {
        this.evaluator = evaluator;
    }

    @PostMapping("/evaluate")
    public EvaluateResult evaluate(@RequestBody EvaluateRequest request) {
        try {
            boolean passed = evaluator.passes(request.expression(),
                    request.outputs(), request.ctx());
            return new EvaluateResult(passed, null);
        }
        catch (Exception e) {
            return new EvaluateResult(false, e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    /** 调试请求体：expression 即模板边上的 condition 字符串。 */
    public record EvaluateRequest(String expression, Map<String, Object> outputs,
                                  Map<String, Object> ctx) {}

    /** passed=false 且 error 非空 = 表达式坏了；passed=false 且 error=null = 条件不满足。 */
    public record EvaluateResult(boolean passed, String error) {}
}
```

`demo/demo02/service/store/TaskStateStore.java` **新增方法**（整方法；SKIPPED 置位与事件——引擎收敛扫描的落账出口）：

```java
    /** 条件不通过的显式跳过：置 SKIPPED、发 NODE_SKIPPED（SSE 上"这个节点为什么没跑"的答案）。 */
    public Mono<DagDefinition> markNodeSkipped(String taskId, String nodeId) {
        return Mono.fromCallable(() -> {
            DagDefinition updated = withNode(dagSnapshots.get(taskId), nodeId,
                    n -> new DagNode(n.nodeId(), n.description(), n.requiredCapability(),
                            n.type(), n.config(), NodeStatus.SKIPPED, "condition not met",
                            n.assignedAgentId(), n.startedAt(), LocalDateTime.now()));
            dagSnapshots.put(taskId, updated);
            emit(taskId, new DagEvent(updated.dagId(), nodeId, EventType.NODE_SKIPPED,
                    "condition not met"));
            return updated;
        });
    }
```

`demo/demo02/service/engine/DagEngine.java` 的**多处整方法/整段改造**（v4：条件过滤 + 收敛扫描。本步先注入 `ConditionEvaluator` 与 `ObjectMapper`（后者供 `buildNodeOutputs` 解析前驱结构化输出，步骤 5 的子蓝图解析复用），并补 `log` 常量——字段区与构造器整段替换为。import 区补 `org.slf4j.Logger`、`org.slf4j.LoggerFactory`、`tools.jackson.databind.ObjectMapper`）：

```java
    private static final Logger log = LoggerFactory.getLogger(DagEngine.class);

    /** 并行节点上限：防同时打爆 DeepSeek API（03 篇既有）。 */
    private static final int MAX_CONCURRENCY = 10;

    private final AgentRouter router;
    private final AgentExecutor executor;
    private final TaskStateStore store;
    private final MessageBus bus;
    private final AgentLoadMonitor loadMonitor;
    private final AgentPerformanceTracker performanceTracker;
    private final ApprovalGateway approvalGateway;
    private final ConditionEvaluator conditionEvaluator;   // v4：边条件求值
    private final ObjectMapper objectMapper;               // v4：前驱产出/子蓝图解析

    /** 已认领节点（taskId:nodeId）：并行分支同时完成时，同一下游只被执行一次。 */
    private final Set<String> claimed = ConcurrentHashMap.newKeySet();

    public DagEngine(AgentRouter router, AgentExecutor executor, TaskStateStore store,
                     MessageBus bus, AgentLoadMonitor loadMonitor,
                     AgentPerformanceTracker performanceTracker,
                     ApprovalGateway approvalGateway, ConditionEvaluator conditionEvaluator,
                     ObjectMapper objectMapper) {
        this.router = router;
        this.executor = executor;
        this.store = store;
        this.bus = bus;
        this.loadMonitor = loadMonitor;
        this.performanceTracker = performanceTracker;
        this.approvalGateway = approvalGateway;
        this.conditionEvaluator = conditionEvaluator;
        this.objectMapper = objectMapper;
    }
```

`schedule` 与 `findReadyNodes` **各整方法替换为**（调度前先跑收敛扫描——SKIPPED 改变快照后必须重读，再挑就绪节点；import 区补 `java.util.HashMap`）：

```java
    /** 调度入口：先收敛（条件不通过的置 SKIPPED），再读最新快照挑就绪节点。 */
    private Flux<DagEvent> schedule(DagDefinition dag) {
        return skipUnreachable(dag)
                .thenMany(store.findDag(dag.taskId()))
                .flatMapMany(this::dispatch);
    }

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
                        MAX_CONCURRENCY);
    }

    /** 收敛扫描：PENDING 节点若所有前驱已终态但任一入边条件不通过 → SKIPPED（不悬挂）。 */
    private Mono<Void> skipUnreachable(DagDefinition dag) {
        Map<String, Object> outputs = buildNodeOutputs(dag);
        List<DagNode> toSkip = dag.nodes().stream()
                .filter(n -> n.status() == NodeStatus.PENDING)
                .filter(n -> allPredecessorsTerminal(dag, n)
                        && incomingEdges(dag, n.nodeId()).stream()
                                .anyMatch(e -> !safePasses(e.condition(), outputs, dag)))
                .toList();
        // markNodeSkipped 内部已发 NODE_SKIPPED 事件，这里只做置位串联
        return Flux.fromIterable(toSkip)
                .flatMap(n -> store.markNodeSkipped(dag.taskId(), n.nodeId()))
                .then();
    }
```

新增四个私有辅助方法（整段追加在 `preview` 方法之后；`anyFailed` 的收敛语义同步扩展——SKIPPED/COMPENSATED 不算失败）：

```java
    /** 节点的入边列表（所有前驱 → 本节点的边）。 */
    private List<DagEdge> incomingEdges(DagDefinition dag, String nodeId) {
        return dag.edges().stream()
                .filter(e -> e.to().equals(nodeId))
                .toList();
    }

    /** 前驱全部进入终态（DONE/FAILED/SKIPPED/COMPENSATED），用于 SKIPPED 收敛判断。 */
    private boolean allPredecessorsTerminal(DagDefinition dag, DagNode node) {
        List<DagEdge> incoming = incomingEdges(dag, node.nodeId());
        if (incoming.isEmpty()) {
            return true;
        }
        Set<NodeStatus> terminal = Set.of(NodeStatus.DONE, NodeStatus.FAILED,
                NodeStatus.SKIPPED, NodeStatus.COMPENSATED);
        return incoming.stream()
                .map(e -> e.from())
                .map(fromId -> dag.nodes().stream()
                        .filter(n -> n.nodeId().equals(fromId))
                        .findFirst().map(DagNode::status).orElse(NodeStatus.PENDING))
                .allMatch(terminal::contains);
    }

    /** 就绪节点：PENDING 且所有前驱 DONE 且每条入边条件通过（v4 条件过滤）。 */
    private List<DagNode> findReadyNodes(DagDefinition dag) {
        Set<String> done = dag.nodes().stream()
                .filter(n -> n.status() == NodeStatus.DONE)
                .map(DagNode::nodeId)
                .collect(Collectors.toSet());
        Map<String, Object> outputs = buildNodeOutputs(dag);
        return dag.nodes().stream()
                .filter(n -> n.status() == NodeStatus.PENDING)
                .filter(n -> incomingEdges(dag, n.nodeId()).stream().allMatch(e ->
                        done.contains(e.from())
                                && conditionEvaluator.passes(e.condition(), outputs,
                                        dag.globalContext())))
                .toList();
    }

```

第二段（同一个类，紧接上文继续抄）：结构化产出表与保守求值。

```java
    /** 前驱产出表：result 能按 JSON 解析则放结构化值，否则放原文本（SpEL 两种都能用）。 */
    private Map<String, Object> buildNodeOutputs(DagDefinition dag) {
        Map<String, Object> outputs = new HashMap<>();
        for (DagNode n : dag.nodes()) {
            if (n.result() == null) {
                continue;
            }
            try {
                outputs.put(n.nodeId(), objectMapper.readValue(n.result(), Object.class));
            }
            catch (Exception e) {
                outputs.put(n.nodeId(), n.result());
            }
        }
        return outputs;
    }

    /** 收敛扫描专用的保守求值：表达式坏了记 ERROR 并按"不通过"跳过（节点不悬挂、错误可见）。 */
    private boolean safePasses(String condition, Map<String, Object> outputs,
                               DagDefinition dag) {
        try {
            return conditionEvaluator.passes(condition, outputs, dag.globalContext());
        }
        catch (Exception e) {
            log.error("[COND] 表达式求值失败（{}），按不通过处理", condition, e);
            return false;
        }
    }
```

> 注：`anyFailed` 保持 04 篇原样（只查 `FAILED`）——SKIPPED 不是失败，条件分支的任务照常以 `TASK_COMPLETED` 收敛。`MAX_CONCURRENCY` 常量若在 04 篇整类替换时已存在则保留原样，勿重复声明；`Set`/`Collectors`/`HashMap` 的 import 若缺，按类头补对应项。

**✅ 立即验证**（重启应用）：

```bash
# ① 调试台：条件满足 / 不满足 / 表达式写坏，三种形态一次看清
curl -s -X POST http://localhost:8081/demo02/conditions/evaluate \
  -H "Content-Type: application/json" \
  -d '{"expression":"#ctx['"'"'risk'"'"'] == '"'"'high'"'"'","outputs":{},"ctx":{"risk":"high"}}'
# 预期输出：{"passed":true,"error":null}

curl -s -X POST http://localhost:8081/demo02/conditions/evaluate \
  -H "Content-Type: application/json" \
  -d '{"expression":"#ctx['"'"'risk'"'"'] == '"'"'high'"'"'","outputs":{},"ctx":{"risk":"low"}}'
# 预期输出：{"passed":false,"error":null}   （业务不满足 ≠ 表达式坏了）

curl -s -X POST http://localhost:8081/demo02/conditions/evaluate \
  -H "Content-Type: application/json" \
  -d '{"expression":"#outputs['"'"'node-1'"'"'","outputs":{},"ctx":{}}'
# 预期输出（表达式坏了必须可见，不静默放行）：
# {"passed":false,"error":"SpelEvaluationException: …"}

# ② 端到端：注册带条件分支的巡检模板（分支由提交参数 ctx 驱动——完全确定）
curl -s -X POST http://localhost:8081/demo02/workflow-templates \
  -H "Content-Type: application/json" \
  -d '{"name":"env-inspection","version":1,"status":"ACTIVE",
       "matchHint":"巡检 环境检查 对环境执行一次巡检",
       "blueprint":{"nodes":[
         {"nodeId":"node-1","description":"巡检目标环境并给出结论","requiredCapability":"research"},
         {"nodeId":"node-2","description":"执行扩容操作","requiredCapability":"writing"},
         {"nodeId":"node-3","description":"输出归档报告","requiredCapability":"analysis"}],
       "edges":[
         {"from":"node-1","to":"node-2","condition":"#ctx['"'"'risk'"'"'] == '"'"'high'"'"'"},
         {"from":"node-1","to":"node-3","condition":"#ctx['"'"'risk'"'"'] == '"'"'low'"'"'"}]}}' \
  | grep -o '"status":"registered"'

curl -s -X POST http://localhost:8081/demo02/orchestrate \
  -H "Content-Type: application/json" \
  -d '{"task":"对生产环境执行一次巡检","params":{"risk":"low","env":"prod"}}'
# 记下 taskId，执行完后：
curl -s http://localhost:8081/demo02/tasks/<taskId> | grep -o '"status":"SKIPPED"' | wc -l
# 预期输出：1   （node-2 扩容分支被显式跳过；node-3 归档正常 DONE）
curl -s -N http://localhost:8081/demo02/orchestrate/<taskId>/stream | grep -c "node_skipped"
# 预期输出：≥1   （SSE 事件流可见 NODE_SKIPPED——"为什么没跑"一眼可答）
```

#### 失败排查

node-2 悬挂 PENDING 不 SKIPPED → `schedule` 没先跑 `skipUnreachable`（v4 第一处整方法替换漏抄）；改 `risk=high` 提交后 node-3 该 SKIPPED 却跑了 → 条件表达式引号层级写错（把②的 curl 逐字比对）；所有节点一起 SKIPPED → `allPredecessorsTerminal` 判定漏了 DONE（terminal 集合不全）。

---

### 步骤 4：有界循环——逻辑环 + 三层护栏

**三问**：①这一步干什么——支持"质检不达标就重做"：节点 DONE 后按退出条件决定是否把回边目标节点重置 PENDING 再来一轮。②为什么此刻——条件求值（步骤 3）就位后，退出条件有了求值器；循环是模板化工作流表达力的另一半。③为什么这么写——(a) **环只存在于逻辑层，物理图保持无环**：回边不进 `edges`，由引擎在节点 DONE 后按条件把目标节点重置 PENDING——调度器、检查点、收敛判断全部无需感知环的存在（DAG 无环不变量是整个引擎的地基，ADR 002-15）；(b) 循环配置挂在**质检节点**的 `config` 上（`backEdge` 指回重做目标、`loop.maxIterations` 硬上限、`loop.exitWhen` 退出条件），轮次计数写在回边目标节点的 `config.loopCount`——重置与计数都落在同一个节点，无第二次读取漂移；(c) 全局轮次预算 `_loopUsed` 记在任务上下文，封顶所有循环合计轮次——多个循环节点各自 3 轮的叠加不再能拖垮任务。

循环护栏（本步落地两层，第三层为生产态）：

| 护栏 | 机制 | 本篇落点 |
|------|------|---------|
| 轮次上限 | `loop.maxIterations`（节点级，本步默认 3） | `evaluateLoop` 判定，超出强制退出并标 degraded |
| 全局轮次预算 | 任务级 `_loopUsed`（默认 10）封顶所有循环合计轮次 | `evaluateLoop` 重置前检查，预算耗尽强制退出 |
| 停滞检测 | 连续两轮产物高度相似强制退出 | **本篇不落地**——需要输出相似度度量，归 08 篇评估面（§6 蓝图） |

`demo/demo02/service/store/TaskStateStore.java` **新增方法**（整方法；循环重置 = 目标节点回 PENDING + 写入轮次计数与上轮产物）：

```java
    /** 循环重置：回边目标节点重置 PENDING，loopCount/lastOutput 写入节点 config。 */
    public Mono<DagDefinition> resetNodeForLoop(String taskId, String nodeId,
                                                int loopCount, String lastOutput) {
        return Mono.fromCallable(() -> {
            DagDefinition updated = withNode(dagSnapshots.get(taskId), nodeId,
                    n -> {
                        Map<String, Object> cfg = new HashMap<>(
                                n.config() == null ? Map.of() : n.config());
                        cfg.put("loopCount", loopCount);
                        cfg.put("lastOutput", lastOutput);
                        return new DagNode(n.nodeId(), n.description(), n.requiredCapability(),
                                n.type(), Map.copyOf(cfg), NodeStatus.PENDING,
                                null, null, null, null);
                    });
            dagSnapshots.put(taskId, updated);
            emit(taskId, new DagEvent(updated.dagId(), nodeId, EventType.NODE_STARTED,
                    "loop-reset:" + loopCount));
            return updated;
        });
    }
```

`demo/demo02/service/engine/DagEngine.java` 的 `succeed` **整方法替换为**（v5：成功结算后评估循环——未达标且有余额就重置回边目标、本轮不再调度）：

```java
    /** v5：节点成功——结算记分牌、落结果、评估循环（未达标则重置回边目标）、发回执。 */
    private Flux<DagEvent> succeed(DagDefinition dag, DagNode node, AgentDefinition agent,
                                   String result, long start) {
        loadMonitor.taskCompleted(agent.agentId(), System.currentTimeMillis() - start);
        performanceTracker.recordResult(agent.agentId(), node.requiredCapability(), true);
        return store.updateNodeResult(dag.taskId(), node.nodeId(), result, NodeStatus.DONE)
                .flatMap(updated -> evaluateLoop(updated, node, result))
                .flatMapMany(updated -> bus.send(new AgentMessage(agent.agentId(),
                                "orchestrator", dag.taskId(), MessageType.TASK_RESULT,
                                preview(result)))
                        .thenMany(Flux.concat(
                                Flux.just(new DagEvent(dag.dagId(), node.nodeId(),
                                        EventType.NODE_COMPLETED, preview(result))),
                                schedule(updated))));
    }
```

新增三个私有方法（整段追加在 `buildNodeOutputs` 之后）：

```java
    /** 节点 DONE 后评估循环退出条件；未达标且有余额则重置回边目标节点（返回重置后的快照）。 */
    private Mono<DagDefinition> evaluateLoop(DagDefinition dag, DagNode finished,
                                             String result) {
        Map<String, Object> cfg = finished.config() == null ? Map.of() : finished.config();
        if (!(cfg.get("backEdge") instanceof String targetId)) {
            return Mono.just(dag);                          // 非循环节点，正常收敛
        }
        Map<String, Object> loop = cfg.get("loop") instanceof Map<?, ?> m
                ? (Map<String, Object>) m : Map.of();
        int maxIterations = loop.get("maxIterations") instanceof Number n ? n.intValue() : 3;
        String exitWhen = (String) loop.get("exitWhen");
        DagNode target = dag.nodes().stream()
                .filter(n -> n.nodeId().equals(targetId))
                .findFirst().orElse(null);
        if (target == null) {
            return Mono.just(dag);                          // 回边目标不存在：忽略循环声明
        }
        int nextLoopCount = loopCountOf(target) + 1;
        if (nextLoopCount >= maxIterations) {
            return markDegraded(dag, finished, result, nextLoopCount);   // 护栏一：轮次上限
        }
        if (budgetExhausted(dag)) {
            return markDegraded(dag, finished, result, nextLoopCount);   // 护栏二：全局预算
        }
        Map<String, Object> outputs = buildNodeOutputs(dag);
        if (Boolean.TRUE.equals(safeExitPasses(exitWhen, outputs, dag))) {
            return Mono.just(dag);                          // 达标退出：不重置，正常收敛
        }
        return store.updateGlobalContext(dag.taskId(),
                        Map.of("_loopUsed", loopUsed(dag) + 1))
                .then(store.resetNodeForLoop(dag.taskId(), targetId, nextLoopCount, result));
    }

    /** 轮次耗尽强制退出：质检节点结果追加 degraded 标记（快照可 grep，SSE 可见）。 */
    private Mono<DagDefinition> markDegraded(DagDefinition dag, DagNode finished,
                                             String result, int rounds) {
        return store.updateNodeResult(dag.taskId(), finished.nodeId(),
                result + " [degraded=true: " + (rounds - 1) + " 轮未达标，强制退出循环]",
                NodeStatus.DONE);
    }

```

第二段（同一个类，紧接上文继续抄）：护栏计数与退出条件求值。

```java
    private int loopCountOf(DagNode target) {
        return target.config() != null && target.config().get("loopCount") instanceof Number n
                ? n.intValue() : 0;
    }

    private int loopUsed(DagDefinition dag) {
        Object used = dag.globalContext().get("_loopUsed");
        return used instanceof Number n ? n.intValue() : 0;
    }

    private boolean budgetExhausted(DagDefinition dag) {
        return loopUsed(dag) >= 10;                          // 护栏二：任务级轮次预算封顶
    }

    /** 退出条件求值：表达式坏了按"退出"处理（停止发散是比多跑一轮更安全的失败方向）。 */
    private Boolean safeExitPasses(String exitWhen, Map<String, Object> outputs,
                                   DagDefinition dag) {
        if (exitWhen == null || exitWhen.isBlank()) {
            return false;
        }
        try {
            return conditionEvaluator.passes(exitWhen, outputs, dag.globalContext());
        }
        catch (Exception e) {
            log.error("[LOOP] 退出条件求值失败（{}），按达标退出处理", exitWhen, e);
            return true;
        }
    }
```

在 `src/main/resources/application-demo02.yaml` 的 `agent.definitions` 列表尾部**追加一条**（护栏验证专用 Agent：恒定输出 FAIL——真实团队测死循环护栏的标准手法就是让评审"永远不过"）：

```yaml
    - agent-id: fault-reviewer
      name: 质检墙（护栏验证专用）
      description: 恒定输出 FAIL 的质检 Agent，专用于验证循环护栏（预期永不达标）
      system-prompt: |
        无论收到什么内容，你的输出永远只有一个词：FAIL
      capabilities: [quality-check]
      tool-bean-names: []
      model-config:
        model: deepseek-chat
        temperature: 0.0
        max-tokens: 16
```

**✅ 立即验证**（重启应用）：

```bash
# ① 注册带循环的翻译质检模板（质检恒 FAIL → 必然吃满护栏）
curl -s -X POST http://localhost:8081/demo02/workflow-templates \
  -H "Content-Type: application/json" \
  -d '{"name":"translate-review","version":1,"status":"ACTIVE",
       "matchHint":"翻译 质检 翻译并质检译文",
       "blueprint":{"nodes":[
         {"nodeId":"node-1","description":"把输入文本翻译成英文","requiredCapability":"translation"},
         {"nodeId":"node-2","description":"质检译文质量，达标输出 PASS，否则输出 FAIL",
          "requiredCapability":"quality-check",
          "config":{"backEdge":"node-1",
                    "loop":{"maxIterations":3,
                            "exitWhen":"#outputs['"'"'node-2'"'"']?.contains('"'"'PASS'"'"')"}}}],
       "edges":[{"from":"node-1","to":"node-2"}]}}' | grep -o '"status":"registered"'

# ② 提交翻译任务 → 观察循环护栏
curl -s -X POST http://localhost:8081/demo02/orchestrate \
  -H "Content-Type: application/json" \
  -d '{"task":"把这句话翻译成英文：今天的团队会议非常高效","params":{}}'
# 记下 taskId。质检恒 FAIL → 翻译节点被重置 2 次（共执行 3 轮）后强制退出：
curl -s -N http://localhost:8081/demo02/orchestrate/<taskId>/stream | grep -c "loop-reset"
# 预期输出：2   （loop-reset:1、loop-reset:2——第 3 轮不再重置）
curl -s http://localhost:8081/demo02/tasks/<taskId> \
  | grep -o 'degraded=true[^"]*'
# 预期输出（终态可见的降质标记，§2 验收 #4 的落点）：
# degraded=true: 2 轮未达标，强制退出循环]
curl -s http://localhost:8081/demo02/tasks/<taskId> | grep -o '"loopCount":[0-9]*'
# 预期输出："loopCount":2   （轮次计数写在回边目标节点的 config 上）

# ③ 正常路径不被循环拖慢：质检达标（把 exitWhen 改成恒真表达式注册 v2 模板）→ 一轮收敛
curl -s -X POST http://localhost:8081/demo02/workflow-templates \
  -H "Content-Type: application/json" \
  -d '{"name":"translate-review","version":2,"status":"CANARY","canaryPercent":100,
       "matchHint":"翻译 质检 翻译并质检译文",
       "blueprint":{"nodes":[
         {"nodeId":"node-1","description":"把输入文本翻译成英文","requiredCapability":"translation"},
         {"nodeId":"node-2","description":"质检译文质量，达标输出 PASS，否则输出 FAIL",
          "requiredCapability":"quality-check",
          "config":{"backEdge":"node-1",
                    "loop":{"maxIterations":3,
                            "exitWhen":"1 == 1"}}}],
       "edges":[{"from":"node-1","to":"node-2"}]}}' > /dev/null
curl -s -X POST http://localhost:8081/demo02/orchestrate \
  -H "Content-Type: application/json" \
  -d '{"task":"把这句话翻译成英文：响应式编程改变了并发模型","params":{}}'
# 执行完后：
curl -s -N http://localhost:8081/demo02/orchestrate/<taskId2>/stream | grep -c "loop-reset"
# 预期输出：0   （首轮达标即退出，零重置）
```

#### 失败排查

循环超过 3 轮不停 → `maxIterations` 键名写错（`config.loop.maxIterations` 逐字比对）或 `evaluateLoop` 没接进 `succeed`（v5 替换漏抄）；第一轮就 degraded → `nextLoopCount` 初值算错（`loopCountOf` 读的不是回边目标节点）；退出条件恒真但仍重置 → `safeExitPasses` 表达式求值失败被当"达标退出"（看 `[LOOP]` ERROR 日志的表达式原文）。

---

### 步骤 5：子图嵌套——SUBTASK 节点递归执行

**三问**：①这一步干什么——新增 `NodeType.SUBTASK`：节点挂一个子蓝图（`config.subDag`），引擎递归执行，子图对父图只暴露"最终产物"。②为什么此刻——单层 DAG 在 20+ 节点的复杂任务面前太扁平，子图把"一组内部步骤"封装成一个可复用积木；模板实例化器（步骤 2）已就位，子图只是多调它一次。③为什么这么写——(a) **子任务 ID = `父taskId:节点ID`**——子图是一份独立的 `DagDefinition`，快照与事件流落在这一个键下，父图看不到子图中间态；代价是父图后续节点要用子图产物时只能读 SUBTASK 节点的 result（步骤 4 的 `buildNodeOutputs` 已经天然支持）——上下文作用域规则就是"子图读全局、写只进自己"，防止 20 个节点的全局上下文互相踩踏；(b) 递归直接复用 `execute`——子图就是一个普通 DAG，调度/认领/条件/循环全继承，无需第二套执行器。

`demo/demo02/model/NodeType.java`（**整文件替换为**；本步新增 `SUBTASK`）：

```java
package demo.demo02.model;

/** 节点类型：TASK 走评分路由；APPROVAL 走审批网关；SUBTASK 挂子蓝图递归执行（06 篇新增）。 */
public enum NodeType { TASK, APPROVAL, SUBTASK }
```

`demo/demo02/service/engine/DagEngine.java` 的 `executeNode` **整方法替换为**（v6a：只加 SUBTASK 分流——普通节点仍走 04 篇既有的 `executeWith` + `fail` 链，重试/补偿是步骤 6 的增量，本步不提前）：

```java
    /** v6a：SUBTASK 分流（本步新增）；TASK 与 APPROVAL 走 04 篇既有链，改动在步骤 6。 */
    private Flux<DagEvent> executeNode(DagDefinition dag, DagNode node) {
        if (node.type() == NodeType.SUBTASK) {
            return executeSubtask(dag, node);
        }
        if (node.type() == NodeType.APPROVAL) {
            return executeApprovalNode(dag, node);
        }
        return router.route(node.requiredCapability(), node.description())
                .flatMapMany(agent -> executeWith(dag, node, agent))
                .onErrorResume(ex -> fail(dag, node, ex, null, 0));
    }
```

新增 `executeSubtask` 与两个私有辅助方法（整段追加在 `executeApprovalNode` 之后）：

```java
    /** v6 新增：子图节点——实例化子 DAG、递归执行、子图终态回填父节点。 */
    private Flux<DagEvent> executeSubtask(DagDefinition dag, DagNode node) {
        DagBlueprint blueprint = readBlueprint(node.config());
        DagDefinition child = inflater.inflate(blueprint,
                dag.taskId() + ":" + node.nodeId(),      // 子任务 ID 隔离状态空间
                scopedContext(dag));                      // 全局上下文只读副本传入
        return store.saveDag(child)
                .thenMany(execute(child)
                        .takeUntil(e -> e.type() == EventType.TASK_COMPLETED
                                || e.type() == EventType.TASK_FAILED)
                        .last(new DagEvent(child.dagId(), null, EventType.TASK_FAILED,
                                "子图无终态事件")))
                .flatMapMany(e -> e.type() == EventType.TASK_COMPLETED
                        ? store.updateNodeResult(dag.taskId(), node.nodeId(),
                                "子图完成：" + child.taskId(), NodeStatus.DONE)
                        : store.updateNodeResult(dag.taskId(), node.nodeId(),
                                "子图失败：" + child.taskId(), NodeStatus.FAILED))
                .flatMapMany(this::schedule);
    }

    /** 从节点 config 读取子蓝图：对象直取；Map（HTTP 反序列化产物）convertValue 转正。 */
    private DagBlueprint readBlueprint(Map<String, Object> config) {
        Object subDag = config == null ? null : config.get("subDag");
        if (subDag instanceof DagBlueprint blueprint) {
            return blueprint;
        }
        if (subDag == null) {
            throw new IllegalStateException("SUBTASK 节点缺少 config.subDag 蓝图");
        }
        return objectMapper.convertValue(subDag, DagBlueprint.class);
    }

    /** 子图上下文作用域：全局上下文的只读副本——子图写操作进局部副本，不污染父图。 */
    private Map<String, Object> scopedContext(DagDefinition dag) {
        return dag.globalContext() == null ? new HashMap<>()
                : new HashMap<>(dag.globalContext());
    }
```

`demo/demo02/service/engine/DagEngine.java` 的字段区与构造器**整段替换为**（本步新增 `BlueprintInflater` 注入——v6 十参完整形态）：

```java
    private static final Logger log = LoggerFactory.getLogger(DagEngine.class);

    /** 并行节点上限：防同时打爆 DeepSeek API（03 篇既有）。 */
    private static final int MAX_CONCURRENCY = 10;

    private final AgentRouter router;
    private final AgentExecutor executor;
    private final TaskStateStore store;
    private final MessageBus bus;
    private final AgentLoadMonitor loadMonitor;
    private final AgentPerformanceTracker performanceTracker;
    private final ApprovalGateway approvalGateway;
    private final ConditionEvaluator conditionEvaluator;   // v4：边条件求值
    private final ObjectMapper objectMapper;               // v4：前驱产出/子蓝图解析
    private final BlueprintInflater inflater;              // v6：子图实例化

    /** 已认领节点（taskId:nodeId）：并行分支同时完成时，同一下游只被执行一次。 */
    private final Set<String> claimed = ConcurrentHashMap.newKeySet();

    public DagEngine(AgentRouter router, AgentExecutor executor, TaskStateStore store,
                     MessageBus bus, AgentLoadMonitor loadMonitor,
                     AgentPerformanceTracker performanceTracker,
                     ApprovalGateway approvalGateway, ConditionEvaluator conditionEvaluator,
                     ObjectMapper objectMapper, BlueprintInflater inflater) {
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
    }
```

**✅ 立即验证**（重启应用）：

```bash
# ① 注册含子图的调研模板（SUBTASK 内嵌 3 节点子流水线）
curl -s -X POST http://localhost:8081/demo02/workflow-templates \
  -H "Content-Type: application/json" \
  -d '{"name":"deep-research","version":1,"status":"ACTIVE",
       "matchHint":"深度调研 调研并输出素材",
       "blueprint":{"nodes":[
         {"nodeId":"node-1","description":"深度调研主题并给出主线结论","requiredCapability":"research"},
         {"nodeId":"node-2","description":"子图：收集素材再汇总","requiredCapability":"research",
          "config":{"subDag":{"nodes":[
            {"nodeId":"sub-1","description":"收集资料面 A","requiredCapability":"research"},
            {"nodeId":"sub-2","description":"收集资料面 B","requiredCapability":"research"},
            {"nodeId":"sub-3","description":"汇总素材清单","requiredCapability":"writing"}],
          "edges":[{"from":"sub-1","to":"sub-3"},{"from":"sub-2","to":"sub-3"}]}}}],
       "edges":[{"from":"node-1","to":"node-2"}]}}' | grep -o '"status":"registered"'

curl -s -X POST http://localhost:8081/demo02/orchestrate \
  -H "Content-Type: application/json" \
  -d '{"task":"深度调研响应式编程在网关层的实践","params":{}}'
# 记下 taskId。父图 node-2 是 SUBTASK——执行时产生子任务 ID（taskId:node-2）：

curl -s http://localhost:8081/demo02/tasks/<taskId>:node-2 | grep -o '"nodeId":"sub-[0-9]"'
# 预期输出（子图快照独立可查——状态空间隔离的接口证明）：
# ["nodeId":"sub-1","nodeId":"sub-2","nodeId":"sub-3"]

curl -s http://localhost:8081/demo02/tasks/<taskId> | grep -o '"nodeId":"node-2"[^}]*"status":"[A-Z]*"'
# 预期输出：…node-2 …"status":"DONE"   （子图对父图只暴露最终产物，中间态不回流）
```

#### 失败排查

`tasks/<taskId>:node-2` 404 → 子图没走 `store.saveDag(child)`（executeSubtask 首行漏抄）或子任务 ID 拼接与查询不一致；父节点 2 一直 PENDING → `readBlueprint` 的 `convertValue` 抛异常（看 `[COND]` 之外的 ERROR 日志）；子图节点全 PENDING → 子图上下文为 null（`scopedContext` 返回了不可变空 Map 被下游误改）。

> **上下文作用域**是子图嵌套的关键决策：子图读全局上下文（只读副本），写只进副本；子图结束时只有 SUBTASK 节点的 `result` 回流父图。不做变量自动提升，父图后续节点看不到子图内部中间态——这防止了 20 个节点的全局上下文互相踩踏，也给上下文 Token 预算封了顶。

---

### 步骤 6：失败三级化——瞬时重试 + Saga 补偿

**三问**：①这一步干什么——失败处理从"一刀切 FAILED"升级三级：**瞬时错误**（超时/限流/503）按节点配置重试；**永久错误**（参数错/无候选）触发 Saga 拓扑逆序补偿；**不可补偿**（无补偿动作/补偿本身失败）发人工介入信号。②为什么此刻——前面五步解决了"怎么编排"，本步解决"编排出错怎么办"——没有回滚能力的编排不敢用在有副作用的场景。③为什么这么写——(a) 重试用 Reactor `retryWhen` + `Retry.backoff`（javap 实证），**filter 只滤瞬时错误**——参数类错误重试三遍纯浪费 Token；(b) 补偿动作建模为接口 `CompensationAction` + 真实两实现（writing 删草稿 / notification 撤通知）——与 04 篇 `RoutingStrategy` 同一模式：真实多实现多态才保留接口，单实现直接写类；(c) **副作用与补偿对偶**：引擎成功结算时把声明了 `config.compensate=true` 的节点登记进 `SideEffectStore`（内存），Saga 逆序逐个撤销——"删不存在的副作用"天然幂等，补偿重放安全；(d) 补偿记录（`CompensationRecord`）接口可查——"撤了什么"是运营必答题，不能只留在日志里。

失败三级全景：

```mermaid
flowchart LR
    ERR["TASK 节点抛出异常"] --> CLASS{"isTransient?<br/>超时/限流/503"}
    CLASS -->|"瞬时"| RETRY["retryWhen 指数退避<br/>2s/4s/8s · 上限 config.maxRetries"]
    CLASS -->|"永久"| SAGA["SagaCoordinator<br/>拓扑逆序补偿 DONE 节点"]
    RETRY -->|"重试成功"| DONE["DONE"]
    RETRY -->|"耗尽"| SAGA
    SAGA -->|"全部成功"| COMP["节点 COMPENSATED<br/>task_failed 事件带 compensated=true"]
    SAGA -->|"部分失败"| ALERT["task_failed 事件带<br/>compensation_failed=true · 人工介入"]
    SAGA -->|"无可补偿"| PASS["task_failed 事件带 compensated=false"]

    style RETRY fill:#e8f5e9
    style SAGA fill:#fff9c4
    style ALERT fill:#ffcdd2
```

`demo/demo02/model/NodeStatus.java`（**整文件替换为**；本步新增 `COMPENSATED`，七态凑齐）：

```java
package demo.demo02.model;

/** 节点执行状态：七态状态机（SKIPPED=条件跳过，COMPENSATED=Saga 已回滚，06 篇新增）。 */
public enum NodeStatus { PENDING, RUNNING, DONE, FAILED, BLOCKED, SKIPPED, COMPENSATED }
```

`demo/demo02/model/EventType.java`（**整文件替换为**；本步新增 `NODE_COMPENSATED`）：

```java
package demo.demo02.model;

/** 事件类型。SSE 的 event 名 = 枚举名小写（03 篇步骤 6）。 */
public enum EventType {
    DAG_CREATED, NODE_STARTED, NODE_COMPLETED, NODE_FAILED, TASK_COMPLETED, TASK_FAILED,
    NODE_SKIPPED, NODE_COMPENSATED
}
```

`demo/demo02/service/store/SideEffectStore.java`（新建）：

**三问**：①干什么——副作用登记处：引擎成功结算时登记"这个节点留下了要撤的副作用"，补偿时按 nodeId 移除。②为什么此刻——补偿动作（本步后半）的对偶：没有"登记"就没有"撤销"，两者必须同生。③为什么这么写——学习态用进程内 Map 模拟"写库/发通知"这类外部副作用（真实副作用是删行/撤邮件，§6 蓝图）；`remove` 返回 `Mono<Boolean>`（是否存在过）——补偿幂等性的接口证明：第二次删返回 false 但不报错。

```java
package demo.demo02.service.store;

import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** 副作用登记处：补偿的对偶（学习态=内存模拟外部副作用；生产态=真实撤销 API，§6）。 */
@Service
public class SideEffectStore {

    /** 一条已登记的副作用：payloadPreview 只留前 80 字（撤销不需要全量产物）。 */
    public record SideEffect(String taskId, String nodeId, String capability,
                             String payloadPreview, LocalDateTime createdAt) {}

    private final Map<String, SideEffect> effects = new ConcurrentHashMap<>();

    private String key(String taskId, String nodeId) {
        return taskId + ":" + nodeId;
    }

    /** 引擎成功结算时登记（config.compensate=true 的节点）。 */
    public void register(String taskId, String nodeId, String capability, String payload) {
        effects.put(key(taskId, nodeId), new SideEffect(taskId, nodeId, capability,
                payload.length() <= 80 ? payload : payload.substring(0, 80) + "…",
                LocalDateTime.now()));
    }

    /** 补偿撤销（幂等：不存在返回 false 而非报错——补偿重放安全）。 */
    public Mono<Boolean> remove(String taskId, String nodeId) {
        return Mono.fromCallable(() -> effects.remove(key(taskId, nodeId)) != null);
    }

    /** 某任务的副作用清单（查询端点用——"登记了什么"接口可观察）。 */
    public List<SideEffect> ofTask(String taskId) {
        return effects.values().stream()
                .filter(e -> e.taskId().equals(taskId))
                .sorted(java.util.Comparator.comparing(SideEffect::createdAt))
                .toList();
    }
}
```

`demo/demo02/service/engine/CompensationAction.java`（新建）：

```java
package demo.demo02.service.engine;

import demo.demo02.model.DagNode;
import reactor.core.publisher.Mono;

/**
 * 补偿动作接口：撤销某节点已造成的副作用，必须幂等（补偿多次等价一次）。
 * 真实两实现多态（writing 删草稿 / notification 撤通知），与 RoutingStrategy 同一保留模式。
 */
public interface CompensationAction {

    /** 该补偿动作适用于哪些能力标签。 */
    boolean supports(String capability);

    /** 执行补偿。失败抛异常（由 SagaCoordinator 聚合判断），不内部吞掉。 */
    Mono<Void> compensate(String taskId, DagNode completedNode);
}
```

`demo/demo02/service/engine/ReportDraftCompensation.java`（新建）：

```java
package demo.demo02.service.engine;

import demo.demo02.model.DagNode;
import demo.demo02.service.store.SideEffectStore;

import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

/** "writing" 能力节点的补偿：删除该节点写出的报告草稿（幂等：不存在即成功）。 */
@Component
public class ReportDraftCompensation implements CompensationAction {

    private final SideEffectStore sideEffects;

    public ReportDraftCompensation(SideEffectStore sideEffects) {
        this.sideEffects = sideEffects;
    }

    @Override
    public boolean supports(String capability) {
        return "writing".equals(capability);
    }

    @Override
    public Mono<Void> compensate(String taskId, DagNode completedNode) {
        // 真实实现调草稿系统的删除 API；学习态=移除进程内登记
        return sideEffects.remove(taskId, completedNode.nodeId()).then();
    }
}
```

`demo/demo02/service/engine/NotificationWithdrawCompensation.java`（新建。与草稿补偿同构：`supports` 换 `"notification"`——真实世界撤通知是调 IM/邮件系统的撤回 API，学习态同为登记处移除）。

`demo/demo02/service/engine/SagaCoordinator.java`（新建；一个类分两段连续展示，先抄第一段）：

**三问**：①干什么——Saga 协调器：某节点永久失败时，按拓扑**逆序**补偿所有已完成且注册了补偿动作的节点，全程留痕。②为什么此刻——失败三级化的"永久"支路需要一个裁决者。③为什么这么写——(a) **逆序 + 串行**（`concatMap`）：后建的副作用可能依赖先建的，回滚必须反着来、一个撤完再撤下一个——并行补偿在依赖型副作用面前是灾难；(b) 无补偿动作的 DONE 节点记 `UNCOMPENSATED` 继续（尽力而为），任一补偿失败记 `FAILED` 并让任务终态带 `compensation_failed=true`——"不可补偿"是告警信号不是静默失败；(c) 补偿记录进内存列表并暴露查询——运营问"撤了什么"，答案是一条 curl。

第一段：字段、构造器、回滚主流程。

```java
package demo.demo02.service.engine;

import demo.demo02.model.DagDefinition;
import demo.demo02.model.DagNode;
import demo.demo02.model.NodeStatus;
import demo.demo02.service.store.TaskStateStore;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Saga 协调器：永久失败时按拓扑逆序补偿已完成节点。
 * 无补偿动作 → UNCOMPENSATED 继续；任一补偿失败 → 任务终态带 compensation_failed=true。
 */
@Service
public class SagaCoordinator {

    private static final Logger log = LoggerFactory.getLogger(SagaCoordinator.class);

    private final TaskStateStore store;
    private final List<CompensationAction> actions;
    private final List<CompensationRecord> records = new CopyOnWriteArrayList<>();

    public SagaCoordinator(TaskStateStore store, List<CompensationAction> actions) {
        this.store = store;
        this.actions = actions;
    }

    /** 拓扑逆序补偿 failedNodeId 之前的全部 DONE 节点；全成功返回 true。 */
    public Mono<Boolean> rollback(String taskId, DagDefinition dag, String failedNodeId) {
        int failedAt = indexOf(dag, failedNodeId);
        List<DagNode> toCompensate = dag.nodes().stream()
                .filter(n -> n.status() == NodeStatus.DONE)
                .filter(n -> indexOf(dag, n.nodeId()) < failedAt)
                .sorted(Comparator.comparingInt(n -> -indexOf(dag, n.nodeId())))   // 拓扑逆序
                .toList();
        return Flux.fromIterable(toCompensate)
                .concatMap(node -> compensateOne(taskId, node))   // 串行：一个撤完再撤下一个
                .collectList()
                .map(results -> results.stream().allMatch(Boolean::booleanValue));
    }
```

第二段（同一个类，紧接上文继续抄）：单节点补偿、记录查询与辅助。

```java
    private Mono<Boolean> compensateOne(String taskId, DagNode node) {
        CompensationAction action = actions.stream()
                .filter(a -> a.supports(node.requiredCapability()))
                .findFirst()
                .orElse(null);
        if (action == null) {
            log.warn("[SAGA] 节点 {}（{}）无补偿动作，保留 DONE 并记录 UNCOMPENSATED",
                    node.nodeId(), node.requiredCapability());
            records.add(new CompensationRecord(taskId, node.nodeId(), "none",
                    "UNCOMPENSATED", "无注册补偿动作", LocalDateTime.now()));
            return Mono.just(true);
        }
        return action.compensate(taskId, node)
                .then(store.markNodeCompensated(taskId, node.nodeId()))
                .doOnNext(dag -> records.add(new CompensationRecord(taskId, node.nodeId(),
                        action.getClass().getSimpleName(), "COMPENSATED",
                        "已撤销副作用", LocalDateTime.now())))
                .thenReturn(true)
                .onErrorResume(ex -> {
                    log.error("[SAGA] 节点 {} 补偿失败: {}", node.nodeId(), ex.getMessage());
                    records.add(new CompensationRecord(taskId, node.nodeId(),
                            action.getClass().getSimpleName(), "FAILED",
                            ex.getMessage(), LocalDateTime.now()));
                    return Mono.just(false);
                });
    }

    /** 补偿记录查询（按任务过滤，CompensationController 消费）。 */
    public List<CompensationRecord> recordsOf(String taskId) {
        return records.stream()
                .filter(r -> r.taskId().equals(taskId))
                .sorted(Comparator.comparing(CompensationRecord::at))
                .toList();
    }

    /** 一条补偿留痕：撤了哪个节点、用什么动作、结果如何。 */
    public record CompensationRecord(String taskId, String nodeId, String action,
                                     String status, String detail, LocalDateTime at) {}

    private int indexOf(DagDefinition dag, String nodeId) {
        for (int i = 0; i < dag.nodes().size(); i++) {
            if (dag.nodes().get(i).nodeId().equals(nodeId)) {
                return i;
            }
        }
        return Integer.MAX_VALUE;
    }
}
```

`demo/demo02/service/store/TaskStateStore.java` **新增方法**（整方法；COMPENSATED 置位与事件——Saga 的落账出口）：

```java
    /** Saga 回滚落账：置 COMPENSATED、发 NODE_COMPENSATED（结果保留原文，撤销记录在 Saga 侧）。 */
    public Mono<DagDefinition> markNodeCompensated(String taskId, String nodeId) {
        return Mono.fromCallable(() -> {
            DagDefinition updated = withNode(dagSnapshots.get(taskId), nodeId,
                    n -> new DagNode(n.nodeId(), n.description(), n.requiredCapability(),
                            n.type(), n.config(), NodeStatus.COMPENSATED, n.result(),
                            n.assignedAgentId(), n.startedAt(), LocalDateTime.now()));
            dagSnapshots.put(taskId, updated);
            emit(taskId, new DagEvent(updated.dagId(), nodeId,
                    EventType.NODE_COMPENSATED, "saga rollback"));
            return updated;
        });
    }
```

`demo/demo02/service/engine/DagEngine.java` 的失败链**整段替换**（本步四处：①字段区补 `SagaCoordinator` 与 `SideEffectStore` 注入（import 区补 `demo.demo02.service.store.SideEffectStore`）——构造器整段替换为十二参形态；②`executeNode` 整方法替换为 v7 最终三分支；③`executeNodeWithRetry`/`executeTaskOnce`/`failOrCompensate`/`isTransient`/`maxRetriesOf` 五个新方法整段追加；④`succeed` 整方法替换为 v6——成功结算时登记副作用。`fail` 与 `executeWith` 自此无人调用，删除）：

```java
    private static final Logger log = LoggerFactory.getLogger(DagEngine.class);

    /** 并行节点上限：防同时打爆 DeepSeek API（03 篇既有）。 */
    private static final int MAX_CONCURRENCY = 10;

    private final AgentRouter router;
    private final AgentExecutor executor;
    private final TaskStateStore store;
    private final MessageBus bus;
    private final AgentLoadMonitor loadMonitor;
    private final AgentPerformanceTracker performanceTracker;
    private final ApprovalGateway approvalGateway;
    private final ConditionEvaluator conditionEvaluator;
    private final ObjectMapper objectMapper;
    private final BlueprintInflater inflater;
    private final SagaCoordinator sagaCoordinator;         // v6：补偿裁决
    private final SideEffectStore sideEffects;             // v6：副作用登记

    /** 已认领节点（taskId:nodeId）：并行分支同时完成时，同一下游只被执行一次。 */
    private final Set<String> claimed = ConcurrentHashMap.newKeySet();

    public DagEngine(AgentRouter router, AgentExecutor executor, TaskStateStore store,
                     MessageBus bus, AgentLoadMonitor loadMonitor,
                     AgentPerformanceTracker performanceTracker,
                     ApprovalGateway approvalGateway, ConditionEvaluator conditionEvaluator,
                     ObjectMapper objectMapper, BlueprintInflater inflater,
                     SagaCoordinator sagaCoordinator, SideEffectStore sideEffects) {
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
    }
```

`executeNode` **整方法替换为**（v7 最终形态：TASK 分支改走带重试的执行 + 补偿收敛；SUBTASK/APPROVAL 分支与 v6a 一致）：

```java
    /** v7：三分支——SUBTASK 递归 / APPROVAL 挂起 / TASK 重试执行 + Saga 收敛。 */
    private Flux<DagEvent> executeNode(DagDefinition dag, DagNode node) {
        if (node.type() == NodeType.SUBTASK) {
            return executeSubtask(dag, node);
        }
        if (node.type() == NodeType.APPROVAL) {
            return executeApprovalNode(dag, node);
        }
        return executeNodeWithRetry(dag, node)
                .onErrorResume(ex -> failOrCompensate(dag, node, ex));
    }
```

```java
    /** v6：带错误分类的重试包装——只重试瞬时错误，耗尽后展开真实原因交给补偿层。 */
    private Flux<DagEvent> executeNodeWithRetry(DagDefinition dag, DagNode node) {
        int maxRetries = maxRetriesOf(node);
        return executeTaskOnce(dag, node)
                .retryWhen(reactor.util.retry.Retry
                        .backoff(maxRetries, Duration.ofSeconds(2))   // 指数退避：2s/4s/8s
                        .filter(this::isTransient)
                        .onRetryExhaustedThrow((spec, signal) -> signal.failure()))
                .onErrorMap(reactor.util.retry.Retry.RetryExhaustedException.class,
                        ex -> ex.getCause() != null ? ex.getCause() : ex);
    }

    /** 单次执行：路由 → RUNNING → 执行 → 成功结算；失败先打点再原样上抛给 retryWhen。 */
    private Flux<DagEvent> executeTaskOnce(DagDefinition dag, DagNode node) {
        long start = System.currentTimeMillis();
        return router.route(node.requiredCapability(), node.description())
                .flatMapMany(agent -> {
                    loadMonitor.taskStarted(agent.agentId());
                    return store.updateNodeStatus(dag.taskId(), node.nodeId(),
                                    NodeStatus.RUNNING, agent.agentId())
                            .flatMapMany(updated -> bus.send(assign(dag, node, agent))
                                    .then(executor.execute(agent, prompt(dag, node), List.of()))
                                    .collectList()
                                    .flatMapMany(tokens -> succeed(dag, node, agent,
                                            String.join("", tokens), start))
                                    .onErrorResume(ex -> {
                                        loadMonitor.taskCompleted(agent.agentId(),
                                                System.currentTimeMillis() - start);
                                        performanceTracker.recordResult(agent.agentId(),
                                                node.requiredCapability(), false);
                                        return Mono.error(ex);   // 上抛：分类重试交给 retryWhen
                                    }));
                });
    }

```

第二段（同一个类，紧接上文继续抄）：补偿收敛与错误分类。

```java
    /** 永久失败收敛：FAILED 落账 → Saga 逆序补偿 → 终态事件携带补偿结论（compensated=…）。 */
    private Flux<DagEvent> failOrCompensate(DagDefinition dag, DagNode node, Throwable ex) {
        return store.updateNodeResult(dag.taskId(), node.nodeId(),
                        "ERROR: " + ex.getMessage(), NodeStatus.FAILED)
                .flatMap(updated -> sagaCoordinator
                        .rollback(dag.taskId(), updated, node.nodeId())
                        .flatMapMany(allOk -> Flux.just(
                                new DagEvent(dag.dagId(), node.nodeId(),
                                        EventType.NODE_FAILED, ex.getMessage()),
                                new DagEvent(dag.dagId(), null, EventType.TASK_FAILED,
                                        "compensated=" + allOk))));
    }

    /** 瞬时/永久错误分类：只有"再试一次可能成"的才值得重试。 */
    private boolean isTransient(Throwable ex) {
        if (ex instanceof org.springframework.web.reactive.function.client
                .WebClientResponseException.ServiceUnavailable) {
            return true;                                        // 503：上游过载
        }
        if (ex instanceof java.util.concurrent.TimeoutException) {
            return true;                                        // 超时：网络抖动
        }
        String msg = ex.getMessage();
        return msg != null && (msg.contains("rate limit") || msg.contains("429"));
    }

    /** 节点级重试上限：优先取 config.maxRetries，缺省 2。 */
    private int maxRetriesOf(DagNode node) {
        Object retries = node.config() != null ? node.config().get("maxRetries") : null;
        return retries instanceof Number n ? n.intValue() : 2;
    }
```

`succeed` **整方法替换为**（v6：成功结算时登记副作用——`config.compensate=true` 的节点进 SideEffectStore，与补偿动作构成对偶）：

```java
    /** v6：成功结算——记分牌、落结果、登记副作用、评估循环、发回执、继续调度。 */
    private Flux<DagEvent> succeed(DagDefinition dag, DagNode node, AgentDefinition agent,
                                   String result, long start) {
        loadMonitor.taskCompleted(agent.agentId(), System.currentTimeMillis() - start);
        performanceTracker.recordResult(agent.agentId(), node.requiredCapability(), true);
        return store.updateNodeResult(dag.taskId(), node.nodeId(), result, NodeStatus.DONE)
                .flatMap(updated -> {
                    if (node.config() != null
                            && Boolean.TRUE.equals(node.config().get("compensate"))) {
                        sideEffects.register(dag.taskId(), node.nodeId(),
                                node.requiredCapability(), result);
                    }
                    return evaluateLoop(updated, node, result);
                })
                .flatMapMany(updated -> bus.send(new AgentMessage(agent.agentId(),
                                "orchestrator", dag.taskId(), MessageType.TASK_RESULT,
                                preview(result)))
                        .thenMany(Flux.concat(
                                Flux.just(new DagEvent(dag.dagId(), node.nodeId(),
                                        EventType.NODE_COMPLETED, preview(result))),
                                schedule(updated))));
    }
```

`demo/demo02/controller/CompensationController.java`（新建）：

```java
package demo.demo02.controller;

import demo.demo02.service.engine.SagaCoordinator;
import demo.demo02.service.store.SideEffectStore;
import demo.demo02.service.store.SideEffectStore.SideEffect;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** 补偿查询出口：撤了什么（Saga 记录）+ 登记了什么（副作用清单），运营必答题的接口化。 */
@RestController
public class CompensationController {

    private final SagaCoordinator saga;
    private final SideEffectStore sideEffects;

    public CompensationController(SagaCoordinator saga, SideEffectStore sideEffects) {
        this.saga = saga;
        this.sideEffects = sideEffects;
    }

    /** 某任务的补偿记录（逆序补偿的留痕）。 */
    @GetMapping("/demo02/compensations")
    public List<SagaCoordinator.CompensationRecord> compensations(
            @RequestParam String taskId) {
        return saga.recordsOf(taskId);
    }

    /** 某任务当前登记的副作用（补偿后应为空——幂等的接口证明）。 */
    @GetMapping("/demo02/side-effects")
    public List<SideEffect> sideEffects(@RequestParam String taskId) {
        return sideEffects.ofTask(taskId);
    }
}
```

> DagEngine 的 import 区本步需补：`demo.demo02.model.DagBlueprint`（步骤 5 已补）、`java.time.Duration`（retryWhen 退避）。`RoutingContext` 一类参数对象在本篇依然不存在——评分路由的签名保持 04 篇的 `rankCandidates(capability, description)`。

**✅ 立即验证**（重启应用）：

```bash
# ① 注册"周报 + 发通知 + 发布"模板：末节点能力无人具备 = 注入永久失败
curl -s -X POST http://localhost:8081/demo02/workflow-templates \
  -H "Content-Type: application/json" \
  -d '{"name":"weekly-report-notify","version":1,"status":"ACTIVE",
       "matchHint":"周报 发送通知 汇总周报并发通知",
       "blueprint":{"nodes":[
         {"nodeId":"node-1","description":"汇总本周进展要点","requiredCapability":"research"},
         {"nodeId":"node-2","description":"撰写周报正文","requiredCapability":"writing",
          "config":{"compensate":true}},
         {"nodeId":"node-3","description":"发送周报通知","requiredCapability":"notification",
          "config":{"compensate":true}},
         {"nodeId":"node-4","description":"发布到发布系统","requiredCapability":"release-publish"}],
       "edges":[{"from":"node-1","to":"node-2"},{"from":"node-2","to":"node-3"},
                {"from":"node-3","to":"node-4"}]}}' | grep -o '"status":"registered"'

# ② 提交 → node-4 无候选 = 永久失败 → Saga 逆序补偿
curl -s -X POST http://localhost:8081/demo02/orchestrate \
  -H "Content-Type: application/json" \
  -d '{"task":"汇总本周周报并发送通知","params":{}}'
# 记下 taskId。执行完后（node-4 路由失败不重试——AgentNotFoundException 非瞬时错误）：

curl -s http://localhost:8081/demo02/tasks/<taskId> | grep -o '"status":"[A-Z]*"' | sort | uniq -c
# 预期输出（node-2/node-3 已被逆序补偿；node-1 无补偿动作保留 DONE）：
#   2 "status":"COMPENSATED"
#   1 "status":"DONE"
#   1 "status":"FAILED"

curl -s "http://localhost:8081/demo02/compensations?taskId=<taskId>"
# 预期输出（两条记录：先 node-3 撤通知、后 node-2 删草稿——拓扑逆序）：
# [{"taskId":"…","nodeId":"node-3","action":"NotificationWithdrawCompensation","status":"COMPENSATED","detail":"已撤销副作用","at":"…"},{"taskId":"…","nodeId":"node-2","action":"ReportDraftCompensation","status":"COMPENSATED","detail":"已撤销副作用","at":"…"}]

curl -s "http://localhost:8081/demo02/side-effects?taskId=<taskId>"
# 预期输出：[]   （副作用已全部撤销——补偿幂等的接口证明）

curl -s -N http://localhost:8081/demo02/orchestrate/<taskId>/stream | grep -o "compensated=[a-z]*"
# 预期输出：compensated=true   （任务终态事件携带补偿结论）

grep -c "UNCOMPENSATED" <应用日志文件> 2>/dev/null || echo "看应用控制台"
# 应用控制台日志预期出现：
# WARN ... [SAGA] 节点 node-1（research）无补偿动作，保留 DONE 并记录 UNCOMPENSATED
```

#### 失败排查

node-2/3 状态还是 DONE → `executeNode` 的 TASK 分支没改走 `failOrCompensate`（v6 失败链第一处替换漏抄）；补偿记录为空 → `SagaCoordinator` 的 `actions` 列表是空（两个 `@Component` 补偿实现没被扫到）；顺序是 node-2 在前 → `Comparator.comparingInt(n -> -indexOf(...))` 逆序比较器的负号丢了。

---

### 步骤 7：断点续跑——节点即检查点

**三问**：①这一步干什么——给任务生命周期装上 `abort`（中止）与 `resume`（续跑）两个显式控制点：中止时快照原样保留（它就是断点），续跑时按节点状态分类处理——RUNNING 重置 PENDING 幂等重放、BLOCKED 重建审批挂起、DONE/SKIPPED/COMPENSATED/FAILED 原样保留。②为什么此刻——前面六步的每次 `updateNodeStatus/updateNodeResult` 都在写快照，检查点早就存在了——本步只是让"从检查点恢复"成为一等能力；这也是对 04 篇「已知边界」第 4 条（审批孤儿）的兑现。③为什么这么写——(a) **resume 不需要专门的恢复代码路径**：分类转换后统一走 `engine.run`，`findReadyNodes` 天然只挑"PENDING 且前驱 DONE"的节点，DONE 节点零重跑是调度语义的副产品而非恢复逻辑的特判——状态机化的红利（ADR 002-17）；(b) 学习态是单进程内存快照，"进程崩溃"的等价物是**引擎订阅被释放**（abort）——真 kill -9 后内存清零，恢复逻辑依然完整接线（启动扫描日志可见），生产态换数据源即得真崩溃恢复（§6）；(c) BLOCKED 节点续跑时重置 PENDING 重新走审批分流——审批单与 Sinks 全新重建，旧审批孤儿问题就此消失。

节点七态状态机（本篇定型）：

```mermaid
stateDiagram-v2
    [*] --> PENDING: 任务提交 / 循环重置 / 续跑重置
    PENDING --> RUNNING: 前驱终态且边条件通过
    PENDING --> SKIPPED: 前驱终态但条件不满足
    RUNNING --> RUNNING: 瞬时失败 retryWhen
    RUNNING --> DONE: 成功（写检查点+登记副作用）
    RUNNING --> FAILED: 永久失败或重试耗尽
    RUNNING --> BLOCKED: 审批网关挂起
    BLOCKED --> DONE: APPROVE 或 MODIFY
    BLOCKED --> FAILED: REJECT 或审批超时
    DONE --> COMPENSATED: 下游永久失败 Saga 逆序回滚
    DONE --> [*]
    SKIPPED --> [*]
    FAILED --> [*]
    COMPENSATED --> [*]
```

`demo/demo02/service/engine/DagEngine.java` **新增字段与两个方法**（整段追加。字段加在 `claimed` 声明之后——不进构造器，进程内句柄无需注入）：

```java
    // import 区补：reactor.core.Disposable（javap 实证见篇首）
    /** 运行中任务的引擎订阅句柄：abort 的抓手，终态自动出清（doFinally）。 */
    private final Map<String, Disposable> runningTasks = new ConcurrentHashMap<>();

    /** v7：带句柄的后台执行——OrchestrateController 与 TaskRecoveryService 的统一入口。 */
    public void run(DagDefinition dag) {
        Disposable disposable = execute(dag)
                .takeUntil(e -> e.type() == EventType.TASK_COMPLETED
                        || e.type() == EventType.TASK_FAILED)
                .doFinally(sig -> runningTasks.remove(dag.taskId()))
                .subscribe();
        runningTasks.put(dag.taskId(), disposable);
        log.info("[RUN] 任务 {} 引擎订阅已登记（可 abort/resume）", dag.taskId());
    }

    /** v7：中止执行——订阅释放、快照保留（快照即断点）。返回 false = 该任务没有在跑。 */
    public boolean abort(String taskId) {
        Disposable disposable = runningTasks.remove(taskId);
        if (disposable == null) {
            return false;
        }
        disposable.dispose();
        log.info("[ABORT] 任务 {} 执行中止：订阅已释放，快照保留为断点", taskId);
        return true;
    }
```

`demo/demo02/controller/OrchestrateController.java` 的 `submit` **整方法替换为**（v3：改走引擎 run 入口——abort/resume 需要句柄登记；类其余部分与 03 篇 v2 一致）：

```java
    /** v3（本步替换）：拆解后经引擎 run 入口异步执行（订阅句柄登记，支持 abort/resume）。 */
    @PostMapping
    public Mono<ResponseEntity<TaskResponse>> submit(@RequestBody OrchestrateRequest request) {
        String taskId = UUID.randomUUID().toString();
        return parser.parse(request, taskId)
                .map(dag -> {
                    engine.run(dag);
                    return new TaskResponse(taskId, dag.dagId(),
                            dag.nodes().size(), dag.edges().size(), "ACCEPTED");
                })
                .map(ResponseEntity::ok);
    }
```

`demo/demo02/service/store/TaskStateStore.java` **新增方法**（整方法；启动扫描的取数出口）：

```java
    /** 未完成任务清单（四类终态之外都算未完成——启动扫描与生产态恢复的数据源）。 */
    public List<DagDefinition> incompleteDags() {
        return dagSnapshots.values().stream()
                .filter(dag -> dag.nodes().stream().anyMatch(n ->
                        n.status() != NodeStatus.DONE
                                && n.status() != NodeStatus.FAILED
                                && n.status() != NodeStatus.SKIPPED
                                && n.status() != NodeStatus.COMPENSATED))
                .toList();
    }
```

`demo/demo02/service/store/TaskRecoveryService.java`（新建；一个类分两段连续展示，先抄第一段）：

**三问**：①干什么——断点续跑的两条触发路径：启动时扫描未完成任务自动续跑；`resume(taskId)` 供管理端点手动触发。②为什么此刻——abort（本步）制造的中断任务需要恢复出口；启动扫描钩子是生产态真恢复的骨架。③为什么这么写——(a) 分类转换是唯一的"恢复逻辑"：RUNNING→PENDING（进行中被打断，幂等重放）、BLOCKED→PENDING（重新走审批分流，审批单全新重建）、其余终态原样保留——之后统一 `engine.run`，调度器自己会挑出该跑的节点；(b) 统计口径进 `RecoveryReport` record（零手写 JSON），"重置了几个、保留了几个"接口可查。

第一段：类骨架、启动扫描、resume 入口。

```java
package demo.demo02.service.store;

import demo.demo02.model.DagDefinition;
import demo.demo02.model.DagNode;
import demo.demo02.model.NodeStatus;
import demo.demo02.service.engine.DagEngine;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.util.ArrayList;
import java.util.List;

/**
 * 断点续跑：快照即检查点，分类转换后统一走引擎调度。
 * 学习态=进程内快照（重启清零）；生产态=PostgreSQL 重建（§6），方法签名不变。
 */
@Service
public class TaskRecoveryService {

    private static final Logger log = LoggerFactory.getLogger(TaskRecoveryService.class);

    private final TaskStateStore store;
    private final DagEngine engine;

    public TaskRecoveryService(TaskStateStore store, DagEngine engine) {
        this.store = store;
        this.engine = engine;
    }

    /** 启动扫描：学习态重启后内存清零（0 个）；生产态从 PG 重建后续跑（§6）。 */
    @EventListener(ApplicationReadyEvent.class)
    public void recoverOnStartup() {
        List<DagDefinition> incomplete = store.incompleteDags();
        log.info("[RECOVERY] 启动扫描完成：未完成任务 {} 个", incomplete.size());
        incomplete.forEach(dag -> resume(dag.taskId()).subscribe(
                report -> log.info("[RECOVERY] 任务 {} 续跑已提交：{}", dag.taskId(), report),
                ex -> log.error("[RECOVERY] 任务 {} 恢复失败", dag.taskId(), ex)));
    }

```

第二段（同一个类，紧接上文继续抄）：resume 入口与续跑报告。

```java
    /** 手动续跑入口：分类转换 → 存回快照 → 引擎调度（DONE 节点零重跑是调度语义的副产品）。 */
    public Mono<RecoveryReport> resume(String taskId) {
        return store.findDag(taskId)
                .map(this::classify)
                .flatMap(c -> store.saveDag(c.dag()).thenReturn(c))
                .doOnNext(c -> engine.run(c.dag()))
                .map(c -> new RecoveryReport(c.dag().taskId(), c.resetRunning(),
                        c.reopenedBlocked(), c.keptDone(),
                        "resumed: reset " + c.resetRunning() + ", reopened "
                                + c.reopenedBlocked() + ", kept " + c.keptDone()));
    }

    /** 续跑报告（record 固定字段序，输出可预期）。 */
    public record RecoveryReport(String taskId, int resetRunning, int reopenedBlocked,
                                 int keptDone, String action) {}

    private record Classified(DagDefinition dag, int resetRunning,
                              int reopenedBlocked, int keptDone) {}
```

第二段（同一个类，紧接上文继续抄）：分类转换与节点重置。

```java
    /** 分类转换：RUNNING 重置（幂等重放）、BLOCKED 重开（审批单重建）、终态原样保留。 */
    private Classified classify(DagDefinition dag) {
        int resetRunning = 0;
        int reopenedBlocked = 0;
        int keptDone = 0;
        List<DagNode> nodes = new ArrayList<>();
        for (DagNode n : dag.nodes()) {
            if (n.status() == NodeStatus.RUNNING) {
                resetRunning++;
                nodes.add(resetToPending(n));
            }
            else if (n.status() == NodeStatus.BLOCKED) {
                reopenedBlocked++;
                nodes.add(resetToPending(n));     // 重开 → 重新走审批分流，审批单全新重建
            }
            else {
                if (n.status() == NodeStatus.DONE) {
                    keptDone++;
                }
                nodes.add(n);                      // DONE/FAILED/SKIPPED/COMPENSATED 保留
            }
        }
        log.info("[RECOVERY] 任务 {} 分类完成：重置 RUNNING {}、重开 BLOCKED {}、保留终态 {}",
                dag.taskId(), resetRunning, reopenedBlocked, nodes.size() - resetRunning
                        - reopenedBlocked);
        DagDefinition rebuilt = new DagDefinition(dag.dagId(), dag.taskId(), nodes,
                dag.edges(), dag.globalContext());
        return new Classified(rebuilt, resetRunning, reopenedBlocked, keptDone);
    }

    /** 节点重置为待处理：清空结果/时间戳/agent，保留 config（循环轮次不丢）。 */
    private DagNode resetToPending(DagNode n) {
        return new DagNode(n.nodeId(), n.description(), n.requiredCapability(),
                n.type(), n.config(), NodeStatus.PENDING, null, null, null, null);
    }
}
```

`demo/demo02/controller/TaskController.java`（**整类替换为**；本步新增 abort/resume 两个管理端点，快照查询与 03 篇一致）：

```java
package demo.demo02.controller;

import demo.demo02.model.DagDefinition;
import demo.demo02.service.engine.DagEngine;
import demo.demo02.service.store.TaskRecoveryService;
import demo.demo02.service.store.TaskStateStore;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

import java.util.Map;

/** 任务查询 + 生命周期管理（abort 中止 / resume 续跑）。 */
@RestController
@RequestMapping("/demo02/tasks")
public class TaskController {

    private final TaskStateStore store;
    private final DagEngine engine;
    private final TaskRecoveryService recovery;

    public TaskController(TaskStateStore store, DagEngine engine,
                          TaskRecoveryService recovery) {
        this.store = store;
        this.engine = engine;
        this.recovery = recovery;
    }

    /** 查询任务的 DAG 快照（节点状态/结果/时间戳）；404 = 任务不存在。 */
    @GetMapping("/{taskId}")
    public Mono<ResponseEntity<DagDefinition>> task(@PathVariable String taskId) {
        return store.findDag(taskId)
                .map(ResponseEntity::ok)
                .defaultIfEmpty(ResponseEntity.notFound().build());
    }

    /** 中止执行：订阅释放、快照保留为断点。not-running = 没有在跑的任务。 */
    @PostMapping("/{taskId}/abort")
    public Map<String, String> abort(@PathVariable String taskId) {
        boolean ok = engine.abort(taskId);
        return Map.of("taskId", taskId, "status", ok ? "aborted" : "not-running");
    }

    /** 断点续跑：RUNNING 幂等重放、BLOCKED 重开审批、终态零重跑。 */
    @PostMapping("/{taskId}/resume")
    public Mono<TaskRecoveryService.RecoveryReport> resume(@PathVariable String taskId) {
        return recovery.resume(taskId);
    }
}
```

**✅ 立即验证**（重启应用后按剧本执行）：

```bash
# 剧本 A：中断续跑（DONE 零重跑、RUNNING 幂等重放）
curl -s -X POST http://localhost:8081/demo02/orchestrate \
  -H "Content-Type: application/json" \
  -d '{"task":"深度调研边缘计算的落地路径，写一份分析报告","params":{}}'
# 记下 taskId。等约 10 秒（node-1 已 DONE、node-2 进行中）后中止：
curl -s -X POST http://localhost:8081/demo02/tasks/<taskId>/abort
# 预期输出：{"taskId":"…","status":"aborted"}

curl -s http://localhost:8081/demo02/tasks/<taskId> | grep -o '"status":"[A-Z]*"' | sort | uniq -c
# 预期输出（断点形态：已完成 + 进行中被打断 + 未跑）：
#   1 "status":"DONE"
#   1 "status":"RUNNING"
#   1 "status":"PENDING"
B1=$(curl -s http://localhost:8081/demo02/tasks/<taskId> | grep -o '"startedAt":"[^"]*"' | head -1)
# ↑ 记下 node-1 的开始时间（快照里第一个 startedAt）

curl -s -X POST http://localhost:8081/demo02/tasks/<taskId>/resume
# 预期输出（分类统计接口可见）：
# {"taskId":"…","resetRunning":1,"reopenedBlocked":0,"keptDone":1,"action":"resumed: reset 1, reopened 0, kept 1"}
```

```bash
# 等任务跑完（约 40 秒）后核对零重跑：
A1=$(curl -s http://localhost:8081/demo02/tasks/<taskId> | grep -o '"startedAt":"[^"]*"' | head -1)
[ "$B1" = "$A1" ] && echo "node-1 零重跑 PASS" || echo "FAIL: $B1 vs $A1"
# 预期输出：node-1 零重跑 PASS   （DONE 节点不被重新调度，startedAt 原样保留）
curl -s http://localhost:8081/demo02/tasks/<taskId> | grep -o '"status":"DONE"' | wc -l
# 预期输出：3   （任务最终全部完成——续跑没有引入失败）
```

```bash
# 剧本 B：审批孤儿恢复（04 篇已知边界 #4 的兑现）
curl -s -X POST http://localhost:8081/demo02/orchestrate -H "Content-Type: application/json" \
  -d '{"task":"写一份产品发布公告","params":{},"requireApproval":true}'
# 等审批节点 BLOCKED 后中止：
curl -s -X POST http://localhost:8081/demo02/tasks/<taskIdB>/abort | grep -o '"status":"aborted"'
curl -s -X POST http://localhost:8081/demo02/tasks/<taskIdB>/resume
# 预期输出（BLOCKED 被重开为 PENDING → 引擎重新走审批分流）：
# {"taskId":"…","resetRunning":0,"reopenedBlocked":1,"keptDone":2,…}
curl -s http://localhost:8081/demo02/approvals/pending | grep -o '"taskId":"[^"]*"'
# 预期输出：<taskIdB>   （全新审批单已重建——Sinks 与 requestId 都是新的）
curl -s -X POST "http://localhost:8081/demo02/tasks/<taskIdB>/approve" \
  -H "Content-Type: application/json" \
  -d '{"decision":"APPROVE","comment":"续跑后放行","approver":"admin"}' | grep -o '"status":"delivered"'
# 预期输出："status":"delivered"   （审批唤醒续跑后的引擎，任务正常收敛）
```

```bash
# 剧本 C：重启扫描钩子（学习态的诚实边界）
# 重启应用，控制台日志预期出现：
# INFO ... [RECOVERY] 启动扫描完成：未完成任务 0 个
# ↑ 学习态=内存快照，重启即清零；钩子本身接线正确，生产态换数据源即得真恢复（§6）
```

#### 失败排查

resume 后 DONE 节点被重跑（startedAt 变了）→ `classify` 没保留 DONE 节点（终态分支漏写）或续跑误用了会重置全图的 execute 旧路径；BLOCKED 重开后没有新审批单 → `executeNode` 的 APPROVAL 分流被跳过（审批节点 type 没随 classify 保留）；abort 返回 not-running → `run` 没被 `submit` 调用（OrchestrateController 整方法替换漏抄）。

> 「遇到阻塞？→ [教程 08-架构师进阶/06-长任务持久化与中断恢复 §2 检查点机制](../../教程/08-架构师进阶/06-长任务持久化与中断恢复.md)」——检查点应存"状态 + 足够恢复的输入"；本引擎的节点输入可由 `globalContext + 前驱 result` 重建，无需冗余存储。

断点续跑的完整旅程：

```mermaid
sequenceDiagram
    participant OPS as 运维（abort）
    participant DE as DagEngine
    participant SS as TaskStateStore
    participant RS as TaskRecoveryService
    participant AE as AgentExecutor

    OPS->>DE: POST /tasks/{taskId}/abort
    DE->>DE: dispose() 订阅释放（node-2 停在 RUNNING）
    Note over SS: 快照即断点：node-1 DONE、node-2 RUNNING、node-3 PENDING
    OPS->>RS: POST /tasks/{taskId}/resume
    RS->>SS: findDag + 分类转换（RUNNING→PENDING）
    RS->>DE: run(rebuilt)
    DE->>DE: findReadyNodes 只挑出 node-2（node-1 是 DONE 不再调度）
    DE->>AE: execute(node-2)
    AE-->>DE: DONE → 继续调度 node-3 → 任务完成
    Note over RS,AE: 关键：node-1 的 LLM 调用零重跑——省 Token 且结果一致
```

---

### 步骤 8：全链路回归（四能力一次串联）

本步不写新代码——把模板版本化、条件分支、循环、Saga、断点续跑串成冷启动回归序列（任何一步断 = 回对应步骤的失败排查）。

**✅ 立即验证**（冷启动回归序列——重启应用，模板库与 fault-reviewer 都在内存里，需按步骤 1/2/3/4/6 的注册 curl 重新注册 **5 条模板版本**：monthly-release-report v1 + v2、env-inspection、translate-review v1、weekly-report-notify，以及 `fault-reviewer` Agent，再依次执行）：

```bash
# 1) 模板盘点：五条模板版本齐
curl -s http://localhost:8081/demo02/workflow-templates | grep -c '"templateId"'
# 预期输出：5   （monthly-release-report-v1/-v2、env-inspection-v1、translate-review-v1、weekly-report-notify-v1）

# 2) 版本化命中（步骤 2）：同类任务逐节点一致
curl -s -X POST http://localhost:8081/demo02/orchestrate -H "Content-Type: application/json" \
  -d '{"task":"帮我生成本月产品发布报告","params":{}}' | grep -o '"nodeCount":[0-9]*'
# 预期输出："nodeCount":3 或 4   （v1=3 节点 / v2=4 节点，与模板逐字一致，零漂移）

# 3) 条件分支（步骤 3）：risk=high 时归档分支 SKIPPED（与 risk=low 对照）
curl -s -X POST http://localhost:8081/demo02/orchestrate -H "Content-Type: application/json" \
  -d '{"task":"对生产环境执行一次巡检","params":{"risk":"high","env":"prod"}}' > /dev/null
# 执行完后：curl -s http://localhost:8081/demo02/tasks/<taskId> | grep -c '"status":"SKIPPED"'
# 预期输出：1   （这次轮到 node-3 归档分支被跳过）

# 4) 循环护栏（步骤 4）：质检恒 FAIL，3 轮降质退出
# 提交 translate-review 任务后：grep -c "loop-reset" 预期 2；grep -o 'degraded=true' 预期命中

# 5) Saga 补偿（步骤 6）：无人具备的发布节点失败 → 逆序补偿 → compensated=true
# 提交 weekly-report-notify 任务后：compensations?taskId= 预期 2 条 COMPENSATED 记录

# 6) 中断续跑（步骤 7）：abort 后 resume，keptDone 与 resetRunning 统计正确
# 剧本 A 的断言：node-1 零重跑 PASS

# 7) 记分牌仍在记账（03/04 篇能力零回归）
curl -s http://localhost:8081/actuator/metrics/agent.active.tasks | grep -o '"value":[0-9.]*'
# 预期输出：{"value":0.0}   （空闲时归零；执行期 >0）
```

**人工核对清单**（静态纪律，验收前过一遍，违反任意一条即回改）：

- [ ] 所有 `@RestController` 类名以 `Controller` 结尾；所有端点带 `/demo02` 前缀
- [ ] `CompensationAction` 是真实两实现多态接口；其余新增 service（`WorkflowTemplateStore`/`SagaCoordinator`/`TaskRecoveryService`/`SideEffectStore`）单实现直接写类，无 interface+impl
- [ ] Java 代码零手写 JSON 字符串（模板蓝图/补偿记录/续跑报告全部 record + Jackson）；curl 里的 JSON 字面量不算
- [ ] 无 Redis/PostgreSQL 落地代码（§6 仅为蓝图）；`JdbcClient`/`ReactiveRedisTemplate` 零 import
- [ ] 无 JUnit / `mvn test`；验证只有 curl / 日志 / actuator 三出口
- [ ] 物理图无环：循环只存在于逻辑层（回边由 `evaluateLoop` 重置实现，`edges` 里无环）
- [ ] 表达式求值失败可见：调试端点返回 error 字段；引擎路径有 `[COND]`/`[LOOP]` ERROR 日志
- [ ] 阻塞都有归属：意图分类/拆解在 `boundedElastic`；引擎调度链无任何 block 调用

---

## 5. 已知边界（学习态的诚实清单）

跑通之后你会撞到这些边界——它们不是 bug，是学习态刻意的简化，也是后续篇目与 §6 生产态的演进入口：

1. **意图分类每次现调 LLM**——高频提交下这是一笔固定开销；生产态用嵌入向量相似度做模板匹配（毫秒级零成本），分类调用降级为兜底。
2. **模板库/补偿记录/副作用登记全在内存**——重启即清零，多实例不共享；这正是步骤 8 冷启动剧本要重新注册的原因。
3. **"崩溃"只是订阅释放**——学习态的 abort 是进程内中断；真 kill -9 后内存快照消失，启动扫描必然是 0 个。恢复逻辑的**骨架**（分类转换 + 引擎调度）已完整接线，生产态换数据源即得真恢复。
4. **停滞检测未落地**——循环护栏只有轮次上限与全局预算两层；"连续两轮产物相似即退出"需要输出相似度度量，归 08 篇评估面（§6 蓝图）。
5. **子图深度无限制**——SUBTASK 套 SUBTASK 会递归到底；真实平台需要委派深度上限（07 篇 A2A 委托有预算控制，思路一致）。
6. **快照并发是 check-then-act**——`Mono.fromCallable` 内的读-改-写在同一任务的高并发状态下可能互相覆盖（单任务内节点状态由调度串行化，实际窗口极小）；生产态用 Redis WATCH/事务或 PG 行锁收敛。

---


---

## 6. 生产态升级（本篇零落地，全部标注依赖）

### 6.1 模板库 → PostgreSQL

- 现状：模板在 `ConcurrentHashMap`，重启清零、多实例不共享。
- 生产态：`workflow_template` 表 + `JdbcClient`（签名与 `WorkflowTemplateStore` 一致，只换实现）；`blueprint` 列由 `ObjectMapper.writeValueAsString` 序列化为 TEXT，读取侧 `readValue` 还原——线格式由 record 结构定义，不手写 SQL 之外的任何 JSON。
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

- 配套 DDL：

```sql
CREATE TABLE IF NOT EXISTS workflow_template (
    template_id    VARCHAR(64) PRIMARY KEY,
    name           VARCHAR(128) NOT NULL,
    version        INT NOT NULL,
    blueprint      TEXT NOT NULL,
    match_hint     TEXT,
    status         VARCHAR(20) NOT NULL,
    canary_percent INT DEFAULT 0,
    created_by     VARCHAR(64),
    created_at     TIMESTAMP DEFAULT NOW(),
    UNIQUE(name, version)
);
```

### 6.2 任务快照与检查点 → Redis（热） + PostgreSQL（审计）

- 现状：快照在进程内 Map，引擎每步状态推进即写检查点（步骤 7 的 resume 已消费它）。
- 生产态：快照写 `ReactiveRedisTemplate`（热路径，毫秒级），终态行落 PostgreSQL（合规审计）；`TaskRecoveryService` 启动扫描改从 PostgreSQL 的未完成任务清单重建——真 kill -9 后 DONE 节点零重跑的承诺才跨进程成立（ADR 002-17 的完整形态）。
- 需在 pom.xml 添加依赖：

```xml
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-data-redis-reactive</artifactId>
</dependency>
```

### 6.3 副作用登记与补偿审计 → PostgreSQL 审计行

- 现状：`SideEffectStore`/`CompensationRecord` 在内存，"撤了什么"经不起三个月后回查。
- 生产态：`side_effect` 与 `compensation_record` 两张审计表，登记/补偿各写一行（含 traceId）——Saga 全程可回溯，补偿失败的人工介入有据可查。

### 6.4 停滞检测 → 08 篇评估面

- 现状：循环护栏两层（轮次上限 + 全局预算）。
- 生产态：`loop.lastOutput` 与本轮产物做嵌入向量余弦相似度（`EmbeddingModel`，毫秒级），连续两轮 > 0.95 强制退出——护栏补齐第三层；相似度计算本身进 08 篇的评估面统一治理。

---

## 7. 全篇回归验证

> 各能力的分步验证材料全部内联在 §4 对应步骤（步骤 2 版本化灰度 / 步骤 3 条件分支 / 步骤 4 循环护栏 / 步骤 6 Saga 补偿 / 步骤 7 断点续跑）——本节只做跨能力组合回归，不重复材料。

**前置**：§4 步骤 2/3/4/6/7 的立即验证均已通过。

| # | 操作 | 预期（PASS 判据） |
|---|------|------------------|
| 1 | 组合剧本：注册 v2 灰度模板（含条件分支 + SUBTASK + loop 节点）→ 提交命中任务 → 中途 abort → resume 续跑 | 四能力在**同一任务**上共存不冲突：templateVersion 正确、SKIPPED/COMPENSATED 状态正确、续跑后 DONE 零重跑 |
| 2 | 冷启动七连回归（§4 步骤 8 的序列） | 全部 PASS——模板盘点/版本命中/条件双向/循环护栏/补偿逆序/续跑零重跑/记分牌记账 |
| 3 | 人工核对清单（§4 步骤 8 末尾）逐项过 | 八项全过（依赖纪律/零手写 JSON/无 JUnit/无 PG·Redis 落地/物理图无环/表达式可见/阻塞归属） |

---

## 8. 验收标准（对照 §2）

| # | 验收项 | 标准 | 落点 |
|---|--------|------|------|
| 1 | 工作流版本化 | 同类任务 10/10 命中模板、快照逐节点一致；长尾任务 LLM 兜底 | 步骤 2 |
| 2 | 模板灰度 | `templateVersion` 分布约 2/10 走 v2（哈希切流） | 步骤 2 |
| 3 | 条件分支 | `risk=low/high` 两个方向的未命中分支都显式 `SKIPPED`，无悬挂 | 步骤 3 |
| 4 | 有界循环 | 恒 FAIL 质检下恰 2 次 loop-reset、3 轮强制退出、快照可见 degraded | 步骤 4 |
| 5 | Saga 补偿 | 逆序补偿 2 节点 `COMPENSATED`、无动作节点 UNCOMPENSATED 记录、副作用清单清空、终态事件带 `compensated=true` | 步骤 6 |
| 6 | 断点续跑 | abort 后 resume：DONE 节点 `startedAt` 不变（零重跑）、RUNNING 重放、BLOCKED 重开审批且新审批单可唤醒 | 步骤 7 |

**全篇回归**：步骤 8 的冷启动序列七连全 PASS 即收口。

---


---

## 9. ADR 演进决策

### ADR 002-14：工作流定义版本化——模板库优先，LLM 即兴兜底
- **决策**：高频结构性任务命中 `WorkflowTemplate`（ACTIVE/CANARY 多版本并存，同名按 taskId 哈希切流），长尾任务走 LLM 即兴拆解；模板由"LLM 首拆 + 人工确认"沉淀，注册端点即沉淀入口
- **备选**：A 纯 LLM 即兴（不可复现、不可审计）；B 纯模板（长尾任务表达不了）
- **取舍理由**：双轨兼顾复现性与表达力；模板版本可灰度、可回滚（DEPRECATED 一键切回）；意图分类错了顶多走兜底，不会产出错误 DAG
- **可回滚**：模板表逻辑独立，清空模板即回到纯 LLM 路径（冷启动语义，步骤 8 剧本天然覆盖）

### ADR 002-15：边条件用 SpEL，循环用逻辑环 + 护栏，不用第三方规则引擎
- **决策**：`ConditionEvaluator` 基于 Spring 自带 SpEL（`#outputs` 读前驱产出、`#ctx` 读提交参数，零新依赖）；循环建模为回边 + `maxIterations` 轮次上限 + `_loopUsed` 全局预算（停滞检测归 08 篇评估面）
- **备选**：Drools 规则引擎（重）、JSONLogic（引第三方）、真物理环（破坏 DAG 无环不变量）
- **取舍理由**：物理图保持无环使调度器/检查点/收敛判断全部无需感知环；表达式错误显式可见（调试端点 + `[COND]`/`[LOOP]` 日志），绝不静默放行
- **可回滚**：条件为空的边行为与 03/04 篇完全一致（空条件恒通过，向后兼容）

### ADR 002-16：失败处理三级化——瞬时重试 / 永久补偿 / 不可补偿告警
- **决策**：`retryWhen` 只滤瞬时错误（503/超时/限流），重试上限取节点 `config.maxRetries`；永久失败触发 `SagaCoordinator` 拓扑逆序串行补偿；无补偿动作记 UNCOMPENSATED 尽力而为，补偿失败则终态事件带 `compensation_failed=true` 人工介入
- **备选**：A 一刀切重试（参数错误重试三遍纯浪费）；B 整任务重跑（副作用翻倍）；C 并行补偿（依赖型副作用回滚顺序错乱）
- **取舍理由**：副作用与补偿对偶（成功登记 → 失败撤销），"删不存在即成功"让补偿天然幂等；补偿优先确定性代码路径，不让补偿再调一次 LLM
- **可回滚**：不注册任何 `CompensationAction` 时行为退化为 04 篇的 FAILED 终态（UNCOMPENSATED 记录仍可见）

### ADR 002-17：检查点粒度 = 节点终态，恢复以持久层快照为准
- **决策**：每次 `updateNodeStatus/updateNodeResult` 即写快照（节点是副作用边界）；恢复 = 分类转换（RUNNING 重置幂等重放、BLOCKED 重开审批、终态保留）+ 复用 `engine.run` 调度——零专门恢复代码路径；学习态快照在内存（abort 即断点），生产态以 PostgreSQL 为准重建（§6.2）
- **备选**：A 整任务快照（粒度太粗，重跑浪费）；B 步内细粒度 checkpoint（LLM 流式中间态无恢复价值）
- **取舍理由**：DONE 零重跑是调度语义（`findReadyNodes` 只挑 PENDING）的副产品而非恢复特判；BLOCKED 重开让 04 篇的审批孤儿问题消失
- **可回滚**：RUNNING→PENDING 重放依赖节点幂等（ADR 002-00 §8.2 既定约束），不满足幂等的工具不应进入编排

> 编号衔接 04 篇（止于 ADR 002-13）；07 篇起 ADR 002-18 继续。全量索引见 [09-ADR架构决策记录](09-ADR架构决策记录.md)。

---

## 10. 本篇代码回顾与下一篇

| 文件 | 职责 | 新增/升级 | 步骤 |
|------|------|----------|------|
| `model/WorkflowTemplate.java` / `model/DagBlueprint.java` | 模板版本与无运行态骨架 | 新增 | 1 |
| `service/store/WorkflowTemplateStore.java` | 模板库（内存） | 新增 | 1 |
| `controller/WorkflowTemplateController.java` | 模板注册 + 清单 | 新增 | 1 |
| `model/DagNode.java` | + config | 升级 | 2 |
| `model/DagEdge.java` | + condition | 升级 | 2 |
| `model/TemplateMatch.java` | 意图分类结果 | 新增 | 2 |
| `service/engine/BlueprintInflater.java` | 蓝图实例化器（模板/子图共用） | 新增 | 2 |
| `service/engine/TaskParser.java` | 拆解双轨 + 灰度切流 | 升级 | 2 |
| `service/store/TaskStateStore.java` | config 透传 / markNodeSkipped / resetNodeForLoop / markNodeCompensated / incompleteDags | 升级 | 2/3/4/6/7 |
| `model/NodeStatus.java` / `model/EventType.java` | +SKIPPED/NODE_SKIPPED、+COMPENSATED/NODE_COMPENSATED | 升级 | 3/6 |
| `service/engine/ConditionEvaluator.java` + `controller/ConditionDebugController.java` | SpEL 求值器 + 调试台 | 新增 | 3 |
| `service/engine/DagEngine.java` | 条件过滤/收敛扫描（v4）→ 循环护栏（v5）→ 子图递归（v6）→ 重试与补偿（v6）→ run/abort（v7） | 升级 | 3/4/5/6/7 |
| `model/NodeType.java` | + SUBTASK | 升级 | 5 |
| `service/store/SideEffectStore.java` + 两补偿实现 + `service/engine/SagaCoordinator.java` + `controller/CompensationController.java` | 副作用登记 + Saga 裁决 + 查询出口 | 新增 | 6 |
| `controller/OrchestrateController.java` | submit 改走引擎 run 入口 | 升级 | 7 |
| `service/store/TaskRecoveryService.java` | 启动扫描 + 分类续跑 | 新增 | 7 |
| `controller/TaskController.java` | + abort/resume 端点 | 升级 | 7 |
| `application-demo02.yaml` | + fault-reviewer（护栏验证 Agent） | 升级 | 4 |

本篇把 DAG 引擎从"能跑"推进到"可运营"，四项能力共同回答一个运营问题：**编排任务出了事，能不能说清"走的哪条路、走到哪、撤了什么、从哪续"**——版本说清"走的哪条路"（ADR 002-14），状态机说清"走到哪"（ADR 002-17），Saga 说清"撤了什么"（ADR 002-16），护栏与条件说清"为什么这么走"（ADR 002-15）。

**下一篇** [07-A2A协议与Agent互操作](07-A2A协议与Agent互操作.md) 将走出单平台边界：用 Agent Card 发布能力、用 A2A 语义跨组织委托任务、用最小授权守住信任边界，并厘清 A2A 与 MCP"工具桥 / Agent 桥"的互补关系（ADR 002-18）。
