# 项目 08：Agent 供应链安全网关 — 10-SBOM与依赖治理（迭代八 / v9）

> **定位**：收官之后的第一轮深化——把供应链安全的镜头掉转，对准网关自己。软件物料清单（SBOM）的生成与消费、CVE 漏洞响应闸门（评估决策 + CI 拦截）、新依赖引入评审流水线、C 级沙箱工具的依赖快照与准入登记联动。网关管着别人的供应链，自己却答不出"当前构建里有哪些组件、什么版本、什么许可证"，是审计现场最讽刺的一幕。**本篇代码完整可手写**，全部落在 `demo.demo08.gateway.dependency/` 依赖治理域（09 篇终态 = 本篇读者落盘基线：v1-v8 全部十二个语义域与门面链均已就位，本篇对既有类的改动只有两处**增量**——`ToolRegistration` 追加 `sbomRef` 字段、`AdmissionService.goLive` 追加 SBOM 校验，其余 02-08 篇类零改动）。
>
> **本篇组织 = 步骤流**：5 个步骤，每步一小段代码（每块 ≤50 行，绿地整类与整方法替换块可超）+ `✅ 立即验证`（完整 curl + 预期输出原文 + 一行失败排查，内联本步）。**抄完一步、跑一步、看到效果，再进下一步**；评估闸门（步骤 1）、构建闸门（步骤 2）、依赖评审（步骤 3）、沙箱联动（步骤 4）互不提前。SBOM 概念与 CI 工具坐标是**构建期知识**（§3/§4），先看懂再动手。
>
> 「遇到阻塞？→ [教程 04-企业级架构主干/03-工具执行可观测与审计 §审计事件]、[教程 04-企业级架构主干/05-历史记录持久化与合规 §合规留存]、[附录 07-架构决策方法论/00-ADR架构决策记录]」

---

## 1. 四问

| 问 | 答 |
|----|----|
| **新增了什么需求** | ① 监管与客户审计要求交付物附带 SBOM ② CVE 响应流水线：网关自身传递依赖爆出高危漏洞时，要有"监控 → 影响评估 → 升级/缓解"的闸门与 SLA ③ 新依赖引入评审：杜绝"随手加个包" ④ C 级沙箱工具的依赖快照与准入登记联动 |
| **影响了哪些模块** | 新增 `gateway/dependency/` 依赖治理域两件（`VulnerabilityGate` 漏洞响应闸门、`DependencyReview` 依赖准入评审）与 `controller/DependencyController` 演练/流水线端点；既有类两处增量：`admission/ToolRegistration` 追加 `sbomRef` 字段（附兼容构造器，02 篇既有调用逐字不变）、`service/AdmissionService.goLive` 追加 SBOM 校验；CI 流水线（SBOM 生成与扫描两道工序，pom 插件片段标注「需在 pom.xml 中添加」） |
| **架构如何演进** | 工具供应链网关 → 完整供应链治理：被治理的"链"从 Agent↔工具这一跳，扩展到网关自身的构建产物与依赖树——**治理者先被治理** |
| **上一版痛点是什么** | ① v1-v8 注意力全在工具侧，网关自己的依赖树从未盘点 ② 一次传递依赖 CVE 曝出后，安全团队花了三天才确认"是否可达、是否在用" ③ 新依赖引入无流程，pom 里已堆着 11 个没人评审过的间接依赖 ④ 沙箱里的 C 级工具带进来什么依赖，网关完全不知道 |

### 1.1 本节核对（四问）

| # | 核对项 | 判据 |
|---|------|------|
| 1 | 四问与正文章节一一对应 | 需求①②③④分别落到 §4（SBOM 概念与 CI）、步骤 1/2（评估与构建闸门）、步骤 3（依赖评审）、步骤 4（沙箱联动） |
| 2 | 痛点可直接在正文找到证据 | v1-v8 无依赖盘点 ↔ §2 事件一；"三天确认可达性" ↔ §2 事件二时间线 |
| 3 | "治理者先被治理"表述有落点 | §2 两个事件构成动因；步骤 1-4 的依赖治理域是承载 |

## 2. 为什么收官之后还有迭代八

v8 收官三个月后，两件事把项目拉回演进轨道：

**事件一：审计现场。** 集团安全审计要求每个对外交付系统出示 SBOM。网关团队现场用 IDE 手工导出了一份依赖树，被审计员反问三个问题，全部答不上来：这份清单的**生成时间与构建版本**能对上吗？**传递依赖**（依赖的依赖）完整吗？发现 CVE 后你们**多快能定位影响面**？

**事件二：CVE 复盘。** 某周日凌晨，一个广泛使用的 JSON 处理库爆出 RCE 级 CVE（同类事件可参照 [CVE-2020-36518 时代 jackson-databind 系列披露](https://nvd.nist.gov/vuln) 的传播模式：先有 PoC，后有大规模扫描）。值班同学的动作链是：被电话叫醒 → 翻 pom 确认有没有直接依赖（没有）→ 翻 `mvn dependency:tree` 输出确认传递依赖（有，第 4 层）→ 翻代码确认是否走了受影响代码路径（看不懂）→ 升级。全程 6 小时，其中 5 小时在"搞清楚自己用了什么"。

**结论**：这两个事件的共同根因是**网关自身缺乏物料清单与依赖治理能力**。供应链安全的完整闭环是双向的——既要治理 Agent↔工具这一跳（v1-v8 已建），也要治理"网关这个软件本身的供应链"（本迭代补齐）。

```mermaid
timeline
    title 一次 CVE 事件的响应时间线（治理前）
    00:00 值班电话 : NVD 推送 RCE 级 CVE
    00:40 定位直接依赖 : pom 无直接引用
    01:30 定位传递依赖 : 第 4 层传递引入
    03:00 可达性分析 : 人工读依赖源码
    05:00 升级与回归 : 锁版本 + 全量回归
    06:00 关闭 : 其中 5 小时花在"搞清楚自己用了什么"
```

### 2.1 本节核对（迭代八动因）

| # | 核对项 | 判据 |
|---|------|------|
| 1 | 两个事件都指向同一个根因 | 都归因于"网关自身缺乏物料清单与依赖治理"，非工具侧 |
| 2 | 时间线数据与正文一致 | 时间线"6 小时/5 小时盘点"与 §1 痛点②"三天确认可达性"叙事一致（均指向治理前） |
| 3 | 动因引出本迭代能力 | §2 结论的"物料清单+依赖治理"由 §4-SBOM / 步骤 1/2-闸门 / 步骤 3-评审 / 步骤 4-沙箱联动承接 |

## 3. SBOM：是什么、什么格式

### 3.1 定义与最小元素

SBOM（Software Bill of Materials，软件物料清单）是构建产物中**全部组件的机器可读清单**——相当于食品的配料表。美国 NTIA 定义了最小元素集（[NTIA Minimum Elements](https://www.ntia.gov/report/2021/minimum-elements-software-bill-of-materials-sbom)）：**组件名、版本、唯一标识、供应者、依赖关系**。欧盟《网络弹性法案》（[EU CRA](https://digital-strategy.ec.europa.eu/en/policies/cyber-resilience-act)）把 SBOM 列为带数字元素产品的合规义务——2026 年起对进入欧盟市场的软件逐步生效，这是本项目迭代八最直接的外部驱动。

### 3.2 两种主流格式

| 维度 | SPDX | CycloneDX |
|------|------|-----------|
| 出身 | Linux 基金会，许可证合规起家 | OWASP，安全与应用风险分析起家 |
| 覆盖物 | 软件包、许可证、版权、文件级信息 | 组件、服务、漏洞（内嵌 VEX）、**AI/ML 模型与数据集扩展** |
| 机器可读性 | 好（tag-value / JSON / YAML） | 更好（JSON 体积更小、schema 更贴安全工具链） |
| 漏洞关联 | 需外部工具关联 | 原生 VEX（漏洞可利用性交换）声明 |
| 生态 | 许可证扫描、合规审计 | 漏洞扫描、依赖分析、AI 供应链（`ml-bom`） |

**选型**（ADR-332，13 篇总账补录项）：网关场景以**漏洞响应与安全分析**为主，且 CycloneDX 有 AI/ML 扩展（为迭代十"模型与数据集物料清单"预留），**主线用 CycloneDX，合规交付时用工具转换为 SPDX**——两者互转是成熟工具链的标配能力。

### 3.3 本节核对（SBOM 定义与格式选型）

| # | 核对项 | 判据 |
|---|------|------|
| 1 | 最小元素集与 NTIA 定义一致 | §3.1 列出组件名/版本/唯一标识/供应者/依赖关系 |
| 2 | 选型理由与场景匹配 | ADR-332 以"漏洞响应为主"+ AI/ML 扩展 → CycloneDX 主、SPDX 交付互转 |
| 3 | 合规驱动事实准确 | EU CRA 与 NTIA Minimum Elements 均标注外部链接，驱动结论可溯源 |

## 4. 生成与集成：CI 工具坐标与响应流程（动手前先看懂）

> 本节工具均为**第三方独立工具**（非 Spring AI SDK 元素），坐标与用法以下列真实信息为准，标注「需在 CI / pom.xml 中另行配置」，不随网关运行时部署。运行时代码从步骤 1 才开始；本节是构建期概念与流程图。

### 4.1 生成与扫描侧工具

| 环节 | 工具 | 坐标 / 获取 | 用法 |
|------|------|------------|------|
| 生成 | **CycloneDX Maven 插件** | `org.cyclonedx:cyclonedx-maven-plugin`（[官方仓库](https://github.com/CycloneDX/cyclonedx-maven-plugin)） | 绑定 `package` 阶段，从 Maven 依赖图直接产出 BOM（含传递依赖）——pom 片段在步骤 2 给出 |
| 生成（补源） | **Anchore syft** | [github.com/anchore/syft](https://github.com/anchore/syft)（CLI） | 扫描构建产物或镜像：`syft <dir-or-image> -o cyclonedx-json > sbom.cdx.json`，补齐镜像基础层系统库 |
| 扫描 | **OWASP Dependency-Check** | `org.owasp:dependency-check-maven`（[官方仓库](https://github.com/jeremylong/DependencyCheck)） | 拿依赖坐标比对 NVD，产出报告，可在 CI 设 CVSS 阈值闸门 |
| 扫描（补源） | **OSV-Scanner** | [github.com/google/osv-scanner](https://github.com/google/osv-scanner)（CLI） | 直接吃 SBOM 文件做漏洞匹配，数据源 [osv.dev](https://osv.dev/) |

> 漏洞数据源以 [NVD](https://nvd.nist.gov/) 与 [OSV](https://osv.dev/) 为主、[GitHub Advisory Database](https://github.com/advisories) 为补充；三者对同一 CVE 的收录时差通常在 24-72 小时，监控管道要**多源合并去重**。

### 4.2 CI 流水线与消费链路

```mermaid
flowchart LR
    subgraph CI["CI 流水线（每次构建）"]
        B["mvn package"] --> G["cyclonedx-maven-plugin<br/>产出 BOM"]
        G --> S1["syft 扫描产物<br/>（镜像层组件补全）"]
        S1 --> MERGE{"两份清单合并<br/>有差集?"}
        MERGE -->|"是"| FAIL["构建失败<br/>（未知组件禁止入库）"]
        MERGE -->|"否"| SCAN["Dependency-Check<br/>+ osv-scanner 扫描"]
    end
    SCAN --> V{"CVSS ≥ 7.0<br/>且可达?"}
    V -->|"是"| GATE["build-gate 闸门拦截<br/>进入响应流程（步骤 2）"]
    V -->|"否"| REG["SBOM 归档<br/>（版本号 ↔ BOM 一一对应）"]
    REG --> ADM["网关登记库<br/>（与工具准入联动，步骤 4）"]

    style GATE fill:#ffcdd2
    style REG fill:#c8e6c9
```

**关键设计**：两份清单（Maven 依赖图 vs 产物扫描）**合并校验**——Maven 图看不见构建产物里混入的清单外 jar，产物扫描看不见 provided scope 的约定。差集非空即失败，防止"SBOM 很全但产物里混了清单外组件"。

### 4.3 漏洞响应流程状态机

```mermaid
stateDiagram-v2
    [*] --> Detected: CVE 推送(NVD/OSV/GH 多源)
    Detected --> Triaging: 匹配 SBOM(组件+版本)
    Triaging --> NotAffected: 版本不匹配/不在依赖树
    NotAffected --> [*]
    Triaging --> Assessing: 命中依赖树
    Assessing --> NotAffected: 可达性分析=不可达
    Assessing --> Mitigating: 可达且高危
    Assessing --> Scheduled: 可达但低危
    Mitigating --> Verifying: 升级/锁版本/虚拟补丁
    Scheduled --> Mitigating: 评级上调(在野利用)
    Verifying --> Closed: 回归+复盘(规则反哺筛查库)
    Mitigating --> Escalated: 无法升级(依赖断裂)
    Escalated --> Closed: 豁免登记(补偿措施+到期复审)
    Closed --> [*]
```

**影响评估：可达性优先于存在性**（对应状态机 `Assessing`）。依赖树里"存在"某漏洞组件 ≠ "受影响"。评估三步：①**路径扫描**——受影响的类/方法是否在我们的编译产物里（`jar tf` + 类名比对，与铁律 0 的 javap 实证是同一套基本功）；②**调用图分析**——业务代码是否调用了受影响入口（无调用 = 不可达）；③**配置检查**——受影响功能是否被配置激活（很多反序列化 CVE 只在开了特定 feature 时可达）。

**响应 SLA**（ADR-324：可达性 × CVSS × 在野利用三维定级，不按"存在性"一票升级——否则每周数十条告警会让团队静音告警，真正危险的反而被淹没）：

| 级别 | 判定（CVSS × 可达性 × 在野利用） | SLA |
|------|--------------------------------|-----|
| P0 | CVSS ≥ 9.0 且可达，或任意"在野利用"且可达 | 24 小时内缓解，72 小时内根治 |
| P1 | CVSS 7.0-8.9 且可达 | 7 天内升级或缓解 |
| P2 | CVSS 4.0-6.9 且可达 | 下个迭代窗口 |
| P3 | 不可达 / 仅存在 | 登记观察，豁免登记需补偿措施 |

### 4.4 本节核对（CI 概念与响应流程）

| # | 核对项 | 判据 |
|---|------|------|
| 1 | CI 图中闸门与归档两条出边都有承接 | 闸门→步骤 2 的 build-gate 端点；归档→步骤 4 的准入联动 |
| 2 | 状态机与 SLA 表同构 | 状态机 Mitigating/Scheduled/NotAffected 三分支 ↔ SLA P0/P1-P2/P3 三档 |
| 3 | 可达性三步法可操作 | `jar tf`/调用图/配置检查均给出具体动作，非口号 |

## 5. 步骤流（先看地图，再抄代码）

**先答三问（依赖治理域总起）**：①为什么放 `dependency/` 而不是塞进既有域？——漏洞响应与依赖评审的语义主域是"网关自身的依赖"，与工具准入（admission）、行为（behavior）都是独立的变更轴；02 篇准入域管的是"别人的工具"，本域管"自己的依赖"，混住会让两套状态机互相污染。②为什么本域对既有类的改动只有两处？——SBOM 生成/扫描是 CI 构建期能力（§4），运行时网关只承担三件事：评估决策（VulnerabilityGate）、构建放行判定（build-gate）、依赖准入评审（DependencyReview）；唯一需要网关"记住"的联动点是 C 级工具的 SBOM 快照引用——落在登记实体 `ToolRegistration` 上（增量字段），并在 `goLive` 上线闸门校验（增量分支）。③为什么留痕走 `DEPENDENCY|` 结构化日志而不是 01 篇台账？——02 篇立的口径：`AuditEvent` 的语义是"一次工具调用"，CVE 评估与依赖评审不是调用，混写会让 v7 取证回放分不清两类事件（与 `ADMISSION|` 同款纪律）。

本篇结束时你将新增/改动的文件（**代码按步骤逐步出现，不要提前抄**；树上每个文件都在正文真实出现）：

```
demo.demo08/
└── gateway/
    ├── dependency/                        # ★ v9 新增：第二层·依赖治理域——网关自身供应链的评估与准入
    │   ├── VulnerabilityGate.java         # 步骤 1：漏洞响应闸门（评估决策纯函数，四档处置）
    │   └── DependencyReview.java          # 步骤 3：依赖准入评审（六态状态机，与 v2 准入同构）
    ├── controller/
    │   └── DependencyController.java      # 步骤 1：CVE 评估演练端点 → 步骤 2 增量 build-gate
    │                                      #   → 步骤 3 增量依赖评审流水线端点
    ├── admission/
    │   └── ToolRegistration.java          # 02 篇既有 → 步骤 4 增量：追加 sbomRef 字段（附兼容构造器）
    └── service/
        └── AdmissionService.java          # 02 篇既有 → 步骤 4 增量：goLive 追加 SBOM 校验分支
```

> 落位判定（双层规则）：`VulnerabilityGate`/`DependencyReview` 均非固定后缀角色类，按语义主域聚合同落 `dependency/`（目录内禁携固定后缀词——旧稿 `DependencyReviewService` 的 Service 是第一层词，聚合目录不允许，**正名为 `DependencyReview`**）；`DependencyController` 按第一层固定后缀落 `controller/`；载荷 record（`CveFinding`/`Disposition`/`DependencyRequest`/`ScoreCard`）全部嵌套进唯一生产者类体，不设顶层文件。

**前置条件**：01-08 篇已完成，应用以 profile `demo08` 启动（端口 8081）；02 篇的 `weather-query` 已走完准入流水线（或按 02 篇重新走一遍）。

---

### 步骤 1：漏洞响应闸门——把 SLA 表编码为可审计的决策对象

**为什么**（三问）：①`VulnerabilityGate` 是干什么的？——把 §4.3 状态机的"评估→处置"编码为一个**纯函数**：输入一条 CVE 对一个组件的发现（`CveFinding`），输出一条处置决策（`Disposition`：动作 + 优先级 + SLA + 豁免补偿）。②为什么此刻需要？——§2 事件二里 5 小时耗在"搞清楚怎么办"，根因是分级逻辑活在人脑子里：值班同学每次都要重新推理"在野利用怎么看、不可达能不能豁免"；纯函数让同一次评估在任何时间重放得到同一结论——**可审计的第一要义是可复现**。③为什么这么写？——三个分支顺序有讲究：不在树（观察）→ 在野利用且可达（无条件下 P0 拦构建，CVSS 写多少都拦——在野利用意味着攻击者已经在用，等不起评分机构改分）→ 常规"可达性 × CVSS"分级；豁免（在树不可达）**必须带补偿措施与到期日**——不可无限豁免，否则豁免通道会退化成后门。落位：`dependency/` 语义域（见 §5 落位判定）；`CveFinding`/`Disposition` 嵌套进唯一生产者类体。

`demo/demo08/gateway/dependency/VulnerabilityGate.java`（绿地类，整体免标；决策纯函数——无状态、无注入、同输入同输出）：

```java
package demo.demo08.gateway.dependency;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * 漏洞响应闸门（v9）：把 §4.3 状态机的"评估→处置"编码为可审计的决策对象。
 * 纯函数：无状态、同输入同输出——同一 CVE 的评估结论可随时重放（审计要求）。
 */
public class VulnerabilityGate {

    /** 一条 CVE 对一个构建组件的影响评估输入。嵌套 record：唯一生产者是本类。 */
    public record CveFinding(
            String cveId,
            String component,            // group:artifact
            String installedVersion,
            double cvss,
            boolean exploitedInTheWild,  // 在野利用情报（多源监控合并后的结论）
            Reachability reachability
    ) {}

    /** 可达性三档（ADR-324：可达性优先于存在性）。 */
    public enum Reachability { NOT_IN_TREE, IN_TREE_UNREACHABLE, REACHABLE }

    /** 处置决策：闸门的输出，直接驱动 SLA 与 CI 闸门。 */
    public record Disposition(
            String cveId,
            Action action,
            Priority priority,
            Duration sla,
            Optional<String> compensatingControl,   // 豁免时的补偿措施（豁免必填）
            Optional<Instant> exemptionExpiry       // 豁免到期（强制复审）
    ) {}

    public enum Action { BLOCK_BUILD, UPGRADE_NOW, SCHEDULE_UPGRADE, EXEMPT_WITH_CONTROL, OBSERVE }
    public enum Priority { P0, P1, P2, P3 }

    public Disposition assess(CveFinding f) {
        // ① 不在依赖树：观察即可（存在性告警不升级——ADR-324）
        if (f.reachability() == Reachability.NOT_IN_TREE) {
            return new Disposition(f.cveId(), Action.OBSERVE, Priority.P3,
                    Duration.ofDays(30), Optional.empty(), Optional.empty());
        }
        // ② 在野利用且可达：无条件下 P0、拦构建——不管 CVSS 写多少
        if (f.exploitedInTheWild() && f.reachability() == Reachability.REACHABLE) {
            return new Disposition(f.cveId(), Action.BLOCK_BUILD, Priority.P0,
                    Duration.ofHours(24), Optional.empty(), Optional.empty());
        }
        // ③ 常规分级：可达性 × CVSS（§4.3 SLA 表的代码化）
        if (f.reachability() == Reachability.REACHABLE) {
            if (f.cvss() >= 9.0) {
                return new Disposition(f.cveId(), Action.UPGRADE_NOW, Priority.P0,
                        Duration.ofHours(72), Optional.empty(), Optional.empty());
            }
            if (f.cvss() >= 7.0) {
                return new Disposition(f.cveId(), Action.UPGRADE_NOW, Priority.P1,
                        Duration.ofDays(7), Optional.empty(), Optional.empty());
            }
            return new Disposition(f.cveId(), Action.SCHEDULE_UPGRADE, Priority.P2,
                    Duration.ofDays(14), Optional.empty(), Optional.empty());
        }
        // ④ 在树不可达：豁免要有补偿措施与到期日（不可无限豁免）
        return new Disposition(f.cveId(), Action.EXEMPT_WITH_CONTROL, Priority.P3,
                Duration.ofDays(90),
                Optional.of("egress 白名单已限制出网 + 升级窗口已排期"),
                Optional.of(Instant.now().plus(Duration.ofDays(90))));
    }

    /** CI 闸门规则：构建可否放行（存在 BLOCK_BUILD 即拦截）。 */
    public boolean allowBuild(List<Disposition> dispositions) {
        return dispositions.stream()
                .noneMatch(d -> d.action() == Action.BLOCK_BUILD);
    }
}
```

`demo/demo08/gateway/controller/DependencyController.java`（步骤 1 骨架：只含 CVE 评估演练端点；构建闸门与评审流水线在步骤 2/3 逐个长出，本骨架不预写。绿地类，整体免标）：

```java
package demo.demo08.gateway.controller;

import demo.demo08.gateway.dependency.VulnerabilityGate;

import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 依赖治理端点：CVE 评估 / 构建闸门 / 依赖评审的演练与流水线入口（v9）。 */
@RestController
@RequestMapping("/demo08/dependency")
public class DependencyController {

    private final VulnerabilityGate gate = new VulnerabilityGate();

    /** CVE 评估演练：一条 Finding 进、一条 Disposition 出（§4.3 SLA 表的接口出口）。 */
    @PostMapping("/cve-assess")
    public VulnerabilityGate.Disposition assess(@RequestBody VulnerabilityGate.CveFinding finding) {
        return gate.assess(finding);
    }
}
```

**✅ 立即验证**（重启应用装载新类；四档判定逐一对表 §4.3 SLA）：

```bash
# ① 不在依赖树 → OBSERVE / P3 / 30 天
curl -s -X POST http://localhost:8081/demo08/dependency/cve-assess \
  -H "Content-Type: application/json" \
  -d '{"cveId":"CVE-2026-0001","component":"com.example:lib","installedVersion":"1.0","cvss":9.5,"exploitedInTheWild":false,"reachability":"NOT_IN_TREE"}'
# 预期输出：
# {"cveId":"CVE-2026-0001","action":"OBSERVE","priority":"P3","sla":2592000.000000000,"compensatingControl":null,"exemptionExpiry":null}

# ② 在野利用且可达 → BLOCK_BUILD / P0 / 24 小时（CVSS 写 0 也拦）
curl -s -X POST http://localhost:8081/demo08/dependency/cve-assess \
  -H "Content-Type: application/json" \
  -d '{"cveId":"CVE-2026-0002","component":"com.example:lib","installedVersion":"1.0","cvss":0.0,"exploitedInTheWild":true,"reachability":"REACHABLE"}'
# 预期输出（action=BLOCK_BUILD、priority=P0、sla=86400000000000ns 级时间量）：
# {"cveId":"CVE-2026-0002","action":"BLOCK_BUILD","priority":"P0","sla":PT24H,"compensatingControl":null,"exemptionExpiry":null}

# ③ 可达 CVSS 8.0（非在野）→ UPGRADE_NOW / P1 / 7 天
curl -s -X POST http://localhost:8081/demo08/dependency/cve-assess \
  -H "Content-Type: application/json" \
  -d '{"cveId":"CVE-2026-0003","component":"com.example:lib","installedVersion":"1.0","cvss":8.0,"exploitedInTheWild":false,"reachability":"REACHABLE"}'
# 预期输出：{"cveId":"CVE-2026-0003","action":"UPGRADE_NOW","priority":"P1",...}

# ④ 在树不可达 → EXEMPT_WITH_CONTROL / P3 / 90 天，带补偿措施与到期复审
curl -s -X POST http://localhost:8081/demo08/dependency/cve-assess \
  -H "Content-Type: application/json" \
  -d '{"cveId":"CVE-2026-0004","component":"com.example:lib","installedVersion":"1.0","cvss":9.9,"exploitedInTheWild":false,"reachability":"IN_TREE_UNREACHABLE"}'
# 预期输出（cvss 9.9 也只豁免——可达性优先于存在性）：
# {"cveId":"CVE-2026-0004","action":"EXEMPT_WITH_CONTROL","priority":"P3","sla":"PT2160H","compensatingControl":"egress 白名单已限制出网 + 升级窗口已排期","exemptionExpiry":"2026-12-10T…"}
```

#### 失败排查

404 → `DependencyController` 没被扫到（启动类是否在 `demo.demo08` 包根）；② 返回 UPGRADE_NOW → `exploitedInTheWild` 与 `REACHABLE` 没同时成立（分支②先于 CVSS 判断）；④ 无 `compensatingControl` → 豁免分支的 `Optional.of(...)` 漏写（无补偿不允许豁免）。

---

### 步骤 2：构建闸门接线 + SBOM 生成（CI 的运行时出口）

**为什么**（三问）：①`allowBuild` 已经是闸门规则，为什么还要一个 HTTP 端点？——§4.2 的 CI 流水线跑在构建机上，网关学习态没有 CI；把闸门判定暴露成 `/build-gate` 端点后，**CI 未来的调用形态就是一次 HTTP POST**（扫出的 findings 列表进、放行结论出）——学习态用 curl 演练的就是生产态 CI 的真实调用，与 02 篇"学习态自环 = 生产态拆分形态"同一思想。②pom 插件为什么此刻给？——SBOM 生成本身是构建期动作（§4），运行时代码不消费 BOM 文件；但"SBOM 与构建版本一一对应"的验收项要求你现在就把它接进 `package` 阶段——这是本篇唯一的构建侧改动，且按硬性规则标注「需在 pom.xml 中添加」而不实际改仓。③为什么闸门判定在网关侧而不是 CI 脚本里？——分级规则（步骤 1 的 `assess`）是安全治理知识，收口在网关一处；CI 脚本只做"调端点、看结论"，规则升级时构建脚本零改动。

`demo/demo08/gateway/controller/DependencyController.java` **整类替换为**（新增 `build-gate` 端点：findings 列表进、逐条评估 + 总放行结论出；既有 `cve-assess` 端点与 `gate` 字段逐字保留）：

```java
package demo.demo08.gateway.controller;

import java.util.List;

import demo.demo08.gateway.dependency.VulnerabilityGate;
import demo.demo08.gateway.dependency.VulnerabilityGate.CveFinding;     // ★ 本步新增：请求载荷是闸门的嵌套 record（跨子包 import 写全外层类名）
import demo.demo08.gateway.dependency.VulnerabilityGate.Disposition;    // ★ 本步新增：评估结果类型

import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 依赖治理端点：CVE 评估 / 构建闸门 / 依赖评审的演练与流水线入口（v9）。 */
@RestController
@RequestMapping("/demo08/dependency")
public class DependencyController {

    private final VulnerabilityGate gate = new VulnerabilityGate();

    /** CVE 评估演练：一条 Finding 进、一条 Disposition 出（§4.3 SLA 表的接口出口）。 */
    @PostMapping("/cve-assess")
    public Disposition assess(@RequestBody CveFinding finding) {   // ★ 本步修改：原为全限定嵌套类型 VulnerabilityGate.Disposition/CveFinding——import 后短名等价替换
        return gate.assess(finding);
    }

    /** ★ 本步新增：构建闸门——CI 把扫描 findings 整表 POST 上来，网关逐条评估并给总放行结论。
     *  生产态 CI 的真实调用形态 = 本端点的一次 HTTP POST（学习态 curl 演练即生产调用）。 */
    @PostMapping("/build-gate")
    public BuildGateVerdict buildGate(@RequestBody List<CveFinding> findings) {
        List<Disposition> dispositions = findings.stream().map(gate::assess).toList();
        boolean allow = gate.allowBuild(dispositions);
        System.out.println("DEPENDENCY| build-gate findings=" + dispositions.size()
                + " allow=" + allow
                + " blocked=" + dispositions.stream()
                        .filter(d -> d.action() == VulnerabilityGate.Action.BLOCK_BUILD)
                        .map(Disposition::cveId).toList());
        return new BuildGateVerdict(allow, dispositions);
    }

    /** ★ 本步新增：闸门结论载荷（嵌套 record：唯一生产者是本端点）。 */
    public record BuildGateVerdict(boolean allow, List<Disposition> dispositions) {}
}
```

CI 生成侧接线（**需在 pom.xml 的 `<build><plugins>` 中添加——本篇只给片段，学习态仓库 pom 不改**；坐标真实）：

```xml
<!-- 需在 pom.xml 中添加（v9；绑定 package 阶段，mvn package 自动产出 BOM） -->
<plugin>
    <groupId>org.cyclonedx</groupId>
    <artifactId>cyclonedx-maven-plugin</artifactId>
    <version>2.8.0</version>
    <executions>
        <execution>
            <phase>package</phase>
            <goals><goal>makeAggregateBom</goal></goals>
        </execution>
    </executions>
    <configuration>
        <schemaVersion>1.5</schemaVersion>
        <includeCompileScope>true</includeCompileScope>
        <includeRuntimeScope>true</includeRuntimeScope>
    </configuration>
</plugin>
```

**✅ 立即验证**：

```bash
# ① 闸门拦截：一条在野利用可达（BLOCK_BUILD）+ 一条不在树（OBSERVE）混检
curl -s -X POST http://localhost:8081/demo08/dependency/build-gate \
  -H "Content-Type: application/json" \
  -d '[{"cveId":"CVE-2026-0002","component":"com.example:lib","installedVersion":"1.0","cvss":0.0,"exploitedInTheWild":true,"reachability":"REACHABLE"},{"cveId":"CVE-2026-0001","component":"com.example:other","installedVersion":"2.0","cvss":9.5,"exploitedInTheWild":false,"reachability":"NOT_IN_TREE"}]'
# 预期输出（allow=false，混检里的安全项不稀释拦截结论）：
# {"allow":false,"dispositions":[{"cveId":"CVE-2026-0002","action":"BLOCK_BUILD","priority":"P0",...},{"cveId":"CVE-2026-0001","action":"OBSERVE","priority":"P3",...}]}

# ② 全安全项 → 放行
curl -s -X POST http://localhost:8081/demo08/dependency/build-gate \
  -H "Content-Type: application/json" \
  -d '[{"cveId":"CVE-2026-0001","component":"com.example:other","installedVersion":"2.0","cvss":9.5,"exploitedInTheWild":false,"reachability":"NOT_IN_TREE"}]'
# 预期输出：{"allow":true,...}

# ③ grep 出口：闸门留痕（DEPENDENCY| 结构化行，不进 01 篇工具调用台账）
#   应用日志出现：DEPENDENCY| build-gate findings=2 allow=false blocked=[CVE-2026-0002]

# ④ SBOM 生成（按上文片段把插件加进本地 pom 后）：
mvn package
ls target/bom.json && mvn dependency:tree | head -20
# 预期：target/bom.json 存在（CycloneDX 1.5，含直接与传递依赖）；dependency:tree 里任抽一条传递依赖能在 bom.json 中找到
```

#### 失败排查

① allow=true → `allowBuild` 的 `noneMatch` 语义写反或 BLOCK_BUILD 分支没命中（回步骤 1 验证②）；③ 无 DEPENDENCY 行 → `build-gate` 的打印语句没进替换块（日志是三出口之一，不是可选项）；④ 无 bom.json → 插件 `<executions>` 的 phase 未绑定 package，或插件没进 `<build><plugins>`。

---

### 步骤 3：依赖准入评审——与工具准入同构的六态流水线

**为什么**（三问）：①`DependencyReview` 是干什么的？——新依赖引入的评审流水线：申请（gav + 用途 + "为什么不用现有的"）→ 评分卡自动筛查（红旗一票否决）→ 人工评审 → 90 天试用期 → 到期复审（无人用就移除）。②为什么此刻需要？——工具要准入（02 篇），依赖同样要准入：pom 里"随手加个包"和"随手接个工具"是同一种风险，只是对象更小；两套流程同构（Submitted→Screen→Review）让治理心智复用（ADR-325）——依赖就是"更小的工具"。③为什么这么写？——申请里强制带 `alternativeAnalysis`（为什么不用现有依赖）字段：它把流程图里"已有同能力依赖?"这道判断**变成申请人必须回答的问题**，而不是评审员事后追问；状态机用 record 换实例（与 02 篇 `ToolRegistration` 的 `withStatus` 同款，无 setter 并发安全）；每次状态推进打 `DEPENDENCY|` 日志行留痕。落位：`dependency/`（旧稿名 `DependencyReviewService` 的 Service 后缀是第一层固定后缀词，聚合目录禁带——正名为 `DependencyReview`，判据同 07 篇 `IncidentResponseService` 的目录归属校验）；载荷 record 嵌套类体。

`demo/demo08/gateway/dependency/DependencyReview.java`（绿地类，整体免标；六态状态机：SUBMITTED → SCORED → PROBATION → APPROVED，任一环节可 REJECTED / RETIRED）：

```java
package demo.demo08.gateway.dependency;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 依赖准入评审（v9）——与 v2 AdmissionService 同构的准入流水线，管的是网关自己的依赖（ADR-325）。
 * 六态：SUBMITTED → SCORED → PROBATION(90 天试用) → APPROVED；红旗/复审淘汰 → REJECTED / RETIRED。
 */
@Component
public class DependencyReview {

    private static final Logger log = LoggerFactory.getLogger(DependencyReview.class);

    /** 一次依赖引入申请。嵌套 record：唯一生产者是本类。 */
    public record DependencyRequest(
            String gav,                 // group:artifact:version
            String purpose,             // 用途（评审的核心问题：拿它干什么）
            String alternativeAnalysis, // 为什么不用现有依赖（流程强制回答）
            Status status,
            ScoreCard score,
            Instant submittedAt
    ) {}

    public enum Status { SUBMITTED, SCORED, APPROVED, REJECTED, PROBATION, RETIRED }

    /** 评分卡（自动筛查产出，红旗项单独携带）。 */
    public record ScoreCard(double total, List<RedFlag> redFlags) {

        public enum RedFlag {
            STALE_12_MONTHS, RCE_UNFIXED, TRANSITIVE_EXPLOSION,
            CONTAGIOUS_LICENSE, NON_CENTRAL_REPO
        }

        public boolean hasRedFlag() { return !redFlags.isEmpty(); }
    }

    private final Map<String, DependencyRequest> requests = new ConcurrentHashMap<>();

    /** 提交申请：alternativeAnalysis 为空直接拒——"为什么不用现有的"不允许免答。 */
    public DependencyRequest submit(String gav, String purpose, String alternativeAnalysis) {
        if (alternativeAnalysis == null || alternativeAnalysis.isBlank()) {
            throw new IllegalArgumentException("alternativeAnalysis 必填（已有同能力依赖时优先复用）");
        }
        DependencyRequest saved = new DependencyRequest(gav, purpose, alternativeAnalysis,
                Status.SUBMITTED, null, Instant.now());
        requests.put(gav, saved);
        log.info("DEPENDENCY| submit gav={} status=SUBMITTED", gav);
        return saved;
    }

    /** 自动筛查：外部评分数据 → 评分卡；红旗一票否决（§6.1 评分卡的红旗列）。 */
    public DependencyRequest score(String gav, ScoreCard card) {
        DependencyRequest req = mustFind(gav);
        Status next = card.hasRedFlag() ? Status.REJECTED : Status.SCORED;
        DependencyRequest scored = replace(req, next, card);
        log.info("DEPENDENCY| score gav={} total={} redFlags={} status={}",
                gav, card.total(), card.redFlags(), next);
        return scored;
    }

    /** 人工评审：通过即进入 90 天试用期（试用期无人用就移除——依赖也要下线）。 */
    public DependencyRequest approve(String gav) {
        DependencyRequest req = mustFind(gav);
        DependencyRequest approved = replace(req, Status.PROBATION, req.score());
        log.info("DEPENDENCY| approve gav={} status=PROBATION(90d)", gav);
        return approved;
    }

    /** 试用期到期复审：actuallyUsed 来自真实调用统计（生产态接调用侧计量；学习态人工给出）。 */
    public DependencyRequest probationReview(String gav, boolean actuallyUsed) {
        DependencyRequest req = mustFind(gav);
        Status next = actuallyUsed ? Status.APPROVED : Status.RETIRED;
        DependencyRequest reviewed = replace(req, next, req.score());
        log.info("DEPENDENCY| probation-review gav={} used={} status={}", gav, actuallyUsed, next);
        return reviewed;
    }

    public Optional<DependencyRequest> find(String gav) {
        return Optional.ofNullable(requests.get(gav));
    }

    public List<DependencyRequest> list() {
        return List.copyOf(requests.values());
    }

    private DependencyRequest mustFind(String gav) {
        DependencyRequest req = requests.get(gav);
        if (req == null) throw new IllegalArgumentException("unknown dependency: " + gav);
        return req;
    }

    /** 值对象不可变：状态流转 = 换实例（与 02 篇 ToolRegistration.withStatus 同款）。 */
    private DependencyRequest replace(DependencyRequest req, Status next, ScoreCard score) {
        return new DependencyRequest(req.gav(), req.purpose(), req.alternativeAnalysis(),
                next, score, req.submittedAt());
    }
}
```

`demo/demo08/gateway/controller/DependencyController.java` **类内追加**（依赖评审流水线端点；`DependencyReview` 经构造器注入——步骤 1/2 版是字段直建 `VulnerabilityGate`，本步把评审器改为 Spring 注入，构造器为**本类首次出现**，无需兼容旧签名。评分卡的红旗由演练端点直接携带提交）：

```java
    private final VulnerabilityGate gate = new VulnerabilityGate();
    private final DependencyReview review;   // ★ 本步新增：依赖准入评审器（dependency/ 语义域，步骤 3 建成）

    public DependencyController(DependencyReview review) {   // ★ 本步新增：构造器注入（本类前两版无构造器）
        this.review = review;
    }

    /** ★ 本步新增：提交依赖引入申请。 */
    @PostMapping("/reviews")
    public DependencyReview.DependencyRequest submit(@RequestBody ReviewSubmitRequest req) {
        return review.submit(req.gav(), req.purpose(), req.alternativeAnalysis());
    }

    /** ★ 本步新增：评分卡筛查（红旗由请求体携带——生产态由评分数据源自动产出）。 */
    @PostMapping("/reviews/{gav}/score")
    public DependencyReview.DependencyRequest score(@PathVariable String gav,
                                                    @RequestBody DependencyReview.ScoreCard card) {
        return review.score(gav, card);
    }

    /** ★ 本步新增：人工评审通过 → 进入 90 天试用期。 */
    @PostMapping("/reviews/{gav}/approve")
    public DependencyReview.DependencyRequest approve(@PathVariable String gav) {
        return review.approve(gav);
    }

    /** ★ 本步新增：试用期到期复审（used=false → RETIRED 移除）。 */
    @PostMapping("/reviews/{gav}/probation-review")
    public DependencyReview.DependencyRequest probationReview(@PathVariable String gav,
                                                              @RequestParam boolean used) {
        return review.probationReview(gav, used);
    }

    /** ★ 本步新增：评审台账查询（grep DEPENDENCY 的结构化出口之外的读取面）。 */
    @GetMapping("/reviews")
    public List<DependencyReview.DependencyRequest> list() {
        return review.list();
    }

    /** ★ 本步新增：申请请求体 record。 */
    public record ReviewSubmitRequest(String gav, String purpose, String alternativeAnalysis) {}
```

（import 补 `demo.demo08.gateway.dependency.DependencyReview`、`org.springframework.web.bind.annotation.GetMapping`/`PathVariable`/`RequestParam`、`java.util.List`。）

**✅ 立即验证**（六态状态机逐态核对）：

```bash
# ① 提交申请（alternativeAnalysis 必填）
curl -s -X POST http://localhost:8081/demo08/dependency/reviews \
  -H "Content-Type: application/json" \
  -d '{"gav":"org.example:fancy-cache:1.2.0","purpose":"会话缓存","alternativeAnalysis":"现有 Caffeine 不支持 TTL 按租户覆写"}'
# 预期输出："status":"SUBMITTED"，score 为 null

# ② 红旗一票否决（RCE 未修复）
curl -s -X POST http://localhost:8081/demo08/dependency/reviews/org.example:fancy-cache:1.2.0/score \
  -H "Content-Type: application/json" \
  -d '{"total":22.0,"redFlags":["RCE_UNFIXED"]}'
# 预期输出："status":"REJECTED"（红旗一票否决，§6.1 评分卡）

# ③ 换一条干净依赖走正门：submit → score（无红旗）→ approve → 复审
curl -s -X POST http://localhost:8081/demo08/dependency/reviews \
  -H "Content-Type: application/json" \
  -d '{"gav":"org.example:ok-lib:2.0.0","purpose":"指标导出","alternativeAnalysis":"现有依赖无 Micrometer 2 桥接"}' > /dev/null
curl -s -X POST http://localhost:8081/demo08/dependency/reviews/org.example:ok-lib:2.0.0/score \
  -H "Content-Type: application/json" -d '{"total":88.0,"redFlags":[]}'
# 预期："status":"SCORED"
curl -s -X POST http://localhost:8081/demo08/dependency/reviews/org.example:ok-lib:2.0.0/approve
# 预期："status":"PROBATION"（90 天试用，不直接 APPROVED）
curl -s -X POST "http://localhost:8081/demo08/dependency/reviews/org.example:ok-lib:2.0.0/probation-review?used=false"
# 预期："status":"RETIRED"（无人使用 → 移除——依赖也要下线）

# ④ 台账与日志双出口核对
curl -s http://localhost:8081/demo08/dependency/reviews | grep -o '"status":"[A-Z_]*"'
# 预期：SUBMITTED（② 的 fancy-cache 在 REJECTED 后不再变化；ok-lib 终态 RETIRED）
# 应用日志出现：DEPENDENCY| submit / score / approve / probation-review 各一行
```

#### 失败排查

② 未 REJECTED → `hasRedFlag()` 判断或红旗枚举值传错；③ approve 直接 APPROVED → 状态机写错（通过评审先进 PROBATION）；④ 日志无 DEPENDENCY 行 → `replace` 里漏 `log.info`（留痕是本域纪律，不是可选项）。

---

### 步骤 4：沙箱联动——C 级工具的 SBOM 快照与上线闸门

**为什么**（三问）：①沙箱工具和 SBOM 有什么关系？——C 级沙箱工具是"带依赖进门的客人"：它自己的构建产物里藏着什么组件，网关在 v2 登记时一无所知；本步把"登记时提交 SBOM 快照引用"变成 C 级工具上线的**前置条件**。②为什么改 `ToolRegistration` 和 `goLive` 两处、而不是新建一个校验类？——SBOM 引用是登记实体的**属性**（跟描述、Schema 同级的登记材料），落实体字段；"上线前材料齐不齐"是上线闸门的**判定**，落 `goLive`——02 篇已立"PINNED 状态闸门在 goLive"的先例，同类判定进同一方法，不散落。③为什么无 SBOM 的处置是拒绝而不是降级？——与 02 篇评级规则同构：来源不可溯（连清单都拿不出来）的工具没有行为基线可谈（04 篇基线按参数形态建模，依赖黑盒会让漂移检测失去锚点）——**视同来源不可溯，409 拒绝**（与 PINNED 闸门同款 fail-close 语义）。

**增量 1——`ToolRegistration` 追加 `sbomRef` 字段**（02 篇既有类，**整类替换**；附旧形态兼容构造器——02 篇 `ToolSubmitRequest`→`submit` 与全部 `with*` 调用点逐字不变。`ToolSubmitRequest` 的 `sbomRef` 为可空字段，Jackson 对缺省字段给 null，02 篇 curl 样例不受影响）：

`demo/demo08/gateway/admission/ToolRegistration.java`：

```java
package demo.demo08.gateway.admission;

import java.time.Instant;

/** 工具登记实体（v2）：准入流水线的"行"，七态状态机在其上流转（见 02 篇 §2 状态机图）。 */
public record ToolRegistration(
        String toolId,
        String displayName,
        String description,          // 登记自述（02 篇步骤 2 投毒筛查的审查对象）
        String parameterSchema,      // 参数 JSON Schema（线格式字符串，由调用方序列化提交）
        SourceType sourceType,       // INTERNAL / SAAS / COMMUNITY
        String maintainer,
        String license,
        Status status,
        Rating rating,               // 02 篇步骤 3 人工评级写入；上线前必须非空
        String endpointIdentity,     // 服务端证书指纹 / 代码签名者（02 篇步骤 4 pin 写入）
        String sbomRef,              // ★ 本步新增：依赖快照引用（C 级工具上线前置材料，v9 沙箱联动；可空——非 C 级不强制）
        Instant submittedAt
) {

    public enum SourceType { INTERNAL, SAAS, COMMUNITY }
    public enum Rating { A, B, C, R }
    public enum Status { SUBMITTED, SCREENING, REVIEW, APPROVED, PINNED, LIVE, REJECTED }

    /** ★ 本步新增：02 篇旧形态兼容构造器（无 sbomRef → null）——既有调用点逐字不变。 */
    public ToolRegistration(String toolId, String displayName, String description,
                            String parameterSchema, SourceType sourceType, String maintainer,
                            String license, Status status, Rating rating,
                            String endpointIdentity, Instant submittedAt) {
        this(toolId, displayName, description, parameterSchema, sourceType, maintainer,
                license, status, rating, endpointIdentity, null, submittedAt);
    }

    /** 值对象不可变：状态流转 = 换实例（无 setter，并发安全）。 */
    public ToolRegistration withStatus(Status s) {
        return new ToolRegistration(toolId, displayName, description, parameterSchema,
                sourceType, maintainer, license, s, rating, endpointIdentity, sbomRef, submittedAt);   // ★ 本步修改：原为 11 参规范构造器直调——透传新增的 sbomRef 字段
    }

    public ToolRegistration withRating(Rating r) {
        return new ToolRegistration(toolId, displayName, description, parameterSchema,
                sourceType, maintainer, license, status, r, endpointIdentity, sbomRef, submittedAt);   // ★ 本步修改：同上——透传 sbomRef
    }

    public ToolRegistration withEndpointIdentity(String identity) {
        return new ToolRegistration(toolId, displayName, description, parameterSchema,
                sourceType, maintainer, license, status, rating, identity, sbomRef, submittedAt);   // ★ 本步修改：同上——透传 sbomRef
    }
}
```

**增量 2——`AdmissionService.goLive` 追加 SBOM 校验分支**（02 篇既有类，04 篇终态 `goLive(String toolId, String uri)` 为基线，`goLive` **整方法替换**；其余方法与字段不动。04 篇终态的 PINNED 闸门、`endpointRegistry.register` 写入与 egressAllowed 评级推导**全部保留**——SBOM 校验是同一闸门上追加的**材料检查**，插在 PINNED 判定之后、登记写入之前，C 级无快照 → 409 拒绝（fail-close，与 PINNED 闸门同语义））：

```java
    /** ⑤ 上线：PINNED 状态闸门（02 篇步骤 5）+ SBOM 材料闸门（v9 步骤 4）→ 写端点表（评级决定出网能力，04 篇终态）。整方法替换。 */
    public ToolEndpoint goLive(String toolId, String uri) {   // ★ 本步修改：基线为 04 篇终态两参签名（返回 ToolEndpoint、写 endpointRegistry）——本步在其闸门段追加 SBOM 材料校验
        ToolRegistration reg = mustFind(toolId);
        if (reg.status() != ToolRegistration.Status.PINNED) {
            throw new IllegalStateException("工具未到 PINNED 状态，禁止上线: " + toolId
                    + "（当前 " + reg.status() + "）");
        }
        // ★ 本步新增：C 级工具无 SBOM 快照 → 视同来源不可溯，409 拒绝（v9 沙箱联动；
        //   非 C 级不强制——INTERNAL/SAAS 工具的依赖由其所属构建的 SBOM 覆盖，见 §4.2 归档链）
        if (reg.rating() == ToolRegistration.Rating.C
                && (reg.sbomRef() == null || reg.sbomRef().isBlank())) {
            log.info("ADMISSION| goLive-reject toolId={} reason=no-sbom（C 级无依赖快照，视同来源不可溯）", toolId);
            throw new IllegalStateException("C 级工具缺少 SBOM 快照，禁止上线: " + toolId);
        }
        boolean egressAllowed = reg.rating() != ToolRegistration.Rating.C;   // ★ 保留：04 篇终态——出网能力是评级的函数
        endpointRegistry.register(new ToolEndpoint(toolId, uri, egressAllowed));   // ★ 保留：04 篇终态——准入产出写入端点表
        registrations.put(toolId, reg.withStatus(ToolRegistration.Status.LIVE));
        log.info("ADMISSION|action=goLive|tool={}|rating={}|uri={}|egressAllowed={}",
                toolId, reg.rating(), uri, egressAllowed);
        return new ToolEndpoint(toolId, uri, egressAllowed);   // ★ 保留：04 篇终态——返回体带出网能力
    }
```

> 说明：本步对 `AdmissionService` 的改动**只有 goLive 一个方法**（★ 新增 = SBOM 校验段，★ 修改 = 方法签名注记；04 篇终态的 egressAllowed 推导/端点表写入/日志三行按字节保留），`submit/screen/approve/pin/freeze` 等方法保持 02/07 篇终态逐字不变。拒绝语义与 PINNED 闸门同构（`IllegalStateException` → 409），拒绝理由进 ADMISSION 日志行。

**✅ 立即验证**（正反两例：C 级无快照被拒 / C 级带快照上线成功。按 02 篇流程走到 PINNED 再验）：

```bash
# ① 登记 C 级工具（不带 sbomRef——走完 screen/approve(C)/pin 到 PINNED）
curl -s -X POST http://localhost:8081/demo08/admission/tools \
  -H "Content-Type: application/json" \
  -d '{"toolId":"sandbox-chart","displayName":"图表渲染","description":"渲染数据图表","parameterSchema":"{\"type\":\"object\"}","sourceType":"COMMUNITY","maintainer":"unknown","license":"MIT"}'
curl -s -X POST http://localhost:8081/demo08/admission/tools/sandbox-chart/screen   # 预期 passed=true
curl -s -X POST http://localhost:8081/demo08/admission/tools/sandbox-chart/approve \
  -H "Content-Type: application/json" -d '{"rating":"C"}'                            # 预期 status=APPROVED
curl -s -X POST http://localhost:8081/demo08/admission/tools/sandbox-chart/pin       # 预期 status=PINNED

# ② 无快照上线 → 被拒（409 fail-close + ADMISSION 日志拒绝行；PINNED 闸门同款语义）
curl -s -X POST http://localhost:8081/demo08/admission/tools/sandbox-chart/goLive \
  -H "Content-Type: application/json" -d '{"uri":"http://localhost:8081/demo08/tools/chart"}'
# 预期输出（409 错误体，含 IllegalStateException 消息）：
# {"error":"C 级工具缺少 SBOM 快照，禁止上线: sandbox-chart"}
# 应用日志出现：ADMISSION| goLive-reject toolId=sandbox-chart reason=no-sbom（C 级无依赖快照，视同来源不可溯）

# ③ 带快照重新走流程（sbomRef 由登记时提交；syft 对工具镜像扫描的产物引用）
curl -s -X POST http://localhost:8081/demo08/admission/tools \
  -H "Content-Type: application/json" \
  -d '{"toolId":"sandbox-chart-v2","displayName":"图表渲染v2","description":"渲染数据图表","parameterSchema":"{\"type\":\"object\"}","sourceType":"COMMUNITY","maintainer":"unknown","license":"MIT","sbomRef":"sbom://sandbox-chart-v2/build-42.cdx.json"}'
curl -s -X POST http://localhost:8081/demo08/admission/tools/sandbox-chart-v2/screen > /dev/null
curl -s -X POST http://localhost:8081/demo08/admission/tools/sandbox-chart-v2/approve \
  -H "Content-Type: application/json" -d '{"rating":"C"}' > /dev/null
curl -s -X POST http://localhost:8081/demo08/admission/tools/sandbox-chart-v2/pin > /dev/null
curl -s -X POST http://localhost:8081/demo08/admission/tools/sandbox-chart-v2/goLive \
  -H "Content-Type: application/json" -d '{"uri":"http://localhost:8081/demo08/tools/chart"}'
# 预期输出（C 级 + sbomRef 在 → 上线放行，egressAllowed=false 是 04 篇终态的评级推导）：
# {"toolId":"sandbox-chart-v2","uri":"http://localhost:8081/demo08/tools/chart","egressAllowed":false}

# ④ 既有工具不受影响：02 篇的 weather-query（非 C 级）直接 goLive 仍成功（兼容构造器生效的证据）
```

#### 失败排查

② 未拒绝 → goLive 替换块里 SBOM 校验段漏写或 rating 判定条件写错；③ 仍 409 → 登记请求体 `sbomRef` 字段名拼写不对（Jackson 按字段名映射，`sbomRef` 逐字）；④ 报 `工具未到 PINNED` → 流水线没走完（screen/approve(C)/pin 少一步）；⑤ 编译错 `goLive(String)` 找不到 → 替换块没按 04 篇终态两参签名整方法替换（controller 的 `goLive(toolId, req.uri())` 调用点要求两参）。

---

### 步骤 5：验收矩阵与全篇回归

| # | 验收项 | 标准 | 验证出口 |
|---|--------|------|---------|
| 1 | 物料可追溯 | 构建产物 100% 组件（直接+传递）在归档 SBOM 中，SBOM 与构建版本一一对应 | 步骤 2 验证④（bom.json + dependency:tree 抽查） |
| 2 | 响应提速 | P0 级 CVE（可达+在野利用）从推送到缓解决策 ≤ 1 小时（v8 前 6 小时） | 步骤 1 验证②（curl 秒级出 BLOCK_BUILD/P0） |
| 3 | 闸门生效 | 在野利用可达的漏洞使构建放行结论为 false；不可达者走豁免+补偿+到期 | 步骤 2 验证①（混检 allow=false）+ 步骤 1 验证④ |
| 4 | 准入覆盖 | 新引入运行时依赖 100% 有评审记录，未评审不能进 pom | 步骤 3 验证①-④（六态全链 + 台账） |
| 5 | 沙箱联动 | C 级工具无 SBOM 快照不能上线；带快照放行；非 C 级不受影响 | 步骤 4 验证②③④ |

**全篇回归**（各步 `✅ 立即验证` 通过后）：

| # | 操作 | 预期（PASS 判据） |
|---|------|------------------|
| 1 | 一条 CVE 走完全链：cve-assess 定级 → build-gate 拦截 → （生产态）进响应流程 | 步骤 1/2 结论一致（同 Finding 同 Disposition——纯函数可复现）；grep `DEPENDENCY|` 有 build-gate 行 |
| 2 | 重启应用后重跑步骤 1 验证② | 结论不变（VulnerabilityGate 无状态，重启无残留） |
| 3 | 人工核对：`demo.demo08.gateway.dependency/` 目录内只有 `VulnerabilityGate`/`DependencyReview` 两个文件 | 双层口径：聚合目录内零固定后缀词；载荷 record 全部嵌套类体 |
| 4 | 静态核对：全篇 grep `com.group`/`secgw`/`@Test`/`Mockito` | 全部 0 命中；依赖治理域留痕只走 DEPENDENCY 日志行，`AuditEvents`/`AuditSink` 零改动 |

#### 失败排查

回归 1 两跳结论不一致 → 中途改过 `CveFinding` 入参字段（纯函数要求同输入）；回归 3 多出文件 → 载荷 record 被误提为顶层文件（嵌回唯一生产者类体）。

## 6. 生产态升级（学习态降级点的完整出口）

| # | 学习态 | 生产态 | 需添加依赖/工具 |
|---|--------|--------|----------------|
| 1 | SBOM 生成 = 本地 `mvn package` 出 `target/bom.json`（人工归档） | CI 每次构建产出并归档到制品库，版本号 ↔ BOM 一一对应；镜像侧 syft 补源 + 差集校验失败即拦 | cyclonedx-maven-plugin（步骤 2 片段）+ syft（CI 安装） |
| 2 | 漏洞数据 = 演练 curl 手工提交 findings | NVD/OSV/GH Advisory 多源订阅 + 合并去重 → 自动 POST `/demo08/dependency/build-gate` 与 `cve-assess` | CI 侧订阅管道（无新运行时依赖） |
| 3 | `DependencyReview.probationReview(gav, used)` 的 used 由人工给出 | used 来自调用侧真实计量（构建期静态扫描 import + 运行期类加载统计） | 构建期扫描插件 |
| 4 | 评审台账在内存（`ConcurrentHashMap`，重启即失） | 落库（`dependency_review` 表：gav/purpose/alternative_analysis/status/score_json/submitted_at），与 05 篇 §6.1 存储升级同批 | spring-boot-starter-jdbc + mysql-connector-j（同 05 篇片段） |
| 5 | C 级工具 `sbomRef` 是字符串引用 | 登记时强制上传 SBOM 原文并入库归档 + 扫描其漏洞；高危组件按步骤 1 同一套 SLA 处置 | syft（对工具镜像） |

## 7. ADR 演进决策

| # | 决策 | 理由 |
|---|------|------|
| ADR-324 | 漏洞响应按"可达性 × CVSS × 在野利用"分级，不按存在性一票升级 | 告警疲劳是响应第一杀手；存在性告警会把真正危险的在野利用淹没（步骤 1 分支②④的代码化；与 [13-ADR架构决策记录] 总账 v9 行一致） |
| ADR-325 | 依赖准入与工具准入同构（同一条 Submitted→Screen→Review 流水线） | 治理心智复用：依赖就是"更小的工具"；两套流程会让团队在两套规则间钻空子（步骤 3 与 02 篇流水线的状态机对应；与 13 篇总账 v9 行一致） |
| ADR-332 | SBOM 主格式用 CycloneDX，合规交付时转换 SPDX | 漏洞响应是主场景（VEX 原生）；CycloneDX 的 AI/ML 扩展为迭代十模型物料清单预留；SPDX 是许可证合规事实标准，转换工具链成熟（§3.2）。旧稿误占 323（已让位 08 篇熔断器）且 13 篇总账漏收本条——编号顺延 331 之后，13 篇整改时补录 |

### 7.1 本节核对（ADR）

| # | 核对项 | 判据 |
|---|------|------|
| 1 | 三条 ADR 各自可回指正文落点 | ADR-324→步骤 1 `assess` 分支、ADR-325→步骤 3 状态机与 02 篇同构、ADR-332→§3.2 选型表 |
| 2 | 编号不与既有 ADR 冲突 | v1-v8 已用 300-323（ADR-323 = 08 篇熔断器试探位），v10/v11 占 326-331（见 11/12 篇）——本篇对齐 13 篇总账用 324/325，CycloneDX 选型条顺延为 332 |

## 8. 总结与遗留痛点（驱动下一篇）

v9 完成「SBOM 生成与消费 + 漏洞响应闸门 + 依赖准入评审」，网关自身的供应链第一次变得可盘点、可响应、可审计。遗留痛点（供 v10 决策）：

依赖治理管住了"代码来自哪"，但审计同时暴露了一个身份层面的裂缝：**网关与工具端、网关与内部服务之间的信任仍建立在"一张共享的、一年期的人手发放证书"上**——上季度工具端证书过期，6 个工具调用同时失败 40 分钟；安全组还发现两个业务 Agent 共用一张客户端证书，审计上无法区分"谁调的"。**服务之间需要可轮换、可吊销、每服务独立的身份**，而不是把 mTLS 当成一堵静态墙。

### 8.1 本节核对（总结与遗留）

| # | 核对项 | 判据 |
|---|------|------|
| 1 | 遗留痛点引出下一篇 | "共享长证书/无法区分调用者"正是 [11-零信任深化：服务身份与mTLS] 的动因 |
| 2 | 总结覆盖本迭代能力 | "SBOM 生成与消费+漏洞响应闸门+依赖准入评审"与 §4/步骤 1-2/步骤 3-4 对应 |

→ [11-零信任深化：服务身份与mTLS.md](11-零信任深化：服务身份与mTLS.md)
