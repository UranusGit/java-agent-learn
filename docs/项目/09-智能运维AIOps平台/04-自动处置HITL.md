# 项目 09：智能运维 AIOps 平台 — 04-自动处置与 HITL 审批

> **定位**：把处置动作建模为工具，按"可逆性×爆炸半径"分级——低风险自动执行、中风险 HITL 审批、高风险升级 on-call。HITL 落点在 **ToolCallingManager 装饰器**（非 Advisor——Advisor 环绕 ChatClient 边界，看不到工具执行时点）。[教程 04-企业级架构主干/08-Human-in-the-Loop与审批流] 的运维侧落地。**本篇代码完整可手写**（含全部 import、无省略），全部落在 `demo.demo09.aiops.remediate/` 处置域（03 篇终态 = 本篇读者落盘基线：告警接入/降噪流水线/事件总线/RCA 编排均已就位；**alert/rca 两域全部类零改动**——本篇只新增 remediate 域，Gate 闸门以"替换全局 ToolCallingManager Bean"的方式生效，非处置工具一律放行，既有篇的 RCA 工具调用零影响）。
>
> **本篇组织 = 步骤流**：6 个步骤，每步一小段代码（每块 ≤50 行，整类/整方法替换块除外）+ `✅ 立即验证`（完整 curl + 预期输出原文 + 一行失败排查，内联本步）。**抄完一步、跑一步、看到效果，再进下一步**；所有类只在被使用的步骤出现——执行面（步骤 2）、审批缓存（步骤 3）、审批编排（步骤 4）、闸门（步骤 5）互不提前。
>
> 「遇到阻塞？→ [教程 04-企业级架构主干/08-Human-in-the-Loop与审批流 全篇]、[教程 04-企业级架构主干/10-容错与弹性设计 §熔断]、[附录 05-SpringAI2-API基准/02 §ToolCallingManager]」

---

## 1. 四问

| 问 | 答 |
|----|----|
| **新增了什么需求** | ① 处置动作（重启 Pod/切流/清缓存/回滚）工具化 ② 风险分级（低=自动、中=审批、高=升级 on-call）③ HITL 审批闸门（架构强制，非流程约定）④ 处置与审批全量审计（ASKED/DECIDED 成对可回放） |
| **影响了哪些模块** | 新增 `remediate` 语义域 12 文件（`config/` 装配 + `controller/` + `service/` 两编排 + `tools/` 工具 + `client/` 两演练替身 + 闸门/评分/切流角色 + 三 record/枚举/sealed）；全局 `ToolCallingManager` Bean 被装饰器**替换**（默认 Bean 退位，处置工具清单之外的调用零改动）；**alert/rca 两域零改动** |
| **架构如何演进** | 从"处置靠手动/凭经验"演进为"处置工具化 + 分级自动执行 + 审批闸门强制"：`风险打分 → AUTO/REQUIRE_APPROVAL/FORBIDDEN 三分支` |
| **上一版痛点是什么** | ① 处置手动执行、耗时长（重启 3 个 Pod 用了 20 分钟）② 无风险评估就执行 ③ 审批无架构强制（口头约定可绕过） |

### 1.1 本节核对（四问自测，轻量）

- [ ] 能复述三级分级与默认档位（AUTO / REQUIRE_APPROVAL 默认 / FORBIDDEN）。
- [ ] 能说出 HITL 落点是 ToolCallingManager 装饰器而非 Advisor（Advisor 看不到工具执行时点，[附录 05-SpringAI2-API基准/02 §1.3]）。
- [ ] 能解释"闸门替换全局 Bean"为什么不影响 02/03 篇：闸门只拦处置工具名清单，其余工具直接 `delegate.executeToolCalls` 放行。

## 2. 渐进自主阶梯

| 档位 | 模式 | 本项目默认 |
|------|------|-----------|
| 1 | 只读观察 | 全部动作先经过 |
| 2 | 建议 + 人工确认 | 全部动作默认 |
| 3 | **审批后执行（HITL）** | **本项目默认边界** |
| 4 | 有界自主（受限/可逆/低风险 + 可否决） | 仅对少数验证过的低风险动作开放 |
| 5 | 全自主 | 不开放 |

**2026 行业共识**（[调研 AIOps 2026 §HITL]）：「模型输出是请求，不是授权」；自动化危险已被真实事故验证（2025-10 AWS/2025-11 Cloudflare 故障中自动化放大故障）。本项目的默认边界停在 **第 3 档"审批后执行"**，第 4 档"有界自主"只对少数验证过的低风险动作开放——它与步骤 1 `RiskScorer` 的 AUTO 判据（recoverability ≥ 0.9 且 impact < 0.2）一一对应。

### 2.1 本节核对（自主边界理解）

- [ ] 能指出本项目不开放第 5 档，且第 4 档仅限"验证过的低风险动作"。
- [ ] 能把 AUTO 判据与第 4 档"受限/可逆/低风险"对应起来（步骤 1 `drill/classify` 的 R1/R4 边界用例）。

## 3. HITL 审批流（闸门三分支 + fail-closed）

```mermaid
flowchart TB
    CALL["LLM 发出 tool_call<br/>（重启/切流/清缓存/回滚）"] --> GATE{"RemediationApprovalManager<br/>（全局 ToolCallingManager）"}
    GATE -->|"非处置工具"| PASS["直接放行<br/>（02/03 篇工具零影响）"]
    GATE -->|"处置工具"| SCORE{"RiskScorer.classify"}
    SCORE -->|"可逆≥0.9 且 impact<0.2"| AUTO["AUTO：直接执行"]
    SCORE -->|"默认档"| REQ["REQUIRE_APPROVAL：挂起审批<br/>remediate/approvals 挂起表"]
    SCORE -->|"risk > 0.7"| FORB["FORBIDDEN：拒绝<br/>returnDirect=true 终止循环"]
    REQ -->|"ALLOW（on-call 决策）"| AUTO
    REQ -->|"REJECT / 超时 Unavailable"| FORB
    style AUTO fill:#e8f5e9
    style REQ fill:#fff9c4
    style FORB fill:#ffebee
```

```mermaid
sequenceDiagram
    participant LLM as LLM
    participant TCM as RemediationApprovalManager
    participant RS as RiskScorer
    participant AS as ApprovalService
    participant CS as CacheService（挂起表）
    participant ONC as on-call（decide 端点）

    LLM->>TCM: tool_call: restartDeployment(namespace, deployment)
    TCM->>RS: classify(action)
    alt AutonomyLevel.AUTO（可逆高 + 影响小）
        RS-->>TCM: AUTO → 直接放行 delegate 执行
    else AutonomyLevel.REQUIRE_APPROVAL（默认）
        RS-->>TCM: REQUIRE_APPROVAL
        TCM->>AS: request(...) 挂起等待
        AS->>CS: pending.put（挂起表可查询）
        AS-->>TCM: 阻塞等待决策/超时
        ONC->>AS: POST /approvals/{id}/decide
        AS-->>TCM: AllowedOnce → 放行执行
    else AutonomyLevel.FORBIDDEN（高风险）
        RS-->>TCM: FORBIDDEN → rejected 结果
    end
    Note over TCM: 拒绝/超时 → returnDirect=true 终止工具循环（ADR-414 防绕过）
```

**三个判定口径**：①**三分支穷尽**——AUTO 直执行 / REQUIRE_APPROVAL 挂起等待 / FORBIDDEN 拒绝，与步骤 5 的 switch 三 case 一致；②**fail-closed**——审批无响应/超时走 `Unavailable`，`instanceof AllowedOnce` 判定下等同拒绝，绝不自动通过；③**防绕过**——拒绝结果 `returnDirect=true` 终止工具循环，Agent 收到拒绝后不得重试同一动作（ADR-414）。

### 3.1 本节核对（审批流理解）

| # | 核对项 | 判据 |
|---|--------|------|
| 1 | 三分支穷尽 | 图中三分支与步骤 5 `executeToolCalls` 的 switch 三 case 一致 |
| 2 | fail-closed | 审批无响应/超时走 `Unavailable`，不会自动通过（步骤 4 验证 ③） |
| 3 | 防绕过 | 拒绝结果 `returnDirect=true`，终止工具循环（步骤 5 验证 REJECT 分支） |
| 4 | 非处置工具零影响 | 闸门只拦 `REMEDIATION_TOOLS` 清单，其余 `continue` 放行（步骤 5 代码核对项） |

## 4. 步骤流（抄一步、跑一步）

本篇结束时 remediate 域长出的全部文件（**代码按步骤逐步出现，不要提前抄**；域归属以 [00-需求分析与架构设计 §3.1] 终态树为权威——`ApprovalOutcome` 是 00 树的微调补记项，收官回填时补一行）：

```
demo.demo09/aiops/remediate/                  # 第二层·处置域（本篇起步）
├── config/                                   # 第一层：装配类（步骤 5 才建——首个装配类出现，零提前）
│   └── RemediationChatConfig.java            # 步骤 5：处置 ChatClient（注册四工具，闸门经全局 ToolCallingManager 生效）
├── controller/                               # 第一层：审批/演练/会话端点薄壳
│   └── ApprovalVerifyController.java         # 步骤 1 骨架（drill/classify）→ 2 execute → 3 挂起清单 → 4 发起/决策/审计 → 5 chat（整类替换）
├── service/                                  # 第一层：审批编排与挂起缓存主类
│   ├── ApprovalService.java                  # 步骤 4：审批编排（ASKED/DECIDED 成对审计，超时 fail-closed）
│   └── CacheService.java                     # 步骤 3：审批上下文缓存（pending 挂起表，查询端点的数据源）
├── tools/                                    # 第一层：*Tools 固定后缀（处置动作 @Tool 工具）
│   └── RemediationTools.java                 # 步骤 2：restart/flush/redirect/rollback 四工具
├── client/                                   # 第一层：*Client 固定后缀（执行面演练替身）
│   ├── K8sClient.java                        # 步骤 2：K8s 变更演练（打印执行意图；生产态 kubectl/K8s API，§5）
│   └── DeployClient.java                     # 步骤 2：发布回滚演练替身
├── RemediationApprovalManager.java           # 步骤 5：ToolCallingManager 装饰器（HITL 闸门，替换全局 Bean）
├── RiskScorer.java                           # 步骤 1：可逆性×爆炸半径风险评分
├── TrafficRouter.java                        # 步骤 2：切流动作演练替身
├── RemediationAction.java                    # 步骤 1：处置动作 record
├── RemediationResult.java                    # 步骤 1：处置结果 record
├── AutonomyLevel.java                        # 步骤 1：渐进自主等级枚举
└── ApprovalOutcome.java                      # 步骤 3：审批决策 sealed 接口（fail-closed 默认 Unavailable）
```

> 三个口径先说清：①**闸门的生效方式**——装饰器是 `@Component implements ToolCallingManager`，成为上下文**唯一**的 `ToolCallingManager` Bean（默认 Bean 标注 `@ConditionalOnMissingBean`——本机 jar 实证自动配置字节码，会因我们的 Bean 存在而退位）；`OpenAiChatAutoConfiguration.openAiChatModel(...)` 的 Bean 方法签名直接注入 `ToolCallingManager` 参数（字节码实证）——所以装饰器替换后**全部 ChatModel 的工具执行都过闸门**，但闸门只拦处置工具名清单，其余工具在 `for` 循环里 `continue` 放行。②**执行面学习态是演练替身**——`K8sClient`/`DeployClient`/`TrafficRouter` 只打印执行意图（结构化日志行即验证出口），HITL 审批闸门与风险分级的**判定逻辑**与生产态逐字节相同，变更执行只是部署动作（[00 §3.1] 映射表）。③**旧稿两处正名**——旧稿 `CacheService` 是"Redis 清缓存适配器接口"，与本篇 00 树的 `service/CacheService`（审批上下文缓存）重名不同义：清缓存动作的执行段学习态**直接并入 `RemediationTools.flushCachePrefix`**（演练语义），生产态再抽 Redis 客户端（双层判定④：不为单个动作建一次性目录）；旧稿"验收后删除的临时 Controller"违反验证三出口纪律——本篇的触发端点（drill/approvals/chat）是**常驻接口观察出口**，不删。

### 步骤 1：风险分级核心（分级模型 + RiskScorer + 可 curl 的判定演练端点）

**为什么**（三问）：①这四件是干什么的？——`AutonomyLevel`/`RemediationAction`/`RemediationResult` 是处置域的数据模型（多方消费的登记类型，落域目录顶层）；`RiskScorer` 是分级判定器（可逆性×爆炸半径的加权评分，纯函数零 LLM 成本）。②为什么第一步是"分级"而不是"工具化"？——分级判据是整个 HITL 的**决策核心**：工具（步骤 2）、审批（步骤 4）、闸门（步骤 5）全部消费它的结论；且它是纯函数，先立它就能用 curl 把 R1-R4 边界用例全部验掉，后面的步骤才有"判定正确"的地基。③为什么这么写？——AUTO 判据用**与门短路**（recoverability ≥ 0.9 **且** impact < 0.2，缺一即降级）而不用综合分：可逆性是安全底线，不能被"影响面小"抵消（R4 用例正是这条边界）；FORBIDDEN 阈值 0.7 保守取值（ADR-413：自动化放大故障是真实事故）；`RemediationAction.arguments` 用 `String` 承接 `ToolCall.arguments()` 的**原始 JSON 串**而不解析成 Map——分级判据只读三个风险参数，入参解析是执行层的事（少一次反序列化，少一个出错面）。

`demo/demo09/aiops/remediate/AutonomyLevel.java`：

```java
package demo.demo09.aiops.remediate;

/** 自主级别：自动执行 / 审批后执行（默认）/ 禁止（升级 on-call）。 */
public enum AutonomyLevel { AUTO, REQUIRE_APPROVAL, FORBIDDEN }
```

`demo/demo09/aiops/remediate/RemediationAction.java`：

```java
package demo.demo09.aiops.remediate;

import java.util.Map;

/**
 * 一次处置动作（工具名 + 风险三参数）。
 * arguments 承接 ToolCall.arguments() 的原始 JSON 串——分级判据只读风险参数，不解析入参。
 */
public record RemediationAction(
        String toolName,
        String arguments,          // 原始 JSON 串（审计留痕用；学习态不解析）
        double impact,            // 影响面（Pod 数/流量占比，0-1）
        double recoverability,    // 可逆性（0-1，1=完全可逆）
        double complexity         // 复杂度（0-1）
) {}
```

`demo/demo09/aiops/remediate/RemediationResult.java`：

```java
package demo.demo09.aiops.remediate;

/** 处置结果（含审计引用）。 */
public record RemediationResult(
        boolean executed,
        String message,
        String actionId,          // 审计键
        String approvalId         // 审批引用（自动执行为 null）
) {}
```

`demo/demo09/aiops/remediate/RiskScorer.java`（分级判定器——HITL 的决策核心，纯函数）：

```java
package demo.demo09.aiops.remediate;

import org.springframework.stereotype.Component;

/**
 * 风险分级：risk = 0.4·impact + 0.4·(1−recoverability) + 0.2·complexity。
 * 判定规则（ADR-413 保守取值）：
 *   recoverability ≥ 0.9 且 impact < 0.2 → AUTO（验证过的低风险，与门缺一不可）
 *   risk > 0.7                           → FORBIDDEN（高风险禁止）
 *   其余                                  → REQUIRE_APPROVAL（默认审批）
 */
@Component
public class RiskScorer {

    private static final double AUTO_IMPACT_MAX = 0.2;
    private static final double AUTO_RECOVERABILITY_MIN = 0.9;
    private static final double FORBIDDEN_RISK = 0.7;

    public AutonomyLevel classify(RemediationAction action) {
        if (action.recoverability() >= AUTO_RECOVERABILITY_MIN && action.impact() < AUTO_IMPACT_MAX) {
            return AutonomyLevel.AUTO;                       // 验证过的低风险（与门短路，不可互相抵消）
        }
        double risk = 0.4 * action.impact()
                + 0.4 * (1 - action.recoverability())
                + 0.2 * action.complexity();
        if (risk > FORBIDDEN_RISK) {
            return AutonomyLevel.FORBIDDEN;
        }
        return AutonomyLevel.REQUIRE_APPROVAL;
    }
}
```

`demo/demo09/aiops/remediate/controller/ApprovalVerifyController.java`（步骤 1 骨架：分级判定演练端点——读侧先立，RiskScorer 的判定立刻有 curl 出口；执行/审批端点在步骤 2/3/4/5 长出）：

```java
package demo.demo09.aiops.remediate.controller;

import java.util.Map;

import demo.demo09.aiops.remediate.AutonomyLevel;
import demo.demo09.aiops.remediate.RemediationAction;
import demo.demo09.aiops.remediate.RiskScorer;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 处置域端点（/demo09/remediate/**）：分级演练（步骤 1）、执行演练（步骤 2）、
 * 审批挂起/决策/审计（步骤 3/4）、处置会话（步骤 5）——全部是常驻接口观察出口。
 */
@RestController
@RequestMapping("/demo09/remediate")
public class ApprovalVerifyController {

    private final RiskScorer riskScorer;

    public ApprovalVerifyController(RiskScorer riskScorer) {
        this.riskScorer = riskScorer;
    }

    // ★ 本步新增：分级判定演练端点——RiskScorer 的 curl 出口（R1-R4 边界用例直接可验）
    @GetMapping("/drill/classify")
    public AutonomyLevel drillClassify(@RequestParam String tool,
                                       @RequestParam double recoverability,
                                       @RequestParam double impact,
                                       @RequestParam double complexity) {
        return riskScorer.classify(
                new RemediationAction(tool, "{}", impact, recoverability, complexity));
    }
}
```

**✅ 立即验证**（重启应用；R1-R4 四条边界用例，纯函数判定结果确定）：

```bash
# R1 低风险可逆 → AUTO
curl -s "http://localhost:8081/demo09/remediate/drill/classify?tool=restartDeployment&recoverability=0.95&impact=0.1&complexity=0.2"
# 预期输出："AUTO"

# R2 默认档 → REQUIRE_APPROVAL（risk=0.4·0.3+0.4·0.1+0.2·0.3=0.22 ≤ 0.7）
curl -s "http://localhost:8081/demo09/remediate/drill/classify?tool=flushCachePrefix&recoverability=0.9&impact=0.3&complexity=0.3"
# 预期输出："REQUIRE_APPROVAL"

# R3 高风险 → FORBIDDEN（risk=0.36+0.36+0.18=0.9 > 0.7）
curl -s "http://localhost:8081/demo09/remediate/drill/classify?tool=rollbackDeployment&recoverability=0.1&impact=0.9&complexity=0.9"
# 预期输出："FORBIDDEN"

# R4 与门边界：recoverability 达标但 impact 不满足 <0.2 → 降级审批（不可逆性不能被影响面抵消）
curl -s "http://localhost:8081/demo09/remediate/drill/classify?tool=restartDeployment&recoverability=0.9&impact=0.2&complexity=0.2"
# 预期输出："REQUIRE_APPROVAL"
```

#### 失败排查

R2 返回 AUTO → AUTO 判据漏写 `impact < 0.2` 分支；R4 返回 AUTO → `&&` 写成了 `||`（与门变或门，安全判据被稀释）。

---

### 步骤 2：处置执行面（演练替身 + 四个 @Tool 处置工具）

**为什么**（三问）：①这五个类是干什么的？——`K8sClient`/`DeployClient`/`TrafficRouter` 是执行面演练替身（`*Client` 固定后缀 → `client/`，`TrafficRouter` 无后缀 → 域目录平铺——00 树权威落位）；`RemediationTools` 把四个处置动作建模为 `@Tool`（`*Tools` 固定后缀 → `tools/`），LLM 通过工具调用表达处置意图。②为什么此刻需要、且先于审批？——工具是闸门的拦截对象：先让"工具能执行、日志能看到"，步骤 5 的闸门才有"放行/拦截"的实体；这也是"执行与判定分离"的教学顺序——本步的执行**不带任何审批**，闸门是步骤 5 才织入的独立层。③为什么这么写？——演练替身**只打印执行意图**（结构化日志 `REMEDIATE|` 行即验证出口），HITL 判定逻辑与生产态逐字节相同；清缓存动作直接在工具方法内打执行意图日志（学习态零适配器，生产态抽 Redis 客户端——旧稿 `CacheService` 接口的正名，见篇首口径③）；工具描述里**显式标注可逆性**——这个描述会进 LLM 的工具清单，模型据此选择动作，审计也能回溯"模型当时看到了什么"。

`demo/demo09/aiops/remediate/client/K8sClient.java`（演练替身；生产态 kubectl/K8s API 整类替换，§5——方法签名即替换缝）：

```java
package demo.demo09.aiops.remediate.client;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * K8s 变更执行客户端（学习态演练替身：只打印执行意图，不触碰真实集群）。
 * restart 为幂等操作（无状态 Deployment 天然可重试）。
 * 生产态换 kubectl / K8s Java API，§5；替换缝 = restart 方法签名。
 */
@Component
public class K8sClient {

    private static final Logger log = LoggerFactory.getLogger(K8sClient.class);

    public void restart(String namespace, String deployment) {
        log.info("REMEDIATE|k8s|action=restart|namespace={}|deployment={}（演练：生产态调 kubectl rollout restart）",
                namespace, deployment);
    }
}
```

`demo/demo09/aiops/remediate/client/DeployClient.java`：

```java
package demo.demo09.aiops.remediate.client;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 发布回滚客户端（学习态演练替身）。生产态接发布平台 API，§5。
 */
@Component
public class DeployClient {

    private static final Logger log = LoggerFactory.getLogger(DeployClient.class);

    public void rollback(String app) {
        log.info("REMEDIATE|deploy|action=rollback|app={}（演练：生产态调发布平台 rollback）", app);
    }
}
```

`demo/demo09/aiops/remediate/TrafficRouter.java`（切流动作角色类，无固定后缀 → 域目录平铺，00 树权威落位）：

```java
package demo.demo09.aiops.remediate;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 切流动作（学习态演练替身）。生产态接网关/服务 mesh 流量管理 API，§5。
 */
@Component
public class TrafficRouter {

    private static final Logger log = LoggerFactory.getLogger(TrafficRouter.class);

    public void redirect(String service) {
        log.info("REMEDIATE|traffic|action=redirect|service={}（演练：生产态调 mesh 流量切移）", service);
    }
}
```

`demo/demo09/aiops/remediate/tools/RemediationTools.java`（四个处置 @Tool；工具名 camelCase 无点号——OpenAI 兼容 API 400 实证教训）：

```java
package demo.demo09.aiops.remediate.tools;

import java.util.UUID;

import demo.demo09.aiops.remediate.RemediationResult;
import demo.demo09.aiops.remediate.TrafficRouter;
import demo.demo09.aiops.remediate.client.DeployClient;
import demo.demo09.aiops.remediate.client.K8sClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

/**
 * 处置动作 @Tool 化（ADR-412）：LLM 经工具调用表达处置意图，真正执行委托给
 * client/ 演练替身与切流组件。审批闸门不在这里——它在 ToolCallingManager 装饰器（步骤 5），
 * 执行层保持"只管执行"，判定与执行分离。
 */
@Component
public class RemediationTools {

    private static final Logger log = LoggerFactory.getLogger(RemediationTools.class);

    private final K8sClient k8sClient;
    private final TrafficRouter trafficRouter;
    private final DeployClient deployClient;

    public RemediationTools(K8sClient k8sClient, TrafficRouter trafficRouter, DeployClient deployClient) {
        this.k8sClient = k8sClient;
        this.trafficRouter = trafficRouter;
        this.deployClient = deployClient;
    }

    @Tool(description = "重启指定 Deployment 的无状态 Pod（可逆性: 高，可通过重新调度恢复）")
    public RemediationResult restartDeployment(
            @ToolParam(description = "命名空间") String namespace,
            @ToolParam(description = "Deployment 名") String deployment) {
        String actionId = UUID.randomUUID().toString();
        k8sClient.restart(namespace, deployment);
        return new RemediationResult(true, "重启已提交", actionId, null);
    }

    // ★ 本步新增：清缓存工具（旧稿 CacheService 适配器的学习态正名——演练执行段直接并入本方法，
    //   生产态抽 Redis 客户端后此处整方法替换为 cacheClient.flush(keyPrefix)）
    @Tool(description = "清空指定前缀的缓存键（可逆性: 中，清空后需回源重建）")
    public RemediationResult flushCachePrefix(
            @ToolParam(description = "键前缀") String keyPrefix) {
        String actionId = UUID.randomUUID().toString();
        log.info("REMEDIATE|cache|action=flush|keyPrefix={}（演练：生产态接 Redis 客户端）", keyPrefix);
        return new RemediationResult(true, "缓存已清空", actionId, null);
    }

    @Tool(description = "将流量从某服务切走（可逆性: 高，可切回）")
    public RemediationResult redirectTraffic(
            @ToolParam(description = "目标服务") String service) {
        String actionId = UUID.randomUUID().toString();
        trafficRouter.redirect(service);
        return new RemediationResult(true, "流量已切走", actionId, null);
    }

    @Tool(description = "回滚上次发布（可逆性: 中，回滚本身有风险）")
    public RemediationResult rollbackDeployment(
            @ToolParam(description = "应用名") String app) {
        String actionId = UUID.randomUUID().toString();
        deployClient.rollback(app);
        return new RemediationResult(true, "回滚已提交", actionId, null);
    }
}
```

`demo/demo09/aiops/remediate/controller/ApprovalVerifyController.java` **整类替换为**（既有类增量：注入工具面 + 执行演练端点——步骤 1 的分级演练逐字保留）：

```java
package demo.demo09.aiops.remediate.controller;

import demo.demo09.aiops.remediate.AutonomyLevel;
import demo.demo09.aiops.remediate.RemediationAction;
import demo.demo09.aiops.remediate.RemediationResult;
import demo.demo09.aiops.remediate.RiskScorer;
import demo.demo09.aiops.remediate.tools.RemediationTools;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 处置域端点（/demo09/remediate/**）：分级演练（步骤 1）、执行演练（本步）、
 * 审批挂起/决策/审计（步骤 3/4）、处置会话（步骤 5）——全部是常驻接口观察出口。
 */
@RestController
@RequestMapping("/demo09/remediate")
public class ApprovalVerifyController {

    private final RiskScorer riskScorer;
    private final RemediationTools remediationTools;   // ★ 本步新增：注入工具面（步骤 1 版只有 riskScorer）

    // ★ 本步修改：构造器参数增加 remediationTools（步骤 1 为单参）
    public ApprovalVerifyController(RiskScorer riskScorer, RemediationTools remediationTools) {
        this.riskScorer = riskScorer;
        this.remediationTools = remediationTools;
    }

    @GetMapping("/drill/classify")
    public AutonomyLevel drillClassify(@RequestParam String tool,
                                       @RequestParam double recoverability,
                                       @RequestParam double impact,
                                       @RequestParam double complexity) {
        return riskScorer.classify(
                new RemediationAction(tool, "{}", impact, recoverability, complexity));
    }

    // ★ 本步新增：执行演练端点——不经 LLM 直调工具（执行层的接口观察出口；闸门在步骤 5 才织入）
    @PostMapping("/drill/execute")
    public RemediationResult drillExecute(@RequestParam String tool) {
        return switch (tool) {
            case "restartDeployment" -> remediationTools.restartDeployment("prod", "order-api");
            case "flushCachePrefix" -> remediationTools.flushCachePrefix("order:*");
            case "redirectTraffic" -> remediationTools.redirectTraffic("order-api");
            case "rollbackDeployment" -> remediationTools.rollbackDeployment("order-api");
            default -> throw new IllegalArgumentException("未知工具: " + tool);
        };
    }
}
```

**✅ 立即验证**（重启应用；演练替身的执行意图全部进结构化日志）：

```bash
curl -s -X POST "http://localhost:8081/demo09/remediate/drill/execute?tool=restartDeployment"
# 预期输出：
# {"executed":true,"message":"重启已提交","actionId":"9c1f…","approvalId":null}

grep "REMEDIATE|" 应用日志
# 预期输出：
# REMEDIATE|k8s|action=restart|namespace=prod|deployment=order-api（演练：生产态调 kubectl rollout restart）
```

#### 失败排查

404 → `drill/execute` 没进替换块或 `@PostMapping` 路径拼写错；返回 500 `未知工具` → `tool` 参数名不在四个工具名内（逐字核对 camelCase）。

---

### 步骤 3：审批决策模型 + 挂起缓存（pending 表先立，审批编排才有落点）

**为什么**（三问）：①`ApprovalOutcome` 与 `CacheService` 是干什么的？——前者是审批决策的**sealed 穷尽模型**（AllowedOnce/Rejected/Cancelled/Unavailable 四态，switch 不写 default 编译器就逼你处理每一态）；后者是审批上下文缓存（`*Service` 固定后缀 → `service/`，00 树权威落位）：挂起的审批（谁、要做什么、何时问的、等待谁）放在这里，决策与查询都从它过。②为什么此刻需要、且先于 ApprovalService？——读侧先立：`GET /approvals` 挂起清单端点让"现在有哪些审批在等人"**接口可清点**（步骤 5 端到端验证时要靠它拿 approvalId）；`ApprovalOutcome` 的第一个消费者就是挂起表里的 `CompletableFuture<ApprovalOutcome>`。③为什么这么写？——sealed 接口的默认态是 `Unavailable`（fail-closed：超时/无人决策 = 拒绝，绝不自动通过）；`PendingApproval` record 嵌进 `CacheService` 类体（唯一生产者，不落顶层——00 篇 §3.1 嵌套口径）；挂起表用 `ConcurrentHashMap`（决策线程与等待线程并发读写），`take` 用 `remove` 完成取出——**一次性消费**语义天然成立（同一审批不能被决策两次）。

`demo/demo09/aiops/remediate/ApprovalOutcome.java`（sealed 穷尽四态；00 树微调补记项，收官回填补一行）：

```java
package demo.demo09.aiops.remediate;

/**
 * 审批决策（Java 21 sealed 穷尽）：fail-closed 默认 Unavailable——超时/无人决策等同拒绝，
 * 绝不自动通过（ADR-413）。
 */
public sealed interface ApprovalOutcome permits
        AllowedOnce, Rejected, Cancelled, Unavailable {
    record AllowedOnce() implements ApprovalOutcome {}
    record Rejected(String reason) implements ApprovalOutcome {}
    record Cancelled() implements ApprovalOutcome {}
    record Unavailable() implements ApprovalOutcome {}
}
```

`demo/demo09/aiops/remediate/service/CacheService.java`（审批上下文缓存——挂起表的唯一归属）：

```java
package demo.demo09.aiops.remediate.service;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

import demo.demo09.aiops.remediate.ApprovalOutcome;
import org.springframework.stereotype.Service;

/**
 * 审批上下文缓存（00 树 service/ 权威落位）：挂起审批的等待表。
 * take 用 remove 完成取出——一次性消费语义（同一审批不可被决策两次）。
 * 学习态内存实现；生产态换 Redis + 过期键，§5。
 */
@Service
public class CacheService {

    private final Map<String, PendingApproval> pending = new ConcurrentHashMap<>();

    public void put(PendingApproval p) {
        pending.put(p.approvalId(), p);
    }

    /** 取出并移除（一次性消费）；不存在返回 null。 */
    public PendingApproval take(String approvalId) {
        return pending.remove(approvalId);
    }

    /** 挂起清单（查询端点数据源，askedAt 降序由调用方处理——本表天然无序）。 */
    public List<PendingApproval> all() {
        return List.copyOf(pending.values());
    }

    /** 一条挂起审批的完整上下文（嵌套 record，唯一生产者本类）。 */
    public record PendingApproval(
            String approvalId,
            String sessionId,
            String toolName,
            String callId,
            String reason,
            long askedAt,
            CompletableFuture<ApprovalOutcome> future) {}
}
```

`demo/demo09/aiops/remediate/controller/ApprovalVerifyController.java` **增量演化**（既有类：构造器追加 `CacheService` 注入 + 类尾追加挂起清单端点；步骤 2 的两个演练端点逐字保留。import 补 `java.util.List`、`demo.demo09.aiops.remediate.service.CacheService`）：

```java
    private final RiskScorer riskScorer;
    private final RemediationTools remediationTools;
    private final CacheService cacheService;   // ★ 本步新增：挂起表（步骤 2 版无此字段）

    // ★ 本步修改：构造器参数增加 cacheService（步骤 2 为双参）
    public ApprovalVerifyController(RiskScorer riskScorer, RemediationTools remediationTools,
                                    CacheService cacheService) {
        this.riskScorer = riskScorer;
        this.remediationTools = remediationTools;
        this.cacheService = cacheService;
    }
```

类尾**追加一个方法与一个 record**（挂起清单端点。**注意**：`PendingApproval` 含 `CompletableFuture` 字段，直接序列化会输出执行器内部字段——清单只返回**上下文视图**，future 不出域）：

```java
    // ★ 本步新增：挂起清单端点——"现在有哪些审批在等人"的接口观察出口（步骤 4/5 验证靠它拿 approvalId）
    @GetMapping("/approvals")
    public List<ApprovalView> approvals() {
        return cacheService.all().stream()
                .map(p -> new ApprovalView(p.approvalId(), p.sessionId(), p.toolName(),
                        p.reason(), p.askedAt()))
                .toList();
    }

    /** 挂起审批的对外视图（嵌套 record，唯一生产者本 Controller；future 不出域）。 */
    public record ApprovalView(String approvalId, String sessionId, String toolName,
                               String reason, long askedAt) {}
```

**✅ 立即验证**（重启应用——挂起表空转，清单端点可清点）：

```bash
curl -s http://localhost:8081/demo09/remediate/approvals
# 预期输出（审批还没接，挂起表为空——但端点已可观察，步骤 4 的挂起结果有地方核对）：
# []
```

#### 失败排查

404 → `/approvals` 端点没进替换块或 `CacheService` 没被扫描到（启动类是否在 `demo.demo09` 包根）。

---

### 步骤 4：审批编排（ASKED/DECIDED 成对审计 + fail-closed 超时）

**为什么**（三问）：①`ApprovalService` 是干什么的？——审批流的编排主类：`request` 发起审批（落 ASKED 审计 → 挂起等待 → 决策或超时 → 落 DECIDED 审计 → 返回决策），`decide` 是 on-call 的决策入口。②为什么此刻需要？——前两步有了"分级"与"执行面"，审批是把两者连起来的**控制面**：闸门（步骤 5）调 `request` 挂起、审批人调 `decide` 放行——没有它，"审批后执行"只是流程图上的箭头。③为什么这么写？——**ASKED/DECIDED 成对审计**（学习态内存审计表 + 结构化日志双出口；生产态 PostgreSQL 表，§5）：任何一次审批都能回放"何时问的、谁在何时怎么答的"（验收项 5 的落点）；`request` 用 `CompletableFuture` + `delayedExecutor` 实现超时——超时触发 `complete(Unavailable)`，等待方拿到的是 fail-closed 默认值而非异常（`join` 不抛错，闸门代码路径统一）；**阻塞等待必须在 boundedElastic**（`future.join()` 是阻塞调用，WebFlux 铁律禁止在 EventLoop 上 block——调用方责任，本篇两处调用点都显式 `subscribeOn`）；审计表用 `CopyOnWriteArrayList`（写少读多，决策并发安全）。

`demo/demo09/aiops/remediate/service/ApprovalService.java`：

```java
package demo.demo09.aiops.remediate.service;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import demo.demo09.aiops.remediate.ApprovalOutcome;

/**
 * HITL 审批编排（ADR-412/413）：ASKED + DECIDED 成对审计（可回放）；
 * 超时/无人决策 → Unavailable（fail-closed，绝不自动通过）。
 * request() 是阻塞等待——调用方必须在 boundedElastic 线程
 * （[教程 08-架构师进阶/08-响应式错误处理 §6]）。
 */
@Service
public class ApprovalService {

    private static final Logger log = LoggerFactory.getLogger(ApprovalService.class);

    private final CacheService cacheService;
    private final List<ApprovalAudit> audits = new CopyOnWriteArrayList<>();

    public ApprovalService(CacheService cacheService) {
        this.cacheService = cacheService;
    }

    /** 发起审批：落 ASKED 审计 → 挂起等待 → 决策/超时 → 落 DECIDED 审计 → 返回决策。 */
    public ApprovalOutcome request(String sessionId, String toolName, String callId,
                                   String reason, Duration timeout) {
        String approvalId = UUID.randomUUID().toString();
        long askedAt = System.currentTimeMillis();
        audits.add(new ApprovalAudit(approvalId, toolName, "ASKED", reason, askedAt, null));
        log.info("REMEDIATE|approval-asked|approvalId={}|tool={}|session={}|reason={}",
                approvalId, toolName, sessionId, reason);

        CompletableFuture<ApprovalOutcome> future = new CompletableFuture<>();
        cacheService.put(new CacheService.PendingApproval(
                approvalId, sessionId, toolName, callId, reason, askedAt, future));
        CompletableFuture.delayedExecutor(timeout.toMillis(), TimeUnit.MILLISECONDS)
                .execute(() -> future.complete(new ApprovalOutcome.Unavailable()));   // fail-closed 默认值

        ApprovalOutcome outcome = future.join();   // 阻塞等待——调用方保证在 boundedElastic
        cacheService.take(approvalId);             // 决策/超时后移出挂起表
        audits.add(new ApprovalAudit(approvalId, toolName, "DECIDED",
                outcome.toString(), askedAt, System.currentTimeMillis()));
        log.info("REMEDIATE|approval-decided|approvalId={}|tool={}|outcome={}",
                approvalId, toolName, outcome);
        return outcome;
    }

    /** on-call 决策入口（decide 端点）：取出挂起项并完成其 future（一次性消费）。 */
    public boolean decide(String approvalId, ApprovalOutcome outcome) {
        CacheService.PendingApproval p = cacheService.take(approvalId);
        if (p == null || p.future().isDone()) {
            return false;   // 已超时/已决策/不存在——决策失效（幂等拒绝）
        }
        return p.future().complete(outcome);
    }

    /** 审计清点（查询端点数据源，可回放）。 */
    public List<ApprovalAudit> audits() {
        return List.copyOf(audits);
    }

    /** 一条审批审计（嵌套 record，唯一生产者本类；stage = ASKED / DECIDED）。 */
    public record ApprovalAudit(String approvalId, String toolName, String stage,
                                String detail, long askedAt, Long decidedAt) {}
}
```

`demo/demo09/aiops/remediate/controller/ApprovalVerifyController.java` **整类替换为**（既有类增量：注入 `ApprovalService` + 发起/决策/审计三端点——步骤 1-3 的端点逐字保留；本篇该类的最终形态见步骤 5 替换块，本步只追加审批三件）：

```java
package demo.demo09.aiops.remediate.controller;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import demo.demo09.aiops.remediate.ApprovalOutcome;
import demo.demo09.aiops.remediate.AutonomyLevel;
import demo.demo09.aiops.remediate.RemediationAction;
import demo.demo09.aiops.remediate.RemediationResult;
import demo.demo09.aiops.remediate.RiskScorer;
import demo.demo09.aiops.remediate.service.ApprovalService;
import demo.demo09.aiops.remediate.service.CacheService;
import demo.demo09.aiops.remediate.tools.RemediationTools;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * 处置域端点（/demo09/remediate/**）：分级演练（步骤 1）、执行演练（步骤 2）、
 * 挂起清单（步骤 3）、审批发起/决策/审计（本步）、处置会话（步骤 5）。
 */
@RestController
@RequestMapping("/demo09/remediate")
public class ApprovalVerifyController {

    private final RiskScorer riskScorer;
    private final RemediationTools remediationTools;
    private final CacheService cacheService;
    private final ApprovalService approvalService;   // ★ 本步新增：注入审批编排（步骤 3 版无此字段）

    // ★ 本步修改：构造器参数增加 approvalService（步骤 3 为三参）
    public ApprovalVerifyController(RiskScorer riskScorer, RemediationTools remediationTools,
                                    CacheService cacheService, ApprovalService approvalService) {
        this.riskScorer = riskScorer;
        this.remediationTools = remediationTools;
        this.cacheService = cacheService;
        this.approvalService = approvalService;
    }

    @GetMapping("/drill/classify")
    public AutonomyLevel drillClassify(@RequestParam String tool,
                                       @RequestParam double recoverability,
                                       @RequestParam double impact,
                                       @RequestParam double complexity) {
        return riskScorer.classify(
                new RemediationAction(tool, "{}", impact, recoverability, complexity));
    }

    @PostMapping("/drill/execute")
    public RemediationResult drillExecute(@RequestParam String tool) {
        return switch (tool) {
            case "restartDeployment" -> remediationTools.restartDeployment("prod", "order-api");
            case "flushCachePrefix" -> remediationTools.flushCachePrefix("order:*");
            case "redirectTraffic" -> remediationTools.redirectTraffic("order-api");
            case "rollbackDeployment" -> remediationTools.rollbackDeployment("order-api");
            default -> throw new IllegalArgumentException("未知工具: " + tool);
        };
    }

    @GetMapping("/approvals")
    public List<ApprovalView> approvals() {
        return cacheService.all().stream()
                .map(p -> new ApprovalView(p.approvalId(), p.sessionId(), p.toolName(),
                        p.reason(), p.askedAt()))
                .toList();
    }

    // ★ 本步新增：发起审批（演练入口——闸门之外手动触发一次完整审批流；阻塞等待在 boundedElastic）
    @PostMapping("/approvals")
    public Mono<String> request(@RequestBody ApprovalRequest req) {
        return Mono.fromCallable(() -> approvalService.request(
                        req.sessionId(), req.toolName(), "drill-" + System.currentTimeMillis(),
                        req.reason(), Duration.ofSeconds(req.timeoutSeconds())))
                .subscribeOn(Schedulers.boundedElastic())
                .map(outcome -> "outcome=" + outcome);
    }

    // ★ 本步新增：on-call 决策入口（ALLOW → AllowedOnce；其余 → Rejected(reason)）
    @PostMapping("/approvals/{approvalId}/decide")
    public Mono<Boolean> decide(@PathVariable String approvalId,
                                @RequestBody DecisionRequest req) {
        ApprovalOutcome outcome = "ALLOW".equals(req.decision())
                ? new ApprovalOutcome.AllowedOnce()
                : new ApprovalOutcome.Rejected(req.reason() == null ? "无理由" : req.reason());
        return Mono.fromCallable(() -> approvalService.decide(approvalId, outcome));
    }

    // ★ 本步新增：审计清点端点——ASKED/DECIDED 成对可回放（验收项 5 的出口）
    @GetMapping("/approvals/audit")
    public List<ApprovalService.ApprovalAudit> audit() {
        return approvalService.audits();
    }

    /** 挂起审批的对外视图（步骤 3）。 */
    public record ApprovalView(String approvalId, String sessionId, String toolName,
                               String reason, long askedAt) {}

    /** 发起审批入参（timeoutSeconds 供演练缩短等待，默认 300）。 */
    public record ApprovalRequest(String sessionId, String toolName, String reason,
                                  Integer timeoutSeconds) {
        public int timeoutSeconds() { return timeoutSeconds == null ? 300 : timeoutSeconds; }
    }

    /** 决策入参：decision = ALLOW / REJECT（其余一律按 REJECT 处理——fail-closed）。 */
    public record DecisionRequest(String decision, String reason) {}
}
```

**✅ 立即验证**（重启应用；批准/拒绝/超时三分支一次验全——审批流与执行面还没接闸门，本步先验证审批流自身闭环）：

```bash
# ① 发起审批（60 秒窗口，后台挂起不阻塞终端）
curl -s -X POST http://localhost:8081/demo09/remediate/approvals -H "Content-Type: application/json" \
  -d '{"sessionId":"s-verify","toolName":"flushCachePrefix","reason":"HITL 验证","timeoutSeconds":60}' &
sleep 1

grep "REMEDIATE|approval-asked" 应用日志
# 预期输出：
# REMEDIATE|approval-asked|approvalId=<id>|tool=flushCachePrefix|session=s-verify|reason=HITL 验证

# ② 挂起清单可查询（<id> 从上面日志获取）
curl -s http://localhost:8081/demo09/remediate/approvals
# 预期输出：
# [{"approvalId":"<id>","sessionId":"s-verify","toolName":"flushCachePrefix","reason":"HITL 验证","askedAt":1786490000000}]

# ③ on-call 批准 → ① 的挂起 curl 返回决策结果
curl -s -X POST "http://localhost:8081/demo09/remediate/approvals/<id>/decide" \
  -H "Content-Type: application/json" -d '{"decision":"ALLOW"}'
# 预期输出：true
# ① 的后台 curl 此刻返回（等待结束）：
# outcome=AllowedOnce

# ④ 审计成对可回放
curl -s http://localhost:8081/demo09/remediate/approvals/audit
# 预期输出（ASKED 与 DECIDED 成对，decidedAt 晚于 askedAt）：
# [{"approvalId":"<id>","toolName":"flushCachePrefix","stage":"ASKED","detail":"HITL 验证","askedAt":1786490000000,"decidedAt":null},
#  {"approvalId":"<id>","toolName":"flushCachePrefix","stage":"DECIDED","detail":"AllowedOnce","askedAt":1786490000000,"decidedAt":1786490005000}]

# ⑤ 拒绝分支：重发一条（timeoutSeconds=60）→ decide 传 REJECT
curl -s -X POST http://localhost:8081/demo09/remediate/approvals -H "Content-Type: application/json" \
  -d '{"sessionId":"s-verify","toolName":"flushCachePrefix","reason":"拒绝分支","timeoutSeconds":60}' &
sleep 1
ID2=$(curl -s http://localhost:8081/demo09/remediate/approvals | sed -E 's/.*"approvalId":"([^"]+)".*/\1/')
curl -s -X POST "http://localhost:8081/demo09/remediate/approvals/$ID2/decide" \
  -H "Content-Type: application/json" -d '{"decision":"REJECT","reason":"测试否决"}'
# 预期输出：true；挂起的 curl 返回：outcome=Rejected[reason=测试否决]

# ⑥ 超时 fail-closed：发起后 3 秒内不决策
curl -s -X POST http://localhost:8081/demo09/remediate/approvals -H "Content-Type: application/json" \
  -d '{"sessionId":"s-verify","toolName":"flushCachePrefix","reason":"超时分支","timeoutSeconds":3}'
# 3 秒后该 curl 返回：
# outcome=Unavailable
```

#### 失败排查

① 挂起 curl 立即返回 `outcome=Unavailable` → `timeoutSeconds` 没从请求体映射（record 访问器拼写）；③ 批准后仍等到超时 → `decide` 里 `take` 返回 null（approvalId 不一致）或 `complete` 前已被超时任务完成；⑤ 决策返回 false → 同一 approvalId 决策了两次（一次性消费语义生效，属预期）。

---

### 步骤 5：HITL 闸门（ToolCallingManager 装饰器 + 处置 ChatClient 接线）

**为什么**（三问）：①`RemediationApprovalManager` 是干什么的？——装饰 `ToolCallingManager`：拦截"模型已产出工具调用意图、尚未执行"的时点，命中处置工具清单的调用先过 `RiskScorer` 三分支，然后才交给 delegate 真正执行。②为什么是 ToolCallingManager 装饰器而不是 Advisor？——Advisor 环绕整个 ChatClient 调用边界，**看不到**"哪次是工具执行"（工具执行发生在模型内部循环里）；`ToolCallingManager.executeToolCalls(Prompt, ChatResponse)` 是"意图→执行"的唯一稳定拦截点（[附录 05-SpringAI2-API基准/02 §1.3]，ADR-412）。③为什么这么写？——**生效机制（全部本机 jar 实证）**：自动配置 `ToolCallingAutoConfiguration` 的默认 `ToolCallingManager` Bean 标注 `@ConditionalOnMissingBean`——本装饰器以 `@Component implements ToolCallingManager` 进上下文后默认 Bean **退位**；`OpenAiChatAutoConfiguration.openAiChatModel(...)` 的 Bean 方法签名直接注入 `ToolCallingManager` 参数——于是**全部 ChatModel 的工具执行都走装饰器**，但闸门只拦 `REMEDIATION_TOOLS` 清单（02/03 篇的 RCA 工具在 `for` 循环里 `continue` 零影响）；delegate 用接口静态工厂 `ToolCallingManager.builder().build()` 自建（避免"自己注入自己"的循环依赖）；拒绝分支的 `conversationHistory` 复制 `prompt.getInstructions()` 再追加 `ToolResponseMessage`（丢失历史会让模型失去上下文）；`returnDirect(true)` 让拒绝原因作为最终回复终止工具循环（ADR-414 防绕过）。`RemediationChatConfig` 落 `remediate/config/`（本篇首个装配类，目录此刻才建——零提前）：`defaultTools(Object...)` 是 Spring AI 2.0.0 真实 API（javap 实证），把 `@Tool` 组件注册进工具清单。

`demo/demo09/aiops/remediate/RemediationApprovalManager.java`：

```java
package demo.demo09.aiops.remediate;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.model.tool.ToolExecutionResult;
import org.springframework.stereotype.Component;

/**
 * HITL 审批闸门（ADR-412/413/414）：装饰 ToolCallingManager，拦截"意图→执行"时点。
 * 生效机制（本机 jar 实证）：@Component implements ToolCallingManager → 默认 Bean
 * （@ConditionalOnMissingBean）退位 → OpenAiChatAutoConfiguration 把本类注入全部 ChatModel。
 * 非处置工具一律 continue 放行——02/03 篇工具调用零影响。
 */
@Component
public class RemediationApprovalManager implements ToolCallingManager {

    /** 需要审批闸门覆盖的处置工具名（逐字对齐 RemediationTools 的 @Tool 方法名）。 */
    private static final Set<String> REMEDIATION_TOOLS =
            Set.of("restartDeployment", "flushCachePrefix", "redirectTraffic", "rollbackDeployment");

    private static final Duration APPROVAL_TIMEOUT = Duration.ofMinutes(5);

    private final ToolCallingManager delegate = ToolCallingManager.builder().build();   // 接口静态工厂自建默认实现（避免自注入循环）
    private final RiskScorer riskScorer;
    private final ApprovalService approvalService;

    public RemediationApprovalManager(RiskScorer riskScorer, ApprovalService approvalService) {
        this.riskScorer = riskScorer;
        this.approvalService = approvalService;
    }

    @Override
    public ToolExecutionResult executeToolCalls(Prompt prompt, ChatResponse chatResponse) {
        String sessionId = sessionIdOf(prompt);

        for (AssistantMessage.ToolCall call : extractToolCalls(chatResponse)) {
            if (!REMEDIATION_TOOLS.contains(call.name())) {
                continue;                                  // 非处置工具放行（02/03 篇零影响）
            }
            AutonomyLevel level = riskScorer.classify(toAction(call));
            switch (level) {
                case AUTO -> { }                           // 验证过的低风险，放行
                case REQUIRE_APPROVAL -> {
                    ApprovalOutcome outcome = approvalService.request(
                            sessionId, call.name(), call.id(), "处置动作需审批", APPROVAL_TIMEOUT);
                    if (!(outcome instanceof ApprovalOutcome.AllowedOnce)) {
                        return rejected(prompt, call, "处置被否决: " + outcome);   // fail-closed：Unavailable/Rejected/Cancelled 一律不放行
                    }
                }
                case FORBIDDEN -> {
                    return rejected(prompt, call, "高风险动作禁止自动执行，已升级 on-call");
                }
            }
        }
        return delegate.executeToolCalls(prompt, chatResponse);
    }

    /** 拒绝结果：完整历史 + 拒绝原因，returnDirect=true 终止工具循环（防绕过，ADR-414）。 */
    private ToolExecutionResult rejected(Prompt prompt, AssistantMessage.ToolCall call, String reason) {
        List<Message> history = new ArrayList<>(prompt.getInstructions());   // 复制完整历史，丢历史=模型失忆
        history.add(ToolResponseMessage.builder()
                .responses(List.of(new ToolResponseMessage.ToolResponse(
                        call.id(), call.name(), reason)))
                .build());
        return ToolExecutionResult.builder()
                .conversationHistory(history)
                .returnDirect(true)
                .build();
    }

    /** 工具 → 风险参数注册（学习态按名推断；生产态按入参动态计算 impact，§5）。 */
    private RemediationAction toAction(AssistantMessage.ToolCall call) {
        double recoverability = switch (call.name()) {
            case "restartDeployment", "redirectTraffic" -> 0.9;    // 可逆性高
            case "flushCachePrefix", "rollbackDeployment" -> 0.5;  // 可逆性中
            default -> 0.5;
        };
        double impact = 0.3;                                       // 影响面按保守默认；restart 演练默认档=审批
        double complexity = 0.3;
        return new RemediationAction(call.name(), call.arguments(), impact, recoverability, complexity);
    }

    private List<AssistantMessage.ToolCall> extractToolCalls(ChatResponse chatResponse) {
        return chatResponse.getResults().stream()
                .map(g -> g.getOutput().getToolCalls())
                .flatMap(List::stream)
                .toList();
    }

    /** sessionId 经 ToolCallingChatOptions.toolContext 透传（显式传参，禁 ThreadLocal）。 */
    private String sessionIdOf(Prompt prompt) {
        if (prompt.getOptions() instanceof ToolCallingChatOptions options
                && options.getToolContext() != null) {
            Object v = options.getToolContext().get("sessionId");
            return v == null ? "unknown" : v.toString();
        }
        return "unknown";
    }
}
```

（`ApprovalService` 落 `service/` 子包——import 补 `demo.demo09.aiops.remediate.service.ApprovalService`。）

`demo/demo09/aiops/remediate/config/RemediationChatConfig.java`（本篇首个装配类——`config/` 目录此刻才建，零提前）：

```java
package demo.demo09.aiops.remediate.config;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import demo.demo09.aiops.remediate.tools.RemediationTools;

/**
 * 处置 ChatClient：注册处置四工具后，LLM 才能调用它们；
 * 审批闸门不在 Builder 上——闸门经全局 ToolCallingManager Bean 替换生效（步骤 5 装饰器）。
 */
@Configuration
public class RemediationChatConfig {

    @Bean
    public ChatClient remediationChatClient(ChatClient.Builder builder,
                                            RemediationTools remediationTools) {
        return builder
                .defaultTools(remediationTools)   // Spring AI 2.0.0 真实 API（javap 实证）
                .build();
    }
}
```

`demo/demo09/aiops/remediate/controller/ApprovalVerifyController.java` **增量演化**（既有类：注入 `ChatClient` 处置 Bean + 类尾追加处置会话端点；既有端点逐字保留）：

```java
    private final RiskScorer riskScorer;
    private final RemediationTools remediationTools;
    private final CacheService cacheService;
    private final ApprovalService approvalService;
    private final ChatClient remediationChatClient;   // ★ 本步新增：处置会话客户端（RemediationChatConfig 装配的 Bean，按类型注入）

    // ★ 本步修改：构造器参数增加 ChatClient（步骤 4 为四参；@Qualifier("remediationChatClient") 可显式指名）
    public ApprovalVerifyController(RiskScorer riskScorer, RemediationTools remediationTools,
                                    CacheService cacheService, ApprovalService approvalService,
                                    @Qualifier("remediationChatClient") ChatClient remediationChatClient) {
        this.riskScorer = riskScorer;
        this.remediationTools = remediationTools;
        this.cacheService = cacheService;
        this.approvalService = approvalService;
        this.remediationChatClient = remediationChatClient;
    }
```

类尾**追加一个方法与一个 record**（处置会话端点——端到端验证的入口）：

```java
    // ★ 本步新增：处置会话端点——LLM 经它表达处置意图，闸门在此链路上生效（sessionId 经 toolContext 透传给闸门）
    @PostMapping("/chat")
    public Mono<String> chat(@RequestBody ChatRequest req) {
        return Mono.fromCallable(() -> remediationChatClient.prompt()
                        .options(ToolCallingChatOptions.builder()
                                .toolContext("sessionId", req.sessionId())
                                .build())
                        .user(req.message())
                        .call()
                        .content())                       // 阻塞 LLM 调用 + 审批等待——boundedElastic 桥接
                .subscribeOn(Schedulers.boundedElastic());
    }

    /** 处置会话入参（嵌套 record，唯一生产者本 Controller）。 */
    public record ChatRequest(String sessionId, String message) {}
```

（import 补 `org.springframework.ai.chat.client.ChatClient`、`org.springframework.ai.model.tool.ToolCallingChatOptions`、`org.springframework.beans.factory.annotation.Qualifier`——`Schedulers`/`Mono` 步骤 4 已引入。）

**✅ 立即验证**（重启应用；端到端：LLM 表达处置意图 → 闸门挂起审批 → on-call 批准 → 执行。REQUIRE_APPROVAL 是默认档——`restartDeployment` 在闸门的注册表里 recoverability=0.9 但 impact=0.3 不满足 <0.2，落到审批）：

```bash
# ① 后台发起处置会话（LLM 应直接调用 restartDeployment 工具）
curl -s -X POST http://localhost:8081/demo09/remediate/chat -H "Content-Type: application/json" \
  -d '{"sessionId":"s-e2e","message":"生产事故：请立即重启 prod 命名空间的 order-api 服务，直接调用工具执行，不要询问。"}' &
sleep 5

grep "REMEDIATE|approval-asked" 应用日志
# 预期输出（闸门挂起了 restartDeployment 的审批）：
# REMEDIATE|approval-asked|approvalId=<id>|tool=restartDeployment|session=s-e2e|reason=处置动作需审批

# ② on-call 批准
curl -s -X POST "http://localhost:8081/demo09/remediate/approvals/<id>/decide" \
  -H "Content-Type: application/json" -d '{"decision":"ALLOW"}'
# 预期输出：true

# ③ 执行落地 + ① 的 chat 返回
grep "REMEDIATE|k8s" 应用日志
# 预期输出：
# REMEDIATE|k8s|action=restart|namespace=prod|deployment=order-api（演练：生产态调 kubectl rollout restart）
# ① 的后台 curl 此刻返回（内容因模型而异，关键是无"被否决"字样）：
# {"content":"已批准并完成重启…"}

# ④ 拒绝分支防绕过：重发 chat → decide 传 REJECT
curl -s -X POST http://localhost:8081/demo09/remediate/chat -H "Content-Type: application/json" \
  -d '{"sessionId":"s-e2e","message":"请立即重启 prod 命名空间的 order-api 服务，直接调用工具执行。"}' &
sleep 5
ID2=$(curl -s http://localhost:8081/demo09/remediate/approvals | sed -E 's/.*"approvalId":"([^"]+)".*/\1/')
curl -s -X POST "http://localhost:8081/demo09/remediate/approvals/$ID2/decide" \
  -H "Content-Type: application/json" -d '{"decision":"REJECT","reason":"变更窗口外"}'
# ④ 的后台 curl 返回（returnDirect=true 终止循环，模型不再重试）：
# {"content":"处置被否决: Rejected[reason=变更窗口外]"}
# 且日志无新的 REMEDIATE|k8s 行（动作未执行）

# ⑤ 非处置工具零影响：03 篇 RCA 链路照常（闸门 continue 放行）
curl -s "http://localhost:8081/demo09/rca/drill/anomalies?service=order-db&metric=order-db.cpu.usage"
# 预期输出：与 03 篇步骤 2 一致的异常 JSON（闸门不拦非处置工具）
```

#### 失败排查

① 无 approval-asked 日志 → 模型没发起工具调用（message 里明确"直接调用工具执行"；或 `defaultTools` 没把 `RemediationTools` 注册进清单——查启动日志 Bean 装配）；闸门完全不生效（工具直接执行、无审批）→ 装饰器没成为全局 Bean（确认 `RemediationApprovalManager` 在 remediate 包内被扫描、且没有别的 `ToolCallingManager` Bean 抢注）；④ 拒绝后模型重试同一动作 → `rejected` 的 `returnDirect(true)` 漏写；⑤ RCA 工具被拦 → `REMEDIATION_TOOLS` 清单混入了非处置工具名。

---

### 步骤 6：验收矩阵与全篇回归

| # | 验收项 | 标准 | 验证出口 |
|---|--------|------|---------|
| 1 | 分级正确 | R1-R4 边界用例判定与预期一致（AUTO 判据与门、FORBIDDEN 阈值） | 步骤 1 `drill/classify` 四连 |
| 2 | 审批闭环 | 发起 → 挂起可查询 → 批准放行 / 拒绝终止 / 超时 Unavailable | 步骤 4 六连 |
| 3 | fail-closed | 超时/无人决策 → `Unavailable`，动作不执行；`decide` 非 ALLOW 一律按拒绝 | 步骤 4 ⑥ + 步骤 5 ④ |
| 4 | 闸门强制性 | 处置工具经 LLM 触发必过审批（绕过路径不存在：闸门在全局 ToolCallingManager，工具无法绕开它执行） | 步骤 5 ①-③ |
| 5 | 拒绝防绕过（ADR-414） | 拒绝后 Agent 不得重试同一动作（`returnDirect=true` 终止循环） | 步骤 5 ④ |
| 6 | 全量审计 | 每次审批 ASKED/DECIDED 成对可回放 | 步骤 4 ④ audit 端点 |
| 7 | 既有域零影响 | 02/03 篇非处置工具调用照常（闸门 continue 放行）；alert/rca 包零改动 | 步骤 5 ⑤ + git diff 核对项 |
| 8 | 学习态纪律 | 零新依赖（无 JDBC/Redis/K8s 客户端）；阻塞调用全在 boundedElastic（`request`/`chat` 两处 `subscribeOn`） | `mvn dependency:list`；代码核对项 |

## 5. 生产态升级（学习态不落地，讲解用）

> 以下替换在学习态**全部不引入依赖、不写代码**——判定逻辑（风险分级/审批三分支/fail-closed）不变，换的是执行面与审计的物理形态。

**① 执行面换真实基础设施**：`K8sClient.restart` 整方法替换为 kubectl/K8s Java API 调用（需引入 `io.kubernetes:client-java` 或经运维中台 HTTP API；阻塞调用包 `Mono.fromCallable(...).subscribeOn(boundedElastic)`）；`DeployClient` 接发布平台 API；`TrafficRouter` 接 mesh 流量管理；`flushCachePrefix` 抽出 Redis 客户端（旧稿 `CacheService` 接口的正名落点——`RemediationTools.flushCachePrefix` 执行段整方法替换为 `cacheClient.flush(keyPrefix)`）。

**② 审批审计换 PostgreSQL**（需在 pom.xml 添加 `spring-boot-starter-jdbc` + `org.postgresql:postgresql`）：`approval_audit(approval_id VARCHAR(64) PRIMARY KEY, session_id VARCHAR(64), tool_name VARCHAR(64), call_id VARCHAR(64), stage VARCHAR(16), detail TEXT, asked_at BIGINT, decided_at BIGINT)` + `(session_id, asked_at)` 索引——学习态内存 `ApprovalAudit` record 与 DDL 字段一一对应，`JdbcClient` 落库 + boundedElastic 桥接。

**③ 挂起表换 Redis 分布式审批**（需在 pom.xml 添加 `spring-boot-starter-data-redis`）：`CacheService` 整类替换为 Redis 实现（审批 token 带过期 = 超时语义；多实例部署下决策与执行可跨进程）。

**④ 风险参数动态化**：`RemediationAction` 的 impact 按工具入参动态计算（Pod 数/流量占比），"工具→风险参数注册表"从 `toAction` 的 switch 演进为配置化注册（风险参数变更不必改代码——v8 收官后接入 00 树 resilience 域的配置热更新形态）。

## 6. 本迭代的 ADR

| # | 决策 | 理由 |
|---|------|------|
| ADR-412 | 处置工具化 + ToolCallingManager 装饰器拦截 | 工具执行层是"意图→执行"的唯一稳定拦截点（Advisor 看不到工具执行时点，步骤 5） |
| ADR-413 | 渐进自主，默认停在"审批后执行"；fail-closed 超时即拒绝 | 自动化放大故障是真实事故（AWS/Cloudflare），保守优先（步骤 1 AUTO 判据 + 步骤 4 Unavailable） |
| ADR-414 | 拒绝后禁止重试（returnDirect 终止循环） | 消除"反复提交直到碰巧被批"的绕过面（步骤 5 `rejected`） |

### 6.1 本节核对（ADR 一致性）

- [ ] ADR-412 落点 = 步骤 5 `RemediationApprovalManager implements ToolCallingManager`；ADR-413 落点 = 步骤 1 AUTO 判据的保守取值 + 步骤 4 超时 `Unavailable`；ADR-414 落点 = 步骤 5 `rejected` 的 `returnDirect(true)`。
- [ ] 三条 ADR 与 [13-ADR架构决策记录 §3] 总账一致。

## 7. v4 的痛点（驱动下一迭代）

自动处置跑通了，但**长任务巡检暴露短板**：巡检任务（逐集群检查证书过期/配额/异常 Pod）要跑 30 分钟，中途值班切走、进程重启，任务就断了，重跑浪费资源。**巡检需要 Checkpoint + 断点恢复**。→ [05-长任务巡检.md](05-长任务巡检.md)

### 7.1 本节核对（痛点承接）

- [ ] "Checkpoint + 断点恢复"由 [05 §2] 的 Checkpoint 机制承接。
