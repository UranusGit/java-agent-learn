# 项目 05：企业级 Agent 中台 — 03-Control Plane 建设

> **定位**：本项目的架构制高点——把散落在三处的配置/提示词/策略收进**控制面**（`controlplane/` 包下 prompt / policy / config 三个逻辑模块），实现版本化、审批化、集中治理。[教程 04-企业级架构主干/00-管控分离架构] 的完整落地。本篇遵循全项目「学习态」口径（[00-需求分析与架构设计 §3.1]）：生产态中控制面是**三个独立微服务**（prompt-service / policy-service / config-service），本篇把它们落为**单应用内的三个子包**——服务边界 = 包边界 + api 接口缝，端口仍为全局唯一的 8081。**所有代码完整可手写（一行不省略）**。
>
> 「遇到阻塞？→ [教程 04-企业级架构主干/00-管控分离架构 全篇]、[附录 06-企业级架构模式/00-ControlPlane设计模式]、[教程 04-企业级架构主干/09-灰度发布与版本管理 §Prompt 版本控制]、[00-需求分析与架构设计 §3.1]」

---

## 1. 需求与上一版痛点（四问）

| 问 | 答 |
|----|----|
| **新增了什么需求** | 所有 Prompt 变更走审批+版本记录；配置变更 1 分钟内生效（Pull 通道）；策略变更即时生效（Push 通道）；策略与配置的变更有完整审计日志 |
| **影响了哪些模块** | 新增 `demo.demo05.controlplane` 包（prompt / policy / config 三个子包）；`platform/chat` 的提示词与配置改为控制面拉取；`gateway` 的路由表改为 policy 下发 |
| **架构如何演进** | 数据面组件从"自治"转为"受控"：`Push+Pull 双通道`；控制面成为新的高可用责任对象 |
| **上一版痛点是什么** | 配置三处漂移、Prompt 无版本无回滚、变更全量即时生效、策略散落 |

| v2 痛点 | 本次迭代对策 |
|---------|-------------|
| 配置三处漂移 | 统一收敛到 config 模块，单一真相源 |
| Prompt 无版本、无回滚 | prompt 模块：版本化存储、审批流、一键回滚 |
| 变更全量即时生效 | 配置下发带版本号，支持灰度分批（完整灰度在迭代七深化） |
| 策略散落（路由表在网关配置文件） | policy 模块集中策略，网关只执行 |

**这是管控分离的分水岭**——数据面从自治转受控；控制面故障不得传染数据面（Pull 兜底 + 本地缓存续命）。

学习态下"拆三个服务"先落为"拆三个子包"（ADR-008）：**变更频率与故障域的差异先用包边界表达**，物理拆分推迟到生产态（见 §6.3）——这正是 ADR-001"边界先在单体内验证"在控制面上的应用。

### 1.1 本节核对（四问与痛点对策）

- 四问完整；四行"痛点→对策"表每条对策在 §3 有落点（prompt/policy/config 三子包、版本号下发、进程内事件推送）。
- "影响的哪些模块"与 01 篇既有代码对得上：`platform/chat/internal/DefaultAgentChatService` 的提示词来源（01 篇 §3.9 的 switch 常量）与 `gateway/route/ModelRouter` 的本地路由表（02 篇 §3.7）正是本篇要"受控化"的两处。

## 2. 架构演进：双通道下发与包拓扑

### 2.1 生产态蓝图（先看终局再落地）

生产态中，控制面是三个独立进程，数据面通过网络通道受控：

```mermaid
flowchart TB
    subgraph CP["Control Plane（控制面：三个独立服务）"]
        CFG["config-service<br/>运行时配置（工具开关/限流参数）"]
        PROMPT["prompt-service<br/>Prompt 版本库+审批流"]
        POLICY["policy-service<br/>模型路由/预算/安全策略"]
    end

    subgraph DP["Data Plane（数据面：受控化改造）"]
        GW["llm-gateway<br/>路由表改由 policy 下发"]
        APP["agent-platform<br/>Prompt 改由 prompt-service 拉取"]
    end

    OPERATOR["平台运营/业务团队"] -->|"版本提交+审批"| PROMPT
    OPERATOR -->|"策略编辑"| POLICY
    PROMPT -- "① Pull(启动时+定时): 带版本号" --> APP
    POLICY -- "② Push(变更即时): SSE 长连接通知" --> GW
    CFG -- "①Pull+版本号" --> APP

    APP -- "心跳上报:当前生效版本" --> CFG
    GW -- "心跳上报" --> POLICY

    style CP fill:#f3e5f5
    style DP fill:#e8f5e9
```

这张图是**生产态蓝图**——本篇全文的所有代码都是在为它"预切割"。学习态映射规则见 §2.2。

### 2.2 学习态包拓扑（本篇实际要写的）

三个控制面服务 → `demo.demo05.controlplane` 包下三个子包，每个子包按 01 篇确立的 `api + internal` 分层；数据面只依赖 `api` 包，管理动作经同进程管理端点（学习态的"运营控制台"）进入：

```mermaid
flowchart TB
    subgraph CTRL["controlplane 包（本次新增：控制面逻辑）"]
        PROMPT["prompt 子包<br/>版本化+审批+实验登记"]
        POLICY["policy 子包<br/>路由策略+进程内事件"]
        CONFIG["config 子包<br/>运行时配置+版本号"]
    end

    subgraph SEAM["api 缝（各子包的 api 子包——数据面唯一可见层）"]
        PULLP["PromptPullChannel"]
        ADMINP["PromptAdminService"]
        PUSH["PolicyPushChannel"]
        PULLC["ConfigPuller"]
    end

    subgraph DP["数据面（受控化改造，不新增端口）"]
        CHATP["platform.chat<br/>PromptResolver / ConfigResolver<br/>+ DefaultAgentChatService 接入"]
        GWP["gateway<br/>PolicyRouteRefresher → ModelRouter"]
    end

    OPS["运营操作（学习态=同进程管理端点<br/>/controlplane/**）"] --> ADMINP
    OPS --> POLICY
    OPS --> CONFIG
    PROMPT --> PULLP
    POLICY --> PUSH
    CONFIG --> PULLC
    PULLP -- "Pull+版本号（30s 轮询）" --> CHATP
    PUSH -- "进程内事件（即时）" --> GWP
    PULLC -- "Pull+版本号（30s 轮询）" --> CHATP

    style CTRL fill:#f3e5f5
    style SEAM fill:#fff8e1
    style DP fill:#e8f5e9
```

**为什么管理端点和数据面消费"同一个实现、不同的接口"**：每个子包的 internal 实现类同时实现两个窄接口——管理接口（如 `PromptAdminService`，运营动作）与数据面接口（如 `PromptPullChannel`，拉取/订阅）。注入点声明哪个接口，Spring 就只暴露哪个视图：数据面代码在**编译期**就看不见审批/回滚方法。管控分离不只是"部署上分开"，先是"类型上分开"。

### 2.3 Push+Pull 双通道（ADR-003 的落地）

| 通道 | 适用 | 机制 | 时效 |
|------|------|------|------|
| Pull + 版本号 | 配置/提示词（允许短暂滞后） | 启动拉全量 + 每 30s 比对版本号，变了才替换 | ≤30s + 拉取耗时 |
| Push 事件 | 策略（安全/预算类需即时） | 数据面向控制面注册监听器，变更事件即时回调 + 版本单调 | 毫秒级（进程内）／秒级（生产态 SSE） |

> **学习态**：Push = 进程内监听器回调（`CopyOnWriteArrayList<PolicyListener>`）；**生产态**：独立部署 + SSE 长连接广播（原理与机制见 §6.2，无需新依赖——WebFlux 自带 SSE 支持）。
> **学习态**：Pull = 进程内接口定时调用；**生产态**：定时器对着远程 HTTP 客户端跑（接口签名不变，见 §6.3）。

Pull 兜底的意义：控制面整体不可用时，数据面用最后已知配置继续运行（控制面故障**不传染**数据面——这是管控分离的生存纪律）。学习态里这条纪律同样成立且**可验证**（§3.2.1 的故障演练）。

### 2.4 本节核对（双通道与包拓扑）

- §2.1 图中两条下发边与 §2.3 双通道表逐行对应：Prompt/Config 走 Pull+版本号、Policy 走 Push；心跳上报是反向对账边（学习态先落地版本号，对账在 §6.2 讲解）。
- §2.2 图中数据面（`platform.chat`/`gateway`）只与 `api 缝`相连，与 controlplane 的 internal 无边——对应 §3.5 装配根"唯一绑定 internal 的位置"。
- 端口唯一性：全篇仅 8081 一个端口（含管理端点），无第二端口。

## 3. 关键实现

### 3.0 本迭代新增文件总览

**先答三问（为什么先看文件总览）**：①这张树是干什么的？——本迭代全部新增/改造文件的一览与归属（哪个包、哪一层）。②为什么此刻先看它？——十几个新文件逐个讲完再看全景，"位置感"就丢了；先有地图，后面每讲一个类都知道它站在哪。③为什么这么组织？——按"api 缝在上、internal 在下、数据面消费方在旁、装配根收口"排列，树本身就是 §2.2 包拓扑图的文件级投影。

```
demo.demo05
├── Demo05Application.java                  # 01 篇已有，本篇不动
├── controlplane/                           # ★ v3 新增
│   ├── prompt/
│   │   ├── api/
│   │   │   ├── PromptAdminService.java     # 管理面窄接口（审批/发布/回滚/审计）
│   │   │   ├── PromptPullChannel.java      # 数据面窄接口（拉已发布 + 实验）
│   │   │   ├── PromptVersion.java          # 版本记录（值对象）
│   │   │   ├── PromptChange.java           # 审计记录（值对象）
│   │   │   ├── PublishedPrompt.java        # 数据面拉取 DTO
│   │   │   └── Experiment.java             # 灰度实验登记（07 篇消费）
│   │   └── internal/
│   │       ├── PromptRepository.java       # 仓储接口（存储缝：内存 ↔ 生产态持久化，§6.1）
│   │       ├── InMemoryPromptRepository.java
│   │       ├── ExperimentRegistry.java     # 实验登记表（内存）
│   │       ├── DefaultPromptService.java   # 状态机转移规则（实现双窄接口）
│   │       └── PromptAdminController.java  # 管理端点（学习态运营入口）
│   ├── policy/
│   │   ├── api/
│   │   │   ├── PolicyAdminService.java     # 管理面窄接口（改路由/查审计）
│   │   │   ├── PolicyPushChannel.java      # 数据面窄接口（订阅进程内事件）
│   │   │   ├── PolicyListener.java         # 订阅回调契约
│   │   │   ├── PolicyUpdate.java           # 下发事件（版本化全表快照）
│   │   │   └── RoutePolicy.java            # 单条路由策略
│   │   └── internal/
│   │       ├── DefaultPolicyPushChannel.java   # 版本单调 + 同步广播 + 内存审计
│   │       └── PolicyAdminController.java
│   └── config/
│       ├── api/
│       │   ├── ConfigAdminService.java     # 管理面窄接口（写入/查询）
│       │   ├── ConfigPuller.java           # 数据面窄接口（全量拉取）
│       │   └── ConfigValue.java            # 键值+版本号
│       └── internal/
│           ├── DefaultConfigService.java   # 实现双窄接口
│           └── ConfigAdminController.java
├── gateway/
│   └── policy/
│       └── PolicyRouteRefresher.java       # ★ 网关侧订阅：版本单调 + 原子替换路由表
├── platform/chat/internal/
│   ├── PromptResolver.java                 # ★ 受控化改造：控制面拉取+缓存+出厂兜底
│   └── ConfigResolver.java                 # ★ 新增：配置拉取（同构 Pull 协议）
└── bootstrap/
    └── ControlPlaneConfig.java             # ★ 装配根：内存实现唯一绑定点 + @EnableScheduling
```

### 3.1 prompt 子包：版本化与审批

**先答三问**：①它解决什么？——Prompt 是 Agent 的"源代码级"行为开关：一个字改错，全线上翻车。②不这样做会怎样？——没有版本管理，改坏了既不知道"改了什么、谁改的"，也回不去（回滚 = 凭记忆重打一遍）；没有审批流，"写 Prompt 的人"和"承担线上后果的人"是同一个人，风险不对等无从制衡。③核心思路是什么？——**发布不删旧版本，回滚 = 移动指针**：发布动作只是把"当前版本"指针指向新版本，回滚就是把指针移回去——秒级生效、无需重新部署。

数据模型（生产态 ER 图，学习态内存结构与此同构——三个"表"就是三个 Map/List）：

```mermaid
erDiagram
    PROMPT ||--o{ PROMPT_VERSION : "has"
    PROMPT_VERSION ||--o{ PROMPT_CHANGE : "audited_by"
    PROMPT {
        string id PK "如 cs-main-system（业务线前缀-名称）"
        string business_line
        string name "如 main-system"
        string current_version "指向已发布版本"
    }
    PROMPT_VERSION {
        string id PK
        string prompt_id FK
        int version_no
        text content
        string status "draft|in_review|published|rolled_back"
        string created_by
        datetime created_at
        string change_reason
    }
    PROMPT_CHANGE {
        bigint id PK
        string version_id FK
        string actor
        string action "submit|approve|publish|rollback"
        json diff
        datetime at
    }
```

发布流（简版状态机）——**状态机显式化的理由**：如果"能不能发布"散落在各处的 `if` 里，新增一种状态（如灰度中的 `canary`）就要重新人肉排查所有分支；显式状态机把合法性收敛为"转移表"，非法转移一律拒绝：

```mermaid
stateDiagram-v2
    [*] --> draft: 提交新版本
    draft --> in_review: 提交审批
    in_review --> published: 审批通过+发布
    in_review --> draft: 驳回
    published --> rolled_back: 回滚（current_version 指回旧版）
    note right of published
        发布不删旧版本
        回滚 = 移动指针
        （秒级，无需重新部署）
    end note
```

先定义 api 层的值对象与双窄接口——每个类首次出现前先过三问。

**先答三问（PromptVersion）**：①它是干什么的？——一次 Prompt 变更的完整快照（内容、版本号、状态、谁提的、为什么改），版本化/审批/回滚全部围绕它流转。②为什么此刻需要？——本迭代的核心需求就是"Prompt 变更走审批+版本记录"，没有它，diff、审计、回滚都没有载体（v2 痛点二）。③为什么这么写？——`record` 值对象不可变：状态流转不改字段而是**替换实例**（见 InMemoryPromptRepository），天然线程安全；易错点是习惯性地想"原地 setStatus"，并发下会造出半更新的记录。

`controlplane/prompt/api/PromptVersion.java`：

```java
package demo.demo05.controlplane.prompt.api;

import java.time.LocalDateTime;

/** Prompt 版本记录（值对象：不可变，状态变更 = 新实例替换）。 */
public record PromptVersion(
        String id,
        String promptId,
        int versionNo,
        String content,
        String status,          // draft | in_review | published | rolled_back
        String createdBy,
        LocalDateTime createdAt,
        String changeReason
) {}
```

**先答三问（PromptChange）**：①审计记录——谁（actor）何时（at）对哪个版本（versionId）做了什么（action）。②为什么此刻需要？——"策略与配置的变更有完整审计日志"是本迭代明确需求（§1 四问表）；没有它，回滚后无法回答"上一个生效版本是谁发布的"。③为什么这么写？——`diff` 先以 "{}" 占位流转，生产态存 JSON 差异（§6.1 DDL 的 `diff JSON` 列）；action 用字符串而非枚举，让审计记录可读可导出（人查日志不用反查枚举表）。

`controlplane/prompt/api/PromptChange.java`：

```java
package demo.demo05.controlplane.prompt.api;

import java.time.LocalDateTime;

/** 审计记录：谁（actor）在何时对哪个版本做了什么（action）。 */
public record PromptChange(
        long id,
        String versionId,
        String actor,
        String action,          // submit | approve | publish | reject | rollback
        String diff,
        LocalDateTime at
) {}
```

**先答三问（PublishedPrompt）**：①数据面 Pull 通道的传输 DTO——已发布 Prompt 的最小字段集（promptId、content、versionNo）。②为什么此刻需要？——PromptResolver 的缓存键就是它；没有独立 DTO 就得把 PromptVersion 整个发给数据面。③为什么这么写？——**字段超发是缝泄漏**：status/createdBy/审计字段是管理面关注，数据面永远不该看见——窄接口配窄 DTO，编译期掐断超发；versionNo 是数据面比对增量的依据，一个都不能少。

`controlplane/prompt/api/PublishedPrompt.java`：

```java
package demo.demo05.controlplane.prompt.api;

/** 数据面 Pull 通道 DTO：已发布 Prompt 的快照（含版本号，供数据面比对增量）。 */
public record PublishedPrompt(String promptId, String content, int versionNo) {}
```

**先答三问（Experiment）**：①灰度实验登记——"哪些流量桶用哪个版本内容"的映射表。②为什么此刻需要？——07 篇灰度要"随 Pull 通道下发实验"，v3 先把登记与下发通道打通（按桶取版本的消费逻辑在 07 篇落地）；现在不做，07 篇就得回头改控制面接口。③为什么这么写？——桶规则用 `from-to` 闭区间映射版本内容（"0-4"→v2、"5-99"→对照组）而非逐桶列表：实验按比例粗分，区间表达紧凑且校验简单（区间连续即覆盖率 100%）。

`controlplane/prompt/api/Experiment.java`：

```java
package demo.demo05.controlplane.prompt.api;

import java.util.List;

/** 灰度实验登记：按桶区间映射版本内容（07 篇灰度发布的控制面落点）。promptId 指明实验作用于哪个 Prompt。 */
public record Experiment(String id, String promptId, List<BucketRule> bucketRules,
                         int allocatedPercent, String status) {

    /** 桶规则："0-4"→v2 内容、"5-99"→对照组内容。 */
    public record BucketRule(int from, int to, String versionContent) {}
}
```

**先答三问（PromptAdminService）**：①管理面窄接口——运营侧全部动作（提交/审批/发布/驳回/回滚/查审计）的类型化入口。②为什么此刻需要？——PromptAdminController 要注入它；没有接口，端点就得依赖 internal 具体类，拆分时端点与实现焊死。③为什么这么写？——全部返回 `Mono`：学习态内存实现无阻塞，生产态 JDBC 实现有——**签名即契约**，响应式签名让实现替换不需要改调用方（与 PromptRepository 同理）。

`controlplane/prompt/api/PromptAdminService.java`（管理面窄接口）：

```java
package demo.demo05.controlplane.prompt.api;

import java.util.List;

import reactor.core.publisher.Mono;

/** 管理面窄接口：运营动作 + 审计查询。数据面代码不依赖本接口（窄接口隔离）。 */
public interface PromptAdminService {

    /** 提交新草稿（draft）。 */
    Mono<PromptVersion> submitDraft(String promptId, String content,
                                    String createdBy, String changeReason);

    /** 提交审批：draft → in_review。 */
    Mono<PromptVersion> submitForReview(String versionId, String actor);

    /** 审批通过并发布：in_review → published，并把当前版本指针指向本版本。 */
    Mono<PromptVersion> publish(String versionId, String actor);

    /** 驳回：in_review → draft。 */
    Mono<PromptVersion> reject(String versionId, String actor);

    /** 回滚：published → rolled_back，指针切回上一个 published 版本（秒级）。 */
    Mono<PromptVersion> rollback(String versionId, String actor);

    /** 全量审计记录（submit/approve/publish/reject/rollback 各有 actor+diff+时间）。 */
    Mono<List<PromptChange>> auditTrail();
}
```

**先答三问（PromptPullChannel）**：①数据面窄接口——拉已发布 Prompt 与生效实验，这是数据面对 prompt 子包的**全部**依赖面。②为什么此刻需要？——不与管理接口分离，PromptResolver 就能看见 publish/rollback：数据面误调管理动作的口子一旦存在迟早被踩，管控分离先在类型上成立。③为什么这么写？——接口里只有两个"读"方法；`activeExperiments` 与 `publishedAll` 同通道下发（一次轮询拿全）：实验与版本共同决定"这次对话用哪个提示词"，拆两个通道会出现混合态。

`controlplane/prompt/api/PromptPullChannel.java`（数据面窄接口）：

```java
package demo.demo05.controlplane.prompt.api;

import java.util.List;

import reactor.core.publisher.Mono;

/** 数据面 Pull 通道：拉取全部已发布 Prompt 与生效实验。管理动作不在此接口（窄接口隔离）。 */
public interface PromptPullChannel {

    /** 全量已发布 Prompt（数据面本地按版本号比对增量替换）。 */
    Mono<List<PublishedPrompt>> publishedAll();

    /** 生效中的实验（status=active），数据面据此按桶取版本（见 [07-灰度发布与AB测试 §3.2]）。 */
    Mono<List<Experiment>> activeExperiments();
}
```

**关键点解读（接口设计）**：
- **接口签名是响应式的（返回 Mono）**——这不是装饰。学习态内存实现没有阻塞，但生产态换成 JDBC/远程客户端后就有阻塞或网络等待。签名即契约：响应式签名让实现从"内存"换成"持久化/HTTP"时**调用方一行不改**。这是 01 篇 `ToolRegistry`"v1 进程内、v4 远程、接口不变"范式的延续。
- `PublishedPrompt` 只带 `promptId`（约定 = 业务线前缀 + "-" + 名称，如 `cs-main-system`），不带独立的 businessLine/name 字段——数据面缓存键就是 promptId，解析约定写在 `PromptResolver`（§3.2）；生产态把 promptId 拆为 `business_line`/`name` 两列存储（§6.1 DDL），DTO 不需要跟着变。

**先答三问（PromptRepository）**：①它是干什么的？——存储缝：版本/指针/审计的读写契约，internal 层内"服务逻辑"与"存储实现"的分界，本篇最重要的拆分缝之一。②为什么此刻需要接口而不是直接写内存实现？——不引入会怎样：DefaultPromptService 直接操作 ConcurrentHashMap，§6.1 换持久化实现时要重写服务类；有了接口，替换点收敛到 ControlPlaneConfig 一行。③为什么方法这么设计？——`updateStatus` 把"改状态+追加审计"合并为一次调用（生产态对应同一事务）；`findPreviousPublished(promptId, excludeVersionId)` 把回滚目标查找下沉仓储——SQL 里一个 ORDER BY + LIMIT 的事，不该在服务层全量拉回来过滤。

`controlplane/prompt/internal/PromptRepository.java`（存储缝——本篇最重要的拆分缝之一）：

```java
package demo.demo05.controlplane.prompt.internal;

import java.util.List;

import demo.demo05.controlplane.prompt.api.PromptChange;
import demo.demo05.controlplane.prompt.api.PromptVersion;

import reactor.core.publisher.Mono;

/**
 * Prompt 存储缝：学习态 = 内存 Map 实现（InMemoryPromptRepository）；
 * 生产态 = 关系库实现（JdbcPromptRepository，见 §6.1）——接口不变，实现替换。
 */
public interface PromptRepository {

    Mono<PromptVersion> insertVersion(String promptId, String content, String status,
                                      String createdBy, String changeReason);

    Mono<PromptVersion> findVersion(String versionId);

    /** 更新状态并追加审计记录（两件事在同一方法内完成，生产态对应同一事务）。 */
    Mono<PromptVersion> updateStatus(String versionId, String status,
                                     String actor, String action, String diff);

    /** 移动"当前版本"指针（发布/回滚共用）。 */
    Mono<Void> setCurrentVersion(String promptId, String versionId);

    /** 指定 Prompt 上一个 published 版本（回滚目标；排除正在被回滚的版本）。 */
    Mono<PromptVersion> findPreviousPublished(String promptId, String excludeVersionId);

    /** 全部已发布版本（当前指针指向、status=published）。 */
    Mono<List<PromptVersion>> findPublishedAll();

    Mono<List<PromptChange>> listChanges();
}
```

**先答三问（InMemoryPromptRepository）**：①它是干什么的？——存储缝的学习态实现：四张"内存表"（版本序列、版本记录、当前指针、审计账本）撑起完整版本化语义。②为什么此刻用内存？——"能晚则晚"（[00-需求分析与架构设计 §3.1]）：学习态单进程、重启即失可接受；现在就引入持久化组件会把本篇焦点从"管控分离"拖到"数据源配置"。③为什么这么写？——每 Prompt 一个 `AtomicInteger` 发号（"查最大值+1"在并发提交时会重号）；`ConcurrentHashMap` + 值对象替换实现无锁更新；**不加** `subscribeOn(boundedElastic)`（内存无阻塞，加了反而误导——生产态 JDBC 实现才必须加，见 §6.1）。

`controlplane/prompt/internal/InMemoryPromptRepository.java`：

```java
package demo.demo05.controlplane.prompt.internal;

import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import demo.demo05.controlplane.prompt.api.PromptChange;
import demo.demo05.controlplane.prompt.api.PromptVersion;

import reactor.core.publisher.Mono;

/**
 * 学习态：内存仓储（ConcurrentHashMap + 原子类），控制面重启即失。
 * 生产态：持久化实现替换见 §6.1（依赖与建表也见该节），接口不变。
 * 接口不变、实现替换——替换点只有 bootstrap.ControlPlaneConfig 一行。
 */
public class InMemoryPromptRepository implements PromptRepository {

    /** promptId → versionNo 序列（每 Prompt 独立递增；生产态由唯一索引 (prompt_id, version_no) 兜底）。 */
    private final Map<String, AtomicInteger> versionSeqByPrompt = new ConcurrentHashMap<>();

    /** versionId → 版本记录。 */
    private final Map<String, PromptVersion> versions = new ConcurrentHashMap<>();

    /** promptId → 当前发布版本 id（"移动指针"的落点）。 */
    private final Map<String, String> currentVersionByPrompt = new ConcurrentHashMap<>();

    /** 审计账本（追加只写）。 */
    private final List<PromptChange> auditLog = new CopyOnWriteArrayList<>();

    private final AtomicLong changeSeq = new AtomicLong(0);

    @Override
    public Mono<PromptVersion> insertVersion(String promptId, String content, String status,
                                             String createdBy, String changeReason) {
        return Mono.fromCallable(() -> {
            int versionNo = versionSeqByPrompt
                    .computeIfAbsent(promptId, k -> new AtomicInteger(0))
                    .incrementAndGet();
            PromptVersion v = new PromptVersion(
                    UUID.randomUUID().toString(), promptId, versionNo, content, status,
                    createdBy, LocalDateTime.now(), changeReason);
            versions.put(v.id(), v);
            return v;
        });
    }

    @Override
    public Mono<PromptVersion> findVersion(String versionId) {
        return Mono.fromCallable(() -> {
            PromptVersion v = versions.get(versionId);
            if (v == null) {
                throw new IllegalStateException("版本不存在: " + versionId);
            }
            return v;
        });
    }

    @Override
    public Mono<PromptVersion> updateStatus(String versionId, String status,
                                            String actor, String action, String diff) {
        return Mono.fromCallable(() -> {
            PromptVersion current = versions.get(versionId);
            if (current == null) {
                throw new IllegalStateException("版本不存在: " + versionId);
            }
            // 值对象不可变：状态变更 = 新实例替换（天然线程安全，无锁更新）
            PromptVersion updated = new PromptVersion(current.id(), current.promptId(),
                    current.versionNo(), current.content(), status,
                    current.createdBy(), current.createdAt(), current.changeReason());
            versions.put(versionId, updated);
            auditLog.add(new PromptChange(changeSeq.incrementAndGet(), versionId,
                    actor, action, diff, LocalDateTime.now()));
            return updated;
        });
    }

    @Override
    public Mono<Void> setCurrentVersion(String promptId, String versionId) {
        return Mono.fromRunnable(() -> currentVersionByPrompt.put(promptId, versionId));
    }

    @Override
    public Mono<PromptVersion> findPreviousPublished(String promptId, String excludeVersionId) {
        return Mono.fromCallable(() -> versions.values().stream()
                .filter(v -> v.promptId().equals(promptId))
                .filter(v -> "published".equals(v.status()))
                .filter(v -> !v.id().equals(excludeVersionId))
                .max(Comparator.comparingInt(PromptVersion::versionNo))
                .orElseThrow(() -> new IllegalStateException(
                        "无可回滚版本: " + promptId + "（之前没有已发布版本）")));
    }

    @Override
    public Mono<List<PromptVersion>> findPublishedAll() {
        return Mono.fromCallable(() -> currentVersionByPrompt.values().stream()
                .map(versions::get)
                .filter(v -> v != null && "published".equals(v.status()))
                .sorted(Comparator.comparing(PromptVersion::promptId))
                .toList());
    }

    @Override
    public Mono<List<PromptChange>> listChanges() {
        return Mono.fromCallable(List::copyOf(auditLog));
    }
}
```

**关键点解读（内存实现）**：
- `versionSeqByPrompt` 用每 Prompt 一个 `AtomicInteger` 而不是"查最大值 +1"：后者在并发提交两个草稿时会分到同一个号（读-改-写竞态）。学习态虽然单人操作，但并发意识要先行——生产态由 `UNIQUE KEY (prompt_id, version_no)`（§6.1 DDL）在数据库层兜底。
- `updateStatus` 里审计与状态更新在**同一个方法**内完成：生产态这两条 SQL 必须在同一事务（状态改了、审计丢了 = 合规事故）；内存实现天然"同生共死"，但方法边界先把事务语义钉住了。
- `Mono.fromCallable` 是惰性的：不订阅不执行。这保证了仓储操作进入调用方的响应式链后才有副作用——副作用时机归订阅者管，这是响应式的基本纪律。
- 学习态**不加** `subscribeOn(boundedElastic)`：内存操作无阻塞，加调度器是浪费；生产态 JDBC 实现必须加（§6.1 演示），这正是"接口不变、实现各自负责自己的执行模型"。

**先答三问（ExperimentRegistry）**：①实验登记表——create/rollback/active 三个动作的内存存储。②为什么独立成类而不塞进 DefaultPromptService？——实验生命周期（创建/回滚）与 Prompt 版本状态机是两个变更轴，混在一起服务类会膨胀；独立后 07 篇灰度深化只动这一个类。③为什么这么写？——`active()` 在**读取侧**过滤 `status=active`：回滚实验立即从下发通道消失（数据面回到基线版本），回滚语义落在"查询过滤"而不是"删除数据"——数据永远只增不改状态之外的字段，审计可回放。

`controlplane/prompt/internal/ExperimentRegistry.java`：

```java
package demo.demo05.controlplane.prompt.internal;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import demo.demo05.controlplane.prompt.api.Experiment;

import reactor.core.publisher.Mono;

/** 实验登记表（内存）。生产态随 Prompt 一并入库（§6.1），下发通道不变。 */
public class ExperimentRegistry {

    private final Map<String, Experiment> store = new ConcurrentHashMap<>();

    public Mono<Experiment> create(String id, String promptId, List<Experiment.BucketRule> bucketRules,
                                   int allocatedPercent) {
        return Mono.fromCallable(() -> {
            if (store.containsKey(id)) {
                throw new IllegalStateException("实验已存在: " + id);
            }
            Experiment exp = new Experiment(id, promptId, List.copyOf(bucketRules), allocatedPercent, "active");
            store.put(id, exp);
            return exp;
        });
    }

    /** 回滚实验：状态置 rolled_back；数据面拉取时实验失效（回到基线版本）。 */
    public Mono<Experiment> rollback(String id) {
        return Mono.fromCallable(() -> {
            Experiment exp = store.get(id);
            if (exp == null) {
                throw new IllegalArgumentException("实验不存在: " + id);
            }
            Experiment rolled = new Experiment(exp.id(), exp.promptId(), exp.bucketRules(),
                    exp.allocatedPercent(), "rolled_back");
            store.put(id, rolled);
            return rolled;
        });
    }

    public Mono<List<Experiment>> active() {
        return Mono.fromCallable(() -> store.values().stream()
                .filter(e -> "active".equals(e.status()))
                .toList());
    }
}
```

**先答三问（DefaultPromptService）**：①它是干什么的？——prompt 子包的核心服务：状态机转移规则 + 双窄接口的实现体。②为什么此刻需要？——管理动作与数据面拉取都需要一个"懂状态机"的协调者；没有它，转移规则会散落进各端点各自 `if`。③为什么这么写？——状态机收敛到私有 `transition(versionId, from, to, ...)` 一个方法：非法转移显式拒绝（IllegalStateException），新增状态时只改一张转移矩阵的心智模型；`publish`/`rollback` 的"移指针"跟在转移成功**之后**（顺序错了会短暂出现双当前版本，见代码后关键点解读）。

`controlplane/prompt/internal/DefaultPromptService.java`（状态机转移规则，实现双窄接口）：

```java
package demo.demo05.controlplane.prompt.internal;

import java.util.List;

import demo.demo05.controlplane.prompt.api.PromptAdminService;
import demo.demo05.controlplane.prompt.api.PromptChange;
import demo.demo05.controlplane.prompt.api.PromptPullChannel;
import demo.demo05.controlplane.prompt.api.PromptVersion;
import demo.demo05.controlplane.prompt.api.PublishedPrompt;

import reactor.core.publisher.Mono;

/**
 * 同一实现、两个窄接口：注入 PromptAdminService 的是管理端点，
 * 注入 PromptPullChannel 的是数据面 PromptResolver——各拿各的视图。
 */
public class DefaultPromptService implements PromptAdminService, PromptPullChannel {

    private final PromptRepository repository;
    private final ExperimentRegistry experiments;

    public DefaultPromptService(PromptRepository repository, ExperimentRegistry experiments) {
        this.repository = repository;
        this.experiments = experiments;
    }

    @Override
    public Mono<PromptVersion> submitDraft(String promptId, String content,
                                           String createdBy, String changeReason) {
        return repository.insertVersion(promptId, content, "draft", createdBy, changeReason);
    }

    @Override
    public Mono<PromptVersion> submitForReview(String versionId, String actor) {
        return transition(versionId, "draft", "in_review", actor, "submit", "{}");
    }

    @Override
    public Mono<PromptVersion> publish(String versionId, String actor) {
        return transition(versionId, "in_review", "published", actor, "publish", "{}")
                .flatMap(v -> repository.setCurrentVersion(v.promptId(), v.id())
                        .thenReturn(v));
    }

    @Override
    public Mono<PromptVersion> reject(String versionId, String actor) {
        return transition(versionId, "in_review", "draft", actor, "reject", "{}");
    }

    @Override
    public Mono<PromptVersion> rollback(String versionId, String actor) {
        return transition(versionId, "published", "rolled_back", actor, "rollback", "{}")
                .flatMap(v -> repository.findPreviousPublished(v.promptId(), v.id())
                        .flatMap(prev -> repository.setCurrentVersion(v.promptId(), prev.id())
                                .thenReturn(prev)));
    }

    @Override
    public Mono<List<PromptChange>> auditTrail() {
        return repository.listChanges();
    }

    @Override
    public Mono<List<PublishedPrompt>> publishedAll() {
        return repository.findPublishedAll().map(list -> list.stream()
                .map(v -> new PublishedPrompt(v.promptId(), v.content(), v.versionNo()))
                .toList());
    }

    @Override
    public Mono<List<Experiment>> activeExperiments() {
        return experiments.active();
    }

    /** 状态机核心：只有 from 状态匹配才允许转移到 to（非法转移显式拒绝，见 §3.1 状态机图）。 */
    private Mono<PromptVersion> transition(String versionId, String from, String to,
                                           String actor, String action, String diff) {
        return repository.findVersion(versionId)
                .flatMap(v -> {
                    if (!from.equals(v.status())) {
                        return Mono.error(new IllegalStateException(
                                "非法状态转移: %s -> %s（当前 %s）".formatted(from, to, v.status())));
                    }
                    return repository.updateStatus(versionId, to, actor, action, diff);
                });
    }
}
```

**关键点解读（状态机）**：
- `transition` 把"状态合法性"收敛到一个方法：`draft` 未审批直接 `publish` 会被拒绝（draft→published 无转移），这是 §3.1.1 验证步骤 2 的断言对象。
- `rollback` 是两段式：先把本版本置为 `rolled_back`，再把指针移到**上一个 published 版本**。注意顺序——如果先移指针再改状态，中间态会同时有两个"当前版本"；生产态这两步在同一事务里。
- `publish` 的 `setCurrentVersion(...).thenReturn(v)`：`Mono<Void>` 没有返回值，用 `thenReturn` 把链条接回版本记录——`Mono<Void>` 不能直接 `flatMap`（没有元素可铺平）。

**先答三问（PromptAdminController）**：①它是干什么的？——学习态的"运营控制台"：把管理接口暴露为 8081 上的 HTTP 端点，让 curl 就能走完审批流。②为什么此刻需要？——单进程里没有独立控制台进程，没有它，版本化/审批/回滚全是无法操作的死代码，§3.1.1 的验证无从做起。③为什么这么写？——只注入两个窄接口 + ExperimentRegistry（管理面视图），零业务逻辑；`/controlplane/**` 前缀把管理面与业务面（`/da/chat` 等）在 URL 空间也分开——生产态这些端点整体搬去独立进程，业务端点原地不动。

`controlplane/prompt/internal/PromptAdminController.java`（学习态运营入口）：

```java
package demo.demo05.controlplane.prompt.internal;

import java.util.List;

import demo.demo05.controlplane.prompt.api.Experiment;
import demo.demo05.controlplane.prompt.api.PromptAdminService;
import demo.demo05.controlplane.prompt.api.PromptChange;
import demo.demo05.controlplane.prompt.api.PromptPullChannel;
import demo.demo05.controlplane.prompt.api.PromptVersion;
import demo.demo05.controlplane.prompt.api.PublishedPrompt;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Mono;

/**
 * 学习态：本端点就是"运营控制台"（同进程，8081）。
 * 生产态：独立 prompt-service 进程的 HTTP API，路径与语义不变（见 §6.3）。
 * 铁律：数据面（platform/gateway）永远只走 PromptPullChannel，不调这些端点。
 */
@RestController
@RequestMapping("/controlplane/prompts")
public class PromptAdminController {

    private final PromptAdminService adminService;
    private final PromptPullChannel pullChannel;
    private final ExperimentRegistry experiments;

    public PromptAdminController(PromptAdminService adminService,
                                 PromptPullChannel pullChannel,
                                 ExperimentRegistry experiments) {
        this.adminService = adminService;
        this.pullChannel = pullChannel;
        this.experiments = experiments;
    }

    @PostMapping("/{promptId}/draft")
    public Mono<PromptVersion> submitDraft(@PathVariable String promptId,
                                           @RequestBody DraftRequest req) {
        return adminService.submitDraft(promptId, req.content(), req.createdBy(), req.changeReason());
    }

    @PostMapping("/versions/{versionId}/review")
    public Mono<PromptVersion> submitForReview(@PathVariable String versionId,
                                               @RequestBody ActorRequest actor) {
        return adminService.submitForReview(versionId, actor.actor());
    }

    @PostMapping("/versions/{versionId}/publish")
    public Mono<PromptVersion> publish(@PathVariable String versionId, @RequestBody ActorRequest actor) {
        return adminService.publish(versionId, actor.actor());
    }

    @PostMapping("/versions/{versionId}/reject")
    public Mono<PromptVersion> reject(@PathVariable String versionId, @RequestBody ActorRequest actor) {
        return adminService.reject(versionId, actor.actor());
    }

    @PostMapping("/versions/{versionId}/rollback")
    public Mono<PromptVersion> rollback(@PathVariable String versionId, @RequestBody ActorRequest actor) {
        return adminService.rollback(versionId, actor.actor());
    }

    /** 数据面 Pull 通道的同源视图（人工核对用；数据面实际走接口不走这里）。 */
    @GetMapping("/published")
    public Mono<List<PublishedPrompt>> published() {
        return pullChannel.publishedAll();
    }

    @GetMapping("/audit")
    public Mono<List<PromptChange>> audit() {
        return adminService.auditTrail();
    }

    /** 创建灰度实验：作用于 promptId，桶区间 → 版本内容映射（"0-4"→v2 内容、"5-99"→对照组内容）。 */
    @PostMapping("/experiments")
    public Mono<Experiment> createExperiment(@RequestBody CreateExperimentRequest req) {
        return experiments.create(req.id(), req.promptId(), req.bucketRules(), req.allocatedPercent());
    }

    @PostMapping("/experiments/{id}/rollback")
    public Mono<Experiment> rollbackExperiment(@PathVariable String id) {
        return experiments.rollback(id);
    }

    @GetMapping("/experiments")
    public Mono<List<Experiment>> activeExperiments() {
        return pullChannel.activeExperiments();
    }

    public record DraftRequest(String content, String createdBy, String changeReason) {}

    public record ActorRequest(String actor) {}

    public record CreateExperimentRequest(String id,
                                          String promptId,
                                          List<Experiment.BucketRule> bucketRules,
                                          int allocatedPercent) {}
}
```

> **学习态**：管理端点与数据面同进程（8081 上的 `/controlplane/**`），"运营控制台"就是一个 curl 窗口。／**生产态**：prompt-service 独立进程独立端口，端点路径与语义不变；这些端点前面再挂真正的运营控制台 UI。数据面与端点的关系不变——**只走接口缝，不走 HTTP 端点**（生产态换成的也是 `PromptPullChannel` 的远程实现，见 §6.3）。

#### 3.1.1 本节测试与验证（prompt 版本化与审批）

**前置条件**：应用按 §3.5 装配后以 profile `demo05` 启动（端口 8081）。

**材料——Prompt 治理探针**（端点来自 §3.1 PromptAdminController）：

```bash
# 提交草稿
curl -X POST http://localhost:8081/controlplane/prompts/cs-main-system/draft \
  -H "Content-Type: application/json" \
  -d '{"content":"你是客服助手，处理咨询与工单。","createdBy":"op-alice","changeReason":"初始版本"}'
# 提交审批 / 发布 / 回滚（versionId 取上一步返回的 id 字段）
curl -X POST http://localhost:8081/controlplane/prompts/versions/{versionId}/review   -H "Content-Type: application/json" -d '{"actor":"op-alice"}'
curl -X POST http://localhost:8081/controlplane/prompts/versions/{versionId}/publish  -H "Content-Type: application/json" -d '{"actor":"op-bob"}'
curl -X POST http://localhost:8081/controlplane/prompts/versions/{versionId}/rollback -H "Content-Type: application/json" -d '{"actor":"op-bob"}'
# 查询已发布版本与审计
curl http://localhost:8081/controlplane/prompts/published
curl http://localhost:8081/controlplane/prompts/audit
```

**步骤与断言**：

| # | 操作 | 预期（PASS 判据） |
|---|------|------------------|
| 1 | 提交草稿 | 返回 PromptVersion，status=draft，versionNo=1；再提交一次草稿 versionNo=2（每 Prompt 独立递增） |
| 2 | draft 未审批直接 publish | 被状态机拒绝（IllegalStateException："非法状态转移: in_review -> published（当前 draft）"，draft→published 无转移） |
| 3 | review→publish | status=published；`GET /published` 能看到该 Prompt（指针已移动） |
| 4 | 发布新草稿并发布后，rollback 旧版本 | 回滚为"移动指针"：`GET /published` 内容立即切回旧版（秒级）；旧版本记录仍在（`rolled_back` 状态，不删除） |
| 5 | 全流程后查 audit | submit/publish/rollback 各有 actor+diff+时间记录 |

**失败排查**：步骤 2 竟成功 → 状态机校验缺失（检查 `transition` 的 from 匹配）；步骤 4 回滚后 `published` 无变化 → `setCurrentVersion` 指针未生效或 `findPreviousPublished` 排除条件写错；版本号不递增 → `versionSeqByPrompt` 的 `computeIfAbsent` 键不是 promptId。

### 3.2 数据面接入：PromptResolver 受控化改造

**先答三问**：①数据面怎么拿到控制面的 Prompt？——Pull 协议三件套：**启动拉全量 + 定时比对版本号 + 本地缓存续命**。②为什么要缓存？——控制面 SLA 低于数据面是被允许的（ADR-009）：控制面抖一下，数据面不能跟着抖，用最后一次成功的结果继续服务。③降级次序为什么是"控制面 → 缓存 → 出厂文件 → 拒绝"？——越靠后的来源越稳定、也越陈旧：缓存比控制面旧但比出厂文件新；出厂文件是打包时固定的"最后防线"；三者都没有说明这个 Prompt 从未存在过——**这时必须拒绝**（宁可明着失败，不可静默用错提示词）。

`platform/chat/internal/PromptResolver.java`（01 篇没有此类，本篇新增）：

```java
package demo.demo05.platform.chat.internal;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

import demo.demo05.controlplane.prompt.api.PromptPullChannel;
import demo.demo05.controlplane.prompt.api.PublishedPrompt;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Prompt 解析三层来源（ADR-009）：控制面 Pull → 本地缓存 → 出厂文件。
 * 学习态：注入的是进程内 PromptPullChannel（无网络失败，但降级分支先行就位——故障模式预编码）；
 * 生产态：同一定时器对着远程 HTTP 客户端跑，本类零改动（见 §6.3）。
 */
@Component
public class PromptResolver {

    private static final Logger log = LoggerFactory.getLogger(PromptResolver.class);

    private final PromptPullChannel channel;
    private final AtomicReference<Map<String, VersionedPrompt>> cache = new AtomicReference<>(Map.of());

    public PromptResolver(PromptPullChannel channel) {
        this.channel = channel;
    }

    /** Pull 通道：每 30s 拉全量 + 版本号比对，变了才替换（本地缓存续命）。 */
    @Scheduled(fixedDelay = 30_000)
    public void refresh() {
        channel.publishedAll()
                .doOnNext(this::merge)
                .subscribe(
                        list -> log.info("Prompt 全量同步完成，当前 {} 条", list.size()),
                        err -> log.warn("Prompt 拉取失败，沿用本地缓存/出厂文件兜底: {}", err.getMessage()));
    }

    /** 版本号比对 + 原子整体替换（读侧永远拿到一致的快照）。 */
    private void merge(List<PublishedPrompt> fresh) {
        Map<String, VersionedPrompt> merged = new ConcurrentHashMap<>(cache.get());
        for (PublishedPrompt p : fresh) {
            VersionedPrompt existing = merged.get(p.promptId());
            if (existing == null || p.versionNo() > existing.versionNo()) {
                merged.put(p.promptId(), new VersionedPrompt(p.content(), p.versionNo()));
                log.info("Prompt 更新生效: {} v{}", p.promptId(), p.versionNo());
            }
        }
        cache.set(Map.copyOf(merged));
    }

    /** promptId 约定 = 业务线前缀 + "-" + 名称（如 cs-main-system）。 */
    public String resolve(String businessLine, String name) {
        VersionedPrompt p = cache.get().get(businessLine + "-" + name);
        if (p != null) {
            return p.content();
        }
        return fallbackFromLocalFile(businessLine, name);
    }

    /** 第二层兜底：类路径永远保留一份"出厂版本"作为最后防线。 */
    private String fallbackFromLocalFile(String businessLine, String name) {
        try (InputStream in = getClass().getResourceAsStream(
                "/prompts/" + businessLine + "/" + name + ".txt")) {
            if (in == null) {
                throw new IllegalStateException(
                        "Prompt 无任何可用来源（控制面未拉到 + 出厂文件缺失）: " + businessLine + "/" + name);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("出厂 Prompt 读取失败: " + businessLine + "/" + name, e);
        }
    }

    /** 数据面本地版本化缓存条目。 */
    record VersionedPrompt(String content, int versionNo) {}
}
```

出厂文件示例（`src/main/resources/prompts/da/main-system.txt`，手写时自行创建）：

```
你是数据分析助手，只执行只读 SQL 查询并解释结果。
```

**先答三问（DefaultAgentChatService 受控化）**：①改的是什么？——01 篇编排服务里"系统提示词"这一项数据的来源。②为什么此刻要改？——v1 的 switch 常量就是"Prompt 散落"痛点本体：改提示词要发版业务应用；接上控制面后，提示词变更走审批+下发，应用零发版。③为什么只改一处？——01 篇"零分支原则"的红利：业务线差异早已收敛为数据（提示词字符串），编排逻辑不含任何提示词分支，所以受控化 = 换数据源，不动控制流。易错点：PromptResolver 与本类同在 `platform.chat.internal`，internal 内部互引合法；若从 business 包直接调 PromptResolver 就违反 ArchUnit 铁律了。

数据面消费方——01 篇 `DefaultAgentChatService`（§3.9）的提示词来源受控化，只改一处（构造器追加注入 + `resolveSystemPrompt` 方法体替换）：

```java
    // DefaultAgentChatService（01 篇 §3.9）受控化改造：仅替换提示词来源，编排逻辑零改动
    private final PromptResolver prompts;   // 同包（platform.chat.internal），构造器注入

    private String resolveSystemPrompt(String businessLine) {
        return prompts.resolve(businessLine, "main-system");   // v3 起由控制面下发，v1 的 switch 常量删除
    }
```

**关键点解读**：
- **进程内调用为什么还要 `@Scheduled` + 版本号比对？** 学习态里直接调 `resolve()` 不订阅缓存也行——但 Pull 协议（定时、版本比对、缓存、降级次序）是本篇的核心知识点，也是拆分缝的一部分：生产态把 `PromptPullChannel` 换成远程实现后，这同一套代码就是真实的 30 秒生效预算。**拆分时不该需要重写消费方**，所以现在就按生产态的形态写。
- **`merge` 里"只接受更大版本号"** 与 §3.3 的版本单调一脉相承：Pull 场景下两次拉取之间不会有"旧覆盖新"（每次都是全量最新），但防御式判断让两套协议的语义对齐——版本号是唯一的真相，不是到达顺序。
- `cache.set(Map.copyOf(merged))` 整体原子替换而非逐键更新：读侧（对话请求线程）要么看到旧全量、要么看到新全量，不会读到"改了一半"的混合状态。
- 订阅的 `err` 分支只记日志不重抛：**Pull 失败不是数据面的故障**，是它启用降级的信号。把异常抛出去反而会把控制面的故障传染给数据面。

#### 3.2.1 本节测试与验证（数据面拉取与三层降级）

**前置条件**：§3.1.1 已发布 `cs-main-system`；应用已启动（@EnableScheduling 已开，见 §3.5）。

**步骤与断言**：

| # | 操作 | 预期（PASS 判据） |
|---|------|------------------|
| 1 | 启动后观察日志 | ≤30s 出现"Prompt 全量同步完成"；da 线对话的 System Prompt 已是 published 版本内容（§3.2 消费方改造生效） |
| 2 | 在 §3.1.1 发布 cs-main-system 新版本 | ≤30s 后日志"Prompt 更新生效: cs-main-system vN"；新一轮对话使用新提示词（无需重启） |
| 3 | 回滚版本（§3.1.1 材料） | ≤30s 内数据面回到旧提示词（总时效 = 指针移动 + 一次轮询，远小于 1 分钟） |
| 4 | 控制面失联演练（下方单测） | 拉取失败不抛出、不重试风暴；缓存/出厂文件兜底；两者皆无则拒绝（ADR-009 次序） |

**先答三问（失联演练单测）**：①它验证什么？——ADR-009 的降级次序在"控制面故障"下的真实行为。②为什么此刻必须有它？——学习态控制面与数据面同进程，物理上"kill 控制面"做不到；不演练，"控制面故障不传染数据面"就只是口号，直到生产态第一次故障才被验证。③为什么这么写？——用 `FailingChannel`（Fake 实现 PromptPullChannel、返回 Mono.error）注入故障：Fake 是进程内等价物，故障的**模式**（拉取失败）不变、注入手段进程化——与 08 篇 `FaultInjector` 同一思想，这里先小规模落地。

**失联演练单测** `src/test/java/demo/demo05/platform/chat/internal/PromptResolverFailSafeTest.java`：

```java
package demo.demo05.platform.chat.internal;

import java.util.List;

import demo.demo05.controlplane.prompt.api.Experiment;
import demo.demo05.controlplane.prompt.api.PromptPullChannel;
import demo.demo05.controlplane.prompt.api.PublishedPrompt;

import org.junit.jupiter.api.Test;

import reactor.core.publisher.Mono;

import static org.junit.jupiter.api.Assertions.assertThrows;

/** ADR-009 学习态演练：控制面故障不传染数据面。 */
class PromptResolverFailSafeTest {

    static class FailingChannel implements PromptPullChannel {
        @Override
        public Mono<List<PublishedPrompt>> publishedAll() {
            return Mono.error(new RuntimeException("控制面失联（演练注入）"));
        }

        @Override
        public Mono<List<Experiment>> activeExperiments() {
            return Mono.error(new RuntimeException("控制面失联（演练注入）"));
        }
    }

    @Test
    void 控制面失联_定时刷新不炸且降级次序正确() {
        PromptResolver resolver = new PromptResolver(new FailingChannel());

        resolver.refresh();   // 拉取失败被 warn 吞掉：控制面故障不传染数据面

        // 第二层：缓存为空 → 出厂文件兜底（本测试用不存在的业务线，故无出厂文件）
        // 第三层：连出厂文件都没有 → 明着拒绝，不静默用错提示词
        assertThrows(IllegalStateException.class,
                () -> resolver.resolve("no-such-line", "main-system"));
    }
}
```

**失败排查**：步骤 1 无同步日志 → `@EnableScheduling` 没开（§3.5）或 `@Scheduled` 方法不是 public；步骤 2 不生效 → `merge` 的版本比对条件写反（`>` 写成 `<`）；演练测试直接抛出 RuntimeException 而非走降级 → `refresh` 的 `err` 分支把异常重抛了。

### 3.3 policy 子包：进程内事件下发（Push 通道）

**先答三问**：①为什么策略要走 Push 而不是像配置那样 Pull？——策略里混着**安全与预算类规则**（某业务线配额烧穿了要立刻停），30 秒轮询窗口就是 30 秒的损失窗口；而策略变更频率低，Push 的常驻订阅成本可以接受——时效与频率的权衡就是 ADR-003。②Push 协议的命门是什么？——**版本单调**：乱序到达（先发后至）的旧推送必须被拒收，否则一次网络重排就能把新策略改回旧的。学习态进程内回调天然有序，但校验代码**现在就写**——生产态换 SSE/消息广播后网络重排是必然事件（ADR-010），拆分时不该补写消费方逻辑。③怎么替换才安全？——路由表放 `AtomicReference` **整体替换**：进行中的请求用旧表跑完，新请求用新表，永远读不到"改了一半"的路由表（02 篇 §3.7 已预埋此结构）。

**先答三问（RoutePolicy）**：①单条路由策略——某业务线"用哪家供应商的哪个模型、打到哪个端点、密钥在哪个环境变量"的四元组。②为什么此刻需要？——policy 子包管理的对象就是它；02 篇把路由表硬编码在网关内存（ModelRouter 初始化块），本迭代要让它变成"被下发的数据"。③为什么这么写？——字段与网关 `ModelRouter.RouteSpec` 一一对应，且 `keyEnvVar` 而非明文 key——**密钥永不下发**，只下发"去哪拿"的指针；两处字段同名同序，转换代码一眼可核。

`controlplane/policy/api/RoutePolicy.java`：

```java
package demo.demo05.controlplane.policy.api;

/** 单条路由策略：某业务线的模型供应商四元组（字段与网关 ModelRouter.RouteSpec 对齐）。 */
public record RoutePolicy(String supplier, String modelName, String endpoint, String keyEnvVar) {}
```

**先答三问（PolicyUpdate）**：①下发事件——版本号 + 路由全表快照 + 时间戳，Push 通道上流动的唯一消息类型。②为什么此刻需要？——PolicyRouteRefresher 的订阅回调消费的就是它；没有版本号，乱序防护无从谈起。③为什么这么写？——**全表快照而非单条增量**：运营改一条，控制面合并进全表再发——消费方整体替换、天然幂等（重放同版本无副作用）、无需感知"单条"语义；消息多带的那点数据，换来消费端逻辑复杂度的大幅下降。

`controlplane/policy/api/PolicyUpdate.java`：

```java
package demo.demo05.controlplane.policy.api;

import java.time.Instant;
import java.util.Map;

/** 下发事件：版本号 + **全表快照**（不是单条增量——快照式下发无漂移，消费方整体替换）。 */
public record PolicyUpdate(long version, Map<String, RoutePolicy> routes, Instant at) {}
```

**先答三问（PolicyListener）**：①订阅回调契约——数据面实现它来接收策略下发。②为什么此刻需要？——进程内 Push 的"推"端就是它；没有契约接口，DefaultPolicyPushChannel 只能回调具体类，订阅者与实现焊死。③为什么这么写？——`@FunctionalInterface` 单方法：实现方（PolicyRouteRefresher）本身是 Spring Bean，直接 implements 即完成订阅契约，无需额外适配器；生产态 SSE 客户端也实现同一接口（§6.2），网关侧消费代码零改动。

`controlplane/policy/api/PolicyListener.java`：

```java
package demo.demo05.controlplane.policy.api;

/** 订阅回调契约：数据面实现它来接收策略下发。 */
@FunctionalInterface
public interface PolicyListener {

    void onPolicyUpdate(PolicyUpdate update);
}
```

**先答三问（PolicyPushChannel）**：①数据面窄接口——订阅/退订/查当前版本，数据面对策略下发的全部依赖面。②为什么此刻需要？——02 篇预留的 `applyRoutes` 还缺"谁来调它"：本接口就是 02→03 的接缝。③为什么这么写？——只含订阅语义、不含管理动作（updateRoutes 在 PolicyAdminService）：订阅者不该有能力改策略——最小权限的类型化表达；`currentVersion()` 单独暴露，是 §6.2 心跳对账的数据源，学习态就位、生产态直接用。

`controlplane/policy/api/PolicyPushChannel.java`（数据面窄接口）：

```java
package demo.demo05.controlplane.policy.api;

/** Push 通道缝：数据面（网关）订阅进程内事件。生产态对应 SSE 长连接订阅（§6.2），接口不变。 */
public interface PolicyPushChannel {

    void subscribe(PolicyListener listener);

    void unsubscribe(PolicyListener listener);

    /** 控制面当前版本号（心跳对账的数据源，§6.2）。 */
    long currentVersion();
}
```

**先答三问（PolicyAdminService）**：①管理面窄接口——改路由、查当前视图、查审计。②为什么此刻需要？——PolicyAdminController 的依赖；不与订阅接口分离的话，端点能拿到 subscribe——给运营端点"退订网关"的能力是荒谬的权限。③为什么这么写？——`currentView()` 返回组合 DTO（版本+全表一次拿全），不让 Web 层拼两个 Mono——组合逻辑下沉服务层，避开 EventLoop 上 block 的陷阱（易错点见代码后关键点解读）。

`controlplane/policy/api/PolicyAdminService.java`（管理面窄接口）：

```java
package demo.demo05.controlplane.policy.api;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import reactor.core.publisher.Mono;

/** 管理面窄接口：运营改路由 + 状态查询 + 审计。数据面不依赖本接口。 */
public interface PolicyAdminService {

    /** 运营侧改某业务线路由：版本单调递增 + 全表快照广播 + 审计。 */
    Mono<PolicyUpdate> updateRoutes(String businessLine, RoutePolicy route, String actor);

    /** 当前生效视图：版本号 + 全表，一次调用拿全（组合 DTO，见下文关键点解读）。 */
    Mono<CurrentPolicyView> currentView();

    /** 控制面当前版本号（生产态心跳对账的数据源，§6.2）。 */
    long currentVersion();

    Mono<List<PolicyAuditEntry>> auditTrail();

    /** 管理查询的组合视图（版本号 + 路由全表）。 */
    record CurrentPolicyView(long version, Map<String, RoutePolicy> routes) {}

    /** 审计条目（学习态内存账本；生产态落 policy_change 表，§6.1）。 */
    record PolicyAuditEntry(long version, String businessLine, String actor,
                            String action, RoutePolicy route, Instant at) {}
}
```

**先答三问（DefaultPolicyPushChannel）**：①它是干什么的？——policy 子包的心脏：版本号、当前全表、监听器表、审计账本四件套 + 同步广播。②为什么此刻需要？——"策略集中+即时下发"本迭代的落点就是它；没有它，路由策略继续散在网关配置里（v2 痛点四）。③为什么这么写？——`AtomicLong` 版本只增不减（推送协议命门，ADR-010）；`AtomicReference` 持全表快照（读侧永远一致）；`CopyOnWriteArrayList` 存监听器（订阅者少、遍历多、几乎不增删——正是它的最佳场景）；广播在调用线程同步执行——进程内天然有序，且单监听者异常被捕获隔离（一个订阅者的 bug 不能拖垮下发）。

`controlplane/policy/internal/DefaultPolicyPushChannel.java`：

```java
package demo.demo05.controlplane.policy.internal;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import demo.demo05.controlplane.policy.api.PolicyAdminService;
import demo.demo05.controlplane.policy.api.PolicyListener;
import demo.demo05.controlplane.policy.api.PolicyPushChannel;
import demo.demo05.controlplane.policy.api.PolicyUpdate;
import demo.demo05.controlplane.policy.api.RoutePolicy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import reactor.core.publisher.Mono;

/**
 * 学习态：进程内事件发布（CopyOnWriteArrayList 监听器 + 同步回调）。
 * 生产态：SSE 长连接广播（Sinks.many().replay()，原理见 §6.2）——本类的版本化/审计/快照组装逻辑不变，
 * 只有"把 update 交给监听者"这一步换成网络推送。
 */
public class DefaultPolicyPushChannel implements PolicyPushChannel, PolicyAdminService {

    private static final Logger log = LoggerFactory.getLogger(DefaultPolicyPushChannel.class);

    /** 全局版本号：单调递增，只增不减（推送协议的命门，ADR-010）。 */
    private final AtomicLong version = new AtomicLong(0);

    /** 当前生效全表（快照式维护）。 */
    private final AtomicReference<Map<String, RoutePolicy>> current = new AtomicReference<>(Map.of());

    private final CopyOnWriteArrayList<PolicyListener> listeners = new CopyOnWriteArrayList<>();

    /** 审计账本（内存；生产态落 policy_change 表）。 */
    private final CopyOnWriteArrayList<PolicyAuditEntry> auditLog = new CopyOnWriteArrayList<>();

    @Override
    public Mono<PolicyUpdate> updateRoutes(String businessLine, RoutePolicy route, String actor) {
        return Mono.fromCallable(() -> {
            long v = version.incrementAndGet();
            // 单条更新 → 合并进全表 → 快照下发（消费方整体替换，不感知"单条"概念）
            Map<String, RoutePolicy> next = new HashMap<>(current.get());
            next.put(businessLine, route);
            Map<String, RoutePolicy> snapshot = Map.copyOf(next);
            current.set(snapshot);

            PolicyUpdate update = new PolicyUpdate(v, snapshot, Instant.now());
            auditLog.add(new PolicyAuditEntry(v, businessLine, actor, "update", route, update.at()));

            broadcast(update);
            return update;
        });
    }

    /** 同步广播：调用顺序即投递顺序（进程内天然有序）；单监听者失败不影响其他监听者。 */
    private void broadcast(PolicyUpdate update) {
        for (PolicyListener listener : listeners) {
            try {
                listener.onPolicyUpdate(update);
            } catch (Exception ex) {
                log.warn("策略监听器处理失败（不影响其他监听者）: {}", ex.getMessage());
            }
        }
    }

    @Override
    public void subscribe(PolicyListener listener) {
        listeners.add(listener);
    }

    @Override
    public void unsubscribe(PolicyListener listener) {
        listeners.remove(listener);
    }

    @Override
    public long currentVersion() {
        return version.get();
    }

    @Override
    public Mono<CurrentPolicyView> currentView() {
        return Mono.fromCallable(() -> new CurrentPolicyView(version.get(), current.get()));
    }

    @Override
    public long currentVersion() {
        return version.get();
    }

    @Override
    public Mono<List<PolicyAuditEntry>> auditTrail() {
        return Mono.fromCallable(List::copyOf(auditLog));
    }
}
```

**关键点解读（进程内事件）**：
- **为什么用自定义监听器接口而不是 Spring `ApplicationEventPublisher`**：两者都能做进程内广播（Spring 事件也是可行选项，`publishEvent` + `@EventListener`），但自定义接口把"订阅契约"显式放进了 **api 包**——它本来就是拆分缝的一部分（生产态 `PolicyPushChannel` 的远程实现就是这个接口的 SSE 版）。Spring 事件类型不进你的 api 包，拆分时反而要重构。
- **同步回调的顺序保证**：`broadcast` 在 `updateRoutes` 的调用线程里同步执行，监听者收到的顺序 = 发布顺序。进程内事件**没有**网络重排问题，但 `PolicyRouteRefresher` 的版本单调校验（下一步）仍然保留——它防的不是进程内乱序，是"生产态换传输层后"的乱序。这就是"故障模式预编码"。
- `CopyOnWriteArrayList` 适合"订阅者少、遍历多、几乎不增删"的场景——正是监听器列表的访问模式。
- 快照式下发（全表而非单条增量）：运营只改一条路由，但下发给消费方的是**合并后的全表快照**。消费方做整体替换，逻辑极简且无漂移；单条语义消失在控制面内部。

**先答三问（PolicyAdminController）**：①它是干什么的？——策略管理端点：学习态里运营改路由、核对全表、查审计的入口（8081）。②为什么此刻需要？——与 §3.1 同理：没有入口，策略下发无法被操作与验证（§3.3.1 探针全打在这里）。③为什么这么写？——只依赖管理窄接口；`GET /routes` 用组合 DTO 一次返回"版本+全表"（为什么不在 Web 层拼，见代码后关键点解读）。

`controlplane/policy/internal/PolicyAdminController.java`：

```java
package demo.demo05.controlplane.policy.internal;

import java.util.List;

import demo.demo05.controlplane.policy.api.PolicyAdminService;
import demo.demo05.controlplane.policy.api.PolicyAdminService.CurrentPolicyView;
import demo.demo05.controlplane.policy.api.PolicyAdminService.PolicyAuditEntry;
import demo.demo05.controlplane.policy.api.PolicyUpdate;
import demo.demo05.controlplane.policy.api.RoutePolicy;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Mono;

/** 策略管理端点（学习态运营入口，8081）。生产态 = policy-service 的 HTTP API（§6.3）。 */
@RestController
@RequestMapping("/controlplane/policy")
public class PolicyAdminController {

    private final PolicyAdminService adminService;

    public PolicyAdminController(PolicyAdminService adminService) {
        this.adminService = adminService;
    }

    @PutMapping("/routes")
    public Mono<PolicyUpdate> updateRoutes(@RequestBody UpdateRequest req) {
        return adminService.updateRoutes(req.businessLine(),
                new RoutePolicy(req.supplier(), req.modelName(), req.endpoint(), req.keyEnvVar()),
                req.actor());
    }

    /** 当前生效全表（含版本号）——人工核对数据面是否跟上。 */
    @GetMapping("/routes")
    public Mono<CurrentPolicyView> current() {
        return adminService.currentView();
    }

    @GetMapping("/audit")
    public Mono<List<PolicyAuditEntry>> audit() {
        return adminService.auditTrail();
    }

    public record UpdateRequest(String businessLine, String supplier, String modelName,
                                String endpoint, String keyEnvVar, String actor) {}
}
```

**关键点解读（为什么是 `currentView()` 组合 DTO，而不是在 Web 层拼）**：`GET /routes` 要同时返回"版本号 + 路由全表"两个信息。响应式的直觉陷阱是在控制器里拼装——先取路由表再单独取版本号，而把两个 Mono 的同步值拼到一起会诱使人写下 `block()`，这在 WebFlux EventLoop 上是铁律级禁止。正确解法是**把组合逻辑下沉到服务层**：`currentView()` 一次返回组合 DTO（`version` 与 `routes` 在同一个 `fromCallable` 里读取，天然是同一时刻的一致快照——比在 Web 层先后取两个值更正确，不是更将就）。以后写端点遇到"要同时返回两个来源的数据"，第一反应是组合 DTO（或 `Mono.zip`），永远不是 block。

**先答三问（PolicyRouteRefresher）**：①它是干什么的？——Push 通道的数据面落点：订阅进程内事件，校验后把路由表交给 ModelRouter。②为什么此刻需要？——02 篇 `applyRoutes` 写好了却无人调用（注释里写着"v3 起由 policy 下发"）；本类就是那个"谁"。③为什么这么写？——版本单调两道闸：先 `<=` 拒收旧推送（乱序/重放——生产态网络下必然出现，ADR-010），再 CAS 抢占防并发重复应用；两道都过才 `applyRoutes` 整体替换。易错点：把单调校验写进 ModelRouter 就错位了——路由器只管"按表路由"，下发协议的卫生归订阅者管。

网关侧订阅者——`gateway/policy/PolicyRouteRefresher.java`（02 篇预埋的 `applyRoutes` 缝在此接通）：

```java
package demo.demo05.gateway.policy;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import demo.demo05.controlplane.policy.api.PolicyListener;
import demo.demo05.controlplane.policy.api.PolicyPushChannel;
import demo.demo05.controlplane.policy.api.PolicyUpdate;
import demo.demo05.gateway.route.ModelRouter;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Push 通道数据面落点：版本单调拒收旧推送（ADR-010）+ 调 ModelRouter 原子替换路由表。
 * 02 篇 §3.7 注释预告的"v3 接口缝"就是本类。
 */
@Component
public class PolicyRouteRefresher implements PolicyListener {

    private static final Logger log = LoggerFactory.getLogger(PolicyRouteRefresher.class);

    private final PolicyPushChannel channel;
    private final ModelRouter modelRouter;

    /** 数据面已应用的最大版本号（单调防线：旧推送一律拒收）。 */
    private final AtomicLong lastVersion = new AtomicLong(0);

    public PolicyRouteRefresher(PolicyPushChannel channel, ModelRouter modelRouter) {
        this.channel = channel;
        this.modelRouter = modelRouter;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void subscribe() {
        channel.subscribe(this);
        log.info("已订阅策略下发通道，控制面当前版本 v{}", channel.currentVersion());
    }

    @Override
    public void onPolicyUpdate(PolicyUpdate update) {
        long last = lastVersion.get();
        if (update.version() <= last) {
            // 先发后至的旧推送：生产态 SSE/广播下必然出现（重连重放、网络重排），必须拒收
            log.warn("拒收旧版本策略推送: v{}（当前 v{}）——乱序防护（ADR-010）", update.version(), last);
            return;
        }
        if (!lastVersion.compareAndSet(last, update.version())) {
            // 并发竞争：别的线程先应用了更新，本次放弃（下一个更大版本会覆盖）
            log.info("版本竞争失败，放弃本次应用: v{}", update.version());
            return;
        }
        Map<String, ModelRouter.RouteSpec> routes = new HashMap<>();
        update.routes().forEach((line, policy) -> routes.put(line,
                new ModelRouter.RouteSpec(policy.supplier(), policy.modelName(),
                        policy.endpoint(), policy.keyEnvVar())));
        modelRouter.applyRoutes(routes);   // 原子引用整体替换：进行中的请求用旧表跑完
        log.info("路由策略更新生效: v{}，覆盖 {} 条业务线路由", update.version(), routes.size());
    }
}
```

**版本单调为什么值得一个专属单测**：把单调判断留在 `onPolicyUpdate`（纯状态机，不依赖网络与 Spring 上下文），`new` 两个对象 + Mockito verify 就能在 CI 里钉死 ADR-010——若这段逻辑混进订阅注册或广播流程，测它就得起整个应用上下文。单测（`src/test/java/demo/demo05/gateway/policy/PolicyRouteRefresherTest.java`）：

```java
package demo.demo05.gateway.policy;

import java.time.Instant;
import java.util.Map;

import demo.demo05.controlplane.policy.api.PolicyListener;
import demo.demo05.controlplane.policy.api.PolicyPushChannel;
import demo.demo05.controlplane.policy.api.PolicyUpdate;
import demo.demo05.controlplane.policy.api.RoutePolicy;
import demo.demo05.gateway.route.ModelRouter;

import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/** ADR-010 学习态验证：旧版本推送被拒收，路由表不回退。 */
class PolicyRouteRefresherTest {

    static class StubChannel implements PolicyPushChannel {
        @Override public void subscribe(PolicyListener listener) {}
        @Override public void unsubscribe(PolicyListener listener) {}
        @Override public long currentVersion() { return 0; }
    }

    @Test
    void 旧版本推送被拒收_路由表只应用一次() {
        ModelRouter router = Mockito.mock(ModelRouter.class);
        PolicyRouteRefresher refresher = new PolicyRouteRefresher(new StubChannel(), router);

        refresher.onPolicyUpdate(update(42, "internal-chat-2"));   // v42 生效
        refresher.onPolicyUpdate(update(41, "internal-chat"));     // 乱序旧推送
        refresher.onPolicyUpdate(update(42, "internal-chat-2"));   // 重放（等于当前版本）

        verify(router, times(1)).applyRoutes(anyMap());            // 只应用过 v42 一次，没有回退
    }

    private PolicyUpdate update(long v, String model) {
        return new PolicyUpdate(v,
                Map.of("da", new RoutePolicy("vllm", model, "http://llm-internal:8000/v1", "VLLM_API_KEY")),
                Instant.now());
    }
}
```

`PolicyUpdate` 的完整旅程（进程内版本；生产态对应图见 §6.2）：

```mermaid
sequenceDiagram
    participant OP as 运营（管理端点）
    participant PS as DefaultPolicyPushChannel<br/>(controlplane.policy)
    participant L as PolicyRouteRefresher<br/>(gateway)
    participant MR as ModelRouter<br/>(gateway.route)

    OP->>PS: PUT /controlplane/policy/routes（da 线切新模型）
    PS->>PS: 版本+1 + 合并全表快照 + 审计入账
    PS->>L: onPolicyUpdate(PolicyUpdate v=42)——同步回调
    L->>L: 版本单调校验（42 > 41 通过）+ CAS 抢占
    L->>MR: applyRoutes(全表快照)——原子引用整体替换
    Note over MR: 进行中的请求用旧表跑完<br/>新请求用新表
```

> **学习态**：Push = 进程内监听器回调（同一 JVM，毫秒级，天然有序）。／**生产态**：独立部署 + SSE 长连接广播（无需新依赖，WebFlux 原生支持 SSE；断线重连/重放/心跳对账机制见 §6.2）。`PolicyRouteRefresher` 的单调校验与 `applyRoutes` 调用**一行不改**——变的只是"事件怎么送到它手上"。

#### 3.3.1 本节测试与验证（策略下发与乱序防护）

**前置条件**：应用已启动（8081）；网关 `PolicyRouteRefresher` 已在启动日志显示"已订阅策略下发通道"。

**材料——策略探针**（端点来自 §3.3 PolicyAdminController）：

```bash
# 修改 da 线路由策略（触发 Push，观察应用日志）
curl -X PUT http://localhost:8081/controlplane/policy/routes \
  -H "Content-Type: application/json" \
  -d '{"businessLine":"da","supplier":"vllm","modelName":"internal-chat-2","endpoint":"http://llm-internal:8000/v1","keyEnvVar":"VLLM_API_KEY","actor":"op-bob"}'
# 核对当前生效全表与审计
curl http://localhost:8081/controlplane/policy/routes
curl http://localhost:8081/controlplane/policy/audit
```

**步骤与断言**：

| # | 操作 | 预期（PASS 判据） |
|---|------|------------------|
| 1 | 材料：PUT 改路由 | **同步**返回 `PolicyUpdate(version=1)`；应用日志"路由策略更新生效: v1"（进程内即时，无轮询延迟） |
| 2 | 紧接着经网关发一次 da 线请求 | 网关按新模型路由（`ModelRouter.resolve` 已是 internal-chat-2——原子替换生效） |
| 3 | 运行 §3.3 单测 | 乱序旧推送（v41）与重放（v42 重复）均被拒收，`applyRoutes` 只被调一次 |
| 4 | 再 PUT 一次 + 查 audit | version 单调递增到 2；audit 有两条记录（actor/action/route/at） |

**失败排查**：步骤 1 无"更新生效"日志 → `PolicyRouteRefresher` 没注册为 Bean（检查 `@Component` 与包扫描根）或 `subscribe` 的 `@EventListener(ApplicationReadyEvent)` 漏写；步骤 3 单测红 → 单调判断用了 `<` 而非 `<=`（重放 v42 应拒收）；步骤 2 路由没变 → `PolicyUpdate.routes` 不是全表快照（漏 `Map.copyOf`）或 `RouteSpec` 字段对错位。

### 3.4 config 子包：Pull + 版本号

**先答三问**：①配置为什么用 Pull 不用 Push？——运行时配置（工具开关、限流参数）允许秒级~30 秒级滞后，不值得为它维持常驻推送通道；量小、频低，30s 轮询的成本可以忽略——**时效要求决定通道选型**（与 §3.3 的策略正好相反，两相对照才好记）。②版本号为什么长在每个键上？——数据面比对用：新拉到的键版本 **更大才替换**，防止任何形式的旧值覆盖。③控制面挂了怎么办？——`get(key, fallback)`：缓存有值用缓存，没有用调用方给的默认值——配置拉取失败**绝不抛给业务**。

**先答三问（ConfigValue）**：①运行时配置的键值单元——key、value、version 三元组。②为什么此刻需要？——配置 Pull 协议的比对依据就是每键版本号；没有版本号，"变了才替换"退化为"每次全量覆盖"。③为什么这么写？——version 长在**键**上而非全局：数据面按键比对，一个键的旧值永远不会覆盖另一个键的新值；value 用字符串（开关、JSON 数组、阈值都能装），类型解析留给消费方——配置消费频率低，解析一次缓存即可。

`controlplane/config/api/ConfigValue.java`：

```java
package demo.demo05.controlplane.config.api;

/** 运行时配置键值（版本号单调递增，数据面比对用）。 */
public record ConfigValue(String key, String value, long version) {}
```

**先答三问（ConfigAdminService）**：①管理面窄接口——写配置（put）与查全量（all）。②为什么此刻需要？——ConfigAdminController 的写入口；与数据面 pullAll 分离后，业务代码拿不到写配置的能力（改配置是运营权限）。③为什么这么写？——put 的版本号"读旧值+1"：同键重复写单调递增、永不复位；学习态 ConcurrentHashMap 下读-改-写有竞态（并发写同键可能同号），生产态由 DB 自增/乐观锁兜底——接口语义先行钉死，实现各自加固。

`controlplane/config/api/ConfigAdminService.java`：

```java
package demo.demo05.controlplane.config.api;

import java.util.Map;

import reactor.core.publisher.Mono;

/** 管理面窄接口：写配置 + 查全量。 */
public interface ConfigAdminService {

    /** 写入并递增版本号（同 key 重复写 → version+1，不复位）。 */
    Mono<ConfigValue> put(String key, String value);

    Mono<Map<String, ConfigValue>> all();
}
```

**先答三问（ConfigPuller）**：①数据面窄接口——全量快照拉取（含每键版本号）。②为什么此刻需要？——ConfigResolver 的唯一依赖；也是 §6.3 拆分后远程 HTTP 客户端要实现的契约。③为什么这么写？——只有 `pullAll()` 全量一个方法：配置键总量小（几十个量级），"全量+版本比对"比增量协议简单一个数量级，且天然自愈（丢过的键下次全量拉回）。

`controlplane/config/api/ConfigPuller.java`：

```java
package demo.demo05.controlplane.config.api;

import java.util.Map;

import reactor.core.publisher.Mono;

/** 数据面 Pull 通道：全量快照（含每键版本号）。 */
public interface ConfigPuller {

    Mono<Map<String, ConfigValue>> pullAll();
}
```

**先答三问（DefaultConfigService）**：①它是干什么的？——config 子包唯一实现类：一张内存表 + 双窄接口。②为什么此刻需要？——控制面三模块的最简一员，用来把"Pull+版本号"协议的完整形态（写入递增版本、拉取带版本、消费方比对替换）在零外部依赖下跑通。③为什么这么写？——`pullAll()` 直接委托 `all()`：学习态管理面与数据面看同一快照；生产态两者可能不同源（管理写 DB、数据面读缓存层）——接口分开正是给这个分化预留的缝。

`controlplane/config/internal/DefaultConfigService.java`：

```java
package demo.demo05.controlplane.config.internal;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import demo.demo05.controlplane.config.api.ConfigAdminService;
import demo.demo05.controlplane.config.api.ConfigPuller;
import demo.demo05.controlplane.config.api.ConfigValue;

import reactor.core.publisher.Mono;

/** 学习态：内存配置表。生产态：DB 表/配置中心（§6.3），双接口不变。 */
public class DefaultConfigService implements ConfigAdminService, ConfigPuller {

    private final Map<String, ConfigValue> store = new ConcurrentHashMap<>();

    @Override
    public Mono<ConfigValue> put(String key, String value) {
        return Mono.fromCallable(() -> {
            long v = store.containsKey(key) ? store.get(key).version() + 1 : 1;
            ConfigValue cv = new ConfigValue(key, value, v);
            store.put(key, cv);
            return cv;
        });
    }

    @Override
    public Mono<Map<String, ConfigValue>> all() {
        return Mono.fromCallable(() -> Map.copyOf(store));
    }

    @Override
    public Mono<Map<String, ConfigValue>> pullAll() {
        return all();   // 数据面与管理面看到同一快照
    }
}
```

**先答三问（ConfigAdminController）**：①它是干什么的？——配置管理端点（8081）：PUT 写键值、GET 查询单键/全量。②为什么此刻需要？——§3.4.1 探针的落点；没有它，改配置只能改代码重启。③为什么这么写？——GET 单键从 `pullChannel`（数据面接口）读而不是 adminService：端点展示的就是"数据面将看到什么"——管理写入、数据面读出，一条链路核对到底；键不存在返回空 Mono（HTTP 404），消费方走 fail-safe 默认值。

`controlplane/config/internal/ConfigAdminController.java`：

```java
package demo.demo05.controlplane.config.internal;

import java.util.Map;

import demo.demo05.controlplane.config.api.ConfigAdminService;
import demo.demo05.controlplane.config.api.ConfigPuller;
import demo.demo05.controlplane.config.api.ConfigValue;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Mono;

/** 配置管理端点（学习态运营入口，8081）。生产态 = config-service 的 HTTP API（§6.3）。 */
@RestController
@RequestMapping("/controlplane/config")
public class ConfigAdminController {

    private final ConfigAdminService adminService;
    private final ConfigPuller pullChannel;

    public ConfigAdminController(ConfigAdminService adminService, ConfigPuller pullChannel) {
        this.adminService = adminService;
        this.pullChannel = pullChannel;
    }

    @PutMapping("/{key}")
    public Mono<ConfigValue> put(@PathVariable String key, @RequestBody String value) {
        return adminService.put(key, value);
    }

    @GetMapping("/{key}")
    public Mono<ConfigValue> get(@PathVariable String key) {
        return pullChannel.pullAll().map(all -> all.get(key));
    }

    @GetMapping
    public Mono<Map<String, ConfigValue>> all() {
        return pullChannel.pullAll();
    }
}
```

**先答三问（ConfigResolver）**：①它是干什么的？——配置的数据面消费端：30s 定时拉取 + 版本比对缓存 + fail-safe 读取。②为什么此刻需要？——运行时配置（限流参数、工具开关）01 篇起就有潜在需求但一直没有来源；控制面就位后第一个消费场景出现。③为什么这么写？——与 PromptResolver 同一套 Pull 协议但**不抽公共基类**：两者兜底语义不同（Prompt 缓存空了要看出厂文件、看不着就拒绝；配置缓存空了用调用方默认值）——为省一点重复而强行抽象，会把两种降级语义搅在一起；重复 30 行好过错误抽象。易错点：`get` 的 fallback 是调用方声明的"键未配置时的合理默认"，不是控制面下发的默认值。

数据面消费方——`platform/chat/internal/ConfigResolver.java`（与 PromptResolver 同一套 Pull 协议）：

```java
package demo.demo05.platform.chat.internal;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

import demo.demo05.controlplane.config.api.ConfigPuller;
import demo.demo05.controlplane.config.api.ConfigValue;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 运行时配置拉取：与 PromptResolver 同一套 Pull 协议（30s 比对版本号、本地缓存续命、fail-safe 默认值）。
 * 差别仅在兜底：配置允许"缓存也没有就用调用方默认值"——配置错了通常只是行为退化，不像 Prompt 是行为开关。
 */
@Component
public class ConfigResolver {

    private static final Logger log = LoggerFactory.getLogger(ConfigResolver.class);

    private final ConfigPuller channel;
    private final AtomicReference<Map<String, ConfigValue>> cache = new AtomicReference<>(Map.of());

    public ConfigResolver(ConfigPuller channel) {
        this.channel = channel;
    }

    @Scheduled(fixedDelay = 30_000)
    public void refresh() {
        channel.pullAll()
                .doOnNext(this::merge)
                .subscribe(
                        all -> log.info("配置全量同步完成，当前 {} 个键", all.size()),
                        err -> log.warn("配置拉取失败，沿用本地缓存/默认值: {}", err.getMessage()));
    }

    private void merge(Map<String, ConfigValue> fresh) {
        Map<String, ConfigValue> merged = new ConcurrentHashMap<>(cache.get());
        fresh.forEach((key, incoming) -> {
            ConfigValue existing = merged.get(key);
            if (existing == null || incoming.version() > existing.version()) {
                merged.put(key, incoming);
                log.info("配置更新生效: {} v{}", key, incoming.version());
            }
        });
        cache.set(Map.copyOf(merged));
    }

    /** 读取运行时配置；控制面不可达 → 本地缓存；缓存也空 → 调用方默认值（绝不抛给业务）。 */
    public String get(String key, String fallback) {
        ConfigValue v = cache.get().get(key);
        return v != null ? v.value() : fallback;
    }
}
```

> **学习态**：进程内 `ConfigPuller`（内存 Map）。／**生产态**：DB 表或配置中心（如 Nacos/Apollo；需按所选组件添加依赖），`pullAll` 语义不变——"全量快照 + 每键版本号"正是对接任何配置源的最小公共契约。

#### 3.4.1 本节测试与验证（配置 Pull 通道）

**前置条件**：应用已启动（8081，@EnableScheduling 已开）。

**材料——配置探针**（端点来自 §3.4 ConfigAdminController）：

```bash
curl -X PUT http://localhost:8081/controlplane/config/da.tools.enabled \
  -H "Content-Type: application/json" -d '["sql.query"]'
curl http://localhost:8081/controlplane/config/da.tools.enabled
```

**步骤与断言**：

| # | 操作 | 预期（PASS 判据） |
|---|------|------------------|
| 1 | 材料：PUT 后 GET | 返回 `{"key":"da.tools.enabled","value":"[\"sql.query\"]","version":1}`；再次 PUT 同 key → version=2（单调递增） |
| 2 | 数据面侧观察日志 | ≤30s 内"配置更新生效: da.tools.enabled v1"（30s 轮询节奏） |
| 3 | 改值后再观察 | 版本比对生效：只对 version 更大的键打"更新生效"日志 |
| 4 | `configResolver.get("no.such.key", "fallback-value")` | 返回 fallback（fail-safe 默认值，不抛异常） |

**失败排查**：版本不递增 → `put` 的 `containsKey` 分支漏读旧 version；步骤 2 无日志 → `ConfigResolver` 未注册或 @Scheduled 未开；步骤 4 抛 NPE → `get` 没走 fallback 分支。

### 3.5 装配根：bootstrap/ControlPlaneConfig

**先答三问（ControlPlaneConfig）**：①它是干什么的？——控制面的装配根：把内存实现绑定为 api 接口 Bean、打开 Pull 通道的调度开关。②为什么此刻需要它？——本篇全部 internal 实现都刻意**没有** `@Component` 注解，没有装配根它们一个 Bean 都不会存在——实现注册权上收，正是为了替换点唯一。③为什么放 bootstrap？（01 篇 `ToolWiringConfig` 已确立此范式）：控制面 internal 实现不该自己用 `@Component` 注册——那样"实现替换点"就散落进了实现类内部；放在装配根，**生产态把内存实现换成持久化/远程实现时，全项目只改这一个类**。同时 `@EnableScheduling` 也落在装配类上（Pull 通道依赖），不污染 01 篇已定稿的 `Demo05Application`。

`bootstrap/ControlPlaneConfig.java`：

```java
package demo.demo05.bootstrap;

import demo.demo05.controlplane.config.internal.DefaultConfigService;
import demo.demo05.controlplane.policy.internal.DefaultPolicyPushChannel;
import demo.demo05.controlplane.prompt.internal.DefaultPromptService;
import demo.demo05.controlplane.prompt.internal.ExperimentRegistry;
import demo.demo05.controlplane.prompt.internal.InMemoryPromptRepository;
import demo.demo05.controlplane.prompt.internal.PromptRepository;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * 控制面装配根：学习态内存实现的**唯一**绑定点。
 * 生产态升级路径（§6）：PromptRepository 换 Jdbc 实现只改第一行；三子包拆独立进程时
 * 本类拆为三个远程客户端配置类，消费方（注入 api 接口处）零改动。
 */
@Configuration
@EnableScheduling
public class ControlPlaneConfig {

    /** 存储缝绑定：换 JdbcPromptRepository（§6.1）只改这一行。 */
    @Bean
    public PromptRepository promptRepository() {
        return new InMemoryPromptRepository();
    }

    @Bean
    public ExperimentRegistry experimentRegistry() {
        return new ExperimentRegistry();
    }

    /**
     * 同一 Bean 实现双窄接口：注入点声明 PromptAdminService 得管理视图，
     * 声明 PromptPullChannel 得数据面视图——Spring 按接口类型匹配。
     */
    @Bean
    public DefaultPromptService promptService(PromptRepository repository, ExperimentRegistry experiments) {
        return new DefaultPromptService(repository, experiments);
    }

    @Bean
    public DefaultPolicyPushChannel policyPushChannel() {
        return new DefaultPolicyPushChannel();
    }

    @Bean
    public DefaultConfigService configService() {
        return new DefaultConfigService();
    }
}
```

**关键点解读**：
- `DefaultPromptService` 这个 Bean 同时实现 `PromptAdminService` 与 `PromptPullChannel`：`PromptAdminController` 与 `PromptResolver` 各自声明自己那个接口类型，Spring 按**接口类型**完成装配——消费方编译期只见窄接口，这就是 §2.2 说的"管控分离先是类型分离"。
- `@EnableScheduling` 在这里而非启动类：它属于"控制面 Pull 通道"这个特性的开关，跟着特性走，不污染全局启动类（01 篇的 `Demo05Application` 保持零改动）。

## 4. 验收标准

| # | 验收项 | 标准 |
|---|--------|------|
| 1 | Prompt 治理 | 修改→审批→发布全流程留痕（audit 可查）；回滚 < 1 分钟生效（指针移动 + 一次轮询，无需重启） |
| 2 | 下发时效 | 策略事件进程内即时（同步回调，毫秒级）；配置 Pull ≤ 35s 生效 |
| 3 | 版本一致性 | `GET /controlplane/policy/routes` 的版本号与网关 `PolicyRouteRefresher` 日志应用的最大版本一致（Prompt/Config 同理比对 `published`/`config` 快照） |
| 4 | 控制面容错 | 失联演练单测（§3.2.1 步骤 4）绿：控制面故障不传染数据面（缓存/出厂文件/默认值兜底，ADR-009） |
| 5 | 推送乱序防护 | 乱序单测（§3.3 步骤 3）绿：旧版本/重放推送被拒收（ADR-010） |
| 6 | 审计 | Prompt 与策略的全部变更可查 actor/action/diff/时间（两个 audit 端点） |

### 4.1 全篇回归验证（控制面整体）

> 探针材料已按主题上移：Prompt 治理→§3.1.1、数据面拉取→§3.2.1、策略下发→§3.3.1、配置 Pull→§3.4.1。本节只做跨模块回归。

| # | 操作 | 预期（PASS 判据） |
|---|------|------------------|
| 1 | `mvn clean package`（含本篇三个测试类：ArchitectureTest/§3.2.1/§3.3） | 编译通过、全部测试绿（ArchUnit 规则不破坏：business 未新增对 internal 的依赖——数据面只 import `controlplane.*.api`） |
| 2 | 同时改 Prompt（发布新版）+ 策略（PUT 路由）+ 配置（PUT 开关），观察三个数据面组件 | 三通道各自按时效生效（Prompt/配置 ≤30s、策略即时），互不干扰 |
| 3 | 发布新 Prompt 后立即发 da 线对话 | ≤30s 后对话使用新提示词（§3.2 消费方改造生效）；策略 PUT 后立即对话走新路由（§3.3 即时生效） |
| 4 | 回滚 Prompt 版本 | <1 分钟内业务侧回到旧提示词（验收项 1） |
| 5 | 检查端口与部署形态 | 全程仅 8081 一个端口（管理端点与业务端点同进程）；单 jar 单进程单 profile（application-demo05.yaml） |

**失败排查**：三通道互相拖慢 → 三个 Resolver 共用了同一个阻塞资源（学习态不应有：都是进程内调用）；停机演练时业务失败 → 某组件把控制面异常抛给了业务（检查 err 分支只记日志）。

## 5. 本迭代的 ADR

| # | 决策 | 理由 |
|---|------|------|
| ADR-008 | 控制面拆三个模块（prompt/policy/config）而非一个"大一统"控制面 | 变更频率与故障域不同（Prompt 高频/策略低频）；一统则任一模块发布影响全部。学习态先落为三子包（包边界预切割），生产态拆三进程（§6.3） |
| ADR-009 | Prompt 降级三层（控制面→出厂文件→拒绝启动） | 控制面 SLA 低于数据面是被允许的，前提是数据面有底线 |
| ADR-010 | 推送协议强制版本单调 +（生产态）断线重连 + 心跳对账 | 网络重排与推送丢失是必然事件，不是异常事件；学习态先落版本单调（进程内有序，校验防的是未来的传输层），重连/对账随 SSE 在 §6.2 讲解 |

### 5.1 本节核对（ADR）

- 三条 ADR 可回指正文落点：ADR-008→§2.2 三子包拓扑与 §6.3 拆分清单、ADR-009→§3.2 三层降级与 §3.2.1 演练单测、ADR-010→§3.3 `PolicyRouteRefresher` 版本单调 + §3.3.1 步骤 3 单测。

## 6. 生产态升级（学习态降级点的完整出口）

本篇共四处学习态降级，本节给出每一处的生产态完整方案。**升级动作的共同特征：接口不变、实现替换、调用方零改动**——这就是接口缝的价值。

### 6.1 存储升级：Prompt 仓储换 MySQL

> **学习态**：`InMemoryPromptRepository`（ConcurrentHashMap，重启即失）。／**生产态**：MySQL 持久化（**需在 pom.xml 中添加依赖**：`spring-boot-starter-jdbc` + `com.mysql:mysql-connector-j`，片段如下）。

**先答三问（两个依赖）**：①它们是干什么的？——`spring-boot-starter-jdbc` 提供 `JdbcClient` 与事务管理（数据访问骨架）；`com.mysql:mysql-connector-j` 是 JDBC 驱动（MySQL 线协议实现）。②为什么生产态升级时才引入？——学习态内存实现不需要它们；引早了，初学者要先背数据源配置再学管控分离，顺序颠倒。③为什么这么写？——驱动 `runtime` scope：编译期不碰驱动类、运行时才需要，依赖面最小化；选 `starter-jdbc` 而非 JPA——控制面是简单 CRUD+事务，`JdbcClient` 显式 SQL 比 ORM 映射直白且无懒加载陷阱。

```xml
<!-- 需在 pom.xml 中添加依赖（生产态；学习态不加） -->
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-jdbc</artifactId>
</dependency>
<dependency>
    <groupId>com.mysql</groupId>
    <artifactId>mysql-connector-j</artifactId>
    <scope>runtime</scope>
</dependency>
```

**先答三问（schema.sql）**：①它是干什么的？——控制面四张表的建表脚本：prompt 三表（版本化语义的物理落地）+ policy_change（策略审计）。②为什么此刻给出？——升级到 MySQL 时它是第一步，也是 §3.1 ER 图的最终物理形态。③为什么这么设计？——`UNIQUE KEY uk_version_prompt_no (prompt_id, version_no)` 用数据库唯一索引兜底版本号防重（学习态 `AtomicInteger` 的生产态对应物）；`idx_version_prompt_status` 覆盖"找某 Prompt 某状态的版本"（回滚查找走它）；`diff JSON` 用 MySQL 原生 JSON 类型，承接 PromptChange.diff 且可查询。

`schema.sql`（控制面库 `control_plane`——prompt 三表 + policy 审计表一次给全）：

```sql
CREATE TABLE IF NOT EXISTS prompt (
    id                   VARCHAR(64)  PRIMARY KEY,
    business_line        VARCHAR(16)  NOT NULL,
    name                 VARCHAR(64)  NOT NULL,
    current_version_id   VARCHAR(64)  NULL,
    UNIQUE KEY uk_prompt_line_name (business_line, name)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS prompt_version (
    id             VARCHAR(64)  PRIMARY KEY,
    prompt_id      VARCHAR(64)  NOT NULL,
    version_no     INT          NOT NULL,
    content        TEXT         NOT NULL,
    status         VARCHAR(16)  NOT NULL DEFAULT 'draft',
    created_by     VARCHAR(64)  NOT NULL,
    created_at     DATETIME(6)  NOT NULL,
    change_reason  VARCHAR(255) NULL,
    UNIQUE KEY uk_version_prompt_no (prompt_id, version_no),
    KEY idx_version_prompt_status (prompt_id, status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS prompt_change (
    id          BIGINT AUTO_INCREMENT PRIMARY KEY,
    version_id  VARCHAR(64) NOT NULL,
    actor       VARCHAR(64) NOT NULL,
    action      VARCHAR(16) NOT NULL,
    diff        JSON        NULL,
    at          DATETIME(6) NOT NULL,
    KEY idx_change_version (version_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS policy_change (
    id            BIGINT AUTO_INCREMENT PRIMARY KEY,
    version_no    BIGINT       NOT NULL,
    business_line VARCHAR(16)  NOT NULL,
    action        VARCHAR(16)  NOT NULL,
    route_json    TEXT         NULL,
    at            DATETIME(6)  NOT NULL,
    KEY idx_change_version (version_no)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
```

`JdbcPromptRepository` 生产态示意（实现 `PromptRepository`，**接口不变**；以下给两个代表性方法演示"阻塞 JDBC 进响应式链"的写法，其余方法同模式）：

```java
// 生产态示意代码（需先添加上文依赖并完成 schema 初始化后按此模式实证）：
// demo.demo05.controlplane.prompt.internal.JdbcPromptRepository
public class JdbcPromptRepository implements PromptRepository {

    private final JdbcClient jdbcClient;   // Spring Boot 自带，spring-boot-starter-jdbc 提供

    public JdbcPromptRepository(JdbcClient jdbcClient) {
        this.jdbcClient = jdbcClient;
    }

    @Override
    public Mono<PromptVersion> insertVersion(String promptId, String content, String status,
                                             String createdBy, String changeReason) {
        return Mono.fromCallable(() -> {
            Integer versionNo = jdbcClient.sql(
                    "SELECT COALESCE(MAX(version_no), 0) + 1 FROM prompt_version WHERE prompt_id = :pid")
                    .param("pid", promptId)
                    .query(Integer.class).single();
            String id = UUID.randomUUID().toString();
            LocalDateTime now = LocalDateTime.now();
            jdbcClient.sql("""
                    INSERT INTO prompt_version
                        (id, prompt_id, version_no, content, status, created_by, created_at, change_reason)
                    VALUES (:id, :pid, :vno, :content, :status, :author, :at, :reason)
                    """)
                    .param("id", id).param("pid", promptId).param("vno", versionNo)
                    .param("content", content).param("status", status)
                    .param("author", createdBy).param("at", now).param("reason", changeReason)
                    .update();
            return new PromptVersion(id, promptId, versionNo, content, status, createdBy, now, changeReason);
        }).subscribeOn(Schedulers.boundedElastic());   // 阻塞 JDBC 移出 EventLoop（响应式铁律）
    }

    @Override
    public Mono<PromptVersion> findPreviousPublished(String promptId, String excludeVersionId) {
        return Mono.fromCallable(() -> jdbcClient.sql("""
                SELECT id, prompt_id, version_no, content, status,
                       created_by, created_at, change_reason
                FROM prompt_version
                WHERE prompt_id = :pid AND status = 'published' AND id <> :vid
                ORDER BY version_no DESC LIMIT 1
                """)
                .param("pid", promptId).param("vid", excludeVersionId)
                .query(PromptVersion.class).optional()
                .orElseThrow(() -> new IllegalStateException("无可回滚版本: " + promptId)))
                .subscribeOn(Schedulers.boundedElastic());
    }
}
```

升级要点：

1. **接口不变、实现替换**：`ControlPlaneConfig.promptRepository()` 一行改绑 `new JdbcPromptRepository(...)`，`DefaultPromptService` 与全部消费方零改动——§3.1 定义存储缝时就把这次替换的成本压到了一行。
2. **`subscribeOn(boundedElastic)` 是 JDBC 实现的义务**：内存实现不加（无阻塞），JDBC 实现必须加——"接口不变"不等于"实现同质"，各实现对自己的执行模型负责。控制面调用频率低，boundedElastic 足够；这也不违反 WebFlux 铁律：EventLoop 上不发生任何 block。
3. **`UNIQUE KEY (prompt_id, version_no)` 兜底版本号**：学习态用 `AtomicInteger` 防重号（§3.1），生产态换并发提交时由数据库唯一索引兜底（撞号 → 插入失败 → 重试），两层防御对应两种实现形态。
4. **datasource 配置**（生产态 `application-demo05.yaml` 追加；凭证走环境变量）：`spring.datasource.url/username/password` 三项，指向控制面专用库——控制面库与业务库分库，故障域隔离。
5. 注意：`PromptVersion` 无 `@JsonProperty` 构造器标注，JDBC 映射依赖 `JdbcClient` 的列名→记录组件匹配（`prompt_id AS promptId` 别名对齐），不要试图把它直接 JSON 序列化入库（多态 SDK 对象序列化的坑，见 [附录 05-SpringAI2-API基准 §2.3] 的 round-trip 教训）。

### 6.2 策略下发升级：进程内事件 → SSE 长连接

> **学习态**：`DefaultPolicyPushChannel` 同步回调 `CopyOnWriteArrayList<PolicyListener>`。／**生产态**：policy-service 进程持有 `Sinks.many().replay().limit(N)` 广播流，数据面（网关进程）用 WebClient 订阅其 SSE 端点（`GET /policy/stream?fromVersion=`，WebFlux 原生支持，无新依赖）。本小节只讲机制与原理，不给跨进程代码。

```mermaid
sequenceDiagram
    participant OPS as 运营
    participant PS as policy-service（控制面进程）
    participant GW as llm-gateway（数据面进程）

    OPS->>PS: PUT /policy/routes（改路由）
    PS->>PS: 版本化 + 审计落库 + Sinks 广播
    PS-->>GW: SSE 推送 PolicyUpdate(v=42)
    GW->>GW: 版本单调校验 + 原子替换路由表
    Note over PS,GW: SSE 是单向推送，无 ACK 语义——<br/>推送丢失靠"重连 + fromVersion 重放"补齐
    GW-->>PS: 心跳上报当前生效版本（对账兜底）
```

生产态机制的四个支柱（学习态已就位其中第 1 个，其余三个在拆分时随传输层实现）：

| 支柱 | 解决什么 | 机制 |
|------|---------|------|
| 1. 版本单调 | 乱序/重放的旧推送覆盖新策略 | `filter(v > lastVersion)`——已在 §3.3 `PolicyRouteRefresher` 落地 |
| 2. 断线重连 | 连接抖动后错过推送 | `retryWhen(Retry.backoff(...))` 指数退避重连，重连时带上次已应用版本 `fromVersion` |
| 3. 服务端重放缓冲 | 重连后补发错过的事件 | `Sinks.many().replay().limit(100)`：新订阅者/重连者可拿到最近 100 条事件，与 fromVersion 求交集补齐 |
| 4. 心跳对账 | 极端情况（事件全部丢失）下发现漂移 | 数据面定期上报"当前生效版本"，与控制面 `currentVersion` 比对，不一致触发全量拉取 |

原理要点：
- **为什么重放缓冲是 `limit(N)` 而不是全部**：策略事件只增不减地全量重放，几个月后重连一次要回放几万条；`limit(100)` 保证"短暂断线可无损补齐"，更长的缺口由**心跳对账**（支柱 4）用全量拉取兜底——快速路径 + 兜底路径分层，不追求单机制覆盖一切。
- **SSE 没有消费确认**：与 MQ 不同，SSE 推完即忘。这不是缺陷而是取舍——策略下发的正确性不靠传输层确认，靠**版本对账**（最终一致），换来的是无需消息中间件（ADR-003 已否决为两位数日事件量引入 Kafka）。
- **反向代理缓冲坑**：生产态网关（Nginx 等）默认会缓冲 SSE 流导致"秒级"变"分钟级"，需对 SSE 路径关闭缓冲（如 `X-Accel-Buffering: no`）——这是 SSE 上生产最常见的翻车点。
- **心跳对账的频率**：分钟级即可（它是兜底不是主路径）；对账不一致的处理是全量拉取 + 版本单调校验后整体替换——`PolicyRouteRefresher` 无需为"拉取补齐"新增逻辑，快照式下发让它天然幂等。

### 6.3 拆分为三个独立进程的动作清单

包 → 进程的拆分是**部署动作**，不是设计动作——设计（接口缝、版本化、状态机、单调校验）已全部就位。逐子包拆分动作：

| 拆分项 | 学习态（本篇） | 生产态动作 |
|--------|---------------|-----------|
| 进程 | 三子包同驻 8081 | 每子包一个独立 Spring Boot 应用（prompt/policy/config-service），独立端口、独立部署与扩缩容 |
| `PromptPullChannel` | 进程内接口，`@Scheduled` 直接调 | 远程实现：定时器调 `GET /prompts/published`（HTTP 客户端实现同一接口），`PromptResolver` 零改动 |
| `PolicyPushChannel` | 进程内监听器注册 | SSE 订阅客户端实现同一接口（§6.2 四支柱），`PolicyRouteRefresher` 零改动 |
| `ConfigPuller` | 进程内接口 | 远程实现：调 `GET /config`（全量快照），`ConfigResolver` 零改动 |
| 管理端点 `/controlplane/**` | 同进程运营入口 | 随各控制面服务独立暴露，前面挂运营控制台 |
| `bootstrap/ControlPlaneConfig` | 内存实现绑定 | 拆为三个客户端配置类（每服务一个），数据面应用只保留"远程客户端 Bean" |
| 存储 | 内存 Map | MySQL（§6.1）；policy 审计落 `policy_change` 表 |
| 配置 | 内存 Map | DB 表或配置中心（Nacos/Apollo，按选型加依赖） |

**拆分的判据**（何时值得拆）：控制面与数据面的**发布节奏**开始互相牵制（改 Prompt 要重启网关）、**故障域**开始互相传染（控制面 OOM 拖垮数据面）、或**合规**要求变更系统物理隔离——三者出现其一才拆。学习态阶段它们都不成立，这正是"包边界先行"的依据（呼应 ADR-001 与 [00-需求分析与架构设计 §3.1] 的映射规则）。

### 6.4 本节核对（生产态升级）

- 四处学习态降级（内存仓储、进程内事件、同进程端点、同进程配置）在本节均有出口：6.1 存储、6.2 推送、6.3 拆分清单（端点与配置随清单拆出）。
- 6.2 四支柱中"版本单调"已在本篇落地并单测验证（§3.3），与 ADR-010 的"学习态先落"口径一致。

## 7. v3 的痛点（驱动下一迭代）

控制面就位后，能力复用的矛盾浮上水面：

1. **工具重复实现**：客服线和数据线都要"查订单"，两份代码、两份权限配置、两份审计——重复是其次，**权限口径不一致**才是风险
2. **工具硬编码**：`chat-core` 的工具集编译期写死（01 篇 `ToolWiringConfig` 装配静态 Map），新增工具要发版业务应用
3. **工具无法独立扩缩容**：重 IO 的 SQL 工具和轻量的 FAQ 工具挤在同一进程

→ [04-工具服务化与注册中心.md](04-工具服务化与注册中心.md)

### 7.1 本节核对（v3 痛点衔接）

- 三条痛点与本篇及 01 篇实现一致：工具确在各业务模块内重复（01 篇 §3.11）、工具集确在 `ToolWiringConfig` 编译期写死、工具与业务同进程。
- 三条痛点均由 04 篇工具服务化 + 注册中心解答。
