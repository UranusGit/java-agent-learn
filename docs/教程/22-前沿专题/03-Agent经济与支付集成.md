# Agent 经济与支付集成
> **定位**：当 Agent 从"回答问题"走向"花钱办事"——替用户下单、按次购买工具服务、机器对机器结算。本文讲授权模型（预算内自动/超限人工）、支付轨道选型（传统 PSP vs 加密稳定币 vs x402 协议）、支付工具的工程实现（幂等/限额/审计/退款）、风险面（欺诈/误购/滥用）。本文是 [前沿 09-Agent经济与支付] 的教程锚点（前沿篇讲协议生态趋势，本文讲企业工程落地）。
>
> **读者画像**：要给 Agent 加交易能力（哪怕只是"按次付费调用第三方工具"）的 Java 工程师；评估"机器自主花钱"风险边界的架构师。
>
> **前置阅读**：[教程 00-Agent基础与核心/03-工具调用]；[教程 11-企业级架构主干/09-Human-in-the-Loop与审批流]（超限审批的机制底座）；[教程 11-企业级架构主干/04-工具执行可观测与审计]（交易审计）。
>
> **版本基准**：Spring Boot 4.1 + Spring AI 2.0；x402 等新兴协议以 [前沿 09] 调研为准（本文只讲与协议无关的工程结构）。


## 1. 为什么 Agent 支付是不同的问题

传统支付有人在环（点击确认的是人）；Agent 支付的三个新变量：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    subgraph DIFF["Agent 支付的三个新变量"]
        V1["无人确认：决策链是 LLM 概率输出<br/>→ 错误购买不是 bug 是常态尾部"]
        V2["机器速度：毫秒级连续下单<br/>→ 循环/失控 = 真金白银的 DoS"]
        V3["机器身份：谁授权、谁买单、给谁开发票<br/>→ 需要机器身份与预算体系"]
    end
    DIFF --> CONCLUSION["工程结构：授权前置 + 幂等打底 +<br/>限额熔断 + 全程审计"]

    style CONCLUSION fill:#c8e6c9
```

## 2. 授权模型：预算的三道闸

| 闸 | 机制 | 触发 |
|----|------|------|
| ① 预算内自动 | 单笔 ≤ 阈值 且 日累计 ≤ 额度 → 直接执行 | 小额高频（按次工具付费） |
| ② 超限 HITL | 单笔超阈值 或 首次向新收款方付款 → 挂起审批（[教程 11-企业级架构主干/09-Human-in-the-Loop与审批流] 的 ToolCallback 包装方案直接复用） | 中额/新商户 |
| ③ 硬熔断 | 日预算耗尽 / 异常频率（1 分钟 >N 笔）→ 拒绝并告警 | 兜底（[教程 11-企业级架构主干/08-成本治理与Token计量] 预算熔断的资金版） |

额度是**租户/用户级全局状态**：分布式存储 + 原子扣减（Redis Lua 预扣+冲正，[教程 11-企业级架构主干/08-成本治理与Token计量] 深化点同款），不是单机计数。

### 2.1 两段式额度闸：预扣 → 结算 → 冲正

"原子扣减"在工程上落地为资金台账经典的**两段式**：动作发生时真实成本还未知（按 token 计费的成本要等 LLM 响应回来才知道），所以既不能"先花钱后记账"（预算闸形同虚设），也不能"先记精确数"（数还不知道）。正确形态是**预扣估上限、结算真成本、失败放回去**：

| 段 | 动作 | 时机 | 失败路径 |
|----|------|------|------|
| 预扣 HOLD | Lua 脚本原子地"查余额 → 够则扣减并登记 hold" | 工具执行/LLM 调用**发起前** | 余额不足 → 直接拒绝（三道闸的①在这是最后一道程序化检查） |
| 结算 SETTLE | 按**实际成本**入账，返还预扣与实际的差额 | 动作完成、成本可知时 | 结算前进程崩溃 → hold 悬留（症状反查见下表） |
| 冲正 RELEASE | 释放预扣额（余额加回） | 执行失败；或 hold 超过 TTL 未结算 | —— |

**预扣额怎么估（判据）**：LLM 调用 = `maxOutputTokens × 单价 + 输入侧计价`（输入侧请求发出前已知，可精确算）；工具购买 = `quantity × 服务端价目表价`（精确价——此时预扣=结算，两段式退化为"一次扣 + 失败冲正"）。**预扣永远取上界、结算才回真值**——宁可短暂多占额度，不可事后倒扣成负数。

```lua
-- 预扣：检查与扣减必须在同一个脚本里——分两步 = 并发扣穿（两个请求同时通过检查）
-- KEYS[1]=额度键  KEYS[2]=hold 哈希表  ARGV[1]=预扣额  ARGV[2]=request_id  ARGV[3]=hold TTL 秒
local balance = tonumber(redis.call('GET', KEYS[1]) or '-1')
if balance < 0 then return -1 end                  -- 额度键不存在 = 未初始化，拒绝（不许默认放行）
if balance < tonumber(ARGV[1]) then return -2 end  -- 余额不足 → 拒绝（返回码区分"未开户"与"余额不够"）
redis.call('DECRBY', KEYS[1], ARGV[1])             -- 预扣
redis.call('HSET', KEYS[2], ARGV[2], ARGV[1])      -- 登记 hold：结算/冲正按 request_id 找回预扣额
redis.call('EXPIRE', KEYS[2], ARGV[3])             -- TTL 防悬挂：崩溃后过期，对账任务可安全释放
return balance - tonumber(ARGV[1])                 -- 返回扣后余额（低于阈值即 §2.2 的告警信号）
```

调用侧经 `ReactiveRedisTemplate.execute(RedisScript, keys, args)` 返回 `Flux<Long>`（spring-data-redis 4.1.0 javap 实证）——WebFlux 环境禁 block，走响应式链路消费结果。需在 pom.xml 添加依赖（版本随 Boot parent 管理）：

```xml
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-data-redis-reactive</artifactId>
</dependency>
```

两段式最常见的三种事故（症状反查）：

| 症状 | 根因 | 防法 |
|------|------|------|
| 并发下余额被扣穿（两请求同时通过检查） | 检查与扣减分两步，非原子 | 检查+扣减必须同在**一个 Lua 脚本**（Redis 单线程执行脚本，天然原子） |
| 大量额度"凭空消失"（余额总比账面少） | 预扣后进程崩溃，hold 悬留 | hold 必须带 TTL；对账任务扫描过期 hold 自动冲正 |
| 同一笔调用被结算两次 | 结算请求重试且无幂等 | settle 以 request_id 幂等（§4.1 的幂等表在此复用） |

### 2.2 异常消耗的信号面：先于用户发现"在烧钱"

熔断闸（§2 表③）要能"响"，前提是有信号告诉它该响了。资金侧的异常消耗信号与 [教程 11-企业级架构主干/08-成本治理与Token计量] 的成本熔断同一套指标底座，但判因更具体——五个可落地的信号，每个给"指标口径 → 最可能根因 → 第一动作"：

| 信号（口径） | 最可能根因 | 第一动作 |
|---|---|---|
| 租户 5 分钟窗口 token 数 > 7 日同时段基线 ×N（N 从 5 起调，误报多再升） | Agent 循环失控 / 注入驱动连刷 | 冻结该会话额度闸，保留现场审计 |
| 工具失败率突增 + 重试计数同步上涨 | **高频失败重试在烧钱**：每次重试都在付 LLM token，模型却拿不到结果 | 断重试链（失败超限直接 declined），修好工具再放行 |
| hold 表过期未结算占比上升 | 预扣后进程崩溃/重启，悬留 hold | 跑对账任务释放，查崩溃时段日志 |
| 非常规时段 + 非常规租户组合陡增 | 凭证泄露盗用（别人拿你的 key 消耗你的额度） | 立即轮换凭证并冻结，事后对账追损 |
| 单会话轮次数远超同类任务 P99 | 任务不收敛（模型反复重试同一失败路径） | 限轮次中断，失败摘要回喂用户 |

信号从哪来：token 维度读内置 `gen_ai.client.token.usage` 指标（[教程 13-Observation可观测/07-指标治理：Token计量、SLO与基数熔断] §7.2，零代码自带）。**但指标只能告警、不能归因**——"哪个租户/哪个会话在烧"要靠 §3.2 的计量事件表（指标是聚合视角，事件表才是单笔明细）。多租户的额度与隔离底座见 [教程 11-企业级架构主干/07-多租户隔离与资源治理]。

## 3. 支付轨道选型

| 轨道 | 形态 | 优势 | 劣势 | 适用 |
|------|------|------|------|------|
| **PSP 托管支付**（Stripe/支付宝等） | 平台账户体系，Agent 经 API 发起，用户在 PSP 侧已绑卡 | 合规成熟、拒付/退款/发票全包 | 每次需用户级授权 token；机器对机器摩擦大 | 面向人类用户的代付 |
| **订阅+按量后结** | 工具商与平台签企业协议，平台按量结算，Agent 侧只有配额没有现金 | **默认最稳**：无实时资金流，失败=扣配额 | 结算周期、仅限 B2B 供应商 | 企业内工具生态（MCP 付费工具的现实主流） |
| **加密稳定币 + x402** | HTTP 402 语义：请求携带支付凭证，服务端验证放行；钱包=私钥 | 真 M2M、微支付、全球清算 | 私钥托管责任、审计复杂、法务合规因地区而异 | 机器对机器微结算试验田（[前沿 09]） |

**企业决策框架**：先问"对手方是谁"——人类用户代付走 PSP；企业内工具生态走配额后结（今天就能上线）；跨组织的机器微支付再评估加密轨道（把它当"外币账户"管理：额度小、隔离、可丢）。三条轨道可并存（分层供应，[教程 15-架构师进阶/18-多模型协作与供应策略] 的多供应商思想平移到资金面）。

### 3.1 你自己的 Agent 服务怎么收钱：四种计费模式

轨道选型回答的是"平台**对外**付钱走哪条路"；对称的另一半是"用户怎么为**你的** Agent 服务付费"。四种计费模式先分清计量口径——**对什么事件计数**，决定了计费系统的全部形状：

| 模式 | 计量口径（对什么事件计数） | 计费实现要点 | 头号坑 |
|------|------|------|------|
| 按 token | 每笔 LLM 调用的 Usage 明细（prompt/completion 分列；缓存命中单独口径——cache read 通常折价计费） | 服务端采集（§3.2），前端/客户端自报一律不采信 | 流式中断时 usage 为 null → 漏计；必须落"未计量请求"占位事件待补 |
| 按任务 | 任务状态机**终态**事件（task_id → 成功/失败） | 锚定终态而非 LLM 轮次——任务内部重试多少轮与用户无关 | 内部重试产生多行计量 → 聚合必须按 task_id 去重 |
| 按结果 | 验收通过事件（自动验收或人工签收） | 账务"先计后冲"：交付即计应收，验收退款走**反向冲正单**，不物理删除记录 | 验收标准主观 → 必须留可仲裁凭证（产出物哈希 + 验收单） |
| 订阅 | 周期 + 配额（周期内用量只驱动配额闸，不逐笔计费） | 超额走降级/限流而非停服；周期边界（自然月 vs 购买日滚动）写进合同口径 | 退订时周期内已消耗资源怎么折算——口径没定就是客诉 |

**判据一句话**：选计费模式 = 选你对哪个事件握有**服务端不可抵赖的凭证**——按 token 有 Usage 明细行、按任务有状态机终态、按结果有验收单；你对不了账的事件口径，商业模式再漂亮也不能选（对不上账的账单就是纠纷）。

### 3.2 计量管道：从 Observation usage 到计费事件表

**计量数据从哪来**：内置 `gen_ai.client.token.usage` 指标（[教程 13-Observation可观测/07-指标治理：Token计量、SLO与基数熔断] §7.2，actuator 在即自动装配）是免费数据源，但**指标不能直接当账**——Counter 是聚合态：进程重启清零、没有单笔明细、无法对账。计费需要的是**每一笔调用的 usage 明细行**——append-only 的计量事件表。采集点仍在 Observation 管线上：Handler 在 `onStop` 里把 usage 落成事件行；指标照旧服务监控告警面（§2.2 的信号），事件表服务计费对账面——同一条 Observation，两个消费者，互不越界。

```java
// demo/billing/BillingUsageHandler.java（模式讲解代码）
// Spring AI 2.0.0：Observation usage → 计费事件行。取数链路逐环 javap 实证：
// ctx.getResponse() → ChatResponse（ModelObservationContext 声明）
// → .getMetadata() → ChatResponseMetadata → .getUsage() → Usage
package demo.billing;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import org.springframework.ai.chat.observation.ChatModelObservationContext;
import org.springframework.stereotype.Component;

import java.time.Instant;

@Component
public class BillingUsageHandler implements ObservationHandler<ChatModelObservationContext> {

    private final MeterEventSink sink;   // 事件行出口：异步批量落库（持久性判据见本节末尾）

    public BillingUsageHandler(MeterEventSink sink) {
        this.sink = sink;
    }

    @Override
    public boolean supportsContext(Observation.Context context) {
        return context instanceof ChatModelObservationContext;
    }

    @Override
    public void onStop(ChatModelObservationContext ctx) {
        // ① 取 usage：判空是铁律——流式中断/上游出错时 usage 链上任一环可为 null
        //   （javap：getPromptTokens() 返回 Integer，可空；观测代码不许崩）
        var resp = ctx.getResponse();
        var usage = (resp == null || resp.getMetadata() == null)
                ? null : resp.getMetadata().getUsage();

        // ② 归因键：入口处经观测管线挂上下文带出（接线方式见下方"归因键怎么进 Handler"）；
        //   取不到不许丢事件——落 UNATTRIBUTED 桶待人工归因。漏计比归因晚上一天更致命
        String requestId = ctx.getOrDefault("billing.request_id", "UNATTRIBUTED");
        String tenantId  = ctx.getOrDefault("billing.tenant", "UNATTRIBUTED");

        // ③ usage 缺失也要落占位行（-1）：对账 job 靠它发现"有请求、无计量"的缺口
        long prompt     = (usage == null || usage.getPromptTokens() == null)
                ? -1 : usage.getPromptTokens();
        long completion = (usage == null || usage.getCompletionTokens() == null)
                ? -1 : usage.getCompletionTokens();
        sink.append(new UsageEvent(requestId, tenantId,
                prompt, completion,
                usage == null ? null : usage.getCacheReadInputTokens(),   // 缓存命中单独口径：计费折价
                usage == null ? null : usage.getCacheWriteInputTokens(),
                Instant.now()));
    }
}
```

`Usage` 取数面规格（javap 实证，spring-ai-model 2.0.0）——计费表用哪些列看这张表：

| 方法 | 返回 | 计费口径意义 |
|---|---|---|
| `getPromptTokens()` / `getCompletionTokens()` | `Integer`（**可 null**） | 基础两列——按 token 计费的主口径 |
| `getTotalTokens()` | `Integer`（default） | 派生合计——对账时校验前两列之和 |
| `getCacheReadInputTokens()` / `getCacheWriteInputTokens()` | `Long`（default） | 缓存命中口径——cache read 通常折价，混进 prompt 列 = 多收用户钱 |

**归因键怎么进 Handler**：租户/request_id 不是 Observation 天然携带的——接线走 [教程 13-Observation可观测/04-自定义Convention与Filter：工业标签与脱敏] 的业务传值通道（ToolContext / Convention 解析领域数据），经 `Observation.Context.put(Object, T)`（javap 实证）挂上上下文、Handler `getOrDefault` 取回。**判据**：request_id/租户 ID 是高基数——进**事件行与 span 标签**没问题，进**指标标签**是禁区（13/04 的低基数纪律）：监控面用低基数聚合、计费面用事件行明细，两不越界。

**计量与计费的原子性——不追同事务，追"账可重算"**：Handler 跑在观测管线里，管线不承担持久性承诺（`onStop` 里的慢 IO 会拖垮整条观测链），所以原子性的正确设计是三道防线，而不是把落库硬塞进请求事务：

1. **事件表是唯一事实源**——Handler 只投异步批量落库（有界队列，满则告警、不静默丢：丢行 = 漏计）；计费是**从事件表幂等聚合**的离线 job，按 `billing_period + request_id` 唯一约束去重——job 重跑一百次出同一张账单，计量与计费不需要同事务
2. **漏计防线 = 缺口对账**——"LLM 调用笔数（`gen_ai.client.operation.duration` 的 count）vs 事件表行数"按周期核对，出现差口即 usage null / 队列丢行，按占位行人工补计
3. **重计防线 = 幂等聚合键**——事件行 `request_id` 唯一约束 + 聚合按处理水位表推进，消息重放/任务重试不产生重复账单（投递语义正本：[教程 07-Kafka事件骨干/03-投递语义与事务]）

三本账互对收口：**服务端计量事件表 ↔ 供应商账单**（你付给模型供应商的——虚报/漏计在这对暴露）+ **计量事件表 ↔ 计费账单**（你向用户收的——多收/少收在这对暴露）。月度双对差额清零，计量管道才算闭环（"观测即对账依据"的判据同 [教程 11-企业级架构主干/04-工具执行可观测与审计]）。

## 4. 支付工具的工程实现

```java
// Spring AI 2.0.0 —— 支付类工具（确定性代码，LLM 只表达意图）
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

@Tool(name = "purchaseToolCredit",
      description = "为当前会话购买工具服务额度。仅在用户明确要求购买时调用。")
public PurchaseResult purchaseToolCredit(
        @ToolParam(description = "工具标识") String toolId,
        @ToolParam(description = "数量") int quantity,
        ToolContext ctx) {                                   // 用户身份从 ctx 来，禁 LLM 传参
    String userId = ctx.getContext().get("user_id");
    String idempotencyKey = (String) ctx.getContext().get("request_id");  // 幂等键生产侧生成

    // ① 授权闸：预算预扣（原子）+ 超限挂起（返回"待审批"而非直接买）
    Authorization auth = paymentAuth.authorize(userId, toolId, quantity, idempotencyKey);
    if (auth.pendingApproval()) return PurchaseResult.pending(auth.approvalId());

    // ② 执行：幂等键下推到支付提供方（重复调用返回同一结果）
    PaymentReceipt receipt = paymentGateway.charge(auth, idempotencyKey);

    // ③ 审计事件（Outbox 同事务落库→Kafka，[教程 07-Kafka事件骨干/03-投递语义与事务] §6]）
    auditPublisher.publish(PaymentEvent.of(userId, toolId, receipt, auth));
    return PurchaseResult.success(receipt);
}
```

`ToolContext` 的真实规格（`spring-ai-model-2.0.0` jar javap 实证）——它就是"身份走 ToolContext"这条铁律的机制依据：

| 元素 | 签名 | 说明 |
|------|------|------|
| 类 | `final class ToolContext` | 不可变 `Map` 载体 |
| 构造器 | `ToolContext(Map<String, Object>)` | 请求入口处由**你的代码**构造注入 |
| 读取 | `Map<String, Object> getContext()` | 工具方法内取回；键不存在时 `get` 返回 `null`，消费前判空 |
| 挂载 | `ChatClientRequestSpec.toolContext(Map)` | 经 ChatClient 调用时挂载（Builder 侧另有 `defaultToolContext(Map)` 全局默认） |

它的载荷**不出现在工具 schema 里**、LLM 既看不到也无法伪造——这正是用户身份、幂等键从 `ctx` 取而不让模型传参的原因（模型传参可被注入篡改）。`@Tool`/`@ToolParam` 注解全属性表见 [教程 22-前沿专题/01-ComputerUse与浏览器Agent §3.2]。

四条铁律：**幂等键贯穿**（LLM 会重试工具调用——同一 request_id 的重复购买必须返回原结果，[教程 07-Kafka事件骨干/03-投递语义与事务] §5] 的资金版，幂等表落库不是 Redis）；**身份走 ToolContext**（用户/额度上下文从请求注入，LLM 传参可被注入篡改，[教程 23-SpringAI2-API基准 §1.1]）；**审计先于成功返回**（资金动作的审计是合规要件，[教程 11-企业级架构主干/04-工具执行可观测与审计] 的哈希链/WORM 在此适用）；**失败语义显式**（pending/success/declined 三态返回给 LLM，让它能向用户解释而不是无限重试）。

### 4.1 幂等键的全链路贯穿：三层防线与行状态机

铁律"幂等键贯穿"展开成工程细节，先立**生成纪律**：幂等键由生产侧生成——入口中间件/Advisor 生成 request_id 后全程透传，**LLM 永远不产生幂等键**（模型"重新生成一个 ID"就是重放攻击的入口）。三层防线各防各的：

| 层 | 防什么 | 实现要点 |
|---|---|---|
| ① 业务幂等表 | LLM 重试工具调用 / 用户双击 / 审批恢复重放——同一 request_id 只执行一次 | 表行 `request_id` 主键；占位 INSERT 与授权检查**同事务**（唯一约束冲突 = 重复请求，查回原结果返回，不报错） |
| ② 网关幂等键 | PSP 侧重试（网络超时后重发） | 同一 idempotency key 下推到 charge；但网关幂等有 **TTL**——TTL 过后重发网关不认，①才是最终防线 |
| ③ 渠道流水核验 | 渠道内部重复（罕见但存在） | 对账按渠道流水号核验（§4.3） |

幂等表行的状态机——注意"未知态"是一等公民，不是异常：

```mermaid
stateDiagram-v2
    state "INIT 占位" as INIT
    state "PROCESSING 处理中" as PROC
    state "SUCCESS 已成功" as OK
    state "FAILED 已失败" as FAIL
    state "EXPIRED 未知态超时" as EXP

    [*] --> INIT: 授权检查同事务 INSERT<br/>唯一约束冲突 = 重复请求
    INIT --> PROC: 通过授权闸<br/>准备调 PSP
    PROC --> OK: 拿到凭证<br/>后续重复请求查回原凭证
    PROC --> FAIL: 明确拒绝（declined）<br/>可换键重试（人工确认后）
    PROC --> EXP: 超时且无凭证<br/>（钱可能扣了也可能没扣）
    EXP --> [*]: 补偿扫描：按幂等键反查 PSP<br/>查到凭证补 SUCCESS，确认无单置 FAIL
    note right of PROC
        只有 SUCCESS 行返回原 receipt；
        FAILED 不许原地重试——
        换新 request_id 且经人工/用户确认
    end note
```

幂等失效的三种现场（症状反查）：

| 症状 | 根因 | 防法 |
|---|---|---|
| 用户被扣两次，幂等表却只有一行 | 幂等键没下推到 PSP——重试时网关层生成了**新** key | 幂等键从入口到 charge 全程透传；排查看每层日志里的 key 值是否同一个 |
| 偶发重复购买（并发双发同键） | 靠应用层 if-check 防重，没有数据库唯一约束 | `request_id` 唯一索引是硬约束——应用层检查只是优化，不是防线 |
| 审批通过后重复执行 | 恢复执行时生成了**新** request_id | 幂等键在**挂起时**落工单快照，恢复执行用原键（[教程 11-企业级架构主干/09-Human-in-the-Loop与审批流] 的工单参数快照携带） |

### 4.2 金额与币种：结构化传递红线

**红线**：金额、币种、单价永远不由 LLM 提供——模型幻觉一个数字就是资金事故。LLM 只提供**意图参数**（买什么、买几个），钱由确定性代码算：

```java
// 反例（漏洞形态，一眼识别）——金额出现在工具 Schema 里 = 模型可传：
// @ToolParam(description = "支付金额") BigDecimal amount   ← 禁止：模型幻觉 9.9 变 99.9 就是资金事故
// @ToolParam(description = "单价") String unitPrice        ← 禁止：字符串形态的金额同样是入口

// 正解形态（模式讲解代码）：意图参数进 Schema，价格服务端算
@Tool(name = "purchaseToolCredit",
      description = "为当前会话购买工具服务额度。仅在用户明确要求购买时调用。")
public PurchaseResult purchaseToolCredit(
        @ToolParam(description = "工具标识") String toolId,
        @ToolParam(description = "购买数量，1-1000") int quantity,   // 意图参数：数量可以有，金额没有
        ToolContext ctx) {
    // 数量钳制：description 里的"1-1000"是给模型看的提示，不是校验——
    // 校验必须服务端重做一遍（模型会无视提示传 99999999）
    int safeQty = Math.max(1, Math.min(quantity, 1000));

    // 单价查服务端价目表（toolId 是唯一变量）；查不到价 = 拒绝，绝不 fallback 到默认价
    PriceList.Entry price = priceList.require(toolId);

    // 金额 = 数量 × 服务端单价，最小单位整数 + 币种码——结构化 Money，禁止 String 承载
    Money total = Money.of(price.amountMinor() * (long) safeQty, price.currency());
    return paymentService.charge(total, toolId, safeQty, ctx);
}

// Money：最小单位整数（分）+ ISO 4217 币种码。三条判据：
// ① long 最小单位——double 的浮点舍入是账务事故源（0.1+0.2 != 0.3），整数分无舍入
// ② 币种显式携带——"¥100 的单子用美元通道扣 $100"是真实事故形态，无币种的金额不许过账
// ③ 乘法在 minor unit 域完成；跨币种必须显式换汇并留痕，禁止静默转换
public record Money(long amountMinor, String currency) {
    public Money {
        if (currency == null || !currency.matches("[A-Z]{3}"))
            throw new IllegalArgumentException("币种必须为 ISO 4217 三字母: " + currency);
    }
    public static Money of(long amountMinor, String currency) {
        if (amountMinor < 0) throw new IllegalArgumentException("负金额走退款通道，不走购买");
        return new Money(amountMinor, currency);
    }
}
```

**判据一句话**：支付工具 Schema 里的每个参数都问一遍——"这个参数被模型幻觉篡改，最坏损失多少钱？"答案大于零的参数（金额/单价/收款方）必须从 Schema 里消失，换成服务端查表。

### 4.3 失败的中断、补偿与对账闭环

失败三分类决定第一动作——**别把所有失败都重试**：

| 分类 | 判别 | 第一动作 | 重试安全？ |
|---|---|---|---|
| 可重试（环境级） | 网络超时、PSP 5xx、限流 429 | 指数退避重试——**同一幂等键**下重试 | 安全：幂等键保证不重扣 |
| 不可重试（业务级） | 余额不足、卡被拒、商户黑名单 | 立即 declined 三态返回回灌模型，终止本次流程 | 不安全：换键重试 = 换个说法再问一遍，结果必然相同 |
| 未知态（最危险） | 超时且无凭证——钱可能扣了也可能没扣 | **不重发、不置败**：置 EXP（§4.1），等补偿扫描反查 | 盲目重发 = 双扣；盲目置败 = 少记账 |

补偿三件套——谁欠谁还，逐一对清：

1. **额度补偿**——预扣未结算（执行失败/挂起后拒绝）：冲正释放（§2.1）；挂起工单超时自动拒绝时，冲正必须与工单状态迁移同事务（[教程 11-企业级架构主干/09-Human-in-the-Loop与审批流] 的超时扫描挂冲正钩子）
2. **资金补偿**——已扣款但履约失败（额度买到、发放环节挂了）：走反向交易（refund），**独立幂等键**（如 `"refund-" + request_id`——复用原键会被 PSP 拒绝：同一键下不允许再发新指令）；refund 与原交易在账上成对出现，原记录不许物理删除
3. **状态补偿**——EXP 行的收敛：补偿扫描任务按幂等键调 PSP 查询接口（Stripe 支持按 idempotency key 反查请求结果），查到凭证补 SUCCESS、确认无单置 FAIL——**先反查后决策**，这是"未知态"唯一的合法出口

对账闭环（渠道账 vs 业务账）：定期拉取 PSP 结算文件与幂等表逐笔核验——渠道有、业务无（EXP 未收敛/漏记）→ 补偿扫描兜底；业务有、渠道无（假成功，罕见但存在）→ 记差异表人工跟进。日对账增量跑、月对账全量跑，差异清零才叫平账（审计留痕要求同 [教程 11-企业级架构主干/04-工具执行可观测与审计]）。

## 5. 交易时序：一次带审批的购买

```mermaid
sequenceDiagram
    autonumber
    participant U as 用户
    participant A as Agent
    participant P as 支付工具
    participant Z as 授权服务（额度/规则）
    participant G as 支付网关/PSP
    participant H as 审批人（HITL）

    U->>A: "帮我买 500 次报表工具额度"
    A->>P: purchaseToolCredit(report, 500, ctx)
    P->>Z: authorize（原子预扣额度）
    Z-->>P: 超单笔阈值 → pending(approvalId)
    P-->>A: 待审批（LLM 向用户说明）
    Note over H: 审批挂起机制复用教程 10-React前端与AgenticUI/04-流式工具调用与事件协议<br/>（含超时升级/双人复核）
    H-->>Z: 批准
    Z->>G: charge（幂等键=request_id）
    G-->>Z: 凭证
    Z-->>A: success(receipt) → 审计事件（Outbox）
    A-->>U: 已购买，额度已到账
```

## 6. 风险面与对策

| 风险 | 形态 | 对策 |
|------|------|------|
| 误购（LLM 理解错） | 用户没让买、买错数量 | 单笔阈值+确认话术（"你确定要花费 ¥X 购买 Y？"）+ 可撤销窗口 |
| 失控循环 | 工具失败→重试→连环扣款 | 幂等键 + 频率熔断 + 单会话累计上限 |
| 注入盗刷 | 提示注入诱导购买（[教程 15-架构师进阶]） | 支付类工具永远不进"全自动"白名单；收款方白名单（只买过审商户） |
| 供应商滥用 | 工具商虚报用量 | 用量对账（工具调用 Span 计数 vs 计费账单，[教程 11-企业级架构主干/04-工具执行可观测与审计] 观测即对账依据） |
| 退款/拒付 | 用户投诉 | 轨道级退款流程 + 账本双录（业务账 vs 渠道账月度对账） |

## 7. 适用场景与不适用场景

### 适用场景

- 按次/按量付费的第三方工具集成（MCP 生态的商业化形态）
- Agent 代用户执行小额重复交易（充值、续费、库存补货）
- 平台内部的成本分摊计量（"工具消费记到租户账上"——配额轨道）

### 不适用场景

- 大额/不可逆交易全自动——人工终审不可替代（房产、大宗采购）
- 合规尚无判例的地区直接上加密轨道——先小额度沙箱
- 把支付逻辑交给 LLM "自己决定怎么付"——LLM 只表达意图，支付原语是确定性代码

## 8. 常见误区与反模式

1. **支付工具进自动白名单**——支付永远是 HITL 候选；"小额全自动"的阈值要明确写进策略引擎（[教程 05-SpringAI核心机制/10-MCP协议 §3.3]）。
2. **幂等只靠网关**——网关幂等键有 TTL；业务幂等表（request_id → receipt）自己落库。
3. **额度单机计数**——多实例必然超卖；原子预扣+冲正（§2）。
4. **审计日志可删改**——资金审计走 append-only + 哈希链（[教程 05-SpringAI核心机制/02-Advisor链与拦截器 §4]），与账本双录。
5. **无对账**——工具用量观测（Span 计数）与账单月度对账，虚报只有对账能抓。

## 9. 总结

Agent 支付的工程结构一句话：**LLM 只表达意图，钱由确定性原语走**——三道闸（预算内自动/超限 HITL/硬熔断）、三轨道按对手方选（PSP/配额后结/加密微支付）、四铁律（幂等贯穿/身份走 ToolContext/审计先行/三态返回）。协议与生态的动态（x402、MCP 支付原语）见 [前沿 09-Agent经济与支付]；审批挂起机制回看 [教程 11-企业级架构主干/09-Human-in-the-Loop与审批流]；成本计量体系回看 [教程 11-企业级架构主干/08-成本治理与Token计量]。

### 合上书自测

1. 预算三道闸分别在哪触发？各自的处理动作是什么？
2. 为什么用户身份必须走 `ToolContext` 而不能让 LLM 传参？`ToolContext` 的构造器与读取方法分别是什么？
3. 幂等键为什么不能只靠支付网关？业务侧幂等表应该落在哪里、以什么为键？
4. 失败语义为什么要给 LLM pending/success/declined 三态返回？只返回布尔会怎样？
5. 三条支付轨道按"对手方是谁"怎么选？企业内工具生态今天就能上线的是哪条？
6. 两段式额度闸为什么不能在发起时"一步扣精确金额"？预扣后进程崩溃，额度"凭空消失"的症状靠哪两个机制自动收敛？
7. 按 token 计费的计量数据从哪来？内置指标 `gen_ai.client.token.usage` 为什么不能直接当账本？计量与计费不追求同事务时，靠哪三道防线保证"账可重算"？
8. 为什么支付工具的参数表里不能出现金额和单价？LLM 允许提供什么、服务端必须提供什么？"未知态"支付失败为什么不能盲目重发也不能盲目置败？

**外部来源**：[x402 协议](https://www.x402.org/) · [MCP 规范（含付费生态讨论）](https://modelcontextprotocol.io/) · [Stripe Idempotency Keys（幂等设计参照）](https://docs.stripe.com/api/idempotent_requests) · [OWASP LLM Top 10](https://genai.owasp.org/llm-top-10/)
