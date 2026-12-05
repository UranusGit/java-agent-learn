# 8. HITL 审批流：高危退款必须人工审批后才执行一次

> **定位**：本篇 = **迭代 8**（30 个迭代中的第 8 篇）。**动手件**：RefundTools + ApprovalTicketService + RefundGuardToolCallingManager + 锁三件套。
> **过关判据**：高危拦截出审批单号；approve 后放行；双批准第二笔拦；手工占锁互斥。
> **导航**：[00 篇](00-学习路线卡与开工准备.md)（路线/环境/键域账本/包结构/症状台账）｜上一篇：[07-事件骨干深化](07-事件骨干深化.md)｜下一篇：[09-成本治理与用量计量](09-成本治理与用量计量.md)
> **术语**：「N 篇」= 本文件夹第 N 个文件；「N 篇 §N.M」= 该篇第 N.M 节；「手册」= 31 篇总称。


**迭代四问**：

| 新增了什么需求 | 上一版的痛点 |
|---|---|
| 语料 kb-refund 三条制度落成代码：**单笔退款金额超过一千元属于高危操作，必须经过人工审批后才能执行；审批单 30 分钟内无人处理自动作废；批准后同一张工单只执行一次**。用户对客服说「退掉订单 A1002，退 1500 元」，平台要拦在"模型直接调工具"之前——审批通过才放行，且只放行一次 | 上一版迭代 6/7 之后，退款还只是个分类标签：工具表里只有查订单，没有退款执行路径——真有执行路径就是"谁都能直接退"，可以反复退，无审批、无凭据、无超时作废，审计一行都没有 |

| 影响了哪些模块 | 架构如何演进 |
|---|---|
| platform 微服务新增审批角色类（工单状态机 + 审批端点，控制面）；`toolhub/` +4 类（退款工具本体 + HITL 门 + 高危执行器 + 审批 HTTP 契约）；chat 微服务的 ChatService 经 `ToolCallbackProvider` 接口挂上退款工具 | 数据面的工具执行层多了一道**人工闸门**：HITL 门（装饰 `ToolCallingManager`）是所有工具执行的必经之路，危险工具先查审批凭据再放行；"只执行一次"由两道机关分守——**条件 UPDATE 状态 CAS** 守"只批准一次"，**分布式锁三件套 + 看门狗**守"并发只执行一份"（[教程 11-企业级架构主干/09-Human-in-the-Loop与审批流] 1 篇 的三级风险观：不可逆操作走事前审批） |

三个术语先立白话：**HITL**（Human-in-the-Loop，人工在环——关键动作必须有人批准才执行）是本迭代的主角；**参数摘要**（把工具调用的参数规范化成一段固定形态的短串）是批准的粒度单位——"允许退款但只允许这一笔"，粗到工具级的白名单会把审批门变成橡皮章；**一次性凭据**（批准一次只授权一次执行，消费即失效）是"只执行一次"的模型路径机关。

## 8.1 全景时序图

```mermaid
sequenceDiagram
    autonumber
    participant U as 你(curl)
    participant S as ChatService
    participant M as DeepSeek(模型)
    participant G as RefundGuardToolCallingManager(HITL 门)
    participant T as ApprovalTicketService
    participant PG as PostgreSQL(test15)
    participant R as Redis(db13)
    participant E as HighRiskRefundExecuteService

    U->>S: GET /test15/chat…question=退掉订单 A1002,退 1500 元
    S->>M: prompt().tools(selectTools(…)).toolContext(tenantId=acme)
    M-->>G: tool_calls(execute-refund, amountYuan=1500)
    G->>G: 参数摘要 digest(tool+租户+参数)
    G->>T: peekApproval(tool,tenant,digest) → null(未批准)
    G->>T: createTicket(acme, execute-refund, digest, params)
    T->>PG: INSERT approval_ticket(status=pending, expires_at=now+30min)
    G-->>M: 拒绝回填"需人工审批,审批单号 t-xxxx"
    M-->>U: "您的退款已进入审批流程,审批单号 t-xxxx…"(形态档)
    U->>T: GET /test15/approval/approve?ticketId&approver=boss
    T->>PG: UPDATE status=approved WHERE status=pending AND expires_at>now
    T->>PG: INSERT approval_grant(一次性凭据)
    U->>S: 同一句话再问
    M-->>G: tool_calls(execute-refund, 同参数)
    G->>T: peekApproval → 命中(门只查不消费)
    G->>M: 放行 → delegate.executeToolCalls
    M->>T: RefundTools.executeRefund → consumeApproval
    T->>PG: UPDATE approval_grant SET consumed=true … RETURNING ticket_id
    M->>E: executeApproved(tenantId, orderId, amountYuan, ticketId)
    E->>R: SET NX PX test15:lock:approval:t-xxxx(锁) + 看门狗 10s 续期
    E->>E: 【执行】退款落地
    E->>PG: UPDATE approval_ticket SET status=executed
    E->>R: Lua 判 token 删锁(只删自己的)
    E-->>U: "已执行:工单 t-xxxx 退款落地"(经模型转述,形态档)
```

**看图**：一次高危退款穿过三道机关——**工单表 + `expires_at`** 守"30 分钟无人处理自动作废"（过期是"状态 + 时间谓词"的组合，读路径判 `expires_at > now()`，不写定时任务）；**状态 CAS + 一次性凭据**守"只批准一次、批准只授权一次执行"（`UPDATE … WHERE status='pending'` 影响行数 = 抢没抢到；`approval_grant` 的 `consumed` 由条件 UPDATE 翻转）；**分布式锁三件套 + 看门狗**守"同一张工单并发只有一个执行者"（锁仍是 Redis 临时态）。alt 分支在图里展开为前后两问：第一问未批准 → 拒绝**回填**（模型转告审批要求，对话不炸）；approve 后同句再问 → 放行执行。`【审批门】`两行日志 + `【执行】`一行日志是本迭代的审计出口（接口验证三出口之 grep 日志）。

## 8.2 步骤 1：审批工单与一次性凭据（PG 表 + 状态 CAS）

三问先行：它是干什么的 = 工单的全生命周期（挂起/批准/查询）+ 一次性批准凭据的保管处；为什么此刻就有 = HITL 门（步骤 4）的第一件事就是"查有没有已批准的凭据"，凭据得先有家；为什么批准用**状态 CAS**不用锁 = 批准是**一次状态迁移**（条件 UPDATE 影响行数够了），执行才是**一段操作**（要锁，步骤 2）——粒度判据见下方机制框。

**机制框·审批状态机六态与粒度判据（05 夹 07 篇 §9.3 + 11 夹 09 篇 §3 + 06 夹 06 篇）**：审批工单的完整状态空间是六态——本工程实现其中四态，其余两态留有出口：

| 状态 | 本工程形态 | 机关 |
|---|---|---|
| 待审批 | `status=pending`，`expires_at = now() + 30min` | createTicket 挂起 |
| 已批准 | `status=approved` + approver + approved_at | **条件 UPDATE：`WHERE status='pending' AND expires_at>now()`** |
| 已拒绝 | 不实现——`pending → rejected` 留练习（拒绝同样是条件 UPDATE，锚换状态名） | 同款 CAS |
| 已超时 | **不是状态，是"状态 + 时间谓词"**——`status='pending' AND expires_at < now()`，读路径判定为过期，不写迁移代码 | `expires_at` 就是状态机出口 |
| 执行中 | 锁持有窗口（30s + 看门狗） | 分布式锁（Redis 临时态） |
| 已完成 | `status=executed` + executed_at | 执行器回写 |

**粒度判据**：**条件 UPDATE 保护一次状态迁移，锁保护一段操作**——批准只改状态一行（`WHERE status='pending'`），执行要跑"校验 → 退款落地 → 标记"一段临界区（用锁）。两把机关各守各的边界，混用就是错：给批准上锁是杀鸡用牛刀，给执行只上 CAS 是挡得住标记挡不住退款落地。

**批准粒度**（05 夹 07 篇 §9.3 设计要点）：批准到"**工具 + 参数摘要**"级——`execute-refund` 对 A1002 退 1500 元是一张工单，对 A1001 退 1680 元是另一张。摘要**只在控制面算一次**：HITL 门与工具体都把原文参数经 HTTP 契约送进 platform，由 `ApprovalTicketService` 的同一套"键序固定的规范化串"（TreeMap 排序）+ SHA-256 前 8 位算出——算法不复制到工具域，两端口径永远一致；键序不固定，同参数两个入口算出的摘要就对不上，凭据永远命中不了。

**先建两张表**（工单 + 一次性凭据）：

```bash
docker exec -i postgres psql -U postgres -d test15 <<'SQL'
CREATE TABLE IF NOT EXISTS approval_ticket (
  ticket_id   varchar(64) PRIMARY KEY,
  tenant_id   varchar(64) NOT NULL,
  tool        varchar(64) NOT NULL,
  digest      varchar(16) NOT NULL,
  params      text NOT NULL,
  status      varchar(16) NOT NULL,
  approver    varchar(64),
  created_at  timestamptz NOT NULL DEFAULT now(),
  expires_at  timestamptz NOT NULL,
  approved_at timestamptz,
  executed_at timestamptz
);
CREATE INDEX IF NOT EXISTS idx_approval_ticket_key ON approval_ticket(tool, tenant_id, digest);

CREATE TABLE IF NOT EXISTS approval_grant (
  tool       varchar(64) NOT NULL,
  tenant_id  varchar(64) NOT NULL,
  digest     varchar(16) NOT NULL,
  ticket_id  varchar(64) NOT NULL,
  consumed   boolean NOT NULL DEFAULT false,
  created_at timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (tool, tenant_id, digest)
);
SQL
```

```java
// test/test15/platform/entity/ApprovalTicketEntity.java
package test.test15.platform.entity;

import java.time.OffsetDateTime;

import com.mybatisflex.annotation.Column;
import com.mybatisflex.annotation.Id;
import com.mybatisflex.annotation.KeyType;
import com.mybatisflex.annotation.Table;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 审批工单实体(MyBatis-Flex):表 approval_ticket。
 * 六字段 + 生命周期三时间戳:expires_at(30 分钟窗口)/approved_at/executed_at——
 * "已超时"不是状态,是 status=pending 且 expires_at < now() 的读路径判定。
 */
@Table("approval_ticket")
@Data
@NoArgsConstructor
public class ApprovalTicketEntity {

    @Id(keyType = KeyType.None)
    @Column("ticket_id")
    private String ticketId;        // t-xxxxxxxx
    @Column("tenant_id")
    private String tenantId;
    private String tool;            // execute-refund
    private String digest;          // 参数摘要(SHA-256 前 8 位)
    private String params;          // 规范化参数串(审计可读)
    private String status;          // pending/approved/executed
    private String approver;        // 批准人
    @Column("created_at")
    private OffsetDateTime createdAt;
    @Column("expires_at")
    private OffsetDateTime expiresAt;
    @Column("approved_at")
    private OffsetDateTime approvedAt;
    @Column("executed_at")
    private OffsetDateTime executedAt;
}
```

```java
// test/test15/platform/entity/ApprovalGrantEntity.java
package test.test15.platform.entity;

import java.time.OffsetDateTime;

import com.mybatisflex.annotation.Column;
import com.mybatisflex.annotation.Table;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 一次性批准凭据(MyBatis-Flex):表 approval_grant,主键(tool,tenant_id,digest)。
 * consumed=false = 可消费;consume 用条件 UPDATE 翻转,并发第二个执行者更新 0 行。
 */
@Table("approval_grant")
@Data
@NoArgsConstructor
public class ApprovalGrantEntity {

    private String tool;
    @Column("tenant_id")
    private String tenantId;
    private String digest;
    @Column("ticket_id")
    private String ticketId;
    private boolean consumed;
    @Column("created_at")
    private OffsetDateTime createdAt;
}
```

```java
// test/test15/platform/mapper/ApprovalTicketMapper.java
package test.test15.platform.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import com.mybatisflex.core.BaseMapper;
import test.test15.platform.entity.ApprovalTicketEntity;

@Mapper
public interface ApprovalTicketMapper extends BaseMapper<ApprovalTicketEntity> {

    // 批准 = 一次状态迁移:影响 1 行 = 抢到;0 行 = 已处理或已过期
    @Update("UPDATE approval_ticket SET status = 'approved', approver = #{approver}, approved_at = now() "
            + "WHERE ticket_id = #{ticketId} AND status = 'pending' AND expires_at > now()")
    int approveCas(@Param("ticketId") String ticketId, @Param("approver") String approver);

    @Update("UPDATE approval_ticket SET status = 'executed', executed_at = now() WHERE ticket_id = #{ticketId}")
    int markExecuted(@Param("ticketId") String ticketId);

    // 观测面板用:租户在场工单总数(迭代 29 的九域面板读它)
    @Select("SELECT count(*) FROM approval_ticket WHERE tenant_id = #{tenantId}")
    long countByTenant(@Param("tenantId") String tenantId);
}
```

```java
// test/test15/platform/mapper/ApprovalGrantMapper.java
package test.test15.platform.mapper;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import com.mybatisflex.core.BaseMapper;
import test.test15.platform.entity.ApprovalGrantEntity;

@Mapper
public interface ApprovalGrantMapper extends BaseMapper<ApprovalGrantEntity> {

    // 批准成功后才铸造凭据;主键冲突(重复批准)直接忽略
    @Insert("INSERT INTO approval_grant(tool, tenant_id, digest, ticket_id, consumed, created_at) "
            + "VALUES(#{tool}, #{tenantId}, #{digest}, #{ticketId}, false, now()) "
            + "ON CONFLICT (tool, tenant_id, digest) DO NOTHING")
    int insertIgnore(@Param("tool") String tool, @Param("tenantId") String tenantId,
                     @Param("digest") String digest, @Param("ticketId") String ticketId);

    @Select("SELECT ticket_id FROM approval_grant WHERE tool = #{tool} AND tenant_id = #{tenantId} "
            + "AND digest = #{digest} AND consumed = false")
    String peek(@Param("tool") String tool, @Param("tenantId") String tenantId,
                @Param("digest") String digest);

    // 消费 = 条件 UPDATE + RETURNING:影响 0 行就返回 null,并发第二个执行者拿不到票
    @Select("UPDATE approval_grant SET consumed = true WHERE tool = #{tool} AND tenant_id = #{tenantId} "
            + "AND digest = #{digest} AND consumed = false RETURNING ticket_id")
    String consume(@Param("tool") String tool, @Param("tenantId") String tenantId,
                   @Param("digest") String digest);
}
```

```java
// test/test15/platform/service/ApprovalTicketService.java
package test.test15.platform.service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.HexFormat;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import test.test15.platform.entity.ApprovalTicketEntity;
import test.test15.platform.mapper.ApprovalGrantMapper;
import test.test15.platform.mapper.ApprovalTicketMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * 审批工单服务(控制面):工单表 + 一次性凭据表的生命周期。
 * 语料 kb-refund 的工程化:超一千元高危必须审批(拦截在 HITL 门,步骤 4),
 * 审批单 30 分钟无人处理自动作废(expires_at 时间谓词,不写定时任务),
 * 批准后同一组参数的凭据只能消费一次(approval_grant.consumed 条件 UPDATE 翻转)。
 * 同步 JDBC 边界:所有公开方法 fromCallable + boundedElastic。
 */
@Service
public class ApprovalTicketService {

    private static final Logger log = LoggerFactory.getLogger(ApprovalTicketService.class);

    public static final String PENDING = "pending";      // 待审批
    public static final String APPROVED = "approved";    // 已批准
    public static final String EXECUTED = "executed";    // 已完成(执行器回写)
    // 语料口径:审批单 30 分钟内无人处理自动作废——expires_at 就是"已超时"这个状态的判据
    public static final Duration APPROVAL_WINDOW = Duration.ofMinutes(30);

    private static final JsonMapper MAPPER = JsonMapper.shared();   // Boot 4.2 主栈 = Jackson 3

    private final ApprovalTicketMapper tickets;
    private final ApprovalGrantMapper grants;

    public ApprovalTicketService(ApprovalTicketMapper tickets, ApprovalGrantMapper grants) {
        this.tickets = tickets;
        this.grants = grants;
    }

    // 参数摘要三件套(静态):两个组件(HITL 门/工具体)从各自手头的参数建同一摘要——"同源构建"
    // ① 规范化:方法入参 → 键序固定的摘要串(TreeMap 排序,值全转 String)
    public static String canonicalSummary(String orderId, int amountYuan, String reason) {
        Map<String, String> m = new TreeMap<>();
        m.put("amountYuan", String.valueOf(amountYuan));
        m.put("orderId", orderId);
        m.put("reason", reason);
        // 拼接符进摘要:同一组键值对算出逐字节相同的串,顺序漂移在这里被 TreeMap 挡死
        return "amountYuan=" + m.get("amountYuan") + ";orderId=" + m.get("orderId")
                + ";reason=" + m.get("reason");
    }

    // ② 规范化(模型侧):arguments JSON → 同一格式——模型给的 JSON 键序不可控,解析后重排
    @SuppressWarnings("unchecked")
    public static String canonicalFromJson(String arguments) {
        Map<String, Object> m = MAPPER.readValue(arguments, Map.class);
        Map<String, Object> sorted = new TreeMap<>(m);
        return "amountYuan=" + sorted.get("amountYuan") + ";orderId=" + sorted.get("orderId")
                + ";reason=" + sorted.get("reason");
    }

    // ③ 摘要:SHA-256 前 8 位 hex——8 位 16^8≈43 亿,工单粒度撞不上;全串太长,可读性差
    public static String digest(String canonical) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256")
                    .digest(canonical.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash).substring(0, 8);
        } catch (Exception e) {
            throw new IllegalStateException("摘要计算失败", e);
        }
    }

    // 凭据索引(展示/日志用):工具名 + 租户 + 摘要——三个维度少一个都是越权批准
    public static String digestKey(String tool, String tenantId, String digest) {
        return tool + ":" + tenantId + ":" + digest;
    }

    // 挂起:工单一行 + expires_at 30 分钟;"已超时"不写迁移代码——时间谓词即状态机出口
    public Mono<String> createTicket(String tenantId, String tool, String digest, String params) {
        return Mono.fromCallable(() -> {
            String ticketId = "t-" + UUID.randomUUID().toString().substring(0, 8);
            ApprovalTicketEntity e = new ApprovalTicketEntity();
            e.setTicketId(ticketId);
            e.setTenantId(tenantId);
            e.setTool(tool);
            e.setDigest(digest);
            e.setParams(params);
            e.setStatus(PENDING);
            e.setCreatedAt(OffsetDateTime.now());
            e.setExpiresAt(OffsetDateTime.now().plus(APPROVAL_WINDOW));
            tickets.insert(e);
            log.info("【审批】工单 {} 挂起 tool={} tenant={} digest={}", ticketId, tool, tenantId, digest);
            return ticketId;
        }).subscribeOn(Schedulers.boundedElastic());
    }

    // 批准:条件 UPDATE(status=pending 且未过期)——影响 1 行才铸造一次性凭据
    public Mono<String> approve(String ticketId, String approver) {
        return Mono.fromCallable(() -> {
            ApprovalTicketEntity t = tickets.selectOneById(ticketId);
            if (t == null) {
                return "工单 " + ticketId + " 不存在";
            }
            if (PENDING.equals(t.getStatus()) && t.getExpiresAt() != null
                    && t.getExpiresAt().isBefore(OffsetDateTime.now())) {
                return "工单 " + ticketId + " 不存在或已过期(审批窗口已关闭)";
            }
            int updated = tickets.approveCas(ticketId, approver);
            if (updated == 0) {
                // 第二笔批准:状态已不是 pending——"版本已变"就是 CAS 失败的人话
                return "工单 " + ticketId + " 已被处理(版本已变),不能重复批准";
            }
            // 批准即铸造一次性凭据:只对这一组 (tool,tenant,参数摘要) 生效
            grants.insertIgnore(t.getTool(), t.getTenantId(), t.getDigest(), ticketId);
            log.info("【审批】工单 {} 已批准 approvedBy={} 凭据在案(tool={} digest={})",
                    ticketId, approver, t.getTool(), t.getDigest());
            return "工单 " + ticketId + " 已批准(approver=" + approver + ")";
        }).subscribeOn(Schedulers.boundedElastic());
    }

    // 凭据查询(HITL 门的眼):命中 = 已批准待消费;空 = 未批准(要拦)
    public Mono<String> peekApproval(String tool, String tenantId, String digest) {
        return Mono.fromCallable(() -> grants.peek(tool, tenantId, digest))
                .subscribeOn(Schedulers.boundedElastic());
    }

    // 凭据消费(工具体的手):条件 UPDATE 翻转 consumed——并发第二个执行者拿 null(一次性)
    public Mono<String> consumeApproval(String tool, String tenantId, String digest) {
        return Mono.fromCallable(() -> grants.consume(tool, tenantId, digest))
                .subscribeOn(Schedulers.boundedElastic());
    }

    // 执行完成回写(执行器调)
    public Mono<Void> markExecuted(String ticketId) {
        return Mono.fromRunnable(() -> tickets.markExecuted(ticketId))
                .subscribeOn(Schedulers.boundedElastic())
                .then();
    }

    // 查工单(端点与执行器前置校验口)
    public Mono<String> statusOf(String ticketId) {
        return Mono.fromCallable(() -> {
            ApprovalTicketEntity t = tickets.selectOneById(ticketId);
            if (t == null) {
                return "工单 " + ticketId + " 不存在";
            }
            boolean expired = PENDING.equals(t.getStatus()) && t.getExpiresAt() != null
                    && t.getExpiresAt().isBefore(OffsetDateTime.now());
            if (expired) {
                return "工单 " + ticketId + " 不存在或已过期";
            }
            return "工单 " + ticketId + ":status=" + t.getStatus()
                    + " tool=" + t.getTool()
                    + " params=" + t.getParams()
                    + " approvedBy=" + (t.getApprover() == null ? "-" : t.getApprover());
        }).subscribeOn(Schedulers.boundedElastic());
    }
}
```

审批端点（挂起/批准/查询三口；凭票执行口在步骤 2 落）：

```java
// test/test15/platform/controller/ApprovalController.java
package test.test15.platform.controller;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import test.test15.platform.service.ApprovalTicketService;

/**
 * 审批端点(控制面对审批人的唯一入口):submit 挂起 / approve 批准 / status 查询。
 * 凭票执行口本步不出现——执行器归工具域(toolhub),它的执行口在 §8.3 以
 * toolhub/OrderToolController 的 /refund-execute 追加;platform 只保留工单状态机与服务口。
 * 形态声明同全手册:学习态高危口一律 GET(为 curl 演示便利)——生产态高危动作必须 POST + 鉴权,
 * 审批人身份要过权限校验与升级链(11 夹 09 篇 §2.3);这里刻意收敛教学变量,别把"GET 能退款"带进生产习惯。
 */
@RestController
@RequestMapping("/test15/approval")
public class ApprovalController {

    // 高危工具名与 toolhub 的 RefundTools.TOOL_NAME 同值——字面量放这里,
    // 不 import toolhub 的任何类:依赖方向铁律 = toolhub → approval 单向(收尾④),反向 import 是包间环
    private static final String REFUND_TOOL = "execute-refund";

    private final ApprovalTicketService tickets;

    public ApprovalController(ApprovalTicketService tickets) {
        this.tickets = tickets;
    }

    // 手工挂起口(不经模型):给"先造票后验证"一条确定性路径;模型路径的票由 HITL 门自动挂起(步骤 4)
    @GetMapping("/submit")
    public Mono<String> submit(@RequestParam String tenantId, @RequestParam String orderId,
                               @RequestParam int amountYuan,
                               @RequestParam(defaultValue = "人工提交") String reason) {
        String canonical = ApprovalTicketService.canonicalSummary(orderId, amountYuan, reason);
        return tickets.createTicket(tenantId, REFUND_TOOL,
                        ApprovalTicketService.digest(canonical), canonical)
                .map(tid -> "审批工单已挂起:" + tid + "(30 分钟内未批准自动作废)");
    }

    // 批准:状态 CAS——双批准只有第一笔生效(验证见下)
    @GetMapping("/approve")
    public Mono<String> approve(@RequestParam String ticketId, @RequestParam String approver) {
        return tickets.approve(ticketId, approver);
    }

    @GetMapping("/status")
    public Mono<String> status(@RequestParam String ticketId) {
        return tickets.statusOf(ticketId);
    }
}
```

**✅ 立即验证**（重启 → 挂起 → 双出口看工单 → 双批准对照）：

```bash
curl -G 'http://127.0.0.1:8082/test15/approval/submit' --data-urlencode 'tenantId=acme' \
  --data-urlencode 'orderId=A1002' --data-urlencode 'amountYuan=1500' --data-urlencode 'reason=七天无理由'
```

```
审批工单已挂起:t-8f3a91c2(30 分钟内未批准自动作废)   # 工单号样本,以实测为准
```

```bash
docker exec postgres psql -U postgres -d test15 -c \
  "SELECT ticket_id,status,tenant_id,tool,digest,params,approver,expires_at FROM approval_ticket WHERE tenant_id='acme' ORDER BY created_at DESC LIMIT 1;"
curl -G 'http://127.0.0.1:8082/test15/approval/approve' --data-urlencode 'ticketId=t-8f3a91c2' --data-urlencode 'approver=boss'
curl -G 'http://127.0.0.1:8082/test15/approval/approve' --data-urlencode 'ticketId=t-8f3a91c2' --data-urlencode 'approver=boss-2'
curl -G 'http://127.0.0.1:8082/test15/approval/status' --data-urlencode 'ticketId=t-8f3a91c2'
docker exec postgres psql -U postgres -d test15 -c \
  "SELECT tool,tenant_id,digest,ticket_id,consumed FROM approval_grant WHERE tenant_id='acme';"
```

预期输出（工单行 + 批准后 approver/approved_at；**过期看 `expires_at`**——`status=pending AND expires_at < now()` 即"已超时"，不靠 TTL 消失）：

```
 ticket_id  | status  | tenant_id |      tool      |  digest  |                 params                  | approver |          expires_at
------------+---------+-----------+----------------+----------+-----------------------------------------+----------+-------------------------------
 t-8f3a91c2 | pending | acme      | execute-refund | 74e4ef1d | amountYuan=1500;orderId=A1002;reason=…   |          | 2026-12-04 23:xx:xx.xxx+08
(1 row)
工单 t-8f3a91c2 已批准(approver=boss)
工单 t-8f3a91c2 已被处理(版本已变),不能重复批准
工单 t-8f3a91c2:status=approved tool=execute-refund params=amountYuan=1500;orderId=A1002;reason=七天无理由 approvedBy=boss
      tool      | tenant_id |  digest  |  ticket_id  | consumed
----------------+-----------+----------+-------------+----------
 execute-refund | acme      | 74e4ef1d | t-8f3a91c2  | f
(1 row)
```

（digest 是可自验的确定性值：`SHA-256("amountYuan=1500;orderId=A1002;reason=七天无理由")` 的前 8 位 hex = `74e4ef1d`——读者拿 canonical 串自己算一遍，与文档逐字对得上。批准后 `approval_grant.consumed=false` 表示这张一次性凭据还没被消费。）

**失败排查**：

| 症状 | 根因 | 处置 |
|---|---|---|
| approve 回"不存在或已过期" | `expires_at` 到了（30 分钟窗口关闭）或工单号不存在 | 重新 submit 一张；验证节奏放快 |
| 双批准两笔都"已批准" | 条件 UPDATE 少了 `AND status='pending'` 谓词——成了普通覆盖写 | 条件 UPDATE 必须带状态谓词 + 过期谓词 |
| 批准后 grant 表没有行 | `insertIgnore` 没执行/事务回滚 | 查 approve 分支：CAS 影响 1 行后才铸造凭据 |
| 执行口 404/超时 | toolhub 调 platform 审批契约失败（baseUrl/端点写错，或 platform 未启动） | 先 curl `/test15/approval/status` 探活；依赖方向保持单向（执行器 → 审批契约），不引入反向 import |

## 8.3 步骤 2：高危执行器——锁三件套与看门狗

三问先行：它是干什么的 = 凭已批准工单落地退款，并保证"一张工单并发只有一个执行者"；为什么此刻就有 = 批准了不等于能随便执行——**两个运维同时点执行**会双双通过 `status=approved` 校验、双双落地、双双标记，"只执行一次"的审计语义被并发击穿；为什么退款落地是内存流水 = 学习态不接支付网关，治理骨架（锁/看门狗/状态机）与落地动作解耦，生产态换实现不动机关。

**机制框·锁三件套（06 夹 06 篇 §2/§3）**：分布式锁一步都省不得，三件各挡一类事故：

| 件 | 命令形态 | 挡的事故 |
|---|---|---|
| ① 加锁带 TTL | `setIfAbsent(key, token, TTL)`——SET NX PX 一条命令，写入与过期同发 | "先 SETNX 再 EXPIRE"两步写：两步之间持锁者崩溃 = 锁永生（死锁） |
| ② 锁值唯一 | 锁值 = `UUID.randomUUID()` 令牌 | A 超时后 B 持锁，A 回来 DEL 了 **B 的锁**——互斥击穿 |
| ③ 安全解锁 = Lua 判+删 | `GET == token 才 DEL`，判断与删除同一原子 | GET 判断与 DEL 之间隔着一次往返，锁刚好易主——两步必须原子 |

两条 06 夹口径一并立起：**响应式栈没有 MULTI/WATCH**（06 夹 06 篇实证结论）——多命令原子组合只有 Lua 一条路；**锁 TTL 的选择律**：TTL 必须 **大于任务最长执行时间**（否则临界区中途裸奔）且 **小于故障恢复容忍度**（否则持锁者崩了，别人干等一把永生锁）。两个约束夹出 30s：退款落地秒级完成（余量充足），持锁者崩溃最多 30s 后锁自动让位。**与迭代 7 的幂等闸分工**（07 夹 03 篇 §5 业务幂等）：那边是"先占坑（SETNX）→ 执行 → 回写"拦**重复消息**（同一 eventId），这边是"锁拦并发 + 状态机拦第二次"守**同一张工单**——闸管"别重放"，锁管"别撞车"，TTL 都按"长于最大重放/恢复窗口"选，同族机关各守各的对象。

```java
// test/test15/toolhub/client/ApprovalApiClient.java —— 工具域 → 管控面的审批契约(消费方侧定义)
package test.test15.toolhub.client;

import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.service.annotation.GetExchange;
import org.springframework.web.service.annotation.HttpExchange;
import org.springframework.web.service.annotation.PostExchange;
import reactor.core.publisher.Mono;

/**
 * 审批接口客户端:toolhub 不 import platform 的任何类——工单状态机在控制面,
 * 工具域只拿"票据/状态"两样结果。摘要(canonical + SHA-256)只在控制面一处计算,
 * 工具侧只传原文参数或模型原始 arguments——契约不复制,两端口径永远不会漂。
 * 学习态单进程自调用 8082;生产态换控制面地址,调用方代码零改动。
 */
@HttpExchange
public interface ApprovalApiClient {

    /** 工单状态(执行器前置校验) */
    @GetExchange("/test15/approval/status")
    Mono<String> status(@RequestParam String ticketId);

    /** 查凭据(审批门):arguments = 模型原始 JSON,摘要由控制面算 */
    @GetExchange("/test15/approval/peek")
    Mono<String> peek(@RequestParam String tool, @RequestParam String tenantId,
                      @RequestParam String arguments);

    /** 挂起工单(审批门):同样只传原始 arguments */
    @PostExchange("/test15/approval/ticket")
    Mono<String> createTicket(@RequestParam String tenantId, @RequestParam String tool,
                              @RequestParam String arguments);

    /** 消费一次性凭据(工具体):传结构化业务参数,canonical 由控制面算 */
    @GetExchange("/test15/approval/consume")
    Mono<String> consume(@RequestParam String tool, @RequestParam String tenantId,
                         @RequestParam String orderId, @RequestParam int amountYuan,
                         @RequestParam String reason);

    /** 执行完成回写 executed */
    @GetExchange("/test15/approval/mark-executed")
    Mono<String> markExecuted(@RequestParam String ticketId);
}
```

```java
// test/test15/toolhub/service/HighRiskRefundExecuteService.java —— 工具域执行器:凭票落地退款 + 锁三件套
package test.test15.toolhub.service;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Service;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import test.test15.toolhub.client.ApprovalApiClient;

/**
 * 高危退款执行器:凭已批准工单落地退款。锁三件套 + 看门狗保证"一张工单并发只执行一份"。
 * 与工单状态机分工:状态机拦"第二次"(executed 不可再执行),锁拦"同时执行"(两个执行者撞车)。
 * 退款落地 = 内存流水 + 日志(学习态);生产态这里调支付网关,网关侧幂等键下推见 15 夹 14 篇。
 */
@Service
public class HighRiskRefundExecuteService {

    private static final Logger log = LoggerFactory.getLogger(HighRiskRefundExecuteService.class);

    // 锁 TTL 选择律(06 夹 06 篇):> 任务最长执行时间(退款落地秒级,30s 余量足)
    // 且 < 故障恢复容忍度(持锁者崩了,最多等 30s 锁自动让位);看门狗周期(10s)必须再小于它
    private static final Duration LOCK_TTL = Duration.ofSeconds(30);

    // 解锁/续期脚本静态定型:判"还是我的"与"删/续"在同一原子内完成(响应式无 MULTI/WATCH,只有 Lua)
    private static final RedisScript<Long> UNLOCK = RedisScript.of(
            "if redis.call('GET', KEYS[1]) == ARGV[1] then return redis.call('DEL', KEYS[1]) "
                    + "else return 0 end", Long.class);
    private static final RedisScript<Long> RENEW = RedisScript.of(
            "if redis.call('GET', KEYS[1]) == ARGV[1] then return redis.call('PEXPIRE', KEYS[1], ARGV[2]) "
                    + "else return 0 end", Long.class);

    // 内存退款流水:ticketId → 落地文案(学习态;生产态 = 支付网关流水表)
    private final Map<String, String> refundRecords = new ConcurrentHashMap<>();

    private final ReactiveStringRedisTemplate redis;
    private final ApprovalApiClient approvals;   // ★ 本步修改:执行器迁入 toolhub,工单经 HTTP 契约读/写

    public HighRiskRefundExecuteService(ReactiveStringRedisTemplate redis, ApprovalApiClient approvals) {
        this.redis = redis;
        this.approvals = approvals;
    }

    private String lockKey(String ticketId) {
        return "test15:lock:approval:" + ticketId;   // 锁粒度 = 工单级:不同工单互不干扰(00 篇 §0.3 账本第 90 行)
    }

    // 执行主链:工单校验(HTTP 读状态) → 抢锁 → 看门狗护送落地 → HTTP 标记 executed → Lua 解锁
    public Mono<String> executeApproved(String tenantId, String orderId, int amountYuan, String ticketId) {
        return approvals.status(ticketId).flatMap(status -> {
            if (!status.contains("status=approved")) {
                // 已执行/待审批/不存在三类前置失败都从这里出去,文案区分审计语义
                return Mono.just(status.contains("status=executed")
                        ? "工单已执行过——同一工单只允许执行一次,重复执行须重新走审批"
                        : "工单不可执行(" + status + ")");
            }
            String token = UUID.randomUUID().toString();   // 唯一持有者令牌:解锁/续期的身份证明(全串,别截断)
            return redis.opsForValue().setIfAbsent(lockKey(ticketId), token, LOCK_TTL)
                    .flatMap(locked -> Boolean.TRUE.equals(locked)
                            ? runWithWatchdog(tenantId, orderId, amountYuan, ticketId, token)
                            : Mono.just("执行互斥:该工单正被其他执行者处理"));
        });
    }

    // 看门狗护送的临界区:每 10s 续期一次(周期必须 < TTL);续期返回 0 = 锁已易主(失锁探测)。
    // 学习态边界:看门狗是独立订阅,失锁只能【报警记录】,主链不自动取消——生产态把失锁信号接进主链取消
    private Mono<String> runWithWatchdog(String tenantId, String orderId, int amountYuan,
                                         String ticketId, String token) {
        Disposable watchdog = Flux.interval(Duration.ZERO, Duration.ofSeconds(10))
                .flatMap(i -> redis.execute(RENEW, List.of(lockKey(ticketId)),
                                List.of(token, String.valueOf(LOCK_TTL.toMillis()))).next())
                .flatMap(n -> n == 1 ? Mono.just(n)
                        : Mono.error(new IllegalStateException("lock-lost")))
                .doOnNext(n -> log.info("【看门狗】工单 {} 执行锁续期成功", ticketId))
                .doOnError(e -> log.error("【看门狗】失锁!终止工单 {} 的临界区", ticketId))
                .subscribe();
        return doRefund(tenantId, orderId, amountYuan, ticketId)
                .then(approvals.markExecuted(ticketId))
                .thenReturn("已执行:工单 " + ticketId + " 退款落地(订单 " + orderId + ",金额 " + amountYuan + " 元)")
                .doFinally(sig -> {
                    watchdog.dispose();   // 锁与心跳同生命周期:先停心跳再解锁
                    redis.execute(UNLOCK, List.of(lockKey(ticketId)), List.of(token))
                            .doOnNext(n -> log.info("【解锁】工单 {} 释放锁 n={}", ticketId, n))
                            .subscribe();
                });
    }

    // 退款落地:锁保护的"一段操作"(校验之后到标记 executed 之前都是临界区)
    private Mono<String> doRefund(String tenantId, String orderId, int amountYuan, String ticketId) {
        return Mono.fromCallable(() -> {
                    String record = "订单 " + orderId + " 退款 " + amountYuan + " 元(租户 " + tenantId + ")@"
                            + Instant.now();
                    refundRecords.put(ticketId, record);
                    log.info("【执行】工单 {} 退款落地:{}", ticketId, record);
                    return record;
                })
                .subscribeOn(Schedulers.boundedElastic());
    }

    // 低危退款(金额 ≤ 一千元,语料口径:超过一千元才高危):无工单无锁,不进审批域
    public Mono<String> executeLowRisk(String tenantId, String orderId, int amountYuan) {
        String rid = "lr-" + UUID.randomUUID().toString().substring(0, 8);
        return doRefund(tenantId, orderId, amountYuan, rid)
                .thenReturn("已执行(低危免审):订单 " + orderId + " 退款 " + amountYuan + " 元");
    }
}
```

审批契约端点增量（★ `ApprovalController` 补四口：peek/ticket/consume/mark-executed——审批门与工具体都经 HTTP 契约调用，摘要算法只在控制面一处；import 区新增 `org.springframework.web.bind.annotation.PostMapping`）：

```java
    // ★ 本步新增:peek —— 审批门查凭据(arguments = 模型原始 JSON;摘要只在控制面算)
    @GetMapping("/peek")
    public Mono<String> peek(@RequestParam String tool, @RequestParam String tenantId,
                             @RequestParam String arguments) {
        String canonical = ApprovalTicketService.canonicalFromJson(arguments);
        String digest = ApprovalTicketService.digest(canonical);
        return tickets.peekApproval(tool, tenantId, digest);
    }

    // ★ 本步新增:挂起 —— 审批门建单,参数摘要由控制面同源构建
    @PostMapping("/ticket")
    public Mono<String> ticket(@RequestParam String tenantId, @RequestParam String tool,
                               @RequestParam String arguments) {
        String canonical = ApprovalTicketService.canonicalFromJson(arguments);
        String digest = ApprovalTicketService.digest(canonical);
        return tickets.createTicket(tenantId, tool, digest, canonical);
    }

    // ★ 本步新增:消费一次性凭据 —— 工具体凭业务参数换票,canonical 只算这一处
    @GetMapping("/consume")
    public Mono<String> consume(@RequestParam String tool, @RequestParam String tenantId,
                                @RequestParam String orderId, @RequestParam int amountYuan,
                                @RequestParam String reason) {
        String canonical = ApprovalTicketService.canonicalSummary(orderId, amountYuan, reason);
        String digest = ApprovalTicketService.digest(canonical);
        return tickets.consumeApproval(tool, tenantId, digest);
    }

    // ★ 本步新增:执行完成回写 executed(toolhub 执行器经 HTTP 调)
    @GetMapping("/mark-executed")
    public Mono<String> markExecuted(@RequestParam String ticketId) {
        return tickets.markExecuted(ticketId).thenReturn("OK");
    }
```

toolhub 执行口增量（★ `OrderToolController` 追加凭票直连执行口——执行器归工具域后，这个入口从 platform 迁到这里；字段与构造器加 `HighRiskRefundExecuteService refunds`）：

```java
    // ★ 本步新增:凭票直连执行(不经模型):确定性演示锁三件套;模型路径走同一执行方法
    @GetMapping("/refund-execute")
    public Mono<String> refundExecute(@RequestParam String ticketId, @RequestParam String tenantId,
                                      @RequestParam String orderId, @RequestParam int amountYuan) {
        return refunds.executeApproved(tenantId, orderId, amountYuan, ticketId);
    }
```

**✅ 立即验证**（凭票执行 → 重复执行被状态机拦 → 手工占锁看互斥）：

```bash
# 新造一张票并批准(上一张已 executed)
curl -G 'http://127.0.0.1:8082/test15/approval/submit' --data-urlencode 'tenantId=acme' \
  --data-urlencode 'orderId=A1002' --data-urlencode 'amountYuan=1500'
curl -G 'http://127.0.0.1:8082/test15/approval/approve' --data-urlencode 'ticketId=<票号>' --data-urlencode 'approver=boss'
# 凭票执行,随后立刻重复执行同一张票
curl -G 'http://127.0.0.1:8082/test15/tool/refund-execute' --data-urlencode 'ticketId=<票号>' \
  --data-urlencode 'tenantId=acme' --data-urlencode 'orderId=A1002' --data-urlencode 'amountYuan=1500'
curl -G 'http://127.0.0.1:8082/test15/tool/refund-execute' --data-urlencode 'ticketId=<票号>' \
  --data-urlencode 'tenantId=acme' --data-urlencode 'orderId=A1002' --data-urlencode 'amountYuan=1500'
```

预期输出（第一次真执行 + `【执行】【看门狗】【解锁】`日志；第二次被状态机拦——语料第二条的工程兑现）：

```
已执行:工单 t-5c22e7b0 退款落地(订单 A1002,金额 1500 元)
工单已执行过——同一工单只允许执行一次,重复执行须重新走审批
```

```
【审批】工单 t-5c22e7b0 已批准 approvedBy=boss 凭据在案(tool=execute-refund digest=8b19f652)
【执行】工单 t-5c22e7b0 退款落地:订单 A1002 退款 1500 元(租户 acme)@…
【看门狗】工单 t-5c22e7b0 执行锁续期成功
【解锁】工单 t-5c22e7b0 释放锁 n=1
```

（digest=8b19f652 与 §8.2 票上的 74e4ef1d **不同是该有的不同**：本步 submit 没带 `reason` 参数、落默认值"人工提交"，canonical 串不同 → 摘要必不同——"同一组参数才共享凭据"正是批准粒度 = 参数摘要的现场。）

**锁互斥的确定性演示**（redis-cli 手工占锁，让"执行互斥"分支肉眼可见）——**锁按 ticketId 分键**，手工占锁必须占"本次要执行的那张新票"的锁键，占旧票的锁罩不住新执行：

```bash
curl -G 'http://127.0.0.1:8082/test15/approval/submit' --data-urlencode 'tenantId=acme' \
  --data-urlencode 'orderId=A1001' --data-urlencode 'amountYuan=1680'
curl -G 'http://127.0.0.1:8082/test15/approval/approve' --data-urlencode 'ticketId=<新票号>' --data-urlencode 'approver=boss'
docker exec redis redis-cli --no-auth-warning -a root -n 13 \
  SET test15:lock:approval:<新票号> hand-held PX 30000   # 手工占住这张票的锁
curl -G 'http://127.0.0.1:8082/test15/tool/refund-execute' --data-urlencode 'ticketId=<新票号>' \
  --data-urlencode 'tenantId=acme' --data-urlencode 'orderId=A1001' --data-urlencode 'amountYuan=1680'
docker exec redis redis-cli --no-auth-warning -a root -n 13 DEL test15:lock:approval:<新票号>
curl -G 'http://127.0.0.1:8082/test15/tool/refund-execute' --data-urlencode 'ticketId=<新票号>' \
  --data-urlencode 'tenantId=acme' --data-urlencode 'orderId=A1001' --data-urlencode 'amountYuan=1680'
docker exec redis redis-cli --no-auth-warning -a root -n 13 \
  TTL test15:lock:approval:<新票号>   # 执行后锁应已不存在(TTL 对不存在键返回 -2)
```

预期现象：占锁期间执行返回 `执行互斥:该工单正被其他执行者处理`；DEL 后同一命令正常执行；执行结束锁键消失（TTL = -2）。**失败排查**：重复执行返回了"已执行"之外的文案 → 状态串包含判断失灵（`/approval/status` 对照看 status 值）；看门狗日志刷"失锁" → 续期周期（10s）比 TTL（30s）还长的配置错误；解锁 n=0 → token 传错（UUID 全串别截断）；占锁期间执行居然成功 → 锁键里的票号与 curl 带的不是同一张（锁按 ticketId 分键）。

## 8.4 步骤 3：退款工具本体——@Tool 声明与金额判线

三问先行：它是干什么的 = 平台第二个工具居民（执行退款）的能力声明与判线逻辑；为什么此刻就有 = HITL 门拦的是"对它的调用"，被拦对象得先有身体；为什么判线写在工具体内 = 只有工具体知道参数语义（金额在哪个字段、阈值是多少），治理层只认"工具名 + 摘要"。**工具 description 只写能力，不写"高危"之类评语**——评语会诱导模型先找用户确认而不发起调用（05 夹 07 篇实测坑：写"高危"后模型自作主张直接回复用户，`tool_calls` 根本不发出来）；风险评级是治理层的事，写在危险名单里。

```java
// test/test15/toolhub/service/RefundTools.java
package test.test15.toolhub.service;

import java.time.Duration;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import test.test15.toolhub.client.ApprovalApiClient;

/**
 * 退款工具(toolhub 第二位居民,高危域)。
 * description 只写"能做什么"——不写"高危"之类评语:评语会诱导模型先找用户确认
 * 而不发起调用(05 夹 07 篇实测坑);风险判线在工具体内,拦截在 HITL 门(步骤 4)。
 * 语料 kb-refund 口径:单笔超一千元 = 高危,凭已批准工单执行;不超过 = 低危免审。
 */
@Service
public class RefundTools {

    private static final Logger log = LoggerFactory.getLogger(RefundTools.class);

    public static final String TOOL_NAME = "execute-refund";   // 危险名单/HITL 门按这个名字识别
    static final int HIGH_RISK_THRESHOLD = 1000;               // 语料:单笔退款金额超过一千元 = 高危

    private final ApprovalApiClient approvals;               // ★ 本步修改:审批凭据经 HTTP 契约取
    private final HighRiskRefundExecuteService refunds;

    public RefundTools(ApprovalApiClient approvals, HighRiskRefundExecuteService refunds) {
        this.approvals = approvals;
        this.refunds = refunds;
    }

    @Tool(name = "execute-refund",
          description = "为订单执行退款。提供订单号、退款金额(元)与退款原因,返回退款受理结果。")
    public String executeRefund(
            @ToolParam(description = "订单号,形如 A1002", required = true) String orderId,
            @ToolParam(description = "退款金额,单位元,整数", required = true) int amountYuan,
            @ToolParam(description = "退款原因", required = true) String reason,
            ToolContext toolContext) {
        // 身份纪律同 query-order:租户只从 toolContext 读——应用经 options 注入的旁路,模型看不见也改不了
        String tenantId = String.valueOf(toolContext.getContext().get("tenantId"));
        if (amountYuan > HIGH_RISK_THRESHOLD) {
            // 高危:凭据消费(一次性)。摘要(canonical + SHA-256)只在控制面计算——
            // 工具侧只传结构化业务参数,契约不复制,两端不可能算出两个摘要
            String ticketId = approvals.consume(TOOL_NAME, tenantId, orderId, amountYuan, reason)
                    .block(Duration.ofSeconds(5));   // 本链在 boundedElastic,同步等待合法
            if (ticketId == null || ticketId.isBlank()) {
                // 无凭据(直查口绕过 HITL 门/凭据已被并发消费):文本回填给模型,据实转告——错误是输出
                log.info("【工具】execute-refund 高危无凭据 orderId={} amount={}", orderId, amountYuan);
                return "退款 " + amountYuan + " 元超过一千元,属高危操作:需先经人工审批,凭审批工单执行";
            }
            log.info("【工具】execute-refund 凭工单 {} 放行 orderId={} amount={}", ticketId, orderId, amountYuan);
            return callExecutor(refunds.executeApproved(tenantId, orderId, amountYuan, ticketId));
        }
        // 低危:免审直退(不进审批域)——对照实验:退 B2001(249 元)不走审批
        log.info("【工具】execute-refund 低危免审 orderId={} amount={}", orderId, amountYuan);
        return callExecutor(refunds.executeLowRisk(tenantId, orderId, amountYuan));
    }

    // @Tool 是同步签名(需同步返回):工具方法内 block 桥接响应式链——合法前提是本链运行在
    // boundedElastic(ChatService 的 fromCallable 挪线程/直查口的同款包法),EventLoop 禁手不破
    private String callExecutor(Mono<String> chain) {
        return chain.block(Duration.ofSeconds(30));
    }
}
```

直查口增量（零 LLM 确定性验证工具体的两条分支——`OrderToolController` 整方法替换，★ 字段与构造加 `RefundTools`、import 区新增 `RefundTools` 一行）：

```java
    // ★ 本步修改:字段与构造参数加 RefundTools
    private final RefundTools refundTools;

    public OrderToolController(OrderTools orderTools, RefundTools refundTools) {
        this.orderTools = orderTools;
        this.refundTools = refundTools;
    }

    // ★ 本步新增:退款直查口——绕过模型直接执行工具逻辑(零 LLM,确定性输出)
    @GetMapping("/refund")
    public Mono<String> refund(@RequestParam String orderId, @RequestParam int amountYuan,
                               @RequestParam String tenantId,
                               @RequestParam(defaultValue = "直查演示") String reason) {
        return Mono.fromCallable(() ->
                        refundTools.executeRefund(orderId, amountYuan, reason,
                                new ToolContext(Map.of("tenantId", tenantId))))
                .subscribeOn(Schedulers.boundedElastic());
    }
```

**✅ 立即验证**（重启 → 直查两连——低危与高危各一发，确定性输出）：

```bash
curl -G 'http://127.0.0.1:8082/test15/tool/refund' --data-urlencode 'orderId=B2001' \
  --data-urlencode 'amountYuan=249' --data-urlencode 'tenantId=globex'
curl -G 'http://127.0.0.1:8082/test15/tool/refund' --data-urlencode 'orderId=A1002' \
  --data-urlencode 'amountYuan=1500' --data-urlencode 'tenantId=acme'
```

```
已执行(低危免审):订单 B2001 退款 249 元          # 低危分支:免审直退 + 【工具】低危免审行
退款 1500 元超过一千元,属高危操作:需先经人工审批,凭审批工单执行   # 高危分支:无凭据文本回填 + 【工具】高危无凭据行
```

**失败排查**：两发都回了低危文案 → 阈值判线用错字段（金额是 `int` 不是 string 比较）；高危无凭据文案没出现、直接"已执行" → 直查口绕过了判线（高危分支没写或阈值改小了）；500 + `ToolContext is required` → 直查没传 `new ToolContext(...)`——挂工具与传 context 两行必须成对（6 篇 §6.5 同款坑）。

## 8.5 步骤 4：HITL 门——装饰 ToolCallingManager（三落点唯一正解）

三问先行：它是干什么的 = 给工具执行层装全局咽喉：危险工具先查凭据、未批准拒绝回填、批准放行；为什么此刻就有 = 工具体会判线（步骤 3），但**拦截必须发生在执行之前**且**覆盖所有执行路径**（问答链/直查口/未来的 MCP 工具）；为什么是装饰 Manager 而不是 Advisor = 下方机制框三条理由，这是 05 夹 07 篇 §9 的唯一正解。

**机制框·HITL 三落点对照（05 夹 07 篇 §9 + 11 夹 09 篇 §4，2.1.0 javap 实证）**：

| 落点 | 形态 | 覆盖面 | 本工程取舍 |
|---|---|---|---|
| ① ToolCallingManager 装饰器（**主落点**） | `implements ToolCallingManager` 内部委托默认实现 | **单一执行入口，天然覆盖 100%**——无论 ChatClient 还是手工循环、循环多少轮、静态还是动态工具（含未来的 MCP 远端工具），每次执行必经 `executeToolCalls` | ✅ 本迭代就是它 |
| ② ToolCallback 包装层 | 每个危险工具包一层回调 | 只覆盖显式装配的回调；离业务最近、最可测试 | 不另做——装配处两套包装与门重复 |
| ③ 自定义 ToolAdvisor | 继承 `ToolCallingAdvisor` 覆写五对 protected 钩子（`doInitializeLoop/doBeforeCall/doAfterCall/doFinalizeLoop` ±Stream + `doGetNextInstructionsForToolCall`；2.0.0 起 javap 实证全部存在） | 审批缝长在循环本体内部，每轮模型调用前后一对钩子；**order > DEFAULT_ORDER(HP+300) 即进循环内**；单 ToolAdvisor 不变量——链上恰好一个，两个显式抛 ISE；链上已有自定义时自动注册让位 | 不做——Advisor 拿不到参数粒度（见下） |
| ④ 手工循环（第四形态） | 不用 ChatClient，自管 while 循环 | 完全自管——官方明示会丢观测与 advisor 组合 | 不用 |

为什么 ③ 不够：`ToolCallingAdvisor` 只**编排**（决定何时调 `executeToolCalls`），单个工具的参数在响应消息里，"按工具+参数摘要判"的审批在 Advisor 层够不着——自己写审批 Advisor 等于重新实现整个循环（轮次、历史续接、returnDirect 短路），重复造框架已有且仍在演进的轮子。**2.1.0 认知锚**：框架新增了声明式确认钩子——`@Tool.requiresConfirmation()` 属性 + `ToolCallConfirmationPolicy`（`none()/fromToolMetadata()/forTools(String...)`）+ `executeToolCalls(Prompt, ChatResponse, ToolCallDecisions)` 三参重载（均 javap 实证）——它解决"这一轮要不要人确认"；本工程的审批需要"**建工单 + 跨请求凭据 + 30 分钟窗口**"，声明式钩子装不下，所以主路径仍是装饰器（两者不互斥，MCP 工具的声明式确认在迭代 26 对照）。

```java
// test/test15/toolhub/service/RefundGuardToolCallingManager.java
package test.test15.toolhub.service;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.model.tool.ToolExecutionResult;
import org.springframework.ai.tool.definition.ToolDefinition;
import test.test15.toolhub.client.ApprovalApiClient;

/**
 * HITL 门(工具执行层的全局咽喉):implements ToolCallingManager,内部委托 DefaultToolCallingManager。
 * 三条理由决定"装饰 Manager 而不是 Advisor"(05 夹 07 篇 §9.2):
 * ① 单一执行入口——所有执行必经 executeToolCalls,装饰这里 = 覆盖 100% 执行;
 * ② Advisor 拿不到参数粒度——审批按"工具+参数摘要"判,Advisor 层够不着;
 * ③ 拒绝回填不炸对话——未批准以"回答"出现,不是以异常出现。
 * 注册唯一入口 = ToolConfig 的 @Bean(实现类不标 @Service:同类型双注册是按类型注入的歧义源)。
 */
public class RefundGuardToolCallingManager implements ToolCallingManager {

    private static final Logger log = LoggerFactory.getLogger(RefundGuardToolCallingManager.class);

    // 危险名单:名字在这里的工具,执行前必过审批门。风险评级是治理层的事,不写进工具 description
    private static final Set<String> DANGEROUS_TOOLS = Set.of(RefundTools.TOOL_NAME);

    private final ToolCallingManager delegate;
    private final ApprovalApiClient approvals;   // ★ 本步修改:凭据/工单经 HTTP 契约,摘要由控制面算

    public RefundGuardToolCallingManager(ApprovalApiClient approvals) {
        // 2.1.0 实证:ToolCallingManager.builder() 静态工厂(返回 DefaultToolCallingManager.Builder);
        // 观测/解析器/异常处理器/工具 limits 沿用默认——门只加审批,不换骨架
        this.delegate = ToolCallingManager.builder().build();
        this.approvals = approvals;
    }

    @Override
    public List<ToolDefinition> resolveToolDefinitions(ToolCallingChatOptions chatOptions) {
        return delegate.resolveToolDefinitions(chatOptions);   // 定义解析直通:门只拦执行,不拦声明
    }

    @Override
    public ToolExecutionResult executeToolCalls(Prompt prompt, ChatResponse chatResponse) {
        // 工具调用意图在响应消息里:找到带 toolCalls 的 AssistantMessage(默认实现同款取法)
        AssistantMessage assistantMessage = chatResponse.getResults().stream()
                .filter(g -> !g.getOutput().getToolCalls().isEmpty())
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("No tool call requested by the chat model"))
                .getOutput();
        // 身份照旧走 toolContext:被治理方的参数不可信,身份绝不从 arguments 里"猜"
        String tenantId = extractTenant(prompt);
        for (AssistantMessage.ToolCall toolCall : assistantMessage.getToolCalls()) {
            // 审计逐笔:谁(租户)在何时想调什么工具、带什么参数——审计行是本迭代的验证出口之一
            log.info("【审计】工具执行请求 tenant={} tool={} arguments={}",
                    tenantId, toolCall.name(), toolCall.arguments());
            if (!DANGEROUS_TOOLS.contains(toolCall.name())) {
                continue;   // 非危险工具直通
            }
            // 批准粒度 = 工具 + 参数摘要:摘要只在控制面算,门只传模型原始 arguments(契约不复制)
            String ticketId = approvals.peek(toolCall.name(), tenantId, toolCall.arguments())
                    .block(Duration.ofSeconds(5));   // 本链运行在 boundedElastic,同步等待合法
            if (ticketId == null || ticketId.isBlank()) {
                // 未批准 → 挂起工单 + 拒绝回填。block 有纪律:本链运行在 boundedElastic
                // (ChatService 的 fromCallable 挪线程),executeToolCalls 是同步方法;
                // 生产态审批工作流异步挂起/恢复,完整设计见 11 夹 09 篇 §5
                String tid = approvals.createTicket(tenantId, toolCall.name(), toolCall.arguments())
                        .block(Duration.ofSeconds(5));
                log.info("【审批门】拦截 tenant={} tool={} → 挂起工单 {}", tenantId, toolCall.name(), tid);
                return rejectWithMessage(prompt, chatResponse, toolCall,
                        "该操作需人工审批,审批单号 " + tid + "(30 分钟内未批准自动作废)。"
                                + "请向用户说明退款已进入审批流程,批准后重新发起即可执行。");
            }
            // 已批准 → 放行。消费不在这里:一次性消费权留给工具体(executeRefund 里 consumeApproval
            // 取出即删)——门上提前消费,批准后的执行在工具体永远拿到 null,"高危无凭据"回填,
            // 放行-凭工单-落地-解锁四行审计链断在【工具】那一行
            log.info("【审批门】放行 tenant={} tool={} 凭工单 {}", tenantId, toolCall.name(), ticketId);
        }
        // 全部通过:委托默认实现——两级查找/Observation/异常回填/工具 limits 全部继承
        return delegate.executeToolCalls(prompt, chatResponse);
    }

    // 拒绝回填:不抛异常——把"拒绝说明"当工具结果回填,模型会向用户转述审批要求,对话自然继续
    private ToolExecutionResult rejectWithMessage(Prompt prompt, ChatResponse chatResponse,
                                                  AssistantMessage.ToolCall toolCall, String message) {
        AssistantMessage assistantMessage = chatResponse.getResult().getOutput();
        ToolResponseMessage rejection = ToolResponseMessage.builder()
                .responses(List.of(new ToolResponseMessage.ToolResponse(
                        toolCall.id(), toolCall.name(), message)))
                .build();
        List<Message> history = new ArrayList<>(prompt.getInstructions());
        history.add(assistantMessage);   // ★ 顺序:assistant(带 toolCalls)在前,工具结果在后——与默认实现一致
        history.add(rejection);
        return ToolExecutionResult.builder()
                .conversationHistory(history)
                .returnDirect(false)
                .build();
    }

    // 租户从 toolContext 读;没有 context = unknown(漏传 toolContext 时兜底,拒绝分支照走)
    private String extractTenant(Prompt prompt) {
        if (prompt.getOptions() instanceof ToolCallingChatOptions opts
                && opts.getToolContext().get("tenantId") != null) {
            return String.valueOf(opts.getToolContext().get("tenantId"));
        }
        return "unknown";
    }
}
```

`ToolConfig` 整方法替换（★ 两处：Provider 加退款工具 + 新增门 Bean 顶替自动装配）：

```java
// test/test15/toolhub/config/ToolConfig.java —— 整方法替换:工具注册 + HITL 门顶替默认执行层
package test.test15.toolhub.config;

import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.support.WebClientAdapter;
import org.springframework.web.service.invoker.HttpServiceProxyFactory;
import test.test15.toolhub.client.ApprovalApiClient;
import test.test15.toolhub.service.OrderTools;
import test.test15.toolhub.service.RefundGuardToolCallingManager;
import test.test15.toolhub.service.RefundTools;

/**
 * 工具显式注册(迭代 8 增量:审批门顶替默认 ToolCallingManager)。
 * ★ 跨微服务纪律:审批凭据经 ApprovalApiClient 走 HTTP——toolhub 不 import platform 任何类。
 */
@Configuration
public class ToolConfig {

    @Bean
    public MethodToolCallbackProvider toolCallbackProvider(OrderTools orderTools, RefundTools refundTools) {
        // ★ 本步修改:两个工具对象一起扫——@Component + @Tool 无自动收集,显式 Provider 是唯一入口
        return MethodToolCallbackProvider.builder().toolObjects(orderTools, refundTools).build();
    }

    // ★ 本步新增:审批契约客户端——接口定义在 toolhub/client,提供方是 platform 的 REST 端点
    @Bean
    public ApprovalApiClient approvalApiClient() {
        WebClient webClient = WebClient.builder()
                .baseUrl("http://127.0.0.1:8082")   // 学习态单进程自调用;生产态换控制面地址
                .build();
        return HttpServiceProxyFactory.builderFor(WebClientAdapter.create(webClient))
                .build()
                .createClient(ApprovalApiClient.class);
    }

    // ★ 本步新增:审批门顶替自动装配的 ToolCallingManager——自动装配是 @ConditionalOnMissingBean
    // (spring-ai-autoconfigure-model-tool 2.1.0 实证),自定义 Bean 一注册即全局生效:
    // ChatService/直查口/未来 MCP 工具全部过门,"单一执行入口覆盖 100%"就在这一行。
    // 门实例就地构建、不另标 @Service:容器里 ToolCallingManager 类型只此一个 Bean——
    // 实现类再标 @Service 就是同类型双注册,按类型注入出现双候选(歧义/静默换桩的同族事故)
    @Bean
    public ToolCallingManager toolCallingManager(ApprovalApiClient approvals) {
        return new RefundGuardToolCallingManager(approvals);
    }
}
```

`ChatService` 整类替换（★ 挂退款工具——构造加参 + `.tools()` 两件套）：

```java
// test/test15/chat/service/ChatService.java —— 整类替换:问答链接上退款工具(接口契约版)
package test.test15.chat.service;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * 公共问答服务(迭代 8 增量:工具表加退款——高危拦截不在这层,在 HITL 门)。
 * 出口形态按能力约束分岔(本迭代的核心演进决策):
 * - answer(...) 单值:带全部工具(含高危退款)——工具循环是同步的,RefundTools 内部
 *   要 block 桥接响应式执行器,整条链必须跑在 boundedElastic,EventLoop 不沾;
 * - chat(...) 流式:只带低危内存工具(query-order),高危退款不进流式链。
 * 这不是回退流式习惯,是"能力约束推着形态走":能流式的走流式,同步阻塞工具的链必须挪线程。
 * ★ 跨微服务纪律:工具经 ToolCallbackProvider 接口注入——chat 零 toolhub import;
 *   工具名过滤是"请求级选型",提供方增删工具不改这里(生产态换 HTTP/MCP 远程回调同形)。
 */
@Service
public class ChatService {

    private final ChatClient chat;
    private final List<ToolCallbackProvider> toolProviders;   // ★ 本步修改:工具接口 Bean(toolhub 装配)

    public ChatService(ChatClient chat, List<ToolCallbackProvider> toolProviders) {   // ★ 本步修改
        this.chat = chat;
        this.toolProviders = toolProviders;
    }

    // ★ 本步新增:工具版单值出口(REST 主链)——工具循环/审批门/执行器的 block
    // 全部发生在这条 boundedElastic 线程上,EventLoop 保持畅通
    public Mono<String> answer(String question, String conversationId) {
        String tenantId = conversationId.substring(0, conversationId.indexOf(':'));
        return Mono.fromCallable(() ->
                        chat.prompt()
                                .user(question)
                                .advisors(a -> a.param(ChatMemory.CONVERSATION_ID, conversationId))
                                // ★ 本步修改:工具表按契约名选——查订单(低危)与退款(高危,过门)同链可见
                                .tools(selectTools(Set.of("query-order", "execute-refund")))
                                .toolContext(Map.of("tenantId", tenantId))
                                .call()
                                .content())
                .subscribeOn(Schedulers.boundedElastic());
    }

    // 流式出口:只挂低危内存工具——高危工具内部 block,不能落在事件循环的流式链上(本迭代边界)
    public Flux<String> chat(String question, String conversationId) {
        String tenantId = conversationId.substring(0, conversationId.indexOf(':'));
        return chat.prompt()
                .user(question)
                .advisors(a -> a.param(ChatMemory.CONVERSATION_ID, conversationId))
                .tools(selectTools(Set.of("query-order")))
                .toolContext(Map.of("tenantId", tenantId))
                .stream()
                .content();
    }

    /** 按契约名从接口 Bean 里选工具——不引用工具实现类,提供方换实现这里零改动 */
    private ToolCallback[] selectTools(Set<String> names) {
        return toolProviders.stream()
                .flatMap(p -> Arrays.stream(p.getToolCallbacks()))
                .filter(t -> names.contains(t.getToolDefinition().name()))
                .toArray(ToolCallback[]::new);
    }
}
```

REST 端点随之换出口（★ 一处修改；构造器与字段不动）。**高危工具进链后，主链必须是单值出口**——工具循环同步执行、RefundTools 内部 `block`，整条链只有跑在 `boundedElastic` 上才合法；SSE 入口（只挂低危工具）保持流式：

```java
    // ★ 本步修改:REST 主链切到工具版单值出口 answer(...)——能力约束推着出口形态走
    @GetMapping
    public Mono<String> chat(@RequestParam String tenantId,
                             @RequestParam(defaultValue = "default") String sessionId,
                             @RequestParam String question) {
        String conversationId = tenantId + ":" + sessionId;
        return rateLimitService.tryAcquire(tenantId)
                .flatMap(allowed -> allowed
                        ? chatService.answer(question, conversationId)
                        : Mono.just("当前租户请求过于频繁,请稍后再试"));
    }
```

**机制框·工具循环边界与 2.1.0 Tool Call Limits（05 夹 07 篇 §10 版本边界段，javap 实证）**：迭代 6 立过"框架无轮次上限"的 2.0.0 口径——**2.1.0 起作废**：`DefaultToolCallingManager` 内建了工具调用限制（`DEFAULT_MAX_CALLS_PER_TOOL = 40`、`DEFAULT_MAX_TOTAL_TOOL_CALLS = 150`，常量实证），配置键族 `spring.ai.tools.limits.max-calls-per-tool-default` / `max-calls-per-tool.<工具名>` / `max-total-tool-calls` / `excluded-tools`（值 `-1` = 关上限）、超限行为 `on-limit-exceeded` = `THROW`（默认，抛异常）或 `RETURN_ERROR_RESPONSE`（错误回填，对话不炸）。**为什么本迭代不重写轮次熔断**：05 夹 07 篇 Demo 4 的 `MAX_ROUNDS` 手工计数在 2.0.0 是必备品，在 2.1.0 已被框架收编——装饰器只加审批，边界治理不重复造；自研轮次/墙钟/Token 三维预算（预算判"下一轮会不会超"）是长任务的事，完整预算治理留迭代 21。

**✅ 立即验证**（重启 → 模型全链五拍：拦截 → 看票 → 批准 → 放行 → 二次新票）：

```bash
curl -G 'http://127.0.0.1:8082/test15/chat' --data-urlencode 'tenantId=acme' --data-urlencode 'sessionId=s-801' \
  --data-urlencode 'question=退掉订单 A1002,退 1500 元,原因是七天无理由'
```

预期现象（**形态档**，单号与措辞以实际返回为准）：回答含"审批单号 t-xxxx"与"30 分钟"——模型把拒绝回填如实转告；控制台同步出现审计与拦截两行：

```
【审计】工具执行请求 tenant=acme tool=execute-refund arguments={"orderId":"A1002","amountYuan":1500,"reason":"七天无理由"}
【审批门】拦截 tenant=acme tool=execute-refund → 挂起工单 t-9d41c7e2
```

```bash
docker exec postgres psql -U postgres -d test15 -c \
  "SELECT ticket_id,status,tenant_id,tool,digest,params,approver,expires_at FROM approval_ticket WHERE ticket_id='t-9d41c7e2';"
curl -G 'http://127.0.0.1:8082/test15/approval/approve' --data-urlencode 'ticketId=t-9d41c7e2' --data-urlencode 'approver=boss'
# 批准后同一句话再问
curl -G 'http://127.0.0.1:8082/test15/chat' --data-urlencode 'tenantId=acme' --data-urlencode 'sessionId=s-801' \
  --data-urlencode 'question=退掉订单 A1002,退 1500 元,原因是七天无理由'
docker exec postgres psql -U postgres -d test15 -c \
  "SELECT status, approver, executed_at FROM approval_ticket WHERE ticket_id='t-9d41c7e2';"
```

预期现象：第二问的回答含"已执行/退款落地"（**形态档**）；日志四行连成一条审计链——`【审批门】放行 tenant=acme tool=execute-refund 凭工单 t-9d41c7e2` → `【工具】execute-refund 凭工单 t-9d41c7e2 放行` → `【执行】工单 t-9d41c7e2 退款落地…` → `【解锁】… n=1`；psql 确认 `status = executed`。**批准后同一句再问第三次**（凭据已消费）：回答里是**新的审批单号**——每次执行都要一张新票，"批准一次只授权一次执行"的口径经模型路径兑现。

**失败排查**：

| 症状 | 根因 | 处置 |
|---|---|---|
| 模型不发起工具调用，直接口头回答"退款属于高危需要审批" | 工具 description 写了"高危"评语，诱导模型先确认不发起调用（实测坑） | description 只写能力；删评语重试 |
| 回答含审批单号但日志没有【审批门】行 | 工具没过门——门 Bean 没生效（自动装配的 ToolCallingManager 还在位） | 查 ToolConfig 的 `toolCallingManager` Bean 是否声明 |
| approve 后同句仍回新审批单号（凭据没命中） | 摘要不同源——门侧 `canonicalFromJson` 与工具体 `canonicalSummary` 键序/格式不一致 | 两边对照同一组参数逐字 diff 摘要串；TreeMap 键序别动 |
| 第二问 500 + `IllegalStateException: No tool call requested` | 响应里没有带 toolCalls 的消息就进了门（直查口漏传 tools 时的边角） | 门只在 `getToolCalls()` 非空时才被走到——检查请求是否真的挂了工具 |
| 凭据命中但执行互斥 | 上一轮执行的看门狗还没释放锁（30s TTL 未到） | 等锁过期或 DEL 后再验；排查见 §8.3 |

## 8.6 迭代 8 收尾六件套

**① 自检四问**：

1. HITL 正解为什么是装饰 ToolCallingManager，写一个拦截 Advisor 不行吗？（→ §8.5 机制框：单一执行入口覆盖 100%/Advisor 拿不到参数粒度/拒绝回填不炸对话——三条缺一条就得重写循环）
2. 批准为什么用状态 CAS、执行为什么用锁，判据是什么？（→ §8.2 机制框：条件 UPDATE 管一次状态迁移，锁管一段操作；批准改一行状态，执行跑一段临界区）
3. "一次性凭据"防的是什么？凭据被消费后同句再问会发生什么？（→ §8.5：批准一次只授权一次执行；消费后再问命中不了凭据 → 挂新票 → 每次执行都要一张新审批单）
4. 看门狗续期返回 0 意味着什么？为什么 TTL 定 30s？（→ §8.3：token 不是自己的 = 锁已易主，临界区继续跑就是裸奔；TTL > 任务最长执行时间 且 < 故障恢复容忍度，周期再小于 TTL）

**② 表与键清单**（本迭代新增 2 表 + 1 键）：

| 表 / 键 | 结构 | 保留/窗口 | 谁写的 |
|---|---|---|---|
| `approval_ticket` | PG 工单表（六字段 + 三时间戳） | `expires_at` 30 分钟窗口；批准/执行行永久保留作审计 | ApprovalTicketService |
| `approval_grant` | PG 凭据表（tool+tenant+digest 主键，consumed） | 一次性；消费后行保留作审计 | ApprovalTicketService |
| `test15:lock:approval:{ticketId}` | String 锁（UUID token） | 30s + 看门狗续期 | HighRiskRefundExecuteService |

Kafka 零新增；Redis 只留执行锁（临时态），工单与凭据在 PG——多实例部署天然共享，不再有"进程内凭据是隐性单点"的旧坑。

**③ 工程结构盘点**：platform 微服务 +6 类（service 1：ApprovalTicketService + controller 1：ApprovalController + entity 2：ApprovalTicketEntity/ApprovalGrantEntity + mapper 2：ApprovalTicketMapper/ApprovalGrantMapper；高危执行器已迁出）；toolhub 微服务 +4 类（service 3：RefundTools/RefundGuardToolCallingManager/HighRiskRefundExecuteService + client 1：ApprovalApiClient）；ToolConfig/OrderToolController/ChatService 增量。共 **45 类 + 启动类**。**00 篇 §0.4 地图修正**：审批状态机留 platform；**高危执行器归 toolhub（谁执行谁拥有）**；toolhub 补 `client/ApprovalApiClient(8)`——跨微服务只走 HTTP，toolhub 零 platform import。

**④ 坐标系回报**：**控制面** platform 微服务的审批两类上岗（工单状态机 + 审批端点）——HITL 是控制面最重的一块，人工闸门本身就是控制面权力；**数据面** toolhub 微服务的 HITL 门是"数据面执行层上的控制面插口"——治理插在执行必经之路（单一咽喉），不在业务代码里散落 if；**持久化面** +2 表（工单/凭据）；**Redis** +1 键域（执行锁，临时态）。数据面与控制面的依赖方向经得起看：toolhub → approval 单向（执行器经 `ApprovalApiClient` 问工单服务，HTTP 契约），approval 不回引 toolhub 的任何类。

**⑤ 量化验收**（功能清单）：① 直查口两分支确定性——低危 B2001/249 元免审直退，高危 A1002/1500 元无凭据被文本回填拦下；② 工单生命周期——submit 后 psql 一行 + `expires_at` 30 分钟 → 双批准第二笔"版本已变"被状态 CAS 拦 → 批准后 grant 行 `consumed=false`；③ 凭票执行——`【执行】【看门狗】【解锁】`三行日志齐，重复执行被状态机拦；④ 手工占锁 → "执行互斥"分支眼见，DEL 后放行；⑤ 模型全链——第一问回审批单号（【审批门】拦截），approve 后同句放行执行（【执行】行），第三次同句挂新票（一次性凭据）；⑥ 审计逐笔——每个 `execute-refund` 调用请求都有【审计】行（租户/工具/参数全在案）。

**⑥ 痛点预告**：审批链立起来了——但退款要花钱，问答也要花钱。财务找上门：平台只有一张模型总账单，**不知道 acme 烧了多少、globex 烧了多少**，谁的预算快爆了也没人知道（kb-billing 语料写着"单租户月消费超过预算线的 80% 时平台会发送预警通知"——现在连消费都算不出来）。更亏的是 ChatService 出口用的 `.content()`，模型每次返回的 Usage（这次调用花了多少 token）**白白扔掉**。三本账 + 预算线 + Usage 入账，这就是迭代 9。

---

