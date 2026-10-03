# 项目 10：数据智能分析平台 — 05-多数据源 Agentic RAG

> **定位**：Agent 决策"查哪个库、怎么跨库关联"——Data Catalog 中枢 + @Tool 元数据工具 + Router 路由 + 分解融合 + 决策 trace。跨库关联沿预定义 join 图融合（不让 LLM 现场 join）；多源子查询**同样经 perm 权限执行**（04 篇裁定"权限是执行层属性"，跨源路径不豁免）。**本篇代码完整可手写**，全部落在 `demo.demo10.dataplat.catalog/` 语义域（04 篇终态 = 本篇读者落盘基线：query/guard/semantic/perm 四域均已就位，执行链为 `query/semantic → perm → guard` 单向无环）。
>
> 「遇到阻塞？→ [教程 08-架构师进阶/01-高级RAG与AgenticRAG §Agentic 检索]、[教程 02-SpringAI核心机制/07-MCP协议 §工具注册]；API 真实性以 [附录 05-SpringAI2-API基准] 为准」
>
> **本篇组织 = 步骤流**：6 个步骤，每步一小段代码（≤50 行，整类替换块除外）+ `✅ 立即验证`（完整 curl + 预期输出原文 + 一行失败排查，内联本步）。**抄完一步、跑一步、看到效果，再进下一步**；所有类只在被使用的步骤出现——目录与 join 图（步骤 1）、@Tool 工具化（步骤 2）、路由决策（步骤 3）、分解融合（步骤 4）、主链接线（步骤 5）互不提前。

---

## 1. 四问

| 问 | 答 |
|----|----|
| **新增了什么需求** | Data Catalog（元数据中枢，trust 分级）；@Tool 工具化元数据查询（Agent 先查元数据再决策）；多源路由 + 跨库分解融合（沿 join 图）；决策 trace 审计 |
| **影响了哪些模块** | 新增 `catalog/` 语义域九件（CatalogEntry/JoinPath/DataCatalogService/CatalogTools/CatalogToolConfig/RoutingPlan/RoutingAuditStore/MultiSourceRouter/CrossSourceJoinService）+ controller/CatalogController【00 树微调补记项】；`query/` 域 TextToSqlService 步骤 5 **整类替换**（主链前插路由决策）；QueryController 零改动；query/guard/semantic/perm 四域既有类零改动 |
| **架构如何演进** | 主链前插"路由决策"：`ask → route（catalog 域，LLM+@Tool 选择题）→ 跨库？分解融合（catalog/join）: 语义层→ad hoc 原链`；跨源子查询经 perm→guard 同一条执行链（权限/护栏零豁免） |
| **上一版痛点是什么** | ① 三库不知查哪个 ② 跨库关联 LLM 现场猜 join 会错 ③ 路由决策不可追溯 |

**v4 痛点 → 本迭代对策**：

| v4 痛点 | 本次迭代对策 |
|---------|-------------|
| 三库不知查哪个 | Data Catalog 路由：Agent 先调 `find_sources` 查元数据，在 catalog 内做封闭选择题 |
| 跨库关联 LLM 现场猜 | 预定义 join 图（`get_join_path` 只读图、图外抛错），融合是确定性 Java 逻辑 |
| 路由决策不可追溯 | 决策 trace：每次路由"查了哪个库/哪个 join"入 `RoutingAuditStore` |

> **本节核对（四问一句话）**：四个新增模块与步骤一一对应（步骤 1 Catalog/步骤 2 Tools/步骤 3 Router/步骤 4 融合）；三条 v4 痛点均有对策；query 域改动性质（整类替换）与四域零改动在第 2 列写明。

## 2. 目标与量化验收

| # | 验收项 | 标准 | 验证出口 |
|---|--------|------|---------|
| 1 | 路由准确 | 单源问题路由到正确库 ≥ 95%（100 问对照） | 步骤 3 `/route` + 步骤 6 回归 1 |
| 2 | 跨库正确 | 跨库关联结果与人工 SQL 对照一致率 ≥ 90%（join 图路径） | 步骤 4 `/join` + 步骤 6 回归 2 |
| 3 | 决策可追溯 | 每次查询的 routing plan 入审计（查了哪个库/哪个 join） | 步骤 3 `drill/records` |
| 4 | 防劣质表 | 路由避开 catalog 标记为 stale/untrusted 的表 | 步骤 1 entries + 步骤 3 反例 |
| 5 | 无 join 幻觉 | 跨库关联 100% 走预定义 join 图（LLM 不现场生成 join） | 步骤 1 图外抛错 + 步骤 4 融合说明 |
| 6 | 权限零豁免 | 跨源子查询经 perm（行过滤/列掩码/角色门对跨库路径同样生效） | 步骤 4 反例（viewer 被角色门拒） |

**本迭代明确不做**：物理多库（学习态单 H2 承载多源概念，生产态每库独立 DataSource——§6）、catalog 语义检索（概念词包含匹配起步，pgvector 留生产态）、路由结果缓存（v7 成本治理的两级缓存接管）。

## 3. 多源路由架构（动手前先看懂）

```mermaid
flowchart TB
    Q["问题"] --> ROUTE{"Router（catalog 域）<br/>先调 @Tool 查元数据"}
    ROUTE -->|"单源（decomposition=false）"| SEM["语义层→ad hoc 原链<br/>（03/04 篇链路不变）"]
    ROUTE -->|"跨库（decomposition=true）"| DECOMP["分解融合<br/>CrossSourceJoinService"]
    DECOMP -->|"子查询 1: orders"| PERM["perm 权限执行<br/>→ guard 唯一通道"]
    DECOMP -->|"子查询 2: customers"| PERM
    PERM --> FUSE["沿 join 图融合去重<br/>确定性 Java，非 LLM"]
    FUSE --> RESULT["QueryResult"]
    ROUTE -. 决策 trace .-> AUD["RoutingAuditStore"]
    style ROUTE fill:#fff9c4
    style DECOMP fill:#e3f2fd
    style FUSE fill:#c8e6c9
    style AUD fill:#ffebee
```

**多源是最难的问题**：难点不是 LLM 质量，是 schema 冲突、上下文碎片化、join 顺序失败、口径漂移。**Data Catalog 是路由中枢**（[00 §4] ADR-503：路由决策必须 grounded in governed metadata）——LLM 的任务从"猜表名"（生成题）变成"在 catalog 结果里选源"（选择题），与 03 篇语义层把"生成 SQL"压成"选指标"是同一个架构思想的第三次落地。

**为什么跨源子查询也要走 perm**：04 篇裁定"权限是执行层属性"——语义层路径直连 guard 会留下"换个问法绕过权限"的后门，跨源路径同样如此：`SELECT * FROM customers` 这个子查询本身就是 PII 查询，绕过 perm 等于权限只在单源路径生效。

> 「多源路由之上还有一层"接进来"的工程现实：老接口脏模型翻译、超时降级 → [教程 04-企业级架构主干/15-工具集成与防腐层 §4-§5]」

### 3.1 本节核对（多源路由架构）

- [ ] 图中两分支（单源原链/跨库分解）与步骤 5 `ask` 的 flatMap 分支一一对应
- [ ] "决策 trace"虚线边与步骤 3 `RoutingAuditStore` 对应；子查询边经 perm 与步骤 4 `fetchSource` 对应
- [ ] "选择题不是生成题"的表述能与 03 篇语义层同构论证互查

---

## 4. 步骤流（抄一步、跑一步）

本篇结束时你会建成的结构（**代码按步骤逐步出现，不要提前抄**）：

```
demo.demo10/dataplat/catalog/               # 语义域·多源路由（本篇 v5 新建域）
│   controller/CatalogController.java       # 步骤 1 骨架（drill/entries）→ 2 tools → 3 route+records → 4 join【00 树微调补记项】
│   config/CatalogToolConfig.java           # 步骤 2：@Tool 显式注册（ToolCallbackProvider）
│   tools/CatalogTools.java                 # 步骤 2：@Tool 元数据查询工具两件
│   service/DataCatalogService.java         # 步骤 1：内存 Catalog 中枢（trust 分级 + join 图）
│   service/MultiSourceRouter.java          # 步骤 3：LLM+@Tool 路由决策（entity 结构化输出）
│   service/CrossSourceJoinService.java     # 步骤 4：子查询经 perm + 沿 join 图融合
│   store/RoutingAuditStore.java            # 步骤 3：决策 trace 台账（内存实现）
│   CatalogEntry.java                       # 步骤 1：元数据条目 record
│   JoinPath.java                           # 步骤 1：预定义 join 路径 record
│   └── RoutingPlan.java                    # 步骤 3：路由计划 record（LLM 结构化输出）
```

> **与 00 篇 §3.1 终态树的差异（微调补记项）**：树中 catalog/ 段无 controller 行——`controller/CatalogController.java` 为本篇实际落位（同 02/03/04 篇各 controller 先例），收官回填补行。

**基线承接（01-04 篇终态 = 本篇读者落盘基线）**：`query/` 域中——`QueryController`/`SchemaProvider`/`GeneratedSql`/`QueryResult`/`DataQueryConfig` **零改动**；`TextToSqlService` 步骤 5 **整类替换**（★ 标注）。`guard/` 域九件、`semantic/` 域十一件、`perm/` 域五件**全部零改动**（perm 的 `/demo10/perm/execute` 六字段契约原样成为跨源子查询的执行面）。**跨域零 Java 依赖**：catalog 域零 import 别域任何类——执行走 `/demo10/perm/execute` HTTP 自环 + 嵌套视图承接契约（04 篇同款纪律）；query 域对 catalog 同样零 import（步骤 5 嵌套视图）。

### 步骤 1：Data Catalog 中枢（CatalogEntry + JoinPath + DataCatalogService + 读出口）

**为什么**（三问）：①`DataCatalogService` 是干什么的？——元数据真相源：业务概念 → 库/表/结构摘要/**可信度分级**（trusted/untrusted/stale），外加分析师维护的预定义 join 图。②为什么此刻需要？——v4 痛点的本体是"三库不知查哪个"：没有中枢，路由就是 LLM 拍脑袋；路由决策必须 grounded in governed metadata（ADR-503），而且"避开劣质表"（验收 4）必须是一个**结构字段**（trust）而不是 prompt 里的一句叮嘱。③为什么这么写？——学习态用内存 `LinkedHashMap` 注册表（[00 §3.1] 映射表裁定：Data Catalog 元数据服务 → 内存 Catalog，PG 表为生产态，方法签名即替换缝）；`joinPath` 双向注册（orders=customers 与 customers=orders 都能查到同一条）且**图外组合抛异常而不是返回 null**——"不在图内"是路由期就该失败的契约违例（03 篇 JoinGraph.resolve 同款纪律），静默 null 会把错误推迟到融合期。**为什么先立读出口**：catalog 是步骤 2/3/4 的真值来源，`drill/entries` 让"中枢里到底有什么、trust 是什么"可 curl 清点（铁律六之一）。

`demo/demo10/dataplat/catalog/CatalogEntry.java`（绿地类整体免标，为什么造由三问承担）：

```java
package demo.demo10.dataplat.catalog;

/** Data Catalog 元数据条目：业务概念 → 库/表/结构摘要/可信度。 */
public record CatalogEntry(
        String concept,     // 业务概念: "订单"
        String datasource,  // 库: order_dw（学习态为逻辑标签；生产态=物理数据源，§6）
        String table,       // 表: orders
        String schema,      // 表结构摘要（给 LLM 的元数据，非全量 DDL）
        String trust        // trusted | untrusted | stale
) {}
```

`demo/demo10/dataplat/catalog/JoinPath.java`（绿地类整体免标）：

```java
package demo.demo10.dataplat.catalog;

/** 跨库 join 预定义路径（分析师维护，LLM 不现场生成——ADR-516）。 */
public record JoinPath(
        String leftTable,
        String rightTable,
        String leftColumn,
        String rightColumn,
        String joinType     // LEFT | INNER
) {}
```

`demo/demo10/dataplat/catalog/service/DataCatalogService.java`（绿地类整体免标；固定后缀 `Service` → `service/` 目录）：

```java
package demo.demo10.dataplat.catalog.service;

import demo.demo10.dataplat.catalog.CatalogEntry;
import demo.demo10.dataplat.catalog.JoinPath;

import org.springframework.stereotype.Component;

import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Data Catalog 元数据中枢（[00 §4] ADR-503：路由决策 grounded in governed metadata）。
 * 学习态=内存注册表（重启归零）；生产态=PG data_catalog/join_graph 表（§6），方法签名即替换缝。
 */
@Component
public class DataCatalogService {

    private final Map<String, CatalogEntry> entries = new LinkedHashMap<>();
    private final Map<String, JoinPath> joinPaths = new LinkedHashMap<>();

    public DataCatalogService() {
        // 种子：v4 痛点的验证数据——payments 标记 stale（路由应避开，验收 4）
        register(new CatalogEntry("订单", "order_dw", "orders",
                "订单主表: order_id/user_id/region/channel/status/pay_amount/order_date", "trusted"));
        register(new CatalogEntry("客户", "user_dw", "customers",
                "客户表: customer_id/name/phone/region", "trusted"));
        register(new CatalogEntry("支付", "order_dw", "payments",
                "支付流水表: payment_id/order_id/amount/paid_at", "stale"));
        // 预定义 join 图：跨库关联唯一合法路径（双向注册）
        register(new JoinPath("orders", "customers", "user_id", "customer_id", "LEFT"));
    }

    public void register(CatalogEntry entry) {
        entries.put(entry.concept(), entry);
    }

    public void register(JoinPath path) {
        joinPaths.put(path.leftTable() + "=" + path.rightTable(), path);
        joinPaths.put(path.rightTable() + "=" + path.leftTable(), path);   // 双向命中同一条
    }

    /** 按业务概念查元数据：trusted 优先、劣质表排后（供 Agent 决策避开，不静默隐藏）。 */
    public List<CatalogEntry> search(String concept) {
        return entries.values().stream()
                .filter(e -> e.concept().contains(concept))
                .sorted(Comparator.comparing(e -> "trusted".equals(e.trust()) ? 0 : 1))
                .toList();
    }

    public List<CatalogEntry> all() {
        return List.copyOf(entries.values());
    }

    /** 查两表间预定义 join 路径；图外组合抛异常（路由期契约违例，不推迟到融合期）。 */
    public JoinPath joinPath(String leftTable, String rightTable) {
        JoinPath path = joinPaths.get(leftTable + "=" + rightTable);
        if (path == null) {
            throw new IllegalArgumentException("无预定义 join 路径: " + leftTable + " ↔ " + rightTable);
        }
        return path;
    }
}
```

`demo/demo10/dataplat/catalog/controller/CatalogController.java`（步骤 1 骨架：只挂目录读出口；**00 树微调补记项**——树中 catalog/ 段补本行收官回填）：

```java
package demo.demo10.dataplat.catalog.controller;

import demo.demo10.dataplat.catalog.CatalogEntry;
import demo.demo10.dataplat.catalog.service.DataCatalogService;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** 多源路由域端点：目录读出口起步，tools/route/records/join 在步骤 2-4 增量长出。 */
@RestController
@RequestMapping("/demo10/catalog")
public class CatalogController {

    private final DataCatalogService catalog;

    public CatalogController(DataCatalogService catalog) {
        this.catalog = catalog;
    }

    /** 目录读出口：Agent 将在哪些元数据里做选择题，这里先看到（缺省全量，concept 过滤可选）。 */
    @GetMapping("/drill/entries")
    public List<CatalogEntry> entries(@RequestParam(required = false) String concept) {
        return concept == null || concept.isBlank() ? catalog.all() : catalog.search(concept);
    }
}
```

**✅ 立即验证**（正反三例：全量 / 概念过滤含 stale / 图外 join 抛错在下一步才可触发，本步先验目录）：

```bash
# A. 全量目录（三条种子；顺序与注册一致）
curl -s "http://localhost:8081/demo10/catalog/drill/entries"
# 预期输出：
# [{"concept":"订单","datasource":"order_dw","table":"orders","schema":"订单主表: order_id/user_id/region/channel/status/pay_amount/order_date","trust":"trusted"},{"concept":"客户","datasource":"user_dw","table":"customers","schema":"客户表: customer_id/name/phone/region","trust":"trusted"},{"concept":"支付","datasource":"order_dw","table":"payments","schema":"支付流水表: payment_id/order_id/amount/paid_at","trust":"stale"}]

# B. 概念过滤：支付 → stale 的 payments（不静默隐藏，排后供 Agent 避开）
curl -s "http://localhost:8081/demo10/catalog/drill/entries?concept=支付"
# 预期输出（trust=stale 是验收 4 的结构依据）：
# [{"concept":"支付","datasource":"order_dw","table":"payments","schema":"支付流水表: payment_id/order_id/amount/paid_at","trust":"stale"}]
```

#### 失败排查

404 → 启动类不在 `demo.demo10` 包根（组件扫描没盖住 catalog/）；列表为空 → 构造器里的三条 register 漏抄；B 的 trust 不是 stale → 种子第五参抄错（trusted/stale 逐字）。

---

### 步骤 2：@Tool 工具化（CatalogTools + CatalogToolConfig + 注册清单出口）

**为什么**（三问）：①这两件是干什么的？——`CatalogTools` 把 catalog 的两个查询动作（按概念找源/查 join 路径）暴露为 **@Tool 工具**，LLM 在路由时自主调用；`CatalogToolConfig` 是它的**显式注册器**——@Tool 注解不会自动生效，必须声明 `ToolCallbackProvider` Bean（Spring AI 2.0.0 真实 API：`MethodToolCallbackProvider.builder().toolObjects(...).build()`，javap 实证）。②为什么此刻需要？——步骤 3 的 Router 要靠这两个工具"先查元数据再决策"；没有工具化，catalog 对 LLM 只是 prompt 里的一段死文本。③为什么这么写？——**工具名禁点号**（`find_sources`/`get_join_path` 用下划线——自定义工具名原样进 OpenAI 兼容 API，点号会 400）；工具描述写"使用时机与禁止事项"（"禁止自行臆造 join"是工具契约的一部分，不是系统提示的重复）；注册清单给 `drill/tools` 出口——"@Tool 到底注册上没有"从猜测变成 curl 可清点（`ToolCallback.getToolDefinition().name()`，javap 实证真实方法）。

`demo/demo10/dataplat/catalog/tools/CatalogTools.java`（绿地类整体免标；固定后缀 `Tools` → `tools/` 目录）：

```java
package demo.demo10.dataplat.catalog.tools;

import demo.demo10.dataplat.catalog.CatalogEntry;
import demo.demo10.dataplat.catalog.JoinPath;
import demo.demo10.dataplat.catalog.service.DataCatalogService;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 工具化 Data Catalog。Agent 若跳过 catalog 直接猜表名，跨库必然猜错——
 * 路由必须是"选择题"（在 catalog 结果里选），不是"生成题"（ADR-503）。
 */
@Component
public class CatalogTools {

    private final DataCatalogService catalog;

    public CatalogTools(DataCatalogService catalog) {
        this.catalog = catalog;
    }

    @Tool(name = "find_sources",
          description = "按业务概念查 Data Catalog：返回该概念在哪些库、哪些表、表结构摘要及可信度（trust）")
    public List<CatalogEntry> findSources(
            @ToolParam(description = "业务概念，如 订单、客户、支付") String concept) {
        return catalog.search(concept);
    }

    @Tool(name = "get_join_path",
          description = "查询两表间的预定义 join 路径；无预定义路径会直接报错——禁止自行臆造 join 条件")
    public JoinPath getJoinPath(
            @ToolParam(description = "表 A，如 orders") String tableA,
            @ToolParam(description = "表 B，如 customers") String tableB) {
        return catalog.joinPath(tableA, tableB);
    }
}
```

`demo/demo10/dataplat/catalog/config/CatalogToolConfig.java`（绿地类整体免标；固定后缀 `Config` → `config/` 目录）：

```java
package demo.demo10.dataplat.catalog.config;

import demo.demo10.dataplat.catalog.tools.CatalogTools;

import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** @Tool 不会自动注册——必须显式声明 ToolCallbackProvider（Spring AI 2.0.0 真实 API，javap 实证）。 */
@Configuration
public class CatalogToolConfig {

    @Bean
    public ToolCallbackProvider catalogToolProvider(CatalogTools catalogTools) {
        return MethodToolCallbackProvider.builder()
                .toolObjects(catalogTools)
                .build();
    }
}
```

`demo/demo10/dataplat/catalog/controller/CatalogController.java` **整类替换为**（既有类增量：目录读出口逐字保留；本步新增注册清单出口）：

```java
package demo.demo10.dataplat.catalog.controller;

import demo.demo10.dataplat.catalog.CatalogEntry;
import demo.demo10.dataplat.catalog.service.DataCatalogService;

import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** 多源路由域端点：目录读出口（步骤 1 既有）+ 工具注册清单（本步）；route/records/join 步骤 3/4 长出。 */
@RestController
@RequestMapping("/demo10/catalog")
public class CatalogController {

    private final DataCatalogService catalog;
    // ★ 本步新增：注入工具注册器（步骤 1 骨架只有 catalog）
    private final ToolCallbackProvider catalogToolProvider;

    // ★ 本步修改：构造器增加 catalogToolProvider 参数（步骤 1 版本只有一个参数）
    public CatalogController(DataCatalogService catalog, ToolCallbackProvider catalogToolProvider) {
        this.catalog = catalog;
        this.catalogToolProvider = catalogToolProvider;
    }

    /** 目录读出口（步骤 1 既有，逐字保留）。 */
    @GetMapping("/drill/entries")
    public List<CatalogEntry> entries(@RequestParam(required = false) String concept) {
        return concept == null || concept.isBlank() ? catalog.all() : catalog.search(concept);
    }

    // ★ 本步新增：工具注册清单出口——@Tool 注册上没有，curl 可清点（注册失败的直接证据）
    @GetMapping("/drill/tools")
    public List<String> tools() {
        return catalogToolProvider.getToolCallbacks().stream()
                .map(cb -> cb.getToolDefinition().name())
                .toList();
    }
}
```

**✅ 立即验证**：

```bash
curl -s http://localhost:8081/demo10/catalog/drill/tools
```

预期输出（两个工具名——工具名禁点号，下划线分层）：

```
["find_sources","get_join_path"]
```

#### 失败排查

404 → `CatalogToolConfig` 不在 `demo.demo10.dataplat` 包下（组件扫描没覆盖）；列表为空 → `toolObjects(catalogTools)` 漏传（Provider 建了但没装工具）；启动报 Bean 冲突 → `catalogToolProvider` 方法名被别处占用（Bean 名冲突，改方法名即可）。

---

### 步骤 3：路由决策（RoutingPlan + RoutingAuditStore + MultiSourceRouter + route 端点）

**为什么**（三问）：①`MultiSourceRouter` 是干什么的？——路由编排者：LLM 带着两个 @Tool 工具自主查 catalog，然后输出 `RoutingPlan`（查哪些源/是否跨库/沿哪些 join 路径）——`entity(RoutingPlan.class)` 结构化输出（真实 API），`tools(Object...)` 把工具挂进本轮（javap 实证真实重载）。②为什么此刻需要？——目录与工具已各自可验证，路由是它们的消费组装点；它独立成类（而不是塞进 controller）是因为步骤 5 的主链要经 HTTP 消费它。③为什么这么写？——**决策 trace 是 doOnNext 里的副作用**（每次路由入 `RoutingAuditStore`，验收 3）而不是可选项；学习态 trace 用内存台账（映射表口径，PG `routing_audit` 表为生产态）；`RoutingPlan.joinPaths` 用 `"leftTable=rightTable"` 字符串形态（LLM 结构化输出对嵌套对象越简单越稳，步骤 4 解析回 `JoinPath`）；System Prompt 的输出字段名与 record 组件名**逐字对齐**（sources/decomposition/joinPaths 均 camelCase——字段名错位会让 entity 反序列化得到全 null，02/03 篇同款教训）。**route 端点的身份在体内显式携带**（`userId` 仅用于 trace 归因）：主链转发的是 Context 装配的身份，与 perm execute 端点的体内显式转发同款先例。

`demo/demo10/dataplat/catalog/RoutingPlan.java`（绿地类整体免标）：

```java
package demo.demo10.dataplat.catalog;

import java.util.List;

/** 路由计划（LLM 结构化输出）：查哪些源 + 是否分解 + 跨库 join 路径（"leftTable=rightTable" 形态）。 */
public record RoutingPlan(
        List<String> sources,       // 需要查询的库（来自 find_sources 结果，不臆造）
        boolean decomposition,      // 是否跨库关联（true 时 joinPaths 必非空）
        List<String> joinPaths      // 预定义路径，如 ["orders=customers"]
) {}
```

`demo/demo10/dataplat/catalog/store/RoutingAuditStore.java`（绿地类整体免标；固定后缀 `Store` → `store/` 目录）：

```java
package demo.demo10.dataplat.catalog.store;

import demo.demo10.dataplat.catalog.RoutingPlan;

import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 决策 trace 台账：每次路由"查了哪个库/哪个 join"留痕（ADR-517）。
 * 学习态=内存 Map（重启归零）；生产态=PG routing_audit 表（§6），方法签名即替换缝。
 */
@Service
public class RoutingAuditStore {

    private final Map<UUID, Entry> entries = new ConcurrentHashMap<>();

    public void record(String question, String userId, RoutingPlan plan) {
        entries.put(UUID.randomUUID(), new Entry(question, userId, plan, Instant.now()));
    }

    /** 按时间倒序的 trace 读出口（drill/records 消费）。 */
    public List<Entry> recent() {
        return entries.values().stream()
                .sorted(Comparator.comparing(Entry::at).reversed())
                .toList();
    }

    public record Entry(String question, String userId, RoutingPlan plan, Instant at) {}
}
```

`demo/demo10/dataplat/catalog/service/MultiSourceRouter.java`（绿地类整体免标）：

```java
package demo.demo10.dataplat.catalog.service;

import demo.demo10.dataplat.catalog.RoutingPlan;
import demo.demo10.dataplat.catalog.tools.CatalogTools;
import demo.demo10.dataplat.catalog.store.RoutingAuditStore;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * 多源路由器：LLM 带 @Tool 自主查 catalog → 输出 RoutingPlan（封闭选择题，不生成表名）。
 * 决策 trace 在 doOnNext 落台账（ADR-517）——每次路由可追溯。
 */
@Service
public class MultiSourceRouter {

    private final ChatClient chatClient;
    private final CatalogTools catalogTools;
    private final RoutingAuditStore auditStore;

    public MultiSourceRouter(ChatClient chatClient,
                             CatalogTools catalogTools,
                             RoutingAuditStore auditStore) {
        this.chatClient = chatClient;
        this.catalogTools = catalogTools;
        this.auditStore = auditStore;
    }

    /** 路由决策：userId 仅用于 trace 归因（身份由调用方显式转发，Context 不跨 HTTP）。 */
    public Mono<RoutingPlan> route(String question, String userId) {
        return Mono.fromCallable(() -> chatClient.prompt()
                .system("""
                    你是数据源路由器。先用 find_sources 工具按问题中的业务概念查 Data Catalog，
                    疑似跨表关联时再调 get_join_path 工具查预定义 join 路径，然后输出路由计划。
                    输出字段（camelCase，与结构化定义逐字对齐）：
                    sources：需要查询的数据源名单（只取 find_sources 结果里 trust=trusted 的表的 datasource，不臆造）；
                    decomposition：是否跨库关联（true 时必须已调过 get_join_path）；
                    joinPaths：预定义路径列表，形态 "leftTable=rightTable"；无跨库关联给空数组。
                    规则：trust 为 stale 或 untrusted 的表所在数据源不得选入；禁止臆造任何表名。
                    """)
                .user(question)
                .tools(catalogTools)                    // Spring AI 2.0.0 真实重载 tools(Object...)（javap 实证）
                .call()
                .entity(RoutingPlan.class))             // 真实重载 entity(Class)，附录 附录 05-SpringAI2-API基准/02-Tool与Observation真实API §2
            .subscribeOn(Schedulers.boundedElastic())   // LLM 调用阻塞，桥接弹性线程池
            .doOnNext(plan -> auditStore.record(question, userId, plan));   // ★ 决策 trace（ADR-517）
    }
}
```

`demo/demo10/dataplat/catalog/controller/CatalogController.java` **整类替换为**（既有类增量：既有端点逐字保留；本步新增路由注入与 route/records 端点）：

```java
package demo.demo10.dataplat.catalog.controller;

import demo.demo10.dataplat.catalog.CatalogEntry;
import demo.demo10.dataplat.catalog.RoutingPlan;
import demo.demo10.dataplat.catalog.service.DataCatalogService;
import demo.demo10.dataplat.catalog.service.MultiSourceRouter;
import demo.demo10.dataplat.catalog.store.RoutingAuditStore;

import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

import java.util.List;

/** 多源路由域端点：目录/工具/trace 读出口 + 路由决策端点（主链步骤 5 的消费面）。 */
@RestController
@RequestMapping("/demo10/catalog")
public class CatalogController {

    private final DataCatalogService catalog;
    private final ToolCallbackProvider catalogToolProvider;
    // ★ 本步新增：注入路由器与 trace 台账（步骤 2 版本只有 catalog + catalogToolProvider）
    private final MultiSourceRouter router;
    private final RoutingAuditStore auditStore;

    // ★ 本步修改：构造器增加 router/auditStore 参数（步骤 2 版本两个参数）
    public CatalogController(DataCatalogService catalog, ToolCallbackProvider catalogToolProvider,
                             MultiSourceRouter router, RoutingAuditStore auditStore) {
        this.catalog = catalog;
        this.catalogToolProvider = catalogToolProvider;
        this.router = router;
        this.auditStore = auditStore;
    }

    /** 目录读出口（步骤 1 既有，逐字保留）。 */
    @GetMapping("/drill/entries")
    public List<CatalogEntry> entries(@RequestParam(required = false) String concept) {
        return concept == null || concept.isBlank() ? catalog.all() : catalog.search(concept);
    }

    /** 工具注册清单出口（步骤 2 既有，逐字保留）。 */
    @GetMapping("/drill/tools")
    public List<String> tools() {
        return catalogToolProvider.getToolCallbacks().stream()
                .map(cb -> cb.getToolDefinition().name())
                .toList();
    }

    // ★ 本步新增：路由决策端点——主链（query 域）与演练共用的消费面
    @PostMapping("/route")
    public Mono<RoutingPlan> route(@RequestBody RouteRequest req) {
        return router.route(req.question(), req.userId());
    }

    // ★ 本步新增：身份仅用于 trace 归因（体内显式携带——主链转发 Context 装配身份，与 perm execute 同款先例）
    public record RouteRequest(String question, String userId) {}

    // ★ 本步新增：决策 trace 读出口——路由决策可追溯（验收 3）的 curl 证明
    @GetMapping("/drill/records")
    public List<RoutingAuditStore.Entry> records() {
        return auditStore.recent();
    }
}
```

**✅ 立即验证**（跨库 / 单源 / trace——LLM 依赖 `DEEPSEEK_API_KEY`）：

```bash
# A. 跨库问题（判据：decomposition=true、joinPaths 含 orders=customers；sources 含两个库）
curl -s -X POST "http://localhost:8081/demo10/catalog/route" \
  -H "Content-Type: application/json" \
  -d '{"question":"华东客户的订单明细（含客户姓名）","userId":"u1"}'
# 预期输出（LLM 决策体，字段形态判据式）：
# {"sources":["order_dw","user_dw"],"decomposition":true,"joinPaths":["orders=customers"]}

# B. 单源问题（判据：decomposition=false、sources 不含 user_dw）
curl -s -X POST "http://localhost:8081/demo10/catalog/route" \
  -H "Content-Type: application/json" \
  -d '{"question":"华东 6 月有多少笔支付成功的订单？","userId":"u1"}'
# 预期输出（判据式：单库来源；payments 是 stale——若 LLM 误选即验收 4 失败，回查 System Prompt 规则段）：
# {"sources":["order_dw"],"decomposition":false,"joinPaths":[]}

# C. 决策 trace：A/B 两次路由各留一痕
curl -s http://localhost:8081/demo10/catalog/drill/records | grep -c '"question"'
# 预期输出：2
```

#### 失败排查

A 的 joinPaths 为空 → Router 没调 `get_join_path`（System Prompt 的"疑似跨表关联时再调"规则漏抄，或工具注册清单 drill/tools 为空）；B 的 sources 含 payments 所在库且无理由 → trust 规则段漏抄；C 计数 0 → `doOnNext` 的 record 漏抄（trace 空白 = 验收 3 失败）；全程 401 → `DEEPSEEK_API_KEY` 未 export。

---

### 步骤 4：分解融合（CrossSourceJoinService + join 端点）

**为什么**（三问）：①`CrossSourceJoinService` 是干什么的？——跨库关联的执行器：按 RoutingPlan 逐源拉取子查询 → 沿预定义 join 图**确定性融合去重**。②为什么子查询走 perm 而不是自己查库？——权限是执行层属性（04 篇裁定，验收 6）：`SELECT * FROM customers` 这个子查询就是 PII 查询，绕过 perm 等于权限只在单源路径生效；perm→guard 的行过滤/列掩码/角色门对跨源路径原样生效，跨域走 `/demo10/perm/execute` HTTP 自环 + 嵌套视图承接契约（catalog 域零 import perm 任何类型）。③为什么这么写？——**融合是确定性 Java 逻辑**（沿 JoinPath 的列做对齐 + `putIfAbsent` 防右侧覆盖左侧 + distinct 去重，ADR-516）——LLM 不参与融合，join 幻觉在结构上不可能；join key 大小写归一（H2 列标签是大写 `USER_ID`，catalog 里登记的是小写 `user_id`）；`JoinedRows.sql` 携带**融合说明**而非单一 SQL（跨源关联没有单一 SQL——它由 N 个子查询 + 一次内存融合构成，这个说明就是给审计的"证据链"）。生产态每库独立 DataSource + 子查询谓词下推（§6）。

`demo/demo10/dataplat/catalog/service/CrossSourceJoinService.java`（绿地类整体免标）：

```java
package demo.demo10.dataplat.catalog.service;

import demo.demo10.dataplat.catalog.JoinPath;
import demo.demo10.dataplat.catalog.RoutingPlan;

import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 跨库关联执行器：逐源子查询（经 perm，权限零豁免）→ 沿预定义 join 图确定性融合（ADR-516）。
 * 融合是纯 Java 逻辑——LLM 不参与，join 幻觉在结构上不可能。
 */
@Service
public class CrossSourceJoinService {

    private final DataCatalogService catalog;
    private final WebClient webClient;   // 自环（学习态指向本进程；生产态 perm 独立地址，只换 base）

    public CrossSourceJoinService(DataCatalogService catalog) {
        this.catalog = catalog;
        this.webClient = WebClient.create("http://localhost:8081");
    }

    /** 跨源执行：身份六字段显式转发（Context 不跨 HTTP）；子查询经 perm→guard 同一条执行链。 */
    public Mono<JoinedRows> join(RoutingPlan plan, String userId, String tenantId,
                                 String region, String role) {
        List<JoinPath> paths = plan.joinPaths().stream()
                .map(s -> {
                    String[] parts = s.split("=");
                    return catalog.joinPath(parts[0].trim(), parts[1].trim());   // 图外组合在此抛错（ADR-516）
                })
                .toList();
        if (paths.isEmpty()) {
            return Mono.just(new JoinedRows(List.of(), "无可用 join 路径", 0, 0));
        }
        long start = System.currentTimeMillis();
        // ① 首源拉取 → ② 逐路径右源拉取并融合（Reactor 链上折叠，零 block）
        Mono<List<Map<String, Object>>> acc =
                fetchSource(paths.get(0).leftTable(), userId, tenantId, region, role);
        for (JoinPath path : paths) {
            acc = acc.flatMap(left -> fetchSource(path.rightTable(), userId, tenantId, region, role)
                    .map(right -> fuse(left, right, path)));
        }
        return acc.map(rows -> new JoinedRows(rows, describe(paths), rows.size(),
                System.currentTimeMillis() - start));
    }

    /** 子查询拉取：SELECT * 经 perm 执行（角色门/行过滤/列掩码原样生效——验收 6）。 */
    private Mono<List<Map<String, Object>>> fetchSource(String table, String userId, String tenantId,
                                                        String region, String role) {
        return webClient.post()
                .uri("/demo10/perm/execute")
                .bodyValue(new PermExecuteRequest("SELECT * FROM " + table, null,
                        userId, tenantId, region, role))
                .retrieve()
                .bodyToMono(PermView.class)
                .flatMap(v -> v.allowed()
                        ? Mono.just(v.rows())
                        : Mono.error(new IllegalStateException(v.reason())));
    }

    /** 融合：沿 join 图对齐（join key 大小写归一——H2 列标签大写）+ 右列不覆盖左列 + 去重。 */
    private List<Map<String, Object>> fuse(List<Map<String, Object>> left,
                                           List<Map<String, Object>> right, JoinPath join) {
        Map<Object, Map<String, Object>> rightIndex = new LinkedHashMap<>();
        for (Map<String, Object> r : right) {
            rightIndex.put(upperKey(r, join.rightColumn()), r);
        }
        List<Map<String, Object>> merged = new ArrayList<>();
        for (Map<String, Object> l : left) {
            Map<String, Object> row = new LinkedHashMap<>(l);
            Map<String, Object> hit = rightIndex.get(upperKey(l, join.leftColumn()));
            if (hit != null) {
                hit.forEach(row::putIfAbsent);   // 对齐（右侧列不覆盖左侧同名列）
            }
            merged.add(row);
        }
        return merged.stream().distinct().toList();
    }

    /** join key 读取：按列名大小写不敏感查找（H2 的 SELECT * 列标签为大写）。 */
    private Object upperKey(Map<String, Object> row, String column) {
        for (String key : row.keySet()) {
            if (key.equalsIgnoreCase(column)) {
                return row.get(key);
            }
        }
        return null;
    }

    /** 融合说明（审计证据链：跨源关联没有单一 SQL，说明即追溯凭据）。 */
    private String describe(List<JoinPath> paths) {
        StringBuilder sb = new StringBuilder("cross-source join: ");
        for (JoinPath p : paths) {
            sb.append(p.leftTable()).append("=").append(p.rightTable())
              .append(" (").append(p.joinType()).append(": ")
              .append(p.leftColumn()).append(" = ").append(p.rightColumn()).append(") ");
        }
        return sb.toString().trim();
    }

    /** 融合结果（sql 为融合说明而非单一 SQL——跨源关联的证据链形态）。 */
    public record JoinedRows(List<Map<String, Object>> rows, String sql,
                             int rowCount, long durationMs) {}

    /** perm 执行请求视图（字段名与 perm 域 ExecuteRequest 逐字对齐——契约靠字段名，不靠类型共享）。 */
    public record PermExecuteRequest(String sql, List<Object> params, String userId,
                                     String tenantId, String region, String role) {}

    /** perm 执行结果视图（字段名与 perm 域 PermRows 逐字对齐）。 */
    public record PermView(boolean allowed, String reason, List<Map<String, Object>> rows,
                           String sql, int rowCount, long durationMs, int filteredOut) {}
}
```

`demo/demo10/dataplat/catalog/controller/CatalogController.java` **整类替换为**（既有类增量：既有端点逐字保留；本步新增融合服务注入与 join 端点）：

```java
package demo.demo10.dataplat.catalog.controller;

import demo.demo10.dataplat.catalog.CatalogEntry;
import demo.demo10.dataplat.catalog.RoutingPlan;
import demo.demo10.dataplat.catalog.service.CrossSourceJoinService;
import demo.demo10.dataplat.catalog.service.DataCatalogService;
import demo.demo10.dataplat.catalog.service.MultiSourceRouter;
import demo.demo10.dataplat.catalog.store.RoutingAuditStore;

import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

import java.util.List;

/** 多源路由域端点：目录/工具/trace 读出口 + 路由与跨源执行端点（主链步骤 5 的消费面）。 */
@RestController
@RequestMapping("/demo10/catalog")
public class CatalogController {

    private final DataCatalogService catalog;
    private final ToolCallbackProvider catalogToolProvider;
    private final MultiSourceRouter router;
    private final RoutingAuditStore auditStore;
    // ★ 本步新增：注入跨源执行器（步骤 3 版本没有它）
    private final CrossSourceJoinService joinService;

    // ★ 本步修改：构造器增加 joinService 参数（步骤 3 版本四个参数）
    public CatalogController(DataCatalogService catalog, ToolCallbackProvider catalogToolProvider,
                             MultiSourceRouter router, RoutingAuditStore auditStore,
                             CrossSourceJoinService joinService) {
        this.catalog = catalog;
        this.catalogToolProvider = catalogToolProvider;
        this.router = router;
        this.auditStore = auditStore;
        this.joinService = joinService;
    }

    /** 目录读出口（步骤 1 既有，逐字保留）。 */
    @GetMapping("/drill/entries")
    public List<CatalogEntry> entries(@RequestParam(required = false) String concept) {
        return concept == null || concept.isBlank() ? catalog.all() : catalog.search(concept);
    }

    /** 工具注册清单出口（步骤 2 既有，逐字保留）。 */
    @GetMapping("/drill/tools")
    public List<String> tools() {
        return catalogToolProvider.getToolCallbacks().stream()
                .map(cb -> cb.getToolDefinition().name())
                .toList();
    }

    /** 路由决策端点（步骤 3 既有，逐字保留）。 */
    @PostMapping("/route")
    public Mono<RoutingPlan> route(@RequestBody RouteRequest req) {
        return router.route(req.question(), req.userId());
    }

    public record RouteRequest(String question, String userId) {}

    /** 决策 trace 读出口（步骤 3 既有，逐字保留）。 */
    @GetMapping("/drill/records")
    public List<RoutingAuditStore.Entry> records() {
        return auditStore.recent();
    }

    // ★ 本步新增：跨源执行端点——分解融合的演练与主链共用消费面（身份六字段显式转发，perm 同款先例）
    @PostMapping("/join")
    public Mono<CrossSourceJoinService.JoinedRows> join(@RequestBody JoinRequest req) {
        return joinService.join(new RoutingPlan(req.sources(), true, req.joinPaths()),
                req.userId(), req.tenantId(), req.region(), req.role());
    }

    // ★ 本步新增：跨源执行请求体（身份六字段与 perm 域 ExecuteRequest 同款形态）
    public record JoinRequest(List<String> sources, List<String> joinPaths,
                              String userId, String tenantId, String region, String role) {}
}
```

**✅ 立即验证**（正反两例：analyst 融合含权限过滤 / viewer 被角色门拦下）：

```bash
# A. east analyst 跨源融合（orders×customers 沿 join 图；perm 行/列过滤对子查询生效）
curl -s -X POST "http://localhost:8081/demo10/catalog/join" \
  -H "Content-Type: application/json" \
  -d '{"sources":["order_dw","user_dw"],"joinPaths":["orders=customers"],"userId":"sales-east","tenantId":"t1","region":"east","role":"analyst"}'
# 预期输出（2 行 east 订单；user_id=1 行融合进 customers 列且 phone 已掩码；user_id=2 的客户行（李四，west）被行级滤掉故无客户列；
# sql 是融合说明而非单一 SQL；durationMs 为示意值）：
# {"rows":[{"ORDER_ID":1,"USER_ID":1,"REGION":"east","CHANNEL":"app","STATUS":"paid","PAY_AMOUNT":199.00,"ORDER_DATE":"2026-06-01","CREATED_AT":"...","CUSTOMER_ID":1,"NAME":"张三","PHONE":"138****5678"},{"ORDER_ID":2,"USER_ID":2,"REGION":"east","CHANNEL":"web","STATUS":"paid","PAY_AMOUNT":599.00,"ORDER_DATE":"2026-06-02","CREATED_AT":"..."}],"sql":"cross-source join: orders=customers (LEFT: user_id = customer_id)","rowCount":2,"durationMs":120}
# 应用日志出现：PERM|action=filter|...|filteredOut=...|masked=true（子查询的权限痕迹）

# B. viewer 角色：customers 子查询被 perm 角色门执行前拒绝（权限对跨源路径零豁免——验收 6）
curl -s -o /dev/null -w "%{http_code}\n" -X POST "http://localhost:8081/demo10/catalog/join" \
  -H "Content-Type: application/json" \
  -d '{"sources":["order_dw","user_dw"],"joinPaths":["orders=customers"],"userId":"intern-1","tenantId":"t1","region":"east","role":"viewer"}'
# 预期输出：500（错误体含"当前角色无权查询客户明细表"——fetchSource 的 allowed 分支转错误）
```

#### 失败排查

A 的行含 `PHONE` 原文 → 子查询没走 perm（`fetchSource` 的 uri 抄成 guard 的 `/execute`——那是 04 篇之前的旧链）；A 行数膨胀成笛卡尔积 → `fuse` 的 join key 取错列（leftColumn/rightColumn 写反或大小写归一漏写）；A 出现李四（west）→ 行过滤没生效（回查 04 篇步骤 2 的 `rowVisible`——非本篇问题）；B 返回 200 → 角色门被绕过（同样说明子查询绕开了 perm）。

---

### 步骤 5：主链接线（TextToSqlService 整类替换：路由前插 + 跨库分支）

**为什么**（三问）：①这一步改的是什么？——`TextToSqlService.ask` 在最前面插入路由决策：先 HTTP 自环 `/demo10/catalog/route`（身份显式转发 userId 供 trace 归因），`decomposition=true 且有 joinPaths` 走 **catalog 域分解融合**（`/demo10/catalog/join`）；否则落入 03/04 篇的**原链路**（语义层优先→未命中降级 ad hoc，逐字保留）。②为什么路由放主链最前面而不是各路径内部？——路由是"查哪个库"的问题，先于"怎么查"（语义层/ad hoc 是执行方式）；放最前，两条执行路径都不需要各自感知多源（单源路径代码零感知，跨源路径独占分支），演进不改写历史。③为什么这么写？——**路由器是增强不是单点依赖**（ADR-515）：catalog 域不可用（超时/异常）→ `onErrorResume` 给空计划（单源形态），主链照常走语义层——fail-open 与 03 篇"语义层不可用降级"同款纪律；`QueryController` 零改动（身份仍从 Context 装配）；query 域对 catalog 零 import（`RouteView`/`JoinedView` 嵌套视图承接契约，字段名逐字对齐）。

`demo/demo10/dataplat/query/service/TextToSqlService.java` **整类替换为**（既有类增量：语义层优先编排/直生降级/perm 改道/LLM 生成段逐字保留；★ 标注处为路由前插的增量）：

```java
package demo.demo10.dataplat.query.service;

import demo.demo10.dataplat.perm.UserContext;
import demo.demo10.dataplat.query.GeneratedSql;
import demo.demo10.dataplat.query.QueryResult;
import demo.demo10.dataplat.query.SchemaProvider;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.List;
import java.util.Map;

/**
 * v5 查数主链编排：路由前插（跨库→catalog 分解融合；单源→语义层优先→未命中降级 ad hoc）。
 * 执行统一经 perm 权限装饰层（→ guard 唯一通道）；跨域零 Java 依赖（catalog/semantic/perm 全走 HTTP 自环 + 嵌套视图）。
 */
@Service
public class TextToSqlService {

    private final ChatClient chatClient;
    private final SchemaProvider schemaProvider;
    private final WebClient webClient;   // 自环（学习态指向本进程；生产态各域独立地址，只换 base）

    public TextToSqlService(ChatClient chatClient, SchemaProvider schemaProvider) {
        this.chatClient = chatClient;
        this.schemaProvider = schemaProvider;
        this.webClient = WebClient.create("http://localhost:8081");
    }

    // ★ 本步修改：原为直接 semanticAnswer 编排——主链最前插入路由决策（04 篇版方法签名不变）
    public Mono<QueryResult> ask(String question, UserContext user) {
        return route(question, user).flatMap(plan -> {
            if (plan.decomposition() && plan.joinPaths() != null && !plan.joinPaths().isEmpty()) {
                // ★ 本步新增：跨库路径——catalog 域分解融合（子查询在 catalog 域内经 perm→guard）
                return crossSourceJoin(plan, user);
            }
            // 单源路径：03/04 篇既有编排，逐字保留（语义层优先 → 未命中降级 ad hoc）
            return semanticAnswer(question, user)
                    .flatMap(ans -> {
                        if (ans.covered() && ans.result() != null) {
                            return Mono.just(new QueryResult(ans.result().rows(), ans.result().sql(),
                                    ans.result().rowCount(), ans.result().durationMs()));
                        }
                        return adHocAsk(question, user);
                    });
        });
    }

    // ★ 本步新增：路由调用——catalog 域不可用时给空计划降级单源路径（ADR-515 fail-open，03 篇语义层同款纪律）
    private Mono<RouteView> route(String question, UserContext user) {
        return webClient.post()
                .uri("/demo10/catalog/route")
                .bodyValue(new RouteAskRequest(question, user.userId()))   // userId 供 trace 归因
                .retrieve()
                .bodyToMono(RouteView.class)
                .onErrorResume(e -> Mono.just(new RouteView(List.of(), false, List.of())));
    }

    // ★ 本步新增：跨源执行调用（身份六字段显式转发——Context 不跨 HTTP）
    private Mono<QueryResult> crossSourceJoin(RouteView plan, UserContext user) {
        return webClient.post()
                .uri("/demo10/catalog/join")
                .bodyValue(new JoinAskRequest(plan.sources(), plan.joinPaths(),
                        user.userId(), user.tenantId(), user.region(), user.role()))
                .retrieve()
                .bodyToMono(JoinedView.class)
                .map(v -> new QueryResult(v.rows(), v.sql(), v.rowCount(), v.durationMs()));
    }

    private Mono<QueryResult> adHocAsk(String question, UserContext user) {
        String schema = schemaProvider.loadSchema();
        return Mono.fromCallable(() -> chatClient.prompt()
                .system("""
                    你是数据分析助手。根据给定数据库 Schema，将自然语言问题转为 SQL。
                    规则：
                    1. 只输出 SELECT 查询
                    2. 表名/列名必须严格来自 Schema，不得臆造
                    3. 不确定的字段归入 missingFields
                    """)
                .user("问题：" + question + "\n\nSchema:\n" + schema)
                .call()
                .entity(GeneratedSql.class))
            .subscribeOn(Schedulers.boundedElastic())
            .flatMap(generated -> permExecute(generated.sql(), null, user));   // 04 篇既有，逐字保留
    }

    private Mono<SemanticAnswerView> semanticAnswer(String question, UserContext user) {
        return webClient.post()
                .uri("/demo10/semantic/answer")
                .bodyValue(new SemanticAskRequest(question))
                .retrieve()
                .bodyToMono(SemanticAnswerView.class)
                .onErrorResume(e -> Mono.just(
                        new SemanticAnswerView(false, null, "语义层不可用: " + e.getMessage(), null)));
    }

    private Mono<QueryResult> permExecute(String sql, List<Object> params, UserContext user) {
        return webClient.post()
                .uri("/demo10/perm/execute")
                .bodyValue(new PermExecuteRequest(sql, params, user.userId(),
                        user.tenantId(), user.region(), user.role()))
                .retrieve()
                .bodyToMono(PermView.class)
                .flatMap(v -> v.allowed()
                        ? Mono.just(new QueryResult(v.rows(), v.sql(), v.rowCount(), v.durationMs()))
                        : Mono.error(new IllegalStateException(v.reason())));
    }

    // ★ 本步新增：catalog 路由视图（字段名与 catalog 域 RoutingPlan 逐字对齐——query 域零 import catalog 任何类型）
    public record RouteView(List<String> sources, boolean decomposition, List<String> joinPaths) {}

    public record RouteAskRequest(String question, String userId) {}

    // ★ 本步新增：catalog 跨源执行视图（字段名与 catalog 域 JoinRequest/JoinedRows 逐字对齐）
    public record JoinAskRequest(List<String> sources, List<String> joinPaths,
                                 String userId, String tenantId, String region, String role) {}

    public record JoinedView(List<Map<String, Object>> rows, String sql,
                             int rowCount, long durationMs) {}

    public record SemanticAnswerView(boolean covered, String metricId, String reason,
                                     ResultView result) {}

    public record ResultView(List<Map<String, Object>> rows, String sql,
                             int rowCount, long durationMs) {}

    public record SemanticAskRequest(String question) {}

    // 04 篇既有：perm 执行视图（逐字保留）
    public record PermExecuteRequest(String sql, List<Object> params, String userId,
                                     String tenantId, String region, String role) {}

    public record PermView(boolean allowed, String reason, List<Map<String, Object>> rows,
                           String sql, int rowCount, long durationMs, int filteredOut) {}
}
```

**✅ 立即验证**（端到端：跨库路径 / 单源回归 / 越权错误面）：

```bash
# A. 跨库问题端到端（路由→分解融合→QueryResult；身份经 Header 装配）
curl -s -X POST "http://localhost:8081/demo10/query" \
  -H "Content-Type: application/json" \
  -H "X-User-Id: sales-east" -H "X-Role: analyst" -H "X-Tenant-Id: t1" -H "X-Region: east" \
  -d '{"question":"华东客户的订单明细（含客户姓名）"}'
# 预期输出（判据式：rows 含 customers.name 列（张三）且 phone 为掩码形态；sql 为 cross-source join 融合说明；HTTP 200）：
# {"rows":[...],"sql":"cross-source join: orders=customers (LEFT: user_id = customer_id)","rowCount":2,"durationMs":183}

# B. 单源问题回归（路由判为单源 → 语义层原链；已知答案：east 6 月 paid = 798.00）
curl -s -X POST "http://localhost:8081/demo10/query" \
  -H "Content-Type: application/json" \
  -H "X-User-Id: sales-east" -H "X-Role: analyst" -H "X-Tenant-Id: t1" -H "X-Region: east" \
  -d '{"question":"2026 年 6 月的 GMV 是多少"}' | grep -o '"SUM(pay_amount)":[0-9.]*'
# 预期输出："SUM(pay_amount)":798.0（语义层路径未被路由改动破坏）

# C. 越权错误面：viewer 问跨库明细（路由放行但 customers 子查询被角色门拒）
curl -s -X POST "http://localhost:8081/demo10/query" \
  -H "Content-Type: application/json" \
  -H "X-User-Id: intern-1" -H "X-Role: viewer" -H "X-Tenant-Id: t1" -H "X-Region: east" \
  -d '{"question":"华东客户的订单明细（含客户姓名）"}'
# 预期（判据式）：HTTP 500 且响应含"当前角色无权查询客户明细表"（权限对跨源路径零豁免）

# D. 决策 trace：A/C 两次端到端查询各留一痕（userId 归因）
curl -s http://localhost:8081/demo10/catalog/drill/records | grep -o '"userId":"[^"]*"' | sort -u
# 预期输出（至少含）：
# "userId":"sales-east"
# "userId":"intern-1"
```

#### 失败排查

A 的 sql 是编译产物（`status = 'paid'` 固定过滤）→ 路由判成了单源（回查 `/route` 的 decomposition——LLM 决策波动，重试或强化 System Prompt 的"跨表关联"判据）；A 报 500"无预定义 join 路径" → LLM 输出的 joinPaths 形态不是 `"orders=customers"`（`split("=")` 解析失败或表名拼写不一致——核对 System Prompt 的形态约定）；A 报 500"语义层不可用" → 说明走了单源降级链且 semantic 域异常（与本篇无关，回查 03/04 篇）；B 的金额不是 798 → 回查 04 篇步骤 6 材料 B（区域行过滤，非本篇问题）。

---

### 步骤 6：验收矩阵与全篇回归

| # | 验收项 | 标准 | 验证出口 | PASS 判据 |
|---|--------|------|---------|----------|
| 1 | 路由准确 | 单源问题路由正确库 ≥ 95% | 步骤 3 B + 回归 1（100 问对照） | sources 与概念归属一致 |
| 2 | 跨库正确 | 跨库结果与人工对照一致率 ≥ 90% | 步骤 4 A + 回归 2（20 问） | 融合行含两源列且数量与人工一致 |
| 3 | 决策可追溯 | 每次路由入 trace | 步骤 3 C + 步骤 5 D | records 计数 = 路由次数 |
| 4 | 防劣质表 | stale/untrusted 不入选 | 步骤 1 B + 步骤 3 B | sources 不含 stale 表所在库（异常 case 单独归因） |
| 5 | 无 join 幻觉 | 跨库 100% 走 join 图 | 步骤 1 图外抛错 + 步骤 4 融合说明 | 图外组合 500；sql 只含图内路径 |
| 6 | 权限零豁免 | 跨源子查询经 perm | 步骤 4 B + 步骤 5 C | viewer 跨库 500；PERM 过滤日志含跨源 fetch |

**全篇回归**（重启应用后按序重跑）：

```bash
# 回归 1：100 个单源问题（订单/客户/支付概念各若干）走 /demo10/query
#   路由到正确库 ≥ 95%；支付类问题不落到 stale 的 payments（验收 1/4）

# 回归 2：20 个跨库问题，结果与人工对照 SQL 比对
#   一致率 ≥ 90%，且 sql 字段均为 cross-source join 融合说明（验收 2/5）

# 回归 3：01-04 篇链路未破坏
curl -s http://localhost:8081/demo10/query/schema | grep -c "CREATE TABLE"   # 2
curl -s -X POST "http://localhost:8081/demo10/guard/drill/validate" -H "Content-Type: application/json" \
  -d '{"sql":"SELECT 1; DROP TABLE orders"}' | grep -o '"allowed":[a-z]*'    # "allowed":false
curl -s http://localhost:8081/demo10/semantic/drill/metrics | grep -c metricId   # ≥1（字典未破坏）
curl -s http://localhost:8081/demo10/perm/drill/whoami -H "X-Role: analyst" | grep -o '"role":"[^"]*"'
# 预期输出："role":"analyst"（身份装配未破坏）

# 回归 4：执行唯一通道——跨源子查询的执行都在 guard 台账
curl -s http://localhost:8081/demo10/guard/drill/audits | grep -c "SELECT \* FROM"
# 预期输出：≥2（步骤 4/5 的子查询 orders/customers 各在台账——跨源路径没有绕开 guard）
```

**人工核对清单**（验收前过一遍，违反任意一条即回改）：

- [ ] 全篇验证零 JUnit/单测（只走 curl / grep 日志 / actuator 三出口）
- [ ] catalog 域零 import query/guard/semantic/perm 等别域任何类（跨域零 Java 依赖；对 perm 的执行走 HTTP 自环 + 嵌套视图）
- [ ] query 域 TextToSqlService 零 import catalog 域任何类（RouteView/JoinedView 嵌套视图承接契约）
- [ ] 工具名无点号（`find_sources`/`get_join_path`——点号进 OpenAI 兼容 API 会 400）
- [ ] `@Tool` 经显式 `ToolCallbackProvider` 注册（drill/tools 清单可证），未依赖任何隐式注册
- [ ] 融合逻辑（`fuse`）零 LLM 调用（grep 该方法体无 chatClient——确定性可 grep 证明）
- [ ] 路由器与语义层同为 fail-open 增强（`onErrorResume` 降级，不阻断主链）
- [ ] 阻塞段（LLM 调用）全部包 `subscribeOn(Schedulers.boundedElastic())`；主链零 block；全篇无 ThreadLocal

**✅ 立即验证**：上面的回归命令即本步验证。

#### 失败排查

回归 1 准确率低 → 多为问题概念词与 catalog `concept` 不匹配（补同义词种子）；回归 2 不一致 → 先核对人工 SQL 与 fuse 语义差异（LEFT join 下右侧缺行是否保留左侧行）；回归 4 计数 0 → 子查询绕开了 guard（回查 fetchSource 的 uri 必须是 `/demo10/perm/execute`）。

---

## 5. ADR 演进决策

| # | 决策 | 理由 |
|---|------|------|
| [00 §4] ADR-503（本篇主决策落地） | 多源路由先查 Data Catalog 元数据再查数据 | 路由决策必须 grounded in governed metadata，非手写 docstring；@Tool 工具化让 LLM 在 catalog 结果里做封闭选择题（步骤 2/3） |
| ADR-515 | 路由器是增强不是单点依赖（catalog 不可用 fail-open 降级单源路径） | 路由失败不该阻断本来能答的问题；与 03 篇"语义层不可用降级"同构（原稿 515 与 503 重复，改记本决策） |
| ADR-516 | 跨库关联用预定义 join 图，融合是确定性 Java 逻辑 | 现场 join 是 fan-out/笛卡尔积重灾区；图外组合路由期抛错 + 融合零 LLM（步骤 1/4 各自可 curl 证明） |
| ADR-517 | 决策 trace 审计 | 多源查询的"为什么查这个库"要可追溯；trace 是 doOnNext 副作用不是可选项（步骤 3 drill/records） |

> **本节核对（ADR 一句话）**：ADR-503 与 [00 §4] 预录逐字一致；ADR-515/516/517 分别对应步骤 5 / 步骤 1+4 / 步骤 3 的实现，无"图有码无"的决策。

## 6. 生产态注记（学习态不落地）

- **Catalog/trace 表**（`db/schema-v5.sql` 由 DBA 在 PG 库执行；学习态为内存注册表，方法签名即替换缝）：

```sql
CREATE TABLE IF NOT EXISTS data_catalog (
    concept        VARCHAR(64) NOT NULL,
    datasource     VARCHAR(32) NOT NULL,
    table_name     VARCHAR(64) NOT NULL,
    schema_summary TEXT        NOT NULL,
    trust          VARCHAR(16) NOT NULL DEFAULT 'trusted'
);
CREATE TABLE IF NOT EXISTS join_graph (
    left_table   VARCHAR(64) NOT NULL,
    right_table  VARCHAR(64) NOT NULL,
    left_column  VARCHAR(64) NOT NULL,
    right_column VARCHAR(64) NOT NULL,
    join_type    VARCHAR(16) NOT NULL DEFAULT 'LEFT',
    PRIMARY KEY (left_table, right_table)
);
CREATE TABLE IF NOT EXISTS routing_audit (
    id            VARCHAR(36) PRIMARY KEY,
    question      TEXT      NOT NULL,
    user_id       VARCHAR(64) NOT NULL,
    sources       TEXT      NOT NULL,
    decomposition BOOLEAN   NOT NULL,
    join_paths    TEXT,
    occurred_at   TIMESTAMPTZ NOT NULL
);
```

- **物理多源**：学习态单 H2 承载多源概念（`datasource` 是逻辑标签，子查询同连接执行）——生产态每库独立 `DataSource` + `JdbcTemplate`（`fetchSource` 按 `CatalogEntry.datasource` 路由到对应连接池），子查询带谓词下推（`WHERE region = ?` 推到 DB 层，替代"全表拉回再过滤"），`CrossSourceJoinService` 的融合逻辑零改动。
- **catalog 语义检索**：概念词 `contains` 匹配在 200+ 概念后召回不足——生产态 pgvector 向量检索（需在 pom.xml 添加 `org.postgresql:postgresql` 依赖），`search` 方法签名即替换缝。
- **路由结果缓存**：每次查询一次路由 LLM 调用是 v7 成本治理的治理对象——问题聚类 → 路由计划缓存（`RoutingPlan` 按"问题模式"缓存），v7 两级缓存的第三级扩展位。

## 7. v5 的痛点（驱动下一迭代）

数据能查、能跨库、可追溯了，但**业务要的是"答案"不是"表格"**——"给我看华东 6 月的销售趋势"应该直接出图表，不是甩一堆行。**需要报表/可视化生成**。→ [06-报表与可视化生成.md](06-报表与可视化生成.md)

## 8. 验收对照

| 验收项 | 标准 | 状态 |
|--------|------|------|
| 路由准确 | 单源问题路由正确率 ≥ 95%（步骤 6 回归 1） | ☐ |
| 跨库正确 | 跨库关联与人工 SQL 一致率 ≥ 90%（步骤 6 回归 2） | ☐ |
| 决策可追溯 | routing plan 全量入 trace（步骤 3 C + 步骤 5 D） | ☐ |
| 防劣质表 | 路由避开 stale/untrusted 表（步骤 1 B + 步骤 3 B） | ☐ |
| 无 join 幻觉 | 跨库 100% 走 join 图预定义路径（步骤 4 融合说明） | ☐ |
| 权限零豁免 | 跨源子查询经 perm，viewer 跨库被拒（步骤 4 B + 步骤 5 C） | ☐ |
