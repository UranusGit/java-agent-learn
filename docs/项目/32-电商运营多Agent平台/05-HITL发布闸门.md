# 项目 32：电商运营多Agent平台 — 05-HITL发布闸门

> **定位**：给"对外发布"装上**人工闸门**——模型可以说"我要发布这条文案"（起意调 `publish_copy` 工具），但该工具被权限规则钉在 **ASK** 档：每次调用暂停等真人批准，批准动作经 `ConfirmResult` 恢复调用才真正执行。挂起的发布单进审批台（内存），审核员批/拒全程留痕。上一版痛点：审校意见没有强制力，发布仍然无闸门（接 [04 篇](04-会话记忆与上下文工程.md) §6 痛点 1）。
>
> **四问**：①新增了什么需求——发布动作三态管控（approve/reject 挂起）+ 审批台两个端点；②影响了哪些模块——新建 `publish/` 目录（工具 + 挂起存储）、`AgentConfig` 文案图纸挂 Toolkit 与权限规则、新建 `service/PublishGateService`、`OpsChatController` 增三个发布端点；③架构如何演进——"审校是建议"升级为"发布是闸门"：拦截点从业务代码前移到**框架权限层**（模型起意与工具执行之间的那道门，00 篇图 A 预言的位置）；④上一版痛点——`approvedSuggestion=false` 拦不住人手（[03 篇](03-协作流水线与产物交接.md) §6）。
>
> 「遇到阻塞？→ [教程 26-AgentScopeJava框架/06-权限系统与HITL §2/§4]（规则三层与确认流）、[教程 26-AgentScopeJava框架/04-工具系统全解 §2]（@Tool 注册）」

## 1. 开工推演：一条文案的放行之旅

小林对文案 Agent 说"这条保温杯文案发布到详情页"。文案 Agent 推理后**起意**调用 `publish_copy` 工具（参数：文案内容与渠道）——但这个工具在权限规则里是 ASK 档：**执行前必须问人**。框架发出确认请求（`RequireUserConfirmEvent`，带待确认的工具调用明细），Agent 原地暂停（`generateReason=PERMISSION_ASKING`）；我们的服务把这次待确认登记进**挂起清单**，返回小林"已提交审批"。审核员打开审批台看到这条单子（工具名、入参、发起人），点"批准"——系统用 `ConfirmResult` 恢复调用，工具这才真正执行（写进发布台账）；点"拒绝"——拒绝结果回给模型，Agent 可以换路（比如改一版再来）。

**三个关键认识**先立住：

1. **闸门的位置在框架权限层，不在业务代码**（00 篇 §3 图 A 的预言兑现）：不是"Controller 里 if 一下"，是"每次工具执行前必过的那道门"——绕不开，因为工具执行本来就必经这里；
2. **审批粒度是"这一次调用"**（ADR-3403 在 34 项目的原话，本项目同理）：批的是"这次调用带这些参数"，不是"publish_copy 永久放行"——下次调用重新问；
3. **恢复调用用的还是同一身份**：挂起时记录 `(userId, sessionId)`，批准后用**同一图纸 + 同一身份**重建实例恢复——快照还在存储里，Agent 记得自己暂停在哪（00 篇 §1.2"实例可丢状态长存"的实战兑现）。

| 角色 | 真实组件（出现步骤） | 一句话职责 |
|---|---|---|
| 发布工具 | `PublishTools.publish_copy`（步骤 1） | 发布动作本体：写发布台账 |
| 权限规则 | `permissionContext` ASK 规则（步骤 2） | publish_copy 每次调用必问人 |
| 挂起清单 | `PendingPublishStore`（步骤 1） | 待审批单的内存台账 |
| 闸门服务 | `PublishGateService`（步骤 3） | 流式捕获确认事件 / 恢复调用 |
| 审批台 | 三个端点（步骤 4） | 提交发布 / 查挂起 / 批准拒绝 |

### 1.1 本篇建成什么：结构总览

```
demo.demo32
├── ApplicationDemo32.java               # 00 篇已建（零改动）
├── config/
│   └── AgentConfig.java                # 步骤 2：publishToolkit Bean + 文案图纸挂 Toolkit 与 ASK 规则
├── publish/                             # 本篇新建：发布域（工具 + 挂起单——一个语义域的角色聚合）
│   ├── PublishTools.java               # 步骤 1：publish_copy 工具（@Tool）
│   └── PendingPublishStore.java        # 步骤 1：挂起单内存台账（含 PendingPublish record）
├── controller/
│   └── OpsChatController.java          # 步骤 4：增发布三端点（/publish 系列）
└── service/
    └── PublishGateService.java         # 步骤 3：捕获确认事件 + ConfirmResult 恢复
```

> `publish/` 目录归档依据（00 篇 §7 双层结构第二层）：发布域聚集**两个语义同域的角色**（工具 + 挂起存储），类名 `PublishTools`/`PendingPublishStore` 不带第一层固定后缀词（`Tools`/`Store` 不在 Controller/Service/Config 的固定词表内）——聚合目录的命名公式"业务+角色"成立。

### 1.2 本篇接口与数据流转全景

**图 ① HITL 发布闸门全流程时序图** —— 从模型起意到人工放行的完整闭环。

```mermaid
sequenceDiagram
    autonumber
    participant X as 小林 curl
    participant PG as PublishGateService
    participant AG as 文案 Agent 实例
    participant PM as 权限闸（ASK 规则）
    participant ST as PendingPublishStore
    participant R as 审核员 curl

    X->>PG: POST /publish（发布指令）
    PG->>AG: Flux.using + streamEvents(指令, 身份)
    AG->>AG: 推理 → 起意调 publish_copy
    AG->>PM: 工具执行前权限判定
    PM-->>AG: ASK（命中 ask 规则）
    AG-->>PG: RequireUserConfirmEvent（工具名+入参）
    Note over AG: 暂停：generateReason=PERMISSION_ASKING
    PG->>ST: 登记挂起单（id/身份/工具/入参）
    PG-->>X: 200 挂起回执（pendId）
    R->>ST: GET /publish/pending（查单）
    R->>PG: POST /publish/{id}/decision（approve）
    PG->>AG: 恢复调用：ConfirmResult 附 metadata
    AG->>PM: 重新判定（确认结果在场）
    PM-->>AG: 放行 → 工具执行（写发布台账）
    AG-->>PG: 继续推理 → 最终回复
    PG-->>R: 200 发布完成回执
```

**连线怎么读**：第 5-7 步是闸门的**心脏**——权限判定发生在框架内部（工具执行前的必经点），`RequireUserConfirmEvent` 把"待确认什么"完整带出来；第 12-14 步是**恢复**——确认结果附在新调用的 metadata 里，框架据此放行。注意第 11 步审核员**不经 Agent**：审批台读的是挂起清单，不是对话。

---

**图 ② 三态与两清单数据图** —— 发布请求的三个出口与两份台账。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    REQ["发布指令<br/>（文案 Agent 场景）"] --> AG
    AG["模型起意<br/>publish_copy(内容, 渠道)"] --> PERM{"权限闸"}
    PERM -->|"ASK（默认命中）"| PEND["挂起单<br/>PendingPublishStore"]
    PEND -->|"approve"| EXEC["工具执行<br/>发布台账 +status=PUBLISHED"]
    PEND -->|"reject"| DENY["拒绝结果回模型<br/>可换路重试"]
    PERM -->|"allow（无此配置——<br/>发布工具永远问人）"| NOWHERE["（不存在此出口）"]
    EXEC --> DONE["发布完成回执"]

    style PEND fill:#fff9c4
    style PERM fill:#ffe0b2
    style EXEC fill:#f7f9f4
    style DENY fill:#f0f0f0
    style DONE fill:#eef7ee
```

**这张图最该记住的一处**：`allow` 出口被**故意画成不存在**——发布工具只有"问人后执行"与"问人后被拒"两条路，`allow` 规则永远不给它配（**闸门类工具的规则纪律**：一旦有人顺手加了 allow 规则，整个 HITL 就是摆设；09 篇 ADR 会把这条钉死）。

---

**图 ③ 单次请求全流程数据图** —— 拿"批准"这条 curl 走完恢复调用的数据旅程。

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}", "flowchart": { "curve": "natural","wrappingWidth": 400, "nodeSpacing": 12, "rankSpacing": 30, "subGraphTitleMargin": {"top": 10, "bottom": 24}}}}%%
flowchart TB
    subgraph ASM["装配期（启动时一次性 · 之后只读）"]
        direction TB
        YML["✍ 无新增键"]
        T["⚙ publishToolkit<br/>registerTool(PublishTools)"]
        P["⚙ PermissionContextState<br/>addAskRule(publish_copy, ASK)"]
        B["⚙ copyAgentBuilder<br/>+toolkit +permissionContext"]
        T --> B
        P --> B
    end

    CUR(["起点 · 审核员的批准 curl<br/>curl -s -X POST http://localhost:8081/demo32/ops/publish/pend-1/decision<br/>-H #quot;Content-Type: application/json#quot;<br/>-d #quot;#123;decision: approve, note: 文案OK#125;#quot;"])

    C1["① 🔌 PublishGateService.decide<br/>查挂起单 → ConfirmResult(true, toolCall)"]
    C2["② 🔌 恢复调用<br/>UserMessage.builder()<br/>.metadata(METADATA_CONFIRM_RESULTS)"]
    C3["③ ⚙ 同一图纸 build 新实例<br/>身份 = 挂起单记录的 (userId, sessionId)"]
    C4["④ ⚙ 快照读回<br/>Agent 记得暂停在哪"]
    C5["⑤ ⚙ 权限重判<br/>确认结果在场 → 放行"]
    C6["⑥ 🟪 PublishTools.publish_copy 执行<br/>写发布台账"]
    END(["终点 · 审核员终端<br/>#123;status: COMPLETED,<br/>reply: 文案已发布到详情页…#125;"])

    CUR --> C1
    C1 -->|"确认结果入 metadata"| C2
    C2 -->|"同身份重建"| C3
    C3 -->|"凭身份读"| C4
    C4 --> C5
    C5 -->|"放行"| C6
    C6 --> END

    style CUR fill:#f5f5f5
    style C1 fill:#f7f9f4
    style C2 fill:#f7f9f4
    style C3 fill:#eef3fb
    style C4 fill:#eef3fb
    style C5 fill:#eef3fb
    style C6 fill:#f3eefa
    style END fill:#f0f0f0
    style YML fill:#eef3fb
    style T fill:#eef3fb
    style P fill:#eef3fb
    style B fill:#eef3fb
```

**顺着图 ③ 走一遍**：① 审批服务查单、构造确认结果 → ② 结果附进恢复消息的 metadata → ③④ **同一图纸 + 同一身份**重建实例、快照读回（Agent 记得自己暂停在哪一步）→ ⑤ 权限重判时确认结果在场，放行 → ⑥ 工具真正执行。**"实例可丢、状态长存"在这里完成它的企业级亮相**：挂起可能持续几小时，实例早就关了——恢复靠的是存储里的快照，不是内存里的对象。

## 2. 动手前：工程基线确认

04 篇终态之上增量。确认两点：

1. 04 篇验收全绿（压缩与记忆在跑）
2. 概念对表：**权限三态** ALLOW/DENY/ASK 与**五模式**（本篇用 DEFAULT 模式 + 一条 ask 规则）——[教程 26/06 §1/§2]

## 3. 步骤流（抄一步、跑一步）

### 步骤 1：发布工具与挂起清单

**步骤进度 · 步骤 1/4**：先造"被闸的东西"与"挂起的账本"。

**三问**：①干什么——`publish_copy` 是发布动作本体（执行=写发布台账）；`PendingPublishStore` 是待审批单的内存账本；②为什么此刻——闸门拦的就是它俩参与的流程；③为什么这么写——**工具执行体极简**（写台账返回确认文本——学习态不碰真实渠道，00 篇非目标第 1 条）；**`readOnly=false` 显式**（发布是写操作，与 34 项目巡检工具的只读形成对照——权限闸按声明分流的两侧样本）；**挂起单记录完整身份**（userId/sessionId/toolCall——恢复调用的全部依据，少一样恢复就瞎）。

`demo/demo32/publish/PublishTools.java`：

```java
package demo.demo32.publish;

import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;

/**
 * 发布工具 —— 发布动作本体：只有权限闸放行后才执行（HITL 闸门的被拦对象）。
 * 执行体 = 写发布台账（内存）——学习态不碰真实渠道（00 篇非目标 1）；生产态升级 = 电商平台 API。
 */
public class PublishTools {

    /** 发布台账：工具执行即落账（ConcurrentHashMap——审批并发下安全）。 */
    public record PublishRecord(String id, String content, String channel, Instant at) {}

    private final Map<String, PublishRecord> ledger = new ConcurrentHashMap<>();
    private final java.util.concurrent.atomic.AtomicLong seq = new java.util.concurrent.atomic.AtomicLong();

    @Tool(
            name = "publish_copy",
            description = "把一段营销文案发布到指定渠道。参数 channel 取值：detail_page（商品详情页）。",
            readOnly = false,           // 写操作：与只读工具对照——权限分流按声明走
            concurrencySafe = false)    // 发布不可并发：同一文案重复发布要防
    public String publishCopy(
            @ToolParam(name = "content", description = "要发布的文案正文")
            String content,
            @ToolParam(name = "channel", description = "发布渠道：detail_page")
            String channel) {
        PublishRecord rec = new PublishRecord(
                "pub-" + seq.incrementAndGet(), content, channel, Instant.now());
        ledger.put(rec.id(), rec);
        return "已发布，发布号 " + rec.id() + "（渠道 " + channel + "）";
    }

    /** 台账快照：查询出口用（发布是否真的发生过，以台账为准）。 */
    public java.util.List<PublishRecord> ledgerSnapshot() {
        return java.util.List.copyOf(ledger.values());
    }
}
```

`demo/demo32/publish/PendingPublishStore.java`：

```java
package demo.demo32.publish;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import io.agentscope.core.message.ToolUseBlock;

import org.springframework.stereotype.Component;

/**
 * 挂起单台账 —— 待审批发布的内存账本。
 * 一条挂起单 = 恢复调用的全部依据：身份（userId/sessionId）+ 待确认的 toolCall——少一样恢复就瞎。
 */
@Component
public class PendingPublishStore {

    /** 挂起单：谁（身份）想调什么（toolCall），等谁批。 */
    public record PendingPublish(
            String id,               // 挂起单号（审批台与恢复调用的握手键）
            String userId,           // 发起人身份——恢复调用按它重建 ctx
            String sessionId,        // 发起会话——快照寻址的另一半
            String toolName,         // 待确认工具名（审批台展示）
            String toolInput,        // 待确认入参（审批台展示：批的是什么参数）
            Instant at) {}           // 挂起时间

    private final Map<String, PendingPublish> pending = new ConcurrentHashMap<>();
    private final AtomicLong seq = new AtomicLong();

    /** 登记挂起：确认事件带出的 toolCall 与身份一并入账。 */
    public PendingPublish register(String userId, String sessionId, ToolUseBlock toolCall) {
        PendingPublish p = new PendingPublish(
                "pend-" + seq.incrementAndGet(), userId, sessionId,
                toolCall.getName(), String.valueOf(toolCall.getInput()), Instant.now());
        pending.put(p.id(), p);
        return p;
    }

    /** 取单并出账（批准/拒绝后挂起单消费掉——防止重复审批）。 */
    public Optional<PendingPublish> take(String id) {
        return Optional.ofNullable(pending.remove(id));
    }

    /** 挂起清单快照：审批台列表出口。 */
    public List<PendingPublish> snapshot() {
        return List.copyOf(pending.values());
    }
}
```

**✅ 立即验证**：

```bash
mvn clean compile
```

预期输出：`BUILD SUCCESS`。失败排查：`ToolUseBlock` 找不到 → import `io.agentscope.core.message.ToolUseBlock`（[教程 26/02 §2] 的工具调用块类型）。

**一问自查**：挂起单为什么要存 `toolInput` 的字符串化副本而不只存 toolCall 引用？（答：**审批台要展示**"批的是什么参数"——审核员的决策对象是"这次调用带这些参数"（ADR-3403 同款逻辑），入参不可见就退化成盲批工具名。）

### 步骤 2：图纸挂接——Toolkit 与 ASK 规则

**步骤进度 · 步骤 2/4**：把工具与权限规则挂上文案图纸。

**三问**：①干什么——`publishToolkit` Bean 注册 PublishTools；文案图纸增 `.toolkit(...)` 与 `.permissionContext(...)`（一条 ask 规则）；②为什么此刻——工具与规则都就绪；③为什么这么写——**ask 规则四字段照规范**（`new PermissionRule("publish_copy", null, PermissionBehavior.ASK, "userSettings")`——`ruleContent=null` = 该工具全部调用都问，不留参数级后门）；**mode 用 DEFAULT**（未命中规则的调用都要确认——默认最安全，业务工具日后按需加 allow 白名单，而 publish_copy 的 ask 永远在）；**规则纪律写成注释钉死**：发布工具永不配 allow。

在 `demo/demo32/config/AgentConfig.java` 中：常量区追加发布工具描述（无新增常量——工具自带 description，跳过）；`copyAgentBuilder` Bean **整方法替换**（相对 04 篇终态：增 toolkit 与 permissionContext 两个参数及挂接）：

```java
    /** ★ 本步新增：发布工具箱——PublishTools 注册（文案 Agent 的"发布的手"）。 */
    @Bean
    public demo.demo32.publish.PublishTools publishTools() {
        return new demo.demo32.publish.PublishTools();
    }

    /** ★ 本步新增：发布权限上下文——publish_copy 永远 ASK（HITL 闸门的规则面）。 */
    @Bean
    public io.agentscope.core.permission.PermissionContextState publishPermissionContext() {
        return io.agentscope.core.permission.PermissionContextState.builder()
                .mode(io.agentscope.core.permission.PermissionMode.DEFAULT)   // 未命中规则的调用一律要确认：最安全底座
                .addAskRule("publish_copy",
                        new io.agentscope.core.permission.PermissionRule(
                                "publish_copy",
                                null,   // ruleContent=null = 该工具的全部调用都问——不留"某类参数免批"的后门
                                io.agentscope.core.permission.PermissionBehavior.ASK,
                                "userSettings"))
                .build();
        // ⚠️ 规则纪律（ADR-3214）：publish_copy 永不配 allow 规则——闸门类工具只有"问人后执行/问人后被拒"两条路。
    }

    /** ★ 本步修改：文案图纸挂工具箱与权限上下文（相对 04 篇终态增两参数两行）。 */
    @Bean
    public HarnessAgent.Builder copyAgentBuilder(
            OpenAIChatModel chatModel,
            io.agentscope.harness.agent.memory.compaction.CompactionConfig compactionConfig,
            io.agentscope.harness.agent.memory.MemoryConfig memoryConfig,
            demo.demo32.publish.PublishTools publishTools,                                  // ★ 本步修改：增注入
            io.agentscope.core.permission.PermissionContextState publishPermissionContext) { // ★ 本步修改：增注入
        io.agentscope.core.tool.Toolkit toolkit = new io.agentscope.core.tool.Toolkit();   // ★ 本步新增
        toolkit.registerTool(publishTools);                                                 // ★ 本步新增
        return HarnessAgent.builder()
                .name("copy-agent")
                .agentId("copy-agent")
                .sysPrompt(COPY_SYSTEM)
                .model(chatModel)
                .workspace(Path.of("./workspace/copy"))
                .compaction(compactionConfig)
                .memory(memoryConfig)
                .toolkit(toolkit)                                    // ★ 本步新增：发布的手
                .permissionContext(publishPermissionContext);        // ★ 本步新增：发布必问人
    }
```

**✅ 立即验证**（重启应用）：

```
Started ApplicationDemo32 in 3.4 seconds
Netty started on port 8081
```

失败排查：启动正常但发布不问人 → 图纸是否真挂了 `permissionContext`（本步替换是否漏行）；`PermissionRule` 构造报错 → 四参顺序（toolName/ruleContent/behavior/source）。

**一问自查**：为什么 Toolkit 在 Bean 方法体内 new，而不是独立 Bean？（答：**工具箱是图纸的私有财产**——工具注册表在构建时复制（[教程 26/04 §7]），它不属于"全应用共享一份"的语义；Model/PermissionContextState 共享是因为它们无构建期复制语义。归属跟着生命周期语义走。）

### 步骤 3：PublishGateService——捕获挂起与恢复调用

**步骤进度 · 步骤 3/4**：闸门服务的两半：捕获（流式收事件、登记挂起）与恢复（ConfirmResult 附 metadata 重调）。

**三问**：①干什么——`publish` 跑一轮文案 Agent 流式调用：捕获到确认事件就登记挂起并返回"挂起回执"，正常完成就返回回答；`decide` 取单、构造确认结果、恢复调用；②为什么此刻——图纸带闸了，差消费端；③为什么这么写——**捕获用 `collectList` 收完事件再判断**（学习态最直白的形态：发布单不需要逐帧 UI）；**恢复的三个要素**（[教程 26/06 §4] 确认流口径）：同一图纸（Agent 记得宪法与工具）、同一身份（快照寻址）、确认结果附 `Msg.METADATA_CONFIRM_RESULTS` 常量键；**拒绝也走同一恢复通道**（`ConfirmResult(false, tc)`——拒绝结果回给模型，它可见并可换路）。

`demo/demo32/service/PublishGateService.java`：

```java
package demo.demo32.service;

import java.util.List;
import java.util.Map;

import demo.demo32.publish.PendingPublishStore;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.ConfirmResult;
import io.agentscope.core.event.RequireUserConfirmEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.UserMessage;
import io.agentscope.harness.agent.HarnessAgent;

import org.springframework.stereotype.Service;

import reactor.core.publisher.Mono;

/**
 * 发布闸门服务 —— 两半职责：捕获（流式收事件、登记挂起）与恢复（确认结果附 metadata 重调）。
 * 恢复三要素（教程 26/06 §4）：同一图纸 + 同一身份 + METADATA_CONFIRM_RESULTS 常量键。
 */
@Service
public class PublishGateService {

    /** 发布请求的两种结局：挂起（等审批）或完成（没触发发布/已批准后的最终回复）。 */
    public record PublishOutcome(String status, String pendId, String reply) {}

    private final HarnessAgent.Builder copyAgentBuilder;
    private final PendingPublishStore pendingStore;

    public PublishGateService(HarnessAgent.Builder copyAgentBuilder, PendingPublishStore pendingStore) {
        this.copyAgentBuilder = copyAgentBuilder;
        this.pendingStore = pendingStore;
    }

    /** 发起发布：跑一轮文案 Agent，捕获确认事件即挂起。 */
    public Mono<PublishOutcome> publish(String userId, String sessionId, String instruction) {
        RuntimeContext ctx = RuntimeContext.builder()
                .userId(userId)
                .sessionId(sessionId)
                .build();
        return Mono.using(
                        copyAgentBuilder::build,
                        agent -> agent.streamEvents(new UserMessage(instruction), ctx).collectList(),
                        HarnessAgent::close)
                .map(events -> {
                    // 收完全部事件再判断：学习态直白形态（发布单不需要逐帧 UI）
                    return events.stream()
                            .filter(RequireUserConfirmEvent.class::isInstance)
                            .map(RequireUserConfirmEvent.class::cast)
                            .findFirst()
                            .map(confirm -> {
                                // 挂起：登记（工具调用列表取第一个——publish_copy 单工具场景）
                                var pending = pendingStore.register(
                                        userId, sessionId, confirm.getToolCalls().get(0));
                                return new PublishOutcome("PENDING", pending.id(), "发布请求已提交审批");
                            })
                            .orElseGet(() -> {
                                // 没触发发布：返回 Agent 的正常回答
                                String reply = events.stream()
                                        .filter(e -> e instanceof io.agentscope.core.event.TextBlockDeltaEvent)
                                        .map(e -> ((io.agentscope.core.event.TextBlockDeltaEvent) e).getDelta())
                                        .reduce("", String::concat);
                                return new PublishOutcome("COMPLETED", null, reply);
                            });
                });
    }

    /** 审批决策：构造确认结果、恢复调用——放行则工具执行，拒绝则模型收到拒绝并可换路。 */
    public Mono<PublishOutcome> decide(String pendId, boolean approve, String note) {
        return pendingStore.take(pendId)
                .map(pending -> {
                    // 重建身份：挂起单里存的就是恢复的全部依据
                    RuntimeContext ctx = RuntimeContext.builder()
                            .userId(pending.userId())
                            .sessionId(pending.sessionId())
                            .build();
                    // 待确认的 toolCall 从挂起信息还原：确认结果需要 ToolUseBlock 对象——
                    // 由 toolName + toolInput 重建（学习态单工具场景，input 存的是字符串化入参）
                    var toolCall = rebuildToolCall(pending);
                    List<ConfirmResult> results =
                            List.of(new ConfirmResult(approve, toolCall));
                    UserMessage resume = UserMessage.builder()
                            .metadata(Map.of(Msg.METADATA_CONFIRM_RESULTS, results))   // 约定常量键（javap 实证）
                            .build();
                    return Mono.using(
                                    copyAgentBuilder::build,
                                    agent -> agent.call(List.of(resume), ctx).map(Msg::getTextContent),
                                    HarnessAgent::close)
                            .map(reply -> new PublishOutcome("COMPLETED", pendId,
                                    (approve ? "已批准：" : "已拒绝：") + note + "｜" + reply));
                })
                .orElse(Mono.just(new PublishOutcome("NOT_FOUND", pendId, "挂起单不存在或已被处理")));
    }

    /** 由挂起单还原 ToolUseBlock（学习态：name+input 两要素足够；生产态持久化完整块）。 */
    private io.agentscope.core.message.ToolUseBlock rebuildToolCall(PendingPublishStore.PendingPublish p) {
        return io.agentscope.core.message.ToolUseBlock.builder()
                .id(p.id())                       // 用挂起单号当调用 id：审批链路可追溯
                .name(p.toolName())
                .input(p.toolInput())
                .build();
    }
}
```

> **⚠️ `ToolUseBlock` 的重建签名以你本地 javap 为准**：`builder().id/name/input` 的方法名若与 2.0.3 实际不符（例如 `input` 收的是结构化对象而非字符串），按 `javap -classpath <harness/core jar> io.agentscope.core.message.ToolUseBlock` 的真实签名微调——**铁律 0 的现场执行**：任何拿不准的重建细节，一条 javap 命令见真章；本篇正文给的是结构方向，签名以 jar 为准。

**✅ 立即验证**：

```bash
mvn clean compile
```

预期输出：`BUILD SUCCESS`。

**一问自查**：`decide` 里为什么用 `take`（取单并出账）而不是"读一下再删"？（答：**审批并发的竞态**——两个人同时批同一单，"读再删"会放行两次；`ConcurrentHashMap.remove` 的原子语义保证一单只被消费一次。）

### 步骤 4：审批台三端点

**步骤进度 · 步骤 4/4**：把闸门服务暴露成接口。

**三问**：①干什么——`POST /publish`（发起）、`GET /publish/pending`（查单）、`POST /publish/{id}/decision`（批/拒）；②为什么此刻——服务就绪；③为什么这么写——**decision 的请求体是 record**（`DecisionReq(decision, note)`，Jackson 反序列化零手写 JSON）；**decision 值用字符串约束**（"approve"/"reject" 两值显式校验，不用 boolean——审批记录里 `decision` 字段要人能读懂）；**发布台账查询出口**顺手带上（`GET /publish/ledger`——"发布真的发生了吗"以台账为准，闭环的最后一块）。

在 `demo/demo32/controller/OpsChatController.java` 中**追加**（类内新增字段与方法；构造器同步加参）：

```java
    // ★ 本步新增字段与构造器参数
    private final PublishGateService publishGate;
    private final demo.demo32.publish.PendingPublishStore pendingStore;
    private final demo.demo32.publish.PublishTools publishTools;

    public OpsChatController(IntentRouterService router,
                             PublishGateService publishGate,                          // ★ 本步新增
                             demo.demo32.publish.PendingPublishStore pendingStore,    // ★ 本步新增
                             demo.demo32.publish.PublishTools publishTools) {         // ★ 本步新增
        this.router = router;
        this.publishGate = publishGate;
        this.pendingStore = pendingStore;
        this.publishTools = publishTools;
    }

    /** ★ 本步新增：发起发布——文案 Agent 场景的发布指令入口（流式捕获确认事件）。 */
    @PostMapping("/publish")
    public Mono<PublishGateService.PublishOutcome> publish(@RequestParam String userId,
                                                           @RequestParam String sessionId,
                                                           @RequestBody String instruction) {
        return publishGate.publish(userId, sessionId, instruction);
    }

    /** ★ 本步新增：审批台——挂起清单。 */
    @GetMapping("/publish/pending")
    public java.util.List<demo.demo32.publish.PendingPublishStore.PendingPublish> pending() {
        return pendingStore.snapshot();
    }

    /** ★ 本步新增：审批决策请求体（record + Jackson，零手写 JSON）。 */
    public record DecisionReq(String decision, String note) {}

    /** ★ 本步新增：批准/拒绝——ConfirmResult 恢复调用。 */
    @PostMapping("/publish/{id}/decision")
    public Mono<PublishGateService.PublishOutcome> decide(@PathVariable String id,
                                                          @RequestBody DecisionReq req) {
        boolean approve = switch (req.decision() == null ? "" : req.decision()) {
            case "approve" -> true;
            case "reject" -> false;
            default -> throw new IllegalArgumentException("decision 仅支持 approve/reject");
        };
        return publishGate.decide(id, approve, req.note());
    }

    /** ★ 本步新增：发布台账——发布是否真的发生，以台账为准（闸门闭环的最后一块）。 */
    @GetMapping("/publish/ledger")
    public java.util.List<demo.demo32.publish.PublishTools.PublishRecord> ledger() {
        return publishTools.ledgerSnapshot();
    }
```

> **import 增量**：`PublishGateService`/`PathVariable` 两个 import 补进 Controller 头部。

**考考它**：全链路走一遍——发指令 → 挂起 → 查单 → 批准 → 查台账。

**✅ 立即验证**（重启应用后，四连发）：

```bash
# ① 发起发布：返回挂起回执
curl -s -X POST "http://localhost:8081/demo32/ops/publish?userId=xiaolin&sessionId=g1" \
  -H "Content-Type: text/plain" \
  -d "把这段文案发布到详情页：静置于案，温热十二时辰。480ml 容量，12 小时长效保温（示例值）。"
# 预期输出（PENDING + pendId——工具被闸住没执行）：
# {"status":"PENDING","pendId":"pend-1","reply":"发布请求已提交审批"}

# ② 此刻查台账：应该是空的（没批准就没有发布）
curl -s "http://localhost:8081/demo32/ops/publish/ledger"
# 预期输出：
# []

# ③ 审核员批准
curl -s -X POST "http://localhost:8081/demo32/ops/publish/pend-1/decision" \
  -H "Content-Type: application/json" \
  -d '{"decision":"approve","note":"文案合规，放行"}'
# 预期输出（恢复调用 → 工具执行 → Agent 收尾）：
# {"status":"COMPLETED","pendId":"pend-1","reply":"已批准：文案合规，放行｜已发布，发布号 pub-1（渠道 detail_page）…"}

# ④ 再查台账：发布落账
curl -s "http://localhost:8081/demo32/ops/publish/ledger" | head -c 150
# 预期输出（一条记录）：
# [{"id":"pub-1","content":"静置于案…","channel":"detail_page","at":"2026-10-31T…"}]
```

失败排查：①直接 COMPLETED 没挂起 → 模型没起意调工具（指令要明确"发布"）或权限规则没挂上（回查步骤 2）；③报"挂起单不存在" → ①返回的 pendId 抄错；③后台账仍空 → ConfirmResult 的 metadata 键名不对（javap 核对 `Msg.METADATA_CONFIRM_RESULTS`）；重复批准报 NOT_FOUND → 正常（take 出账后不可重复审批）。

**一问自查**：②的空台账证明什么？（答：**闸门真的拦住了执行**——模型起意 ≠ 执行；挂起期间世界上没有发生任何发布。这就是"起意与执行之间必须有一道门"的运行期证明。）

## 4. 验收标准（v5 收口）

| # | 验收项 | 标准 |
|---|--------|------|
| 1 | 挂起必现 | 发布类指令 100% 返回 PENDING（模型起意调工具时闸门必拦） |
| 2 | 批前零副作用 | 挂起期间发布台账恒空（步骤 4 ②） |
| 3 | 批准即执行 | approve 后台账出现对应记录，回复含发布号（步骤 4 ③④） |
| 4 | 拒绝可换路 | reject 后 Agent 收到拒绝结果（回复不含发布号，台账恒空） |
| 5 | 一单一批 | 重复决策返回 NOT_FOUND（take 原子出账） |

## 5. 本迭代的 ADR 落点

| 关联 ADR | 在 v5 的落点 |
|----------|-------------|
| ADR-3204（发布必过 HITL，审校通过≠放行） | ask 规则 + 挂起台账 + ConfirmResult 恢复（步骤 2/3）——本篇是它的完整实现 |
| 新增 ADR-3214 | 发布工具永不配 allow 规则（闸门类工具只有两条路），见 09 篇总账 |
| 新增 ADR-3215 | 审批粒度 = 单次调用（参数可见、一单一批），见 09 篇总账 |

完整总账见 [09-ADR架构决策记录.md](09-ADR架构决策记录.md)。

## 6. v5 的痛点（演进的真实驱动力）

跑通一周后，财务的问题终于有了实感：

1. **每次发布前后花了多少钱没人说得清**——分类、文案、审校、恢复调用，一条链四段模型调用，成本归因缺位（v6 解决：MODEL_CALL_END 事件的台账）

## 7. 合上书之前

**一句话带走**：**闸门的位置在框架权限层，恢复的依据在存储快照里——挂起几小时后批准照样能续上，靠的从来不是内存里的对象。**

**合上书自测**：

1. 为什么发布工具永不配 allow 规则？（回看图 ②：闸门类工具只有两条路）
2. 恢复调用的三要素是什么？（回看步骤 3 三问 ③：同一图纸/同一身份/确认结果附常量键）
3. 挂起单里为什么必须存身份与入参？（回看步骤 1 三问 ③：恢复的全部依据 + 审批的对象是参数）
4. `take` 与"读再删"的差异会出什么事？（回看步骤 3 自查：双人并发批同一单会放行两次）
5. 拒绝之后模型为什么还能继续？（回看步骤 3：拒绝结果回给模型，LLM 可见可换路）

**下一钩子**：闸门立住了，每条链四段模型调用的花销账也该算清了——下一版把 MODEL_CALL_END 事件接进台账，按 Agent 归因（[06-可观测与成本治理.md](06-可观测与成本治理.md)）。

## 8. 全篇回归验证

**前置条件**：步骤 1-4 各步验证均通过。

| # | 操作 | 预期（PASS 判据） |
|---|------|------------------|
| 1 | `mvn clean compile` | `BUILD SUCCESS` |
| 2 | v4 冒烟重放 | 压缩与记忆仍正常（挂 toolkit 未破坏治理管线） |
| 3 | 挂起-批准链路复验 | 全链路行为与步骤 4 一致（闸门稳定） |
| 4 | 拒绝路径复验 | reject 后台账恒空、回复带拒绝语义 |

失败排查：①挂 toolkit 后普通文案请求变慢 → 工具 Schema 进了 Prompt（正常、一次性的）；②批准后回复不含发布号 → 恢复调用身份错（挂起单身份与 ctx 核对）；③发布台账并发写坏 → publishTools 是否被注册成多实例（Bean 单例核对）。

→ [06-可观测与成本治理.md](06-可观测与成本治理.md)

## 变更史

- 2026-10-31：初版（AgentScope 2.0.3 实证基线：`PermissionRule` 四参 record/`PermissionContextState.builder().mode/addAskRule`/`builder.permissionContext(...)`/`RequireUserConfirmEvent.getToolCalls()`/`ConfirmResult(confirmed, toolCall)`/`Msg.METADATA_CONFIRM_RESULTS` 全按本地 jar javap 与 [教程 26-AgentScopeJava框架/06 篇] 口径；`ToolUseBlock` 重建签名标注以本地 javap 复核为准）。
