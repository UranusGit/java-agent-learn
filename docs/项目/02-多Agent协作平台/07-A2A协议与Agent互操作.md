# 07-A2A 协议与 Agent 互操作

> **定位**：走出平台边界。前六篇的 Agent 全部注册在同一个进程内的注册中心——路由、委派、审批都假定 Agent 是"自己人"。本篇引入 A2A（Agent-to-Agent）协议适配层，补齐四个互操作能力：**远端 Agent 发现**（抓取伙伴组织的 Agent Card）、**A2A 任务委托**（跨组织请求 / SSE 进度 / 产物回填 / 反问续跑）、**能力发布**（外部组织发现并调用本平台 Agent）、**信任边界**（出站 scope 校验 + DLP 脱敏 + 全量审计），并厘清 **MCP 与 A2A「工具桥 / Agent 桥」的互补关系**。读完这篇，你的平台从"单组织编排系统"演进为"可互操作的开放协作平台"。
>
> **本篇组织 = 步骤流**：7 个步骤，每步一小段代码（≤50 行）+ `✅ 立即验证`（完整 curl + 预期输出原文 + 一行失败排查）。**抄完一步、跑一步、看到效果，再进下一步**。
>
> **学习态口径（重要）**：A2A 是跨组织协议，真实形态涉及独立部署、公网端点、mTLS/OAuth2。学习态用**同进程双子包互调 + HTTP 端点契约**承载协议语义——`partner/legal/` 子包扮演"另一个组织的法务 Agent"（教学替身，显式标注），它与平台侧零 Java 依赖、只认 HTTP 端点与线格式，与真实跨组织调用的唯一区别是部署形态。真实网络 / mTLS / 外部注册表全部放 §8「生产态升级」。
>
> **API 真实性**：Spring AI 2.0 **无官方 A2A SDK**——本篇 A2A 协议适配层（AgentCard / A2aClient / 报文形状）为**自研概念代码**（ADR 002-18），字段以 [前沿 00-A2A协议](../../前沿/00-A2A协议.md) 调研的规范草案为准；`WebClient`、`ServerSentEvent`、`ResponseStatusException`、`WebClient.Builder` 自动装配均为 Spring 真实 API；Jackson 统一 Boot 4.1 自动装配的 **tools.jackson 3.x** `ObjectMapper`（与 03 篇 SSE 序列化同款）。

> **前置阅读**：[04-任务委派与路由](04-任务委派与路由.md)（AgentRouter 评分路由 + ApprovalGateway 审批网关——本篇直接复用，零改动）。
>
> **关联锚点**：[前沿 00-A2A协议](../../前沿/00-A2A协议.md)（协议调研与规范细节）、[教程 02-SpringAI核心机制/07-MCP协议](../../教程/02-SpringAI核心机制/07-MCP协议.md)、[教程 04-企业级架构主干/11-安全与权限控制](../../教程/04-企业级架构主干/11-安全与权限控制.md)、[附录 08-Agent安全深度](../../附录/08-Agent安全深度/)（DLP 专题）。

---

## 1. 四问

| 问 | 答 |
|----|----|
| **新增了什么需求** | ① 法务部的合规 Agent（另一个组织、另一套技术栈）要参与"发布报告"编排，但不愿共享代码与注册中心；② 平台缺"专业合规审核"能力，市场上 SaaS Agent 可按卡片接入；③ 兄弟组织想复用我们的研究 Agent，不想复制代码；④ 跨组织调用的 scope 授权、脱敏、审计此前完全没有概念 |
| **影响了哪些模块** | 新增 `service/a2a/` 子域七类（`RemoteCardStore`/`AgentCardCatalog`/`A2aClient`/`A2aEventParser`/`A2aAgentAdapter`/`OutboundGuard`/`AgentCardPublisher`）+ `partner/legal/` 教学替身两类 + `model/AgentCard` + `config/A2aProperties` + 三个 controller；`DagEngine` 增量演化（执行通道分流 `remote:` 前缀）；`AgentRegistry`、`AgentRouter`、`ApprovalGateway`、`TaskStateStore`、SSE 事件流**全部复用零改动** |
| **架构如何演进** | 注册中心从「单层（本地 yml 定义）」演进为「**双层：本地定义 + 远端卡片目录**」；执行层从「只有本地 LLM 通道」演进为「**本地执行 + A2A 远端委托**双通道」；信任模型从「进程内隐式信任」演进为「**显式最小授权**」（出站 scope 白名单 + DLP 脱敏 + 审计，入站 Bearer 凭证） |
| **上一版痛点是什么** | ① [04 §4 AgentRouter] 只能在"自己人"里评分选人，跨组织无能为力；② 外部组织复用我们 Agent 的唯一方式是"复制代码 + 复制 Prompt"，两周后行为分叉无感知；③ 平台没有"组织"概念，任何接入方都拿到全部能力；④ A2A 与 MCP 的分工没有想清楚，容易把"接工具"和"接 Agent"混为一谈 |

### 1.1 与 04/06 篇的衔接

04 篇结束时：`AgentRouter` 五维评分路由 + 审批节点 `BLOCKED` 挂起（`/demo02/tasks/{taskId}/approve` 三决策）全部就位。本篇做三件事：**让远端 Agent 以 `remote:` 前缀注册进同一个注册中心**（路由引擎对本地/远端同权评分，DagEngine 只加一个通道分流）；**把"远端 Agent 反问"映射到 04 篇审批网关**（`input_required` = 意图已定、执行未发生 = BLOCKED，零新机制）；**给所有出站流量加一道信任边界**。06 篇的重试/补偿/断点续跑与远端委托正交——远端节点 FAILED 照样走既有的失败三级化。

---

## 2. 目标与量化验收

| # | 目标 | 验收（全部可 curl / 看日志 / 查快照） |
|---|------|-------------------------------------|
| 1 | 远端发现 | 目录刷新后 `GET /demo02/a2a/catalog` 返回 legal-agent 卡片，`GET /demo02/agents` 出现 `remote:legal-agent`（步骤 2） |
| 2 | 跨组织委托 | 编排任务的合规审核节点路由到远端：快照 `assignedAgentId=remote:legal-agent`、`result` 为审核意见，事件流出现 `node_started`（步骤 4） |
| 3 | 反问续跑 | 委托文本缺合同编号 → 节点 `BLOCKED` + 审批单出现 → APPROVE（comment 即补充信息）→ 远端续跑 → 节点 `DONE`（步骤 4） |
| 4 | 信任边界 | 出站 100% 过 `OutboundGuard`：委托文本含手机号 → 替身收件箱显示 `[REDACTED]`；scope 越界 → 审计行 `DENY` + 节点 `FAILED`；`GET /demo02/a2a/audit` 全量可查（步骤 5） |
| 5 | 能力发布 | `GET /demo02/a2a/agent-card` 只返回白名单 Agent；入站无凭证 401、有凭证 SSE 对话（步骤 6） |
| 6 | 部署形态不变 | 单 jar 单进程、8081、零新中间件——partner 为同进程教学替身（全篇） |

**本篇明确不做**：A2A 推送通知（Webhook 回调）、跨组织分布式事务（远端失败只置节点 FAILED，不做跨组织 Saga）、目录联邦（多组织目录互相转发）、mTLS/OAuth2 与定时抓取（§8 生产态升级）。

---

## 3. A2A 三分钟速览与本篇建成的结构总览

### 3.1 为什么需要 A2A：平台边界的三个场景

| 场景 | 现状（平台内闭环） | 需要（跨组织互操作） |
|------|------------------|-------------------|
| 法务部合规 Agent 参与"发布报告"编排 | 让法务把 Agent 代码搬进我们的仓库、注册进我们的注册中心——**组织上不可行**（他们的 Agent 挂着内部知识库与权限） | 本平台作为 A2A **客户端**，把"合规审核"作为任务委托给他们的端点 |
| 平台缺专业能力 | 自建 Agent 用通用模型硬扛，专业质量不达标 | SaaS Agent 提供卡片端点，按能力声明接入 |
| 兄弟组织想复用我们的研究 Agent | 复制代码 + 复制 Prompt + 各自维护，两周后行为分叉 | 我们发布 Agent Card，对方按卡片调用，**Prompt / 记忆 / 内部状态不外泄** |

三个场景指向同一个缺口：平台需要一种**跨组织的 Agent 调用契约**——描述能力（发现）、描述任务（委托）、描述身份（信任）。这正是 A2A 的三个契约单位。

### 3.2 三个契约单位与双层注册中心

| 契约单位 | 是什么 | 本篇落点 |
|---------|--------|---------|
| **Agent Card** | 能力名片：`skills[].tags` 声明会什么、`url` 声明在哪调 | 步骤 1 替身发布 / 步骤 2 抓取 / 步骤 6 本平台发布 |
| **Task** | 委托单位：有状态机（working / input_required / completed…）、可流式、可反问 | 步骤 3 客户端 / 步骤 4 接入编排与审批 |
| **信任** | 最小授权：出站 scope + DLP + 审计；入站凭证 | 步骤 5 出站 / 步骤 6 入站 |

双层注册中心是本篇的架构主轴（远端 Agent 不是"另一类资源"，而是注册中心里一种 `remote:` 前缀的 `AgentDefinition`）：

```mermaid
flowchart TB
    subgraph 本平台["本平台（编排方，demo.demo02 单工程）"]
        ENGINE["DagEngine + AgentRouter<br/>本地/远端同权评分"]
        CATALOG["AgentCardCatalog<br/>抓取伙伴卡片 → remote: 注册"]
        ADAPTER["A2aAgentAdapter<br/>节点执行 → A2A 委托"]
        GUARD["OutboundGuard<br/>scope + DLP + 审计"]
        PUB["AgentCardPublisher<br/>白名单 → Agent Card"]
        INBOUND["A2aInboundController<br/>入站委托（Bearer 校验）"]
    end

    subgraph 伙伴组织["伙伴组织（教学替身：同进程 partner/legal 子包）"]
        LC["legal-agent<br/>agent-card + tasks/sendSubscribe"]
    end

    subgraph 外部调用方["外部调用方（生产态：兄弟组织的平台）"]
        EXT["对方的编排系统"]
    end

    CATALOG -->|"GET /demo02/partner/legal/agent-card"| LC
    ADAPTER --> GUARD
    GUARD -->|"tasks/sendSubscribe（JSON-RPC）"| LC
    PUB -->|"GET /demo02/a2a/agent-card"| EXT
    EXT -->|"POST /demo02/a2a/research-agent（Bearer）"| INBOUND

    style 本平台 fill:#e8f5e9
    style 伙伴组织 fill:#e3f2fd
    style 外部调用方 fill:#f3e5f5
```

A2A 把 Agent 间交互抽象为**任务（Task）**而非请求-响应——任务有状态机、可长时间运行、可反问。它与平台 `NodeStatus` 的映射是适配层的核心契约：

```mermaid
stateDiagram-v2
    state "A2A Task（远端任务）" as A2A {
        [*] --> working
        working --> input_required
        input_required --> working
        working --> completed
        working --> failed
        completed --> [*]
        failed --> [*]
    }

    note right of working
        平台侧 RUNNING
        过程帧打 [A2A] progress 日志
    end note
    note right of input_required
        平台侧 BLOCKED
        复用 04 篇审批网关
    end note
    note right of completed
        平台侧 DONE
        artifact 文本回填 node.result
    end note
    note right of failed
        平台侧 FAILED
        引擎失败收敛（06 篇重试照常适用）
    end note
```

| A2A 状态 | 平台 NodeStatus | 适配动作（`A2aAgentAdapter.translate`） |
|----------|----------------|--------------------------------------|
| `working` | RUNNING | 过程说明打 `[A2A] progress` 日志（Message 不进节点结果） |
| `input_required` | BLOCKED | 生成审批单复用 04 篇网关；APPROVE 后 `tasks/send` 续跑 |
| `completed`（artifact） | DONE | 产物文本回填 `DagNode.result`，触发下游调度 |
| `failed` | FAILED | 引擎失败收敛（06 篇失败三级化照常适用） |
| `canceled` | FAILED | 显式取消按失败处理（生产态再语义化） |

### 3.3 本篇建成的结构总览

代码按步骤逐步出现，**不要提前抄**——树里每个目录都标注它出现在哪一步、为什么此刻创建（铁律九）：

```
demo.demo02/
├── controller/                          # 对外 REST/SSE 端点（/demo02/**），最薄壳只转发
│   ├── A2aAdminController.java          # 步骤 2 建（目录刷新+查询）→ 步骤 3 +委托探针 → 步骤 5 +审计查询
│   ├── AgentCardController.java         # 步骤 6 新增：GET /demo02/a2a/agent-card（对外发布）
│   └── A2aInboundController.java        # 步骤 6 新增：POST /demo02/a2a/{agentId}（入站委托，Bearer 校验）
├── service/
│   ├── a2a/                             # 互操作子域（本篇新增的第四个子域包，与 engine/agent/store 平级）
│   │   ├── RemoteCardStore.java         # 步骤 2 新增：远端卡片仓（agentId → Agent Card）
│   │   ├── AgentCardCatalog.java        # 步骤 2 新增：目录抓取 → remote: 前缀注册
│   │   ├── A2aClient.java               # 步骤 3 新增：委托订阅客户端（JSON-RPC 线格式 + SSE 消费）
│   │   ├── A2aEventParser.java          # 步骤 3 新增：远端帧归一化（协议演进只改这里）
│   │   ├── A2aAgentAdapter.java         # 步骤 4 新增：远端执行适配（只翻译，不发明治理）
│   │   ├── OutboundGuard.java           # 步骤 5 新增：出站 scope + DLP + 审计
│   │   └── AgentCardPublisher.java      # 步骤 6 新增：白名单发布器
│   ├── engine/
│   │   └── DagEngine.java               # 04 篇已建 → 步骤 4 增量：执行通道分流 remote: 前缀
│   └── agent/
│       └── AgentRegistry.java           # 01 篇已建，零改动——remote: AgentDefinition 直接 register
├── partner/legal/                       # 教学替身（同进程模拟外部组织；与平台侧零 Java 依赖，只走 HTTP）
│   ├── controller/LegalAgentController.java  # 步骤 1 建 → 步骤 5 +inbox 查询端点
│   └── service/LegalAgentService.java        # 步骤 1 建 → 步骤 5 +最近委托文本记录
├── model/
│   └── AgentCard.java                   # 步骤 1 新增：A2A 卡片契约（发现机制的数据单位）
└── config/
    └── A2aProperties.java               # 步骤 2 建（partnerCards）→ 步骤 6 增量（发布白名单/入站凭证）
```

> `partner/legal/` 是 00 篇 §7 结构树之外的本篇新增顶层子域——它是"外部组织的 Agent 在学习态的替身"，与 `service/a2a/`（平台的互操作能力）是两个不同"组织"的代码，互相零 import、只走 HTTP，这正是跨组织互操作的教学边界。

---

## 4. 步骤流（抄一步、跑一步）

### 步骤 1：教学替身——外部法务 Agent 的 A2A 端点

**为什么**：互操作的第一课是"对面不是你的代码"。真实世界里法务 Agent 是另一家组织的独立服务；学习态我们**先把这个"别人"造出来**——`partner/legal/` 子包扮演它，用三件事冒充一个真实远端：**Agent Card**（能力名片）、**tasks/sendSubscribe**（委托 + SSE 进度流）、**tasks/send**（补充输入续跑）。它被谁消费？步骤 2 的目录抓取与步骤 3 的委托客户端——本步只建替身，先把"远端长什么样"定型。`AgentCard` 放 `model/`（它是双方共认的线格式契约，类比 OpenAPI 文档）；三问——① 干什么：一次远端 Agent 能力的自描述；② 为什么此刻：卡片是 A2A 的一切交互的起点，替身第一步就要发布它；③ 为什么这么写：record + Jackson 序列化产出线格式（全项目零手写 JSON），`skills[].tags` 直接复用平台 capability 标签——步骤 2 注册后路由才可能命中。

`demo/demo02/model/AgentCard.java`：

```java
package demo.demo02.model;

import java.util.List;

/**
 * A2A Agent Card——互操作的"发现契约"：一个远端自主 Agent 的能力名片。
 * 自研协议适配层的概念代码（Spring AI 2.0 无官方 A2A SDK），字段以 [前沿 00-A2A协议] 为准。
 */
public record AgentCard(
        String name,                      // Agent 稳定标识（对端注册 remote: 前缀的键）
        String description,               // 能力描述（供调用方路由决策）
        String version,                   // 卡片版本
        String url,                       // A2A 委托端点基地址
        Capabilities capabilities,        // streaming / pushNotifications
        List<Skill> skills,               // 能力声明（tags 对齐平台 capability 标签）
        Authentication authentication) {  // 认证方式声明

    public record Capabilities(boolean streaming, boolean pushNotifications) {}

    public record Skill(String id, String name, String description,
                        List<String> tags,            // 语义标签——路由匹配与 scope 校验的依据
                        List<String> inputModes,      // text / file / data
                        List<String> outputModes) {}

    public record Authentication(String type, String credentials) {}   // bearer / oauth2
}
```

`demo/demo02/partner/legal/service/LegalAgentService.java`（替身的剧本化业务：含合同编号 → 审核意见；不含 → 反问。整个"远端组织"的行为就这一个类）：

```java
package demo.demo02.partner.legal.service;

import org.springframework.stereotype.Service;

import reactor.core.publisher.Flux;

import java.time.Duration;

/**
 * 法务 Agent 的剧本化业务（教学替身）：委托文本含合同编号（HT-）→ 审核意见产物；
 * 不含 → input_required 反问。真实远端是另一个组织的私有实现——替身可读性优先。
 */
@Service
public class LegalAgentService {

    /** 远端事件帧（线格式，学习态扁平化：kind ∈ status-update | input-required | artifact）。 */
    public record PartnerEvent(String kind, String status, String text) {}

    /** 处理一次委托输入：流式给出过程帧 + 终态帧（delayElements 模拟远端耗时，非阻塞）。 */
    public Flux<PartnerEvent> handle(String promptText) {
        Flux<PartnerEvent> working = Flux.just(
                        new PartnerEvent("status-update", "working", "收到委托，读取待审条款"),
                        new PartnerEvent("status-update", "working", "对照合规清单逐条检查"))
                .delayElements(Duration.ofMillis(200));
        if (promptText.contains("合同编号") || promptText.contains("HT-")) {
            return working.concatWithValues(new PartnerEvent("artifact", "completed",
                    "审核意见：条款合规。合同编号见委托文本，敏感字段已按清单核验，可以签署。"));
        }
        return working.concatWithValues(new PartnerEvent("input-required", "input_required",
                "请提供合同编号（形如 HT-2026-xxx），法务审核必须归档到具体合同"));
    }
}
```

`demo/demo02/partner/legal/controller/LegalAgentController.java`（一个类分两段连续展示，先抄第一段）：

```java
package demo.demo02.partner.legal.controller;

import demo.demo02.model.AgentCard;
import demo.demo02.partner.legal.service.LegalAgentService;
import demo.demo02.partner.legal.service.LegalAgentService.PartnerEvent;

import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Flux;

import tools.jackson.databind.ObjectMapper;

import java.util.List;

/**
 * 外部法务 Agent 的 A2A 端点（教学替身）：生产态它是另一家组织的独立服务，学习态
 * 折叠进同一进程——替身与平台侧零 Java 依赖，互相只见 HTTP 端点与线格式。
 * 路径按项目纪律收敛到 /demo02 前缀；tasks/sendSubscribe 等方法名保留在 A2A 语义里（§8）。
 */
@RestController
@RequestMapping("/demo02/partner/legal")
public class LegalAgentController {

    /** 委托请求承接端 DTO（JSON-RPC 形态——双方各自定义，线格式一致即契约）。 */
    public record Part(String type, String text) {}

    public record DelegateMessage(String role, List<Part> parts) {}

    public record DelegateParams(String id, DelegateMessage message) {}

    public record DelegateRequest(String jsonrpc, String id, String method, DelegateParams params) {}

    private final LegalAgentService service;
    private final ObjectMapper objectMapper;

    public LegalAgentController(LegalAgentService service, ObjectMapper objectMapper) {
        this.service = service;
        this.objectMapper = objectMapper;
    }
```

第二段（同一个类，紧接上文继续抄）：

```java
    /** Agent Card：发现契约（record 序列化产出线格式，零手写 JSON）。 */
    @GetMapping("/agent-card")
    public AgentCard card() {
        return new AgentCard("legal-agent", "法务合规审核 Agent：对照合规清单审核文本条款，返回审核意见",
                "1.0.0", "http://localhost:8081/demo02/partner/legal/a2a",
                new AgentCard.Capabilities(true, false),
                List.of(new AgentCard.Skill("legal:compliance", "compliance", "法务合规审核",
                        List.of("compliance"), List.of("text"), List.of("text"))),
                new AgentCard.Authentication("bearer", "required"));
    }

    /** 委托并订阅（A2A tasks/sendSubscribe）：SSE 帧流。 */
    @PostMapping(value = "/a2a/tasks/sendSubscribe", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<String>> sendSubscribe(@RequestBody DelegateRequest request) {
        return stream(request);
    }

    /** 补充输入续跑（A2A tasks/send，调用方复用同一 a2aTaskId）。 */
    @PostMapping(value = "/a2a/tasks/send", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<String>> send(@RequestBody DelegateRequest request) {
        return stream(request);
    }

    private Flux<ServerSentEvent<String>> stream(DelegateRequest request) {
        return service.handle(request.params().message().parts().get(0).text())
                .map(event -> ServerSentEvent.<String>builder()
                        .data(objectMapper.writeValueAsString(event)).build());
    }
}
```

**✅ 立即验证**（重启应用；替身自己先跑通，才有资格当"远端"）：

```bash
# 1) 卡片可发现
curl -s http://localhost:8081/demo02/partner/legal/agent-card
# 预期输出（一行，record 组件顺序即字段顺序）：
# {"name":"legal-agent","description":"法务合规审核 Agent：对照合规清单审核文本条款，返回审核意见","version":"1.0.0","url":"http://localhost:8081/demo02/partner/legal/a2a","capabilities":{"streaming":true,"pushNotifications":false},"skills":[{"id":"legal:compliance","name":"compliance","description":"法务合规审核","tags":["compliance"],"inputModes":["text"],"outputModes":["text"]}],"authentication":{"type":"bearer","credentials":"required"}}

# 2) 委托并订阅——带合同编号，终态 artifact
curl -s -N -X POST http://localhost:8081/demo02/partner/legal/a2a/tasks/sendSubscribe \
  -H "Content-Type: application/json" \
  -d '{"jsonrpc":"2.0","id":"t-1","method":"tasks/sendSubscribe","params":{"id":"t-1","message":{"role":"user","parts":[{"type":"text","text":"请审核以下条款：数据仅用于产品分析。合同编号 HT-2026-088"}]}}}'
# 预期输出（SSE，间隔 200ms）：
# data:{"kind":"status-update","status":"working","text":"收到委托，读取待审条款"}
#
# data:{"kind":"status-update","status":"working","text":"对照合规清单逐条检查"}
#
# data:{"kind":"artifact","status":"completed","text":"审核意见：条款合规。合同编号见委托文本，敏感字段已按清单核验，可以签署。"}

# 3) 委托——不带合同编号，终态 input-required（反问）
curl -s -N -X POST http://localhost:8081/demo02/partner/legal/a2a/tasks/sendSubscribe \
  -H "Content-Type: application/json" \
  -d '{"jsonrpc":"2.0","id":"t-2","method":"tasks/sendSubscribe","params":{"id":"t-2","message":{"role":"user","parts":[{"type":"text","text":"请审核以下条款：数据仅用于产品分析"}]}}}'
# 预期最后一条帧：
# data:{"kind":"input-required","status":"input_required","text":"请提供合同编号（形如 HT-2026-xxx），法务审核必须归档到具体合同"}
```

#### 失败排查

404 → 替身 Controller 没被扫到（启动类是否在 `demo.demo02` 包根）；SSE 无输出 → `produces = TEXT_EVENT_STREAM` 漏标；JSON 解析报错 → 请求体与 `DelegateRequest` 嵌套结构不一致（逐层核对 parts）。

---

### 步骤 2：远端发现——目录抓取，remote: 注册进同一注册中心

**为什么**：替身已经"挂在网上"，但本平台的注册中心还不知道它。三问——① **目录抓取干什么**：拉伙伴组织的卡片，转成 `remote:` 前缀的 `AgentDefinition` 注册进本地注册中心，卡片本体另存 `RemoteCardStore`（执行适配层取端点用）；② **为什么此刻**：替身端点（步骤 1）已就绪，发现让"别人"变成路由引擎眼里的候选人；③ **为什么这么写**：**远端 Agent 不是新资源类型**（ADR 002-18）——`AgentRegistry.register` 原样复用、`findByCapability` 原样命中、04 篇 `AgentRouter` 对远端同权评分，DagEngine/审批/状态机全部零改动；能力标签取自卡片 `skills[].tags`（`compliance`），这正是步骤 4 编排路由能命中远端的前提。管理端点给"发现"一个接口可观察出口。

`demo/demo02/config/A2aProperties.java`（本步只有伙伴目录一项；发布白名单/入站凭证步骤 6 才有消费者，届时增量加）：

```java
package demo.demo02.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.List;

/** A2A 互操作配置（本步：伙伴目录清单；其余字段步骤 6 增量）。 */
@ConfigurationProperties(prefix = "a2a")
public record A2aProperties(List<String> partnerCards) {}
```

`demo/demo02/service/a2a/RemoteCardStore.java`：

```java
package demo.demo02.service.a2a;

import demo.demo02.model.AgentCard;

import org.springframework.stereotype.Service;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/** 远端卡片仓：agentId（remote: 前缀）→ Agent Card。目录抓取写入，执行适配层读取端点。 */
@Service
public class RemoteCardStore {

    private final Map<String, AgentCard> cards = new ConcurrentHashMap<>();

    public void put(String agentId, AgentCard card) {
        cards.put(agentId, card);
    }

    public Optional<AgentCard> find(String agentId) {
        return Optional.ofNullable(cards.get(agentId));
    }

    /** 全量快照（管理查询端点的数据源）。 */
    public Map<String, AgentCard> all() {
        return Map.copyOf(cards);
    }
}
```

`demo/demo02/service/a2a/AgentCardCatalog.java`：

```java
package demo.demo02.service.a2a;

import demo.demo02.config.A2aProperties;
import demo.demo02.model.AgentCard;
import demo.demo02.model.AgentDefinition;
import demo.demo02.service.agent.AgentRegistry;

import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;

import reactor.core.publisher.Flux;

import java.time.Duration;
import java.util.List;
import java.util.Set;

/** 目录抓取：卡片 → remote: 前缀 AgentDefinition 注册 + 卡片本体入仓（ADR 002-18 双层注册中心）。 */
@Service
public class AgentCardCatalog {

    private final WebClient webClient;
    private final AgentRegistry agents;
    private final RemoteCardStore cardStore;
    private final List<String> partnerCards;

    public AgentCardCatalog(WebClient.Builder webClientBuilder, AgentRegistry agents,
                            RemoteCardStore cardStore, A2aProperties properties) {
        this.webClient = webClientBuilder.build();
        this.agents = agents;
        this.cardStore = cardStore;
        this.partnerCards = properties.partnerCards();
    }
```

第二段（同一个类，紧接上文继续抄）：

```java
    /** 抓取全部伙伴目录并注册；返回本次注册的远端 agentId（管理端点回显用）。 */
    public Flux<String> refresh() {
        return Flux.fromIterable(partnerCards)
                .flatMap(this::fetchCard)
                .map(this::registerRemote);
    }

    private Flux<AgentCard> fetchCard(String baseUrl) {
        return webClient.get()
                .uri(baseUrl + "/agent-card")
                .accept(MediaType.APPLICATION_JSON)
                .retrieve()
                .bodyToMono(AgentCard.class)      // Jackson 3 解码 record（Boot 4.1 自动装配）
                .timeout(Duration.ofSeconds(5));
    }

    /** 卡片 → remote: AgentDefinition（能力标签取 skills[].tags）；卡片本体入卡仓。 */
    private String registerRemote(AgentCard card) {
        String agentId = "remote:" + card.name();
        List<String> capabilities = card.skills().stream()
                .flatMap(skill -> skill.tags().stream())
                .distinct()
                .toList();
        agents.register(new AgentDefinition(agentId, card.name(), card.description(),
                "远端 Agent（A2A 委托执行，本进程不做 LLM 调用）",
                Set.copyOf(capabilities), null));
        cardStore.put(agentId, card);
        return agentId;
    }
}
```

`demo/demo02/controller/A2aAdminController.java`（新建；步骤 3/5 还会整类替换两次，端点逐步生长）：

```java
package demo.demo02.controller;

import demo.demo02.model.AgentCard;
import demo.demo02.service.a2a.AgentCardCatalog;
import demo.demo02.service.a2a.RemoteCardStore;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.Map;

/** A2A 管理端点：目录刷新 / 远端卡片查询（"发现"的接口可观察出口）。 */
@RestController
@RequestMapping("/demo02/a2a")
public class A2aAdminController {

    private final AgentCardCatalog catalog;
    private final RemoteCardStore cardStore;

    public A2aAdminController(AgentCardCatalog catalog, RemoteCardStore cardStore) {
        this.catalog = catalog;
        this.cardStore = cardStore;
    }

    /** 手动触发目录抓取（学习态不等定时任务；§8 生产态换 @Scheduled 周期刷新）。 */
    @PostMapping("/catalog/refresh")
    public Mono<Map<String, Object>> refresh() {
        return catalog.refresh().collectList()
                .map(ids -> Map.of("status", "refreshed", "registered", ids));
    }

    /** 远端卡片全量查询（发现结果的观察出口）。 */
    @GetMapping("/catalog")
    public Map<String, AgentCard> catalog() {
        return cardStore.all();
    }
}
```

在 `src/main/resources/application-demo02.yaml` **末尾新增 `a2a:` 段**（学习态目录地址 = 同进程替身；生产态换成伙伴组织的真实域名，见 §8）：

```yaml
a2a:
  partner-cards:
    - http://localhost:8081/demo02/partner/legal
```

**✅ 立即验证**（重启应用——`@ConfigurationPropertiesScan` 01 篇已开，A2aProperties 自动绑定）：

```bash
curl -s -X POST http://localhost:8081/demo02/a2a/catalog/refresh
# 预期输出：
# {"status":"refreshed","registered":["remote:legal-agent"]}

curl -s http://localhost:8081/demo02/a2a/catalog | grep -o '"name":"legal-agent"' | head -1
# 预期输出："name":"legal-agent"

curl -s http://localhost:8081/demo02/agents | grep -o 'remote:legal-agent' | head -1
# 预期输出：remote:legal-agent（注册中心双层化：本地 yml 定义 + 远端卡片）
```

#### 失败排查

refresh 返回 `"registered":[]` → yaml `a2a.partner-cards` 没绑定（先 `curl -s http://localhost:8081/actuator/env | grep -o partner-cards`）；注册了但 `compliance` 能力没进候选 → 卡片 `skills[].tags` 写漏（步骤 4 路由命中的前提）。

---

### 步骤 3：委托客户端——A2aClient 与帧归一化

**为什么**：发现解决"别人在哪"，委托解决"怎么把活交出去"。三问——① **干什么**：把一次调用翻译成 A2A 任务（JSON-RPC 形态报文 + SSE 进度订阅），并把远端五花八门的帧归一化为统一事件；② **为什么此刻**：替身的 `tasks/sendSubscribe`（步骤 1）还没有任何平台代码会去调它——本步的委托探针端点就是它的第一个消费者；③ **为什么这么写**：**协议解析收敛在 `A2aEventParser` 一个类**——A2A 规范仍在演进，演进时只改这里；报文 DTO 用 record + Jackson 序列化（`bodyValue(rpc)`，零手写 JSON 字符串），且**双方各自定义 DTO**——平台侧 `A2aClient` 里的 records 与替身 controller 里的 records 长得一样但互不 import，线格式一致即契约，这正是真实跨组织集成的形态。`takeUntil` 在 `ARTIFACT` 或 `INPUT_REQUIRED` 终止——反问也是这条流的一种合法终态（步骤 4 的审批续跑要复用同一 id）。

`demo/demo02/service/a2a/A2aEventParser.java`（先建它，`A2aClient` 构造器要注入）：

```java
package demo.demo02.service.a2a;

import demo.demo02.service.a2a.A2aClient.A2aEventType;
import demo.demo02.service.a2a.A2aClient.A2aStreamEvent;

import org.springframework.stereotype.Service;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 远端 SSE 帧归一化器：把线格式帧翻译为 A2aStreamEvent。
 * 协议解析收敛在同一个类——A2A 规范演进时只改这里（ADR 002-18）。
 */
@Service
public class A2aEventParser {

    private final ObjectMapper objectMapper;

    public A2aEventParser(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    /** 解析一帧（学习态扁平化线格式：kind ∈ status-update | input-required | artifact）。 */
    public A2aStreamEvent parse(String frame) {
        try {
            JsonNode root = objectMapper.readTree(frame);
            String kind = root.path("kind").asText("status-update");
            String status = root.path("status").asText("working");
            String text = root.path("text").asText("");
            return switch (kind) {
                case "artifact" -> new A2aStreamEvent(A2aEventType.ARTIFACT, status, text);
                case "input-required" -> new A2aStreamEvent(A2aEventType.INPUT_REQUIRED, status, text);
                default -> new A2aStreamEvent(A2aEventType.STATUS_UPDATE, status, text);
            };
        } catch (Exception e) {
            // 坏帧降级为未知状态更新——一帧解析失败不打断整条流
            return new A2aStreamEvent(A2aEventType.STATUS_UPDATE, "working", "");
        }
    }
}
```

`demo/demo02/service/a2a/A2aClient.java`（一个类分两段连续展示，先抄第一段）：

```java
package demo.demo02.service.a2a;

import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;

import reactor.core.publisher.Flux;

import java.util.List;
import java.util.UUID;

/**
 * A2A 委托客户端：把"一次节点执行"翻译为"远端任务委托 + SSE 订阅"。
 * 报文为 JSON-RPC 形态（自研概念代码，字段以 [前沿 00-A2A协议] 为准）；
 * WebClient 的 SSE 流式消费为 Spring 真实 API。
 */
@Service
public class A2aClient {

    public enum A2aEventType { STATUS_UPDATE, INPUT_REQUIRED, ARTIFACT }

    /** 归一化事件：type 承载状态机映射（§3.2），text 承载过程说明或产物文本。 */
    public record A2aStreamEvent(A2aEventType type, String status, String text) {}

    /** 一次委托任务：a2aTaskId 客户端生成，续跑（appendInput）复用同一 id。 */
    public record A2aTask(String a2aTaskId, String remoteUrl) {
        public static A2aTask of(String remoteUrl) {
            return new A2aTask(UUID.randomUUID().toString(), remoteUrl);
        }
    }

    // —— JSON-RPC 线格式 DTO（与远端各自定义，线格式一致即契约）——
    public record A2aPart(String type, String text) {}

    public record A2aMessage(String role, List<A2aPart> parts) {}

    public record A2aParams(String id, A2aMessage message) {}

    public record JsonRpcRequest(String jsonrpc, String id, String method, A2aParams params) {}

    private final WebClient webClient;
    private final A2aEventParser parser;

    public A2aClient(WebClient.Builder webClientBuilder, A2aEventParser parser) {
        this.webClient = webClientBuilder.build();
        this.parser = parser;
    }
```

第二段（同一个类，紧接上文继续抄）：

```java
    /** 委托并订阅：tasks/sendSubscribe → 远端 SSE 帧流（artifact 或 input_required 终止）。 */
    public Flux<A2aStreamEvent> sendAndSubscribe(A2aTask task, String prompt) {
        return exchange(task, "tasks/sendSubscribe", prompt);
    }

    /** 补充输入续跑：tasks/send，同一 a2aTaskId（input_required 审批通过后调用）。 */
    public Flux<A2aStreamEvent> appendInput(A2aTask task, String humanInput) {
        return exchange(task, "tasks/send", humanInput);
    }

    private Flux<A2aStreamEvent> exchange(A2aTask task, String method, String text) {
        JsonRpcRequest rpc = new JsonRpcRequest("2.0", task.a2aTaskId(), method,
                new A2aParams(task.a2aTaskId(),
                        new A2aMessage("user", List.of(new A2aPart("text", text)))));
        return webClient.post()
                .uri(task.remoteUrl())
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.TEXT_EVENT_STREAM)
                .bodyValue(rpc)                        // record 经 Jackson 3 编码，零手写 JSON
                .retrieve()
                .bodyToFlux(String.class)              // SSE 的 data 行，一条一帧
                .map(parser::parse)
                .takeUntil(event -> event.type() == A2aEventType.ARTIFACT
                        || event.type() == A2aEventType.INPUT_REQUIRED);
    }
}
```

在 `demo/demo02/controller/A2aAdminController.java` **整类替换为**（本步新增委托探针——不经编排直调远端，`A2aClient` 的接口可观察出口；一个类分两段连续展示）：

```java
package demo.demo02.controller;

import demo.demo02.exception.AgentNotFoundException;
import demo.demo02.model.AgentCard;
import demo.demo02.service.a2a.AgentCardCatalog;
import demo.demo02.service.a2a.A2aClient;
import demo.demo02.service.a2a.A2aClient.A2aTask;
import demo.demo02.service.a2a.RemoteCardStore;

import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import tools.jackson.databind.ObjectMapper;

import java.util.Map;

/** A2A 管理端点：目录刷新 / 卡片查询 / 委托探针（互操作能力的接口可观察出口）。 */
@RestController
@RequestMapping("/demo02/a2a")
public class A2aAdminController {

    private final AgentCardCatalog catalog;
    private final RemoteCardStore cardStore;
    private final A2aClient a2aClient;                 // 本步新增
    private final ObjectMapper objectMapper;           // 本步新增

    public A2aAdminController(AgentCardCatalog catalog, RemoteCardStore cardStore,
                              A2aClient a2aClient, ObjectMapper objectMapper) {
        this.catalog = catalog;
        this.cardStore = cardStore;
        this.a2aClient = a2aClient;
        this.objectMapper = objectMapper;
    }
```

第二段（同一个类，紧接上文继续抄）：

```java
    @PostMapping("/catalog/refresh")
    public Mono<Map<String, Object>> refresh() {
        return catalog.refresh().collectList()
                .map(ids -> Map.of("status", "refreshed", "registered", ids));
    }

    @GetMapping("/catalog")
    public Map<String, AgentCard> catalog() {
        return cardStore.all();
    }

    /** 委托探针：不经编排直调远端 Agent（联调用；scope 校验步骤 5 接入）。 */
    @PostMapping("/delegate")
    public Flux<ServerSentEvent<String>> delegate(@RequestBody DelegateRequest request) {
        AgentCard card = cardStore.find(request.agentId())
                .orElseThrow(() -> new AgentNotFoundException(request.agentId()));
        return a2aClient.sendAndSubscribe(A2aTask.of(card.url()), request.prompt())
                .map(event -> ServerSentEvent.<String>builder()
                        .data(objectMapper.writeValueAsString(event)).build());
    }

    public record DelegateRequest(String agentId, String prompt) {}
}
```

**✅ 立即验证**（应用已在跑；探针把远端帧流原样回放成 SSE）：

```bash
curl -s -N -X POST http://localhost:8081/demo02/a2a/delegate \
  -H "Content-Type: application/json" \
  -d '{"agentId":"remote:legal-agent","prompt":"请审核以下条款：数据仅用于产品分析。合同编号 HT-2026-088"}'
# 预期输出（归一化后的事件流，type 已是大写枚举）：
# data:{"type":"STATUS_UPDATE","status":"working","text":"收到委托，读取待审条款"}
#
# data:{"type":"STATUS_UPDATE","status":"working","text":"对照合规清单逐条检查"}
#
# data:{"type":"ARTIFACT","status":"completed","text":"审核意见：条款合规。合同编号见委托文本，敏感字段已按清单核验，可以签署。"}

# 反问形态（不带合同编号）——最后一条帧：
# data:{"type":"INPUT_REQUIRED","status":"input_required","text":"请提供合同编号（形如 HT-2026-xxx），法务审核必须归档到具体合同"}
```

#### 失败排查

500 且日志 `Agent not found` → 没先 refresh（`remote:legal-agent` 不在卡仓）；连上挂住不结束 → `takeUntil` 条件漏了 `INPUT_REQUIRED`（反问后流不终止）；帧内容原样是 JSON 字符串而非解析结果 → `parser::parse` 没接到 `map` 链。

---

### 步骤 4：接入编排——执行通道分流与反问续跑

**为什么**：委托原语（步骤 3）已经能直调远端，但编排引擎还只会走本地 LLM 通道。三问——① **干什么**：`A2aAgentAdapter` 把"执行一个远端节点"翻译为"一次 A2A 委托"，`DagEngine` 只加一个**执行通道分流**（`remote:` 前缀 → 适配器）；② **为什么此刻**：`remote:legal-agent` 已在注册中心（步骤 2）、委托客户端已就绪（步骤 3），差最后一根线；③ **为什么这么写**：适配器与本地 `AgentExecutor` **同一条执行缝**——产出都是 `Flux<String>` 文本（收集后即节点结果），所以 04 篇的打点、消息总线、SSE 事件、失败收敛**一行不改**全部复用；`input_required` 不发明新机制——它就是一次审批（人工补充信息 = "人给机器续跑参数"，与 04 篇 MODIFY 审批同构），`REJECT` 即远端任务终止；反问帧不会污染节点结果——只有 artifact 进入 `result`，过程说明走 `[A2A] progress` 日志。

一次远端委托 + 反问续跑的完整旅程（每条边都能在步骤验证里对上）：

```mermaid
sequenceDiagram
    participant U as 用户
    participant OC as OrchestrateController
    participant DE as DagEngine
    participant RT as AgentRouter
    participant AD as A2aAgentAdapter
    participant GU as OutboundGuard
    participant AC as A2aClient
    participant LA as remote:legal-agent（替身）
    participant AG as ApprovalGateway

    U->>OC: POST /demo02/orchestrate（含合规审核任务）
    OC->>DE: execute(dag)（异步）
    DE->>RT: route(compliance)
    RT-->>DE: remote:legal-agent（同权评分命中）
    DE->>AD: execute(dag, node, agent, prompt)
    AD->>GU: guard(task, card, capability, prompt)
    GU-->>AD: ALLOW + 脱敏文本（审计 +1 ALLOW）
    AD->>AC: sendAndSubscribe
    AC->>LA: POST tasks/sendSubscribe
    LA-->>AC: SSE status-update ×2
    AC-->>AD: STATUS_UPDATE → [A2A] progress 日志
    LA-->>AC: SSE input-required（缺合同编号）
    AD->>AG: requestApproval（节点 BLOCKED 挂起）
    U->>AG: POST /demo02/tasks/{taskId}/approve（comment=合同编号）
    AG-->>AD: APPROVE → 节点回 RUNNING
    AD->>AC: appendInput（同一 a2aTaskId）
    AC->>LA: POST tasks/send
    LA-->>AC: SSE artifact（审核意见）
    AD-->>DE: 产物文本 → 节点 DONE → 下游调度
```

`demo/demo02/service/a2a/A2aAgentAdapter.java`（新建；一个类分三段连续展示，先抄第一段——类骨架）：

```java
package demo.demo02.service.a2a;

import demo.demo02.model.AgentCard;
import demo.demo02.model.AgentDefinition;
import demo.demo02.model.ApprovalRequest;
import demo.demo02.model.DagDefinition;
import demo.demo02.model.DagNode;
import demo.demo02.model.NodeStatus;
import demo.demo02.service.a2a.A2aClient.A2aStreamEvent;
import demo.demo02.service.a2a.A2aClient.A2aTask;
import demo.demo02.service.engine.ApprovalGateway;
import demo.demo02.service.store.TaskStateStore;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import reactor.core.publisher.Flux;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * 远端 Agent 执行适配：把"节点执行"翻译为"A2A 委托"——与本地 AgentExecutor 同一条
 * 执行缝（产出 Flux<String> 文本），DagEngine 只需一个通道分流即可混跑本地/远端。
 * 只翻译，不发明新治理：反问复用 04 篇审批网关，失败复用引擎失败收敛。
 */
@Service
public class A2aAgentAdapter {

    private static final Logger log = LoggerFactory.getLogger(A2aAgentAdapter.class);

    private final A2aClient a2aClient;
    private final RemoteCardStore cardStore;
    private final ApprovalGateway approvalGateway;
    private final TaskStateStore store;

    public A2aAgentAdapter(A2aClient a2aClient, RemoteCardStore cardStore,
                           ApprovalGateway approvalGateway, TaskStateStore store) {
        this.a2aClient = a2aClient;
        this.cardStore = cardStore;
        this.approvalGateway = approvalGateway;
        this.store = store;
    }
```

第二段（同一个类，紧接上文继续抄）——执行入口与状态机映射：

```java
    /** 执行远端节点：委托订阅 → 过程打日志 → 反问走审批续跑 → 产物即节点结果。 */
    public Flux<String> execute(DagDefinition dag, DagNode node, AgentDefinition agent,
                                String prompt) {
        AgentCard card = cardStore.find(agent.agentId())
                .orElseThrow(() -> new IllegalStateException(
                        "远端 Agent 缺少卡片: " + agent.agentId() + "（先刷新目录）"));
        A2aTask task = A2aTask.of(card.url());
        return a2aClient.sendAndSubscribe(task, prompt)
                .concatMap(event -> translate(dag, node, agent, card, task, event));
    }

    /** A2A 事件 → 平台语义（过程=日志、反问=审批挂起、产物=结果文本），§3.2 映射表。 */
    private Flux<String> translate(DagDefinition dag, DagNode node, AgentDefinition agent,
                                   AgentCard card, A2aTask task, A2aStreamEvent event) {
        return switch (event.type()) {
            case STATUS_UPDATE -> {
                log.info("[A2A] progress taskId={} node={} agent={} status={} text={}",
                        dag.taskId(), node.nodeId(), agent.agentId(), event.status(), event.text());
                yield Flux.empty();
            }
            case INPUT_REQUIRED -> requestHumanInput(dag, node, agent, card, task, event.text());
            case ARTIFACT -> Flux.just(event.text());
        };
    }
```

第三段（同一个类，紧接上文继续抄）——反问续跑：

```java
    /** input_required：复用 04 篇审批网关（节点 BLOCKED 挂起）；APPROVE 的 comment 即补充输入。 */
    private Flux<String> requestHumanInput(DagDefinition dag, DagNode node,
                                           AgentDefinition agent, AgentCard card,
                                           A2aTask task, String question) {
        ApprovalRequest request = new ApprovalRequest(UUID.randomUUID().toString(),
                dag.taskId(), node.nodeId(), "远端 Agent 请求补充信息：" + question,
                "补充信息写进审批 comment，经 A2A tasks/send 续跑远端任务", LocalDateTime.now());
        return approvalGateway.requestApproval(dag.taskId(), request)
                .flatMapMany(result -> switch (result.decision()) {
                    case APPROVE -> store
                            .updateNodeStatus(dag.taskId(), node.nodeId(),
                                    NodeStatus.RUNNING, agent.agentId())   // 离开 BLOCKED 回 RUNNING
                            .flatMapMany(updated -> a2aClient.appendInput(task, result.comment()))
                            .concatMap(resumed -> translate(dag, node, agent, card, task, resumed));
                    case REJECT -> Flux.error(new IllegalStateException(
                            "人工拒绝补充信息，远端任务终止：" + result.comment()));
                    case MODIFY -> Flux.error(new IllegalStateException(
                            "远端续跑暂不支持 MODIFY（学习态边界）：用 APPROVE 并把补充信息写进 comment"));
                });
    }
}
```

`demo/demo02/service/engine/DagEngine.java` 的**三处整段/整方法替换**（v4：远端执行通道。基线 = 04 篇步骤 6 的 v3 终态；若你已按 06 篇升级引擎，同样把分流加在你当前的执行通道选择处——remote 分流与重试/条件/断点机制正交）：

第一处：import 区补一行，字段区与构造器**整段替换为**：

```java
import demo.demo02.service.a2a.A2aAgentAdapter;
```

```java
    private final AgentRouter router;
    private final AgentExecutor executor;
    private final TaskStateStore store;
    private final MessageBus bus;
    private final AgentLoadMonitor loadMonitor;
    private final AgentPerformanceTracker performanceTracker;
    private final ApprovalGateway approvalGateway;
    private final A2aAgentAdapter a2aAdapter;               // v4：远端执行通道

    /** 已认领节点（taskId:nodeId）：并行分支同时完成时，同一下游只被执行一次。 */
    private final Set<String> claimed = ConcurrentHashMap.newKeySet();

    public DagEngine(AgentRouter router, AgentExecutor executor, TaskStateStore store,
                     MessageBus bus, AgentLoadMonitor loadMonitor,
                     AgentPerformanceTracker performanceTracker,
                     ApprovalGateway approvalGateway, A2aAgentAdapter a2aAdapter) {
        this.router = router;
        this.executor = executor;
        this.store = store;
        this.bus = bus;
        this.loadMonitor = loadMonitor;
        this.performanceTracker = performanceTracker;
        this.approvalGateway = approvalGateway;
        this.a2aAdapter = a2aAdapter;
    }
```

第二处：`executeWith` 方法**整方法替换为**，并新增 `executionChannel` 方法（两个方法一个代码块，整段照抄；打点与结算逻辑原样保留，仅执行通道改为二选一）：

```java
    /** v4：执行窗口打点不变，执行通道改为本地/远端二选一（结算与失败收敛与 04 篇一致）。 */
    private Flux<DagEvent> executeWith(DagDefinition dag, DagNode node, AgentDefinition agent) {
        long start = System.currentTimeMillis();
        loadMonitor.taskStarted(agent.agentId());
        return store.updateNodeStatus(dag.taskId(), node.nodeId(),
                        NodeStatus.RUNNING, agent.agentId())
                .flatMapMany(updated -> bus.send(assign(dag, node, agent))
                        .then(executionChannel(dag, node, agent))
                        .collectList()
                        .flatMapMany(tokens -> succeed(dag, node, agent,
                                String.join("", tokens), start))
                        .onErrorResume(ex -> fail(dag, node, ex, agent, start)));
    }

    /** v4 新增：执行通道选择——remote: 前缀走 A2A 远端委托，其余走本地 LLM（04 篇既有）。 */
    private Flux<String> executionChannel(DagDefinition dag, DagNode node, AgentDefinition agent) {
        if (agent.agentId().startsWith("remote:")) {
            return a2aAdapter.execute(dag, node, agent, prompt(dag, node));
        }
        return executor.execute(agent, prompt(dag, node), List.of());
    }
```

**✅ 立即验证**（重启应用；先确认远端目录已注册，再提交一条含合规审核的编排任务）：

```bash
# 0) 重启后注册中心是内存态，先重建远端注册
curl -s -X POST http://localhost:8081/demo02/a2a/catalog/refresh
# 预期输出：{"status":"refreshed","registered":["remote:legal-agent"]}

# 1) 提交编排：写发布须知 → 合规审核（第二个节点应路由到远端）
curl -s -X POST http://localhost:8081/demo02/orchestrate \
  -H "Content-Type: application/json" \
  -d '{"task":"写一段产品发布须知，然后对它做法务合规审核","params":{}}'
# 预期输出（status=ACCEPTED 立即返回；记下 taskId）：
# {"taskId":"9c31…","dagId":"dag-4e2a…","nodeCount":2,"edgeCount":1,"status":"ACCEPTED"}

# 2) 约 20-40 秒后查快照：合规节点命中远端、结果为审核意见
curl -s http://localhost:8081/demo02/tasks/<taskId> | grep -o '"assignedAgentId":"remote:legal-agent"' | head -1
# 预期输出："assignedAgentId":"remote:legal-agent"

curl -s http://localhost:8081/demo02/tasks/<taskId> | grep -o '审核意见[^"]*' | head -1
# 预期输出：审核意见：条款合规。合同编号见委托文本，敏感字段已按清单核验，可以签署。

# 3) 应用控制台日志（过程帧走日志、不进节点结果）：
# 预期出现：
# [MSG] from=orchestrator to=remote:legal-agent type=TASK_ASSIGN taskId=9c31… payload=…
# [A2A] progress taskId=9c31… node=node-2 agent=remote:legal-agent status=working text=收到委托，读取待审条款
# [A2A] progress taskId=9c31… node=node-2 agent=remote:legal-agent status=working text=对照合规清单逐条检查
```

#### 失败排查

合规节点 FAILED 且日志 `AgentNotFoundException` → LLM 拆解没给 `compliance` 标签（能力列表须含远端 tags——先 refresh 再提交；重试一次或把任务描述里"法务合规"写得更明确）；节点结果为空 → `translate` 的 `ARTIFACT` 分支漏了（只有 STATUS_UPDATE 被收集）；事件不透明传 → 适配器没接进 `executionChannel`（remote 分支漏改）。

**✅ 反问续跑剧本**（§2 验收 #3：缺合同编号 → BLOCKED → 审批 → 续跑）：

```bash
# 1) 提交一条不含合同编号的任务，记下 taskId
curl -s -X POST http://localhost:8081/demo02/orchestrate \
  -H "Content-Type: application/json" \
  -d '{"task":"写一段产品发布须知，然后对它做法务合规审核","params":{}}'

# 2) 执行中途查快照（本地节点完成后）：远端反问，节点挂起
curl -s http://localhost:8081/demo02/tasks/<taskId> | grep -o '"status":"BLOCKED"'
# 预期输出："status":"BLOCKED"

# 3) 审批单已登记（summary 是远端的反问原文）
curl -s http://localhost:8081/demo02/approvals/pending
# 预期输出（节选）：
# [{"requestId":"…","taskId":"<taskId>","nodeId":"node-2","summary":"远端 Agent 请求补充信息：请提供合同编号（形如 HT-2026-xxx），法务审核必须归档到具体合同","proposedAction":"补充信息写进审批 comment，经 A2A tasks/send 续跑远端任务","createdAt":"…"}]

# 4) APPROVE：补充信息写在 comment 里（人给机器续跑参数）
curl -s -X POST "http://localhost:8081/demo02/tasks/<taskId>/approve" \
  -H "Content-Type: application/json" \
  -d '{"decision":"APPROVE","comment":"合同编号 HT-2026-088","approver":"admin"}'
# 预期输出：{"status":"delivered","taskId":"<taskId>"}

# 5) 数秒后：远端续跑出 artifact，节点 DONE、任务收敛
curl -s http://localhost:8081/demo02/tasks/<taskId> | grep -c '审核意见：条款合规'
# 预期输出：1
```

#### 失败排查

BLOCKED 后审批提交返回 `unknown_request` → taskId 不对（先查 `/demo02/approvals/pending`）；APPROVE 后任务悬挂不收敛 → `requestHumanInput` 的续跑分支漏了 `translate` 递归（artifact 没被收集，`collectList` 永不完成）；审批时超时自动 REJECT → `agent.approval.timeout-seconds`（04 篇配置）调得太小。

---

### 步骤 5：信任边界——出站 scope 校验、DLP 脱敏、全量审计

**为什么**：此刻的出站委托还是"裸奔"——平台内 Agent 是自己人（同进程、同注册中心、同一审计面），远端 Agent 是"别人"，每一条出站流量都要过边界。三问——① **干什么**：`OutboundGuard` 在委托发出前做三件事：scope 白名单校验（任务能力 ∈ 卡片 skills 声明）、DLP 脱敏（手机号/邮箱/密钥样式正则替换）、全量审计（一次委托一条记录）；② **为什么此刻**：委托通道（步骤 4）已稳定，治理能力挂在其唯一入口处才能保证 100% 覆盖；③ **为什么这么写**：守卫是**同步纯内存操作**（正则 + 列表追加），不需要响应式包装；scope 不满足**直接抛异常**——节点走引擎既有的失败收敛（FAILED + TASK_FAILED），宁可任务失败不越组织边界；审计落进程内列表 + 查询端点（学习态零 PG），字段与生产态表同构（§8 有 DDL，换存储不换契约）；DLP 验证窗口用替身收件箱——"平台到底发出去什么"必须有个接口可观察的出口。

`demo/demo02/service/a2a/OutboundGuard.java`（新建）：

```java
package demo.demo02.service.a2a;

import demo.demo02.model.AgentCard;
import demo.demo02.service.a2a.A2aClient.A2aTask;

import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;
import java.util.regex.Pattern;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 出站信任边界三件事：scope 白名单校验、DLP 脱敏、全量审计。
 * scope 不匹配 → 拒绝发出（节点走引擎失败收敛）；审计学习态落进程内列表，
 * 生产态落 PostgreSQL（§8 有 DDL）。跨组织调用从"裸奔"变"最小授权"。
 */
@Service
public class OutboundGuard {

    /** 审计行：一次出站委托一条（字段与生产态 PG 表同构，§8）。 */
    public record AuditEntry(String a2aTaskId, String remoteAgent, String capability,
                             String decision, Instant createdAt) {}

    private static final List<Pattern> SENSITIVE_PATTERNS = List.of(
            Pattern.compile("1[3-9]\\d{9}"),                              // 手机号
            Pattern.compile("[\\w.+-]+@[\\w-]+\\.[\\w.]+"),               // 邮箱
            Pattern.compile("(?i)(api[_-]?key|token|secret)[=: ]\\S+"));  // 密钥样式

    private final List<AuditEntry> auditLog = new CopyOnWriteArrayList<>();
```

第二段（同一个类，紧接上文继续抄）：

```java
    /** 校验 + 脱敏：返回脱敏后的委托文本；scope 越界抛异常（探针转 denied / 编排走 FAILED）。 */
    public String guard(A2aTask task, AgentCard card, String capability, String prompt) {
        boolean inScope = card.skills().stream()
                .flatMap(skill -> skill.tags().stream())
                .anyMatch(capability::equals);
        auditLog.add(new AuditEntry(task.a2aTaskId(), card.name(), capability,
                inScope ? "ALLOW" : "DENY", Instant.now()));
        if (!inScope) {
            throw new IllegalStateException("scope 拒绝：远端卡片未声明能力 " + capability);
        }
        String sanitized = prompt;
        for (Pattern pattern : SENSITIVE_PATTERNS) {
            sanitized = pattern.matcher(sanitized).replaceAll("[REDACTED]");
        }
        return sanitized;
    }

    /** 审计全量（查询端点的数据源）。 */
    public List<AuditEntry> recent() {
        return List.copyOf(auditLog);
    }
}
```

`demo/demo02/service/a2a/A2aAgentAdapter.java` 的**两处替换**（v5：守卫接进委托唯一入口）：

第一处：import 区补 `demo.demo02.service.a2a` 同包无需 import（`OutboundGuard` 与适配器同包）；字段区与构造器**整段替换为**：

```java
    private static final Logger log = LoggerFactory.getLogger(A2aAgentAdapter.class);

    private final A2aClient a2aClient;
    private final RemoteCardStore cardStore;
    private final ApprovalGateway approvalGateway;
    private final TaskStateStore store;
    private final OutboundGuard outboundGuard;              // v5：出站信任边界

    public A2aAgentAdapter(A2aClient a2aClient, RemoteCardStore cardStore,
                           ApprovalGateway approvalGateway, TaskStateStore store,
                           OutboundGuard outboundGuard) {
        this.a2aClient = a2aClient;
        this.cardStore = cardStore;
        this.approvalGateway = approvalGateway;
        this.store = store;
        this.outboundGuard = outboundGuard;
    }
```

第二处：`execute` 方法**整方法替换为**（发出去的必须是脱敏文本）：

```java
    /** v5：出站先过信任边界（scope + DLP + 审计），脱敏文本才是真正发出去的委托。 */
    public Flux<String> execute(DagDefinition dag, DagNode node, AgentDefinition agent,
                                String prompt) {
        AgentCard card = cardStore.find(agent.agentId())
                .orElseThrow(() -> new IllegalStateException(
                        "远端 Agent 缺少卡片: " + agent.agentId() + "（先刷新目录）"));
        A2aTask task = A2aTask.of(card.url());
        String sanitized = outboundGuard.guard(task, card, node.requiredCapability(), prompt);
        return a2aClient.sendAndSubscribe(task, sanitized)
                .concatMap(event -> translate(dag, node, agent, card, task, event));
    }
```

在 `demo/demo02/controller/A2aAdminController.java` **整类替换为**（探针加 `capability` 参数并过守卫；新增审计查询。一个类分两段连续展示）：

```java
package demo.demo02.controller;

import demo.demo02.exception.AgentNotFoundException;
import demo.demo02.model.AgentCard;
import demo.demo02.service.a2a.AgentCardCatalog;
import demo.demo02.service.a2a.A2aClient;
import demo.demo02.service.a2a.A2aClient.A2aTask;
import demo.demo02.service.a2a.OutboundGuard;
import demo.demo02.service.a2a.RemoteCardStore;

import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import tools.jackson.databind.ObjectMapper;

import java.util.Map;

/** A2A 管理端点：目录刷新 / 卡片查询 / 委托探针（过信任边界）/ 审计查询。 */
@RestController
@RequestMapping("/demo02/a2a")
public class A2aAdminController {

    private final AgentCardCatalog catalog;
    private final RemoteCardStore cardStore;
    private final A2aClient a2aClient;
    private final ObjectMapper objectMapper;
    private final OutboundGuard outboundGuard;          // 本步新增

    public A2aAdminController(AgentCardCatalog catalog, RemoteCardStore cardStore,
                              A2aClient a2aClient, ObjectMapper objectMapper,
                              OutboundGuard outboundGuard) {
        this.catalog = catalog;
        this.cardStore = cardStore;
        this.a2aClient = a2aClient;
        this.objectMapper = objectMapper;
        this.outboundGuard = outboundGuard;
    }
```

第二段（同一个类，紧接上文继续抄）：

```java
    @PostMapping("/catalog/refresh")
    public Mono<Map<String, Object>> refresh() {
        return catalog.refresh().collectList()
                .map(ids -> Map.of("status", "refreshed", "registered", ids));
    }

    @GetMapping("/catalog")
    public Map<String, AgentCard> catalog() {
        return cardStore.all();
    }
```

第三段（同一个类，紧接上文继续抄）：

```java
    /** 委托探针：调用方显式声明要用远端的哪个能力（scope 校验的输入）。 */
    @PostMapping("/delegate")
    public Flux<ServerSentEvent<String>> delegate(@RequestBody DelegateRequest request) {
        AgentCard card = cardStore.find(request.agentId())
                .orElseThrow(() -> new AgentNotFoundException(request.agentId()));
        A2aTask task = A2aTask.of(card.url());
        String prompt;
        try {
            prompt = outboundGuard.guard(task, card, request.capability(), request.prompt());
        } catch (IllegalStateException denied) {
            return Flux.just(ServerSentEvent.<String>builder()
                    .event("denied").data(denied.getMessage()).build());
        }
        return a2aClient.sendAndSubscribe(task, prompt)
                .map(event -> ServerSentEvent.<String>builder()
                        .data(objectMapper.writeValueAsString(event)).build());
    }

    /** 审计全量查询（出站信任边界的接口可观察出口）。 */
    @GetMapping("/audit")
    public List<OutboundGuard.AuditEntry> audit() {
        return outboundGuard.recent();
    }

    public record DelegateRequest(String agentId, String capability, String prompt) {}
}
```

（import 区同步补 `java.util.List`。）

`demo/demo02/partner/legal/service/LegalAgentService.java` **三处增量**（替身记下最近收到的委托文本，给 DLP 一个验证窗口）：

新增字段与新方法（作为类的完整新成员整段照抄，加在 `PartnerEvent` record 之后）：

```java
    /** 最近一次收到的委托文本（inbox 查询端点的数据源；DLP 验证窗口）。 */
    private final String latestPrompt = "（尚无委托）";

    public String latestPrompt() {
        return latestPrompt;
    }
```

`handle` 方法**整方法替换为**（首行落账）：

```java
    /** 处理一次委托输入：记录原文（inbox 可查）→ 流式给出过程帧 + 终态帧。 */
    public Flux<PartnerEvent> handle(String promptText) {
        latestPrompt = promptText;
        Flux<PartnerEvent> working = Flux.just(
                        new PartnerEvent("status-update", "working", "收到委托，读取待审条款"),
                        new PartnerEvent("status-update", "working", "对照合规清单逐条检查"))
                .delayElements(Duration.ofMillis(200));
        if (promptText.contains("合同编号") || promptText.contains("HT-")) {
            return working.concatWithValues(new PartnerEvent("artifact", "completed",
                    "审核意见：条款合规。合同编号见委托文本，敏感字段已按清单核验，可以签署。"));
        }
        return working.concatWithValues(new PartnerEvent("input-required", "input_required",
                "请提供合同编号（形如 HT-2026-xxx），法务审核必须归档到具体合同"));
    }
```

`demo/demo02/partner/legal/controller/LegalAgentController.java` **新增一个查询端点**（作为类的完整新成员整段照抄，加在 `send` 方法之后；import 区补 `java.util.Map`）：

```java
    /** 收件箱：最近一次收到的委托文本（DLP 验证窗口——平台侧应已把敏感字段替换为 [REDACTED]）。 */
    @GetMapping("/inbox")
    public Map<String, String> inbox() {
        return Map.of("latestPrompt", service.latestPrompt());
    }
```

**✅ 立即验证**（重启应用，先 refresh 重建远端注册，再跑三个剧本）：

```bash
curl -s -X POST http://localhost:8081/demo02/a2a/catalog/refresh > /dev/null

# 剧本 ① DLP：委托文本塞手机号——替身收到的必须是脱敏文本
curl -s -N -X POST http://localhost:8081/demo02/a2a/delegate \
  -H "Content-Type: application/json" \
  -d '{"agentId":"remote:legal-agent","capability":"compliance","prompt":"联系人工 13800138000，合同编号 HT-2026-088"}' > /dev/null
curl -s http://localhost:8081/demo02/partner/legal/inbox
# 预期输出（手机号被替换，合同编号不受影响）：
# {"latestPrompt":"联系人工 [REDACTED]，合同编号 HT-2026-088"}

# 剧本 ② scope 越界：卡片只声明了 compliance，非要 deploy → 拒绝发出
curl -s -N -X POST http://localhost:8081/demo02/a2a/delegate \
  -H "Content-Type: application/json" \
  -d '{"agentId":"remote:legal-agent","capability":"deploy","prompt":"部署新版合同审核模型"}'
# 预期输出：
# event:denied
# data:scope 拒绝：远端卡片未声明能力 deploy

# 剧本 ③ 审计全量：ALLOW 与 DENY 各一条，逐次委托逐条落账
curl -s http://localhost:8081/demo02/a2a/audit
# 预期输出（a2aTaskId/时间随实际；两条正好对应剧本 ① 与 ②）：
# [{"a2aTaskId":"5f2a…","remoteAgent":"legal-agent","capability":"compliance","decision":"ALLOW","createdAt":"2026-09-06T16:02:11Z"},{"a2aTaskId":"8b77…","remoteAgent":"legal-agent","capability":"deploy","decision":"DENY","createdAt":"2026-09-06T16:02:40Z"}]
```

编排路径同样受保护：步骤 4 的远端节点委托现在也过守卫（能力 ∈ 卡片 → ALLOW；可 `curl -s http://localhost:8081/demo02/a2a/audit | grep -c '"decision":"ALLOW"'` 看到编排产生的行）。

#### 失败排查

inbox 显示原始手机号 → `execute` 里发出去的是 `prompt` 而非 `sanitized`（替换漏改）；越界没拦住 → `guard` 抛异常放到了委托**之后**（守卫必须在 `sendAndSubscribe` 之前）；审计为空 → 探针没走 `guard`（v5 控制器替换漏抄）。

---

### 步骤 6：对外发布——自家 Agent Card 与入站端点

**为什么**：前五步都是"我调别人"，这一步反过来——"别人调我"。三问——① **干什么**：`AgentCardPublisher` 把白名单内的本地 Agent 映射为卡片对外发布；`A2aInboundController` 接收外部委托（Bearer 凭证校验），复用 `AgentExecutor` 执行、SSE 透传 token；② **为什么此刻**：出站通道与信任边界已闭环，互操作只剩"被调用"这半边；③ **为什么这么写**：**对外暴露是显式治理决策，不是默认行为**——`a2a.publish-agents` 白名单里没有的 Agent 一个字段都不出现（对比"默认全暴露再打补丁"的安全姿势）；入站认证学习态用固定演示凭证（环境变量注入，**密钥不落明文**是项目硬规则），生产态升级 OAuth2（§8）；端点直接复用 `AgentExecutor`——外部委托与内部对话走同一条执行链路，天然继承 02 篇的工具观测与审计。

`demo/demo02/config/A2aProperties.java` **整文件替换为**（本步增量：发布白名单、平台基地址、入站凭证）：

```java
package demo.demo02.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.List;

/** A2A 互操作配置（步骤 6 增量：对外发布白名单、平台基地址、入站凭证）。 */
@ConfigurationProperties(prefix = "a2a")
public record A2aProperties(List<String> partnerCards, String publicBaseUrl,
                            List<String> publishAgents, String inboundToken) {}
```

在 `src/main/resources/application-demo02.yaml` 把 `a2a:` 段**整段替换为**：

```yaml
a2a:
  partner-cards:
    - http://localhost:8081/demo02/partner/legal
  public-base-url: http://localhost:8081            # 卡片里对外宣告的基地址（生产态=公网域名）
  publish-agents:
    - research-agent                                # 显式白名单：不在名单的 Agent 不发布
  inbound-token: ${A2A_INBOUND_TOKEN}               # 环境变量注入，不落明文（项目硬规则）
```

`demo/demo02/service/a2a/AgentCardPublisher.java`（新建）：

```java
package demo.demo02.service.a2a;

import demo.demo02.config.A2aProperties;
import demo.demo02.model.AgentCard;
import demo.demo02.model.AgentDefinition;
import demo.demo02.service.agent.AgentRegistry;

import org.springframework.stereotype.Service;

import java.util.List;

/**
 * 对外发布器：本地 AgentDefinition → Agent Card 单向映射。
 * 白名单来自 a2a.publish-agents——对外暴露是显式治理决策，不是默认行为；
 * name 用 agentId（稳定标识：对端按它注册 remote: 前缀）。
 */
@Service
public class AgentCardPublisher {

    private final AgentRegistry agents;
    private final A2aProperties properties;

    public AgentCardPublisher(AgentRegistry agents, A2aProperties properties) {
        this.agents = agents;
        this.properties = properties;
    }

    /** 白名单内 Agent 的卡片；不在名单的一个字段都不出现（验证见本步）。 */
    public List<AgentCard> localCards() {
        return agents.findAll().stream()
                .filter(def -> properties.publishAgents().contains(def.agentId()))
                .map(this::toCard)
                .toList();
    }

    private AgentCard toCard(AgentDefinition def) {
        List<String> tags = List.copyOf(def.capabilities());
        return new AgentCard(def.agentId(), def.description(), "1.0.0",
                properties.publicBaseUrl() + "/demo02/a2a/" + def.agentId(),
                new AgentCard.Capabilities(true, false),
                List.of(new AgentCard.Skill(def.agentId() + ":skill", tags.get(0),
                        def.description(), tags, List.of("text"), List.of("text"))),
                new AgentCard.Authentication("bearer", "required"));
    }
}
```

`demo/demo02/controller/AgentCardController.java`（新建）：

```java
package demo.demo02.controller;

import demo.demo02.model.AgentCard;
import demo.demo02.service.a2a.AgentCardPublisher;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** 对外发布本平台的 Agent Card（A2A 发现机制；生产态路径惯例 /.well-known/agent.json，见 §8）。 */
@RestController
public class AgentCardController {

    private final AgentCardPublisher publisher;

    public AgentCardController(AgentCardPublisher publisher) {
        this.publisher = publisher;
    }

    @GetMapping("/demo02/a2a/agent-card")
    public List<AgentCard> agentCards() {
        return publisher.localCards();
    }
}
```

`demo/demo02/controller/A2aInboundController.java`（新建；一个类分两段连续展示，先抄第一段）：

```java
package demo.demo02.controller;

import demo.demo02.config.A2aProperties;
import demo.demo02.exception.AgentNotFoundException;
import demo.demo02.service.agent.AgentExecutor;
import demo.demo02.service.agent.AgentRegistry;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * 入站 A2A 端点：外部组织凭 Bearer 凭证调用本平台 Agent，SSE 透传 token 进度。
 * 复用 AgentExecutor——外部委托与内部对话走同一条执行链路（工具观测/审计一并继承）。
 * 学习态：固定演示凭证；生产态升级 OAuth2/限流（§8）。
 */
@RestController
public class A2aInboundController {

    private final AgentRegistry registry;
    private final AgentExecutor executor;
    private final A2aProperties properties;

    public A2aInboundController(AgentRegistry registry, AgentExecutor executor,
                                A2aProperties properties) {
        this.registry = registry;
        this.executor = executor;
        this.properties = properties;
    }
```

第二段（同一个类，紧接上文继续抄）：

```java
    @PostMapping(value = "/demo02/a2a/{agentId}", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<String>> invoke(@PathVariable String agentId,
                                                @RequestBody InboundRequest request,
                                                @RequestHeader(value = "Authorization", required = false)
                                                String authorization) {
        if (authorization == null || !authorization.equals("Bearer " + properties.inboundToken())) {
            // 入站未带凭证 / 凭证不符 → 401（边界先生效，再谈执行）
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "无效或缺失的 Bearer 凭证");
        }
        return Mono.justOrEmpty(registry.findById(agentId))
                .switchIfEmpty(Mono.error(new AgentNotFoundException(agentId)))
                .flatMapMany(agent -> executor.execute(agent, request.message(), List.of()))
                .map(token -> ServerSentEvent.<String>builder().event("token").data(token).build())
                .concatWith(Mono.just(ServerSentEvent.<String>builder()
                        .event("done").data("[DONE]").build()))
                .onErrorResume(ex -> Flux.just(ServerSentEvent.<String>builder()
                        .event("error").data(ex.getMessage()).build()));
    }

    /** 入站委托请求体（概念代码：学习态只承载文本消息；字段以 A2A 规范为准）。 */
    public record InboundRequest(String message) {}
}
```

**✅ 立即验证**（重启前先 `export A2A_INBOUND_TOKEN=local-demo-token`——占位符解析不到会启动失败，这本身就是"配置真实生效"的反向证据）：

```bash
# 1) 白名单发布：research-agent 在列，general-assistant / translator-agent 不出现
curl -s http://localhost:8081/demo02/a2a/agent-card | grep -o '"name":"[a-z-]*"'
# 预期输出（仅一行）：
# "name":"research-agent"

# 2) 入站未带凭证 → 401
curl -s -o /dev/null -w "%{http_code}\n" -X POST http://localhost:8081/demo02/a2a/research-agent \
  -H "Content-Type: application/json" -d '{"message":"你好"}'
# 预期输出：401

# 3) 凭证不符 → 401
curl -s -o /dev/null -w "%{http_code}\n" -X POST http://localhost:8081/demo02/a2a/research-agent \
  -H "Content-Type: application/json" -H "Authorization: Bearer wrong-token" -d '{"message":"你好"}'
# 预期输出：401

# 4) 凭证正确 → SSE 对话（与 01 篇内部对话同一条执行链路）
curl -s -N -X POST http://localhost:8081/demo02/a2a/research-agent \
  -H "Content-Type: application/json" -H "Authorization: Bearer $A2A_INBOUND_TOKEN" \
  -d '{"message":"一句话介绍你的能力"}'
# 预期输出（token 内容因模型而异）：
# event:token
# data:我是
#
# event:token
# data:研究助理……
#
# event:done
# data:[DONE]
```

#### 失败排查

启动失败且日志提示 `A2A_INBOUND_TOKEN` 占位符无法解析 → 环境变量没 export（这正是"配置真实生效"的反向证据）；卡片列表为空 → `publish-agents` 没绑定或 agentId 拼写不一致；401 变 500 → `ResponseStatusException` 换成了普通 `RuntimeException`（状态语义丢失）。

---

### 步骤 7：冷启动冒烟收口

**为什么**：互操作引入了"两个组织的代码 + 一条跨边界通道"，收口动作是把全链路一次跑通并证明**可复现**——内存态（注册中心/卡仓/审计）重启即清空，重建只靠 refresh 一次调用，这是学习态"可重复实验"的底线。重启应用后按序执行（任何一步断 = 回查对应步骤）：

```bash
# 0) 凭证就位（步骤 6 配置）
export A2A_INBOUND_TOKEN=local-demo-token

# 1) 远端重建（步骤 2）
curl -s -X POST http://localhost:8081/demo02/a2a/catalog/refresh
# 预期输出：{"status":"refreshed","registered":["remote:legal-agent"]}

# 2) 发布白名单（步骤 6）
curl -s http://localhost:8081/demo02/a2a/agent-card | grep -c '"name":"research-agent"'
# 预期输出：1

# 3) 出站信任边界（步骤 5）：scope 越界被拒 + 审计落账
curl -s -N -X POST http://localhost:8081/demo02/a2a/delegate \
  -H "Content-Type: application/json" \
  -d '{"agentId":"remote:legal-agent","capability":"deploy","prompt":"x"}' | grep -c "scope 拒绝"
# 预期输出：1

# 4) 跨组织委托（步骤 4）：含合规审核的编排任务，远端节点 DONE
curl -s -X POST http://localhost:8081/demo02/orchestrate \
  -H "Content-Type: application/json" \
  -d '{"task":"写一段产品发布须知，然后对它做法务合规审核","params":{}}'
# 记下 taskId，约 20-40 秒后：
curl -s http://localhost:8081/demo02/tasks/<taskId> | grep -c 'assignedAgentId":"remote:legal-agent'
# 预期输出：1

# 5) 入站边界（步骤 6）：401 与 SSE 各验证一次
curl -s -o /dev/null -w "%{http_code}\n" -X POST http://localhost:8081/demo02/a2a/research-agent \
  -H "Content-Type: application/json" -d '{"message":"hi"}'
# 预期输出：401
```

人工核对清单（验收前过一遍，违反任意一条即回改）：

- [ ] `partner/legal/` 与 `service/a2a/` 互不 import 任何对方类（组织边界只靠 HTTP 线格式）
- [ ] 所有 `@RestController` 类名以 `Controller` 结尾；所有端点带 `/demo02` 前缀（含替身端点）
- [ ] 代码中零手写 JSON 字符串——报文全部 record + `ObjectMapper`（curl 命令里的 JSON 字面量不受限）
- [ ] `AgentRegistry`/`AgentRouter`/`ApprovalGateway`/`TaskStateStore` 零改动（远端 Agent 不是新资源类型）
- [ ] 出站委托 100% 经过 `OutboundGuard`（守卫是 `A2aAgentAdapter.execute` 与探针的唯一入口）

**✅ 立即验证**：上面的冒烟序列即本步验证（1-5 全 PASS = 互操作能力在冷启动后可复现）。

---

## 5. MCP 与 A2A：工具桥与 Agent 桥

### 5.1 两种桥的分野

| 维度 | MCP（工具桥） | A2A（Agent 桥） |
|------|--------------|----------------|
| 连接方向 | Agent → 工具/数据源（纵向） | Agent → Agent（横向） |
| 对端是什么 | 无状态能力（函数、检索、文件） | 有状态自主体（会规划、会反问、有自己的记忆） |
| 契约单位 | `tools[]`（name + schema） | Agent Card（skills + capabilities + 端点） |
| 交互形态 | 单次调用返回 | 任务生命周期（多轮、流式、长时运行） |
| 对端内部 | 必须暴露实现语义（schema 即接口） | 黑箱（Prompt / 记忆 / 内部状态不外泄） |
| 本项目落点 | 平台内 Agent 挂工具（[教程 02-SpringAI核心机制/07-MCP协议](../../教程/02-SpringAI核心机制/07-MCP协议.md)） | 跨组织接入远端 Agent（本篇） |

> 「遇到阻塞？→ [教程 02-SpringAI核心机制/07-MCP协议 §1](../../教程/02-SpringAI核心机制/07-MCP协议.md)」——MCP 的三层架构（Host/Client/Server）与工具桥接机制。

### 5.2 组合矩阵：什么时候用哪座桥

```mermaid
flowchart TB
    Q{"要连接的是什么?"}
    Q -->|"确定性的工具/数据源<br/>（查库、发邮件、读文件）"| MCP["MCP 工具桥<br/>tools[] + schema"]
    Q -->|"自主的专家 Agent<br/>（会决策、会反问）"| A2A["A2A Agent 桥<br/>Agent Card + Task"]
    MCP --> M1["判据：调用即结果<br/>无需生命周期"]
    A2A --> A1["判据：委托即任务<br/>有状态机与产物"]
    M1 -.->|"组合：A2A 远端 Agent<br/>内部再走 MCP 挂工具"| A1

    style MCP fill:#c8e6c9
    style A2A fill:#bbdefb
```

落到本篇的一个完整例子：法务 `legal-agent`（远端）内部用 MCP 挂了"合同库检索"工具——**我们只看见它的 Agent Card，看不见它的工具**；而我们平台内的 `research-agent` 若需要查合同库，有两条路：直接 MCP 接法务的工具（拿确定性检索），或 A2A 委托法务 Agent（拿"带专业判断的审核结论"）。**要数据用 MCP，要判断用 A2A**——这个口诀覆盖 90% 的选型纠结。

---

## 6. 验收标准（对照 §2）

| # | 验收项 | 标准 | 落点 |
|---|--------|------|------|
| 1 | 远端发现 | refresh 后 `/demo02/a2a/catalog` 有 legal-agent 卡片、`/demo02/agents` 有 `remote:legal-agent` | 步骤 2 |
| 2 | 跨组织委托 | 合规节点 `assignedAgentId=remote:legal-agent`、result=审核意见、`[A2A] progress` 日志在 | 步骤 4 |
| 3 | 反问续跑 | 缺合同编号 → BLOCKED + 审批单 → APPROVE(comment) → 续跑 → DONE | 步骤 4 |
| 4 | 信任边界 | 手机号 `[REDACTED]`（inbox）、scope 越界 denied + DENY 审计行、`/demo02/a2a/audit` 全量 | 步骤 5 |
| 5 | 能力发布 | agent-card 仅白名单 Agent；入站 401/SSE 两态正确 | 步骤 6 |
| 6 | 部署形态 | 单 jar 单进程、8081、零新中间件；冷启动冒烟序列全 PASS | 步骤 7 |

---

## 7. 已知边界（学习态的诚实清单）

跑通之后你会撞到这些边界——它们不是 bug，是学习态刻意的简化，也是 §8 生产态的演进入口：

1. **partner 是教学替身**——它与平台同进程、不校验 `a2aTaskId` 归属、凭证体系是摆设。真实远端的认证/限流/防重放见 §8。
2. **进度走日志不走任务 SSE**——`[A2A] progress` 只进控制台日志；`TaskStateStore` 没有进度事件缝，远端过程帧推不到前端（§8 生产态升级 3）。
3. **审批挂起会发出一条 `data` 为 `null` 的 `node_started` 事件**——`ApprovalGateway.requestApproval` 复用 `updateNodeStatus` 发事件（04 篇既有行为），远端反问挂起时事件流会出现这一条，属已知噪音。
4. **远端续跑不支持 MODIFY 决策**——`requestHumanInput` 对 MODIFY 显式报错；补充信息统一走 APPROVE + comment。
5. **scope 拒绝 = 节点 FAILED，不自动降级本地 Agent**——降级链（远端拒绝回退本地候选）是 §8 生产态增强，学习态失败收敛已够观察。
6. **全内存态**——注册中心的远端条目、卡仓、审计随进程消失；重启后 refresh 一次即重建（审计历史不可恢复，§8 换 PostgreSQL）。

---

## 8. 生产态升级（真实跨组织互操作，全部标注依赖）

学习态 → 生产态的换件路线（**换实现不换契约**：线格式、端点语义、审计字段全部保持）：

1. **真实网络与发现路径**：替身换成伙伴组织的真实服务——卡片挂到 A2A 惯例路径 `https://<host>/.well-known/agent.json`（本学习态因 `/demo02` 路由纪律收敛为 `/demo02/a2a/agent-card`，语义不变）；`AgentCardCatalog` 的 `partner-cards` 配置换成真实域名。
2. **定时抓取与故障保留**：启动类加 `@EnableScheduling`，`AgentCardCatalog` 加 `@Scheduled(fixedDelay = 300_000)` 周期刷新；抓取失败**保留上一版卡片**（远端抖动不应导致能力从路由里消失）——零新依赖。
3. **进度进事件流**：`TaskStateStore` 增加进度事件缝（如 `publishProgress(taskId, nodeId, text)`），`A2aAgentAdapter` 的 STATUS_UPDATE 分支从打日志改为推事件——前端实时看到远端进度（替代 [A2A] progress 日志）。
4. **审计落 PostgreSQL**：学习态列表换 `JdbcClient` 写库。需在 pom.xml 添加 `org.springframework.boot:spring-boot-starter-jdbc` 与 PostgreSQL 驱动，并执行：

```sql
CREATE TABLE IF NOT EXISTS a2a_call_audit (
    id            BIGSERIAL PRIMARY KEY,
    a2a_task_id   VARCHAR(64)  NOT NULL,
    remote_agent  VARCHAR(128) NOT NULL,
    remote_url    VARCHAR(512) NOT NULL,
    capability    VARCHAR(50),
    decision      VARCHAR(20)  NOT NULL,        -- ALLOW / DENY
    created_at    TIMESTAMP DEFAULT NOW()
);
```

5. **入站认证升级**：固定演示凭证换 OAuth2 client credentials / JWT——需在 pom.xml 添加 `spring-boot-starter-oauth2-resource-server` 后按官方文档接入；外加按调用方的配额与限流。DLP 从正则升级 NER 模型识别（[附录 08-Agent安全深度](../../附录/08-Agent安全深度/) 的数据泄露防护专题）；mTLS 在网关层终结。
6. **scope 拒绝降级链**：`OutboundGuard` 拒绝后不直接 FAILED，而是回到 `AgentRouter` 取下一个候选（本地优先）——把"跨组织"变成加分项而非单点依赖。
7. **委托超时与熔断**：`A2aClient.exchange` 加 `.timeout(Duration)` 与失败计数熔断（远端不可用时快速失败，防止编排节点悬挂到审批超时）。

---

## 9. ADR 演进决策

### ADR 002-18：A2A 互操作用「自研薄适配层 + 同进程教学替身」，远端 Agent 是一种 AgentDefinition

- **决策**：`service/a2a/` 自研协议适配层（AgentCard 模型 + JSON-RPC 报文 + WebClient 传输），协议解析收敛在 `A2aEventParser` 一个类；跨组织语义用同进程 `partner/legal/` 子包 + HTTP 线格式契约承载（教学替身，显式标注）；远端 Agent 以 `remote:` 前缀注册进**同一个** `AgentRegistry`，卡片本体另存 `RemoteCardStore`——路由/编排/审批/状态机零改动
- **备选**：A 各组织私有 HTTP 协议点对点对接（无互操作语义，每接一家写一套）；B 等待官方 `spring-ai-a2a` 支持（时间不可控，且本机 Maven 仓库无此 jar，违反铁律 0——一切以本地 jar 实证为准）；C 引入第三方 A2A SDK（未实证依赖，与 Spring Boot 4.1 的兼容性未知）
- **取舍理由**：A2A 报文本身极薄（JSON-RPC + 状态机），自研成本低于引入整个 SDK 的验证成本；协议演进时只改 Parser 与 Card 模型；"远端即 AgentDefinition"让 04 篇评分路由对本地/远端同权打分，混跑零新机制；教学替身让协议语义（发现/委托/反问/信任）先在单进程内跑通，生产态只换部署形态与凭证体系，契约不变；信任边界（OutboundGuard）是平台治理资产，必须握在自己手里而不是 SDK 黑箱里
- **可回滚**：清空 `a2a.partner-cards` 配置重启——远端 AgentDefinition 从注册中心消失即自然降级，平台回到纯本地闭环，编排/路由/审批零感知；`publish-agents` 清空即关闭对外暴露

> 编号衔接 06 篇（止于 ADR 002-17）；08 篇 ADR 002-19 继续。

---

## 10. 本篇代码回顾与下一篇

本篇让平台跨出了组织边界：

1. **双层注册中心**——伙伴卡片定时抓取（学习态手动 refresh）、`remote:` 前缀注册进同一套注册中心，路由引擎对本地/远端同权评分，DagEngine 只加一个执行通道分流
2. **任务委托语义**——A2A Task 状态机映射到平台节点状态机；`input_required` 复用 04 篇审批网关、`failed` 复用失败收敛——适配层只翻译，不发明新治理
3. **信任边界**——出站 scope 白名单 + DLP 脱敏 + 全量审计（学习态内存 + 查询端点），入站 Bearer 凭证；跨组织调用从"裸奔"变为"最小授权"
4. **能力发布**——`a2a.publish-agents` 显式白名单，"对外暴露"从默认行为变为治理决策
5. **MCP 与 A2A 互补**——工具桥接数据、Agent 桥接判断；"要数据用 MCP，要判断用 A2A"

平台现在能编排"任何组织的 Agent"了。但一个新问题浮出水面：**编排规模变大之后，协作质量怎么度量？路由准确率、Token 效率、Agent 冲突——这些指标此前从未被测过**。

**下一篇** [08-多Agent评估与调优](08-多Agent评估与调优.md) 将给平台装上"评估面"：协作质量度量（完成率/轮次/Token 效率/冲突率）、群体反思（多 Agent 互评）、编排拓扑实验（并行度/角色增减），以及金标任务集回归闸门（ADR 002-19）。
