# Agent 资产清单与影子治理

「本文是对 [教程 21-架构决策与工程方法论/01-平台工程与组织采纳] 开篇"影子 Agent"问题的治理展开，也是 [教程 15-架构师进阶/17-Agent治理与合规框架 §8] 上线检查清单中"资产登记"项的下钻」

> **定位**：教程 15-架构师进阶/17-Agent治理与合规框架 把"资产登记"作为上线治理检查清单的一个检查项带过；教程 21-架构决策与工程方法论/01-平台工程与组织采纳 指出了不做登记的后果（团队绕过平台裸调 LLM API——失控的影子成本 + 数据合规的雷）。本文把这两个钩子展开成完整的治理设施：**登记什么**（Agent 资产清单的数据模型）、**何时登记**（未登记不部署的上线闸门）、**怎么发现漏网的**（影子 Agent 的出口画像与收编决策）、以及全体系此前零覆盖的 **Agent 下线退役全流程**。本文进一步给出**五类资产的关系模型**、**三类影子扫描信号**与**下线残留清理检查单**。读者画像：Agent 平台团队工程师、负责治理台账与合规对接的架构师。前置阅读：[教程 21-架构决策与工程方法论/01-平台工程与组织采纳]（Golden Path 与采纳率即安全边界的动机）、[教程 15-架构师进阶/18-多模型协作与供应策略 §6.2]（模型注册表——本文清单中"模型"列的权威源）。
>
> 技术栈：Spring Boot 4.1 + Spring AI 2.0.0 + WebFlux + Java 21


## 一、为什么 Agent 需要一张"活"的资产清单

传统 CMDB 登记服务器、中间件、应用——这些资产的属性以月为单位变化，季度盘点能追上。Agent 资产的衰减速度完全不同：模型版本会被供应商静默更新（[教程 11-企业级架构主干/10-灰度发布与版本管理 §3.4] 模型漂移）、Prompt 每周发版、工具热插拔、RAG 语料持续扩充。一张"上线时填一次"的静态台账，在第一次 Prompt 发版后就开始说谎，三个月后就是废纸。

所以 Agent 资产清单（Agent Inventory）必须是**运行时数据**而非归档文档——它被三个治理设施在运行中反复消费：

| 消费方 | 怎么用 | 对应章节 |
|--------|--------|---------|
| 上线闸门 | 部署前查询：未登记的应用不许进生产 | §4 |
| 影子识别 | 对账：网关有流量、清单无记录 = 影子嫌疑 | §5 |
| 下线退役 | 反查：谁依赖这个 Agent、它占着哪些数据 | §6 |

判断一张清单是不是"活的"，就看它有没有至少一个**自动化消费方**。只有审计时才被打开的清单，注定过期。

## 二、登记什么：清单的数据模型

一个 Agent 应用在清单中的完整档案：

| 字段组 | 字段 | 说明与权威源 |
|--------|------|-------------|
| 身份 | `agentId`、名称、描述 | 全局唯一 ID，网关/观测/清单三处同键 |
| 责任 | 负责人（个人 + 团队）、值班渠道 | **无负责人的 Agent 不许上线**——事故时找不到人等于没有治理 |
| 分级 | 业务密级、风险等级 | 风险分级沿用 [教程 15-架构师进阶/17-Agent治理与合规框架 §2.3] 的四级 |
| 模型 | 依赖模型列表（`modelId` + Pin 版本 + 快照） | 引用**模型注册表**（[教程 15-架构师进阶/18-多模型协作与供应策略 §6.2]），不复制字段 |
| Prompt | 当前 Prompt 版本、发版通道 | 引用版本库，版本门禁（[教程 11-企业级架构主干/10-灰度发布与版本管理 §2.5]） |
| 工具 | 工具清单 + 权限分级声明 | 沿用工具权限分级（[教程 18-调优实战与方法论/05-工具调优下：执行与治理]） |
| 数据 | 数据源列表 + 数据卡片引用 | 引用 Data Card（[教程 19-AI治理与合规/01-模型卡片与数据卡片]） |
| 合规 | 备案状态、安全评估状态、审计留存策略 | 备案状态与流程见 [教程 19-AI治理与合规/04-算法备案与监管报送运营] |
| 拓扑 | 下游依赖（被哪些服务调用）、上游依赖 | 下线反查的关键（§6.2） |
| 生命周期 | 状态（`REGISTERED/PILOT/PROD/DEPRECATED/RETIRED`）、sunset 日期 | 状态机见 §6 |

Java 侧用不可变 record 建模档案、用枚举锁状态（以下为概念代码，存储实现自选——关系库或 `ReactiveRedisTemplate` 均可）：

```java
// 概念代码：Agent 资产档案（不可变 record + 状态枚举）
public record AgentInventoryRecord(
    String agentId,
    String name,
    Owner owner,                    // 个人 + 团队 + 值班渠道
    DataClassification classification,   // 业务密级
    RiskLevel riskLevel,            // 沿用教程 15-架构师进阶/17-Agent治理与合规框架 §2.3 四级
    List<ModelRef> models,          // modelId + pinVersion，权威源是模型注册表
    String promptVersionRef,        // Prompt 版本库引用
    List<ToolRef> tools,            // 工具 + 权限分级
    List<DataSourceRef> dataSources,// cardId 引用数据卡片
    ComplianceStatus compliance,    // 备案/评估状态（教程 19-AI治理与合规/04-算法备案与监管报送运营）
    List<String> downstreamConsumers, // 下游依赖方 agentId/服务名
    LifecycleStatus status,
    Optional<LocalDate> sunsetDate
) {}

public enum LifecycleStatus { REGISTERED, PILOT, PROD, DEPRECATED, RETIRED }
```

### 2.1 五类资产的数据模型：Agent 只是入口

只登记 Agent 会把清单做成"应用清单"，回答不了治理最常问的三类问题：**换个模型会影响谁？删一份数据要动哪些 Agent？下线一个工具谁还在用？** 要回答它们，清单必须把 Agent 依赖的五类资产都建模成独立实体：

| 资产类 | 关键字段 | 权威源 | 治理用途 |
|--------|---------|--------|---------|
| **Agent** | `agentId`、owner、密级、风险等级、生命周期、sunset 日期 | 清单 | 上线闸门、下线反查 |
| **Model** | `modelId`、供应商、Pin 版本、制品 digest、允许数据密级、评测基线、复审到期、EOL 日期 | 模型注册表 | 模型下线影响面、合规路由 |
| **Prompt** | `promptId`、版本、owner、目标模型、评估集引用、发布通道、状态 | Prompt 版本库 | 变更追溯、回滚 |
| **Tool** | `toolId`、版本、owner、权限范围、可访问数据源、端点、风险等级、审批记录 | 工具注册表 | 权限审计、下线回收 |
| **DataSource** | `dataSourceId`、`cardRef`、密级、允许用途、留存期、驻留地、owner | 数据资产库 / 数据卡片 | 用途对账、删除清点 |

关系本身才是治理查询的骨架：

| 关系 | 基数 | 回答的问题 |
|------|:---:|-----------|
| Agent → Model | 多对多 | 一个模型 EOL，哪些 Agent 要迁移？ |
| Agent → Prompt | 一对多（仅一个生效版本） | 这个 Agent 当前跑的是哪版 Prompt？ |
| Agent → Tool | 多对多（带授权范围） | 下线一个工具，哪些 Agent 会断？ |
| Agent → DataSource | 多对多（带用途） | 删除一份数据，要清哪些向量空间/会话？ |
| Prompt → Model | 多对多 | 换模型后哪些 Prompt 需要重评？ |
| Tool → DataSource | 多对多 | 哪个工具能碰到敏感数据？ |
| Model → DataSource | 多对多 | 训练数据撤回影响哪些模型版本？ |

```mermaid
erDiagram
    AGENT ||--o{ AGENT_MODEL_USE : "使用"
    MODEL ||--o{ AGENT_MODEL_USE : "被使用"
    AGENT ||--o{ AGENT_PROMPT_USE : "当前绑定"
    PROMPT ||--o{ AGENT_PROMPT_USE : "被绑定"
    AGENT ||--o{ AGENT_TOOL_GRANT : "授权"
    TOOL ||--o{ AGENT_TOOL_GRANT : "被授权"
    AGENT ||--o{ AGENT_DATA_USE : "读取"
    DATASOURCE ||--o{ AGENT_DATA_USE : "被读取"
    PROMPT }o--o{ MODEL : "面向"
    TOOL }o--o{ DATASOURCE : "可访问"
    MODEL }o--o{ DATASOURCE : "训练于"
```

落地时不必新建五个系统：模型注册表、Prompt 版本库、工具注册表、数据卡都已在体系内（[教程 15-架构师进阶/18-多模型协作与供应策略 §6.2]、[教程 11-企业级架构主干/10-灰度发布与版本管理 §2.5]、[教程 19-AI治理与合规/01-模型卡片与数据卡片]），清单只负责**关系边**与 `agentId` 索引。关系边要能回答"谁依赖我"与"我依赖谁"，这是下线流程和影响面分析的全部依据。

## 三、清单是索引，不是复制品：与模型注册表、数据卡片的关系

清单最容易犯的设计错误是把模型、数据、Prompt 的属性**复制**进自己——三个月后同一字段在两处不一致，没人知道哪个是真的。正确关系是**单一权威源 + 引用**：

- **模型注册表**（[教程 15-架构师进阶/18-多模型协作与供应策略 §6.2]）是"模型"字段的权威源：模型的供应商、准许数据密级、评测基线、复审周期都活在注册表里；清单只存 `modelId` 引用。"下架一个模型"仍然是改注册表一处，清单的消费方顺着引用自然拿到最新事实。
- **数据卡片**（[教程 19-AI治理与合规/01-模型卡片与数据卡片]）是数据源的权威源；清单存 `cardId`。删除请求（被遗忘权）执行时按卡片清点数据落点（[教程 15-架构师进阶/17-Agent治理与合规框架 §4.6]）。
- **合规台账**（备案状态，[教程 19-AI治理与合规/04-算法备案与监管报送运营]）是备案信息的权威源；清单存状态快照。

清单页本身是**一跳索引**：从 `agentId` 一跳到模型注册表、数据卡片、ADR、备案台账，拿到这个 Agent 的全部治理事实。

```mermaid
erDiagram
    AGENT_INVENTORY ||--o{ MODEL_REF : "依赖"
    AGENT_INVENTORY ||--o{ TOOL_REF : "调用"
    AGENT_INVENTORY ||--o{ DATASOURCE_REF : "读取"
    AGENT_INVENTORY }o--o{ DOWNSTREAM_CONSUMER : "被依赖"
    MODEL_REF }o--|| MODEL_REGISTRY : "modelId 引用（权威源）"
    DATASOURCE_REF }o--|| DATA_CARD : "cardId 引用（权威源）"
    MODEL_REGISTRY ||--o| MODEL_CARD : "附模型卡片"
    AGENT_INVENTORY ||--o| COMPLIANCE_LEDGER : "备案状态快照"

    AGENT_INVENTORY {
        string agentId PK
        string owner
        string classification
        string riskLevel
        string status
        date sunsetDate
    }
```

## 四、注册时机：上线闸门（未登记不部署）

登记不能靠自觉，要卡在**部署路径的物理闸门**上。双闸门设计：

**闸门一：CI/CD 流水线**。部署流水线的生产阶段前置一个登记校验步骤，查清单 API：`agentId` 已登记、状态合法（`PILOT/PROD`）、负责人字段非空——任一不满足则流水线失败，并自动给申请人开"补登记"工单。这道闸门与灰度发布的第一道门禁（[教程 11-企业级架构主干/10-灰度发布与版本管理 §4.1]）串成两步：先证明"你是谁、谁负责"，再证明"你够好"（评估门禁）。

**闸门二：网关运行时兜底**。流水线可以被绕过（手动发布、脚本直发），网关不能。网关校验每个进入 Agent 路由的请求携带 `X-Agent-Id`，且该 ID 在清单中状态合法——未登记的 ID 直接 403，同时把请求特征记入影子嫌疑队列（§5）。运行时兜底保证了"未登记不部署"在有人在场的流程之外依然成立。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TD
    DEPLOY["CI/CD 部署请求<br/>（含 agentId 与版本）"] --> G1{"闸门一：查清单 API<br/>已登记 且 状态 ∈ PILOT/PROD<br/>且 负责人非空？"}
    G1 -->|"未登记/字段缺失"| FAIL["流水线失败：阻断部署<br/>自动开『补登记』工单给申请人"]
    G1 -->|"通过"| G2["闸门二前半：灰度评估门禁<br/>（教程 11-企业级架构主干/10-灰度发布与版本管理 §4.1）"]
    G2 --> GW["网关运行时兜底<br/>（每个请求持续校验）"]
    GW --> G3{"X-Agent-Id 已登记<br/>且状态合法？"}
    G3 -->|"是"| PASS["转发至 Agent 服务<br/>（观测/成本计量按 agentId 归因）"]
    G3 -->|"否"| SHADOW["403 + 请求特征入影子嫌疑队列<br/>（§5.2 对账信号源之一）"]
```

网关侧的兜底过滤器（`WebFilter`，Spring Boot 4.1 WebFlux 标准 API）：

```java
// 概念代码：网关运行时兜底——未登记的 agentId 不许通过
@Component
public class RegistrationGateFilter implements WebFilter {

    private final InventoryQuery inventory;   // 清单查询服务（§2 数据模型）
    private final ShadowSignalQueue shadow;   // 影子嫌疑队列（§5.2）

    public RegistrationGateFilter(InventoryQuery inventory, ShadowSignalQueue shadow) {
        this.inventory = inventory;
        this.shadow = shadow;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        var agentId = exchange.getRequest().getHeaders().getFirst("X-Agent-Id");
        if (agentId == null || agentId.isBlank()) {
            return reject(exchange, agentId, "missing-agent-id");
        }
        return inventory.findLifecycleStatus(agentId)
            .flatMap(status -> LifecycleStatus.USABLE.test(status)
                ? chain.filter(exchange)
                : reject(exchange, agentId, "illegal-status:" + status))
            .switchIfEmpty(reject(exchange, agentId, "not-registered"));
    }

    private Mono<Void> reject(ServerWebExchange exchange, String agentId, String reason) {
        shadow.record(exchange.getRequest().getPath().value(), agentId, reason);
        exchange.getResponse().setStatusCode(HttpStatus.FORBIDDEN);
        return exchange.getResponse().setComplete();
    }
}
```

补一张过滤器用到的 WebFlux 标准 API 规格（javap 实证，spring-web-7.0.8.jar，Spring Boot 4.1 对应版本）：

| API | 签名（javap 实证） | 说明 |
|-----|-------------------|------|
| `WebFilter`（接口） | `Mono<Void> filter(ServerWebExchange, WebFilterChain)` | 全局过滤器主方法；实现 Bean 加 `@Order` 控制过滤器链顺序 |
| `WebFilterChain` | `Mono<Void> filter(ServerWebExchange)` | 放行到链上下一环；拒绝路径不调它，直接 `setStatusCode` + `setComplete()` |

名字形态与 Spring AI 的 AdvisorChain 相似，但两者互不相干：WebFilter 拦的是 HTTP 请求进 Controller 之前，Advisor 拦的是请求进模型之前——闸门用前者，护栏用后者。

## 五、影子 Agent 治理：发现与收编

### 5.1 影子的四种形态

[教程 21-架构决策与工程方法论/01-平台工程与组织采纳] 开篇指出了影子 Agent 的动因：裸调永远比接平台省事。落到企业里是四种形态，危害递增：

1. **内部脚本裸调**：数据分析脚本、自动化任务里直接写死 LLM API 调用——最常见的影子，往往当事人不认为自己在"做 Agent"；
2. **自建 Agent 绕过平台**：团队觉得平台模板限制多，自己拼 ChatClient + 记忆 + 工具，护栏与审计全缺失；
3. **借用密钥**：用别人的（甚至已离职员工的）API Key 调用，成本与责任都无法归因；
4. **"实验"赖在生产**：打着实验旗号上线、从未登记，跑着真实用户流量。

### 5.2 发现：出口画像与四方对账

影子 Agent 不在清单里，所以只能从**它必然留下的外部痕迹**反推。四个信号源，互相印证：

| 信号源 | 判据 | 置信度 |
|--------|------|:---:|
| 出口代理/DNS 日志 | 出站流量命中外部 LLM API 域名（api.openai.com、api.deepseek.com 等）且源服务不在清单内 | 高 |
| API 账单对账 | 供应商账单/计费台账与清单内 Agent 的计量数据（[教程 11-企业级架构主干/08-成本治理与Token计量]）对不齐，差额对应未知消费方 | 高 |
| 代码仓库扫描 | 依赖中出现 LLM SDK、配置/环境变量中出现 API Key（配合密钥托管策略，[教程 11-企业级架构主干/12-安全与权限控制]） | 中 |
| 网关对账 | 网关有 `X-Agent-Id` 未登记的请求、或流量存在但清单无对应记录（§4 闸门的拒绝记录） | 中 |

出口画像是四者中唯一不依赖"对方写代码"的信号——只要请求从公司网络出去，代理日志里就有。画像服务解析代理日志、按已知 LLM 服务商域名分类、与清单对账（概念代码）：

```java
// 概念代码：出口画像——代理日志 → 影子嫌疑清单
@Component
public class EgressAuditService {

    private static final Set<String> LLM_API_HOSTS = Set.of(
        "api.openai.com", "api.deepseek.com", "generativelanguage.googleapis.com");

    private final InventoryQuery inventory;     // 清单内的合法消费方
    private final ShadowSignalQueue shadow;     // 嫌疑清单（§4 网关队列同一处）

    public EgressAuditService(InventoryQuery inventory, ShadowSignalQueue shadow) {
        this.inventory = inventory;
        this.shadow = shadow;
    }

    /** line 为出口代理日志的一行：src=服务标识 host=目标域名 bytes=流量 */
    public void inspect(String line) {
        var src = extractField(line, "src");
        var host = extractField(line, "host");
        if (host != null && LLM_API_HOSTS.contains(host)
                && inventory.findByServiceName(src).isEmpty()) {
            // 源服务不在清单内却直连 LLM API → 影子嫌疑
            shadow.record("egress-proxy", src, "llm-api:" + host);
        }
    }
}
```

### 5.3 收编决策：先分诊风险，再定去留

发现的影子按**数据敏感性**优先分诊，再按业务价值定去留。顺序不能反——先谈价值会把高危影子拖成事故：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TD
    SIG["影子嫌疑清单<br/>（网关拒绝记录 + 出口画像 + 账单对账 + 仓库扫描）"] --> TRI{"分诊：是否已有<br/>敏感数据出域外部 LLM？"}
    TRI -->|"是"| STOP["立即处置：阻断出口 + 吊销涉事密钥<br/>+ 走事件响应流程（教程 15-架构师进阶/17-Agent治理与合规框架 §8.3）<br/>合规评估是否触发通报义务（教程 19-AI治理与合规/02-数据隐私与偏见检测）"]
    TRI -->|"否"| VAL{"业务价值判定<br/>（真实调用量/解决什么问题/是否重复造轮子）"}
    VAL -->|"有真实价值"| ADOPT["收编路径：按 Golden Path 重走<br/>评估 → 登记（§4）→ 接入平台护栏/观测/计量<br/>（教程 21-架构决策与工程方法论/01-平台工程与组织采纳 §二）"]
    VAL -->|"实验废弃/重复能力"| RETIRE["限期下架 + 数据处置<br/>（§6 下线流程）"]
    ADOPT --> LIVE["清单状态 REGISTERED → PILOT<br/>→ PROD（灰度门禁放行）"]
    STOP --> LESSON["复盘必答：为什么平台没能<br/>承接这个场景？→ 补 Golden Path 模板"]
```

两条运营原则比流程本身更重要。其一，**收编优先于惩罚**：影子团队被处罚一次，下一个影子会学会把调用拆散、把流量藏进夜间批次——发现成本指数级上升；收编给路（评估、登记、迁移有平台团队陪跑），影子才会回流到治理视野。其二，**每个影子都是平台的需求信号**（[教程 21-架构决策与工程方法论/01-平台工程与组织采纳] 的采纳度量）：复盘必答"平台为什么没能让这个团队走正门"——是模板缺场景，还是接入文档看不懂，还是登记流程太重。

### 5.4 影子发现的三类新信号：流量、日志、云资源

§5.2 的四类信号偏"已知出口"；真实环境里影子还会从侧面漏出来。补三类**不需要对方配合**的扫描信号：

| 信号源 | 具体查询 | 典型误报 | 置信度 | 处置 |
|--------|---------|---------|:---:|------|
| **网关流量画像** | 未知 `X-Agent-Id`、未登记路由、单源 token 突增、非工作时段批量调用 | 压测、内部工具、供应商回调 | 中 | 先确认流量归属，再进嫌疑队列 |
| **应用日志挖掘** | 日志中出现 LLM SDK 的 User-Agent、`base_url` 指向外部 API、API Key 前缀、模型名常量 | 已登记服务的正常日志 | 中高 | 按服务名反查清单；未登记即嫌疑 |
| **云资源扫描** | NAT/出口日志命中 LLM 域名、Secrets Manager 中的模型 Key、GPU/向量库实例、函数计算里的模型环境变量、SaaS OAuth 授权 | 共享网关、测试环境 | 高 | 资源 owner + 账单标签 + 清单三方对账 |
| **代码与制品扫描** | 依赖树中的 LLM SDK、镜像层里的 Key、Notebook 中的硬编码调用 | 依赖传递、示例代码 | 中 | 结合运行流量确认是否真在调用 |

扫描的边界要写进制度：**只扫系统、密钥与账单，不扫员工个人设备与通信内容**；命中后先找资源 owner 核实，不直接定性为违规。信号的价值不在"抓人"，而在**把不可见的成本与数据流变成可见的治理对象**——这正是 [教程 11-企业级架构主干/08-成本治理与Token计量] 的账单对账与 [教程 11-企业级架构主干/12-安全与权限控制] 的密钥治理在影子场景的合流。

### 5.5 影子治理的运行节奏与健康指标

影子治理不是一次性专项行动，而是月度节奏：

| 指标 | 定义 | 健康方向 |
|------|------|---------|
| 影子存量 | 嫌疑队列中未处置的条目数 | 下降 |
| 平均收编周期 | 从发现到 REGISTERED/PILOT 的天数 | 下降（建议 < 30 天） |
| 平台承接率 | 走平台网关的 LLM 流量 / 全部 LLM 流量 | 上升 |
| 重复出现率 | 同一团队二次出现影子的比例 | 下降 |
| 账单对齐率 | 清单内 Agent 计量 / 供应商账单 | 接近 100% |

**失败模式**要提前承认：惩罚文化会让影子转入地下（加密出口、个人账号、夜间批处理）；只扫生产会漏掉测试环境的真实数据调用；允许名单长期不清理会把影子"洗白"；没有 owner 的嫌疑条目永远结不了案。对策分别对应：收编优先、全环境覆盖、允许名单季度复核、每条嫌疑必须指派 owner 与期限。

## 六、Agent 下线退役全流程

### 6.1 为什么下线比上线难

上线有闸门，下线没有流程——这是大多数 Agent 平台的真实状态。后果在监管和工程两侧同时出现：监管侧，备案了的服务终止后不注销，台账与真实世界脱节，下次问询先自证清白（注销时限见 [教程 19-AI治理与合规/04-算法备案与监管报送运营 §4.1]）；工程侧，"删掉部署"不等于下线——上游调用方还在打（重试、缓存、别人的调度脚本）、数据还在留存区占着合规义务、清单里的僵尸条目让对账永远差一笔。

下线退役的本质是**把一个 agentId 在所有治理设施里的存在有序归零**：流量、数据、依赖、台账，缺一不可。

### 6.2 五阶段状态机

```mermaid
stateDiagram-v2
    [*] --> ACTIVE : 已登记并上线（§4 闸门）
    ACTIVE --> DEPRECATED : 下线决议通过<br/>发弃用通告（Deprecation/Sunset 头）
    DEPRECATED --> SUNSET : Sunset 日期到达，熔断新流量
    DEPRECATED --> TRAFFIC_ZERO : 安全事件强制下线（跳过宽限期）
    SUNSET --> TRAFFIC_ZERO
    TRAFFIC_ZERO --> DATA_DISPOSED : 数据处置执行完毕<br/>（留存矩阵 + 被遗忘权落点）
    DATA_DISPOSED --> ARCHIVED : 证据包归档（审计/事件/备案材料）
    ARCHIVED --> RETIRED : 台账销账：状态置 RETIRED
    RETIRED --> [*]

    note right of DEPRECATED
        备案注销义务：终止服务起
        20 个工作日内（教程 19-AI治理与合规/04-算法备案与监管报送运营 §4.1）
    end note
```

**阶段一：下线评估**。从清单反查事实，产出下线评估报告：`downstreamConsumers` 列出谁依赖我（清单的拓扑字段第一次兑现价值）；观测层拉 90 天调用量与调用方分布（[教程 11-企业级架构主干/03-全链路可观测性]），识别清单没登记的暗依赖；数据处置清单预生成——这个 Agent 的会话记忆、向量库 namespace、归档分层、审计日志各占哪些存储、各自的法定留存期还剩多久。

**阶段二：弃用通告与流量归零**。对下游 API 消费方，启用弃用协议：响应头带 `Deprecation` 与 `Sunset` 日期、弃用文档链接（Spring Framework 7.0 的 `StandardApiVersionDeprecationHandler` 原生支持，[教程 11-企业级架构主干/20-API版本管理与产品化 §4.2]）；对 Agent 会话用户，产品内通告 + 迁移指引。宽限期结束后熔断新流量（限流规则摘除路由，[教程 11-企业级架构主干/11-容错与弹性设计]），但**归零的判定不看代码删没删，看观测数据**：调用量为 0 且持续 14 天（窗口覆盖月度批任务），才算 `TRAFFIC_ZERO`。灰度发布层的 sunset 状态（[教程 11-企业级架构主干/10-灰度发布与版本管理 §3.6] 模型下线迁移四步法）在这里逐版本执行。

**阶段三：数据处置**。按预生成清单逐存储执行，且必须**先对账留存义务，再执行删除**：

| 数据落点 | 处置动作 | 约束 |
|---------|---------|------|
| 会话记忆（ChatMemory 持久化） | 删除表分区/键空间 | 逐租户确认，[教程 11-企业级架构主干/06-历史记录持久化与合规 §5] |
| 归档/冷存储 | 未满法定留存期的**先转合规留存区**（只读、单独密钥），到期自动销毁；已满期的直接删除 | 留存矩阵，[教程 11-企业级架构主干/06-历史记录持久化与合规 §6.2] |
| 向量库 | 删除本 Agent 的 namespace/collection | 被遗忘权落点之一：墓碑标记（[教程 15-架构师进阶/17-Agent治理与合规框架 §4.6]） |
| 评估集/微调数据 | 移除本 Agent 产生的样本；引用共享语料的重生成评估集 | 被遗忘权落点之二：评估集重生成 |
| 审计日志 | **不随 Agent 下线删除**——按全站留存策略独立管理；与该 Agent 实体的直接关联断链（映射表销毁） | 被遗忘权落点之三：审计断链；留存与隐私调和同教程 15-架构师进阶/17-Agent治理与合规框架 §6.4 |
| Prompt 版本/工具配置 | 归档进只读版本库（不再可发布） | 供事后回溯与事件复盘 |

**阶段四：归档**。打包下线证据包：弃用通告时间线、流量归零曲线截图（观测导出）、数据处置执行记录、该 Agent 的备案与评估材料（[教程 19-AI治理与合规/04-算法备案与监管报送运营 §5] 的证据管道直接复用出"终版报告"）。证据包是监管问询"服务哪去了、数据怎么处理的"的唯一答案。

**阶段五：台账销账**。清单状态置 `RETIRED`（记录本身保留——按台账留存策略保留数年，供审计与依赖考古）；备案注销在终止服务起二十个工作日内办结（[教程 19-AI治理与合规/04-算法备案与监管报送运营 §4.1]）；工具注册、密钥、配额、路由表中的残留条目全部回收。`RETIRED` 不是删除——**agentId 永不复用**，避免新旧流量在观测与审计里混叠。

### 6.3 退役服务的工程实现

状态推进器把五阶段做成工单流（概念代码）：

```java
// 概念代码：下线状态推进——每步前置校验，不满足则拒绝推进
@Component
public class DecommissionService {

    private final InventoryQuery inventory;
    private final TrafficEvidenceQuery traffic;   // 观测层查询（教程 11-企业级架构主干/03-全链路可观测性、04-工具执行可观测与审计）
    private final DataDisposalExecutor disposal;  // §6.2 数据处置执行器

    public DecommissionService(InventoryQuery inventory,
                               TrafficEvidenceQuery traffic,
                               DataDisposalExecutor disposal) {
        this.inventory = inventory;
        this.traffic = traffic;
        this.disposal = disposal;
    }

    /** SUNSET → TRAFFIC_ZERO：归零由观测数据判定，不由人宣布 */
    public Mono<Void> confirmTrafficZero(String agentId, int quietDays) {
        return traffic.hasCallsSince(agentId, Duration.ofDays(quietDays))
            .flatMap(has -> has
                ? Mono.error(new IllegalStateException(
                    "agent " + agentId + " 仍有调用，禁止推进到 TRAFFIC_ZERO"))
                : inventory.transition(agentId,
                    LifecycleStatus.SUNSET, LifecycleStatus.TRAFFIC_ZERO));
    }

    /** TRAFFIC_ZERO → DATA_DISPOSED：按预生成清单执行，输出处置记录进证据包 */
    public Mono<DisposalReport> disposeData(String agentId) {
        return disposal.execute(agentId);   // 内部按 §6.2 矩阵逐存储执行并留痕
    }
}
```

### 6.4 下线残留清理检查单：删部署只是第一项

下线事故的典型形态不是"没关服务"，而是"服务关了，残留还在"——路由还在引流、密钥还能调用、数据还占着留存义务、告警还在半夜叫人。下面这张检查单按域分组，每一项都要有**完成证据**，不能只打勾：

| 域 | 检查项 | 完成证据 |
|----|--------|---------|
| **流量与路由** | DNS 记录、网关路由、负载均衡、CDN 回源、防火墙规则、Feature Flag | 配置变更记录 + 抓包/探测确认无流量 |
| **身份与密钥** | API Key、服务账号、OAuth 授权、mTLS 证书、Secrets Manager 条目 | 吊销记录 + 调用失败日志 |
| **配置与配额** | 配置中心条目、限流规则、配额、模型路由权重 | 配置删除记录 + 路由快照 |
| **数据** | 向量库 namespace、会话分区、缓存、对象存储、备份（按留存期）、评估样本 | 删除/归档记录 + 抽样检索为空 |
| **观测** | 仪表盘、告警规则、探针、值班轮转、成本标签 | 删除记录 + 下个周期无告警 |
| **合同与财务** | 供应商最低消费、预留容量、分摊标签 | 合同变更/终止确认 + 账单核对 |
| **合规** | 备案注销、DPA 删除确认、材料留存 | 注销回执 + 供应商删除确认函 |
| **文档与代码** | 状态页、API 文档、Runbook、CI 流水线、代码仓库归档、清单状态 | 文档下线记录 + 清单 `RETIRED` |

三条完成判据：① **每项有证据链接**（截图不算，要可复核的记录）；② **owner 签字**（谁确认这一域清干净）；③ **`RETIRED` 后 30 天复审一次**——残留往往在"以为删完了"之后才暴露，复审是最后一道网。清单本身也应版本化，新增数据落点或新供应商时同步扩充。

## 七、适用场景与不适用场景

**适用场景**：

- Agent 平台团队建立统一的资产台账与上线闸门（未登记不部署）
- 企业出现裸调 LLM API 的影子成本/合规风险，需要系统化发现与收编
- Agent 服务终止运营：依赖方通知、流量归零、数据处置、备案注销、台账销账的全流程
- 监管问询需要回答"我们有哪些 Agent、谁负责、数据在哪、下线的怎么处理的"
- B2B 交付中客户要求证明供应商侧的 Agent 资产治理能力

**不适用场景**：

- 个人实验、尚未接入任何真实数据的一次性原型（闸门会增加摩擦；进入企业环境或接触真实用户数据那一刻起适用）
- 只有一个 Agent、一个团队的小型项目（清单退化为一张表格即可，网关兜底等设施待规模化后再建）
- 已有成熟 CMDB 且 Agent 变更频率极低的企业（可先在 CMDB 扩展字段，不必新建系统——但"活清单 + 自动消费方"的设计原则不变）

## 八、总结

| 要点 | 一句话 |
|------|--------|
| 活清单 | 资产清单是运行时数据，由闸门/影子识别/下线三个自动化设施消费——只给审计看的清单注定过期 |
| 登记什么 | 身份、负责人、密级、模型（引用注册表）、Prompt 版本、工具、数据源（引用卡片）、备案状态、拓扑、生命周期 |
| 索引不是复制品 | 模型注册表与数据卡片是权威源，清单只存引用——单源原则防字段漂移 |
| 上线闸门 | CI/CD 流水线 + 网关运行时兜底双闸门，未登记不部署 |
| 影子治理 | 出口画像/账单对账/仓库扫描/网关对账四信号发现；先分诊数据敏感性再定收编或下架；收编优先于惩罚 |
| 下线五阶段 | 下线评估 → 弃用通告与流量归零（观测判定）→ 数据处置（留存矩阵 + 被遗忘权三落点）→ 证据归档 → 台账销账 |
| agentId 永不复用 | RETIRED 是状态不是删除，避免观测与审计中的新旧混叠 |

资产清单是治理体系里最不起眼、又最被反复依赖的一张表：上线闸门查它、影子识别对它、监管问询翻它、下线退役靠它反查依赖。它把散落在教程各篇的治理能力（灰度门禁、成本计量、留存策略、备案台账）用 `agentId` 一个键串起来——这也是治理从"每篇各自为战"走向"体系化运营"的那颗钉子。

### 合上书自测

1. 判断一张资产清单是不是"活的"判据是什么？三个自动化消费方分别消费它做什么？
2. 为什么清单只存引用不复制字段？"模型/Prompt 版本/数据/备案"四个字段的权威源各是哪个设施？
3. 双闸门分别卡在哪条路径上？流水线闸门可以被怎样绕过、兜底闸门怎么补？
4. 影子发现的四个信号源中，哪个不依赖"对方写代码"？为什么它置信度高？
5. 流量归零的判定为什么看观测数据而不是看代码删没删？`agentId` 为什么永不复用？
6. 五类资产里，哪条关系能回答"换个模型会影响谁"、哪条能回答"删一份数据要动哪些 Agent"？
7. 网关流量、应用日志、云资源扫描三类新信号各自的典型误报是什么？为什么扫描边界要限定在系统与账单？

> **本篇之后的路**：清单里的模型、工具、数据源大多来自外部供应商——它们的数据条款、退出义务与 SLA 赔付，正是 `06-模型供应商合同与SLA审查.md` 的审查对象；而清单的"备案状态"列怎么随变更与注销流转，回到 `04-算法备案与监管报送运营.md`。

> **想深入？→ [教程 19-AI治理与合规/04-算法备案与监管报送运营]**：清单中"备案状态"列的完整运营流程与注销时限。
> **想深入？→ [教程 15-架构师进阶/17-Agent治理与合规框架 §8]**：上线治理检查清单——本文闸门所守护的检查项全集。
> **想深入？→ [教程 21-架构决策与工程方法论/01-平台工程与组织采纳]**：影子问题的人和组织视角——Golden Path 与采纳度量。

## 参考来源

- [教程 21-架构决策与工程方法论/01-平台工程与组织采纳]——影子 Agent 动机段与 Golden Path 方法论
- [教程 15-架构师进阶/18-多模型协作与供应策略 §6.2]——模型注册表（清单"模型"列的权威源）
- [教程 11-企业级架构主干/10-灰度发布与版本管理]——版本门禁、模型漂移与下线迁移
- [教程 11-企业级架构主干/20-API版本管理与产品化 §4.2]——`Deprecation`/`Sunset` 弃用协议头
- [教程 11-企业级架构主干/06-历史记录持久化与合规 §6.2]——数据留存期限矩阵
- [教程 15-架构师进阶/17-Agent治理与合规框架 §4.6、§6.4]——被遗忘权三落点与留存调和
- [教程 19-AI治理与合规/04-算法备案与监管报送运营]——备案状态权威源与注销时限
