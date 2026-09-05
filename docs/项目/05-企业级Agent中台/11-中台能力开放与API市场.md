# 项目 05：企业级 Agent 中台 — 11-中台能力开放与 API 市场

> **定位**：中台从"三业务线定制承接"转向"能力商品化"——业务线**自助接入**（SDK + 声明式配置，接入周期从两周压到一天）、能力**目录化**（API 市场：有什么能力、SLA 几级、怎么计费、评分如何）、对外**受控开放**（开放网关：API Key / OAuth 客户端凭证双轨）。v3 的注册中心、v6 的配额归因、v9 的档位路由在本迭代被重新组装成"市场"。本篇遵循全项目「学习态」口径（[00-需求分析与架构设计 §3.1]）：生产态的双新增（独立进程 **open-gateway** + 独立依赖 jar **agent-sdk**）在学习态落为 **`open/` 包下的两个子包**——`open/gateway`（能力开放网关，同进程 8081）与 `open/sdk`（SDK 风格客户端包）。**SDK 门面 / 凭证续期 / SLA 策略 / 开放网关鉴权代码完整可手写（一行不省略）**；OAuth 轨保留概念讲解并按铁律 0 标注（本地仓库未下载相关 jar，不得写成真实 API）。
>
> 「遇到阻塞？→ [教程 04-企业级架构主干/11-安全与权限控制 §API Key 与 OAuth]、[教程 04-企业级架构主干/00-管控分离架构 §控制面职责]、[教程 04-企业级架构主干/06-多租户隔离与资源治理 §配额分级]；凭证链前置见 [02-LLM网关独立.md §3.6/§3.9]，目录前置见 [04-工具服务化与注册中心.md §3.1]」

---

## 1. 需求与上一版痛点（四问）

| 问 | 答 |
|----|----|
| **新增了什么需求** | 5 条新业务线（HR/法务/供应链/营销/行政）**自助**接入中台；能力有公开目录（搜得到、看得到 SLA 与价格）；调用方按 SLA 分级获得差异化保障；外部合作伙伴（供应商/经销商系统）经**受控通道**使用部分能力 |
| **影响了哪些模块** | 新增 `open/sdk`（SDK 风格客户端包，生产态 = 业务侧依赖 jar `agent-sdk`）与 `open/gateway`（能力开放网关包，生产态 = 独立进程 open-gateway）；`toolhub/registry` 升级出能力目录视图（含 SLA/定价/评分）；`controlplane/policy` 增加 SLA 与计费策略；`controlplane/prompt` 不变（能力市场只卖"入口"，不卖 Prompt 资产）；`business/hr` 作为首条"自助接入"试点线（示意接入方） |
| **架构如何演进** | 中台入口从"内网直连 + 人肉对接"演进为"SDK 声明式 + 目录自助 + 开放网关分级鉴权"；治理对象从"业务线"泛化为"接入方"（内部业务线 + 外部合作伙伴同一模型） |
| **上一版痛点是什么** | 接入靠中台 3 人团队人肉对接（每线两周起）；能力没有目录——新业务线不知道 order.query 能不能用、怎么用；无 SLA 承诺——故障时"谁先恢复"靠喊；对外没有受控通道，合作伙伴要走"内网穿透+共享 Key"的野路子 |

| v9 痛点 | 本次迭代对策 |
|---------|-------------|
| 接入周期两周起、中台团队成瓶颈 | open/sdk：声明式配置 + 凭证自动续期，一天自助接入（§3.1） |
| 能力不可见、重复问询 | 能力目录：registry 升级出能力卡视图（能力/SLA/价格/评分/文档，§3.2） |
| 无 SLA 承诺、故障互相扯皮 | 金/银/铜三级 SLA，映射到资源保障策略（§3.2） |
| 对外开放无受控通道 | open/gateway：API Key（简单场景）+ OAuth 客户端凭证（合作伙伴，二期）（§3.4） |

**先答三问（整个 open 包）**：①它是干什么的？——中台的"前台"：把 v2-v9 沉淀的能力（对话/工具/检索）包装成**可被发现的商品**（目录）、**可被自助消费的商品**（SDK）、**可被受控售卖的商品**（开放网关鉴权与配额）。②为什么此刻才需要？——v9 之前中台只有 3 条"亲生"业务线，接不接入、怎么接入都是中台团队和业务团队一对一谈判的事，"商品化"没有对象；v9 之后能力分层（任务档位）、成本可归因（计量）、工具有目录（注册中心），商品化的**原材料**才齐了。③为什么是"网关 + SDK"两个东西？——因为接入方有两类且诉求相反：内部业务线要的是**开发体验**（引依赖、写配置、注入门面就能用），外部合作伙伴要的是**安全边界**（不能进内网、只能调订阅的能力、密钥可单点吊销）。一个组件同时讨好两类人必然两头不讨好，所以拆成 SDK（对内体验）与开放网关（对外边界），生产态它们甚至不在同一信任域里。

### 1.1 本节核对（四问）

- 四问完整；对策落点：SDK→§3.1、目录/SLA→§3.2、市场运营→§3.3、开放网关→§3.4、组装→§3.5。
- 「影响了哪些模块」的包名与本工程实际结构一致：`toolhub/registry`（[04-工具服务化与注册中心.md]）、`controlplane/policy`（[03-ControlPlane建设.md]、[06-业务线隔离与资源治理.md §3.2]）。

## 2. 开放架构全景（学习态）

**原理先行——为什么开放网关是"新增入口"而不是改造 llm-gateway**：llm-gateway 的存在意义是"数据面薄网关"（[02-LLM网关独立.md §2] 的边界纪律：鉴权、计量、路由三件事，不做语义）。而"开放语义"要处理的是另一族问题：鉴权形态不同（API Key/OAuth 对外，短期凭证对内）、配额口径不同（开放配额按接入方而非业务线）、审计深度不同（对外审计要求可追溯 到具体合作伙伴合同）。把开放语义塞进 llm-gateway，薄网关立刻变厚——每一层安全边界都应该有自己的门。所以 open-gateway 是**新增的第二道门**，它鉴权之后**以内网身份**复用既有能力（凭证链、目录、配额、路由全部复用，不重建）。

```mermaid
flowchart TB
    subgraph INNER["接入方（生产态 = 独立进程/外部系统）"]
        SDK1["business/hr 示意接入方<br/>只依赖 open.sdk.api"]
        PART["合作伙伴系统（外部）"]
    end
    subgraph APP["demo.demo05 单应用（学习态，端口 8081）"]
        subgraph OPEN["open 包（本次新增）"]
            SDK["open/sdk<br/>门面 + 凭证自动续期<br/>（生产态 = agent-sdk jar）"]
            OG["open/gateway<br/>API Key 鉴权 / 凭证验证<br/>能力订阅校验 / 路由<br/>（生产态 = open-gateway 独立进程）"]
        end
        subgraph PLATFORM["中台既有能力（v2-v9 包）"]
            DIR["toolhub/registry<br/>能力目录（v4 升级视图）"]
            CHAT["platform/chat<br/>会话编排"]
            GW["gateway<br/>分档路由/计量"]
            POL["controlplane/policy<br/>SLA/计费/配额策略"]
        end
    end

    SDK1 -->|"进程内接口缝<br/>OpenAgentClient"| SDK
    SDK -->|"接口缝 CapabilityGateway<br/>（生产态 = HTTP + 短期凭证）"| OG
    PART -->|"公网 + X-Api-Key<br/>生产态经独立进程"| OG
    SDK1 -.->|"目录浏览"| OG
    SDK -.->|"启动目录校验"| OG
    OG -->|"验身份→映射命名空间"| CHAT
    CHAT --> GW
    OG -->|"订阅/存在性校验"| DIR
    POL -.->|"SLA/计费策略<br/>（学习态同进程读取）"| OG

    style OPEN fill:#fff9c4
    style PLATFORM fill:#e8f5e9
```

**关键决策**：开放网关是**新增入口**而不是改造 llm-gateway——llm-gateway 保持"数据面薄网关"（v2 的边界纪律），鉴权形态、配额口径、审计深度都不同的"开放语义"由 open/gateway 承接，再以**内网短期凭证**调用内部能力（复用 v2 凭证链 `gateway.security.CredentialVerifier`，ADR-033）。

**学习态/生产态映射（open 包双胞胎，全项目映射规则 [00-需求分析与架构设计 §3.1] 的应用）**：

| 生产态元素 | 学习态等价物 | 为什么等价 |
|-----------|-------------|-----------|
| open-gateway 独立进程（公网入口，独立端口） | `open/gateway` 子包（同进程 8081，`/open/**` 路径） | 包边界 + WebFilter 路径门槛 = 进程边界的预切割线；生产态整包搬出即可 |
| agent-sdk 独立依赖 jar（业务方 pom 引入） | `open/sdk` 子包（同工程；接入方只 import `open.sdk.api`） | SDK 的本质是"门面 + 自动装配"，包边界已能演练全部分层；独立 jar 的发布机制（SPI 自动装配）保留完整讲解与「生产态升级」 |
| SDK → 网关 HTTP 调用（短期凭证） | `CapabilityGateway` 接口缝（进程内直调，凭证照传） | 接口签名 = 线上协议；拆分时实现换成 HTTP 客户端，调用方零改动（与 `ToolRegistry`"v1 进程内、v4 远程"同一范式） |
| 密钥表由 policy-service 下发、加密存储 | `bootstrap/OpenConfig` 启动种子（环境变量注入） | 登记动作的学习态等价物；密钥同样不落明文（硬性规则 9） |

> **每处学习态降级都带「学习态：… ／ 生产态：…」对照**。你在本篇学的是**开放语义的分层**（鉴权轨、目录、SLA、计费）——物理拆分只是把这些包变成进程，属于部署动作而非设计动作。

### 2.1 本节核对（开放架构全景）

- 全景图中开放网关与内部网关（gateway 包）职责分离；能力目录复用 registry（ADR-031），无第二个"真相源"——`InMemoryCapabilityDirectory` 的"工具型能力存在性判定"直接调 `ToolCatalogService.get()`（§3.2 代码可证）。
- open/sdk 只被接入方依赖、open/gateway 只依赖既有包的 api 层与 gateway.security——依赖方向无环（与 §3.5 ArchUnit 口径一致）。

## 3. 关键实现

### 3.1 open/sdk：SDK 风格客户端（声明式自助接入）

**原理先行——SDK 凭什么把接入周期从两周压到一天**：两周去哪了？人肉对接模式下，每一周都耗在"约定"上：端点地址、鉴权方式、请求体字段、事件协议、降级语义……SDK 的做法是**把约定固化成代码**：端点/身份/能力声明收敛为一份配置（`demo05.open.sdk.*`），鉴权与续期收敛为一个后台组件（凭证续期器），调用收敛为一个门面接口（`OpenAgentClient`）。业务方写的每一行代码都只剩"业务"。**自动装配**是压垮最后一公里的一环：业务方连"创建客户端 Bean"都不用写——引依赖即得门面。这件事在 Spring Boot 里的标准机制是**自动配置类 + 注册文件**：

- **自动配置类**：一个标注 `@AutoConfiguration` 的配置类，用 `@Bean` 方法把门面、续期器、属性类装配成 Bean。它等价于普通 `@Configuration`，只是语义上声明"我是给别的工程用的装配件"。
- **注册文件**：真正的魔法在 `META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports`——一行一个自动配置类的全限定名。Boot 启动时由 `ImportCandidates.load` 读取这个文件加载装配（这是 Boot 2.7+ 的机制；Boot 2.6 及以前走 `spring.factories` 文件，Boot 3 起该旧机制对自动配置已失效——所以今天只写 imports 文件）。**接入方应用根本不扫描 SDK 的包**，装配照样发生：这就是"引依赖即用"的机制本质。
- **两轨互斥的扫描行为**（Boot 4.1.0 字节码实证）：`AutoConfigurationExcludeFilter` 只排除"是 `@Configuration` **且**已登记进 imports 文件"的类。学习态下 `OpenSdkAutoConfiguration` 在本工程包内、**未登记** imports 文件 → 组件扫描正常发现它（`match()` 返回 false 的分支）；生产态登记后 → 接入方组件扫描自动跳过它（防重复装配）。

**先答三问（open/sdk 整体）**：①它是干什么的？——业务线接入中台的"遥控器"：声明式配置 + 凭证自动续期 + 对话门面。②为什么此刻需要？——v9 的痛点是接入靠人肉对接；SDK 把"约定"固化为"代码与配置"，中台团队从对接中解放。③为什么这么写？——三个纪律：门面接口放 `api` 子包（业务方唯一可见面）、实现与属性类放 `internal`（SDK 内部可自由重构）、装配类用 `@AutoConfiguration`（生产态可整体发布为 jar）。**凭证自动续期**是 SDK 最值钱的一个组件——它让业务代码永远接触不到"过期凭证"这个概念。

**pom.xml（生产态形态——业务线应用需添加依赖；学习态不造 jar，无需此步）**：

```xml
<dependency>
    <groupId>demo</groupId>
    <artifactId>agent-sdk</artifactId>
    <version>1.0.0</version>
</dependency>
```

**配置（两段式：`application.yaml` 全局骨架见 [01-最小Demo搭建.md §3.2]，v10 增量写在 `application-demo05.yaml`；生产态 = 业务线应用自己的 yaml + 业务线自己的 profile）**：

```yaml
# application-demo05.yaml 追加（v10 增量：open/sdk 声明式接入——这就是 hr 线"全部的接入代码"）
demo05:
  open:
    sdk:
      accessor-id: hr                       # 接入方身份（对应开放网关登记的 accessorId）
      long-term-key: ${DEMO05_HR_ACCESSOR_KEY}   # 长期密钥（凭证签发用，非调用凭证；环境变量注入，不落明文）
      capabilities:                         # 声明使用的能力（对应能力目录 capability id）
        - id: agent.chat
          tier: L1                          # 任务档位（v9，[10-多模型路由与成本深化.md §2]）
        - id: hr.policy-qa
        - id: order.query
      sla: silver                           # 期望 SLA 档（金/银/铜，见 §3.2；缺省即 silver）
```

> **学习态与生产态的配置差异**：生产态配置有 `endpoint`（指向 open-gateway 的公网/内网地址），因为 SDK 与网关隔进程；学习态同进程，`CapabilityGateway` 接口缝直连，`endpoint` 无从谈起——这正是"接口缝替换线上协议"后配置面缩小的直接证据。其余字段（身份/密钥/能力声明/SLA）学习态原样保留，演练价值不减。

**`open/sdk/OpenSdkAutoConfiguration.java`**：

```java
package demo.demo05.open.sdk;

import demo.demo05.open.gateway.api.CapabilityGateway;
import demo.demo05.open.sdk.api.OpenAgentClient;
import demo.demo05.open.sdk.internal.DefaultOpenAgentClient;
import demo.demo05.open.sdk.internal.OpenSdkProperties;
import demo.demo05.open.sdk.internal.SdkCredentialRefresher;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

/**
 * open-sdk 装配声明（生产态 = agent-sdk jar 的自动装配入口）。
 * 学习态：本类在工程包内且未登记 AutoConfiguration.imports → 被根启动类组件扫描发现
 * （AutoConfigurationExcludeFilter 只排除「@Configuration 且已登记 imports」的类——Boot 4.1.0
 * AutoConfigurationExcludeFilter.match() 字节码实证）。
 * 生产态：登记进 META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports，
 * 接入方应用不扫描本包也能装配成功——「引依赖即用」的机制本质（§3.1 原理讲解）。
 */
@AutoConfiguration
@EnableConfigurationProperties(OpenSdkProperties.class)
public class OpenSdkAutoConfiguration {

    @Bean
    public SdkCredentialRefresher sdkCredentialRefresher(OpenSdkProperties props,
                                                         CapabilityGateway gateway) {
        return new SdkCredentialRefresher(props, gateway);
    }

    @Bean
    public OpenAgentClient openAgentClient(OpenSdkProperties props,
                                           SdkCredentialRefresher refresher,
                                           CapabilityGateway gateway) {
        DefaultOpenAgentClient client = new DefaultOpenAgentClient(props, refresher, gateway);
        client.validateOnboarding();   // 启动自检：声明能力必须全部在目录——fail-fast，配置错误不放过夜
        return client;
    }
}
```

**关键点解读**：装配顺序由 Bean 方法参数决定——`sdkCredentialRefresher` 先创建（构造期完成首次凭证签发），`openAgentClient` 后创建并做目录校验。**启动自检放在装配里而不是第一次调用时**：声明了一个目录里不存在的能力（拼错 id、能力已下线）属于配置错误，必须在启动时爆炸，而不是等到线上第一个请求 404——SDK 产品化的基本功。

**`open/sdk/internal/OpenSdkProperties.java`**：

```java
package demo.demo05.open.sdk.internal;

import java.util.List;

import demo.demo05.controlplane.policy.api.SlaTier;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** 声明式接入配置（前缀 demo05.open.sdk）。生产态前缀由 SDK 品牌定（如 agent.sdk），机制相同。 */
@ConfigurationProperties(prefix = "demo05.open.sdk")
public record OpenSdkProperties(
        String accessorId,               // 接入方身份（"hr"），对应开放网关登记表
        String longTermKey,              // 长期密钥（换短期凭证用；业务代码永远不直接拿它调能力）
        List<CapabilityRef> capabilities,   // 声明使用的能力
        SlaTier sla                      // 期望 SLA 档
) {
    public record CapabilityRef(String id, String tier) {}

    /** 紧凑构造器：缺省值在属性侧归一，消费方永远拿到合法对象。 */
    public OpenSdkProperties {
        capabilities = capabilities == null ? List.of() : List.copyOf(capabilities);
        if (sla == null) {
            sla = SlaTier.SILVER;   // 市场默认档：银牌（§3.2 表）
        }
    }
}
```

**关键点解读**：record 的**紧凑构造器**在字段赋值前运行，是属性类做"缺省归一"的最佳位置——比"消费方各自判 null"收敛（一处归一 vs N 处防御），比 `@PostConstruct` 补丁早（构造完成即合法）。`SlaTier` 枚举定义在 `controlplane/policy/api`（§3.2）——SDK 直接复用平台契约类型，避免第三份枚举定义漂移；生产态 SDK jar 会自持枚举并用线上协议映射（见本节末「生产态升级」）。

**`open/sdk/internal/SdkCredentialRefresher.java`**——凭证自动续期（v2 的 15 分钟短期凭证，SDK 在 10 分钟处主动换新，业务代码永远不接触过期凭证）：

```java
package demo.demo05.open.sdk.internal;

import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import demo.demo05.open.gateway.api.CapabilityGateway;
import demo.demo05.open.gateway.api.OpenCredential;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import reactor.core.publisher.Mono;

/** 短期凭证续期器：10 分钟主动换新（15 分钟 TTL 的前 2/3），失败沿用旧凭证并退避重试。 */
public class SdkCredentialRefresher {

    private static final Logger LOG = LoggerFactory.getLogger(SdkCredentialRefresher.class);
    private static final Duration RENEW_EVERY = Duration.ofMinutes(10);   // TTL 15min 的 2/3 节律
    private static final Duration BOOTSTRAP_TIMEOUT = Duration.ofSeconds(5);

    private final OpenSdkProperties props;
    private final CapabilityGateway gateway;
    private final AtomicReference<OpenCredential> current =
            new AtomicReference<>(new OpenCredential("", 0L));

    public SdkCredentialRefresher(OpenSdkProperties props, CapabilityGateway gateway) {
        this.props = props;
        this.gateway = gateway;
        // 构造期同步初始化：block 只发生在 Spring 启动主线程（非 EventLoop），且有 5s 上限——不违反
        // WebFlux「EventLoop 禁 block」铁律。失败不阻断启动：沿用空凭证，由定时任务重试。
        gateway.issueCredential(props.accessorId(), props.longTermKey())
                .doOnNext(current::set)
                .onErrorResume(e -> {
                    LOG.warn("首次凭证签发失败（10 分钟后自动重试）: {}", e.getMessage());
                    return Mono.empty();
                })
                .block(BOOTSTRAP_TIMEOUT);
        REFRESHER.scheduleAtFixedRate(this::refreshSafe,
                RENEW_EVERY.toMillis(), RENEW_EVERY.toMillis(), TimeUnit.MILLISECONDS);
    }

    /** 当前有效凭证（业务代码不感知续期节奏）。 */
    public OpenCredential current() {
        return current.get();
    }

    private void refreshSafe() {
        refresh()
                .doOnError(e -> LOG.warn("凭证续期失败，沿用旧凭证: {}", e.getMessage()))
                .subscribe();
    }

    private Mono<Void> refresh() {
        return gateway.issueCredential(props.accessorId(), props.longTermKey())
                .doOnNext(current::set)     // 成功后原子替换——读侧要么看到旧凭证、要么新凭证，永不空窗
                .then();
    }

    /** 单线程守护调度器：SDK 内部唯一的后台线程；daemon 不阻塞 JVM 退出。 */
    private static final ScheduledExecutorService REFRESHER =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "open-sdk-credential-refresher");
                t.setDaemon(true);
                return t;
            });
}
```

**关键点解读**（这是本篇最值得吃透的并发设计）：
- **2/3 节律**：15 分钟 TTL 在第 10 分钟换新——即使一次续期失败，旧凭证还剩 5 分钟寿命够两次重试（10 分钟后再试一次仍剩 0+，下一次就恢复）。续期节奏 = TTL 的 2/3 是凭证轮换的通用安全节律。
- **原子替换、永不空窗**：`AtomicReference.set` 是单次原子写，读侧 `current()` 要么拿到旧值要么拿到新值——不存在"读到一半"或"读到 null"的中间态。反面教材是"先置空再签发"，会把续期失败放大成调用失败。
- **失败静默降级**：续期失败只记日志、沿用旧凭证——SDK 的容错原则是"我的失败不能变成业务的失败"，直到旧凭证真的过期才会让请求失败（且错误信息可读）。
- **构造期 block 的边界**：WebFlux 铁律禁的是**EventLoop 线程**上的 block；Spring 上下文刷新发生在启动主线程，且这里给了 5 秒上限——有边界、有线程保证，才是"允许的 block"，这两个条件缺一不可。

**`open/sdk/api/OpenAgentClient.java`**——业务方唯一可见面：

```java
package demo.demo05.open.sdk.api;

import java.util.List;

import demo.demo05.platform.chat.api.AgentEvent;
import demo.demo05.toolhub.registry.api.CapabilityCard;

import org.springframework.http.codec.ServerSentEvent;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/** 中台能力门面：业务方只 import 本包（生产态 = agent-sdk jar 的对外契约）。 */
public interface OpenAgentClient {

    /** 对话：命名空间/凭证/降级标记全部由 SDK 处理，业务方只见对话流。 */
    Flux<ServerSentEvent<AgentEvent>> chat(
            String sessionId, String userId, String message);

    /** 能力目录（市场自助：搜得到、看得到 SLA 与价格）。 */
    List<CapabilityCard> catalog();

    /** 能力评价（点赞/点踩透传——市场评分闭环的数据源之一，§3.3）。 */
    Mono<Void> feedback(String capabilityId, boolean upvote);
}
```

**`open/sdk/internal/DefaultOpenAgentClient.java`**：

```java
package demo.demo05.open.sdk.internal;

import java.util.List;

import demo.demo05.open.gateway.api.CapabilityGateway;
import demo.demo05.open.gateway.api.OpenChatRequest;
import demo.demo05.open.gateway.api.OpenCredential;
import demo.demo05.open.sdk.api.OpenAgentClient;
import demo.demo05.platform.chat.api.AgentEvent;
import demo.demo05.toolhub.registry.api.CapabilityCard;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.codec.ServerSentEvent;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/** 门面实现：凭证取自续期器、能力声明取自配置，业务参数之外的东西一个都不让业务方操心。 */
public class DefaultOpenAgentClient implements OpenAgentClient {

    private static final Logger LOG = LoggerFactory.getLogger(DefaultOpenAgentClient.class);

    private final OpenSdkProperties props;
    private final SdkCredentialRefresher refresher;
    private final CapabilityGateway gateway;

    public DefaultOpenAgentClient(OpenSdkProperties props,
                                  SdkCredentialRefresher refresher,
                                  CapabilityGateway gateway) {
        this.props = props;
        this.refresher = refresher;
        this.gateway = gateway;
    }

    @Override
    public Flux<ServerSentEvent<AgentEvent>> chat(String sessionId, String userId, String message) {
        OpenCredential credential = refresher.current();
        if (credential.value().isEmpty()) {
            // 签发一直失败才会走到这：错误信息指向排查方向，而不是让业务方猜
            return Flux.error(new IllegalStateException(
                    "尚无有效开放凭证（签发失败待重试）——检查接入方登记与长期密钥配置"));
        }
        return gateway.chat(
                new OpenChatRequest(sessionId, userId, message, declaredIds()),
                credential.value());
    }

    @Override
    public List<CapabilityCard> catalog() {
        return gateway.catalog();
    }

    @Override
    public Mono<Void> feedback(String capabilityId, boolean upvote) {
        return gateway.feedback(capabilityId, upvote);
    }

    /** 启动自检（OpenSdkAutoConfiguration 装配时调用）：声明的能力必须全部在目录。 */
    public void validateOnboarding() {
        List<String> unknown = props.capabilities().stream()
                .map(OpenSdkProperties.CapabilityRef::id)
                .filter(id -> gateway.catalog().stream()
                        .noneMatch(card -> card.capabilityId().equals(id)))
                .toList();
        if (!unknown.isEmpty()) {
            throw new IllegalStateException(
                    "声明的能力不在能力目录: " + unknown + "（capability id 拼写不一致或能力未上架）");
        }
        LOG.info("能力目录校验通过：{}", declaredIds());
    }

    private List<String> declaredIds() {
        return props.capabilities().stream()
                .map(OpenSdkProperties.CapabilityRef::id)
                .toList();
    }
}
```

**关键点解读**：门面把三类参数各归其位——**身份**来自配置（accessorId），**凭证**来自续期器（业务方不可见、不可错），**能力集**来自声明（每次对话都带上，网关据此做订阅校验）。业务方函数签名里只有 `(sessionId, userId, message)` 三个业务参数——这就是"SDK 体验"的字面含义。

**`open/gateway/api/OpenChatRequest.java` 与 `OpenCredential.java`**（接口缝的请求/凭证契约——注意请求体里**没有身份字段**，身份只能来自凭证，§3.4 展开）：

```java
package demo.demo05.open.gateway.api;

import java.util.List;

/** 开放对话请求：身份不在此处——它永远来自已验证的凭证，绝不来自请求体（防伪造，§3.4）。 */
public record OpenChatRequest(
        String sessionId,
        String userId,
        String message,
        List<String> capabilities   // 本次对话使用的能力（SDK = 声明集；HTTP 轨 = 请求方声明）
) {
    public OpenChatRequest {
        capabilities = capabilities == null ? List.of() : List.copyOf(capabilities);
    }
}
```

```java
package demo.demo05.open.gateway.api;

/** 短期开放凭证（HMAC 签名，15 分钟 TTL，ADR-033 复用 v2 凭证链）。 */
public record OpenCredential(String value, long expiresAt) {}
```

**`open/gateway/api/CapabilityGateway.java`**——接口缝（SDK 与网关之间的"线上协议预演"）：

```java
package demo.demo05.open.gateway.api;

import java.util.List;

import demo.demo05.platform.chat.api.AgentEvent;
import demo.demo05.toolhub.registry.api.CapabilityCard;

import org.springframework.http.codec.ServerSentEvent;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/** 开放网关接口缝：学习态 = 进程内实现；生产态 = open-gateway 进程的 HTTP 门面（实现可换、契约不变）。 */
public interface CapabilityGateway {

    /** 长期密钥 → 短期凭证（15 分钟 TTL；SDK 每 10 分钟续期）。 */
    Mono<OpenCredential> issueCredential(String accessorId, String longTermKey);

    /** 凭证轨对话：验签 → 还原接入方 → 订阅/目录校验 → 委托会话编排。 */
    Flux<ServerSentEvent<AgentEvent>> chat(OpenChatRequest request, String credential);

    /** 能力目录（市场视图）。 */
    List<CapabilityCard> catalog();

    /** 能力评价透传（评分闭环，§3.3）。 */
    Mono<Void> feedback(String capabilityId, boolean upvote);
}
```

**接入时序**（学习态，hr 线视角的"一天"）：

```mermaid
sequenceDiagram
    participant HR as business/hr（接入方示意）
    participant SDK as open/sdk（门面+续期器）
    participant OG as open/gateway（开放网关）
    participant DIR as toolhub/registry（能力目录）
    participant PL as platform/chat（会话编排）

    Note over HR,DIR: 上午：市场自助
    HR->>SDK: 注入 OpenAgentClient（装配即目录校验）
    SDK->>OG: validateOnboarding → catalog()
    OG->>DIR: 目录视图
    DIR-->>SDK: 校验通过（日志「能力目录校验通过」）
    Note over SDK,OG: 启动即签发凭证（构造期一次 + 每 10 分钟续期）
    SDK->>OG: issueCredential("hr", 长期密钥)
    OG-->>SDK: 短期凭证（15min TTL）
    Note over HR,PL: 下午：首条对话
    HR->>SDK: POST /hr/chat（业务方只见对话流）
    SDK->>OG: chat(request, 短期凭证)——接口缝进程内调用
    OG->>OG: 验签 → 还原接入方 → 订阅/目录校验
    OG->>PL: ChatCommand（mappedLine=hr，会话键带接入方前缀）
    PL-->>OG: Flux<ServerSentEvent<AgentEvent>>
    OG-->>SDK: 原样透传（降级/错误语义在 AgentEvent 内）
    SDK-->>HR: Flux<ServerSentEvent<AgentEvent>>
```

#### 3.1.1 本节测试与验证（open/sdk 自助接入）

**前置条件**：应用按 §3.5 完成装配后启动于 8081（`DEMO05_HR_ACCESSOR_KEY` 已 export）。

**材料——探针请求**（hr 线通过 SDK 栈发起对话）：

```bash
curl -N -X POST "http://localhost:8081/hr/chat" \
  -H "Content-Type: application/json" \
  -d '{"sessionId":"s-hr-1","userId":"emp-42","message":"查一下员工差旅政策"}'
```

**步骤与断言**：

| # | 操作 | 预期（PASS 判据） |
|---|------|------------------|
| 1 | 启动日志 | 出现「能力目录校验通过：[agent.chat, hr.policy-qa, order.query]」；无「首次凭证签发失败」告警 |
| 2 | 材料探针 | 收到 SSE 流（多帧增量 + Done 结束），总耗时与直连 platform 的 `/cs/chat` 同量级（进程内直调无网络开销） |
| 3 | 故意把 yaml 里 capability id 改成 `hr.policy` 再启动 | 启动失败，错误信息「声明的能力不在能力目录: [hr.policy]」（fail-fast） |
| 4 | 故意 unset `DEMO05_HR_ACCESSOR_KEY` 再启动 | 启动成功但告警「首次凭证签发失败」；探针返回错误「尚无有效开放凭证」（可读错误，非 500 裸栈） |

**失败排查**：步骤 1 目录校验失败 → 声明的能力 id 不在 §3.5 目录种子（命名不一致或未上架）；步骤 2 无凭证错误 → 续期器构造期 block 抛超时（签发链路卡死，查 `AccessorRegistry` 登记与环境变量）；会话无记忆 → 会话键没带接入方前缀（§3.4 `DefaultCapabilityGateway`）。

**生产态升级（agent-sdk 独立 jar + SPI 自动装配完整原理）**：
- **发布形态**：`open/sdk` 包整体搬入独立工程 `agent-sdk`，`mvn deploy` 到集团仓库；接入方 pom 引依赖即得门面（本节开头 pom 片段）。
- **装配登记**：在 jar 内放 `META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports`，内容一行：`demo.sdk.OpenAgentAutoConfiguration`（Boot 2.7+ 机制；`spring.factories` 是 2.6 及以前的旧通道，Boot 3 起对自动配置失效，新 SDK 一律写 imports 文件）。登记后 `AutoConfigurationExcludeFilter` 会在接入方的组件扫描里跳过它，装配由 Boot 的 `ImportCandidates.load` 统一驱动——**一份代码，两种扫描行为**，这正是 `@AutoConfiguration` 与普通 `@Configuration` 的全部区别。
- **线上协议转译**：生产态 SDK 与网关隔进程，`CapabilityGateway` 的实现换成 WebClient，事件流从进程内 `ServerSentEvent<AgentEvent>` 对象变为 SSE 文本协议。转译映射（保留原篇知识，为写真实 SDK 时对照）：

> | 网关线上事件 | SDK 转译 | 业务方可见 |
> |---------|---------|-----------|
> | `data: {"delta":"..."}` | `ServerSentEvent<String>` 直接透传 | `Flux<ServerSentEvent<String>>` 逐条增量 |
> | `event: degraded` + 头 `X-Agent-Degraded: tier\|budget` | 事件元数据带降级标记（`comment/event`——SSE 单事件无响应头，标记走元数据） | 业务方从事件元数据读取降级原因 |
> | `event: recoverable-error` + `data: {"partialLength":N}` | 可恢复错误事件家族 | 提示用户"重试"而非重头再来（v8 ADR-026 语义） |
> | `event: error` + `data: {"message":...}` | 终态错误事件 | 展示错误 |

> 学习态无需转译：`AgentEvent` 是强类型对象，降级/错误语义在类型系统内（`Flux<ServerSentEvent<AgentEvent>>` 原样透传）；上表的价值在写真实 jar SDK 时——**线上协议是字符串世界，转译层是 SDK 的防腐层**。

### 3.2 能力目录与 SLA 分级

**原理先行——目录是市场的"货架"**：市场成立的前提是买家**不看代码就能决定买不买**：有什么能力（描述/文档）、SLA 几级（承诺什么）、怎么计费（价格线）、别人用得怎么样（评分）。这四件事合起来就是**能力卡（Capability Card）**。而 ADR-031 的决策是：**能力市场复用 registry，不另建市场服务**——目录的本质就是注册中心的"消费者视图"：工具型能力的存在性、健康位都已经在 `ToolCatalogService` 里（[04-工具服务化与注册中心.md §3.1]），市场只是在其上叠加"卖"的元数据（定价、文档、评分）并换个面向消费者的读法。另建市场服务 = 两个"真相源"必然漂移（市场说有、registry 说无），这是所有"目录型系统"的头号事故源。

**`toolhub/registry/api/CapabilityCard.java`**：

```java
package demo.demo05.toolhub.registry.api;

import java.util.List;

import demo.demo05.controlplane.policy.api.SlaTier;

/** 能力卡：目录的基本单元（对话能力/工具能力/检索能力统一编目，ADR-031）。 */
public record CapabilityCard(
        String capabilityId,        // "agent.chat" | "order.query" | "hr.policy-qa"
        CapabilityType type,        // CHAT / TOOL / RETRIEVAL
        String servedBy,            // 内部提供方："cs" | "km" | "da"（能力归属的命名空间/工具组）
        String description,         // 面向接入方的说明（市场展示）
        String documentationUrl,    // 接入文档
        SlaTier defaultSla,         // 目录默认 SLA 档
        List<PriceLine> pricing,    // 计费线（内部转账价，见 §3.3）
        HealthScore score           // 能力健康分（评分，见 §3.3）
) {
    public enum CapabilityType { CHAT, TOOL, RETRIEVAL }

    public record PriceLine(String unit, double internalTransferPrice) {}   // unit: 次/千Token/千调用

    public record HealthScore(double satisfaction, double errorRate, double trend30d) {}
}
```

**`toolhub/registry/api/CapabilityDirectory.java`**（市场只读门面 + 评分回写）：

```java
package demo.demo05.toolhub.registry.api;

import java.util.List;
import java.util.Optional;

/** 能力目录门面（registry 的市场视图，ADR-031）：浏览/单查/评价回写。 */
public interface CapabilityDirectory {

    /** 全量上架能力（只含通过存在性校验的卡片）。 */
    List<CapabilityCard> market();

    /** 单个能力卡。 */
    Optional<CapabilityCard> card(String capabilityId);

    /** 评价回写（SDK feedback 透传）：点赞/点踩滚动进健康分，返回更新后的卡片。 */
    CapabilityCard recordFeedback(String capabilityId, boolean upvote);
}
```

**`toolhub/registry/internal/InMemoryCapabilityDirectory.java`**（「学习态：进程内 `ConcurrentHashMap` 元数据表 + 复用 `ToolCatalogService` 存在性判定 ／ 生产态：registry-service 内的目录表 + 观测聚合任务（需在 pom.xml 中添加依赖：持久化按 [04-工具服务化与注册中心.md §3.7] 对照清单，观测侧复用 v5 的 Micrometer→Prometheus 栈，无新增依赖）」）：

```java
package demo.demo05.toolhub.registry.internal;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import demo.demo05.controlplane.policy.api.SlaTier;
import demo.demo05.toolhub.registry.api.CapabilityCard;
import demo.demo05.toolhub.registry.api.CapabilityDirectory;
import demo.demo05.toolhub.registry.api.ToolCatalogService;

/** 进程内能力目录：上架元数据 + 观测统计 + 评分滚动均值；工具型能力存在性复用注册中心。 */
public class InMemoryCapabilityDirectory implements CapabilityDirectory {

    /** 上架元数据（市场侧维护；生产态 = registry-service 目录表）。 */
    public record CardMeta(CapabilityCard.CapabilityType type, String servedBy, String description,
                           String documentationUrl, SlaTier defaultSla,
                           List<CapabilityCard.PriceLine> pricing) {}

    /** 观测统计（学习态由 bootstrap 注入示意值；生产态 = v5 观测聚合任务定时刷新）。 */
    public record MarketStats(double errorRate, double trend30d) {}

    private static final double DEFAULT_SATISFACTION = 4.2;
    private static final double FEEDBACK_ALPHA = 0.1;   // 指数滑动：新评分权重 0.1

    private final ToolCatalogService toolCatalog;
    private final Map<String, CardMeta> metas = new ConcurrentHashMap<>();
    private final Map<String, MarketStats> stats = new ConcurrentHashMap<>();
    private final Map<String, Double> satisfaction = new ConcurrentHashMap<>();

    public InMemoryCapabilityDirectory(ToolCatalogService toolCatalog) {
        this.toolCatalog = toolCatalog;
    }

    /** bootstrap 装配专用（非接口方法）：上架种子。 */
    public void seed(Map<String, CardMeta> seed) {
        metas.putAll(seed);
    }

    /** bootstrap/演练专用（非接口方法）：注入观测统计（生产态由观测聚合任务调用）。 */
    public void refreshStats(Map<String, MarketStats> fresh) {
        stats.putAll(fresh);
    }

    @Override
    public List<CapabilityCard> market() {
        return metas.entrySet().stream()
                .filter(e -> listable(e.getKey(), e.getValue()))
                .map(e -> toCard(e.getKey(), e.getValue()))
                .toList();
    }

    @Override
    public Optional<CapabilityCard> card(String capabilityId) {
        CardMeta meta = metas.get(capabilityId);
        return meta == null ? Optional.empty() : Optional.of(toCard(capabilityId, meta));
    }

    @Override
    public CapabilityCard recordFeedback(String capabilityId, boolean upvote) {
        satisfaction.merge(capabilityId, upvote ? 5.0 : 1.0,
                (oldValue, fresh) -> oldValue * (1 - FEEDBACK_ALPHA) + fresh * FEEDBACK_ALPHA);
        return card(capabilityId).orElseThrow(
                () -> new IllegalArgumentException("能力不在目录: " + capabilityId));
    }

    /** 工具型能力的存在性复用注册中心（ADR-031 的代码落点）：registry 说无，市场就不可见。 */
    private boolean listable(String capabilityId, CardMeta meta) {
        return meta.type() != CapabilityCard.CapabilityType.TOOL
                || toolCatalog.get(capabilityId).isPresent();
    }

    private CapabilityCard toCard(String capabilityId, CardMeta meta) {
        MarketStats s = stats.getOrDefault(capabilityId, new MarketStats(0.0, 0.0));
        return new CapabilityCard(capabilityId, meta.type(), meta.servedBy(), meta.description(),
                meta.documentationUrl(), meta.defaultSla(), meta.pricing(),
                new CapabilityCard.HealthScore(
                        satisfaction.getOrDefault(capabilityId, DEFAULT_SATISFACTION),
                        s.errorRate(), s.trend30d()));
    }
}
```

**关键点解读**：
- **`listable` 是 ADR-031 的一行代码版**：工具型能力只有 registry 里有对应的 `ToolRegistration` 才上架——工具被下线（DEPRECATING→retired）后市场自动消失该卡片，**市场永不展示 registry 不认的东西**。这就是"复用真相源"的具体形态：不是数据同步，是**判定权移交**。
- **评分只做"滚动均值"这一件有状态的事**：`merge` + 指数滑动（新评分权重 0.1）让评分对近期反馈更敏感又不会被单条评价打穿。errorRate/trend30d 是**观测输入**不是本类计算——学习态由 bootstrap 注入示意值并显式标注，生产态来自 v5 观测聚合；把"计算"与"来源"分开，切换数据源时零改动。
- **`seed`/`refreshStats` 刻意不进接口**：与 [04-工具服务化与注册中心.md §3.1] 的 `bindCallback`/`attachRules` 同一纪律——装配特权收在 internal，接口只留消费者需要的三个方法，接口小拆分缝才干净。

**`controlplane/policy/api/SlaTier.java`**（全项目唯一的 SLA 枚举——SDK 属性、能力卡、接入方登记、策略服务共用）：

```java
package demo.demo05.controlplane.policy.api;

/** SLA 三档（§3.2 表）：枚举收在 policy 的 api 包——SLA 语义的归属地是策略层。 */
public enum SlaTier { GOLD, SILVER, BRONZE }
```

**SLA 三级的资源映射（不是硬件隔离，ADR-032）**：

| SLA 档 | 可用性承诺 | 资源保障（映射到既有迭代能力） | 被降级顺序 |
|--------|-----------|------------------------------|-----------|
| 金牌 GOLD | 99.95% | 专属 tool-service 组（v4 按组部署）+ 网关优先队列 + 预算保护（v6 配额不因全局降级被抢占） | 最后 |
| 银牌 SILVER（默认） | 99.9% | 共享容量 + 常规配额 | 中间 |
| 铜牌 BRONZE | 99.5% | 尽力而为：高峰可被金牌流量抢占（网关排队降优先级）、可被切到边缘档模型（v9 降档优先打铜牌） | 最先 |

```mermaid
flowchart LR
    subgraph RES["共享资源池（金铜同池）"]
        GWQ["gateway 请求队列<br/>金牌=高优先级<br/>铜牌=可抢占"]
        TSG["toolhub 工具容量<br/>金牌组专属 / 银铜共享组"]
        BUD["Token 预算<br/>金牌保护 / 铜牌可挪用"]
    end
    subgraph POL["controlplane/policy SLA 策略"]
        S1["队列优先级规则"]
        S2["降级链插入点<br/>(铜牌先降档)"]
        S3["预算保护线"]
    end
    G["金牌接入方"] --> GWQ
    S["银牌接入方"] --> GWQ
    B["铜牌接入方"] --> GWQ
    POL --> RES

    style G fill:#fff8e1
    style B fill:#efebe9
```

**为什么映射而不是隔离（先答"为什么这么设计"）**：金牌的 99.95% 承诺**不要求**专属集群——中台的故障大头在供应商与模型层（v8/v9 的教训），物理隔离的集群救不了供应商级故障，却让成本翻倍、金铜峰谷互补的利用率红利消失。所以 SLA 翻译成三组既有机制的参数：**队列优先级**（v2 网关排队）、**降级顺序**（v9 降档链的插入点）、**预算保护**（v6 配额的守卫参数）——用治理参数实现分级，而不是用物理资源实现隔离。

**`controlplane/policy/service/SlaPolicyService.java`**：

```java
package demo.demo05.controlplane.policy.service;

import java.util.Map;

import demo.demo05.controlplane.policy.api.SlaTier;

import org.springframework.stereotype.Service;

/** SLA 策略：把金/银/铜翻译成队列优先级 / 降级顺序 / 预算保护三组既有参数（ADR-032）。 */
@Service
public class SlaPolicyService {

    /** 网关排队优先级（越大越先出队；铜牌高峰时降为负值即可被抢占）。 */
    public int queuePriority(String ns, SlaTier tier) {
        return switch (tier) {
            case GOLD -> 100;
            case SILVER -> 50;
            case BRONZE -> underCapacityPressure() ? -10 : 10;
        };
    }

    /** 降档顺序：全局容量吃紧时铜牌先降档（v9 降档链的 SLA 插入点，[10-多模型路由与成本深化.md §4]）。 */
    public boolean shouldDegradeTier(String ns, SlaTier tier) {
        return tier == SlaTier.BRONZE && underCapacityPressure();
    }

    /** 预算保护：金牌配额不被全局降级挪用（v6 QuotaService 的扩展参数，[06-业务线隔离与资源治理.md §3.2]）。 */
    public Map<String, String> quotaGuards(String ns, SlaTier tier) {
        return tier == SlaTier.GOLD
                ? Map.of("protected", "true")
                : Map.of();
    }

    /** 容量压力开关（生产实现：读网关队列深度/供应商健康指标，v5 观测数据；测试直接注入）。 */
    volatile boolean capacityPressure = false;

    private boolean underCapacityPressure() {
        return capacityPressure;
    }
}
```

**关键点解读**：`capacityPressure` 用 `volatile` 裸开关——单写多读的最简正确形态；生产态它是一个订阅了观测指标的压力探测器，接口不变。三个方法都是**纯函数 + 一个开关**：可单测、可注入、可被 12 篇的容量预算门直接复用。

#### 3.2.1 本节测试与验证（目录与 SLA 分级）

**前置条件**：应用按 §3.5 完成装配后启动于 8081（目录种子与评分示意值就绪）。

**材料——目录探针**（走 open/gateway 的目录端点，§3.4/§3.5）：

```bash
curl -s "http://localhost:8081/open/catalog" \
  -H "X-Api-Key: ${DEMO05_PARTNER_API_KEY}"
```

**材料——单测类**（JUnit 5；`SlaPolicyService` 未暴露 HTTP 面，策略纯函数用单测补位——对齐 [00-需求分析与架构设计 §8] "接口测试为主、单测为补"的口径）：

```java
package demo.demo05;

import java.util.Map;

import demo.demo05.controlplane.policy.api.SlaTier;
import demo.demo05.controlplane.policy.service.SlaPolicyService;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

// SlaPolicyServiceTest：三档优先级/降级顺序/预算保护组合（含容量压力开关）
class SlaPolicyServiceTest {

    @Test
    void 金牌永不因压力降档() {
        SlaPolicyService svc = new SlaPolicyService();
        svc.capacityPressure = true;
        assertFalse(svc.shouldDegradeTier("cs", SlaTier.GOLD));
    }

    @Test
    void 铜牌压力时先降档() {
        SlaPolicyService svc = new SlaPolicyService();
        svc.capacityPressure = true;
        assertTrue(svc.shouldDegradeTier("cs", SlaTier.BRONZE));
        assertEquals(100, svc.queuePriority("cs", SlaTier.GOLD));
        assertEquals(-10, svc.queuePriority("cs", SlaTier.BRONZE));   // 可被抢占
    }

    @Test
    void 金牌带预算保护() {
        SlaPolicyService svc = new SlaPolicyService();
        assertEquals(Map.of("protected", "true"), svc.quotaGuards("cs", SlaTier.GOLD));
    }
}
```

**步骤与断言**：

| # | 操作 | 预期（PASS 判据） |
|---|------|------------------|
| 1 | 材料目录探针 | 返回全部上架卡片：每张含 description/documentationUrl/defaultSla/pricing/score；`order.query` 等工具型卡片与 §3.5 种子一致 |
| 2 | `mvn clean package`（含材料单测） | 3/3 绿：金牌零降档、铜牌压力先降、金牌预算保护 |
| 3 | 语义演练：`updateHealth("sql.query", DOWN)`（[04-工具服务化与注册中心.md §3.1.1] 探针）后重查目录 | sql.query 卡片仍展示但由消费方侧判定不可用（registry 健康位与市场卡片解耦，directory 不复制健康位——单一真相源纪律） |

**失败排查**：目录缺某工具卡片 → `listable` 判定失败（该工具未在 §3.5 `ToolhubConfig` 种子注册，先注册工具再上架）；SLA 单测红 → 三档 switch 分支写反；探针 401 → API Key 未登记（§3.5 环境变量）。

### 3.3 API 市场运营：计费、配额、评分

| 运营能力 | 数据来源（复用） | 产出 |
|---------|----------------|------|
| 计费 | v2/v6 的 `gen_ai.client.token.usage` 按 ns×能力聚合 × 能力卡价格线（学习态：`curl /actuator/metrics/gen_ai.client.token.usage?tag=business_line:hr` 取数，[05-全链路可观测.md §3.5]；生产态：Prometheus 聚合月度批处理） | 月度内部转账单（业务线预算 ↔ 中台收入） |
| 配额 | v6 `QuotaService`（学习态进程内原子扣减；生产态 Redis Lua，见 [06-业务线隔离与资源治理.md §3.2 生产态升级]）按 SLA 档分级：金牌预扣保护、铜牌共享池 | 超限行为：金牌告警+人工、铜牌自动降档（v9） |
| 评分 | v5 观测（错误率/P99）+ 调用方点赞点踩反馈（`OpenAgentClient.feedback` → `CapabilityDirectory.recordFeedback` 透传） | 能力健康分 → 反哺 `HealthStatus`（v4 的 deprecating 决策有了数据依据） |

**评分闭环的意义**：v4 下线一个工具靠"人工拍板 + 7 天宽限"；有了评分，连续 30 天满意度 < 3.0 且调用量衰减 > 50% 的能力自动进入 `DEPRECATING` 候选清单——**市场淘汰机制替代委员会评审**。学习态下这条规则演练为：用 `refreshStats` 注入一串劣化统计 + `recordFeedback` 打入低分，观察 §3.4 生命周期图里 `ga → deprecating` 的迁移条件；生产态由定时任务按观测数据自动判定（判定函数与学习态同一份）。

**计费为什么是"视图"而不是"系统"（ADR-034）**：计量（每次调用记了多少 Token、哪个 ns、哪条能力）在 v2/v6 已经逐笔落账；计费只是**计量 × 价格线的一次聚合投影**。另建计费系统 = 第二套口径，月末对账必然对不上（v6 三方对账纪律的直接推论）。价格线维护在能力卡上（`CapabilityCard.pricing`），价格调整 = 改卡片元数据，不碰计量链路。

> 「市场机制只是"有人来用"的一半：Golden Path、采纳度量与平台团队运营模式 → [附录 07-架构决策方法论/01-平台工程与组织采纳 §2-§4]」

#### 3.3.1 本节核对（市场运营）

- 计费口径复用 v2/v6 计量 + 价格线（ADR-034）；能力生命周期状态机与 v4 的 7 天宽限（ADR-013）衔接一致。
- 评分的数据通路在代码中闭合：`OpenAgentClient.feedback()`（§3.1）→ `CapabilityGateway.feedback()` → `recordFeedback()`（§3.2），无断链。

### 3.4 open/gateway：开放网关与双轨鉴权

**原理先行——为什么是"双轨"**：接入方两类、信任域两重：内部业务线（SDK 轨）在内网，拿**长期密钥换 15 分钟短期凭证**（v2 凭证链，泄漏窗口有界）；外部合作伙伴（HTTP 轨）在公网，拿**长期有效的 API Key**（简单、可单点吊销；泄漏风险用"只存哈希 + 即时吊销"对冲）。两轨的鉴权强度、凭证形态、吊销语义都不同，但**下游数据路径只有一条**（验身份 → 校验订阅 → 映射命名空间 → 委托会话编排）——双轨只发生在"身份从哪来"，不发生在"身份来了之后怎么办"。这一节四个组件按这个骨架展开。

**`open/gateway/internal/Accessor.java` 与 `AccessorRegistry.java`**：

**先答三问**：①它们是干什么的？——`Accessor` 是"接入方身份"的不可变载体（身份、SLA 档、订阅集、映射命名空间、长期密钥哈希）；`AccessorRegistry` 是身份与两把钥匙（API Key、长期密钥）的登记表。②为什么此刻需要？——开放网关的一切判定（订阅校验、SLA、命名空间映射）都依赖"这个调用者是谁"，而身份在开放语义下必须来自**登记表 + 凭证**，不能来自请求自报（v6 防伪造纪律的开放版）。③为什么这么写？——两个密钥安全纪律：**只存哈希**（表泄露不泄露 Key 本体）、**常量时间比较**（先哈希再查表/比较哈希字节，比较成本与输入无关，防时序侧信道——与 [02-LLM网关独立.md §3.6] 同一手法）。

```java
package demo.demo05.open.gateway.internal;

import java.util.List;

import demo.demo05.controlplane.policy.api.SlaTier;

/** 接入方身份（学习态内存登记；生产态身份/密钥表由 policy-service 下发并加密存储）。 */
public record Accessor(
        String accessorId,                  // 全局唯一："hr" | "partner-x"
        String partner,                     // 外部合作伙伴名称；内部业务线为空串
        SlaTier sla,                        // SLA 档（§3.2）
        String mappedLine,                  // 映射的内部命名空间："hr"（自有）/ "cs"（合作方挂靠既有线）
        List<String> allowedCapabilities,   // 订阅的能力（能力目录 capability id）
        String longTermKeyHash              // sha256(长期密钥)——明文密钥永不进内存表
) {
    /** Reactor Context 键：写入方（ApiKeyAuthWebFilter）与读取方（OpenGatewayController）共用一个常量。 */
    public static final String CONTEXT_KEY = "open.accessor";
}
```

```java
package demo.demo05.open.gateway.internal;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.stereotype.Component;

/**
 * 接入方登记表：API Key（HTTP 轨）与长期密钥（SDK 凭证轨）的双钥匙查询。
 * 「学习态：进程内 ConcurrentHashMap（bootstrap 种子）／ 生产态：policy-service 密钥表 + 加密存储
 * （需在 pom.xml 中添加依赖：spring-boot-starter-data-r2dbc——生产态选型见 [00-需求分析与架构设计 §3.1]，
 *  本篇不引入）」
 */
@Component
public class AccessorRegistry {

    private final Map<String, String> accessorIdByApiKeyHash = new ConcurrentHashMap<>();  // sha256(apiKey) → accessorId
    private final Map<String, Accessor> accessors = new ConcurrentHashMap<>();             // accessorId → 身份

    /** 登记接入方（生产态由 policy 下发时调用；学习态 bootstrap 种子/演练调用）。 */
    public void register(Accessor accessor, String apiKey, String longTermKey) {
        accessors.put(accessor.accessorId(), new Accessor(
                accessor.accessorId(), accessor.partner(), accessor.sla(),
                accessor.mappedLine(), accessor.allowedCapabilities(), sha256(longTermKey)));
        accessorIdByApiKeyHash.put(sha256(apiKey), accessor.accessorId());
    }

    /** 吊销 API Key：哈希表摘除，下一次请求即 401（<1min 生效，验收口径）。 */
    public void revokeApiKey(String apiKey) {
        accessorIdByApiKeyHash.remove(sha256(apiKey));
    }

    /** HTTP 轨：API Key → 身份（先哈希再查表，比较成本与 Key 无关）。 */
    public Optional<Accessor> byApiKey(String apiKey) {
        if (apiKey == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(accessors.get(accessorIdByApiKeyHash.get(sha256(apiKey))));
    }

    /** SDK 轨：接入方 id + 长期密钥 → 身份（哈希字节常量时间比较，防时序侧信道）。 */
    public Optional<Accessor> byLongTermKey(String accessorId, String longTermKey) {
        Accessor accessor = accessors.get(accessorId);
        if (accessor == null || longTermKey == null) {
            return Optional.empty();
        }
        byte[] given = HexFormat.of().parseHex(sha256(longTermKey));
        byte[] stored = HexFormat.of().parseHex(accessor.longTermKeyHash());
        return MessageDigest.isEqual(given, stored)
                ? Optional.of(accessor)
                : Optional.empty();
    }

    /** 凭证已验签后的身份回查（principal = accessorId）。 */
    public Optional<Accessor> byId(String accessorId) {
        return Optional.ofNullable(accessors.get(accessorId));
    }

    static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
```

**`open/gateway/internal/AccessorCredentialIssuer.java`**（SDK 轨的凭证签发——**复用 v2 凭证链**，ADR-033 从决策变成代码）：

**先答三问**：①它是干什么的？——把"长期密钥"换成一个 15 分钟 TTL 的 HMAC 短期凭证（格式 `accessorId.expiry.signature`）。②为什么此刻需要？——开放网关对内也要过 v2 网关的凭证纪律：供应商 Key 只活在 gateway 包里，接入方只持短期凭证；SDK 的续期器（§3.1）消费的正是这个端点。③为什么这么写？——**验签与签名复用 `gateway.security.CredentialVerifier` 的同一个 HMAC**（同进程直接注入 Bean），密钥同源（`GATEWAY_CREDENTIAL_SECRET`）——不另起炉灶就是"复用凭证链"的字面落实；TTL 与 v2 完全一致（15 分钟，ADR-007）。

```java
package demo.demo05.open.gateway.internal;

import java.security.MessageDigest;

import demo.demo05.gateway.security.CredentialVerifier;
import demo.demo05.open.gateway.api.OpenCredential;

import org.springframework.stereotype.Component;

import reactor.core.publisher.Mono;

/** 接入方短期凭证签发：15 分钟 TTL（ADR-007），签名复用 v2 网关凭证链（ADR-033）。 */
@Component
public class AccessorCredentialIssuer {

    private static final long TTL_MILLIS = 15 * 60 * 1000L;

    private final CredentialVerifier verifier;   // v2 网关验签/签名组件（同进程 Bean 注入）
    private final AccessorRegistry registry;

    public AccessorCredentialIssuer(CredentialVerifier verifier, AccessorRegistry registry) {
        this.verifier = verifier;
        this.registry = registry;
    }

    public Mono<OpenCredential> issue(String accessorId, String longTermKey) {
        return Mono.fromCallable(() -> {
            Accessor accessor = registry.byLongTermKey(accessorId, longTermKey)
                    .orElseThrow(() -> new SecurityException("接入方未登记或长期密钥错误"));
            long expiresAt = System.currentTimeMillis() + TTL_MILLIS;
            String payload = accessor.accessorId() + "." + expiresAt;
            return new OpenCredential(payload + "." + verifier.sign(payload), expiresAt);
        });
    }
}
```

**`open/gateway/web/ApiKeyAuthWebFilter.java`**（HTTP 轨的门——API Key 鉴权 + 内部头剥除 + Reactor Context 注入）：

**先答三问**：①它是干什么的？——拦下所有 `/open/**` 请求：无 Key/伪造 Key 一律 401，有效 Key 则把**接入方身份**放进 Reactor Context 放行。②为什么此刻需要？——合作伙伴从公网进来，这是第一道也是唯一一道"认人"的机会；内部受信头（如命名空间标记）绝不能让外部请求带进来。③为什么这么写？——四个细节：**先剥头再鉴权**（失败路径也不能让伪造头进下游）；**常量时间验证**（Key 哈希后查表，不逐字节比较）；**Context 而非 ThreadLocal**（WebFlux 铁律，一个 EventLoop 线程交替处理多个请求，ThreadLocal 必串）；**路径门槛**（`/open/` 前缀之外零干预——网关内网面与开放面同进程但不同门）。

```java
package demo.demo05.open.gateway.web;

import demo.demo05.open.gateway.internal.Accessor;
import demo.demo05.open.gateway.internal.AccessorRegistry;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;

import reactor.core.publisher.Mono;

/**
 * 开放网关 API Key 鉴权：只管 /open/** 路径（公网轨）；SDK 轨走接口缝不经过 HTTP，不受此过滤器约束。
 * 「学习态：同进程 WebFilter 路径门槛 ／ 生产态：独立 open-gateway 进程的整入口（包整体搬出，代码不变）」
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class ApiKeyAuthWebFilter implements WebFilter {

    /** 内部受信头：外部请求一律剥除（v6 防伪造纪律——受信头只可能由网关自身按登记身份注入）。 */
    public static final String NS_HEADER = "X-Agent-Ns";

    private final AccessorRegistry registry;

    public ApiKeyAuthWebFilter(AccessorRegistry registry) {
        this.registry = registry;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        String path = exchange.getRequest().getPath().value();
        if (!path.startsWith("/open/")) {
            return chain.filter(exchange);   // 非开放路径零干预
        }
        // ① 先剥内部受信头：即便鉴权失败，脏头也不能流进任何下游
        ServerHttpRequest stripped = exchange.getRequest().mutate()
                .headers(headers -> headers.remove(NS_HEADER))
                .build();
        ServerWebExchange cleanExchange = exchange.mutate().request(stripped).build();
        // ② API Key 鉴权（哈希查表，常量时间语义）
        String apiKey = cleanExchange.getRequest().getHeaders().getFirst("X-Api-Key");
        return registry.byApiKey(apiKey)
                .map(accessor -> chain.filter(cleanExchange)
                        // ③ 身份进 Reactor Context（铁律：禁 ThreadLocal）
                        .contextWrite(ctx -> ctx.put(Accessor.CONTEXT_KEY, accessor)))
                .orElseGet(() -> {
                    cleanExchange.getResponse().setStatusCode(HttpStatus.UNAUTHORIZED);
                    return cleanExchange.getResponse().setComplete();
                });
    }
}
```

**`open/gateway/internal/DefaultCapabilityGateway.java`**——接口缝实现（**双轨共享的唯一数据路径**）：

**先答三问**：①它是干什么的？——`CapabilityGateway` 的进程内实现：SDK 轨验签凭证还原身份，HTTP 轨身份来自过滤器写入的 Context；两者汇合到同一个 `chatFor`（订阅校验 → 目录校验 → 命名空间映射 → 委托 `AgentChatService`）。②为什么此刻需要？——这是"能力开放"语义的执行体：市场卖的是**订阅范围内的能力**，越权调用、目录外能力、伪造身份都在这里被挡下。③为什么这么写？——校验 fail-closed（目录说没有 = 拒绝）；会话键与用户标识都带接入方前缀（多接入方共用一条内部线时互不串会话——命名空间隔离在开放语义下的延伸）；能力声明里的 TOOL 型才进 `enabledTools`（CHAT/RETRIEVAL 型是编目概念，不直接变工具参数）。

```java
package demo.demo05.open.gateway.internal;

import java.util.List;

import demo.demo05.gateway.security.CredentialVerifier;
import demo.demo05.open.gateway.api.CapabilityGateway;
import demo.demo05.open.gateway.api.OpenChatRequest;
import demo.demo05.open.gateway.api.OpenCredential;
import demo.demo05.platform.chat.api.AgentChatService;
import demo.demo05.platform.chat.api.AgentEvent;
import demo.demo05.toolhub.registry.api.CapabilityCard;
import demo.demo05.toolhub.registry.api.CapabilityDirectory;

import org.springframework.http.HttpStatus;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/** 开放网关执行体：双轨身份在此汇合，校验与路由只有一条路径。 */
@Component
public class DefaultCapabilityGateway implements CapabilityGateway {

    private final AccessorCredentialIssuer issuer;
    private final CredentialVerifier verifier;
    private final AccessorRegistry registry;
    private final CapabilityDirectory directory;
    private final AgentChatService chat;

    public DefaultCapabilityGateway(AccessorCredentialIssuer issuer,
                                    CredentialVerifier verifier,
                                    AccessorRegistry registry,
                                    CapabilityDirectory directory,
                                    AgentChatService chat) {
        this.issuer = issuer;
        this.verifier = verifier;
        this.registry = registry;
        this.directory = directory;
        this.chat = chat;
    }

    @Override
    public Mono<OpenCredential> issueCredential(String accessorId, String longTermKey) {
        return issuer.issue(accessorId, longTermKey);
    }

    @Override
    public Flux<ServerSentEvent<AgentEvent>> chat(OpenChatRequest request, String credential) {
        // SDK 轨：验签（v2 凭证链）→ principal 即 accessorId（身份永远从凭证还原，不取自请求体）
        return verifier.verify(credential)
                .flatMapMany(principal -> registry.byId(principal)
                        .map(accessor -> chatFor(accessor, request))
                        .orElseGet(() -> Flux.error(new ResponseStatusException(
                                HttpStatus.UNAUTHORIZED, "凭证对应接入方不存在"))));
    }

    /** 已验身份的公共路径（HTTP 轨由 ApiKeyAuthWebFilter 验 Key 后经控制器调用）。 */
    public Flux<ServerSentEvent<AgentEvent>> chatFor(Accessor accessor, OpenChatRequest request) {
        // ① 订阅校验（fail-closed）：声明能力 ⊆ 登记订阅
        for (String capabilityId : request.capabilities()) {
            if (!accessor.allowedCapabilities().contains(capabilityId)) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "能力未订阅: " + capabilityId);
            }
            // ② 目录校验（ADR-031：目录说没有 = 不存在）
            if (directory.card(capabilityId).isEmpty()) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "能力不在目录: " + capabilityId);
            }
        }
        // ③ 能力 → 工具参数：只有 TOOL 型能力进入 enabledTools
        List<String> enabledTools = request.capabilities().stream()
                .filter(id -> directory.card(id)
                        .map(card -> card.type() == CapabilityCard.CapabilityType.TOOL)
                        .orElse(false))
                .toList();
        // ④ 命名空间映射 + 接入方前缀（多接入方共用内部线时互不串会话；审计可归因到 accessorId）
        return chat.chat(new AgentChatService.ChatCommand(
                accessor.mappedLine(),
                accessor.accessorId() + ":" + request.sessionId(),
                accessor.accessorId() + ":" + request.userId(),
                request.message(),
                enabledTools));
    }

    @Override
    public List<CapabilityCard> catalog() {
        return directory.market();
    }

    @Override
    public Mono<Void> feedback(String capabilityId, boolean upvote) {
        return Mono.fromRunnable(() -> directory.recordFeedback(capabilityId, upvote));
    }
}
```

**`open/gateway/web/OpenGatewayController.java`**（HTTP 轨的两个端点——对话转发与目录浏览）：

**先答三问**：①它是干什么的？——公网轨的 HTTP 面：`POST /open/v1/agent/chat`（SSE 对话）与 `GET /open/catalog`（目录浏览），鉴权已由过滤器完成，控制器只做"从 Context 取身份 → 委托网关执行体"。②为什么此刻需要？——合作伙伴系统没有 JVM、引不了 SDK，HTTP + API Key 是它们唯一能用的协议；同时这两个端点是本篇 curl 探针的打点。③为什么这么写？——注解式 Controller（项目统一约定，[02-LLM网关独立.md §3.4] 的函数式路由是网关代理场景专属例外，本处无 DataBuffer 透传需求）；`Flux.deferContextual` 延迟到订阅时才读 Context（Context 是订阅时的链路属性，不是装配时的）；身份缺失显式 401（过滤器只管 `/open/**` 有效 Key，身份对象在 Context 里缺失属于防御分支）。

```java
package demo.demo05.open.gateway.web;

import java.util.List;

import demo.demo05.open.gateway.api.OpenChatRequest;
import demo.demo05.open.gateway.internal.Accessor;
import demo.demo05.open.gateway.internal.DefaultCapabilityGateway;
import demo.demo05.platform.chat.api.AgentEvent;
import demo.demo05.toolhub.registry.api.CapabilityCard;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import reactor.core.publisher.Flux;

/** 开放网关 HTTP 轨：身份取自 Reactor Context（ApiKeyAuthWebFilter 写入），执行委托 DefaultCapabilityGateway。 */
@RestController
public class OpenGatewayController {

    private final DefaultCapabilityGateway gateway;

    public OpenGatewayController(DefaultCapabilityGateway gateway) {
        this.gateway = gateway;
    }

    @PostMapping(value = "/open/v1/agent/chat", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<AgentEvent>> chat(@RequestBody OpenChatRequest body) {
        return Flux.deferContextual(ctx -> {
            Accessor accessor = ctx.getOrDefault(Accessor.CONTEXT_KEY, null);
            if (accessor == null) {
                return Flux.error(new ResponseStatusException(HttpStatus.UNAUTHORIZED, "缺失接入方身份"));
            }
            return gateway.chatFor(accessor, body);   // 校验失败抛 ResponseStatusException → 403/404
        });
    }

    @GetMapping("/open/catalog")
    public List<CapabilityCard> catalog() {
        return gateway.catalog();
    }
}
```

**关键点解读（对照原篇生产态语义）**：原篇生产态里这一步是"剥除外部 `X-Agent-Ns` → 按接入方身份重注入受信头 → 转发内部平台"；学习态同进程后，**信任语义不变、载体变了**——受信身份不再走 HTTP 头，而是通过不可变的 `Accessor` 对象直接进入 `ChatCommand`（命名空间/会话前缀/用户前缀三处落位）。防伪造纪律一条没少：外部同名头在过滤器剥除（`ApiKeyAuthWebFilter`），身份只从 Key/凭证还原。Key 只存哈希（表泄露不泄露 Key 本体）、常量时间比较（防时序侧信道）。

**OAuth 2.0 客户端凭证轨（合作伙伴，二期）**：对需要更细授权范围（scope 限定能力子集）与可吊销凭证的合作伙伴，开放网关增加 OAuth client_credentials 端点（`/oauth/token` 签发短寿命 JWT，网关本地验签）。基于 spring-security-oauth2-resource-server 实现为业界标准做法——**需在 pom.xml 中添加依赖 `org.springframework.boot:spring-boot-starter-oauth2-resource-server` 并引入后 javap 实证其过滤器链 API（本地仓库未下载该 jar，按铁律 0 标注，以下为概念代码）**；本项目手写 API Key 轨已覆盖内部主场景，OAuth 轨作为对外开放的二期目标（ADR-033 记录双轨取舍）。

```java
// 概念代码：OAuth client_credentials 轨的接入形态骨架（真实 API 需引入依赖后 javap 实证，见上注）
// @Component
// public class OAuthResourceServerConfig {
//     // 注册 JwtDecoder（网关本地验签，不外呼）；scope → 订阅能力的映射复用 Accessor.allowedCapabilities
//     // 令牌自省/吊销走 policy-service（与 API Key 吊销同一治理面）
// }
```

**能力生命周期**（市场视角）：

```mermaid
stateDiagram-v2
    [*] --> registered : 能力注册（v4 机制）
    registered --> trial : 目录试运行（仅金牌试用）
    trial --> ga : 评分达标（错误率 < 1%）
    trial --> registered : 评分不达标退回
    ga --> deprecating : 评分 30 天低于淘汰线
    deprecating --> ga : 改进后评分回升
    deprecating --> retired : 7 天宽限期满（v4 ADR-013）
    retired --> [*]
```

#### 3.4.1 本节测试与验证（开放网关鉴权与防伪造）

**前置条件**：应用按 §3.5 完成装配后启动于 8081；`DEMO05_PARTNER_API_KEY` 已 export（partner 接入方已登记）。

**材料——鉴权探针**（四类请求一次打全）：

```bash
# ① 无 X-Api-Key → 401
curl -s -o /dev/null -w "%{http_code}\n" -X POST "http://localhost:8081/open/v1/agent/chat" \
  -H "Content-Type: application/json" \
  -d '{"sessionId":"s-p1","userId":"u1","message":"查订单","capabilities":["agent.chat","order.query"]}'
# ② 伪造 Key → 401
curl -s -o /dev/null -w "%{http_code}\n" -X POST "http://localhost:8081/open/v1/agent/chat" \
  -H "X-Api-Key: wrong-key" -H "Content-Type: application/json" \
  -d '{"sessionId":"s-p1","userId":"u1","message":"查订单","capabilities":["agent.chat","order.query"]}'
# ③ 有效 Key + 伪造内部头 → 200 且 SSE 正常（伪造头被剥除，身份按登记表还原）
curl -N -X POST "http://localhost:8081/open/v1/agent/chat" \
  -H "X-Api-Key: ${DEMO05_PARTNER_API_KEY}" -H "X-Agent-Ns: hr" \
  -H "Content-Type: application/json" \
  -d '{"sessionId":"s-p1","userId":"u1","message":"查一下订单状态","capabilities":["agent.chat","order.query"]}'
# ④ 有效 Key + 未订阅能力 → 403
curl -s -o /dev/null -w "%{http_code}\n" -X POST "http://localhost:8081/open/v1/agent/chat" \
  -H "X-Api-Key: ${DEMO05_PARTNER_API_KEY}" -H "Content-Type: application/json" \
  -d '{"sessionId":"s-p1","userId":"u1","message":"查员工政策","capabilities":["agent.chat","hr.policy-qa"]}'
```

**材料——吊销单测**（JUnit 5；吊销语义在登记表层验证，行为契约断言）：

```java
package demo.demo05;

import java.util.List;

import demo.demo05.controlplane.policy.api.SlaTier;
import demo.demo05.open.gateway.internal.Accessor;
import demo.demo05.open.gateway.internal.AccessorRegistry;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AccessorRegistryTest {

    private final AccessorRegistry registry = new AccessorRegistry();

    private void seed() {
        registry.register(new Accessor("partner-x", "供应商X", SlaTier.SILVER,
                        "cs", List.of("agent.chat"), ""),
                "partner-key-1", "partner-ltk-1");
    }

    @Test
    void 有效Key命中_伪造与缺失不命中() {
        seed();
        assertTrue(registry.byApiKey("partner-key-1").isPresent());
        assertFalse(registry.byApiKey("wrong-key").isPresent());
        assertFalse(registry.byApiKey(null).isPresent());
    }

    @Test
    void 吊销后立即401语义() {
        seed();
        registry.revokeApiKey("partner-key-1");
        assertFalse(registry.byApiKey("partner-key-1").isPresent());   // <1min 生效（即时摘除）
    }

    @Test
    void 长期密钥哈希比较() {
        seed();
        assertTrue(registry.byLongTermKey("partner-x", "partner-ltk-1").isPresent());
        assertFalse(registry.byLongTermKey("partner-x", "wrong-ltk").isPresent());
        // 明文永不入库：登记后表内只有 sha256
        assertFalse(AccessorRegistry.sha256("partner-ltk-1").equals("partner-ltk-1"));
    }
}
```

**步骤与断言**：

| # | 操作 | 预期（PASS 判据） |
|---|------|------------------|
| 1 | 材料探针 ①② | 401 / 401 |
| 2 | 材料探针 ③ | 200 + SSE 流；会话键为 `partner-x:s-p1`（身份按登记表 `mappedLine=cs` 还原，伪造头 `X-Agent-Ns: hr` 未生效） |
| 3 | 材料探针 ④ | 403（能力未订阅——市场只卖订阅内的能力） |
| 4 | 材料单测 `AccessorRegistryTest` | 3/3 绿（有效/伪造/吊销/哈希比较） |
| 5 | 核对存储 | 登记表中只有 Key 哈希（`longTermKeyHash` 为 64 位十六进制），无明文 Key 本体 |

**失败排查**：步骤 2 中伪造头生效（hr 线系统提示词出现）→ 内部头未被剥除（受信头纪律破坏，查 `ApiKeyAuthWebFilter` 剥除顺序是否在鉴权之前）；步骤 3 返回 200 → 订阅校验漏做；吊销后仍放行 → 摘除未生效或存在未失效缓存（学习态直查登记表无缓存，生产态注意密钥表的本地缓存 TTL）。

### 3.5 组装：bootstrap 装配、示意接入方与运行

**原理先行——为什么装配收在 bootstrap**：v10 的新 Bean 分三类：网关执行体/过滤器/签发器是 `open.gateway` 包内自洽的 `@Component`（组件扫描自动发现，无需装配）；而**能力目录**与**接入方登记表**需要种子数据（上架元数据、环境变量密钥），且目录实现依赖 `toolhub` 的 `ToolCatalogService` Bean——"跨包可见 internal + 注入种子"正是 [01-最小Demo搭建.md §3.10] 确立的组装根特权，收在 `bootstrap/OpenConfig`。

**`bootstrap/OpenConfig.java`**：

```java
package demo.demo05.bootstrap;

import java.util.List;
import java.util.Map;

import demo.demo05.controlplane.policy.api.SlaTier;
import demo.demo05.open.gateway.internal.Accessor;
import demo.demo05.open.gateway.internal.AccessorRegistry;
import demo.demo05.toolhub.registry.api.CapabilityDirectory;
import demo.demo05.toolhub.registry.api.ToolCatalogService;
import demo.demo05.toolhub.registry.internal.InMemoryCapabilityDirectory;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** v10 组装根：能力目录上架种子 + 接入方登记（学习态的"policy 下发密钥表"等价物）。 */
@Configuration
public class OpenConfig {

    private static final Logger LOG = LoggerFactory.getLogger(OpenConfig.class);

    @Bean
    public CapabilityDirectory capabilityDirectory(ToolCatalogService toolCatalog) {
        InMemoryCapabilityDirectory directory = new InMemoryCapabilityDirectory(toolCatalog);
        directory.seed(Map.of(
                "agent.chat", new InMemoryCapabilityDirectory.CardMeta(
                        CapabilityCard.CapabilityType.CHAT, "cs",
                        "多业务线对话入口（含工具编排与任务分档）",
                        "https://docs.internal/capabilities/agent-chat", SlaTier.SILVER,
                        List.of(new CapabilityCard.PriceLine("千次调用", 8.0))),
                "order.query", new InMemoryCapabilityDirectory.CardMeta(
                        CapabilityCard.CapabilityType.TOOL, "cs",
                        "订单查询（客服线共享工具组）",
                        "https://docs.internal/capabilities/order-query", SlaTier.SILVER,
                        List.of(new CapabilityCard.PriceLine("千次调用", 2.0))),
                "ticket.create", new InMemoryCapabilityDirectory.CardMeta(
                        CapabilityCard.CapabilityType.TOOL, "cs",
                        "客服工单创建",
                        "https://docs.internal/capabilities/ticket-create", SlaTier.SILVER,
                        List.of(new CapabilityCard.PriceLine("次", 0.01))),
                "doc.search", new InMemoryCapabilityDirectory.CardMeta(
                        CapabilityCard.CapabilityType.RETRIEVAL, "km",
                        "内部文档检索",
                        "https://docs.internal/capabilities/doc-search", SlaTier.SILVER,
                        List.of(new CapabilityCard.PriceLine("千次检索", 1.5))),
                "hr.policy-qa", new InMemoryCapabilityDirectory.CardMeta(
                        CapabilityCard.CapabilityType.RETRIEVAL, "km",
                        "HR 政策问答（知识线检索能力打包）",
                        "https://docs.internal/capabilities/hr-policy-qa", SlaTier.SILVER,
                        List.of(new CapabilityCard.PriceLine("千次问答", 3.0))),
                "sql.query", new InMemoryCapabilityDirectory.CardMeta(
                        CapabilityCard.CapabilityType.TOOL, "da",
                        "只读 SQL 查询（SQL 工具组）",
                        "https://docs.internal/capabilities/sql-query", SlaTier.SILVER,
                        List.of(new CapabilityCard.PriceLine("千次调用", 12.0))),
                "schema.describe", new InMemoryCapabilityDirectory.CardMeta(
                        CapabilityCard.CapabilityType.TOOL, "da",
                        "数据表结构查询",
                        "https://docs.internal/capabilities/schema-describe", SlaTier.SILVER,
                        List.of(new CapabilityCard.PriceLine("千次调用", 1.0)))
        ));
        // 观测统计示意值（生产态 = v5 观测聚合任务定时刷新，判定函数不变）
        directory.refreshStats(Map.of(
                "agent.chat", new InMemoryCapabilityDirectory.MarketStats(0.006, 0.02),
                "order.query", new InMemoryCapabilityDirectory.MarketStats(0.003, 0.05),
                "hr.policy-qa", new InMemoryCapabilityDirectory.MarketStats(0.008, -0.01),
                "sql.query", new InMemoryCapabilityDirectory.MarketStats(0.012, 0.00)
        ));
        return directory;
    }

    @Bean
    public AccessorRegistry accessorRegistry() {
        AccessorRegistry registry = new AccessorRegistry();
        // 密钥一律来自环境变量（硬性规则 9）；未配置时跳过登记并告警——应用可无密钥启动（HTTP 轨不可用，SDK 轨报可读错误）
        String hrKey = System.getenv("DEMO05_HR_ACCESSOR_KEY");
        if (hrKey != null) {
            registry.register(new Accessor("hr", "", SlaTier.SILVER, "hr",
                    List.of("agent.chat", "order.query", "hr.policy-qa"), ""),
                    hrKey, hrKey);   // 学习态演示：长期密钥与 API Key 同源；生产态两者独立签发
        } else {
            LOG.warn("未配置 DEMO05_HR_ACCESSOR_KEY：hr 接入方未登记（SDK 轨不可用）");
        }
        String partnerKey = System.getenv("DEMO05_PARTNER_API_KEY");
        if (partnerKey != null) {
            registry.register(new Accessor("partner-x", "供应商X", SlaTier.SILVER, "cs",
                    List.of("agent.chat"), ""), partnerKey, partnerKey);
        } else {
            LOG.warn("未配置 DEMO05_PARTNER_API_KEY：partner-x 接入方未登记（开放 HTTP 轨不可用）");
        }
        return registry;
    }
}
```

**`business/hr/api/HrAssistantController.java`**——示意接入方（5 条新线的第一个：**只依赖 `open.sdk.api`，与 platform 零依赖**——"自助接入"的代码证据）：

```java
package demo.demo05.business.hr.api;

import java.util.List;

import demo.demo05.open.sdk.api.OpenAgentClient;
import demo.demo05.platform.chat.api.AgentEvent;
import demo.demo05.toolhub.registry.api.CapabilityCard;

import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Flux;

/** hr 线助手：经 open/sdk 门面接入中台（薄壳——拆分时随 SDK 依赖整体搬走）。 */
@RestController
@RequestMapping("/hr")
public class HrAssistantController {

    private final OpenAgentClient openAgent;   // 只 import open.sdk.api——新业务线的接入形态

    public HrAssistantController(OpenAgentClient openAgent) {
        this.openAgent = openAgent;
    }

    @PostMapping(value = "/chat", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<AgentEvent>> chat(@RequestBody ChatRequest req) {
        return openAgent.chat(req.sessionId(), req.userId(), req.message());
    }

    @GetMapping("/catalog")
    public List<CapabilityCard> catalog() {
        return openAgent.catalog();
    }

    public record ChatRequest(String sessionId, String userId, String message) {}
}
```

**运行（全部端口 8081，单 profile `demo05`）**：

```sh
export DEEPSEEK_API_KEY=sk-xxx
export GATEWAY_CREDENTIAL_SECRET=dev-secret-32bytes-minimum-length   # v2 起即需：凭证 HMAC 密钥
export DEMO05_HR_ACCESSOR_KEY=hr-ltk-2026                            # hr 接入方长期密钥（= API Key 种子）
export DEMO05_PARTNER_API_KEY=partner-key-2026                       # 合作伙伴 API Key
mvn spring-boot:run -Dspring-boot.run.profiles=demo05
```

> SDK 门面消费的 `CapabilityCard` 类型来自 `toolhub/registry/api`（目录模型单一事实源，[04-工具服务化与注册中心.md §3.1]）；生产态 agent-sdk jar 会自持 DTO 并经「生产态升级」的转译层映射——学习态复用契约类型避免重复定义漂移。

#### 3.5.1 本节测试与验证（组装与依赖规则）

**前置条件**：环境变量按上文 export；`mvn clean package`。

**步骤与断言**：

| # | 操作 | 预期（PASS 判据） |
|---|------|------------------|
| 1 | `mvn clean package` | 编译通过；ArchUnit 既有规则全绿（业务零互相依赖、internal 不可跨模块引用——hr 只 import `open.sdk.api`/`platform.chat.api`/`toolhub.registry.api` 三个 api 面） |
| 2 | 启动 | 单进程监听 8081；无 Bean 冲突（`OpenAgentClient` 单例、`CapabilityDirectory` 单例）；日志出现 hr/partner 登记（或未配置告警） |
| 3 | `curl http://localhost:8081/hr/catalog` | 返回 7 张能力卡（§3.5 种子） |
| 4 | 缺一个环境变量再启动 | 应用照常启动但对应轨告警且不可用（fail-safe，不 fail-start） |

**失败排查**：Bean 冲突 → `OpenSdkAutoConfiguration` 与手写配置重复定义同一 Bean（SDK 的 Bean 只能来自自动装配）；hr 线 401 → `DEMO05_HR_ACCESSOR_KEY` 与登记值不一致（同源核对）。

## 4. 全篇回归验证（v10 端到端）

> 分主题验证已上移：SDK 自助接入→§3.1.1、目录/SLA→§3.2.1、开放鉴权→§3.4.1、组装→§3.5.1。本节只做市场运营级回归。

| # | 操作 | 预期（PASS 判据） |
|---|------|------------------|
| 1 | 计费对账（月度演练） | `/actuator/metrics/gen_ai.client.token.usage` 按 business_line 聚合 × 能力卡价格线逐笔核对（学习态脚本形态），差异 < 0.5%（与 v6 三方对账同一口径纪律） |
| 2 | hr 线试点全流程计时 | 申请到首条对话 ≤ 1 个工作日（本机演练：写 yaml 配置 + 重启 + `/hr/chat` 打通，对照原两周人肉对接） |
| 3 | 目录巡检脚本 | `GET /open/catalog` 全部能力 100% 有能力卡（文档/SLA/价格/评分四要素非空） |
| 4 | 评分闭环演练 | 对 `hr.policy-qa` 连续 `recordFeedback(down)` + `refreshStats` 注入劣化统计 → 满意度跌破 3.0 且 trend30d 为负 → 进入 DEPRECATING 候选判定（§3.3 规则） |

**失败排查**：对账差异大 → 价格线或档位映射错（回查 §3.3 计费视图与 §3.5 目录种子）；接入超时 → 目录校验/凭证签发链路卡点定位（§3.1.1 步骤 3、§3.1.1 步骤 4 日志）。

## 5. 验收对照

| 验收项 | 目标 | 实测口径 |
|--------|------|---------|
| 自助接入 | 新业务线从申请到首条对话 ≤ 1 个工作日 | hr 线试点实测（原两周） |
| 能力目录 | 全部能力 100% 有能力卡（文档/SLA/价格/评分） | 目录巡检脚本（§4 步骤 3） |
| SLA 分级可验证 | 容量压力注入下金牌零降级、铜牌先降 | 单测 + 压测 + 降级标记统计（§3.2.1） |
| 开放鉴权 | API Key 泄露可单点吊销（哈希表摘除 < 1min 生效） | 吊销演练（§3.4.1 材料单测） |
| 内部头防伪造 | 外部伪造 X-Agent-Ns 100% 被剥除 | §3.4.1 步骤 2 |
| 订阅边界 | 未订阅能力 100% 被 403 拒绝 | §3.4.1 步骤 3 |
| 计费对账 | 转账单与计量聚合差异 < 0.5% | 月度批处理对账（§4 步骤 1） |
| 评分闭环 | 淘汰候选清单月更；deprecating 决策引用评分数据 | 市场看板（生产态）+ §4 步骤 4 演练 |

### 5.1 本节核对（验收对照）

- 每项验收的"实测口径"均可由已上移的本节验证执行（自助接入→§3.1.1、SLA→§3.2.1、鉴权/防伪造/订阅→§3.4.1、对账/评分→§4），无仅有目标无口径的条目。

## 6. 本迭代的 ADR

| # | 决策 | 理由 |
|---|------|------|
| ADR-031 | 能力市场复用 registry（不另建市场服务） | 目录的本质就是注册中心的消费者视图；两个"真相源"必然漂移。**学习态备注**：复用不是数据同步，是判定权移交——`InMemoryCapabilityDirectory.listable()` 直接查 `ToolCatalogService`（§3.2） |
| ADR-032 | SLA 用资源映射（优先级/降级顺序/预算保护）不用物理隔离 | 金铜同池提高利用率；隔离集群成本翻倍且金牌也救不了供应商级故障 |
| ADR-033 | 开放鉴权 API Key（手写 WebFilter）先行、OAuth 二期 | 内部主场景 Key 够用；OAuth 引入 spring-security 全套过滤器链，等外部接入量证明必要性再付复杂度。**学习态备注**：SDK 轨短期凭证直接复用 v2 `CredentialVerifier` 签名链（§3.4 同进程 Bean 注入）；OAuth 依赖本地仓库未下载，按铁律 0 只给概念骨架 |
| ADR-034 | 计费复用 v2/v6 计量口径，只加价格线 | 计费是计量的视图变换；另建计费系统 = 两套口径必然对不上账。**学习态备注**：计量源 = Actuator 指标端点（[05-全链路可观测.md §3.5]），生产态换 Prometheus 聚合，口径不变 |

### 6.1 本节核对（ADR）

- 四条 ADR 可回指落点：ADR-031→§3.2 目录复用、ADR-032→§3.2 SLA 映射、ADR-033→§3.4 双轨取舍（OAuth 二期已按铁律 0 标注未实证依赖）、ADR-034→§3.3 计费视图。
- 两条学习态备注与 [00-需求分析与架构设计 §3.1] 的映射规则口径一致：决策内核不因学习态降级而改变。

## 7. v10 的痛点（驱动下一迭代）

市场开放后接入方数量翻倍，两件事同时暴露：① v8 的容灾演练是**季度手工剧本**，接入方越多"演练覆盖不过来"，且监管要求常态化证据链；② 新接入方没有容量意识，营销线一次活动把共享容量打满，银牌全线受影响——**扩容靠拍脑袋，且扩容不看预算**。→ [12-混沌工程与容量治理.md](12-混沌工程与容量治理.md)

### 7.1 本节核对（v10 痛点衔接）

- 痛点与本篇一致：v10 只解决"商品化接入"（鉴权/目录/SLA/计费），演练仍是 v8 的季度手工剧本、扩容无容量模型；常态化演练与容量治理由 12 篇承接，SLA 的容量压力开关（§3.2 `capacityPressure`）将由 12 篇的容量模型供给真实数据源。
