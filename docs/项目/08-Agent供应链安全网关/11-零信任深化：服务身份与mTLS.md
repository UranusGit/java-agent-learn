# 项目 08：Agent 供应链安全网关 — 11-零信任深化：服务身份与mTLS（迭代九 v10）

> **定位**：把 v1 的"一跳可信头"升级为**全链服务身份体系**——SPIFFE/SPIRE 工作负载身份、网关↔工具全链双向认证、证书自动轮换与吊销语义、最小权限服务策略；并修复证书轮换与 v2 指纹机制的一处真实冲突（ADR-328）。**本篇代码完整可手写**，全部落在 `demo.demo08.gateway.mesh/` 服务身份网格域（10 篇终态 = 本篇读者落盘基线：v1-v9 十三个语义域与门面链均已就位）。**学习态 vs 生产态**（对照 [00-需求分析与架构设计 §3.1]）：mTLS 握手与 SPIRE 基础设施属生产态——学习态单进程无网络边界，服务身份用「**SPIFFE ID 解析 + 工作负载注册表 + SVID 断言头**」承载：**身份的判定逻辑（谁→身份→注册表→授权）与生产态逐字相同**，只把"TLS 层证书握手"替换为"断言头 + 注册表校验"；真实 mTLS 配置（服务端 `client-auth: need`、客户端 mTLS WebClient——API 已本地 javap 实证）与 SPIRE 接线保留为 §5「生产态升级」。
>
> 「遇到阻塞？→ [教程 04-企业级架构主干/11-安全与权限控制 §零信任]、[附录 08-Agent安全深度 全部]、[附录 16-Agent沙箱与执行环境/00-沙箱技术对比与选型 §网络隔离]」
>
> **依赖说明**：**本篇零新依赖、零新配置**——SPIFFE 的 Java 支撑库 `org.spiffe:java-spiffe-core`（[github.com/spiffe/java-spiffe](https://github.com/spiffe/java-spiffe)）本地仓库未下载，其 Workload API 接线放 §5.3 并标注「需引入依赖后实证」；netty/reactor-netty/spring-web 的 TLS API 已对本地 jar `javap` 实证（版本注于 §5.2 代码处）。
>
> **本篇组织 = 步骤流**：6 个步骤，每步一小段代码（每块 ≤50 行，整类/整方法替换块可超）+ `✅ 立即验证`（完整 curl + 预期输出原文 + 一行失败排查，内联本步）。**抄完一步、跑一步、看到效果，再进下一步**；所有类只在被使用的步骤出现——身份解析与签发（步骤 1）、轮换/吊销（步骤 2）、服务策略（步骤 3）、出网身份断言（步骤 4）、指纹迁移（步骤 5）互不提前。

---

## 1. 四问

| 问 | 答 |
|----|----|
| **新增了什么需求** | ① 每个服务/Agent **独立身份**（一服务一身份，禁共享证书） ② 证书**自动轮换**（消灭"一年一换、换一次停一片"） ③ **吊销语义**（失陷服务 ≤TTL 全网拒认） ④ mTLS 覆盖**全链路**（Agent→网关→工具，学习态=身份断言等价，§5 生产态） ⑤ 服务间**最小权限**策略（身份之后还要授权） ⑥ **存量冲突修复**：证书轮换与 v2 指纹锚定值的冲突（ADR-328） |
| **影响了哪些模块** | 新增 `gateway/mesh/` 服务身份网格域三件（`SpiffeIdentity` 身份解析、`WorkloadRegistry` 工作负载注册表、`ServiceAuthzPolicy` 服务间策略）与 `controller/MeshController` 管理面/演练端点；既有类三处增量：`mcp/McpClientConnections` 出网带服务身份断言头（步骤 4）、`toolstub/ToolStubController` 工具端校验身份与授权（步骤 4）、`service/AdmissionService` 的 `pin` 身份语义校验与 `detectDrift` 实时身份采集（步骤 5）——其余 01-10 篇类零改动 |
| **架构如何演进** | "网关门口一道静态墙" → "**全网工作负载身份 mesh**"：身份由基础设施签发、短生命周期自动轮换、按身份授权——v6 的零信任从"Agent 对工具"扩展到"服务对服务" |
| **上一版痛点是什么** | ① 工具端证书集中过期，6 个工具调用同时失败 40 分钟（§2 事件复盘） ② 两个业务 Agent 共用一张客户端证书，审计无法区分调用者 ③ 长证书（一年期）意味着泄露窗口也是一年，且没有可用的吊销通道 ④ v2 指纹把端点身份锚定为证书指纹——与自动轮换机制正面冲突（§4 步骤 5 修复） |

### 1.1 本节核对（四问）

| # | 核对项 | 判据 |
|---|------|------|
| 1 | 六项需求在正文各有承载 | ①→步骤 1、②③→步骤 2、④→步骤 4 与 §5、⑤→步骤 3、⑥→步骤 5 |
| 2 | 既有类改动范围与 10 篇终态一致 | 三处增量均为"整方法/整类替换 + ★ 标注逐处可查"；步骤 6 人工核对清单可 grep 复核 |
| 3 | "静态墙→身份 mesh"演进与 §2 呼应 | 由 SPIFFE 身份（§2.2）+ 短 TTL（步骤 2）承接 |

## 2. 事件复盘与 SPIFFE/SPIRE（动手前先看懂）

### 2.1 长证书的三宗罪

v9 后四个月内的三起事件，指向同一个根因——**身份生命周期与业务脱节**：

| 事件 | 表象 | 根因 |
|------|------|------|
| 工具端证书过期 | 6 个工具同时 40 分钟不可用 | 证书一年一发、人手登记日历提醒；工具提供方 3 个团队、日历 0 个人维护 |
| 证书共享 | 审计发现 agent-A 与 agent-B 同证书调用 | 发证书要走审批，开发"顺手"复用了隔壁团队的证书 |
| 失陷处置失败 | 某测试 Agent 被入侵需吊销其证书 | 一年期证书无 CRL/OCSP 分发点，"吊销"唯一手段是换全网信任根——成本不可接受 |

**结论**：手工长证书把"身份"退化成了"静态共享口令"。要的不是更强的证书，而是**身份的自动化生命周期**——这正是 SPIFFE 生态解决的问题。三条收益的映射：一年一换→**TTL 1h 自动轮换**（过期不再是事件）；共享→**一负载一身份**（审计天然区分调用者）；无吊销→**吊销 = 删注册表条目，≤TTL 自然失效**。

### 2.2 SPIFFE 的三个核心概念

- **SPIFFE ID**：工作负载的全局唯一 URI 身份，形如 `spiffe://acme.internal/tool/weather-query`——信任域（`acme.internal`）+ 路径（谁）。**身份属于工作负载本身，不属于机器或人**：同一个 Pod 重建后身份不变，换台机器身份就变。
- **SVID**（SPIFFE Verifiable Identity Document）：SPIFFE ID 的可验证载体，主流是 **X.509-SVID**（短期证书，SAN URI 字段携带 SPIFFE ID）。学习态等价物 = 步骤 1 的断言令牌（判定语义一致，载体简化——见步骤 1 三问③）。
- **SPIRE**（SPIFFE Runtime Environment）：签发与分发系统——SPIRE Server 负责根密钥与签发，SPIRE Agent 部署在节点上，通过**节点证明**（K8s Projected Service Account Token 等）确认"我是这个节点"，再通过**工作负载注册表**确认"这个节点上谁可以拿到哪个身份"。项目主页：[spiffe.io](https://spiffe.io/)。

### 2.3 SPIRE 架构与身份流

```mermaid
flowchart TB
    subgraph K8S["K8s 集群（信任域 acme.internal）"]
        subgraph NODE["节点 A"]
            WA["SPIRE Agent"] --> WL1["网关 Pod<br/>spiffe://…/secgw/gateway"]
            WA --> WL2["工具端 Pod<br/>spiffe://…/tool/weather-query"]
        end
        SS["SPIRE Server<br/>根密钥 + 身份注册表"] -->|"SVID 签发<br/>TTL 1h 自动轮换"| WA
        NA["节点证明<br/>（K8s SAT / TPM / 云实例身份）"] --> SS
    end
    AG["业务 Agent<br/>spiffe://…/agent/ops-agent"] -->|"mTLS（互相验证 SVID）"| WL1
    WL1 -->|"mTLS"| WL2
    WL1 -.->|"吊销=删注册表条目"| SS

    style SS fill:#ffe0b2
    style WA fill:#ffe0b2
```

### 2.4 两层授权的边界（为什么 ServiceAuthzPolicy 不并进 PDP）

| 层 | 判定的问题 | 判定输入 | 失败语义 | 落点 |
|----|-----------|---------|---------|------|
| 零信任策略层（06 篇 PDP） | 这类 Agent 对这个工具的这个参数**调得动**吗？ | `ToolCallContext`（Agent 身份×工具×资源×约束） | DENIED / CONFIRM_REQUIRED 台账 | `ZeroTrustPdp`（零改动） |
| 服务身份层（本篇） | 这个**工作负载**允许访问那个工作负载吗？ | SPIFFE ID 对（caller×target） | TLS/连接层 403，无台账 | `ServiceAuthzPolicy`（步骤 3） |

**不合并的判据与 06 篇"目录层 vs 策略层"同款**：判定输入不同（Agent 业务身份 vs 工作负载身份）、失败语义不同（业务授权可申诉 vs mesh 授权是基础设施边界）——两层各自默认拒绝、互不替代。网关出网的学习态等价也在此说清：**第 2 跳的真实形态是 mTLS 握手**（网关出示 gateway SVID、工具端校验），学习态单进程无网络边界，把它等价为"连接层出网带 `X-Svid` 断言头 + 工具端校验"（步骤 4）——身份判定逻辑（解析→注册表→授权）与生产态逐字相同，"证书握手"由 §5 生产态承担。

### 2.5 本节核对（事件复盘与 SPIFFE）

| # | 核对项 | 判据 |
|---|------|------|
| 1 | 三起事件的根因都指向身份生命周期 | 过期（日历失维）/共享（审批成本）/失陷（无吊销）都因"手工长证书" |
| 2 | SPIFFE ID 形态与正文一致 | 形如 `spiffe://acme.internal/tool/weather-query`（信任域+路径）；SVID 的 SAN URI 携带身份 |
| 3 | 两层授权边界与 06 篇论证同构 | 判定输入/失败语义两维均不同；PDP 在本篇零改动 |

## 3. 本篇结束你会建成的结构总览（代码按步骤逐步出现，不要提前抄）

```
demo.demo08/
├── ApplicationDemo08.java              # 00 篇 §5.2：包根启动类（本篇零改动）
├── gateway/
│   ├── admission/                      # 第二层·准入域（02 篇已建；本篇零改动——指纹类不动，语义在 pin/detectDrift 迁移）
│   ├── audit/                          # 第二层·审计域（01 篇已建；本篇留痕走 MESH| 结构化日志行，不混调用台账）
│   ├── behavior/                       # 第二层·行为域（04 篇已建；本篇零改动）
│   ├── contract/                       # 第二层·调用契约域（00 篇已建；本篇零改动）
│   ├── controller/                     # 第一层：网关全部对外端点薄壳（本篇追加 MeshController）
│   │   └── MeshController.java         # 步骤 1 骨架（workloads/svid）→ 2 revoke/verify → 3 authz-check → 5 bindings（类内追加，改动点见 ★ 标注）
│   ├── ha/                             # 第二层·高可用域（08 篇已建；本篇零改动）
│   ├── identity/                       # 第二层·Agent 身份域（01 篇已建；本篇零改动——Agent 业务身份与服务身份分域）
│   ├── incident/                       # 第二层·事件响应域（07 篇已建；本篇零改动）
│   ├── inject/                         # 第二层·注入检测域（05 篇已建；本篇零改动）
│   ├── mcp/                            # 第二层·协议接入域（03 篇已建；本篇仅 McpClientConnections 增量）
│   │   └── McpClientConnections.java   # 03·步4 → 本篇步骤 4 增量：出网带 X-Svid 服务身份断言头（整类替换）
│   ├── mesh/                           # 第二层·服务身份网格域（本篇新建）：SPIFFE 身份/注册表/服务策略
│   │   ├── SpiffeIdentity.java         # 步骤 1：SPIFFE ID 解析（信任域+工作负载类型+名字）
│   │   ├── WorkloadRegistry.java       # 步骤 1 骨架（登记/签发）→ 2 verify/revoke → 4 latest → 5 绑定表（增量演化）
│   │   └── ServiceAuthzPolicy.java     # 步骤 3：服务间最小权限（deny-by-default，v6 PDP 同构）
│   ├── policy/                         # 第二层·零信任策略域（06 篇已建；本篇零改动）
│   ├── registry/                       # 第一层：*Registry 固定后缀（01 篇已建；本篇零改动）
│   └── service/                        # 第一层：编排主类（本篇仅 AdmissionService 两方法增量）
│       └── AdmissionService.java       # 02 篇流水线 → 本篇步骤 5 增量：pin 身份语义校验 + detectDrift 实时身份采集（整方法替换）
└── toolstub/
    ├── controller/
    │   └── ToolStubController.java     # 01·步2 → 本篇步骤 4 增量：工具端校验服务身份与 mesh 授权（整类替换）
    └── service/
        └── ToolStubService.java        # 01·步2：天气示意数据（本篇零改动）
```

> 双层落位说明：①`mesh/` 是第二层语义域聚合目录——三件都是"服务身份"语义域的非固定后缀角色类（身份 record / 注册表角色 / 策略角色），目录内禁携固定后缀词；**工作负载注册表不落 `registry/`**——`registry/` 是第一层"固定后缀即目录"（`*Registry` 结尾类放这里），而 `WorkloadRegistry` 的类名结尾虽是 Registry……这里有一处容易踩坑：按第一层口径 `*Registry` 应落 `registry/`。但 `registry/` 的语义是"**端点/准入登记表**"（01 篇立的目录角色：EndpointRegistry 及其准入产出），把 SPIRE 注册表塞进去会让"网关管别人"与"mesh 管自己"两个变更轴混住（10 篇 dependency/ 域的同款论证）。**裁定：WorkloadRegistry 改名归域**——按四层判定顺序第 ④ 条"优先改名挂靠惯例目录"的反向场景：此处惯例目录已被占用且语义不合，语义域目录是正当选择，类名保留 `WorkloadRegistry`（与 SPIRE 生态术语一致，教学检索友好），并在 00 篇 §3.1 终态树以 `mesh/` 域收录（00 篇收官回填项）。②载荷 record（`Svid`/`VerifyResult` 等）嵌套进唯一生产者 `WorkloadRegistry` / `MeshController` 类体。③跨功能目录引用一律显式 import（每步代码块给齐）。④本篇**零新依赖零新配置**——TTL、信任域、网关自身身份全部是代码常量（生产态改由 SPIRE/配置下发，§5）。

---

## 4. 步骤流（抄一步、跑一步）

### 步骤 1：SPIFFE 身份解析 + 工作负载注册表（mesh/ 两件 + MeshController 骨架）

**为什么**（三问）：①`SpiffeIdentity` / `WorkloadRegistry` 是干什么的？——前者把 `spiffe://信任域/类型/名字` 解析成可比对的身份对象（本篇所有"谁"的载体）；后者是 SPIRE"注册表 + Workload API"的学习态等价物：**登记**（谁能拿到哪个身份）、**签发**（发 SVID 断言令牌）。②为什么此刻需要？——v1 的身份只有"Agent 一跳"（`X-Agent-Id` + 白名单，01 篇步骤 3），服务对服务这一跳没有身份：审计答不了"网关以什么身份调工具"，吊销无从谈起。③为什么这么写？——`SpiffeIdentity.parse` 对非法输入直接抛 `IllegalArgumentException`（身份解析是安全判定的人口，静默容错=把伪造当合法）；SVID 学习态是"SPIFFE ID|到期毫秒"的断言令牌而非真证书——**身份判定逻辑（解析→注册表→过期→授权）与生产态逐字相同**，"X.509-SVID 证书链 + TLS 握手校验"由 §5 生产态承担，与 00 篇 §3.1"可信头=证书解析的学习态等价"同一口径；TTL 默认 60 分钟是显式常量（ADR-326：轮换自动化取代手工长证书）。落位：两类都是 mesh 域角色类；`MeshController` 是管理面薄壳落 `controller/`。留痕走 `MESH|` 结构化日志行——身份登记/签发不是工具调用，不混 01 篇台账（02 篇 `ADMISSION|` 同款纪律）。

`demo/demo08/gateway/mesh/SpiffeIdentity.java`（绿地类，整体免标）：

```java
package demo.demo08.gateway.mesh;

/**
 * SPIFFE 工作负载身份（v10）——服务对服务这一跳的"谁"。
 * spiffe://acme.internal/tool/weather-query → trustDomain=acme.internal, workloadKind=tool, name=weather-query
 * 与 identity/ 的 AgentPrincipal 分域：那是"Agent 业务身份"（调什么工具），这是"工作负载身份"（哪个进程）。
 */
public record SpiffeIdentity(String trustDomain, String workloadKind, String name) {

    /** 解析（安全判定的人口）：非法输入直接拒绝，不静默容错。 */
    public static SpiffeIdentity parse(String spiffeId) {
        if (spiffeId == null || !spiffeId.startsWith("spiffe://")) {
            throw new IllegalArgumentException("非 SPIFFE ID：" + spiffeId);
        }
        String[] parts = spiffeId.substring("spiffe://".length()).split("/", 3);
        if (parts.length < 3 || parts[0].isBlank() || parts[1].isBlank() || parts[2].isBlank()) {
            throw new IllegalArgumentException("SPIFFE ID 残缺（须为 spiffe://域/类型/名字）：" + spiffeId);
        }
        return new SpiffeIdentity(parts[0], parts[1], parts[2]);
    }

    public String spiffeId() {
        return "spiffe://" + trustDomain + "/" + workloadKind + "/" + name;
    }

    /** 跨信任域（A2A/外部协作）预留：同域 true、异域 false。 */
    public boolean sameDomainAs(SpiffeIdentity other) {
        return trustDomain.equals(other.trustDomain());
    }
}
```

`demo/demo08/gateway/mesh/WorkloadRegistry.java`（绿地类，整体免标；步骤 1 骨架：登记+签发——verify/revoke/latest/绑定表在步骤 2/4/5 增量长出）：

```java
package demo.demo08.gateway.mesh;

import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 工作负载注册表（学习态）：SPIRE 注册表 + Workload API 的进程内等价物。
 * 登记=注册表条目（谁能拿到哪个身份）；签发=SVID（学习态断言令牌，生产态 X.509-SVID，§5.3）；
 * 吊销=删除条目（ADR-327：身份最多再活一个 TTL，步骤 2 验证）。
 */
@Component
public class WorkloadRegistry {

    private static final Logger log = LoggerFactory.getLogger(WorkloadRegistry.class);

    /** 默认 TTL 1 小时（ADR-326）：轮换是常态、过期不再是事件。 */
    static final long DEFAULT_TTL_MINUTES = 60;

    private final Map<String, Instant> registered = new ConcurrentHashMap<>();

    /** ① 登记（SPIRE 注册表条目的学习态）：只有登记过的工作负载能拿到 SVID。 */
    public SpiffeIdentity register(String spiffeId) {
        SpiffeIdentity id = SpiffeIdentity.parse(spiffeId);
        registered.put(spiffeId, Instant.now());
        log.info("MESH|action=register|spiffeId={}", spiffeId);
        return id;
    }

    public boolean registered(String spiffeId) {
        return registered.containsKey(spiffeId);
    }

    /** ② 签发 SVID（TTL 默认 60 分钟）。重复签发=轮换——旧 SVID 到期前仍有效（宽限并存，步骤 2 验证）。 */
    public Svid issue(String spiffeId, Long ttlMinutes) {
        if (!registered(spiffeId)) {
            throw new IllegalArgumentException("工作负载未登记，拒绝签发：" + spiffeId);
        }
        long ttl = ttlMinutes == null ? DEFAULT_TTL_MINUTES : ttlMinutes;
        Instant expiresAt = Instant.now().plusSeconds(ttl * 60);
        Svid svid = new Svid(spiffeId + "|" + expiresAt.toEpochMilli(), spiffeId, expiresAt);
        log.info("MESH|action=issue|spiffeId={}|expiresAt={}", spiffeId, expiresAt);
        return svid;
    }

    /** SVID（学习态断言令牌）：生产态 = X.509-SVID 证书链（SAN URI 携带 SPIFFE ID，§5.3）。 */
    public record Svid(String value, String spiffeId, Instant expiresAt) {}
}
```

`demo/demo08/gateway/controller/MeshController.java`（步骤 1 骨架：登记+签发端点；后续步骤类内追加）：

```java
package demo.demo08.gateway.controller;

import demo.demo08.gateway.mesh.SpiffeIdentity;
import demo.demo08.gateway.mesh.WorkloadRegistry;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 服务身份网格端点：登记/签发/吊销/校验/授权演练/绑定。判定逻辑在 mesh/，本类薄壳。 */
@RestController
@RequestMapping("/demo08/mesh")
public class MeshController {

    private static final Logger log = LoggerFactory.getLogger(MeshController.class);

    private final WorkloadRegistry mesh;

    public MeshController(WorkloadRegistry mesh) {
        this.mesh = mesh;
    }

    @PostMapping("/workloads")
    public SpiffeIdentity register(@RequestBody RegisterRequest req) {
        return mesh.register(req.spiffeId());
    }

    public record RegisterRequest(String spiffeId) {}

    @PostMapping("/svid")
    public WorkloadRegistry.Svid issue(@RequestBody IssueRequest req) {
        return mesh.issue(req.spiffeId(), req.ttlMinutes());
    }

    public record IssueRequest(String spiffeId, Long ttlMinutes) {}
}
```

**✅ 立即验证**（登记网关与工具两个工作负载 → 签发 → 日志出口）：

```bash
curl -s -X POST "http://localhost:8081/demo08/mesh/workloads" \
  -H "Content-Type: application/json" \
  -d '{"spiffeId":"spiffe://acme.internal/secgw/gateway"}'
# 预期输出：
# {"trustDomain":"acme.internal","workloadKind":"secgw","name":"gateway"}

curl -s -X POST "http://localhost:8081/demo08/mesh/workloads" \
  -H "Content-Type: application/json" \
  -d '{"spiffeId":"spiffe://acme.internal/tool/weather-query"}'

curl -s -X POST "http://localhost:8081/demo08/mesh/svid" \
  -H "Content-Type: application/json" \
  -d '{"spiffeId":"spiffe://acme.internal/secgw/gateway"}'
# 预期输出（expiresAt = 当前时间 + 60 分钟）：
# {"value":"spiffe://acme.internal/secgw/gateway|1789183200123","spiffeId":"spiffe://acme.internal/secgw/gateway","expiresAt":"2026-09-11T09:00:00.123Z"}

grep "MESH|action=register\|MESH|action=issue" 日志文件 | tail -3
# 预期：MESH|action=register|spiffeId=spiffe://acme.internal/secgw/gateway 等 3 行
```

#### 失败排查

400 `非 SPIFFE ID` → 请求体漏了 `spiffe://` 前缀或段数不足三段（parse 拒绝）；404 → MeshController 没被扫到（包根组件扫描）。

---

### 步骤 2：轮换与吊销（短 TTL 即吊销，ADR-327）

**为什么**（三问）：①`verify`/`revoke` 是干什么的？——verify 是"拿着一个 SVID 断言做判定"（注册表存在 + 未过期），revoke 是"删除注册表条目"。②为什么此刻需要？——三宗罪里最痛的是"失陷无吊销通道"：v1 的白名单只能整个删 Agent，做不到"只废一个工作负载、≤TTL 内全网拒认"。③为什么这么写？——**吊销语义 = 删条目 + 等 TTL**，不建 CRL/OCSP（分发点本身是新攻击面与故障点，ADR-327）：verify 每次都查注册表实时状态，条目没了立即拒认，在途已签发 SVID 最多活到自身过期——"把吊销转化为时间问题"；紧急场景把 TTL 从 60 分钟调到 5 分钟（ttlMinutes 参数），代价只是签发量上升（签发是本地内存操作）。轮换的验证形态：**重复签发 = 轮换**，新旧两个 SVID 在宽限期内并存有效（verify 只看注册表 + 自身过期，不看"是不是最新一张"）——这就是"轮换不断连"的判定语义。

```mermaid
stateDiagram-v2
    [*] --> Issued: 签发（TTL 可配，默认 1h）
    Issued --> Active: 分发到工作负载（学习态=拿 value 出网）
    Active --> Rotating: 剩余 TTL 不足（SPIRE 预取新 SVID）
    Rotating --> Active: 新 SVID 生效（旧 SVID 宽限期内并存）
    Active --> Revoked: 注册表条目删除（失陷处置）
    Revoked --> Expired: TTL 自然到期（≤TTL 全网拒认）
    Rotating --> Expired: 轮换失败且旧 SVID 到期
    Expired --> [*]
    note right of Revoked
        吊销 = 删注册表 + 等到期
        紧急处置 = 缩短全局 TTL
        （不依赖 CRL/OCSP，ADR-327）
    end note
```

`demo/demo08/gateway/mesh/WorkloadRegistry.java` **类内追加**（`revoke`/`verify`/`VerifyResult` 与 Svid 的解析方法；import 补 `tools.jackson.core.JacksonException` 无需——解析是纯字符串切段，不走 Jackson）：

```java
    /** ② 吊销 = 删除注册表条目（ADR-327：在途 SVID 最多活到自身过期）。★ 本步新增 */
    public boolean revoke(String spiffeId) {
        boolean removed = registered.remove(spiffeId) != null;
        log.warn("MESH|action=revoke|spiffeId={}|removed={}", spiffeId, removed);
        return removed;
    }

    /** ② 校验一个 SVID 断言：注册表存在 + 未过期。★ 本步新增（判定与生产态 TLS 层同语义，§5.2） */
    public VerifyResult verify(String svidValue) {
        Svid svid = Svid.parse(svidValue);
        if (svid == null) {
            return new VerifyResult(false, null, "malformed");
        }
        if (!registered(svid.spiffeId())) {
            return new VerifyResult(false, svid.spiffeId(), "unregistered-or-revoked");
        }
        if (!svid.expiresAt().isAfter(Instant.now())) {
            return new VerifyResult(false, svid.spiffeId(), "expired");
        }
        return new VerifyResult(true, svid.spiffeId(), "valid");
    }

    /** ★ 本步新增：校验结论（窄 record，唯一消费方是本类与工具端校验）。 */
    public record VerifyResult(boolean valid, String spiffeId, String reason) {}
```

`demo/demo08/gateway/mesh/WorkloadRegistry.java` 的 `Svid` record **整块替换为**（追加解析方法——verify 与工具端校验共用同一解析口径）：

```java
    /** SVID（学习态断言令牌）：生产态 = X.509-SVID 证书链（SAN URI 携带 SPIFFE ID，§5.3）。 */
    public record Svid(String value, String spiffeId, Instant expiresAt) {

        /** ★ 本步新增：从断言字符串还原（value 形如 "spiffe://…|到期毫秒"）；残缺返回 null 不抛——verify 要的是结论不是异常。 */
        public static Svid parse(String value) {
            if (value == null) {
                return null;
            }
            int sep = value.lastIndexOf('|');
            if (sep <= 0) {
                return null;
            }
            try {
                return new Svid(value, value.substring(0, sep),
                        Instant.ofEpochMilli(Long.parseLong(value.substring(sep + 1))));
            } catch (NumberFormatException e) {
                return null;
            }
        }
    }
```

`demo/demo08/gateway/controller/MeshController.java` **类内追加**：

```java
    /** ② 吊销端点（失陷处置的入口）。★ 本步新增 */
    @PostMapping("/workloads/revoke")
    public RevokeResult revoke(@RequestBody RegisterRequest req) {
        return new RevokeResult(req.spiffeId(), mesh.revoke(req.spiffeId()));
    }

    /** ★ 本步新增。 */
    public record RevokeResult(String spiffeId, boolean removed) {}

    /** ② 校验演练端点：任给一个 SVID 断言做一次判定。★ 本步新增 */
    @PostMapping("/verify")
    public WorkloadRegistry.VerifyResult verify(@RequestBody VerifyRequest req) {
        WorkloadRegistry.VerifyResult result = mesh.verify(req.svid());
        log.info("MESH|action=verify|spiffeId={}|valid={}|reason={}", result.spiffeId(), result.valid(), result.reason());
        return result;
    }

    /** ★ 本步新增。 */
    public record VerifyRequest(String svid) {}
```

**✅ 立即验证**（轮换并存 → 吊销即拒 → TTL 到期即拒，三条判定全走 curl）：

```bash
# ① 轮换并存：连签两张，旧新都在宽限期内（旧 SVID 记到 shell 变量）
OLD=$(curl -s -X POST http://localhost:8081/demo08/mesh/svid -H "Content-Type: application/json" \
  -d '{"spiffeId":"spiffe://acme.internal/tool/weather-query","ttlMinutes":5}' | sed -E 's/.*"value":"([^"]+)".*/\1/')
NEW=$(curl -s -X POST http://localhost:8081/demo08/mesh/svid -H "Content-Type: application/json" \
  -d '{"spiffeId":"spiffe://acme.internal/tool/weather-query","ttlMinutes":60}' | sed -E 's/.*"value":"([^"]+)".*/\1/')
curl -s -X POST http://localhost:8081/demo08/mesh/verify -H "Content-Type: application/json" -d "{\"svid\":\"$OLD\"}"
curl -s -X POST http://localhost:8081/demo08/mesh/verify -H "Content-Type: application/json" -d "{\"svid\":\"$NEW\"}"
# 两次预期输出一致（宽限并存——轮换不断连的判定语义）：
# {"valid":true,"spiffeId":"spiffe://acme.internal/tool/weather-query","reason":"valid"}

# ② 吊销即拒（删条目；在途 OLD/NEW 最多活到自身过期——这里直接验"注册表拒认"）
curl -s -X POST http://localhost:8081/demo08/mesh/workloads/revoke -H "Content-Type: application/json" \
  -d '{"spiffeId":"spiffe://acme.internal/tool/weather-query"}'
# 预期输出：
# {"spiffeId":"spiffe://acme.internal/tool/weather-query","removed":true}
curl -s -X POST http://localhost:8081/demo08/mesh/verify -H "Content-Type: application/json" -d "{\"svid\":\"$NEW\"}"
# 预期输出：
# {"valid":false,"spiffeId":"spiffe://acme.internal/tool/weather-query","reason":"unregistered-or-revoked"}

# ③ TTL 到期即拒（重新登记后签一张 0 分钟的——立即可验"过期"）
curl -s -X POST http://localhost:8081/demo08/mesh/workloads -H "Content-Type: application/json" \
  -d '{"spiffeId":"spiffe://acme.internal/tool/weather-query"}' > /dev/null
STALE=$(curl -s -X POST http://localhost:8081/demo08/mesh/svid -H "Content-Type: application/json" \
  -d '{"spiffeId":"spiffe://acme.internal/tool/weather-query","ttlMinutes":0}' | sed -E 's/.*"value":"([^"]+)".*/\1/')
curl -s -X POST http://localhost:8081/demo08/mesh/verify -H "Content-Type: application/json" -d "{\"svid\":\"$STALE\"}"
# 预期输出：
# {"valid":false,"spiffeId":"spiffe://acme.internal/tool/weather-query","reason":"expired"}
```

#### 失败排查

①两张都 `unregistered-or-revoked` → 步骤 1 的登记被上一步 revoke 后没重新登记（注册表是判定真相源）；reason 恒 `malformed` → shell 变量里的 `|` 被 curl 吞掉（改用 `--data-raw` 或确认引号成对）。

---

### 步骤 3：服务间最小权限策略（ServiceAuthzPolicy——v6 PDP 同构 deny-by-default）

**为什么**（三问）：①`ServiceAuthzPolicy` 是干什么的？——服务对服务的授权判定：主体 SPIFFE ID → 允许访问的目标前缀集合，**默认拒绝**（主体未登记进策略、或目标不在白名单前缀内，一律 false）。②为什么此刻需要？——身份解决"你是谁"，授权解决"你能干什么"：没有这一层，任何注册过的工作负载都能冒充网关调任意工具。③为什么这么写？——判定结构与 v6 `ZeroTrustPdp` **同构**（默认拒绝、显式 allow 才放行）但**不合并**（§2.4 两层边界：判定输入是工作负载身份对而非 `ToolCallContext`、失败语义是连接层 403 而非台账 DENIED）；规则学习态内置演示两条（网关→`tool/` 前缀；沙箱无任何权限），生产态=配置中心整体下发（与 06 篇 `replaceAll` 同构缝，§5.4）；audience 前缀匹配用 `startsWith` 显式锚定 `spiffe://域/类型/`——**不允许全通配**（`anyMatch` 遇到 `"spiffe://acme.internal/"` 这类宽前缀等于全放行，易错点）。落位：策略是 mesh 域角色类（类名=业务+角色，非固定后缀词）；`@Component` 使门面与工具桩两端注入同一实例。

`demo/demo08/gateway/mesh/ServiceAuthzPolicy.java`（绿地类，整体免标）：

```java
package demo.demo08.gateway.mesh;

import java.util.Map;
import java.util.Set;

import org.springframework.stereotype.Component;

/**
 * 服务间最小权限策略（v10）：主体 SPIFFE ID → 允许访问的目标前缀集合，deny-by-default
 * （ADR-303 的服务间版）。判定结构与 v6 ZeroTrustPdp 同构、不合并（§2.4 两层边界）。
 * 学习态规则内置；生产态=配置中心整体下发（§5.4，替换缝=rules 的装载处）。
 */
@Component
public class ServiceAuthzPolicy {

    /** 内置演示规则：网关可访问 tool/ 前缀全部工作负载；沙箱（secgw/sandbox）无任何权限。 */
    private final Map<String, Set<String>> rules = Map.of(
            "spiffe://acme.internal/secgw/gateway",
            Set.of("spiffe://acme.internal/tool/"));

    /** 默认拒绝：主体未登记、或目标不在其 audience 前缀白名单，一律 false（前缀须锚定到 类型/ 段，禁全通配）。 */
    public boolean allow(SpiffeIdentity caller, SpiffeIdentity target) {
        Set<String> audiences = rules.get(caller.spiffeId());
        if (audiences == null) {
            return false;
        }
        return audiences.stream().anyMatch(prefix -> target.spiffeId().startsWith(prefix));
    }
}
```

`demo/demo08/gateway/controller/MeshController.java` **增量演化**（构造器块整块替换 + 类内追加 authz-check 端点——既有类增量，逐处 ★）：

```java
    private final WorkloadRegistry mesh;
    private final ServiceAuthzPolicy authz;   // ★ 本步新增：服务间策略注入（mesh/ 语义域）

    public MeshController(WorkloadRegistry mesh, ServiceAuthzPolicy authz) {   // ★ 本步修改：原为 (WorkloadRegistry) 单参——追加策略
        this.mesh = mesh;
        this.authz = authz;   // ★ 本步新增
    }
```

（import 补 `demo.demo08.gateway.mesh.ServiceAuthzPolicy`。）

类内追加：

```java
    /** ③ 服务间授权演练端点（deny-by-default 判定可见化）。★ 本步新增：既有类上追加的端点 */
    @PostMapping("/authz-check")
    public AuthzResult authzCheck(@RequestBody AuthzRequest req) {
        boolean allowed = authz.allow(SpiffeIdentity.parse(req.caller()), SpiffeIdentity.parse(req.target()));
        log.info("MESH|action=authz|caller={}|target={}|allowed={}", req.caller(), req.target(), allowed);
        return new AuthzResult(req.caller(), req.target(), allowed);
    }

    /** ★ 本步新增。 */
    public record AuthzRequest(String caller, String target) {}

    /** ★ 本步新增。 */
    public record AuthzResult(String caller, String target, boolean allowed) {}
```

**✅ 立即验证**（四象限：白名单内放行 / 白名单外拒 / 沙箱拒 / 未登记主体拒）：

```bash
# ① 网关 → 工具（audience 前缀 spiffe://acme.internal/tool/ 命中）
curl -s -X POST http://localhost:8081/demo08/mesh/authz-check -H "Content-Type: application/json" \
  -d '{"caller":"spiffe://acme.internal/secgw/gateway","target":"spiffe://acme.internal/tool/weather-query"}'
# 预期输出：
# {"caller":"spiffe://acme.internal/secgw/gateway","target":"spiffe://acme.internal/tool/weather-query","allowed":true}

# ② 网关 → 内部服务（tool/ 前缀之外——最小权限）
curl -s -X POST http://localhost:8081/demo08/mesh/authz-check -H "Content-Type: application/json" \
  -d '{"caller":"spiffe://acme.internal/secgw/gateway","target":"spiffe://acme.internal/svc/internal-a"}'
# 预期输出（allowed:false）：
# {"caller":"spiffe://acme.internal/secgw/gateway","target":"spiffe://acme.internal/svc/internal-a","allowed":false}

# ③ 沙箱 → 任意目标（策略无沙箱条目——默认拒绝）
curl -s -X POST http://localhost:8081/demo08/mesh/authz-check -H "Content-Type: application/json" \
  -d '{"caller":"spiffe://acme.internal/secgw/sandbox","target":"spiffe://acme.internal/tool/weather-query"}'
# 预期输出：…"allowed":false}

# ④ 完全未登记的主体 → 400（parse 在判定入口拒绝）
curl -s -w "\n%{http_code}\n" -X POST http://localhost:8081/demo08/mesh/authz-check -H "Content-Type: application/json" \
  -d '{"caller":"spiffe://evil.domain/agent/x","target":"spiffe://acme.internal/tool/weather-query"}'
# 预期输出：400（IllegalArgumentException → 默认错误处理；跨域身份不进判定）
```

#### 失败排查

②意外 true → rules 里混入了宽前缀（`spiffe://acme.internal/` 锚定不到 `类型/` 段——把前缀收紧到 `tool/`）；④ 返回 200 → parse 被绕过（判定入口必须先 parse 再 allow，禁止拿原始字符串直接查表）。

---

### 步骤 4：连接层增量——出网带服务身份（第 2 跳 mTLS 的学习态等价）

**为什么**（三问）：①为什么改 `McpClientConnections` 和 `ToolStubController` 两端？——第 2 跳（网关→工具）的完整形态是 mTLS 握手：网关出示自己的 SVID（客户端认证），工具端校验并做 mesh 授权（服务端认证）。学习态等价 = **连接层出网带 `X-Svid` 断言头 + 工具桩校验身份与授权**——判定逻辑与生产态逐字相同（§2.4），"TLS 层握手"由 §5.2 生产态承担。②为什么网关侧改在连接层而不是门面？——03 篇立的缝：连接层是"网关作为客户端"的唯一出网口，身份断言是**客户端**属性，落连接层一处，`GatewayProxyTool` 与门面链零改动（这就是连接层这条缝的第二次兑现）；`McpClientConnections` 的生产态形态本就是"整类替换为 `McpSyncClient` 真实签名"（03 篇 §6.1），本篇增量会随那次替换一起进生产态。③为什么工具端拒绝是 fail-close？——步骤 4 起工具桩要求服务身份：无头/残缺/未登记/过期/越权一律 403——"没有身份的调用不允许发生"是 ADR-301 收口语义在服务层的重申。**回归说明（重要）**：本步起直接 curl 工具桩的旧验证命令（01 篇步骤 2 等）需先按步骤 1 签发 SVID 并带头，或一律走门面链（`/demo08/mcp/tools/call`——连接层自动带头，02-10 篇的门面链验证零影响）。

`demo/demo08/gateway/mcp/McpClientConnections.java` **整类替换为**（既有类增量：构造器双参、出网带头、fail-close；`call` 的失败折叠语义逐字保留）：

```java
package demo.demo08.gateway.mcp;

import java.util.Map;

import demo.demo08.gateway.contract.ToolResponse;
import demo.demo08.gateway.mesh.WorkloadRegistry;
import demo.demo08.gateway.registry.EndpointRegistry;
import demo.demo08.gateway.registry.EndpointRegistry.ToolEndpoint;

import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;

import reactor.core.publisher.Mono;

/**
 * 对外 MCP 连接层（v3·学习态形态）：按登记表 uri 转发（网关身份，不透传 Agent 凭证）。
 * v10 增量：出网请求携带网关自身的服务身份断言头 X-Svid（第 2 跳 mTLS 的学习态等价——
 * 身份判定语义不变，证书握手由生产态 TLS 层承担，§5.2）。
 * 生产态把本类整体替换为 MCP SDK 真实形态（List<McpSyncClient> 注入 + callTool，§6.1 of 03 篇）——
 * 调用方（GatewayProxyTool）的方法签名不变。
 */
@Component
public class McpClientConnections {

    /** 网关自身的工作负载身份（步骤 1 登记；生产态由 SPIRE Workload API 自动签发，§5.3）。 */
    static final String GATEWAY_SPIFFE_ID = "spiffe://acme.internal/secgw/gateway";   // ★ 本步新增

    private final EndpointRegistry registry;
    private final WorkloadRegistry mesh;   // ★ 本步新增：网关自身 SVID 的来源（mesh/ 服务身份域）
    private final WebClient http = WebClient.create();

    public McpClientConnections(EndpointRegistry registry, WorkloadRegistry mesh) {   // ★ 本步修改：原为 (EndpointRegistry) 单参——追加服务身份域
        this.registry = registry;
        this.mesh = mesh;   // ★ 本步新增
    }

    /** 执行一次工具调用；未登记/不可达折叠为结构化失败（与 01 篇透传同语义，永不向调用链抛错）。 */
    public Mono<ToolResponse> call(String toolId, Map<String, Object> args) {
        ToolEndpoint endpoint = registry.lookup(toolId).orElse(null);
        if (endpoint == null) {
            return Mono.just(ToolResponse.fail("工具未登记：" + toolId, 0));
        }
        WorkloadRegistry.Svid svid = mesh.latest(GATEWAY_SPIFFE_ID);   // ★ 本步新增：网关自身 SVID
        if (svid == null) {   // ★ 本步新增：fail-close——网关没有身份不出网（生产态此分支不可达：SPIRE 常驻供给）
            return Mono.just(ToolResponse.fail("网关服务身份未签发（先完成 11 篇步骤 1 的登记与签发）", 0));
        }
        long start = System.currentTimeMillis();
        return http.post()
                .uri(endpoint.uri())
                .header("X-Svid", svid.value())   // ★ 本步新增：服务身份断言头——工具端校验的服务对象（生产态=mTLS 握手，§5.2）
                .bodyValue(args)                       // Map 交 Jackson 序列化，零手写 JSON
                .retrieve()
                .bodyToMono(String.class)
                .map(body -> ToolResponse.ok(body, System.currentTimeMillis() - start))
                .onErrorResume(e -> Mono.just(ToolResponse.fail(
                        "工具端点调用失败：" + e.getMessage(), System.currentTimeMillis() - start)));
    }
}
```

`latest` 是新消费点，`WorkloadRegistry` **增量演化**（`issue` 整方法替换 + 类内追加；既有类增量逐处 ★）：

```java
    /** ② 签发 SVID（TTL 默认 60 分钟）。重复签发=轮换——旧 SVID 到期前仍有效（宽限并存，步骤 2 验证）。 */
    public Svid issue(String spiffeId, Long ttlMinutes) {
        if (!registered(spiffeId)) {
            throw new IllegalArgumentException("工作负载未登记，拒绝签发：" + spiffeId);
        }
        long ttl = ttlMinutes == null ? DEFAULT_TTL_MINUTES : ttlMinutes;
        Instant expiresAt = Instant.now().plusSeconds(ttl * 60);
        Svid svid = new Svid(spiffeId + "|" + expiresAt.toEpochMilli(), spiffeId, expiresAt);
        latestSvids.put(spiffeId, svid);   // ★ 本步修改：原为无——轮换=覆盖最近一张（连接层出网取用的就是它）
        log.info("MESH|action=issue|spiffeId={}|expiresAt={}", spiffeId, expiresAt);
        return svid;
    }
```

字段块与追加方法：

```java
    private final Map<String, Instant> registered = new ConcurrentHashMap<>();

    /** ★ 本步新增：各工作负载最近一次签发的 SVID（连接层出网取用；重复签发=轮换覆盖）。 */
    private final Map<String, Svid> latestSvids = new ConcurrentHashMap<>();

    /** ★ 本步新增：最近签发的 SVID（未签发过 → null，调用方 fail-close——见 McpClientConnections.call）。 */
    public Svid latest(String spiffeId) {
        return latestSvids.get(spiffeId);
    }
```

`demo/demo08/toolstub/controller/ToolStubController.java` **整类替换为**（既有类增量：工具端两道校验——身份 + mesh 授权；`ToolStubService` 零改动）：

```java
package demo.demo08.toolstub.controller;

import demo.demo08.gateway.mesh.ServiceAuthzPolicy;
import demo.demo08.gateway.mesh.SpiffeIdentity;
import demo.demo08.gateway.mesh.WorkloadRegistry;
import demo.demo08.toolstub.service.ToolStubService;
import demo.demo08.toolstub.service.ToolStubService.WeatherData;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** 工具桩端点（01 篇替身）。v10 增量：校验调用方服务身份与 mesh 授权——第 2 跳的服务端语义（fail-close）。 */
@RestController
@RequestMapping("/demo08/tools")
public class ToolStubController {

    /** 本桩的工作负载身份（步骤 1 已登记；生产态=SPIRE 为工具进程签发的真实 SVID）。 */
    static final String TOOL_SPIFFE_ID = "spiffe://acme.internal/tool/weather-query";   // ★ 本步新增

    private final ToolStubService stub;
    private final WorkloadRegistry mesh;    // ★ 本步新增：SVID 校验（解析 + 注册表存在 + 未过期）
    private final ServiceAuthzPolicy authz; // ★ 本步新增：服务间最小权限（deny-by-default，步骤 3）

    public ToolStubController(ToolStubService stub, WorkloadRegistry mesh, ServiceAuthzPolicy authz) {   // ★ 本步修改：原为 (ToolStubService) 单参——追加身份域两件
        this.stub = stub;
        this.mesh = mesh;     // ★ 本步新增
        this.authz = authz;   // ★ 本步新增
    }

    @PostMapping("/weather")
    public ResponseEntity<?> weather(@RequestHeader(value = "X-Svid", required = false) String svid,   // ★ 本步修改：原为无身份头——v10 起工具端要求服务身份
                                     @RequestBody Map<String, Object> args) {
        SpiffeIdentity caller = checkCaller(svid);   // ★ 本步新增：身份 + 授权两道校验
        if (caller == null) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(new ToolStubError("服务身份缺失、无效或未获授权"));   // ★ 本步新增：403 错误体（record 序列化，零手写 JSON）
        }
        return ResponseEntity.ok(stub.weather(String.valueOf(args.getOrDefault("city", "未知"))));   // ★ 本步修改：原为直接返回 WeatherData——包一层 ResponseEntity 以兼容 403 分支
    }

    /** 校验调用方：SVID 有效 + mesh 授权放行到本桩。无效返回 null。★ 本步新增：既有类上追加的私有方法 */
    private SpiffeIdentity checkCaller(String svid) {
        if (svid == null) {
            return null;
        }
        WorkloadRegistry.VerifyResult verdict = mesh.verify(svid);
        if (!verdict.valid()) {
            return null;
        }
        SpiffeIdentity caller = SpiffeIdentity.parse(verdict.spiffeId());
        return authz.allow(caller, SpiffeIdentity.parse(TOOL_SPIFFE_ID)) ? caller : null;
    }

    /** ★ 本步新增：403 错误体。 */
    public record ToolStubError(String error) {}
}
```

```mermaid
sequenceDiagram
    participant AG as 业务 Agent（X-Agent-Id）
    participant GW as McpGatewayController（门面链）
    participant CC as McpClientConnections（连接层）
    participant TL as ToolStubController（工具端）

    AG->>GW: POST /demo08/mcp/tools/call
    GW->>GW: 身份闸门 → 目录 → PDP → 守卫（01-08 篇链路零改动）
    GW->>CC: connections.call(toolId, args)
    CC->>CC: 取网关自身 SVID（latest，无则 fail-close）
    CC->>TL: POST /demo08/tools/weather + X-Svid（第 2 跳的学习态断言）
    alt 身份有效且 mesh 授权放行
        TL->>TL: verify（注册表+未过期）→ authz.allow（caller→tool/ 前缀）
        TL-->>CC: 200 天气数据
    else 无头/过期/未登记/越权（任一不满足）
        TL-->>CC: 403 ToolStubError（fail-close）
    end
    CC-->>GW: ToolResponse.ok / fail（折叠语义）
    GW-->>AG: 结果（台账组装照旧）
```

**✅ 立即验证**（正链走门面自动带头；直接裸调被拒；越权身份被拒）：

```bash
GW=http://localhost:8081

# ① 门面正链：连接层自动带网关 SVID → 工具桩校验放行（02-10 篇链路零改动照常工作）
curl -s -X POST "$GW/demo08/mcp/tools/call" -H "Content-Type: application/json" \
  -H "X-Agent-Id: ops-agent" \
  -d '{"sessionId":"v10-mesh","toolId":"weather-query","args":{"city":"上海"}}'
# 预期输出（ToolResponse，body 为天气实体）：
# {"success":true,"body":"{\"city\":\"上海\",\"condition\":\"晴\",\"tempC\":26}","error":null,"durationMs":12}

# ② 裸调工具桩（无 X-Svid）→ 403 fail-close
curl -s -w "\n%{http_code}\n" -X POST "$GW/demo08/tools/weather" -H "Content-Type: application/json" -d '{"city":"北京"}'
# 预期输出：
# {"error":"服务身份缺失、无效或未获授权"}
# 403

# ③ 带沙箱身份裸调（身份有效但 mesh 授权拒绝）→ 403
curl -s -X POST "$GW/demo08/mesh/workloads" -H "Content-Type: application/json" \
  -d '{"spiffeId":"spiffe://acme.internal/secgw/sandbox"}' > /dev/null
SBX=$(curl -s -X POST "$GW/demo08/mesh/svid" -H "Content-Type: application/json" \
  -d '{"spiffeId":"spiffe://acme.internal/secgw/sandbox"}' | sed -E 's/.*"value":"([^"]+)".*/\1/')
curl -s -w "\n%{http_code}\n" -X POST "$GW/demo08/tools/weather" -H "Content-Type: application/json" \
  -H "X-Svid: $SBX" -d '{"city":"北京"}'
# 预期输出：与 ② 相同的 403 + 错误体（deny-by-default，§2.4 两层各自把关）

# ④ 网关身份吊销后再走门面 → 工具端拒认（吊销贯通到第 2 跳）
curl -s -X POST "$GW/demo08/mesh/workloads/revoke" -H "Content-Type: application/json" \
  -d '{"spiffeId":"spiffe://acme.internal/secgw/gateway"}' > /dev/null
curl -s -X POST "$GW/demo08/mcp/tools/call" -H "Content-Type: application/json" \
  -H "X-Agent-Id: ops-agent" -d '{"sessionId":"v10-mesh","toolId":"weather-query","args":{"city":"上海"}}'
# 预期输出（连接层折叠语义，不向调用链抛错）：
# {"success":false,"body":null,"error":"工具端点调用失败：…403 Forbidden…","durationMs":…}
curl -s -X POST "$GW/demo08/mesh/workloads" -H "Content-Type: application/json" \
  -d '{"spiffeId":"spiffe://acme.internal/secgw/gateway"}' > /dev/null   # 重新登记，恢复正链
```

#### 失败排查

①报"网关服务身份未签发" → 步骤 1 的签发没做或重启后内存注册表清零（先登记+签发再调门面）；②走门面也 403 → 工具桩的 `TOOL_SPIFFE_ID` 与步骤 1 登记名不一致（逐字核对 `tool/weather-query`）；④ error 为空 → 失败折叠语义被改（`onErrorResume` 必须保留）。

---

### 步骤 5：指纹锚定值迁移（ADR-328——本篇最重要的存量冲突修复）

**为什么**（先看冲突本体）：v2 的 `ToolFingerprint` 把 `endpointIdentity` 锚定为**服务端证书指纹**（02 篇 pin 时提交的 `SHA256:…` 字符串）。本篇引入 TTL 1h 自动轮换后，**证书指纹每小时都在变**——漂移检测（ADR-307"漂移即冻结"）会把全部工具每小时冻结进 REVIEW，准入流水线直接瘫痪。**修正（ADR-328）**：`endpointIdentity` 的语义从"证书指纹"迁移为"**SPIFFE ID**"（工作负载身份，轮换/重建都稳定不变）；证书指纹降级为可选观测项，不再参与漂移判定。三处落地：①`pin` 追加身份语义校验（新登记禁用旧语义——**身份语义不允许双轨并存**，否则比对基线不可信）；②漂移检测的"当前值"改从 mesh **绑定表**实时采集（学习态等价于生产态"从工具端实时取 SAN URI"——轮换不改变绑定，换工作负载才改变）；③存量迁移 = **重走 02 篇准入流水线**（不是旁路改库——迁移也是一次准入，教学上让你再跑一遍流水线，顺便验证步骤 4 起的工具端身份贯通）。

`demo/demo08/gateway/mesh/WorkloadRegistry.java` **类内追加**（绑定表：toolId → 当前服务它的工作负载身份）：

```java
    /** ★ 本步新增：工具端点绑定表（toolId → 当前真实服务它的工作负载 SPIFFE ID）。
     *  学习态=演练端点维护；生产态=SPIRE 注册表按节点实时映射（§5.3）。 */
    private final Map<String, String> toolBindings = new ConcurrentHashMap<>();

    /** ★ 本步新增：绑定/换绑（换绑="这个工具换了一个工作负载来服务"——漂移检测的 identityDrift 信号源）。 */
    public String bind(String toolId, String spiffeId) {
        SpiffeIdentity.parse(spiffeId);   // 入口先 parse（与 register 同口径）
        String old = toolBindings.put(toolId, spiffeId);
        log.info("MESH|action=bind|tool={}|spiffeId={}|previous={}", toolId, spiffeId, old);
        return old;
    }

    /** ★ 本步新增：查绑定（未绑定 → null，漂移检测回退旧行为）。 */
    public String binding(String toolId) {
        return toolBindings.get(toolId);
    }
```

`demo/demo08/gateway/controller/MeshController.java` **类内追加**：

```java
    /** ⑤ 绑定端点（工具端点 ↔ 工作负载身份的实时映射）。★ 本步新增：既有类上追加的端点 */
    @PostMapping("/bindings")
    public BindResult bind(@RequestBody BindRequest req) {
        String previous = mesh.bind(req.toolId(), req.spiffeId());
        return new BindResult(req.toolId(), req.spiffeId(), previous);
    }

    /** ★ 本步新增。 */
    public record BindRequest(String toolId, String spiffeId) {}

    /** ★ 本步新增。 */
    public record BindResult(String toolId, String spiffeId, String previous) {}
```

`demo/demo08/gateway/service/AdmissionService.java` **增量演化**（构造器块整块替换 + `pin` 整方法替换 + `detectDrift` 整方法替换；既有类增量逐处 ★；`submit/screen/approve/freeze/goLive` 等其余方法保持 02/04/07/10 篇终态逐字不变）：

构造器块**整块替换为**：

```java
    private final DescriptionPoisoningScreen poisoningScreen;
    private final EndpointRegistry endpointRegistry;
    private final WorkloadRegistry mesh;   // ★ 本步新增：绑定表——漂移检测实时身份的来源（mesh/ 服务身份域）

    public AdmissionService(DescriptionPoisoningScreen poisoningScreen,
                            EndpointRegistry endpointRegistry,
                            WorkloadRegistry mesh) {   // ★ 本步修改：原为 (DescriptionPoisoningScreen, EndpointRegistry) 双参（02 篇步骤 5 终态）——追加服务身份域
        this.poisoningScreen = poisoningScreen;
        this.endpointRegistry = endpointRegistry;
        this.mesh = mesh;   // ★ 本步新增
    }
```

（import 补 `demo.demo08.gateway.mesh.WorkloadRegistry`。）

`pin` 方法**整方法替换为**：

```java
    /** ④ 指纹固定：捕获复合指纹并写端点身份（状态闸门：只有 APPROVED 能 pin）。
     *  ★ 本步修改：追加 SPIFFE 身份语义校验——v10 起 endpointIdentity 必须是 SPIFFE ID
     *  （ADR-328：证书指纹随轮换每小时漂移，身份语义不允许双轨并存；存量迁移见本步骤验证③）。 */
    public ToolFingerprint pin(String toolId, String endpointIdentity) {
        if (endpointIdentity == null || !endpointIdentity.startsWith("spiffe://")) {   // ★ 本步新增：旧语义（SHA256:… 证书指纹）在此停用
            throw new IllegalArgumentException(
                    "endpointIdentity 必须是 SPIFFE ID（spiffe://域/类型/名字），证书指纹语义已停用（ADR-328）");
        }
        ToolRegistration reg = mustFind(toolId);
        if (reg.status() != ToolRegistration.Status.APPROVED) {
            throw new IllegalStateException("工具不在 APPROVED 状态，禁止固定指纹: " + toolId
                    + "（当前 " + reg.status() + "）");
        }
        ToolFingerprint fp = ToolFingerprint.capture(reg, endpointIdentity);
        pinnedFingerprints.put(toolId, fp);
        registrations.put(toolId, reg.withEndpointIdentity(endpointIdentity)
                .withStatus(ToolRegistration.Status.PINNED));
        log.info("ADMISSION|action=pin|tool={}|schemaHash={}|descriptionHash={}|identity={}",
                toolId, fp.schemaHash(), fp.descriptionHash(), endpointIdentity);
        return fp;
    }
```

`detectDrift` 方法**整方法替换为**：

```java
    /** ⑥ 漂移检测：全部基准指纹重算当前指纹并比对，漂移即冻结回 REVIEW（ADR-307 fail-close）。
     *  ★ 本步修改：端点身份的"当前值"改从 mesh 绑定表实时采集（原为 e.getValue().endpointIdentity()
     *  原样回捕——学习态恒等、identity 维度形同虚设）——轮换（同身份重签）不再误报，
     *  换工作负载（绑定的 SPIFFE ID 变了）仍即时冻结（ADR-328）；未绑定工具回退旧行为。 */
    public List<ToolFingerprint.FingerprintDrift> detectDrift() {
        List<ToolFingerprint.FingerprintDrift> drifts = new ArrayList<>();
        for (Map.Entry<String, ToolFingerprint> e : pinnedFingerprints.entrySet()) {
            ToolRegistration reg = registrations.get(e.getKey());
            if (reg == null) {
                continue;   // 登记被删（学习态不发生）：跳过
            }
            String liveIdentity = mesh.binding(e.getKey());   // ★ 本步新增：实时身份（生产态=工具端 SAN URI，§5.3）
            String currentIdentity = liveIdentity != null ? liveIdentity : e.getValue().endpointIdentity();   // ★ 本步修改：原为恒用 pinned 的 identity——现优先取绑定表实时值
            ToolFingerprint current = ToolFingerprint.capture(reg, currentIdentity);
            ToolFingerprint.FingerprintDrift drift = e.getValue().diff(current);
            if (drift != null) {
                registrations.put(e.getKey(), reg.withStatus(ToolRegistration.Status.REVIEW));
                log.warn("ADMISSION|action=drift|tool={}|schemaDrifted={}|descriptionDrifted={}|identityDrifted={}|frozen=REVIEW",
                        drift.toolId(), drift.schemaDrifted(), drift.descriptionDrifted(), drift.identityDrifted());
                drifts.add(drift);
            }
        }
        return drifts;
    }
```

（`ToolFingerprint` 本身**零改动**——`capture`/`diff` 签名不变，变的只是喂给它的身份语义。这正是"锚定值选稳定投影"的最小改动面：02 篇的指纹机制原样保留，v10 只换了锚定值的来源。）

**✅ 立即验证**（新语义闸门 → 存量迁移走流水线 → 轮换不误报 → 换工作负载仍冻结，四段）：

```bash
GW=http://localhost:8081

# ① 新语义闸门：旧证书指纹语义被 pin 拒绝（ADR-328 迁移期纪律）
curl -s -w "\n%{http_code}\n" -X POST "$GW/demo08/admission/tools/weather-query/pin" \
  -H "Content-Type: application/json" -d '{"endpointIdentity":"SHA256:da22"}'
# 预期输出（400，错误信息点明 ADR-328）：
# {"error":"endpointIdentity 必须是 SPIFFE ID（spiffe://域/类型/名字），证书指纹语义已停用（ADR-328）"}
# 400

# ② 绑定：weather-query ↔ tool/weather-query（工具端身份的实时映射）
curl -s -X POST "$GW/demo08/mesh/bindings" -H "Content-Type: application/json" \
  -d '{"toolId":"weather-query","spiffeId":"spiffe://acme.internal/tool/weather-query"}'
# 预期输出（previous 为本次迁移前的绑定，首次为 null）：
# {"toolId":"weather-query","spiffeId":"spiffe://acme.internal/tool/weather-query","previous":null}

# ③ 存量迁移 = 重走 02 篇准入流水线（submit 覆盖 → screen → approve → pin(SPIFFE) → goLive）
curl -s -X POST "$GW/demo08/admission/tools" -H "Content-Type: application/json" \
  -d '{"toolId":"weather-query","displayName":"天气查询","description":"查询城市实时天气","parameterSchema":"{\"type\":\"object\",\"properties\":{\"city\":{\"type\":\"string\"}}}","sourceType":"INTERNAL","maintainer":"平台组","license":"内部"}' > /dev/null
curl -s -X POST "$GW/demo08/admission/tools/weather-query/screen" > /dev/null
curl -s -X POST "$GW/demo08/admission/tools/weather-query/approve" -H "Content-Type: application/json" \
  -d '{"rating":"B"}' > /dev/null
curl -s -X POST "$GW/demo08/admission/tools/weather-query/pin" -H "Content-Type: application/json" \
  -d '{"endpointIdentity":"spiffe://acme.internal/tool/weather-query"}'
# 预期输出（schemaHash/descriptionHash 为确定性哈希，与 02 篇同输入同值）：
# {"toolId":"weather-query","schemaHash":"a3f…","descriptionHash":"b7c…","endpointIdentity":"spiffe://acme.internal/tool/weather-query","capturedAt":"2026-09-11T09:10:00.123Z"}
curl -s -X POST "$GW/demo08/admission/tools/weather-query/goLive" -H "Content-Type: application/json" \
  -d '{"uri":"http://localhost:8081/demo08/tools/weather"}' > /dev/null
grep "ADMISSION|action=pin" 日志文件 | tail -1
# 预期：ADMISSION|action=pin|tool=weather-query|…|identity=spiffe://acme.internal/tool/weather-query

# ④ 轮换不误报：给工具端重签一张 SVID（同身份轮换——生产态每小时都在发生的事）→ 漂移检测应安静
curl -s -X POST "$GW/demo08/mesh/svid" -H "Content-Type: application/json" \
  -d '{"spiffeId":"spiffe://acme.internal/tool/weather-query"}' > /dev/null
curl -s -X POST "$GW/demo08/admission/drift-check"
# 预期输出：[]（空数组——证书换了、身份没换，ADR-328 修正生效）

# ⑤ 换工作负载仍冻结：把绑定换到另一个 SPIFFE ID（模拟"工具端换了一个工作负载"）→ 即时冻结
curl -s -X POST "$GW/demo08/admission/tools/weather-query/screen" > /dev/null   # 先确保流程材料在位（LIVE 态下演练）
curl -s -X POST "$GW/demo08/mesh/bindings" -H "Content-Type: application/json" \
  -d '{"toolId":"weather-query","spiffeId":"spiffe://acme.internal/tool/weather-query-v2"}' > /dev/null
curl -s -X POST "$GW/demo08/admission/drift-check"
# 预期输出（identityDrifted=true，冻结 REVIEW——fail-close 语义与 02 篇一致）：
# [{"toolId":"weather-query","schemaDrifted":false,"descriptionDrifted":false,"identityDrifted":true,"detectedAt":"2026-09-11T09:12:00.456Z"}]
grep "ADMISSION|action=drift" 日志文件 | tail -1
# 预期：ADMISSION|action=drift|tool=weather-query|schemaDrifted=false|descriptionDrifted=false|identityDrifted=true|frozen=REVIEW
```

#### 失败排查

①旧语义没被拒 → `pin` 整方法替换漏了 startsWith 校验段；④仍报 identityDrifted → `detectDrift` 没换到绑定表采集（还在回捕 pinned identity）或绑定没写进去（grep `MESH|action=bind`）；⑤冻结后 goLive 拒绝 → 预期行为（PINNED 闸门，02 篇 fail-close 闭环）——恢复走一遍 ③ 的流水线（记得先把绑定换回 `spiffe://…/tool/weather-query`）。

> **迁移期处理（ADR-328 纪律）**：登记库里存量的证书指纹值，按工具逐个换捕 SPIFFE ID 并重走一次 pin（③ 的流水线）；未迁移的工具维持旧语义直到迁移完成——但**新登记一律 SPIFFE 语义**（① 的闸门），身份语义不允许双轨并存，否则漂移检测的比对基线不可信。

---

### 步骤 6：v10 全链回归（可重复矩阵 + 人工核对清单）

**✅ 验收矩阵**（重启应用后按下表重跑；重启后内存注册表清零——**先做前置**：步骤 1 的两组登记+签发、步骤 5 的绑定与流水线）：

| # | 操作 | 预期（PASS 判据） |
|---|------|------------------|
| 1 | 登记并签发网关与工具身份，走门面正链（步骤 4 ①） | 200 正常返回；`MESH\|action=issue` 日志可查（一负载一身份，验收 1/2） |
| 2 | 裸调工具桩（无头）/ 带沙箱身份（越权）（步骤 4 ②③） | 双双 403 + 错误体（最小权限，验收 5） |
| 3 | 轮换并存（步骤 2 ①） | 新旧 SVID 均 `valid`（轮换自动化，验收 2） |
| 4 | 吊销网关身份后走门面（步骤 4 ④） | ≤TTL 内拒认，连接层折叠不抛错（吊销时效，验收 3） |
| 5 | drift-check（步骤 5 ④⑤） | 轮换不误报（空数组）；换工作负载即时冻结（identityDrifted=true）（冲突修复，验收 6） |
| 6 | 两 Agent（ops/data）各走一轮门面 | 台账 `agentId` 可区分；第 2 跳身份恒为网关自身 SPIFFE ID（第 1 跳 Agent 身份与第 2 跳服务身份分域，验收 1） |

**人工核对清单**（静态纪律，grep 复核）：

- [ ] 全篇无 JUnit/Mockito/mvn test（验证只走 curl / `grep MESH\|ADMISSION` 日志 / 状态码三出口）
- [ ] 全篇零 ThreadLocal、零 EventLoop 上的 block（`McpClientConnections.call` 保持全响应式；`HttpClient.create()` 只配 TLS 上下文不阻塞）
- [ ] ★ 标注复核：三处既有类增量（`McpClientConnections` 整类替换 / `ToolStubController` 整类替换 / `AdmissionService` 构造器+`pin`+`detectDrift` 整方法替换）的方法体内语义改行逐处标注；mesh/ 四件与 `MeshController` 骨架为绿地类整体免标（`grep -n "★ 本步"` 全文可数）
- [ ] `grep "com.group\|secgw yaml\|8443"` 零命中（mTLS 真实配置只在 §5 生产态小节）
- [ ] `python3 scripts/check-mermaid-audit.py --dir docs/项目/08-Agent供应链安全网关` 0 发现

#### 失败排查

矩阵 #1 失败先查前置（登记/签发是否重做——内存注册表重启清零）；#4 吊销不生效 → verify 走了缓存（本实现每次实时查表，若自加缓存即破坏吊销时效语义）。

## 5. 生产态升级（学习态降级点的完整出口）

### 5.1 服务端（网关自身）：从 want 到 need

v1 学习态用 `X-Agent-Id` 可信头（00 篇 §3.1 等价物）；身份体系就位后，生产态收紧为 **need**——没有有效 SVID 的连接直接在 TLS 握手层拒绝：

```yaml
server:
  port: 8443
  ssl:
    enabled: true
    client-auth: need                     # v10：从 want 收紧——无客户端证书直接握手失败
    key-store: ${GATEWAY_KEYSTORE:classpath:gateway.p12}
    key-store-password: ${GATEWAY_KEYSTORE_PASSWORD}
    key-alias: gateway
    trust-store: ${GATEWAY_TRUSTSTORE:classpath:spire-bundle.p12}  # SPIRE 根 Bundle
```

> SPIRE 的根（bundle）会定期轮换；生产实现应由 SPIRE Agent 通过 Workload API 持续刷新 truststore 与服务端证书（§5.3），上面的静态文件写法是单机演示形态。学习态断言头的"可信"前提（01 篇：egress 阻断直连 + 终结层注入）在生产态由本配置兑现——业务 Agent 无法伪造 TLS 层身份。

### 5.2 客户端（网关→工具）：mTLS 的 WebClient（API 已 javap 实证）

学习态 `McpClientConnections` 的出网断言头，生产态整体替换为双向认证 WebClient。以下 API 全部经本地 jar `javap` 实证：`reactor-netty-http 1.2.18` 的 `HttpClient.secure(Consumer<? super SslProvider$SslContextSpec>)`、`reactor-netty-core 1.2.18` 的 `SslProvider$SslContextSpec.sslContext(SslContext)`、`netty-handler 4.1.135.Final` 的 `SslContextBuilder.forClient().keyManager(PrivateKey, X509Certificate...).trustManager(X509Certificate...)`、`spring-web 7.0.8` 的 `new ReactorClientHttpConnector(HttpClient)`（**需引入依赖后实证**的 SVID 拉取见 §5.3；本类 API 本身真实）。

```java
// 概念代码（SVID 供给缝留待 §5.3 接线；TLS 构造段为已实证 API）
package demo.demo08.gateway.mcp;

import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.netty.http.client.HttpClient;

import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.util.List;

/**
 * 网关出站 mTLS 工厂（v10 生产态）——网关作为客户端访问工具端时的双向认证。
 * 身份来源：SPIRE Workload API 拉取本工作负载的 X.509-SVID（PrivateKey + 证书链，§5.3）。
 * 轮换处理：证书内容可变（TTL 1h），工厂按"指纹比对 + 原子替换引用"按需重建，读侧无锁。
 */
@Component
public class MtlsWebClientFactory {

    private volatile WebClient cached;
    private volatile String cachedSvidFingerprint = "";

    public WebClient mtlsClient(String baseUrl, PrivateKey privateKey,
                                List<X509Certificate> svidChain,         // 工作负载证书链
                                List<X509Certificate> trustBundle) {     // SPIRE 根 bundle
        String fp = String.valueOf(svidChain.get(0).hashCode());
        WebClient existing = cached;
        if (existing != null && fp.equals(cachedSvidFingerprint)) {
            return existing;   // SVID 未轮换，复用
        }
        try {
            SslContext sslContext = SslContextBuilder.forClient()
                    .keyManager(privateKey, svidChain.toArray(X509Certificate[]::new))
                    .trustManager(trustBundle.toArray(X509Certificate[]::new))
                    .build();
            HttpClient httpClient = HttpClient.create()
                    .secure(spec -> spec.sslContext(sslContext));   // 只配置 TLS 上下文，不阻塞（EventLoop 安全）
            WebClient client = WebClient.builder()
                    .baseUrl(baseUrl)
                    .clientConnector(new ReactorClientHttpConnector(httpClient))
                    .build();
            this.cached = client;
            this.cachedSvidFingerprint = fp;
            return client;
        } catch (Exception e) {
            throw new IllegalStateException("mTLS client init failed", e);
        }
    }
}
```

> 校验侧语义与学习态逐字对应：TLS 层校验工具端证书的 SAN URI（=学习态 `WorkloadRegistry.verify` 的"注册表存在"）、SPIRE 根签名链（=未过期与信任）、随后 `ServiceAuthzPolicy` 在连接层照常评估（代码不变）。

### 5.3 SPIRE Workload API 接线（需引入依赖后实证）

`org.spiffe:java-spiffe-core`（坐标真实、本地未下载——**需引入依赖后实证**）提供 Workload API 客户端：拉取本工作负载的 X.509-SVID（`PrivateKey` + 证书链）并自带**流式更新回调**（轮换推送）。接线点：①§5.2 工厂的 SVID 供给（替换轮询式指纹比对为回调驱动重建）；②`WorkloadRegistry` 的注册表与绑定表换 SPIRE Server 的注册表 API（学习态 `register/bind` 演练端点退役为运维脚本）；③`detectDrift` 的 `liveIdentity` 改从工具端证书 SAN URI 实时解析（学习态绑定表的语义上界）。迁移清单：`mesh/` 三件判定逻辑零改动，只换"注册表/签发/绑定"三个供给源的实现。

### 5.4 学习态 → 生产态迁移清单

| # | 动作 | 说明 |
|---|------|------|
| 1 | 断言头 → mTLS 握手 | `X-Svid` 头退役；§5.1 服务端 need + §5.2 客户端双向认证（判定语义不变，校验下沉 TLS 层） |
| 2 | SVID 断言令牌 → X.509-SVID | `WorkloadRegistry.Svid` 的"spiffeId\|到期"字符串换证书链（SAN URI 携带 SPIFFE ID）；`parse`/`verify` 的判定分支一一对应 |
| 3 | 内存注册表 → SPIRE 注册表 | `register/revoke/verify` 换 SPIRE API（吊销=删条目语义不变，ADR-327） |
| 4 | 内置策略 → 配置下发 | `ServiceAuthzPolicy.rules` 装载处换配置中心整体下发（06 篇 `replaceAll` 同构缝） |
| 5 | 验证断言原样适用 | 步骤 2-5 的"轮换并存/吊销拒认/越权 403/轮换不误报"在生产态一模一样，只是校验点从应用层下沉到 TLS/注册表层 |

## 6. 量化验收（v10 收口）

| # | 目标 | 验收标准 | 结果 |
|---|------|---------|------|
| 1 | 身份独立 | 全部工作负载（网关/工具端/沙箱）一负载一 SPIFFE ID，共享身份数 = 0；第 1 跳 Agent 身份与第 2 跳服务身份分域可审计 | ✅ 步骤 6 矩阵 #1/#6 |
| 2 | 轮换自动化 | 证书人手操作次数 = 0（学习态=重签即轮换）；轮换演练期间调用成功率 ≥ 99.99%（宽限并存） | ✅ 步骤 2 ① / 步骤 5 ④ |
| 3 | 吊销时效 | 失陷工作负载的身份在 TTL（默认 1h、紧急可缩到分钟级）内全网失效 | ✅ 步骤 4 ④ / 步骤 2 ② |
| 4 | 全链覆盖 | Agent→网关（X-Agent-Id + 白名单）、网关→工具（X-Svid → 生产态 mTLS）100% 带身份（抓包/403 验证无匿名跳） | ✅ 步骤 6 矩阵 #2 |
| 5 | 最小权限 | 服务策略默认拒绝；越权访问尝试 100% 拒绝（403）并留 `MESH\|action=authz` 日志 | ✅ 步骤 3 四象限 |
| 6 | 冲突修复 | 证书轮换不再触发指纹漂移误报；换工作负载仍即时冻结 | ✅ 步骤 5 ④⑤（ADR-328） |

### 6.1 本节核对（验收对照）

| # | 核对项 | 判据 |
|---|------|------|
| 1 | 验收 1"共享身份数=0"由步骤 6 矩阵支撑 | 一负载一 SPIFFE ID + 两跳身份分域 |
| 2 | 验收 3 的吊销时效与步骤 2 机制同源 | 删条目 + 等 TTL（ADR-327），verify 实时查表 |
| 3 | 验收 6 与步骤 5 断言 ④⑤ 直接对应 | 轮换不误报、换工作负载即冻结 |

## 7. 本迭代的 ADR

| # | 决策 | 理由 |
|---|------|------|
| ADR-326 | 服务身份用 SPIFFE/SVID（一工作负载一身份），弃共享长证书 | 共享证书让审计不可区分调用者；长证书把泄露窗口放大到年（步骤 1 `SpiffeIdentity`/`WorkloadRegistry`） |
| ADR-327 | 吊销语义 = 短 TTL + 注册表删除，不建 CRL/OCSP | 分发点本身是攻击面与故障点；把吊销转化为时间问题，基础设施零新增（步骤 2 `revoke`/`verify`） |
| ADR-328 | 指纹 endpointIdentity 从证书指纹迁移到 SPIFFE ID | 轮换机制与锚定值冲突（每小时误报冻结）；身份才是"换工作负载"的正确信号（步骤 5 三处落地） |

### 7.1 本节核对（ADR）

| # | 核对项 | 判据 |
|---|------|------|
| 1 | ADR-326 有正文支撑 | §2.2 SPIFFE 一负载一身份 vs 共享长证书（步骤 1） |
| 2 | ADR-327 的"短 TTL 即吊销"有代码/机制 | 步骤 2 `revoke`/`verify` 与轮换并存验证 |
| 3 | ADR-328 的"锚定值迁移"有落地 | 步骤 5 的 pin 校验/绑定表采集/流水线迁移三处 |
| 4 | 编号 ADR-326~328 与 [13-ADR架构决策记录] 总账一致 | 总账 v10 行恰为三条（326/327/328），本篇无新增编号 |

## 8. v10 的痛点（驱动下一迭代）

身份与代码的供应链都上了锁，但**AI 特有的三类原料**还裸奔：模型文件（从模型仓库下载的权重，无来源校验——上周数据团队换了份"同参数量"的微调模型，没人说得清它是从哪来的）；RAG 数据集（语料库里被人塞了几篇"诱导泄露上下文"的文档，v5 只能拦结果拦不了源头）；Prompt 模板（内部 Git 仓库里的 system prompt 被人改了一行，没有评审也没有感知）。**模型、数据、Prompt 也是供应链的一部分，而且是更容易被忽视的一段。**

### 8.1 本节核对（痛点衔接）

| # | 核对项 | 判据 |
|---|------|------|
| 1 | 遗留痛点引出下一篇 | "模型/数据/Prompt 裸奔"正是 [12-AI供应链投毒检测] 的三类投毒面（ADR-329 入场同构已预留） |
| 2 | 总结覆盖本迭代能力 | "SPIFFE 身份 + 全链身份断言 + 短 TTL 轮换/吊销 + 最小权限 + 指纹迁移"与 §2/§4 各步对应 |

→ [12-AI供应链投毒检测.md](12-AI供应链投毒检测.md)
