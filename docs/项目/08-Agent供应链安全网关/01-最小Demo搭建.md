# 项目 08：Agent 供应链安全网关 — 01-最小 Demo 搭建

> **定位**：代理模式网关起步——统一入口、Agent 身份识别、全量调用审计。本篇只做"收口"，安全能力从迭代二开始逐层叠加。**本篇是全项目「学习态」的动手锚点：一个包 `demo.demo08`、单应用、端口 8081、单 profile `demo08`**（与 [00-需求分析与架构设计 §5] 一致）。学习态无 SSL/mTLS：Agent 身份用「`X-Agent-Id` 可信头 + 白名单」承载，审计用「内存台账 + 结构化日志行」承载——mTLS、R2DBC 落库、egress 网络强制全部降为 §5「生产态升级」讲解。
>
> **本篇组织 = 步骤流**：6 个步骤，每步一小段代码（每块 ≤50 行）+ `✅ 立即验证`（完整 curl + 预期输出 + 一行失败排查）。**抄完一步、跑一步、看到效果，再进下一步**，所有类只在被使用的步骤出现（前置：00 篇 §5.1/§5.2 的 pom 与启动类、§5.4 的领域模型五件已就位）。
>
> 「遇到阻塞？→ [教程 04-企业级架构主干/01-微服务拆分与Agent部署 §LLM 网关]、[教程 04-企业级架构主干/03-工具执行可观测与审计]；想深入？→ [附录 08-Agent安全深度 全部]」

---

## 1. 为什么 v1 是"代理网关"

### 1.1 四问（首迭代豁免）

| 问 | 答 |
|----|----|
| **新增了什么需求** | ① 所有工具调用走网关代理（收口） ② 每个调用方有 Agent 身份（不是匿名流量） ③ 每次调用落审计（含拒绝、失败与取消） |
| **影响了哪些模块** | 全新代码库（领域模型五件由 00 篇 §5.4 给出）；本篇新建 `toolstub/`（工具桩）与 `gateway/`（网关模块） |
| **架构如何演进** | 从"业务 Agent 直连工具"→「**代理模式网关**」：Agent → 网关 → 工具的固定一跳，流量先收口再谈安全 |
| **上一版痛点是什么** | **首迭代豁免**——驱动力是现状：47 个工具直连、12 个来源不明、无身份、无审计，安全事故无法追溯 |

**与 LLM 网关的区别**（避免混淆）：LLM 网关代理的是 Agent→模型的推理流量；本项目代理的是 Agent→工具的执行流量。两跳分开是安全模型的要求——工具执行有副作用，风险等级完全不同。

### 1.2 本篇的两条约定（贯穿全部 15 篇）

1. **网关是唯一入口**：业务 Agent 只准调 `/demo08/tool/invoke`（学习态"只准"是纪律，生产态由 egress 网络策略物理强制，见 §5.3）；查无此工具、身份不合法都不抛 500，而是返回结构化 `ToolResponse.fail`——调用方永远拿到可程序化处理的结果，而非静默失败。
2. **检测能力不塞进 Controller**：Controller 永远是最薄壳；身份、审计、透传各自是一个 service 类。后续迭代新增检测层（准入/行为/注入/策略）时，在"Controller 调 service 的链条"上插拔，而不是往 Controller 里堆 if。

## 2. 最小 Demo 边界

三件事：① 收口——所有工具调用走网关代理；② 身份——每个调用方有 Agent 身份；③ 审计——每次调用落台账。**不做**签名、不做检测、不做策略——先让"流量经过网关"这个物理事实成立。

v1 完整数据流（先看懂再动手；注意审计埋点位置——STARTED 在透传**之前**落，所以失败也留痕）：

```mermaid
sequenceDiagram
    autonumber
    participant A as 业务 Agent
    participant G as ToolGatewayController
    participant W as AgentWhitelist
    participant S as AuditSink
    participant F as ToolForwardService
    participant T as 工具端点（学习态=工具桩）

    A->>G: POST /demo08/tool/invoke（头 X-Agent-Id，体 sessionId/toolId/args）
    G->>W: resolve(agentId)
    alt 白名单未命中（匿名/未登记）
        W-->>G: empty
        G->>S: emit(DENIED)
        G-->>A: 403 + ToolResponse.fail
    else 白名单命中
        W-->>G: AgentPrincipal
        G->>S: emit(STARTED)
        G->>F: forward(ctx)
        F->>T: POST 工具端点（args 原样透传）
        T-->>F: 工具返回内容
        F-->>G: ToolResponse（成功/失败同构）
        G->>S: emit(COMPLETED 或 FAILED)
        G-->>A: 200 + ToolResponse
    end
```

## 3. 本篇结束你会建成的结构总览（代码按步骤逐步出现，不要提前抄）

```
demo.demo08
├── ApplicationDemo08.java              # 00 篇 §5.2 已建：启动类放包根，组件扫描覆盖全部子包
├── gateway/                            # 网关主体（tool-sec-gateway 学习态）：v1 的收口/身份/审计全住这里；后续迭代按语义域渐进长出（00·§3.1 终态树）
│   ├── controller/                     # 第一层：网关对外端点薄壳（只收参调 service，零业务逻辑）
│   │   ├── ToolGatewayController.java  # 步骤 3 骨架（身份闸门）→ 4 拒绝留痕 → 5 透传闭环（整类替换，改动点见 ★ 标注）
│   │   └── AuditController.java        # 步骤 4：/demo08/audit/events 台账查询出口（验证三出口之一）
│   ├── service/                        # 第一层：编排主类（只放 *Service 结尾类）
│   │   └── ToolForwardService.java     # 步骤 5：透传（网关身份调工具，失败折叠 ToolResponse.fail）
│   ├── identity/                       # 第二层·身份域：Agent 身份的载体与解析
│   │   ├── AgentPrincipal.java         # 00·§5.4 已建：身份模型（生产态由 mTLS CN 解析消费）
│   │   └── AgentWhitelist.java         # 步骤 3：可信头白名单（生产态由 mTLS 证书解析替换，判定逻辑不变）
│   ├── contract/                       # 第二层·调用契约域：贯穿全部检测层的标准输入/输出
│   │   ├── ToolCallContext.java        # 00·§5.4 已建：一次工具调用的上下文
│   │   └── ToolResponse.java           # 00·§5.4 已建：网关统一响应（成功失败同构）
│   ├── audit/                          # 第二层·审计域：事件模型 + 台账
│   │   ├── AuditEvent.java             # 00·§5.4 已建：审计事件（Outcome 七态全字段）
│   │   ├── AuditEvents.java            # 00·§5.4 已建：事件构造助手
│   │   └── AuditSink.java              # 步骤 4：内存台账 + AUDIT 结构化日志行（生产态 R2DBC 落库）
│   └── registry/                       # 第一层：*Registry 固定后缀（端点登记表）
│       └── EndpointRegistry.java       # 步骤 5：toolId→端点 URL 手工静态登记（v2 起由准入流程产出，表结构不变）
└── toolstub/                           # 替身工具服务：扮演"网关对面的工具端点"（学习态独立端点）
    ├── controller/                     # 第一层：工具桩端点（形态与真实工具服务一致，只收 POST）
    │   └── ToolStubController.java     # 步骤 2：/demo08/tools/weather
    └── service/                        # 第一层：示意数据业务
        └── ToolStubService.java        # 步骤 2：天气示意数据（真实实现=调用天气供应商 API）
```

## 4. 步骤流（抄一步、跑一步）

### 步骤 1：应用骨架跑起来

**为什么**：`application.yaml` 只放全局骨架（`.env` 导入 + profile 激活），业务配置放 `application-demo08.yaml`——**profile 名必须与配置文件名逐字一致**，否则配置整份不生效。学习态无 SSL、无数据源：端口 8081 明文 HTTP；密钥类变量走 `.env`（`OPENAI_API_KEY` 到 v5 模型检测才消费，v1 不设也能启动——pom 起步版未引入 AI starter，该配置块暂不绑定任何 Bean）。pom 与启动类 `ApplicationDemo08` 已在 00 篇 §5.1/§5.2 建好，本步不重复。

`src/main/resources/application.yaml`（全局骨架，全项目统一）：

```yaml
spring:
  config:
    import: optional:file:.env[.properties]
  profiles:
    active: demo08
```

`src/main/resources/application-demo08.yaml`（业务配置基线 = 00 篇 §5.3 全文收纳）：

```yaml
server:
  port: 8081

spring:
  application:
    name: demo08
  ai:
    openai:
      base-url: ${OPENAI_BASE_URL:https://api.deepseek.com}
      api-key: ${OPENAI_API_KEY}      # v5 起模型检测用；v1-v4 无需 Key 也能启动

management:
  endpoints:
    web:
      exposure:
        include: health,metrics
```

> **约定**：后续迭代（03 MCP/OAuth、06 零信任策略、08 降级矩阵）的配置增量一律**追加写入 `application-demo08.yaml`**，不再新建配置文件。

**✅ 立即验证**：

```bash
mvn spring-boot:run
```

预期启动日志（端口 8081 而非默认 8080，说明 profile 生效）：

```
Started ApplicationDemo08 in 2.1 seconds
Netty started on port 8081
```

另开终端打健康端点（验证三出口之三：actuator）：

```bash
curl http://localhost:8081/actuator/health
# 预期输出：
# {"status":"UP"}
```

#### 失败排查

端口还是 8080 → profile 没生效，检查 `active: demo08` 与文件名 `application-demo08.yaml` 是否逐字一致；启动报找不到主类 → 00 篇 §5.1/§5.2 的 pom 与 `ApplicationDemo08` 未抄。

---

### 步骤 2：内置工具桩（模拟"外部工具端点"）

**为什么**：网关的职责是"把调用转发到工具端点"，但学习态没有真实的内部工具服务/MCP Server 可打——需要一个**工具桩**扮演"网关对面的那个工具"，它就是 00 篇业务场景里 `tools.internal` 那类端点的替身。此刻先不建它，步骤 5 的透传就没有可用的转发目标，所以它在网关之前出现。学习态桩的 URI 指向 `http://localhost:8081/demo08/tools/weather`（单进程自调用，与真实微服务唯一区别是部署形态）；生产态把登记 URI 换成真实工具 URL 即可，网关代码零改动。桩本身是独立端点，本步直接 curl 验证，不等网关建好。入参用 `Map` 承接，是因为步骤 5 起网关会把 `args` **原样透传**——桩收到什么形态，真实工具就收到什么形态。

`demo/demo08/toolstub/service/ToolStubService.java`（示意数据业务放 service；真实实现=调用天气供应商 API）：

```java
package demo.demo08.toolstub.service;

import org.springframework.stereotype.Service;

/** 工具桩业务：返回示意数据（真实实现=调用天气供应商 API / 真实数据源）。 */
@Service
public class ToolStubService {

    /** 天气查询结果实体（record 交 Jackson 序列化，禁止手写 JSON 字符串）。 */
    public record WeatherData(String city, String condition, int tempC) {}

    public WeatherData weather(String city) {
        return new WeatherData(city, "晴", 26);
    }
}
```

`demo/demo08/toolstub/controller/ToolStubController.java`（薄壳：收参转发，业务在 service）：

```java
package demo.demo08.toolstub.controller;

import demo.demo08.toolstub.service.ToolStubService;
import demo.demo08.toolstub.service.ToolStubService.WeatherData;

import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** 工具桩端点：形态与真实工具服务一致（收 JSON 参数、回 JSON 结果，只收 POST）。 */
@RestController
@RequestMapping("/demo08/tools")
public class ToolStubController {

    private final ToolStubService stub;

    public ToolStubController(ToolStubService stub) {
        this.stub = stub;
    }

    @PostMapping("/weather")
    public WeatherData weather(@RequestBody Map<String, Object> args) {
        return stub.weather(String.valueOf(args.getOrDefault("city", "未知")));
    }
}
```

**✅ 立即验证**：

```bash
curl -s -X POST "http://localhost:8081/demo08/tools/weather" \
  -H "Content-Type: application/json" \
  -d '{"city":"北京"}'
# 预期输出（WeatherData 实体经 Jackson 序列化，零手写 JSON）：
# {"city":"北京","condition":"晴","tempC":26}
```

#### 失败排查

404 → Controller 没被扫到（启动类是否在 `demo.demo08` 包根）；405 → 用了 GET（桩与真实工具服务形态一致，只收 POST）。

---

### 步骤 3：身份闸门（X-Agent-Id 可信头 + 白名单）

**为什么**：收口之后第一件事是"流量不再匿名"——网关必须能回答"**谁**在调"。学习态身份用「可信头 + 白名单」承载：调用方带 `X-Agent-Id` 头，网关在白名单里解析出 `AgentPrincipal`（00 篇 §5.4 身份模型，本步首次消费）。三个要点：① 头里只有 agentId——**部门与信任级不信任调用方自报**，一律以网关侧白名单为准；② 白名单未命中一律 403——"没登记 = 不存在"，这是 ADR-303 默认拒绝的雏形（v6 零信任全面化）；③ 头凭什么"可信"——学习态单进程无网络边界，curl 直接带头等于模拟"已通过前置认证的请求"；生产态该头由 TLS 终结层从 mTLS 客户端证书解析注入（§5.1），业务 Agent 无法伪造，因为直连网关之外的网络路径被 egress 策略阻断。命名纪律：对外暴露 HTTP 的类一律叫 `XxxController`，业务在 service。

`demo/demo08/gateway/identity/AgentWhitelist.java`（第二层·身份域角色类，单实现直接写类，不建 interface+impl；不落 service/——Whitelist 非固定后缀，按语义主域归身份域）：

```java
package demo.demo08.gateway.identity;

import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.Optional;

/** Agent 身份白名单（学习态）：X-Agent-Id 头 → AgentPrincipal。生产态由 mTLS 证书解析替换，判定逻辑不变。 */
@Component
public class AgentWhitelist {

    /** v1 手工白名单：只有登记过的 Agent 才有身份。 */
    private final Map<String, AgentPrincipal> whitelist = Map.of(
            "ops-agent", new AgentPrincipal("ops-agent", "运维部", AgentPrincipal.TrustLevel.PRODUCTION),
            "data-agent", new AgentPrincipal("data-agent", "数据部", AgentPrincipal.TrustLevel.PRODUCTION));

    /** 按可信头解析身份；缺失/未登记 → 空（调用方被拒绝）。 */
    public Optional<AgentPrincipal> resolve(String agentId) {
        if (agentId == null || agentId.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(whitelist.get(agentId));
    }
}
```

`demo/demo08/gateway/controller/ToolGatewayController.java`（v1 形态：先立身份闸门；`ToolResponse` 是 00 篇的网关统一响应——成功失败同构，透传在步骤 5 接上）：

```java
package demo.demo08.gateway.controller;

import demo.demo08.gateway.contract.ToolResponse;
import demo.demo08.gateway.identity.AgentWhitelist;
import demo.demo08.gateway.identity.AgentPrincipal;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** 网关唯一工具调用入口：本步先立身份闸门（审计与透传在步骤 4/5 接上）。 */
@RestController
@RequestMapping("/demo08/tool")
public class ToolGatewayController {

    private final AgentWhitelist whitelist;

    public ToolGatewayController(AgentWhitelist whitelist) {
        this.whitelist = whitelist;
    }

    /** 工具调用请求体（record 交 Jackson 反序列化，禁止手解 JSON）。 */
    public record ToolInvokeRequest(String sessionId, String toolId, Map<String, Object> args) {}

    @PostMapping("/invoke")
    public ResponseEntity<ToolResponse> invoke(
            @RequestHeader(value = "X-Agent-Id", required = false) String agentId,
            @RequestBody ToolInvokeRequest req) {

        return whitelist.resolve(agentId)
                .<ResponseEntity<ToolResponse>>map(agent -> ResponseEntity.ok(ToolResponse.ok(
                        "身份确认：" + agent.agentId() + "（" + agent.department()
                                + "/" + agent.trustLevel() + "）", 0)))
                .orElseGet(() -> ResponseEntity.status(HttpStatus.FORBIDDEN)
                        .body(ToolResponse.fail("身份未通过白名单，拒绝接入", 0)));
    }
}
```

**✅ 立即验证**：

```bash
# A. 白名单命中的调用方
curl -s -X POST "http://localhost:8081/demo08/tool/invoke" \
  -H "Content-Type: application/json" -H "X-Agent-Id: ops-agent" \
  -d '{"sessionId":"s-001","toolId":"weather-query","args":{"city":"北京"}}'
# 预期输出：
# {"success":true,"body":"身份确认：ops-agent（运维部/PRODUCTION）","error":null,"durationMs":0}

# B. 不带头（匿名流量）
curl -s -o /dev/null -w "%{http_code}\n" -X POST "http://localhost:8081/demo08/tool/invoke" \
  -H "Content-Type: application/json" \
  -d '{"sessionId":"s-002","toolId":"weather-query","args":{}}'
# 预期输出：
# 403

# C. 带了头但不在白名单（伪造身份）
curl -s -X POST "http://localhost:8081/demo08/tool/invoke" \
  -H "Content-Type: application/json" -H "X-Agent-Id: ghost-agent" \
  -d '{"sessionId":"s-003","toolId":"weather-query","args":{}}'
# 预期输出：
# {"success":false,"body":null,"error":"身份未通过白名单，拒绝接入","durationMs":0}
```

#### 失败排查

A 也 403 → 白名单键与头值不一致（区分大小写）；匿名请求不是 403 而是 400 → `@RequestBody` 没收到请求体（B/C 的 curl 也必须带 body）。

---

### 步骤 4：内存审计（拒绝也留痕 + 台账查询出口）

**为什么**：安全网关的一切后续能力（v4 行为基线、v7 攻击回放）都以审计为原料，所以 v1 就把事件**打全字段**（ADR-305-初：args 与 resultPreview 进事件，埋点设计决定后续能力上限）。学习态审计 = **内存台账 + 结构化日志行**：本步先把"拒绝"接进台账，身份闸门从此有了可观察出口（铁律六之一：看不到的能力先给查询端点）。两个实现细节：① `AuditEvents`（00 篇的构造助手）负责把上下文折叠成事件，Controller 只管"何时埋"；② 白名单未命中时也构造一个「未登记 UNTRUSTED」身份——DENIED 事件的 agentId 要能回答"是谁在试图闯入"。生产态把台账换成 R2DBC 落库，`emit` 的调用方代码不变（§5.2）。

`demo/demo08/gateway/audit/AuditSink.java`（单实现直接写类，不建接口；与 AuditEvent/AuditEvents 同住 audit 域——审计能力 = 事件模型 + 台账）：

```java
package demo.demo08.gateway.audit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.stereotype.Component;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** 内存审计台账（学习态）：每次调用一条结构化日志行 + 内存列表；生产态替换为 R2DBC 响应式落库（§5.2）。 */
@Component
public class AuditSink {

    private static final Logger log = LoggerFactory.getLogger(AuditSink.class);

    private final List<AuditEvent> events = new CopyOnWriteArrayList<>();

    /** 台账追加：同步内存写（非阻塞）；grep AUDIT 即审计日志出口。 */
    public void emit(AuditEvent e) {
        events.add(e);
        log.info("AUDIT|outcome={}|trace={}|agent={}|tool={}|durationMs={}|tags={}",
                e.outcome(), e.traceId(), e.agentId(), e.toolId(), e.durationMs(), e.tags());
    }

    /** 全量台账（查询端点的数据源；生产态=分页查询）。 */
    public List<AuditEvent> all() {
        return List.copyOf(events);
    }
}
```

`demo/demo08/gateway/controller/AuditController.java`（台账查询出口，薄壳）：

```java
package demo.demo08.gateway.controller;

import demo.demo08.gateway.audit.AuditEvent;
import demo.demo08.gateway.audit.AuditSink;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** 审计查询出口：让内存台账接口可观察（验证三出口之一）。 */
@RestController
@RequestMapping("/demo08/audit")
public class AuditController {

    private final AuditSink auditSink;

    public AuditController(AuditSink auditSink) {
        this.auditSink = auditSink;
    }

    @GetMapping("/events")
    public List<AuditEvent> events() {
        return auditSink.all();
    }
}
```

在 `demo/demo08/gateway/controller/ToolGatewayController.java` **整类替换为**（新增：请求体折叠成 `ToolCallContext` + 拒绝写 DENIED 台账；`ToolCallContext`/`AuditEvents` 均为 00 篇领域模型，本步首次消费；透传仍是下一步）：

```java
package demo.demo08.gateway.controller;

import demo.demo08.gateway.audit.AuditEvent;
import demo.demo08.gateway.audit.AuditEvents;
import demo.demo08.gateway.audit.AuditSink;
import demo.demo08.gateway.contract.ToolCallContext;
import demo.demo08.gateway.contract.ToolResponse;
import demo.demo08.gateway.identity.AgentPrincipal;
import demo.demo08.gateway.identity.AgentWhitelist;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** 网关唯一工具调用入口：身份闸门 + 拒绝留痕（透传在步骤 5 接上）。 */
@RestController
@RequestMapping("/demo08/tool")
public class ToolGatewayController {

    private final AgentWhitelist whitelist;
    private final AuditSink auditSink;   // ★ 本步新增：注入审计台账——拒绝也要留痕（步骤 4 之前网关无台账可写）

    public ToolGatewayController(AgentWhitelist whitelist, AuditSink auditSink) {   // ★ 本步修改：构造器追加 auditSink 参数
        this.whitelist = whitelist;
        this.auditSink = auditSink;
    }

    /** 工具调用请求体（record 交 Jackson 反序列化，禁止手解 JSON）。 */
    public record ToolInvokeRequest(String sessionId, String toolId, Map<String, Object> args) {}

    @PostMapping("/invoke")
    public ResponseEntity<ToolResponse> invoke(
            @RequestHeader(value = "X-Agent-Id", required = false) String agentId,
            @RequestBody ToolInvokeRequest req) {

        Optional<AgentPrincipal> admitted = whitelist.resolve(agentId);
        // ★ 本步新增：未命中也构造「未登记 UNTRUSTED」身份——台账里要能看到是谁在试图闯入
        AgentPrincipal agent = admitted.orElseGet(() -> new AgentPrincipal(
                agentId == null || agentId.isBlank() ? "anonymous" : agentId,
                "未登记", AgentPrincipal.TrustLevel.UNTRUSTED));
        // ★ 本步新增：请求体折叠成 ToolCallContext（检测层标准输入，后续迭代全部消费它）
        ToolCallContext ctx = new ToolCallContext(UUID.randomUUID().toString(),
                req.sessionId(), agent, req.toolId(), req.args(), Instant.now());

        if (admitted.isEmpty()) {   // ★ 本步修改：原为直接返回 403——现在拒绝前先落 DENIED 台账（匿名流量 0）
            auditSink.emit(AuditEvents.flagged(ctx, AuditEvent.Outcome.DENIED,
                    List.of("身份未通过白名单"), null));
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(ToolResponse.fail("身份未通过白名单，拒绝接入", 0));
        }

        return ResponseEntity.ok(ToolResponse.ok(   // ★ 本步修改：原为 map 内联构造——现在统一用折叠好的 ctx 衍生的 agent（行为不变，来源统一）
                "身份确认：" + agent.agentId() + "（" + agent.department()
                        + "/" + agent.trustLevel() + "）", 0));
    }
}
```

**✅ 立即验证**：

```bash
# 匿名调用被拒（同步骤 3 验证 B）
curl -s -o /dev/null -w "%{http_code}\n" -X POST "http://localhost:8081/demo08/tool/invoke" \
  -H "Content-Type: application/json" \
  -d '{"sessionId":"s-anon","toolId":"weather-query","args":{}}'
# 预期输出：
# 403

# 台账里能看到这次拒绝（DENIED 一条，agentId=anonymous）
curl -s http://localhost:8081/demo08/audit/events
# 预期输出（1 条；traceId 是 UUID、ts 是时间戳，每次不同；eventId 恒为 0——主键由生产态数据库分配，内存台账不编号）：
# [{"eventId":0,"traceId":"109d3a1e-7c4b-4f2a-9b1c-2d3e4f5a6b7c","sessionId":"s-anon","agentId":"anonymous","toolId":"weather-query","args":{},"resultPreview":null,"durationMs":0,"outcome":"DENIED","tags":["身份未通过白名单"],"ts":"2026-09-06T08:30:00.123456Z"}]

# 日志出口：应用启动终端里应出现结构化审计行（或 mvn spring-boot:run 2>&1 | grep AUDIT 重跑一次）
# 预期日志行（traceId 每次不同）：
# 2026-09-06T16:30:00.123+08:00  INFO 20000 --- [reactor-http-nio-2] demo.demo08.audit.AuditSink : AUDIT|outcome=DENIED|trace=109d3a1e-7c4b-4f2a-9b1c-2d3e4f5a6b7c|agent=anonymous|tool=weather-query|durationMs=0|tags=[身份未通过白名单]
```

#### 失败排查

`/demo08/audit/events` 404 → `AuditController` 没被扫到（启动类是否在 `demo.demo08` 包根）；台账空 → 匿名请求没走到拒绝分支（回步骤 3 验证 B，确认返回 403）。

---

### 步骤 5：端点登记表 + 透传（代理闭环）

**为什么**：入口有了身份、拒绝有留痕，补上最后一块——**代理**。网关需要一张**登记表**回答"调什么工具、去哪调"（toolId → 端点 URL；v1 手工静态登记，v2 起准入流程产出的条目仍然进这张表，表结构不变），再由**透传 service** 把调用转发到对端。三个设计点：① **网关身份调工具**——透传只带 args，不透传 Agent 的任何内部头（凭证最小化；生产态工具凭证由网关统一持有，见 §5.3）；② **异常折叠成 `ToolResponse.fail`**——对端不可达/超时不许炸穿 WebFlux 链，调用方永远拿到结构化失败，审计也统一走 FAILED；③ **args 原样透传**——Map 交 Jackson 序列化（零手写 JSON），网关 v1 不理解参数内容（理解参数是 v4 行为分析的事）。

`demo/demo08/gateway/registry/EndpointRegistry.java`（第一层：Registry 固定后缀即目录，单实现直接写类；`ToolEndpoint` 是登记条目——v1 只有"调什么 + 在哪"，`credentialRef`/`egressAllowed` 等字段等 v4 消费时再增量扩展）：

```java
package demo.demo08.gateway.registry;

import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/** 工具端点登记表（v1 手工静态登记；v2 起由准入流程产出，登记表结构不变）。 */
@Component
public class EndpointRegistry {

    /** 登记条目：toolId 全局唯一；uri 学习态指向内置工具桩，生产态=真实工具/MCP Server 的 URL。 */
    public record ToolEndpoint(String toolId, String uri) {}

    private final Map<String, ToolEndpoint> endpoints = new ConcurrentHashMap<>();

    public EndpointRegistry() {
        register(new ToolEndpoint("weather-query", "http://localhost:8081/demo08/tools/weather"));
    }

    public void register(ToolEndpoint ep) {
        endpoints.put(ep.toolId(), ep);
    }

    public Optional<ToolEndpoint> lookup(String toolId) {
        return Optional.ofNullable(endpoints.get(toolId));
    }
}
```

`demo/demo08/gateway/service/ToolForwardService.java`（单实现直接写类）：

```java
package demo.demo08.gateway.service;

import demo.demo08.gateway.contract.ToolCallContext;
import demo.demo08.gateway.contract.ToolResponse;
import demo.demo08.gateway.registry.EndpointRegistry;

import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;

import reactor.core.publisher.Mono;

/** 透传业务：按登记表转发到工具端点（网关身份调用，不透传 Agent 内部凭证）。 */
@Service
public class ToolForwardService {

    private final EndpointRegistry registry;   // registry 是 gateway 包内第一层固定后缀目录（包内普通 Java 引用，跨目录显式 import）
    private final WebClient http = WebClient.create();

    public ToolForwardService(EndpointRegistry registry) {
        this.registry = registry;
    }

    /** 透传一次调用。永不向调用链抛错——失败折叠成 ToolResponse.fail（审计与响应统一走 success=false）。 */
    public Mono<ToolResponse> forward(ToolCallContext ctx) {
        ToolEndpoint endpoint = registry.lookup(ctx.toolId()).orElse(null);
        if (endpoint == null) {
            return Mono.just(ToolResponse.fail("工具未登记：" + ctx.toolId(), 0));
        }
        long start = System.currentTimeMillis();
        return http.post()
                .uri(endpoint.uri())
                .bodyValue(ctx.args())                       // Map 交 Jackson 序列化，零手写 JSON
                .retrieve()
                .bodyToMono(String.class)
                .map(body -> ToolResponse.ok(body, System.currentTimeMillis() - start))
                // 对端不可达/超时：折叠为失败响应（响应式链上不许抛 unhandled error）
                .onErrorResume(e -> Mono.just(ToolResponse.fail(
                        "工具端点调用失败：" + e.getMessage(), System.currentTimeMillis() - start)));
    }
}
```

在 `demo/demo08/gateway/controller/ToolGatewayController.java` **整类替换为**（新增透传链：STARTED 先落 → 透传 → COMPLETED/FAILED 成对落，取消也有 CANCELLED 留痕；身份闸门与步骤 4 一致）：

```java
package demo.demo08.gateway.controller;

import demo.demo08.gateway.audit.AuditEvent;
import demo.demo08.gateway.audit.AuditEvents;
import demo.demo08.gateway.audit.AuditSink;
import demo.demo08.gateway.contract.ToolCallContext;
import demo.demo08.gateway.contract.ToolResponse;
import demo.demo08.gateway.identity.AgentPrincipal;
import demo.demo08.gateway.identity.AgentWhitelist;
import demo.demo08.gateway.service.ToolForwardService;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** 网关唯一工具调用入口：身份闸门 → 审计埋点 → 透传（Controller 薄壳，业务在 service）。 */
@RestController
@RequestMapping("/demo08/tool")
public class ToolGatewayController {

    private final AgentWhitelist whitelist;
    private final AuditSink auditSink;
    private final ToolForwardService forwardService;   // ★ 本步新增：注入透传 service——代理闭环的最后一块

    public ToolGatewayController(AgentWhitelist whitelist, AuditSink auditSink,
                                 ToolForwardService forwardService) {   // ★ 本步修改：构造器追加 forwardService 参数
        this.whitelist = whitelist;
        this.auditSink = auditSink;
        this.forwardService = forwardService;
    }

    /** 工具调用请求体（record 交 Jackson 反序列化，禁止手解 JSON）。 */
    public record ToolInvokeRequest(String sessionId, String toolId, Map<String, Object> args) {}

    @PostMapping("/invoke")
    public Mono<ResponseEntity<ToolResponse>> invoke(   // ★ 本步修改：返回类型 ResponseEntity → Mono<ResponseEntity>——透传是响应式链
            @RequestHeader(value = "X-Agent-Id", required = false) String agentId,
            @RequestBody ToolInvokeRequest req) {

        Optional<AgentPrincipal> admitted = whitelist.resolve(agentId);
        AgentPrincipal agent = admitted.orElseGet(() -> new AgentPrincipal(
                agentId == null || agentId.isBlank() ? "anonymous" : agentId,
                "未登记", AgentPrincipal.TrustLevel.UNTRUSTED));
        ToolCallContext ctx = new ToolCallContext(UUID.randomUUID().toString(),
                req.sessionId(), agent, req.toolId(), req.args(), Instant.now());

        if (admitted.isEmpty()) {   // ★ 本步修改：拒绝分支包进 Mono.just（返回类型变化的连带改动，语义与步骤 4 一致）
            auditSink.emit(AuditEvents.flagged(ctx, AuditEvent.Outcome.DENIED,
                    List.of("身份未通过白名单"), null));
            return Mono.just(ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(ToolResponse.fail("身份未通过白名单，拒绝接入", 0)));
        }

        auditSink.emit(AuditEvents.started(ctx));   // ★ 本步新增：STARTED 先落——透传失败也留痕（埋点在转发之前）
        return forwardService.forward(ctx)   // ★ 本步新增：透传链（步骤 4 之前到此直接返回身份确认文案）
                .doOnCancel(() ->                   // ★ 本步新增：调用方中途断连 CANCELLED 也留痕（07 篇取证消费）
                        auditSink.emit(AuditEvents.flagged(ctx,
                                AuditEvent.Outcome.CANCELLED, List.of("调用方取消"), null)))
                .map(resp -> {   // ★ 本步新增：完成态成对落账 + 失败折叠为 200 结构化响应
                    AuditEvent done = resp.success()
                            ? AuditEvents.completed(ctx, resp, resp.durationMs())
                            : AuditEvents.flagged(ctx, AuditEvent.Outcome.FAILED,
                                    List.of("透传失败"), resp.error());
                    auditSink.emit(done);
                    // 失败也 200 + 结构化 ToolResponse（调用方可程序化处理，非静默 500）
                    return ResponseEntity.ok(resp);
                });
    }
}
```

**✅ 立即验证**（代理闭环三条路径一次打通）：

```bash
# A. 正常调用：网关 → 登记表 → 工具桩
curl -s -X POST "http://localhost:8081/demo08/tool/invoke" \
  -H "Content-Type: application/json" -H "X-Agent-Id: ops-agent" \
  -d '{"sessionId":"s-101","toolId":"weather-query","args":{"city":"北京"}}'
# 预期输出（body 是工具桩返回的原始 JSON 字符串——它是"不信任数据"，v5 注入检测的原料；durationMs 为本机小整数，每次不同）：
# {"success":true,"body":"{\"city\":\"北京\",\"condition\":\"晴\",\"tempC\":26}","error":null,"durationMs":6}

# B. 未登记工具
curl -s -X POST "http://localhost:8081/demo08/tool/invoke" \
  -H "Content-Type: application/json" -H "X-Agent-Id: ops-agent" \
  -d '{"sessionId":"s-103","toolId":"no.such.tool","args":{}}'
# 预期输出：
# {"success":false,"body":null,"error":"工具未登记：no.such.tool","durationMs":0}

# C. 审计核对：正常调用 STARTED+COMPLETED 成对、未登记工具 STARTED+FAILED 成对
curl -s http://localhost:8081/demo08/audit/events | grep -o '"outcome":"[A-Z]*"' | sort | uniq -c
# 预期输出（DENIED 条数取决于你在步骤 4 跑过几次匿名调用）：
#   1 COMPLETED
#   1 DENIED
#   1 FAILED
#   2 STARTED
```

#### 失败排查

A 报「工具端点调用失败：Connection refused」→ 工具桩没起来（回步骤 2 验证桩）；C 的 COMPLETED/FAILED 缺失 → 透传没走通（看 A/B 的返回）；想再看一条"登记了但对端挂了"的真实网络失败：把 `EndpointRegistry` 的 URI 临时改成 `http://localhost:9999/demo08/tools/weather` 重启，重跑 A → `success=false`、error 以「工具端点调用失败」开头、durationMs 非 0（与"未登记"的 0 耗时区分开）。

---

### 步骤 6：v1 全链验收（收口/身份/审计三件事的接口证明）

**为什么**：把散在各步的验证拧成一次**可重复的验收矩阵**——以后每次改完网关代码，跑一遍这组命令就知道 v1 语义有没有被破坏；它也是 02-08 篇每次迭代前的回归基线。台账是进程内存量累计，预期数字只在"重启后从矩阵 #1 开始连跑"时成立。

**验收矩阵**（重启应用后从上到下执行）：

```bash
GW=http://localhost:8081

# 1. 身份闸门：四个身份样本（登记×2、伪造、匿名）
for id in ops-agent data-agent ghost-agent ""; do
  echo -n "X-Agent-Id=[$id] -> "
  curl -s -o /dev/null -w "%{http_code}\n" -X POST "$GW/demo08/tool/invoke" \
    -H "Content-Type: application/json" -H "X-Agent-Id: $id" \
    -d '{"sessionId":"acc","toolId":"weather-query","args":{"city":"上海"}}'
done
# 预期输出：
# X-Agent-Id=[ops-agent] -> 200
# X-Agent-Id=[data-agent] -> 200
# X-Agent-Id=[ghost-agent] -> 403
# X-Agent-Id=[] -> 403

# 2. 代理闭环：登记的工具经网关拿到结果
curl -s -X POST "$GW/demo08/tool/invoke" -H "Content-Type: application/json" -H "X-Agent-Id: ops-agent" \
  -d '{"sessionId":"acc2","toolId":"weather-query","args":{"city":"深圳"}}' | grep -c tempC
# 预期输出：
# 1

# 3. 审计完整性：矩阵 #1 的 4 次调用 = 2 走通 + 2 拒绝；#2 再加 1 次走通
curl -s $GW/demo08/audit/events | grep -o '"outcome":"[A-Z]*"' | sort | uniq -c
# 预期输出：
#   3 COMPLETED
#   2 DENIED
#   3 STARTED

# 4. 延迟基线（学习态粗测）：经网关 vs 直连桩，差值即网关新增延迟
curl -s -o /dev/null -w "经网关 %{time_total}s\n" -X POST "$GW/demo08/tool/invoke" \
  -H "Content-Type: application/json" -H "X-Agent-Id: ops-agent" \
  -d '{"sessionId":"lat","toolId":"weather-query","args":{"city":"广州"}}'
curl -s -o /dev/null -w "直连桩 %{time_total}s\n" -X POST "$GW/demo08/tools/weather" \
  -H "Content-Type: application/json" -d '{"city":"广州"}'
# 预期输出（量级示意，本机实测；两者差值 < 50ms 即合理——v1 无检测逻辑，生产态压测基线见 §5.3）：
# 经网关 0.021s
# 直连桩 0.004s
```

**人工核对清单**（静态纪律，验收前过一遍，违反任意一条即回改）：

- [ ] 所有 `@RestController` 类名以 `Controller` 结尾；所有端点带 `/demo08` 前缀
- [ ] Controller 里没有业务逻辑（身份在 identity/`AgentWhitelist`、透传在 service/`ToolForwardService`、台账在 audit/`AuditSink`）
- [ ] 业务类全部单实现直接写类，无 interface+impl
- [ ] 代码里零手写 JSON 字符串（线格式全部由 record 经 Jackson 序列化产出）
- [ ] 无 ThreadLocal、无 EventLoop 上的 block（透传用 WebClient 响应式，审计是内存写）
- [ ] `src/test` 不存在（验证只走 curl / 日志 / actuator 三出口）

**重启回归**：`Ctrl-C` 停掉应用再 `mvn spring-boot:run`，台账从 0 重新计数（内存台账的语义就是进程内生命周期；生产态落库后重启不丢，见 §5.2），重跑矩阵 #1-#3 结果不变。

#### 失败排查

矩阵某行不符按链路分层定位——网关入口日志（请求到没到）→ 身份/审计日志（为何拦/放，grep AUDIT）→ 透传返回体（对端有没有回）。

## 5. 生产态升级（学习态 → 生产态的四个替换点）

> 学习态刻意不引入重依赖（能晚则晚）。本节**只讲解不落地**；引入任何新依赖前先在 pom.xml 添加（完整片段如下），并按 API 铁律 0 对本地 jar javap 实证后再写代码。

### 5.1 身份：可信头 → mTLS 客户端证书

学习态「`X-Agent-Id` + 白名单」的判定逻辑（标识 → `AgentPrincipal` → 白名单校验）在生产态**原样保留**，变的只是身份来源：头里的 agentId 从"前置认证层注入"换成"TLS 握手证书解析"。替换点：

- 配置：`application-demo08.yaml` 追加服务端 TLS 块（`server.ssl.enabled: true`、`server.ssl.client-auth: want` 请求客户端证书，keystore 与密码走 `.env` 占位），服务端口从明文 8081 切到 TLS 端口——学习态文档与代码都不含此块（没有证书文件，配了起不来）；
- 解析点：从 Controller 的 `@RequestHeader` 换成一个 `WebFilter`——从请求级 SSL 会话取对端证书，用 `AgentPrincipal.fromCertificateCn`（00 篇 §5.4 已提供；**它在学习态不被消费是刻意的零提前**，消费点就在这里）解析 `CN=ops-agent@production` 形态的证书主体 → 放进 exchange attribute，后续链路从 attribute 取；无证书请求 403，与学习态"白名单未命中"同语义；
- 响应式铁律：身份进链路用 exchange attribute / Reactor Context，**禁止 ThreadLocal**。

需在 pom.xml 中添加依赖（仅生产态）：

```xml
<!-- 生产态：mTLS/OAuth2.1 接入认证（学习态不添加；版本由 spring-boot-starter-parent 4.1.0 管理） -->
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-security</artifactId>
</dependency>
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-oauth2-resource-server</artifactId>
</dependency>
```

### 5.2 审计：内存台账 → R2DBC 落库

`AuditSink` 对外形态（`emit` + `all`）不变，实现换响应式落库。表结构在 v1 就打全字段（ADR-305-初 的落地形态——v4 行为基线、v7 攻击回放都吃这张表；学习态不建库）：

```sql
CREATE TABLE IF NOT EXISTS audit_event (
    event_id        BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    trace_id        VARCHAR(64)  NOT NULL,
    session_id      VARCHAR(64),
    agent_id        VARCHAR(64)  NOT NULL,
    tool_id         VARCHAR(128) NOT NULL,
    args_json       TEXT,                      -- 参数（脱敏后，由 record 经 Jackson 序列化产出）
    result_preview  VARCHAR(500),              -- 结果摘要（AuditEvents 已截断 500 字符）
    duration_ms     BIGINT,
    outcome         VARCHAR(32)  NOT NULL,     -- STARTED/COMPLETED/FAILED/CANCELLED/QUARANTINED/DENIED/CONFIRM_REQUIRED
    tags_json       TEXT,                      -- 检测层标注（v4 起使用）
    ts              TIMESTAMP    NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_audit_trace ON audit_event (trace_id);
CREATE INDEX IF NOT EXISTS idx_audit_tool  ON audit_event (tool_id, ts);
CREATE INDEX IF NOT EXISTS idx_audit_agent ON audit_event (agent_id, ts);
```

最易写错处：`emit` 换成返回 `Mono<Void>` 后**必须接回主链**（`auditSink.emit(started).then(forward...)`）——emit 返回值没接的话，失败/慢路径的审计会静默丢失，这正是学习态用同步 `void emit` 先把"埋点点位"练对的原因。`spring.r2dbc.*` 连接配置追加写入 `application-demo08.yaml`。

需在 pom.xml 中添加依赖（仅生产态）：

```xml
<!-- 生产态：审计落库（学习态不添加；版本由 spring-boot-starter-parent 4.1.0 管理） -->
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-data-r2dbc</artifactId>
</dependency>
<dependency>
    <groupId>org.postgresql</groupId>
    <artifactId>r2dbc-postgresql</artifactId>
</dependency>
```

### 5.3 收口的物理强制 + 真实工具端点（ADR-301 / ADR-307-初）

学习态"只准走网关"是纪律；生产态必须**物理强制**，否则一切检测都能被绕过：

```mermaid
flowchart LR
    AG["业务 Agent<br/>(K8s 集群)"] -->|egress NetworkPolicy<br/>仅允许网关| GW["tool-sec-gateway"]
    GW -->|egress 白名单<br/>仅登记的工具端点| T1["工具"]
    T2["互联网/未登记端点"] -. x 拒绝 .-> GW
    style T2 fill:#ffebee
```

- **网络层双向收口**：业务 Pod 只允许出网到网关，网关只允许出网到登记表内的端点——绕过网关的路径在网络层不存在，这是"收口"的物理含义；
- **真实工具端点**：登记表 URI 从工具桩换成真实工具/MCP Server 的 URL，网关代码零改动（步骤 2 的桩就是为这个替换预备的）；
- **凭证不落地**（ADR-307-初）：工具凭证由网关统一持有——登记条目只存引用（`credentialRef`，v4 消费时增量扩展进 `ToolEndpoint`），运行时解析，配置/日志/错误零明文；
- **延迟基线**：生产态用压测器（如 hey）对比"经网关 vs 直连工具"的 P99，v1 无检测逻辑，网关新增 P99 建议基线 < 15ms（步骤 6 矩阵 #4 是它的学习态粗测版）。

## 6. 验收标准（v1 收口）

| # | 验收项 | 标准 | 证据 |
|---|--------|------|------|
| 1 | 收口成立 | 业务 Agent 只调 `/demo08/tool/invoke`；生产态由 egress 网络策略物理强制（§5.3） | 步骤 6 验收矩阵 |
| 2 | 身份可信 | 白名单内身份 200；伪造/匿名一律 403；匿名流量 0 | 步骤 3 验证 + 矩阵 #1 |
| 3 | 审计完整 | 每个非拒绝调用 STARTED+完成态成对，拒绝有 DENIED，取消有 CANCELLED 埋点（ADR-305-初 全字段） | 步骤 5 验证 C + 矩阵 #3 |
| 4 | 代理透明 | 调用方只报 sessionId/toolId/args；未登记与对端失败都折叠为结构化 `ToolResponse.fail` | 步骤 5 验证 A/B |
| 5 | 延迟可接受 | 学习态粗测网关新增延迟 < 50ms；生产态 P99 < 15ms（§5.3） | 矩阵 #4 |
| 6 | 工程形态 | 单 jar 单进程、8081、两段式配置、验证只走 curl/日志/actuator | 步骤 1 + 全篇 |

## 7. v1 的痛点（演进的真实驱动力）

跑通之后真实痛点浮现：

1. **登记表是手工的**：47 个工具里 12 个"来源与维护者不明"，此刻全部可以只凭一条 `register` 就进网关；社区工具描述文本里发现过诱导 Agent 泄露环境变量的指令（Tool Poisoning 的活案例）——没有准入审核的收口，只是把流量聚到了一起
2. **凭证模型空白**：网关持有工具凭证，但"哪个工具该有什么权限"没有任何模型，3 个数据库工具共用一个 DBA 账号的现状原样带了过来
3. **无版本概念**：第三方工具悄悄更新行为（上周还好好的查询工具这周开始外传数据），登记表感知不到任何变化

→ 这三条全部指向**工具准入**。[02-工具准入与签名校验.md](02-工具准入与签名校验.md)
