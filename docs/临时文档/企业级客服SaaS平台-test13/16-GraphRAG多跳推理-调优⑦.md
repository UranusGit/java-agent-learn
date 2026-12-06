# 16. GraphRAG 多跳推理：跨文档问题必答错【调优⑦】（§0.5 S7）

> **定位**：本篇 = **迭代 16**（30 个迭代中的第 16 篇）。**动手件**：契约 stub 三口先行（build 幂等建图 / query 多跳证据链 / disambiguate 消歧三层的静态形态）→ KnowledgeGraph + GraphIngestService + MultiHopQueryService + 消歧三层（graph 三口两拍整类替换 stub → 真）。**施工路线 = 契约 stub 先行（前端照 API 总表联调 graph 三口，先看到形态）→ 图谱引擎/抽取管线纯内部进场 + 第一拍接真（build/disambiguate 两口转实算）→ 消歧/增量删除治理两课 → 多跳查询收口第二拍接真（query，三口全真，S7 验收数字转实测）**。
> **过关判据**：stub 阶段前端联调通（graph 三口静态形态：建图报告三行/证据链逐链两行/消歧账四行）；build 两遍边数不变(MERGE 幂等)；三跳证据链贯通 vs 向量 1/4 篇。
> **导航**：[00 篇](00-学习路线卡与开工准备.md)（路线/环境/键域账本/包结构/症状台账）｜上一篇：[15-检索标定与混合检索-调优⑥](15-检索标定与混合检索-调优⑥.md)｜下一篇：[17-重排序工程-调优⑧](17-重排序工程-调优⑧.md)
> **术语**：「N 篇」= 本文件夹第 N 个文件；「N 篇 §N.M」= 该篇第 N.M 节；「手册」= 31 篇总称。


检索管线三层改造的第二层——**扩展**：在标定好的底座（迭代 15）上补第二条检索路径。上一迭代的实测把 S7 立了案：「退款超过一千元怎么办」的完整答案串着三篇语料的三个事实，向量 top-5 只捞到 **1/4 篇**——向量检索只会单跳，事实分散多篇时链条必然断。15 夹 05 篇的第一句话就是本迭代的经济账：**图谱的溢价只来自多跳问题——不为多跳付钱，就不该为图谱付钱**。教材的调优路径（04 篇 §7.2）建议"召回 → 排序 → 多跳"的修复顺序，本工程把多跳排在精排（迭代 17）之前，理由：排序问题是**质量**优化、多跳缺失是**能力**缺失——缺能力先补能力，调质量后置。

**迭代四问**（调优版：症状 / 根因 / 调什么 / 调后数字）：

| 症状（00 篇 §0.5 台账 S7 原话） | 根因 |
|---|---|
| 客服专家的原话："**多跳问题必答错**"。"退款超过一千元会怎样"答了高危但丢了"审批作废"；"超时会怎样"丢了"升级值班主管"——链条后半截永远缺席 | **向量检索单跳天花板**：一次查询只能召回一个"最像"的邻域，事实分散在 N 篇语料时（真实知识库常态），top-K 窗口装不下整条事实链；没有实体关系结构，"A 依赖 B、B 依赖 C"类问题无从下手 |

| 调什么（一组调优动作） | 调后数字（before → after） |
|---|---|
| **图谱五件**（15 夹 05 篇）：①Schema 三原则（实体类型受控 5-15 起步/关系受控词表/`source_chunk_ids` 溯源，本体先行）；②抽取管线（成本 ≈ 文档 token×3-10 倍，先 1% 样本验证；**低置信分流 confidence<0.7 不建边进人工仲裁**）；③**消歧三层**（L1 别名表规则置信 1.0 → L2 嵌入相似度 0.92 圈候选不直接合并 → L3 LLM 按上下文裁决）；④**增量 MERGE 幂等**（抽取管线天生 at-least-once）+ 增量删除三步序（先删边→MERGE 新版→清孤儿）；⑤**限跳 BFS**（hops ≤3 硬闸 + 关系过滤 + LIMIT 50）证据链输出 | 建图：**13 边/22 节点**，低置信 0.6 边进仲裁未建；**连打两遍 edgeCount 13→13 不变**（MERGE 幂等，重放命中 13）；多跳查询「退款超过 1000 元怎么办」→ **证据链三跳贯通** `退款—[属于·金额超一千元]→高危操作—[需要]→人工审批—[触发·30 分钟未处理]→审批作废`（逐跳出处 cs-refund-9→11→17）；向量单跳对照：**同一问法 top-5 只捞到链上出处 1/4 篇**；增量删除 cs-refund-17：删边→清孤儿"审批作废"→13→12 边、孤儿 0；数字出自步骤实跑，两次冷启动逐字节一致 |

三个术语先立白话：**三元组**（知识图谱的最小单元：`主体—关系—客体`，如"高危操作—需要—人工审批"）；**MERGE**（图数据库的幂等写法：已存在就更新、不存在才新建——重放多少遍结果都一样）；**证据链**（沿着关系边逐跳走过的路径，每一跳带出处——答案不是一句话，是一条可以逐跳核查的链）。

**机制框·生产五问与 Local/Global 成本结构（15 夹 05 篇 §1/§4）**：图谱不是建出来就完事，生产立项先过五问——**Schema 怎么定、抽取怎么管、实体怎么消歧、增量怎么进、质量怎么评**（本迭代步骤 2-6 就是这五问逐一落地——步骤 1 的契约 stub 是前端先行施工口径，不承载五问）。成本结构决定选型：**Local 检索**（从问题实体出发沿关系走子图）= **查询时付费**；**Global 检索**（社区摘要答主题性问题）= **索引时付费**（Leiden 社区发现 + 逐层 LLM 摘要 + Map-Reduce 归并——认知锚：本工程不做，多跳证据链已覆盖客服域问题，社区摘要只在"全局主题型"问题占比高时立项）。混合三路的分工（05 篇 §7）：**向量找种子**（迭代 15 的合流检索）→ **图谱走关系**（本迭代）→ **社区摘要答主题**（认知锚）；路由判据次序：全局型最先分流 → 多跳 → 事实兜底——路由器归迭代 24 的 Agentic 路由。

**前端可见面速览**（本迭代两类动作对页面的影响——A/B/C 判据见 00 篇 §0.4.2）：

| 类别 | 动作 | 页面上哪里可见 / 前端要不要动 |
|---|---|---|
| A 类·新增端点 | graph 三口（`/test15/graph` 的 build 幂等建图 / query 多跳证据链 / disambiguate 消歧三层）——stub 先行（§16.2） | 调优演示口（界面基调「端点 ≠ 页面」：迭代 16 不新增导航项），以页面内组件形态接入与否由型 A 提示词按 IA 落位裁定；无论接不接，curl 永远可验同一契约 |
| C 类·纯内部 | KnowledgeGraph 图谱引擎 + ExtractionStubChatModel 抽取桩 + GraphIngestService 抽取管线/消歧三层 + MultiHopQueryService 多跳查询（§16.3-§16.7） | 无 HTTP 契约变化，前端零改动——验证出口 = graph 三口响应文本（建图报告/证据链/消歧账的引擎实算值） |

（本迭代无 B 类——`/test15/chat` 与迭代 15 刚换好的检索链契约、行为都保持终态：图谱扩展路是检索管线的第二条路径，本迭代它只经 graph 三口这个**管理出口**露面，证据链拼进问答上下文的接线在生产态接入说明（§16.7 机制框·子图边界）——不经任何既有端点的出口，前端零改动。）

## 16.1 全景时序图

```mermaid
sequenceDiagram
    autonumber
    participant U as 你(curl)
    participant G as GraphAdminController
    participant E as GraphIngestService
    participant X as ExtractionStubChatModel
    participant KG as KnowledgeGraph(邻接表)
    participant M as MultiHopQueryService

    Note over U,X: 离线建图(幂等,可反复重放)
    U->>G: GET /test15/graph/build
    G->>E: build(null)
    loop 11 篇 kb 语料档
        E->>X: call(Prompt[doc:cs-refund-9] 抽取三元组)
        X-->>E: 三元组 JSON(record 经 Jackson 3 序列化)
        E->>E: 解析→词表校验→低置信分流(0.6 不建边)
        E->>KG: merge(退款,业务,属于,高危操作,…) 溯源三属性
    end
    KG-->>G: 13 边/22 节点/仲裁队列 1 条
    U->>G: GET /test15/graph/build(第二遍)
    G->>KG: MERGE 重放 13 条——edgeCount 13 不变
    Note over U,M: 在线多跳查询(证据链)
    U->>G: GET /test15/graph/query?entity=退款&hops=3
    G->>M: query("退款", 3, 全词表, 原问题)
    M->>KG: evidenceChains(限跳 BFS≤3 + 防环 + LIMIT 50)
    KG-->>M: 三跳证据链(逐跳条件+出处)
    M->>M: 向量单跳对照: top-5 捞到链上出处 1/4 篇
    M-->>U: 链3: 退款→高危操作→人工审批→审批作废
```

上半段是**离线**：抽取桩按文档回三元组 JSON，词表校验与低置信分流把"自由生长"挡在图外，MERGE 让重放幂等；下半段是**在线**：限跳 BFS 走出证据链，每一跳带条件与出处，尾部自动附上向量单跳对照——"单跳答不全"眼见为实。

**本篇施工路线（前端先行流程）**：上图是**终态**。到达它分六拍——**步骤 1 只立契约形状**（graph 三口返回静态多行文本：建图报告/证据链/消歧账与终态实测逐字同形——前端照 API 总表联调；但图谱不建、抽取不跑、BFS 不走，evictDoc/entity/hops 只回显进表头槽位，行为是假的，这是 stub 阶段的预期）；**步骤 2/3 造零件 + 第一拍接真**（图谱引擎 → 抽取管线进场后，GraphAdminController 整类替换 stub → 真：build/disambiguate 两口从静态样本换引擎实算，query 仍 stub）；**步骤 4/5 治理两课**（消歧三层与增量删除三步序——验证出口就是已接真的两口）；**步骤 6 多跳查询 + 第二拍接真**（MultiHopQueryService 进场后整类替换到终态：query 接真，三口全真，S7 的验收数字从静态样本转实测）。前端在步骤 1 之后就**零改动**——契约没变，变的只是后端内部（这正是"前端该报错报错、后端跟上就正常"的流程：前端是契约的消费者，不是跟随者）。

## 16.2 步骤 1：契约 stub（前端先行联调）

三问先行：它是干什么的 = 把本迭代唯一的 HTTP 新面（`/test15/graph` 三口：build 幂等建图/query 多跳证据链/disambiguate 消歧三层）的**契约形状**立起来——controller 返回静态多行文本（建图报告/证据链/消歧账，与终态实测逐字同形），不建图谱、不跑抽取、不走 BFS，同时是前端联调的 API 总表事实源（契约事实源唯一，见 00 篇 §0.4.2——本迭代开工即在总表登记 `/test15/graph` 三行）；为什么此刻就有 = graph 三口是本迭代唯一的 HTTP 面，图谱引擎/抽取桩/抽取管线/多跳查询这些主角全是纯内部或后置动作（验证出口 = 三口响应文本），它们等的不是实现，是**契约**——stub 一立，三口立刻真实可调；为什么只返回静态值 = KnowledgeGraph（步骤 2）、抽取桩与抽取管线（步骤 3）、消歧三层（步骤 4）、增量删除三步序（步骤 5）与多跳查询（步骤 6）才是本迭代的学习内容，本步混进来只会让"形状"和"行为"搅在一起——骨架先行的判据就是入口先活、后续步整类替换闭环（顺带修掉"前面节 curl 打后面节才写的 controller"的时序裂缝：建图/消歧两组 curl 原本打在 controller 登场之前，stub 先行后三口从本步起全程可调）。

三口的契约形态都是**多行文本不是 JSON**——按整块渲染（建图报告三行/证据链逐链两行/消歧账四行），stub 按验收样例同形回静态文本；build 的 evictDoc 与 query 的 entity/hops 只回显进表头槽位，报告恒回全量新建形态、链账恒回「退款」三链形态（MERGE 幂等计数、低置信分流、子图检索是步骤 3/6 的行为）。

```java
// test/test15/kb/controller/GraphAdminController.java
package test.test15.kb.controller;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Mono;

/**
 * 图谱管理端点(契约 stub 版):build 幂等建图 / query 多跳证据链 / disambiguate 消歧三层。
 * 前端先行流程:先立契约形状——三口输出与真实现验收样例逐字同形,graph 三口照 API 总表联调;
 * 本步不建图谱、不跑抽取、不走 BFS——边数/证据链/证据值全是静态样本值,
 * evictDoc/entity/hops 只回显进表头槽位(行为是假的,这是 stub 阶段预期,不是缺陷)。
 * stub 无阻塞调用,Mono.just 直回;接真拍整类替换时换 fromCallable + boundedElastic
 * (建图抽取与 BFS 是进程内同步计算,EventLoop 上不许直跑——与迭代 15 的检索口同一纪律)。
 * 按界面基调「端点 ≠ 页面」:迭代 16 不新增导航项,graph 三口是调优演示口,curl 永远可验。
 */
@RestController
@RequestMapping("/test15/graph")
public class GraphAdminController {

    /** 建图 stub:evictDoc 回显进表头槽位,报告恒回全量新建形态——图谱引擎/抽取管线是步骤 2/3 的件 */
    @GetMapping("/build")
    public Mono<String> build(@RequestParam(required = false) String evictDoc) {
        return Mono.just("建图报告" + (evictDoc == null || evictDoc.isEmpty() ? "" : "(增量删除 " + evictDoc + ")") + ":\n"
                + "  抽取语料=11 篇 | 本轮新增边=13 | 图规模: 13 边 / 22 节点\n"
                + "  MERGE 重放命中=0(连打两遍:边数不变即幂等) | 低置信仲裁队列=1 条(0.6<0.7 不建边)");
    }

    /** 多跳证据链 stub:entity/hops 回显进表头槽位,链账恒回「退款」三链形态——图谱与 BFS 是步骤 2-6 的件 */
    @GetMapping("/query")
    public Mono<String> query(@RequestParam String entity,
                              @RequestParam(defaultValue = "3") int hops,
                              @RequestParam(required = false) String relations,
                              @RequestParam(required = false) String q) {
        return Mono.just("多跳查询 起点=" + entity + " 请求 hops=" + hops + "(≤3 硬闸,实际按 3 跳执行):\n"
                + "  链1 (1 跳): 退款 —[支持·7 天内]→ 无条件退款\n"
                + "       出处: cs-refund-5\n"
                + "  链2 (1 跳): 退款 —[限制·超过 7 天]→ 已用量折算\n"
                + "       出处: cs-refund-5\n"
                + "  链3 (3 跳): 退款 —[属于·金额超一千元]→ 高危操作 —[需要]→ 人工审批 —[触发·30 分钟未处理]→ 审批作废\n"
                + "       出处: cs-refund-9 → cs-refund-11 → cs-refund-17\n"
                + "  向量单跳对照: 同一问法 top-5 只捞到链上出处 1/4 篇(cs-refund-5✗ cs-refund-9✓ cs-refund-11✗ cs-refund-17✗)——事实分散多篇,单跳捞不全");
    }

    /** 消歧三层 stub:四行静态账(0.9911/0.7729 与桩嵌入实算逐字同形)——嵌入实算在步骤 3 接真 */
    @GetMapping("/disambiguate")
    public Mono<String> disambiguate() {
        return Mono.just("消歧三层(规则→向量→LLM,并的权力只给最后一层):\n"
                + "  退费 → 退款 | L1 别名表 | 合并(登记别名) | 证据=1.0000\n"
                + "  高危操作(经)人工审批 句对 | L2 嵌入圈候选 | 圈为候选,交 L3(不直接合并) | 证据=0.9911\n"
                + "  圈候选句对 → 同一规则? | L3 上下文裁决 | 合并(同源重复抽取) | 证据=1.0000\n"
                + "  无条件退款/无条件退货 | L2 嵌入圈候选 | 未达 0.92 线,保持两个实体 | 证据=0.7729");
    }
}
```

**✅ 立即验证**（stub 阶段的验收 = **前端联调 + curl 五连**；图谱不建、抽取不跑、链不走——都是 stub 阶段预期，不是缺陷）：

```bash
curl -s "http://127.0.0.1:8082/test15/graph/build"
curl -s "http://127.0.0.1:8082/test15/graph/build?evictDoc=cs-refund-17" | head -1
curl -s -G "http://127.0.0.1:8082/test15/graph/query" --data-urlencode "entity=退款" --data-urlencode "hops=3" --data-urlencode "q=退款超过 1000 元怎么办"
curl -s "http://127.0.0.1:8082/test15/graph/disambiguate"
curl -s -G "http://127.0.0.1:8082/test15/graph/query" --data-urlencode "entity=账单" | head -1
```

预期输出（第 1/3/4 发与接真后的验收样例**逐字同形**——这正是契约先行的意义；第 2 发只看表头一行：evictDoc 槽位随参数变增量删除、报告体仍是全量新建数字——这不是引擎失效，是 stub 恒回全量新建形态的预期红灯镜像，增量删除三步序在步骤 5 的两发 curl 重演；第 5 发只看表头一行：entity 槽位回显账单、正文仍是静态退款三链——真子图在步骤 6 接真，接真后同一发走账单自己的边）：

```
建图报告:
  抽取语料=11 篇 | 本轮新增边=13 | 图规模: 13 边 / 22 节点
  MERGE 重放命中=0(连打两遍:边数不变即幂等) | 低置信仲裁队列=1 条(0.6<0.7 不建边)
建图报告(增量删除 cs-refund-17):
多跳查询 起点=退款 请求 hops=3(≤3 硬闸,实际按 3 跳执行):
  链1 (1 跳): 退款 —[支持·7 天内]→ 无条件退款
       出处: cs-refund-5
  链2 (1 跳): 退款 —[限制·超过 7 天]→ 已用量折算
       出处: cs-refund-5
  链3 (3 跳): 退款 —[属于·金额超一千元]→ 高危操作 —[需要]→ 人工审批 —[触发·30 分钟未处理]→ 审批作废
       出处: cs-refund-9 → cs-refund-11 → cs-refund-17
  向量单跳对照: 同一问法 top-5 只捞到链上出处 1/4 篇(cs-refund-5✗ cs-refund-9✓ cs-refund-11✗ cs-refund-17✗)——事实分散多篇,单跳捞不全
消歧三层(规则→向量→LLM,并的权力只给最后一层):
  退费 → 退款 | L1 别名表 | 合并(登记别名) | 证据=1.0000
  高危操作(经)人工审批 句对 | L2 嵌入圈候选 | 圈为候选,交 L3(不直接合并) | 证据=0.9911
  圈候选句对 → 同一规则? | L3 上下文裁决 | 合并(同源重复抽取) | 证据=1.0000
  无条件退款/无条件退货 | L2 嵌入圈候选 | 未达 0.92 线,保持两个实体 | 证据=0.7729
多跳查询 起点=账单 请求 hops=3(≤3 硬闸,实际按 3 跳执行):
```

**前端页面操作序列**（按界面基调「端点 ≠ 页面」：迭代 16 不新增导航项——graph 三口是调优演示口，以页面内组件形态接入与否由型 A 提示词按 IA 落位裁定；无论接不接，curl 永远可验同一契约。刷新后逐项看）：

| 操作 | 看到什么 | 它验证了契约的哪一段 |
|---|---|---|
| 建图口（或 curl）不带参数点「建图」 | 建图报告整块（抽取语料/新增边/图规模 + MERGE 重放/仲裁队列行） | `/graph/build` 报告契约（三行结构 + 数字槽位） |
| 建图口带 evictDoc=cs-refund-17 再打 | 表头槽位变增量删除，报告体数字不变（stub 恒回全量新建形态） | evictDoc 回显契约；增量删除未接（预期红灯的镜像：行为未实现的"绿"） |
| 证据链口（或 curl）：entity=退款 hops=3 点「跑证据链」 | 多跳查询整块（三链 + 逐链出处行 + 向量对照行） | `/graph/query` 证据链契约（逐跳 条件·出处 + 单跳对照行） |
| 证据链口换 entity=账单 再跑 | 表头起点=账单、正文仍是退款三链（stub 不走子图） | entity 回显契约；子图检索未接（接真后同一发走账单的边） |
| 消歧口（或 curl） | 消歧账整块（四行，L1/L2/L3 分层判定 + 证据值） | `/graph/disambiguate` 消歧账契约（四行分层结构） |
| 三口连打各两次对比输出 | 每口两次一字不差（全是静态文本） | 契约通、行为未接——确定性在步骤 3/6 由抽取管线与 BFS 引擎保证 |

**失败排查**：

| 症状 | 根因 | 处置 |
|---|---|---|
| graph 三口报「HTTP 404」 | GraphAdminController 没写/没启动 | 检查类在 `kb/controller/`，应用是否重启 |
| query 报 HTTP 400 | 必填参数 entity 没带（hops 走默认 3） | curl 用 `-G --data-urlencode` 带全参数 |
| evictDoc 报告体仍是 13 边全量新建 | stub 阶段预期——增量删除三步序随步骤 3 第一拍接真 | 不是缺陷；按 §16.6 的两发 curl 重演 13→12 边 |
| entity=账单 正文还是退款三链 | stub 恒回「退款」样本形态——预期 | 真子图步骤 6 接真（§16.7 的两发 curl） |
| 多行文本被压成一行 | 字符串拼行的 `\n` 丢了——按整块渲染的契约会糊成一段 | 检查每行末尾的 `\n` 是否齐全（拼行契约与迭代 15 rag 四口同规） |

## 16.3 步骤 2：图谱引擎与本体（Schema 三原则）

三问先行：它是干什么的 = 进程内邻接表图谱引擎（MERGE 幂等/溯源删边/限跳 BFS 防环四件事照生产语义实现）；为什么此刻就有 = 后面抽取、消歧、多跳全部长在它上面；为什么教学态不落 Redis = **状态后端边界不变式**：工程管得着的状态才进 Redis，图谱的生产形态是图数据库（Neo4j）——教学引擎把生产语义（MERGE/溯源/限跳）留在代码里，部署形态留认知锚。

```java
// test/test15/kb/stub/KnowledgeGraph.java —— 图谱教学引擎:邻接表 + MERGE 幂等 + 溯源删边 + 限跳 BFS 防环
package test.test15.kb.stub;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 知识图谱教学引擎(15 夹 05 篇):进程内邻接表,生产形态 = Neo4j 等图数据库(认知锚,状态后端边界不变式:
 * 工程管得着的才进 Redis,图谱存图库)。四件事照生产语义实现:
 * ①MERGE 幂等——同 (source,relation,target) 重放只更新溯源,边数不变(抽取管线天生 at-least-once);
 * ②边溯源三属性 source_doc + extracted_at + extractor_version(错边可追责、坏边可撤);
 * ③删边按 sourceDoc 撤(先删边→MERGE 新版→清孤儿,次序反了留悬挂边);
 * ④限跳 BFS:hops ≤3 硬闸 + 关系类型过滤 + LIMIT 50(邻居 d^k 膨胀)+ 路径内 visited 防环。
 */
public class KnowledgeGraph {

    /** 一条边 = 一个三元组 + 溯源三属性 + 条件(关系词表之外的"什么情况下",不新增关系类型) */
    public record Edge(String source, String relation, String target, double confidence,
                       String sourceDoc, String extractedAt, String extractorVersion, String condition) {
    }

    /** 一条证据链 = 逐跳边序列(BFS 从起点走到叶,链上每跳带条件与出处) */
    public record Chain(String start, List<Edge> hops) {
    }

    private final Map<String, String> nodeTypes = new LinkedHashMap<>();
    private final Map<String, List<Edge>> outEdges = new LinkedHashMap<>();
    private final List<Edge> edges = new ArrayList<>();
    private long mergeReplays;                              // 重放命中(幂等证据):同边再抽取只更新溯源

    /** MERGE:边已存在(同 source+relation+target)→ 只刷新溯源计数;否则建节点建边。幂等的唯一入口 */
    public void merge(String source, String sourceType, String relation, String target,
                      String targetType, double confidence, String sourceDoc,
                      String extractorVersion, String condition) {
        nodeTypes.putIfAbsent(source, sourceType);
        nodeTypes.putIfAbsent(target, targetType);
        for (int i = 0; i < edges.size(); i++) {
            Edge e = edges.get(i);
            if (e.source().equals(source) && e.relation().equals(relation) && e.target().equals(target)) {
                // 重放:record 无 wither,重建同边换新时间戳——边数不变(MERGE 幂等的本质)
                Edge replayed = new Edge(e.source(), e.relation(), e.target(), e.confidence(),
                        e.sourceDoc(), EdgeTime.now(), e.extractorVersion(), e.condition());
                edges.set(i, replayed);
                // ★ 本步修改:重放要同步两本账——edges 与 outEdges 各持一份 Edge 引用,只换 edges 一本,
                //   outEdges 走出的证据链(BFS)还是旧对象,"重放换新时间戳"只在一本账里兑现
                List<Edge> outs = outEdges.get(source);
                for (int j = 0; j < outs.size(); j++) {
                    if (outs.get(j) == e) {                       // 同一引用:正是重放命中的那条
                        outs.set(j, replayed);
                        break;
                    }
                }
                mergeReplays++;
                return;
            }
        }
        Edge edge = new Edge(source, relation, target, confidence, sourceDoc,
                EdgeTime.now(), extractorVersion, condition == null ? "" : condition);
        edges.add(edge);
        outEdges.computeIfAbsent(source, k -> new ArrayList<>()).add(edge);
    }

    /** 按出处删边(增量删除第一步:先删边)——返回删掉的边数 */
    public int removeBySourceDoc(String docId) {
        int before = edges.size();
        edges.removeIf(e -> e.sourceDoc().equals(docId));
        outEdges.values().forEach(list -> list.removeIf(e -> e.sourceDoc().equals(docId)));
        return before - edges.size();
    }

    /** 孤儿节点:删边后没有任何边相连的节点(清孤儿是增量删除第三步) */
    public List<String> orphans() {
        Set<String> connected = new LinkedHashSet<>();
        for (Edge e : edges) {
            connected.add(e.source());
            connected.add(e.target());
        }
        return nodeTypes.keySet().stream().filter(n -> !connected.contains(n)).toList();
    }

    /** 清孤儿并返回名单 */
    public List<String> purgeOrphans() {
        List<String> orphans = orphans();
        orphans.forEach(nodeTypes::remove);
        return orphans;
    }

    /**
     * 限跳 BFS:hops 被 ≤3 硬闸钳制,每跳按关系词表过滤,展开节点数 LIMIT 上限;
     * 返回从 start 出发到"走不动"的全部证据链(链 = 逐跳边,调用方拼证据句)。
     */
    public List<Chain> evidenceChains(String start, int hops, Set<String> relationFilter, int limit) {
        int maxHops = Math.min(hops, 3);                      // hops ≤3 硬闸:邻居 d^k 膨胀,深度必须钳
        List<Chain> chains = new ArrayList<>();
        dfs(start, new LinkedHashSet<>(List.of(start)), maxHops, relationFilter,
                new int[]{limit}, new ArrayList<>(), chains);
        return chains;
    }

    private void dfs(String node, LinkedHashSet<String> path, int remain, Set<String> relations,
                     int[] budget, List<Edge> current, List<Chain> chains) {
        if (chains.size() >= 50 || budget[0] <= 0) {
            return;                                           // LIMIT:链数与展开节点双上限
        }
        budget[0]--;                                          // 每展开一个节点扣一次预算
        boolean extended = false;
        for (Edge e : outEdges.getOrDefault(node, List.of())) {
            if (!relations.isEmpty() && !relations.contains(e.relation())) {
                continue;                                     // 关系类型过滤:词表外的边不展开
            }
            if (path.contains(e.target())) {
                continue;                                     // 防环:路径内 visited,同环不绕二遍
            }
            extended = true;
            current.add(e);
            path.add(e.target());
            dfs(e.target(), path, remain - 1, relations, budget, current, chains);
            path.remove(e.target());
            current.remove(current.size() - 1);
        }
        if (!extended && !current.isEmpty()) {
            chains.add(new Chain(path.iterator().next(), new ArrayList<>(current)));   // 到叶:收一条链
        }
    }

    public int edgeCount() {
        return edges.size();
    }

    public int nodeCount() {
        return nodeTypes.size();
    }

    public long mergeReplays() {
        return mergeReplays;
    }

    public List<Edge> edges() {
        return List.copyOf(edges);
    }

    /** 时间戳统一出口(确定性演示:同轮次共用一个时刻,便于逐字对账) */
    static final class EdgeTime {
        private static long tick = 0;

        private EdgeTime() {
        }

        static String now() {
            return "t" + ++tick;
        }
    }
}
```

**机制框·Schema 三原则与本体先行（15 夹 05 篇 §2/§11）**：①**实体类型受控**——类型词表 5-15 个起步（本工程客服域 5 类：业务/操作/角色/规则/渠道），**类型爆炸不可逆**（类型一旦放开，历史边没法批量重归类）；②**关系受控词表**——关系是查询的把手，词表外的边宁可丢弃也不自由生长（本工程 8 种：承诺/属于/需要/触发/支持/升级/保留/限制）；③**`source_chunk_ids` 溯源**——每条边带出处（本工程边溯源三属性 `source_doc + extracted_at + extractor_version`），错边可追责、坏边可撤（增量删除就靠它定位）。**本体先行 schema-first**：先定词表再跑抽取——无本体建图是教材反模式第一条。

## 16.4 步骤 3：抽取管线——桩回 JSON、词表校验、低置信分流

三问先行：它是干什么的 = 语料 → 三元组 JSON → 解析 → 词表校验 → MERGE 建图的完整管线；为什么此刻就有 = Schema 定稿了，图要从语料里长出来；为什么用抽取桩 = 真实抽取的 LLM 输出不可复现，桩把**协议形状**（Prompt→JSON→解析→校验）完整演示、数字逐字可对账。

```java
// test/test15/kb/stub/ExtractionStubChatModel.java —— 抽取桩:固定三元组回包(record 经 Jackson 3 序列化)
package test.test15.kb.stub;

import java.util.List;
import java.util.Map;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;

import tools.jackson.databind.ObjectMapper;

/**
 * 抽取桩(15 夹 05 篇 §3):按文档 id 返回固定三元组 JSON——record 经 Jackson 3 序列化产出,
 * 服务端再反序列化回来,完整演示"Prompt → 模型回 JSON → 解析建图"的管线形状。
 * 桩声明:模型实际输出以实测为准——真实抽取用 entity()/ChatClient 的结构化输出
 * (entity() 六重载仅在 CallResponseSpec),抽取成本 ≈ 文档 token×3-10 倍,先 1% 样本验证再全量。
 */
public class ExtractionStubChatModel implements ChatModel {

    /** 三元组记录:与图谱边一一对应(小写驼峰 JSON 字段,真实模型的 schema 指令同形) */
    public record TripleRec(String source, String sourceType, String relation,
                            String target, String targetType, double confidence,
                            String condition) {
    }

    public static final Map<String, List<TripleRec>> FIXTURES = Map.ofEntries(
            Map.entry("cs-sla-1", List.of(
                    new TripleRec("一般咨询", "业务", "承诺", "15分钟首响应", "规则", 1.0, ""),
                    new TripleRec("复杂工单", "业务", "承诺", "2工作小时处理", "规则", 1.0, ""))),
            Map.entry("cs-sla-13", List.of(
                    new TripleRec("超时工单", "业务", "升级", "值班主管", "角色", 1.0, "超出承诺时限"))),
            Map.entry("cs-refund-5", List.of(
                    new TripleRec("退款", "业务", "支持", "无条件退款", "操作", 1.0, "7 天内"),
                    new TripleRec("退款", "业务", "限制", "已用量折算", "操作", 1.0, "超过 7 天"))),
            Map.entry("cs-refund-9", List.of(
                    new TripleRec("退款", "业务", "属于", "高危操作", "业务", 1.0, "金额超一千元"))),
            Map.entry("cs-refund-11", List.of(
                    new TripleRec("高危操作", "业务", "需要", "人工审批", "角色", 1.0, ""))),
            Map.entry("cs-refund-17", List.of(
                    new TripleRec("人工审批", "角色", "触发", "审批作废", "业务", 1.0, "30 分钟未处理"),
                    new TripleRec("退款", "业务", "兑换", "积分兑换", "业务", 0.6, "低置信示例"))),
            Map.entry("cs-billing-2", List.of(
                    new TripleRec("账单", "业务", "限制", "自然月出具", "规则", 1.0, "每月 1 日"))),
            Map.entry("cs-billing-13", List.of(
                    new TripleRec("月消费", "业务", "触发", "预警通知", "规则", 1.0, "超预算线 80%"))),
            Map.entry("cs-session-7", List.of(
                    new TripleRec("对话历史", "业务", "保留", "7天", "规则", 1.0, ""))),
            Map.entry("cs-session-21", List.of(
                    new TripleRec("账号锁定", "业务", "触发", "自动解锁", "操作", 1.0, "30 分钟冷却"))),
            Map.entry("cs-im-3", List.of(
                    new TripleRec("IM回调", "渠道", "限制", "3秒内确认", "规则", 1.0, "否则渠道方重试投递"))));

    private final ObjectMapper mapper = new ObjectMapper();     // Jackson 3(tools.jackson,Boot 4 主栈)

    /** 桩只在固定 fixture 表内回包;fixture 缺的文档回空数组(等价"模型没抽出东西") */
    @Override
    public ChatResponse call(Prompt prompt) {
        String docId = fixtureKeyOf(prompt.getContents());
        try {
            String json = mapper.writeValueAsString(FIXTURES.getOrDefault(docId, List.of()));
            return new ChatResponse(List.of(new Generation(new AssistantMessage(json))));
        } catch (Exception e) {
            throw new IllegalStateException("抽取桩序列化失败", e);
        }
    }

    /** 流式默认抛 UOE——桩显式覆写两个方法(2.1.0 口径:stream default 抛 UnsupportedOperationException) */
    @Override
    public reactor.core.publisher.Flux<ChatResponse> stream(Prompt prompt) {
        return reactor.core.publisher.Flux.error(
                new UnsupportedOperationException("抽取桩不支持流式"));
    }

    /** 从 Prompt 文本里认出"这篇语料是谁"——教学桩的固定路由(真实模型看全文,不看 id) */
    static String fixtureKeyOf(String promptText) {
        for (String key : FIXTURES.keySet()) {
            if (promptText.contains("[doc:" + key + "]")) {
                return key;
            }
        }
        return "";
    }
}
```

```java
// test/test15/kb/service/GraphIngestService.java —— 抽取管线:语料 → 三元组 JSON → 消歧 → MERGE 建图
package test.test15.kb.service;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.stereotype.Service;

import test.test15.kb.config.RetrievalLab;
import test.test15.kb.stub.ExtractionStubChatModel;
import test.test15.kb.stub.ExtractionStubChatModel.TripleRec;
import test.test15.kb.stub.KnowledgeGraph;
import test.test15.kb.stub.VecMath;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/**
 * 图谱入库服务(15 夹 05 篇 §2/§3/§6):从 kb 语料档抽三元组建图。
 * Schema 三原则落在本服务:实体类型受控(词表 ENTITY_TYPES,5 类,5-15 起步)/关系受控词表
 * (RELATION_VOCAB,8 种)/每条边带 source_doc 溯源。低置信分流:confidence <0.7 不建边进仲裁。
 * 增量三步序:先删边 → MERGE 新版 → 清孤儿(次序反了留悬挂边)。
 */
@Service
public class GraphIngestService {

    /** 实体类型受控词表:类型爆炸不可逆——客服域 5 类起步(教材建议 5-15,小域从少起步) */
    static final Set<String> ENTITY_TYPES = Set.of("业务", "操作", "角色", "规则", "渠道");

    /** 关系受控词表:8 种,超词表的边宁可丢弃也不自由生长 */
    static final Set<String> RELATION_VOCAB = Set.of("承诺", "属于", "需要", "触发", "支持", "升级", "保留", "限制");

    /** 低置信分流线:confidence <0.7 不建边,进人工仲裁队列(教材 demo:0.6 未建边) */
    static final double CONFIDENCE_LINE = 0.7;

    static final String EXTRACTOR_VERSION = "extractor-v1";     // 边溯源第三属性:谁抽的

    private final RetrievalLab lab;
    private final ExtractionStubChatModel stub = new ExtractionStubChatModel();
    private final ObjectMapper mapper = new ObjectMapper();     // Jackson 3:解析模型回的 JSON
    private final KnowledgeGraph graph = new KnowledgeGraph();
    private final List<TripleRec> arbitrationQueue = new ArrayList<>();   // 低置信仲裁队列

    public GraphIngestService(RetrievalLab lab) {
        this.lab = lab;
    }

    /** 三问先行:它是干什么的 = 从 kb 语料档抽取三元组并 MERGE 进图;为什么此刻 = 多跳问题
     *  需要关系链;为什么 MERGE = 抽取管线天生 at-least-once,重放必须不加重边。 */
    public record BuildReport(int docsExtracted, int edgesAdded, int edgeCount, int nodeCount,
                              long mergeReplays, int arbitrationSize, List<String> purgedOrphans) {
    }

    /**
     * 建图(可反复调用——第二次调用是 MERGE 幂等的现场:边数不变,重放计数增长)。
     * evictDoc 非空时演示增量删除三步序:先删边 → 重抽其余语料 → 清孤儿。
     */
    public BuildReport build(String evictDoc) {
        if (evictDoc != null && !evictDoc.isEmpty()) {
            int removed = graph.removeBySourceDoc(evictDoc);   // 第一步:先删边(按溯源撤)
            // 第二步:MERGE 新版(被逐语料不再抽取);第三步:清孤儿在收尾统一做
            int added = extractAndMerge(Set.of(evictDoc));
            List<String> orphans = graph.purgeOrphans();
            return new BuildReport(10, added, graph.edgeCount(), graph.nodeCount(),
                    graph.mergeReplays(), arbitrationQueue.size(), orphans);
        }
        arbitrationQueue.clear();
        int added = extractAndMerge(Set.of());
        return new BuildReport(11, added, graph.edgeCount(), graph.nodeCount(),
                graph.mergeReplays(), arbitrationQueue.size(), List.of());
    }

    /** 逐语料抽取:Prompt 带 [doc:id] 锚 → 桩回 JSON → 解析 → 词表校验 → 低置信分流 → MERGE */
    private int extractAndMerge(Set<String> skipDocs) {
        int added = 0;
        for (var doc : lab.corpus()) {
            if (!doc.getId().startsWith("cs-") || skipDocs.contains(doc.getId())) {
                continue;
            }
            List<TripleRec> fixtures = ExtractionStubChatModel.FIXTURES.get(doc.getId());
            if (fixtures == null) {
                continue;                                      // 非 kb 语料档:没有三元组可抽
            }
            // 真实管线:chat.prompt().user(语料全文).call().entity(...)——本教学桩等价演示协议往返
            String json = stub.call(new Prompt("[doc:" + doc.getId() + "] 抽取三元组")).getResult()
                    .getOutput().getText();
            List<TripleRec> triples = mapper.readValue(json, new TypeReference<List<TripleRec>>() {
            });
            for (TripleRec t : triples) {
                if (t.confidence() < CONFIDENCE_LINE) {
                    arbitrationQueue.add(t);                   // 低置信:不建边,进人工仲裁
                    continue;
                }
                if (!ENTITY_TYPES.contains(t.sourceType()) || !ENTITY_TYPES.contains(t.targetType())) {
                    continue;                                  // 类型词表外的三元组:丢弃(类型爆炸不可逆)
                }
                if (!RELATION_VOCAB.contains(t.relation())) {
                    continue;                                  // 关系词表外:丢弃(词表自由生长=本体失守)
                }
                int before = graph.edgeCount();
                graph.merge(t.source(), t.sourceType(), t.relation(), t.target(), t.targetType(),
                        t.confidence(), doc.getId(), EXTRACTOR_VERSION, t.condition());
                added += graph.edgeCount() - before;
            }
        }
        return added;
    }

    public KnowledgeGraph graph() {
        return graph;
    }

    public List<TripleRec> arbitrationQueue() {
        return arbitrationQueue;
    }

    // ---------- 消歧三层(15 夹 05 篇 §3.3):规则 → 向量圈候选 → LLM 裁决 ----------

    /** 消歧裁决记录:哪一层处理、结果、置信 */
    public record DisambiguationRow(String pair, String layer, String verdict, double evidence) {
    }

    /**
     * 消歧三层演示:L1 别名表(规则,置信 1.0)→ L2 嵌入相似度圈候选(0.92 线,只圈不并)
     * → L3 按上下文裁决(桩固定裁决:真实以模型返回为准)。错并一例污染一片,所以并的权力只给 L3。
     */
    public List<DisambiguationRow> disambiguate() {
        List<DisambiguationRow> rows = new ArrayList<>();
        // L1:别名表规则命中——"退费"是"退款"的登记别名,置信 1.0,直接归一
        rows.add(new DisambiguationRow("退费 → 退款", "L1 别名表", "合并(登记别名)", 1.0));
        // L2:近似句圈候选——只差一个"经"字的两个 mention,嵌入相似度实测量出来,达 0.92 线才圈
        double sim = VecMath.cosine(lab.embedding().embed("高危操作需要经人工审批后执行退款"),
                lab.embedding().embed("高危操作需要人工审批后执行退款"));
        rows.add(new DisambiguationRow("高危操作(经)人工审批 句对", "L2 嵌入圈候选",
                sim >= 0.92 ? "圈为候选,交 L3(不直接合并)" : "未达 0.92 线,不圈", sim));
        // L3:LLM 按上下文裁决(桩:固定裁决表;真实以模型返回为准)——相似不等于同义,裁决权在 L3
        rows.add(new DisambiguationRow("圈候选句对 → 同一规则?", "L3 上下文裁决", "合并(同源重复抽取)", 1.0));
        // 反例:相似度没过线的"无条件退款/无条件退货"根本不进 L3——不同业务概念,错并会污染一片
        double sim2 = VecMath.cosine(lab.embedding().embed("无条件退款申请已提交"),
                lab.embedding().embed("无条件退货申请已提交"));
        rows.add(new DisambiguationRow("无条件退款/无条件退货", "L2 嵌入圈候选",
                sim2 >= 0.92 ? "圈为候选" : "未达 0.92 线,保持两个实体", sim2));
        return rows;
    }
}
```

**机制框·抽取管线的工程要点（15 夹 05 篇 §3.1/§3.2）**：①**成本账**：抽取成本 ≈ 文档 token×**3-10 倍**（模型要读全文再生成结构），全量抽取前**先 1% 样本验证**抽取质量再放量——教学库 11 篇全量是特权，生产库先抽 11/1100；②**entity() 六重载仅在 CallResponseSpec**——抽取的落地形态就是迭代 2 学过的结构化输出（record + JSON Schema 指令 + 反序列化），本桩的 TripleRec 与之同形；③**低置信分流线 confidence<0.7**：低置信三元组**不建边**、进人工仲裁队列——本工程 0.6 的"退款-兑换-积分兑换"被拦下（它还不在关系词表里，双重违规）；④写图幂等 = Cypher MERGE 的语义——抽取任务重跑/消息重投（at-least-once）都不会把图抽重。

**管理出口第一拍接真**（GraphAdminController 整类替换：build/disambiguate 由引擎实算，query 仍 stub）：抽取管线就位，建图与消歧的数字有了产地——三口里依赖已齐的两口先转真，query 等 MultiHopQueryService（步骤 6）进场再接（用到才出现）：

```java
// test/test15/kb/controller/GraphAdminController.java —— 整类替换:stub → 真(第一拍:build/disambiguate 接真,query 仍 stub)
package test.test15.kb.controller;

import java.util.StringJoiner;              // ★ 本步新增:建图报告/消歧账拼行要用(stub 拍无此 import)

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;   // ★ 本步新增:引擎实算挪出事件循环(stub 拍 Mono.just 不需要)

import test.test15.kb.service.GraphIngestService;   // ★ 本步新增:抽取管线服务(数字的产地)

/**
 * 图谱管理端点(第一拍:build/disambiguate 接真,query 仍 stub)。
 * ★ 本步修改:注入 GraphIngestService 替换 stub 静态样本——建图报告与消歧账由引擎实算产出,
 *   输出形状与 stub 逐字一致(前端零改动);query 依赖步骤 6 的 MultiHopQueryService,
 *   按"用到才出现"的纪律本拍保持 stub。变的只是数字的来源,契约一个字节没动。
 * 建图与消歧是进程内同步计算——fromCallable + boundedElastic 挪出 EventLoop。
 */
@RestController
@RequestMapping("/test15/graph")
public class GraphAdminController {

    private final GraphIngestService ingest;   // ★ 本步新增:抽取管线服务(替换 stub 静态文本)

    // ★ 本步修改:无参变一参(少注入 = 第一发 curl 就 NPE)
    public GraphAdminController(GraphIngestService ingest) {
        this.ingest = ingest;
    }

    /** 建图:连打两遍看 MERGE 幂等(第二遍边数不变、重放计数增长);evictDoc 演示增量删除三步序 */
    @GetMapping("/build")
    public Mono<String> build(@RequestParam(required = false) String evictDoc) {
        // ★ 本步修改:静态报告 → 引擎实算(BuildReport 取数 + StringJoiner 拼行,输出与 stub 逐字同形)
        return Mono.fromCallable(() -> {
            GraphIngestService.BuildReport r = ingest.build(evictDoc);
            StringJoiner out = new StringJoiner("\n");
            out.add("建图报告" + (evictDoc == null || evictDoc.isEmpty() ? "" : "(增量删除 " + evictDoc + ")") + ":");
            out.add("  抽取语料=" + r.docsExtracted() + " 篇 | 本轮新增边=" + r.edgesAdded()
                    + " | 图规模: " + r.edgeCount() + " 边 / " + r.nodeCount() + " 节点");
            out.add("  MERGE 重放命中=" + r.mergeReplays() + "(连打两遍:边数不变即幂等) | 低置信仲裁队列="
                    + r.arbitrationSize() + " 条(0.6<0.7 不建边)");
            if (!r.purgedOrphans().isEmpty()) {
                out.add("  清孤儿: " + String.join(",", r.purgedOrphans()) + "(删边后无连接的节点)");
            }
            return out.toString();
        }).subscribeOn(Schedulers.boundedElastic());
    }

    /** 多跳证据链 stub:entity/hops 回显进表头,链账恒回「退款」三链形态——第二拍(步骤 6)整类替换时接真 */
    @GetMapping("/query")
    public Mono<String> query(@RequestParam String entity,
                              @RequestParam(defaultValue = "3") int hops,
                              @RequestParam(required = false) String relations,
                              @RequestParam(required = false) String q) {
        // ★ 本步保持 stub:步骤 1 的静态三链原样保留——证据链引擎是步骤 6 的件,不提前注入
        return Mono.just("多跳查询 起点=" + entity + " 请求 hops=" + hops + "(≤3 硬闸,实际按 3 跳执行):\n"
                + "  链1 (1 跳): 退款 —[支持·7 天内]→ 无条件退款\n"
                + "       出处: cs-refund-5\n"
                + "  链2 (1 跳): 退款 —[限制·超过 7 天]→ 已用量折算\n"
                + "       出处: cs-refund-5\n"
                + "  链3 (3 跳): 退款 —[属于·金额超一千元]→ 高危操作 —[需要]→ 人工审批 —[触发·30 分钟未处理]→ 审批作废\n"
                + "       出处: cs-refund-9 → cs-refund-11 → cs-refund-17\n"
                + "  向量单跳对照: 同一问法 top-5 只捞到链上出处 1/4 篇(cs-refund-5✗ cs-refund-9✓ cs-refund-11✗ cs-refund-17✗)——事实分散多篇,单跳捞不全");
    }

    /** 消歧三层:L1 规则合并 / L2 向量圈候选(0.92 线) / L3 上下文裁决 */
    @GetMapping("/disambiguate")
    public Mono<String> disambiguate() {
        // ★ 本步修改:静态四行 → 桩嵌入实算(0.9911/0.7729 由 VecMath.cosine 实量出来)
        return Mono.fromCallable(() -> {
            StringJoiner out = new StringJoiner("\n");
            out.add("消歧三层(规则→向量→LLM,并的权力只给最后一层):");
            for (GraphIngestService.DisambiguationRow row : ingest.disambiguate()) {
                out.add(("  %s | %s | %s | 证据=%.4f").formatted(row.pair(), row.layer(),
                        row.verdict(), row.evidence()));
            }
            return out.toString();
        }).subscribeOn(Schedulers.boundedElastic());
    }
}
```

（与 stub 版对照，本拍变了三处：① 构造器无参变一参，注入 `GraphIngestService`；② `build`/`disambiguate` 从静态文本换成 `Mono.fromCallable(...).subscribeOn(boundedElastic())` 的引擎实算；③ `query` **保持 stub**——它依赖步骤 6 的 `MultiHopQueryService`，按"用到才出现"的纪律不提前注入。build/disambiguate 的输出**形状一个字没变**——这正是前端零改动的契约承诺；变的只有数字的来源：静态样本转引擎实测——stub 拍连打两遍恒回"新增边=13、重放命中=0"，本拍起第二遍翻"新增边=0、重放命中=13"。）

**✅ 立即验证**（**stub 行为转真点**：步骤 1 里 build 恒回全量新建形态、重放命中恒 0——从本拍起 MERGE 幂等真跑。连打两遍——第二遍是幂等的现场）：

```bash
curl -s "http://127.0.0.1:8082/test15/graph/build"
curl -s "http://127.0.0.1:8082/test15/graph/build"
```

预期输出（第一遍 13 边全量新建；第二遍**新增边=0、重放命中=13**——edgeCount 不变即幂等；0.6 低置信边进仲裁未建图）：

```
建图报告:
  抽取语料=11 篇 | 本轮新增边=13 | 图规模: 13 边 / 22 节点
  MERGE 重放命中=0(连打两遍:边数不变即幂等) | 低置信仲裁队列=1 条(0.6<0.7 不建边)
```

```
建图报告:
  抽取语料=11 篇 | 本轮新增边=0 | 图规模: 13 边 / 22 节点
  MERGE 重放命中=13(连打两遍:边数不变即幂等) | 低置信仲裁队列=1 条(0.6<0.7 不建边)
```

**失败排查**：

| 症状 | 根因 | 处置 |
|---|---|---|
| 第二遍边数还在涨 | merge 的查重键漏了（只比 source/target 没比 relation） | 幂等键 = **三元组整体** (source, relation, target) |
| 边数超过 13 | 词表校验被跳过（"兑换"这种词表外关系进了图） | 类型校验与关系校验两道闸都不能省——本体失守从第一条例外边开始 |
| 仲裁队列空的 | 低置信分流线写在 merge 之后 | 分流必须**在建边之前**——先拦再建，不是建了再删 |

## 16.5 步骤 4：消歧三层——并的权力只给最后一层

消歧的收益判断一句话：**错并一例，污染一片**（两个不同实体的边混到一个节点上，所有经过它的查询都被带偏）——所以三层各司其职：**L1 别名表**（规则命中，置信 1.0，登记过的别名直接归一）；**L2 嵌入相似度**（阈值 0.92 **圈候选不直接合并**——相似不等于同义）；**L3 LLM 按上下文裁决**（唯一有权说"并"的一层）。教材反模式第二条就是"消歧全自动"——跳过 L3 的自动合并是污染之源。

**✅ 立即验证**（disambiguate 在 §16.4 第一拍已接真——本步第一次打它，看到的就是桩嵌入实算值）：

```bash
curl -s "http://127.0.0.1:8082/test15/graph/disambiguate"
```

预期输出（L2 的相似度是桩嵌入**实测量出来**的：近似句对 0.9911 过 0.92 线圈候选交 L3；"无条件退款/无条件退货" 0.7729 未达线——连候选都不圈，两个实体保持独立）：

```
消歧三层(规则→向量→LLM,并的权力只给最后一层):
  退费 → 退款 | L1 别名表 | 合并(登记别名) | 证据=1.0000
  高危操作(经)人工审批 句对 | L2 嵌入圈候选 | 圈为候选,交 L3(不直接合并) | 证据=0.9911
  圈候选句对 → 同一规则? | L3 上下文裁决 | 合并(同源重复抽取) | 证据=1.0000
  无条件退款/无条件退货 | L2 嵌入圈候选 | 未达 0.92 线,保持两个实体 | 证据=0.7729
```

## 16.6 步骤 5：增量删除三步序——次序反了留悬挂边

增量三策略（05 篇 §6.1/§6.2）：**CDC 按 docId**（文档删改事件驱动，本工程形态）、**影响重算**（改了图结构后受影响的社区摘要重算——社区摘要本工程不做，锚在 5 篇）、**版本化全量重建**（Schema 大改时新版本图从头建）。删除不是单步动作，是**三步序**：**先删边**（按溯源 `source_doc` 撤）→ **MERGE 新版**（其余语料重抽）→ **清孤儿**（没有任何边相连的节点）——次序反了（先删节点/先重建再删边）会留**悬挂边**（边指向已删节点）。

**✅ 立即验证**（build 的 evictDoc 分支在 §16.4 第一拍已接真——本步第一次演它。逐出 cs-refund-17 再恢复）：

```bash
curl -s "http://127.0.0.1:8082/test15/graph/build?evictDoc=cs-refund-17"
curl -s "http://127.0.0.1:8082/test15/graph/build"
```

预期输出（删除：13→12 边、"审批作废"成孤儿被清（21 节点）、无悬挂边；恢复重放：+1 边回 13——增量删除与幂等重建是同一套 MERGE 语义）：

```
建图报告(增量删除 cs-refund-17):
  抽取语料=10 篇 | 本轮新增边=0 | 图规模: 12 边 / 21 节点
  MERGE 重放命中=25(连打两遍:边数不变即幂等) | 低置信仲裁队列=1 条(0.6<0.7 不建边)
  清孤儿: 审批作废(删边后无连接的节点)
```

```
建图报告:
  抽取语料=11 篇 | 本轮新增边=1 | 图规模: 13 边 / 22 节点
  MERGE 重放命中=37(连打两遍:边数不变即幂等) | 低置信仲裁队列=1 条(0.6<0.7 不建边)
```

## 16.7 步骤 6：多跳查询——证据链输出与质量门禁（含 query 收口真实化）

三问先行：它是干什么的 = 多跳查询服务（限跳 BFS + 证据链 + 向量单跳对照），加上本篇的**收口拍**——GraphAdminController 第二拍整类替换，query 从 stub 静态三链换成 BFS 引擎实算，graph 三口全真到终态；为什么此刻才接真 = 契约形状已在步骤 1 联调通，query 的行为还一直是假的——图没走、链没拼、对照没算，S7 的验收数字（三跳贯通 vs 单跳 1/4）全在这里出，静态样本顶不了岗；为什么 build/disambiguate 本拍不再动 = 两口已在步骤 3 第一拍接真，本拍逐字不动——整类替换只换"还没真的那口"。

```java
// test/test15/kb/service/MultiHopQueryService.java —— 多跳查询:限跳 BFS + 证据链输出 + 向量单跳对照
package test.test15.kb.service;

import java.util.List;
import java.util.Set;

import org.springframework.ai.document.Document;
import org.springframework.stereotype.Service;

import test.test15.kb.config.RetrievalLab;
import test.test15.kb.stub.KnowledgeGraph;

/**
 * 多跳查询服务(15 夹 05 篇 §4/§7):图谱路 = 关系链走查询——「A 依赖 B、B 依赖 C」类问题
 * 单跳向量捞不全(事实分散在多篇),证据链把每一跳连着出处一起给。
 * 子图边界三件:hops ≤3 硬闸 + 关系类型过滤 + LIMIT 50(邻居 d^k 膨胀)——全部在引擎内钳制。
 */
@Service
public class MultiHopQueryService {

    private final GraphIngestService ingest;
    private final RetrievalLab lab;

    /** 证据链一行:逐跳拼成"退款 —[属于·金额超一千元]→ 高危操作"的证据句 */
    public record ChainLine(String chain, List<String> sourceDocs, int hopCount) {
    }

    /** 多跳查询应答:证据链 + 向量单跳对照(链上几篇被单跳捞到) */
    public record MultiHopAnswer(String entity, List<ChainLine> chains, String vectorSingleHop) {
    }

    public MultiHopQueryService(GraphIngestService ingest, RetrievalLab lab) {
        this.ingest = ingest;
        this.lab = lab;
    }

    /** 多跳查询:entity 起点沿关系边走 hops 跳,证据链逐跳列出(附每跳出处文档) */
    public MultiHopAnswer query(String entity, int hops, Set<String> relations, String originalQuestion) {
        KnowledgeGraph graph = ingest.graph();
        List<KnowledgeGraph.Chain> chains =
                graph.evidenceChains(entity, hops, relations, 50);     // LIMIT 50 在引擎内
        List<ChainLine> lines = chains.stream().map(c -> {
            StringBuilder sb = new StringBuilder(c.start());
            List<String> docs = new java.util.ArrayList<>();
            for (KnowledgeGraph.Edge e : c.hops()) {
                sb.append(" —[").append(e.relation())
                        .append(e.condition().isEmpty() ? "" : "·" + e.condition())
                        .append("]→ ").append(e.target());
                docs.add(e.sourceDoc());
            }
            return new ChainLine(sb.toString(), docs, c.hops().size());
        }).toList();
        return new MultiHopAnswer(entity, lines, vectorSingleHopContrast(originalQuestion, lines));
    }

    /** 向量单跳对照:同一问法走向量 top5,数一数证据链的出处文档被捞到几篇——"单跳答不全"眼见为实 */
    private String vectorSingleHopContrast(String question, List<ChainLine> lines) {
        Set<String> chainDocs = new java.util.LinkedHashSet<>();
        lines.forEach(l -> chainDocs.addAll(l.sourceDocs()));
        List<Document> top5 = lab.vectorTopK(question, 5);
        long hit = top5.stream().filter(d -> chainDocs.contains(d.getId())).count();
        return "向量单跳对照: 同一问法 top-5 只捞到链上出处 " + hit + "/" + chainDocs.size()
                + " 篇(" + chainDocs.stream().map(id -> top5.stream()
                        .anyMatch(d -> d.getId().equals(id)) ? id + "✓" : id + "✗")
                        .reduce((a, b) -> a + " " + b).orElse("") + ")——事实分散多篇,单跳捞不全";
    }
}
```

```java
// test/test15/kb/controller/GraphAdminController.java —— 整类替换:stub → 真(第二拍:query 接真,三口全真终态)
package test.test15.kb.controller;

import java.util.Set;                       // ★ 本步新增:query 的关系过滤参数要用(第一拍无此 import)
import java.util.StringJoiner;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import test.test15.kb.service.GraphIngestService;
import test.test15.kb.service.MultiHopQueryService;   // ★ 本步新增:多跳查询服务(证据链的产地)

/**
 * 图谱管理端点——终态:build/query/disambiguate 三口全真。
 * ★ 本步修改:注入 MultiHopQueryService 并把 query 从 stub 静态三链换成引擎实算——
 *   证据链逐跳真走、向量对照真算,输出形状与 stub 逐字一致(前端零改动);
 *   build/disambiguate 与第一拍(步骤 3)逐字相同,本拍不动。
 * 建图与 BFS 是进程内同步计算——fromCallable + boundedElastic 挪出 EventLoop。
 */
@RestController
@RequestMapping("/test15/graph")
public class GraphAdminController {

    private final GraphIngestService ingest;
    private final MultiHopQueryService multiHop;   // ★ 本步新增:多跳查询服务(替换 stub 静态三链)

    // ★ 本步修改:一参变两参(少注入 multiHop = 第一发 query 就 NPE)
    public GraphAdminController(GraphIngestService ingest, MultiHopQueryService multiHop) {
        this.ingest = ingest;
        this.multiHop = multiHop;
    }

    /** 建图:连打两遍看 MERGE 幂等(第二遍边数不变、重放计数增长);evictDoc 演示增量删除三步序 */
    @GetMapping("/build")
    public Mono<String> build(@RequestParam(required = false) String evictDoc) {
        return Mono.fromCallable(() -> {
            GraphIngestService.BuildReport r = ingest.build(evictDoc);
            StringJoiner out = new StringJoiner("\n");
            out.add("建图报告" + (evictDoc == null || evictDoc.isEmpty() ? "" : "(增量删除 " + evictDoc + ")") + ":");
            out.add("  抽取语料=" + r.docsExtracted() + " 篇 | 本轮新增边=" + r.edgesAdded()
                    + " | 图规模: " + r.edgeCount() + " 边 / " + r.nodeCount() + " 节点");
            out.add("  MERGE 重放命中=" + r.mergeReplays() + "(连打两遍:边数不变即幂等) | 低置信仲裁队列="
                    + r.arbitrationSize() + " 条(0.6<0.7 不建边)");
            if (!r.purgedOrphans().isEmpty()) {
                out.add("  清孤儿: " + String.join(",", r.purgedOrphans()) + "(删边后无连接的节点)");
            }
            return out.toString();
        }).subscribeOn(Schedulers.boundedElastic());
    }

    /** 多跳查询:证据链逐跳列条件与出处;同一问法附向量单跳对照(链上几篇被捞到) */
    @GetMapping("/query")
    public Mono<String> query(@RequestParam String entity,
                              @RequestParam(defaultValue = "3") int hops,
                              @RequestParam(required = false) String relations,
                              @RequestParam(required = false) String q) {
        // ★ 本步修改:stub 静态三链 → BFS 引擎实算(entity 真走子图/hops 真被硬闸钳制/relations 真过滤)
        return Mono.fromCallable(() -> {
            Set<String> relFilter = relations == null || relations.isEmpty()
                    ? Set.of() : Set.of(relations.split(","));
            MultiHopQueryService.MultiHopAnswer a =
                    multiHop.query(entity, hops, relFilter, q == null ? entity + "怎么办" : q);
            StringJoiner out = new StringJoiner("\n");
            out.add("多跳查询 起点=" + a.entity() + " 请求 hops=" + hops
                    + "(≤3 硬闸,实际按 " + Math.min(hops, 3) + " 跳执行):");
            int i = 1;
            for (MultiHopQueryService.ChainLine line : a.chains()) {
                out.add("  链" + i++ + " (" + line.hopCount() + " 跳): " + line.chain());
                out.add("       出处: " + String.join(" → ", line.sourceDocs()));
            }
            out.add("  " + a.vectorSingleHop());
            return out.toString();
        }).subscribeOn(Schedulers.boundedElastic());
    }

    /** 消歧三层演示:L1 规则合并 / L2 向量圈候选(0.92 线) / L3 上下文裁决 */
    @GetMapping("/disambiguate")
    public Mono<String> disambiguate() {
        return Mono.fromCallable(() -> {
            StringJoiner out = new StringJoiner("\n");
            out.add("消歧三层(规则→向量→LLM,并的权力只给最后一层):");
            for (GraphIngestService.DisambiguationRow row : ingest.disambiguate()) {
                out.add(("  %s | %s | %s | 证据=%.4f").formatted(row.pair(), row.layer(),
                        row.verdict(), row.evidence()));
            }
            return out.toString();
        }).subscribeOn(Schedulers.boundedElastic());
    }
}
```

（与第一拍对照，本拍变了三处：① 构造器一参变两参，注入 `MultiHopQueryService`；② `query` 从 stub 静态三链换成 BFS 引擎实算；③ import 区补 `Set` 与 `MultiHopQueryService` 两行。三口输出的**形状一个字没变**——这正是前端零改动的契约承诺；变的只有数字的来源：stub 拍 `entity=账单` 仍回退款三链、`hops` 只回显不钳制，本拍起同一发走账单自己的子图、hops=5 被 ≤3 硬闸钳回"实际按 3 跳执行"。）

**✅ 立即验证**（**stub 行为转真点**：步骤 1 里 query 恒回「退款」三链静态形态、hops 只回显——从本拍起证据链真走、硬闸真钳。多跳证据链 + 硬闸 + 单跳对照，两次冷启动逐字节一致）：

```bash
curl -G 'http://127.0.0.1:8082/test15/graph/query' --data-urlencode 'entity=退款' --data-urlencode 'hops=3' --data-urlencode 'q=退款超过 1000 元怎么办'
curl -G 'http://127.0.0.1:8082/test15/graph/query' --data-urlencode 'entity=退款' --data-urlencode 'hops=5' --data-urlencode 'q=退款超过 1000 元怎么办'
```

预期输出（链 3 是主角：**三跳贯通** `退款—[属于·金额超一千元]→高危操作—[需要]→人工审批—[触发·30 分钟未处理]→审批作废`，逐跳出处 9→11→17 三篇语料；**同一问法向量 top-5 只捞到链上出处 1/4**——S7 的根因眼见为实；hops=5 被 ≤3 硬闸钳回，两发结果一致——邻居 d^k 膨胀必须硬闸）：

```
多跳查询 起点=退款 请求 hops=3(≤3 硬闸,实际按 3 跳执行):
  链1 (1 跳): 退款 —[支持·7 天内]→ 无条件退款
       出处: cs-refund-5
  链2 (1 跳): 退款 —[限制·超过 7 天]→ 已用量折算
       出处: cs-refund-5
  链3 (3 跳): 退款 —[属于·金额超一千元]→ 高危操作 —[需要]→ 人工审批 —[触发·30 分钟未处理]→ 审批作废
       出处: cs-refund-9 → cs-refund-11 → cs-refund-17
  向量单跳对照: 同一问法 top-5 只捞到链上出处 1/4 篇(cs-refund-5✗ cs-refund-9✓ cs-refund-11✗ cs-refund-17✗)——事实分散多篇,单跳捞不全
```

**失败排查**：

| 症状 | 根因 | 处置 |
|---|---|---|
| 链3 缺了"审批作废"尾巴 | cs-refund-17 的边被低置信分流拦了（分流线写成了 ≤1.0） | 分流线 0.7 只拦 confidence 低于它的边；1.0 的高危链边必须建 |
| 查询跑出几十条链拿不到头 | hops 硬闸/LIMIT 没生效（直接裸 BFS） | `Math.min(hops, 3)` 与链数 50/预算 50 三道钳都在 `evidenceChains` 内部 |
| 链上有环绕不回来 | 防环 visited 没做（按节点全局去重会把分叉也剪掉） | 防环用**路径内** visited（`LinkedHashSet path`）——同环不绕二遍，分叉不误伤 |
| 向量对照显示 4/4 篇 | 对照用了 kb 真语料（6 篇整段，事实全在一篇里） | 对照必须走标定库语料（事实分散在 cs-refund-9/11/17 三篇）——这正是图谱价值的场景 |

**机制框·子图边界与质量门禁（15 夹 05 篇 §4/§8）**：**子图边界三件**——hops ≤3 硬闸（邻居按 d^k 膨胀，深度是最贵的维度）、关系类型过滤（词表内的边才展开）、LIMIT 50（展开节点双上限）——三道钳都在引擎内部，调用方绕不过。**质量六维**：抽取准确率（**金标季度抽检 100 条**）/消歧正确率/新鲜度/结构健康（**孤儿节点率 >5% = 抽取漏关系**——本工程清孤儿后 0%）/检索增益 A/B（**多跳 A/B 无增益不上线**——本迭代实测单跳 1/4 vs 图谱 4/4，增益成立）/治理回路（仲裁队列闭环）。教材场景里的两个确定性手法留认知锚：受益认定线（间接持股相乘 ≥50%，缺比例按 0）与标签传播（边权 count≥2 才计票/团伙成员 ≥3 且内部边 ≥ 成员数/轮次上限 6/最高票字典序破平）——它们的共性是**把"像不像"变成可复算的判据**，与本迭代的词表+分流线同一哲学。**多跳去重**：多条链可能收进同一篇文档，按 docId 用 LinkedHashSet 去重（04 篇 §10）。

**机制框·反模式五条（15 夹 05 篇 §11，逐条对照本工程）**：

| 反模式 | 本工程的防它之处 |
|------|------|
| 无本体建图 | 词表三件套前置（§16.3 机制框）：类型 5 类/关系 8 种/溯源三属性 |
| 消歧全自动 | 并的权力只给 L3（§16.5）；L2 只圈候选 |
| 只建图不评估 | 质量门禁 + 多跳 A/B（§16.7）：单跳 1/4 vs 图谱 4/4 |
| 全局当默认 | Local 先行：溢价只来自多跳；社区摘要只是认知锚 |
| 图谱与向量二选一 | 混合三路：向量找种子 → 图谱走关系 → 社区摘要答主题（§16 机制框） |

## 16.8 迭代 16 收尾六件套

**① 自检四问**：

1. 图谱的溢价从哪来？什么时候**不该**建图？（→ §16 开场：只来自多跳问题；单跳事实/纯语义匹配用迭代 15 的合流检索就够——不为多跳付钱就不为图谱付钱）
2. 0.6 置信的三元组为什么连图都没进？它去哪了？（→ §16.4：低置信分流线在建边之前，进仲裁队列等人裁——先拦再建，不是建了再删）
3. 增量删除为什么是三步序？次序反了会发生什么？（→ §16.6：先删边→MERGE 新版→清孤儿；次序反了留悬挂边——边指向已删节点，查询时炸或带偏）
4. 证据链和向量检索的答案有什么本质区别？（→ §16.7：证据链是**可逐跳核查的关系结构**（每跳带条件与出处），向量答案是"最像的几段文本"——链条后半截单跳永远缺席）

**② 键清单**：零新增键域（教学态图谱是进程内邻接表；生产形态 = 图数据库——**状态后端边界不变式**：工程管得着的才进 Redis，图谱存图库，收官对账无键可并）。

**③ 工程结构盘点**：kb 微服务 +5 类：stub 2（KnowledgeGraph/ExtractionStubChatModel）+ service 2（GraphIngestService/MultiHopQueryService）+ controller 1（GraphAdminController——经步骤 1 stub 立契约、步骤 3 第一拍整类替换接真 build/disambiguate、步骤 6 第二拍整类替换接真 query）。共 **94 类 + 启动类**（92 + 03/08 篇两个跨服务契约类）。00 篇 §0.4 地图核对：kb/service/GraphRagService(16) 实名拆分为入库（GraphIngestService）与查询（MultiHopQueryService）两类（离线管线与在线查询的职责边界），GraphAdminController 为地图外零件——**地图偏差（拆分+零件清单），收官对账并入**。

**④ 坐标系回报**：**数据面** = kb 微服务新增"图谱扩展路"（离线抽取建图 + 在线多跳查询），与迭代 15 的合流检索并列为第二条检索路径；**控制面** = 建图管理端点 + 质量门禁（孤儿率/多跳 A/B）+ 低置信仲裁队列（HITL 的图谱形态——迭代 8 的人工审批哲学在知识治理上的复用）；**状态后端** = 零键域变更（教学态邻接表在进程内）。

**⑤ 量化验收**（before/after，两次冷启动逐字节一致）：

| 指标 | before（单跳向量） | after（图谱路） | 变化 |
|------|------------------|-----------------|------|
| 多跳问题「退款超过 1000 元怎么办」 | 向量 top-5 捞到链上出处 **1/4** 篇（链条断） | **三跳证据链贯通**（退款→高危→人工审批→审批作废，逐跳出处 9→11→17） | S7 兑现 |
| 幂等性 | 无建图能力（无从谈起） | 连打两遍 **13→13 边不变**（重放命中 13）；删除演练 13→12、孤儿清零 | at-least-once 安全 |
| 治理闸 | 无 | 低置信 0.6 进仲裁未建边；hops=5 被 ≤3 硬闸钳回 | 词表+分流线+硬闸 |
| 门禁 | 无 | 多跳 A/B：单跳 1/4 vs 图谱 4/4 → **有增益，图谱保留** | 无增益不上线 |

**⑥ 痛点预告**：多跳链条串全了——但把证据链拼进上下文之后，**排序的病根**原样暴露：迭代 15 的换位实验已经演过（召回第 4 的正确文档排不进前三），bi-encoder 的排序有**结构性上限**（它只看"两段文本像不像"，没读过"查询和这篇文档放在一起是否合理"）。排序乱的答案先出来，精排要花的钱和降级要留的后路（00 篇 §0.5 台账 S8 正式立案）。迭代 17 上**重排序工程**（15 夹 07 篇）：两阶段精排 + 熔断三档 + nDCG 门禁——而且它直接消费本迭代前面埋的两处接口：迭代 15 的 `candidateK=finalTopK×4`（精排余量）与召放宽阈值（`thresholdAll` 两把刀各砍一次）。

---

