# 项目 05：企业级 Agent 中台 — 11-中台能力开放与 API 市场

> **定位**：中台从"三业务线定制承接"转向"能力商品化"——业务线**自助接入**（SDK + 声明式配置，接入周期从两周压到一天）、能力**目录化**（API 市场：有什么能力、SLA 几级、怎么计费、评分如何）、对外**受控开放**（开放网关：API Key / OAuth 客户端凭证双轨）。v3 的注册中心、v6 的配额归因、v9 的档位路由在本迭代被重新组装成"市场"。本篇遵循全项目「学习态」口径（[00-需求分析与架构设计 §3.1]）：生产态的双新增（独立进程 **open-gateway** + 独立依赖 jar **agent-sdk**）在学习态落为 **`open/` 包下的两个子包**——`open/gateway`（能力开放网关，同进程 8081）与 `open/sdk`（SDK 风格客户端包）。**SDK 门面 / 凭证续期 / SLA 策略 / 开放网关鉴权代码完整可手写（一行不省略）**；OAuth 轨保留概念讲解并按铁律 0 标注（本地仓库未下载相关 jar，不得写成真实 API）。
>
> **本篇组织 = 步骤流**：7 个步骤，每步一小段代码（单块 ≤50 行）+ `✅ 立即验证`（完整 curl / 日志 grep + 预期输出）。**抄完一步、跑一步、看到效果，再进下一步**。所有类只在被使用的步骤出现；已有类的增量演化（如 `AccessorRegistry` 随轨道逐次加方法）都显式标注"本步新增"。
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

| v9 痛点 | 本次迭代对策（落点 = 步骤） |
|---------|-------------|
| 接入周期两周起、中台团队成瓶颈 | open/sdk：声明式配置 + 凭证自动续期，一天自助接入（步骤 4-5） |
| 能力不可见、重复问询 | 能力目录：registry 升级出能力卡视图（能力/SLA/价格/评分/文档，步骤 2） |
| 无 SLA 承诺、故障互相扯皮 | 金/银/铜三级 SLA，映射到资源保障策略（步骤 6） |
| 对外开放无受控通道 | open/gateway：API Key（简单场景）+ OAuth 客户端凭证（合作伙伴，二期）（步骤 1/3） |

**先答三问（整个 open 包）**：①它是干什么的？——中台的"前台"：把 v2-v9 沉淀的能力（对话/工具/检索）包装成**可被发现的商品**（目录）、**可被自助消费的商品**（SDK）、**可被受控售卖的商品**（开放网关鉴权与配额）。②为什么此刻才需要？——v9 之前中台只有 3 条"亲生"业务线，接不接入、怎么接入都是中台团队和业务团队一对一谈判的事，"商品化"没有对象；v9 之后能力分层（任务档位）、成本可归因（计量）、工具有目录（注册中心），商品化的**原材料**才齐了。③为什么是"网关 + SDK"两个东西？——因为接入方有两类且诉求相反：内部业务线要的是**开发体验**（引依赖、写配置、注入门面就能用），外部合作伙伴要的是**安全边界**（不能进内网、只能调订阅的能力、密钥可单点吊销）。一个组件同时讨好两类人必然两头不讨好，所以拆成 SDK（对内体验）与开放网关（对外边界），生产态它们甚至不在同一信任域里。

### 1.1 本节核对（四问）

- 四问完整；对策落点全部对应本篇步骤：SDK→步骤 4-5、目录/SLA→步骤 2/6、开放网关→步骤 1/3、市场运营→步骤 7。
- 「影响了哪些模块」的包名与本工程实际结构一致：`toolhub/registry`（[04-工具服务化与注册中心.md]）、`controlplane/policy`（[03-ControlPlane建设.md]、[06-业务线隔离与资源治理.md §3.2]）。

## 2. 开放架构全景（学习态）

**原理先行——为什么开放网关是"新增入口"而不是改造 llm-gateway**：llm-gateway 的存在意义是"数据面薄网关"（[02-LLM网关独立.md §2] 的边界纪律：鉴权、计量、路由三件事，不做语义）。而"开放语义"要处理的是另一族问题：鉴权形态不同（API Key/OAuth 对外，短期凭证对内）、配额口径不同（开放配额按接入方而非业务线）、审计深度不同（对外审计要求可追溯到具体合作伙伴合同）。把开放语义塞进 llm-gateway，薄网关立刻变厚——每一层安全边界都应该有自己的门。所以 open-gateway 是**新增的第二道门**，它鉴权之后**以内网身份**复用既有能力（凭证链、目录、配额、路由全部复用，不重建）。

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
| agent-sdk 独立依赖 jar（业务方 pom 引入） | `open/sdk` 子包（同工程；接入方只 import `open.sdk.api`） | SDK 的本质是"门面 + 自动装配"，包边界已能演练全部分层；独立 jar 的发布机制（SPI 自动装配）保留完整讲解与「生产态升级」（步骤 5） |
| SDK → 网关 HTTP 调用（短期凭证） | `CapabilityGateway` 接口缝（进程内直调，凭证照传） | 接口签名 = 线上协议；拆分时实现换成 HTTP 客户端，调用方零改动（与 `ToolRegistry`"v1 进程内、v4 远程"同一范式） |
| 密钥表由 policy-service 下发、加密存储 | `bootstrap/OpenConfig` 启动种子（环境变量注入） | 登记动作的学习态等价物；密钥同样不落明文（硬性规则 9） |

> **每处学习态降级都带「学习态：… ／ 生产态：…」对照**。你在本篇学的是**开放语义的分层**（鉴权轨、目录、SLA、计费）——物理拆分只是把这些包变成进程，属于部署动作而非设计动作。

### 2.1 本节核对（开放架构全景）

- 全景图中开放网关与内部网关（gateway 包）职责分离；能力目录复用 registry（ADR-031），无第二个"真相源"——`InMemoryCapabilityDirectory` 的"工具型能力存在性判定"直接调 `ToolCatalogService.get()`（步骤 2 代码可证）。
- open/sdk 只被接入方依赖、open/gateway 只依赖既有包的 api 层与 gateway.security——依赖方向无环（与 §4 人工核对清单口径一致）。

## 3. 步骤流（关键实现：抄一步、跑一步）

本篇结束时你会建成的结构总览（**代码按步骤逐步出现，不要提前抄**）：

```
demo.demo05
├── open/
│   ├── gateway/
│   │   ├── api/                 # CapabilityGateway(步4)/OpenChatRequest(步3)/OpenCredential(步4)
│   │   ├── internal/            # Accessor+AccessorRegistry(步1起)/AccessorCredentialIssuer(步4)
│   │   │                        #   DefaultCapabilityGateway(步3起)
│   │   └── web/                 # ApiKeyAuthWebFilter(步1)/OpenGatewayController(步2起)
│   └── sdk/
│       ├── OpenSdkAutoConfiguration.java   # 步骤 4 起
│       ├── api/                 # OpenAgentClient(步5)
│       └── internal/            # OpenSdkProperties+SdkCredentialRefresher(步4)/DefaultOpenAgentClient(步5)
├── toolhub/registry/            # CapabilityCard/CapabilityDirectory(步2)——registry 的市场视图
├── controlplane/policy/         # SlaTier(步2)/SlaPolicyService+MarketPolicyController(步6)
└── business/hr/                 # HrAssistantController(步5)——示意接入方
```

**运行基线**（单应用、端口 8081、单 profile `demo05`；步骤 1 起即需前三个变量，`DEMO05_HR_ACCESSOR_KEY` 步骤 4 才用）：

```sh
export DEEPSEEK_API_KEY=sk-xxx
export GATEWAY_CREDENTIAL_SECRET=dev-secret-32bytes-minimum-length   # v2 起即需：凭证 HMAC 密钥
export DEMO05_PARTNER_API_KEY=partner-key-2026                       # 合作伙伴 API Key
mvn spring-boot:run -Dspring-boot.run.profiles=demo05
```

---

### 步骤 1：开放之门——接入方登记与 API Key 鉴权过滤器

**为什么（先答"为什么是双轨"）**：接入方两类、信任域两重：内部业务线（SDK 轨）在内网，拿**长期密钥换 15 分钟短期凭证**（v2 凭证链，泄漏窗口有界，步骤 4 建）；外部合作伙伴（HTTP 轨）在公网，拿**长期有效的 API Key**（简单、可单点吊销；泄漏风险用"只存哈希 + 即时吊销"对冲，吊销治理面在步骤 6）。两轨的鉴权强度、凭证形态、吊销语义都不同，但**下游数据路径只有一条**（验身份 → 校验订阅 → 映射命名空间 → 委托会话编排，步骤 3）——双轨只发生在"身份从哪来"，不发生在"身份来了之后怎么办"。

**为什么第一道门是过滤器（三问）**：①`Accessor` 是"接入方身份"的不可变载体（身份、订阅集、映射命名空间、长期密钥哈希），`AccessorRegistry` 是双钥匙（API Key、长期密钥）的登记表，`ApiKeyAuthWebFilter` 拦下所有 `/open/**` 请求：无 Key/伪造 Key 一律 401，有效 Key 则把身份放进 Reactor Context 放行。②为什么此刻需要？——开放网关的一切判定（订阅校验、SLA、命名空间映射）都依赖"这个调用者是谁"，而身份在开放语义下必须来自**登记表 + 凭证**，不能来自请求自报（v6 防伪造纪律的开放版）；合作伙伴从公网进来，这是第一道也是唯一一道"认人"的机会。③为什么这么写？——四个安全细节：**只存哈希**（表泄露不泄露 Key 本体）；**常量时间比较**（先哈希再查表/比较哈希字节，比较成本与输入无关，防时序侧信道——与 [02-LLM网关独立.md §3.6] 同一手法）；**先剥头再鉴权**（失败路径也不能让伪造的内部受信头进下游）；**Context 而非 ThreadLocal**（WebFlux 铁律，一个 EventLoop 线程交替处理多个请求，ThreadLocal 必串）。

`demo/demo05/open/gateway/internal/Accessor.java`（SLA 档字段步骤 6 随 SLA 分级增量演化加入）：

```java
package demo.demo05.open.gateway.internal;

import java.util.List;

/** 接入方身份（学习态内存登记；生产态身份/密钥表由 policy-service 下发并加密存储）。 */
public record Accessor(
        String accessorId,                  // 全局唯一："hr" | "partner-x"
        String partner,                     // 外部合作伙伴名称；内部业务线为空串
        String mappedLine,                  // 映射的内部命名空间："hr"（自有）/ "cs"（合作方挂靠既有线）
        List<String> allowedCapabilities,   // 订阅的能力（能力目录 capability id）
        String longTermKeyHash              // sha256(长期密钥)——明文密钥永不进内存表
) {
    /** Reactor Context 键：写入方（ApiKeyAuthWebFilter）与读取方（OpenGatewayController）共用一个常量。 */
    public static final String CONTEXT_KEY = "open.accessor";
}
```

`demo/demo05/open/gateway/internal/AccessorRegistry.java`（本步先有 API Key 轨的三个方法；`byId` 步骤 3、`byLongTermKey` 步骤 4、`revokeApiKey` 步骤 6 随各自消费方增量加入——登记表随轨道变厚）：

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
                accessor.accessorId(), accessor.partner(),
                accessor.mappedLine(), accessor.allowedCapabilities(), sha256(longTermKey)));
        accessorIdByApiKeyHash.put(sha256(apiKey), accessor.accessorId());
    }

    /** HTTP 轨：API Key → 身份（先哈希再查表，比较成本与 Key 无关）。 */
    public Optional<Accessor> byApiKey(String apiKey) {
        if (apiKey == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(accessors.get(accessorIdByApiKeyHash.get(sha256(apiKey))));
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

`demo/demo05/open/gateway/web/ApiKeyAuthWebFilter.java`：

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

`demo/demo05/bootstrap/OpenConfig.java`（组装根初版：只登记 partner-x——本步唯一的消费场景；目录种子步骤 2、hr 登记步骤 4 再长出来。密钥一律环境变量（硬性规则 9），未配置时跳过登记并告警——应用可无密钥启动）：

```java
package demo.demo05.bootstrap;

import java.util.List;

import demo.demo05.open.gateway.internal.Accessor;
import demo.demo05.open.gateway.internal.AccessorRegistry;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** v10 组装根：接入方登记（学习态的"policy 下发密钥表"等价物）；目录种子步骤 2 增量。 */
@Configuration
public class OpenConfig {

    private static final Logger LOG = LoggerFactory.getLogger(OpenConfig.class);

    @Bean
    public AccessorRegistry accessorRegistry() {
        AccessorRegistry registry = new AccessorRegistry();
        String partnerKey = System.getenv("DEMO05_PARTNER_API_KEY");
        if (partnerKey != null) {
            registry.register(new Accessor("partner-x", "供应商X", "cs",
                    List.of("agent.chat"), ""), partnerKey, partnerKey);
        } else {
            LOG.warn("未配置 DEMO05_PARTNER_API_KEY：partner-x 接入方未登记（开放 HTTP 轨不可用）");
        }
        return registry;
    }
}
```

**✅ 立即验证**（应用启动后，三连观察过滤器的完整行为谱）：

```bash
# ① 无 X-Api-Key → 401（过滤器在 404 之前拦下——/open/catalog 此刻根本不存在）
curl -s -o /dev/null -w "%{http_code}\n" "http://localhost:8081/open/catalog"
# 预期输出：401

# ② 伪造 Key → 401
curl -s -o /dev/null -w "%{http_code}\n" "http://localhost:8081/open/catalog" -H "X-Api-Key: wrong-key"
# 预期输出：401

# ③ 有效 Key 打尚不存在的路径 → 404（放行证据：过滤器只认人不管路）
curl -s -o /dev/null -w "%{http_code}\n" "http://localhost:8081/open/nothing" -H "X-Api-Key: ${DEMO05_PARTNER_API_KEY}"
# 预期输出：404

# ④ 有效 Key + 伪造内部受信头 → 仍 404（伪造头已被剥除，不产生任何效果）
curl -s -o /dev/null -w "%{http_code}\n" "http://localhost:8081/open/nothing" \
  -H "X-Api-Key: ${DEMO05_PARTNER_API_KEY}" -H "X-Agent-Ns: hr"
# 预期输出：404
```

失败排查：①返回 404 而非 401 → 过滤器没被注册（`@Component` 缺失或启动类不在 `demo.demo05` 包根）；③返回 401 → `DEMO05_PARTNER_API_KEY` 与登记值不一致（bootstrap 种子读的是同名环境变量，须逐字一致）。剥头双保险：即使本过滤器漏剥，[06-业务线隔离与资源治理.md] 的 `CredentialNamespaceFilter`（`@Order(-200)`）也会剥——但本过滤器 order 更高（`HIGHEST_PRECEDENCE + 10`），`/open/**` 的脏头在最早的关口就已消失。

---

### 步骤 2：能力目录——CapabilityCard 与市场货架（/open/catalog）

**为什么（原理先行——目录是市场的"货架"）**：市场成立的前提是买家**不看代码就能决定买不买**：有什么能力（描述/文档）、SLA 几级（承诺什么）、怎么计费（价格线）、别人用得怎么样（评分）。这四件事合起来就是**能力卡（Capability Card）**。而 ADR-031 的决策是：**能力市场复用 registry，不另建市场服务**——目录的本质就是注册中心的"消费者视图"：工具型能力的存在性、健康位都已经在 `ToolCatalogService` 里（[04-工具服务化与注册中心.md §3.1]），市场只是在其上叠加"卖"的元数据（定价、文档、评分）并换个面向消费者的读法。另建市场服务 = 两个"真相源"必然漂移（市场说有、registry 说无），这是所有"目录型系统"的头号事故源。

`demo/demo05/controlplane/policy/api/SlaTier.java`（全项目唯一的 SLA 枚举——能力卡、接入方登记、SDK 属性、策略服务共用；三档的资源映射与治理策略在步骤 6）：

```java
package demo.demo05.controlplane.policy.api;

/** SLA 三档（步骤 6 表）：枚举收在 policy 的 api 包——SLA 语义的归属地是策略层。 */
public enum SlaTier { GOLD, SILVER, BRONZE }
```

`demo/demo05/toolhub/registry/api/CapabilityCard.java`：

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
        List<PriceLine> pricing,    // 计费线（内部转账价，计费对账在步骤 7）
        HealthScore score           // 能力健康分（评分，反馈回写在步骤 7）
) {
    public enum CapabilityType { CHAT, TOOL, RETRIEVAL }

    public record PriceLine(String unit, double internalTransferPrice) {}   // unit: 次/千Token/千调用

    public record HealthScore(double satisfaction, double errorRate, double trend30d) {}
}
```

`demo/demo05/toolhub/registry/api/CapabilityDirectory.java`（市场只读门面；`recordFeedback` 评分回写步骤 7 随消费方加入）：

```java
package demo.demo05.toolhub.registry.api;

import java.util.List;
import java.util.Optional;

/** 能力目录门面（registry 的市场视图，ADR-031）：浏览/单查。 */
public interface CapabilityDirectory {

    /** 全量上架能力（只含通过存在性校验的卡片）。 */
    List<CapabilityCard> market();

    /** 单个能力卡。 */
    Optional<CapabilityCard> card(String capabilityId);
}
```

`demo/demo05/toolhub/registry/internal/InMemoryCapabilityDirectory.java`（「学习态：进程内 `ConcurrentHashMap` 元数据表 + 复用 `ToolCatalogService` 存在性判定 ／ 生产态：registry-service 内的目录表 + 观测聚合任务（需在 pom.xml 中添加依赖：持久化按 [04-工具服务化与注册中心.md §3.7] 对照清单，观测侧复用 v5 的 Micrometer→Prometheus 栈，无新增依赖）」）：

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

/** 进程内能力目录：上架元数据 + 观测统计；工具型能力存在性复用注册中心。 */
public class InMemoryCapabilityDirectory implements CapabilityDirectory {

    /** 上架元数据（市场侧维护；生产态 = registry-service 目录表）。 */
    public record CardMeta(CapabilityCard.CapabilityType type, String servedBy, String description,
                           String documentationUrl, SlaTier defaultSla,
                           List<CapabilityCard.PriceLine> pricing) {}

    /** 观测统计（学习态由 bootstrap 注入示意值；生产态 = v5 观测聚合任务定时刷新）。 */
    public record MarketStats(double errorRate, double trend30d) {}

    private static final double DEFAULT_SATISFACTION = 4.2;

    private final ToolCatalogService toolCatalog;
    private final Map<String, CardMeta> metas = new ConcurrentHashMap<>();
    private final Map<String, MarketStats> stats = new ConcurrentHashMap<>();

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
                        DEFAULT_SATISFACTION, s.errorRate(), s.trend30d()));
    }
}
```

**关键点解读**：
- **`listable` 是 ADR-031 的一行代码版**：工具型能力只有 registry 里有对应的 `ToolRegistration` 才上架——工具被下线（DEPRECATING→retired）后市场自动消失该卡片，**市场永不展示 registry 不认的东西**。这就是"复用真相源"的具体形态：不是数据同步，是**判定权移交**。
- **errorRate/trend30d 是"观测输入"不是本类计算**——学习态由 bootstrap 注入示意值并显式标注，生产态来自 v5 观测聚合；把"计算"与"来源"分开，切换数据源时零改动。满意度本步固定为默认值，评分回写（滚动均值）步骤 7 才登场。
- **`seed`/`refreshStats` 刻意不进接口**：与 [04-工具服务化与注册中心.md §3.1] 的 `bindCallback`/`attachRules` 同一纪律——装配特权收在 internal，接口只留消费者需要的方法，接口小拆分缝才干净。

`demo/demo05/open/gateway/web/OpenGatewayController.java`（本步只有目录浏览端点；对话端点步骤 3 增量——注解式 Controller 是项目统一约定，[02-LLM网关独立.md §3.4] 的函数式路由是网关代理场景专属例外）：

```java
package demo.demo05.open.gateway.web;

import java.util.List;

import demo.demo05.toolhub.registry.api.CapabilityCard;
import demo.demo05.open.gateway.internal.DefaultCapabilityGateway;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** 开放网关 HTTP 轨：身份取自 Reactor Context（ApiKeyAuthWebFilter 写入），执行委托 DefaultCapabilityGateway。 */
@RestController
public class OpenGatewayController {

    private final DefaultCapabilityGateway gateway;

    public OpenGatewayController(DefaultCapabilityGateway gateway) {
        this.gateway = gateway;
    }

    @GetMapping("/open/catalog")
    public List<CapabilityCard> catalog() {
        return gateway.catalog();
    }
}
```

`demo/demo05/open/gateway/internal/DefaultCapabilityGateway.java`（初版：目录读路径 + 会话编排依赖先注入——chat 方法步骤 3 随请求契约一起到；`catalog()` 是它本步唯一的公开方法）：

```java
package demo.demo05.open.gateway.internal;

import java.util.List;

import demo.demo05.toolhub.registry.api.CapabilityCard;
import demo.demo05.toolhub.registry.api.CapabilityDirectory;

import org.springframework.stereotype.Component;

/** 开放网关执行体：双轨身份在此汇合，校验与路由只有一条路径（方法随步骤增量出现）。 */
@Component
public class DefaultCapabilityGateway {

    private final AccessorRegistry registry;
    private final CapabilityDirectory directory;

    public DefaultCapabilityGateway(AccessorRegistry registry,
                                    CapabilityDirectory directory) {
        this.registry = registry;
        this.directory = directory;
    }

    /** 能力目录（市场视图）。 */
    public List<CapabilityCard> catalog() {
        return directory.market();
    }
}
```

> `registry` 字段本步暂无方法消费、步骤 3 的 `chatFor`/`chat` 起使用——先注入是为了让构造器签名一步到位（步骤 3/4 只加字段不改已有参数顺序），这是增量演化的装配纪律：**参数只追加、从不重排**，避免每步都改一遍构造器。

`bootstrap/OpenConfig.java` 增量（新增 `capabilityDirectory` Bean：7 张卡上架种子 + 观测示意值；import 补 `java.util.Map`、`SlaTier`、`CapabilityDirectory`、`InMemoryCapabilityDirectory`、`ToolCatalogService`、`CapabilityCard`）：

```java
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
```

**✅ 立即验证**：

```bash
# 目录浏览（货架全景）
curl -s "http://localhost:8081/open/catalog" -H "X-Api-Key: ${DEMO05_PARTNER_API_KEY}"
```

预期输出（7 张卡，节选首卡，其余 6 张同构）：

```json
[{"capabilityId":"agent.chat","type":"CHAT","servedBy":"cs","description":"多业务线对话入口（含工具编排与任务分档）","documentationUrl":"https://docs.internal/capabilities/agent-chat","defaultSla":"SILVER","pricing":[{"unit":"千次调用","internalTransferPrice":8.0}],"score":{"satisfaction":4.2,"errorRate":0.006,"trend30d":0.02}}, …]
```

巡检形态（卡片数 + 货架四要素非空校验，§4 回归复用）：

```bash
curl -s "http://localhost:8081/open/catalog" -H "X-Api-Key: ${DEMO05_PARTNER_API_KEY}" \
  | python3 -c "import json,sys; cards=json.load(sys.stdin); print(len(cards), all(c['documentationUrl'] and c['pricing'] and c['score'] for c in cards))"
# 预期输出：7 True
```

失败排查：401 → 回查步骤 1（Key 与登记不一致）；缺某工具卡片 → `listable` 判定失败（该工具未在 [04-工具服务化与注册中心.md §3.5] `ToolhubConfig` 种子注册，先注册工具再上架）；`errorRate` 全 0 → `refreshStats` 种子漏注入。

---

### 步骤 3：开放对话端点——双轨汇合的唯一数据路径

**为什么（三问）**：①`OpenChatRequest` 定义请求契约、`DefaultCapabilityGateway.chatFor` 是"能力开放"语义的执行体：市场卖的是**订阅范围内的能力**，越权调用、目录外能力、伪造身份都在这里被挡下。②为什么此刻需要？——货架（目录）已就位，现在把"买"的通道打开：`POST /open/v1/agent/chat` 是合作伙伴系统（没有 JVM、引不了 SDK）唯一能用的协议入口，也是本篇所有 curl 探针的打点。③为什么这么写？——校验 **fail-closed**（目录说没有 = 拒绝）；会话键与用户标识都带接入方前缀（多接入方共用一条内部线时互不串会话——命名空间隔离在开放语义下的延伸）；能力声明里只有 TOOL 型才进 `enabledTools`（CHAT/RETRIEVAL 型是编目概念，不直接变工具参数）；**请求体里没有身份字段**——身份只能来自已验证的凭证/登记表，绝不来自请求体（防伪造）。

`demo/demo05/open/gateway/api/OpenChatRequest.java`：

```java
package demo.demo05.open.gateway.api;

import java.util.List;

/** 开放对话请求：身份不在此处——它永远来自已验证的凭证，绝不来自请求体（防伪造，步骤 1/4）。 */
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

`DefaultCapabilityGateway` 改造（本步新增：`verifier`/`chat` 两个字段与构造参数（追加在已有参数之后）、`chat` 与 `chatFor` 两个方法；import 补 `gateway.security.CredentialVerifier`、`platform.chat.api.AgentChatService/AgentEvent`、`open.gateway.api.OpenChatRequest`、`org.springframework.http.HttpStatus/codec.ServerSentEvent/web.server.ResponseStatusException`、`reactor.core.publisher.Flux`）：

```java
    private final CredentialVerifier verifier;   // v2 网关验签组件（同进程 Bean 注入，[02-LLM网关独立.md §3.5]）
    private final AgentChatService chat;         // 会话编排门面（[01-最小Demo搭建.md 步骤 3]）

    // 构造器参数在 registry/directory 之后追加 verifier 与 chat（参数只追加、从不重排）

    /** 凭证轨对话：验签 → 还原接入方 → 公共路径（SDK 轨入口；HTTP 轨由控制器直接走 chatFor）。 */
    public Flux<ServerSentEvent<AgentEvent>> chat(OpenChatRequest request, String credential) {
        // 验签（v2 凭证链）→ principal 即 accessorId（身份永远从凭证还原，不取自请求体）
        return verifier.verify(credential)
                .flatMapMany(principal -> registry.byId(principal)          // byId 本步新增，见下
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
```

`AccessorRegistry` 增量（本步新增一个方法：凭证验签后的身份回查）：

```java
    /** 凭证已验签后的身份回查（principal = accessorId）。 */
    public Optional<Accessor> byId(String accessorId) {
        return Optional.ofNullable(accessors.get(accessorId));
    }
```

`OpenGatewayController` 增量（新增对话端点；import 补 `HttpStatus/MediaType/codec.ServerSentEvent/PostMapping/RequestBody`、`OpenChatRequest`、`Accessor`、`platform.chat.api.AgentEvent`、`ResponseStatusException`、`reactor.core.publisher.Flux`）：

```java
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
```

**为什么是 `Flux.deferContextual`**：Context 是**订阅时**的链路属性，不是装配时的——`deferContextual` 延迟到订阅时才读 Context；身份缺失显式 401（过滤器只放行"有有效 Key"的请求，Context 里身份对象缺失属于防御分支）。

**生产态语义对照**：生产态里这一步是"剥除外部 `X-Agent-Ns` → 按接入方身份重注入受信头 → 转发内部平台"；学习态同进程后，**信任语义不变、载体变了**——受信身份不再走 HTTP 头，而是通过不可变的 `Accessor` 对象直接进入 `ChatCommand`（命名空间/会话前缀/用户前缀三处落位）。防伪造纪律一条没少：外部同名头在过滤器剥除（步骤 1），身份只从 Key/凭证还原。

**OAuth 2.0 客户端凭证轨（合作伙伴，二期）**：对需要更细授权范围（scope 限定能力子集）与可吊销凭证的合作伙伴，开放网关增加 OAuth client_credentials 端点（`/oauth/token` 签发短寿命 JWT，网关本地验签）。基于 spring-security-oauth2-resource-server 实现为业界标准做法——**需在 pom.xml 中添加依赖 `org.springframework.boot:spring-boot-starter-oauth2-resource-server` 并引入后 javap 实证其过滤器链 API（本地仓库未下载该 jar，按铁律 0 标注，以下为概念代码）**；本项目手写 API Key 轨已覆盖内部主场景，OAuth 轨作为对外开放的二期目标（ADR-033 记录双轨取舍）。

```java
// 概念代码：OAuth client_credentials 轨的接入形态骨架（真实 API 需引入依赖后 javap 实证，见上注）
// @Component
// public class OAuthResourceServerConfig {
//     // 注册 JwtDecoder（网关本地验签，不外呼）；scope → 订阅能力的映射复用 Accessor.allowedCapabilities
//     // 令牌自省/吊销走 policy-service（与 API Key 吊销同一治理面，步骤 6）
// }
```

**✅ 立即验证**（四类请求一次打全——鉴权/防伪造/订阅边界全覆盖）：

```bash
# ① 无 X-Api-Key → 401
curl -s -o /dev/null -w "%{http_code}\n" -X POST "http://localhost:8081/open/v1/agent/chat" \
  -H "Content-Type: application/json" \
  -d '{"sessionId":"s-p1","userId":"u1","message":"查订单","capabilities":["agent.chat","order.query"]}'
# 预期输出：401

# ② 伪造 Key → 401
curl -s -o /dev/null -w "%{http_code}\n" -X POST "http://localhost:8081/open/v1/agent/chat" \
  -H "X-Api-Key: wrong-key" -H "Content-Type: application/json" \
  -d '{"sessionId":"s-p1","userId":"u1","message":"查订单","capabilities":["agent.chat","order.query"]}'
# 预期输出：401

# ③ 有效 Key + 伪造内部头 → 200 且 SSE 正常（伪造头被剥除，身份按登记表还原）
curl -N -X POST "http://localhost:8081/open/v1/agent/chat" \
  -H "X-Api-Key: ${DEMO05_PARTNER_API_KEY}" -H "X-Agent-Ns: hr" \
  -H "Content-Type: application/json" \
  -d '{"sessionId":"s-p1","userId":"u1","message":"查一下订单状态","capabilities":["agent.chat","order.query"]}'
# 预期：SSE 流正常返回；且 cs 线系统提示词生效（mappedLine=cs，而非伪造头声称的 hr）

# ④ 有效 Key + 未订阅能力 → 403（市场只卖订阅内的能力）
curl -s -o /dev/null -w "%{http_code}\n" -X POST "http://localhost:8081/open/v1/agent/chat" \
  -H "X-Api-Key: ${DEMO05_PARTNER_API_KEY}" -H "Content-Type: application/json" \
  -d '{"sessionId":"s-p1","userId":"u1","message":"查员工政策","capabilities":["agent.chat","hr.policy-qa"]}'
# 预期输出：403
```

失败排查：③中伪造头生效（hr 线系统提示词出现）→ 内部头未被剥除（受信头纪律破坏，查 `ApiKeyAuthWebFilter` 剥除顺序是否在鉴权之前）；④返回 200 → 订阅校验漏做；③ 401 但 Key 无误 → 过滤器写 Context 与控制器读 Context 的键不一致（`Accessor.CONTEXT_KEY` 必须两侧共用同一常量）；总耗时明显高于直连 `/cs/chat` → 正常（首次调用含模型首 token 延迟，属模型侧而非网关侧）。

---

### 步骤 4：凭证签发与自动续期（SDK 轨的地基）

**为什么（三问）**：①`AccessorCredentialIssuer` 把"长期密钥"换成一个 15 分钟 TTL 的 HMAC 短期凭证（格式 `accessorId.expiry.signature`）；`SdkCredentialRefresher`（open/sdk 包的第一个类）让业务代码**永远接触不到"过期凭证"这个概念**——它在 10 分钟处主动换新。②为什么此刻需要？——开放网关对内也要过 v2 网关的凭证纪律：供应商 Key 只活在 gateway 包里，接入方只持短期凭证；SDK 轨（步骤 5 的门面）消费的正是这两个组件。③为什么这么写？——**验签与签名复用 `gateway.security.CredentialVerifier` 的同一个 HMAC**（同进程直接注入 Bean），密钥同源（`GATEWAY_CREDENTIAL_SECRET`）——不另起炉灶就是"复用凭证链"的字面落实（ADR-033）；TTL 与 v2 完全一致（15 分钟，ADR-007）。

`demo/demo05/open/gateway/api/OpenCredential.java`：

```java
package demo.demo05.open.gateway.api;

/** 短期开放凭证（HMAC 签名，15 分钟 TTL，ADR-033 复用 v2 凭证链）。 */
public record OpenCredential(String value, long expiresAt) {}
```

`demo/demo05/open/gateway/internal/AccessorCredentialIssuer.java`：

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
            Accessor accessor = registry.byLongTermKey(accessorId, longTermKey)   // byLongTermKey 本步新增，见下
                    .orElseThrow(() -> new SecurityException("接入方未登记或长期密钥错误"));
            long expiresAt = System.currentTimeMillis() + TTL_MILLIS;
            String payload = accessor.accessorId() + "." + expiresAt;
            return new OpenCredential(payload + "." + verifier.sign(payload), expiresAt);
        });
    }
}
```

`AccessorRegistry` 增量（本步新增：SDK 轨的长期密钥校验——哈希字节常量时间比较，防时序侧信道）：

```java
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
```

`DefaultCapabilityGateway` 增量（新增 `issuer` 字段与构造参数（追加）、`issueCredential` 方法；并**抽出接口缝** `CapabilityGateway`——三个方法此刻全部有实现，抽接口零行提前代码。接口缝的存在理由第一次成为必需：续期器（SDK 侧组件）与网关之间需要一条"实现可换、契约不变"的边界——生产态实现换成 HTTP 客户端时，调用方零改动）：

```java
    // 新增字段与构造参数（追加在 chat 之后）
    private final AccessorCredentialIssuer issuer;

    /** 长期密钥 → 短期凭证（15 分钟 TTL；SDK 每 10 分钟续期）。 */
    public Mono<OpenCredential> issueCredential(String accessorId, String longTermKey) {
        return issuer.issue(accessorId, longTermKey);
    }
```

`demo/demo05/open/gateway/api/CapabilityGateway.java`（接口缝：学习态 = 进程内实现；生产态 = open-gateway 进程的 HTTP 门面）：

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
}
```

`DefaultCapabilityGateway` 类声明改为实现接口（三个方法补 `@Override`，方法签名与接口逐字一致）：

```java
@Component
public class DefaultCapabilityGateway implements CapabilityGateway {
```

`demo/demo05/open/sdk/internal/OpenSdkProperties.java`（声明式接入配置——**这就是 hr 线"全部的接入代码"的配置面**）：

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
            sla = SlaTier.SILVER;   // 市场默认档：银牌（步骤 6 表）
        }
    }
}
```

**关键点解读**：record 的**紧凑构造器**在字段赋值前运行，是属性类做"缺省归一"的最佳位置——比"消费方各自判 null"收敛（一处归一 vs N 处防御），比 `@PostConstruct` 补丁早（构造完成即合法）。`SlaTier` 枚举直接复用平台契约类型（步骤 2），避免第三份枚举定义漂移；生产态 SDK jar 会自持枚举并用线上协议映射（步骤 5「生产态升级」）。

`demo/demo05/open/sdk/internal/SdkCredentialRefresher.java`——凭证自动续期（15 分钟 TTL 的前 2/3 处主动换新）。**两个可观察出口**（后台组件没有 HTTP 面，结构化日志行就是它的接口——铁律六之一形态②）：首次签发成功打一行 `INFO`、续期成功打一行 `DEBUG`：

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
                .doOnNext(credential -> {
                    current.set(credential);
                    LOG.info("开放凭证已签发 accessorId={} expiresAt={}",
                            props.accessorId(), credential.expiresAt());   // 可观察出口①
                })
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
                .doOnNext(credential -> LOG.debug("开放凭证已续期 expiresAt={}", credential.expiresAt()))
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

**关键点解读（这是本篇最值得吃透的并发设计）**：
- **2/3 节律**：15 分钟 TTL 在第 10 分钟换新——即使一次续期失败，旧凭证还剩 5 分钟寿命够两次重试（10 分钟后再试一次仍剩 0+，下一次就恢复）。续期节奏 = TTL 的 2/3 是凭证轮换的通用安全节律。
- **原子替换、永不空窗**：`AtomicReference.set` 是单次原子写，读侧 `current()` 要么拿到旧值要么拿到新值——不存在"读到一半"或"读到 null"的中间态。反面教材是"先置空再签发"，会把续期失败放大成调用失败。
- **失败静默降级**：续期失败只记日志、沿用旧凭证——SDK 的容错原则是"我的失败不能变成业务的失败"，直到旧凭证真的过期才会让请求失败（且错误信息可读）。
- **构造期 block 的边界**：WebFlux 铁律禁的是**EventLoop 线程**上的 block；Spring 上下文刷新发生在启动主线程，且这里给了 5 秒上限——有边界、有线程保证，才是"允许的 block"，这两个条件缺一不可。

`demo/demo05/open/sdk/OpenSdkAutoConfiguration.java`（本步只装配续期器；门面 Bean 步骤 5 增量。装配原理（`@AutoConfiguration` + imports 注册文件 + 双轨扫描行为）的完整讲解随门面一起放步骤 5——那里才是"引依赖即用"完整链路闭合的地方）：

```java
package demo.demo05.open.sdk;

import demo.demo05.open.gateway.api.CapabilityGateway;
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
 * 接入方应用不扫描本包也能装配成功——「引依赖即用」的机制本质（步骤 5 原理讲解）。
 */
@AutoConfiguration
@EnableConfigurationProperties(OpenSdkProperties.class)
public class OpenSdkAutoConfiguration {

    @Bean
    public SdkCredentialRefresher sdkCredentialRefresher(OpenSdkProperties props,
                                                         CapabilityGateway gateway) {
        return new SdkCredentialRefresher(props, gateway);
    }
}
```

`bootstrap/OpenConfig.java` 增量（hr 登记——**长期密钥轨**的种子；注意 hr 的 API Key 与长期密钥学习态同源演示，生产态两者独立签发）：

```java
        // accessorRegistry() 方法内、partner 登记之后追加：
        String hrKey = System.getenv("DEMO05_HR_ACCESSOR_KEY");
        if (hrKey != null) {
            registry.register(new Accessor("hr", "", "hr",
                    List.of("agent.chat", "order.query", "hr.policy-qa"), ""),
                    hrKey, hrKey);   // 学习态演示：长期密钥与 API Key 同源；生产态两者独立签发
        } else {
            LOG.warn("未配置 DEMO05_HR_ACCESSOR_KEY：hr 接入方未登记（SDK 轨不可用）");
        }
```

`application-demo05.yaml` 追加（v10 增量：open/sdk 声明式接入）：

```yaml
demo05:
  open:
    sdk:
      accessor-id: hr                       # 接入方身份（对应开放网关登记的 accessorId）
      long-term-key: ${DEMO05_HR_ACCESSOR_KEY:}   # 长期密钥（凭证签发用，非调用凭证）；默认空串——未配置时启动不炸，走 fail-safe 告警
      capabilities:                         # 声明使用的能力（对应能力目录 capability id）
        - id: agent.chat
          tier: L1                          # 任务档位（v9，[10-多模型路由与成本深化.md §2]）
        - id: hr.policy-qa
        - id: order.query
      sla: silver                           # 期望 SLA 档（金/银/铜，步骤 6；缺省即 silver）
```

> **学习态与生产态的配置差异**：生产态配置有 `endpoint`（指向 open-gateway 的公网/内网地址），因为 SDK 与网关隔进程；学习态同进程，`CapabilityGateway` 接口缝直连，`endpoint` 无从谈起——这正是"接口缝替换线上协议"后配置面缩小的直接证据。其余字段（身份/密钥/能力声明/SLA）学习态原样保留，演练价值不减。

**✅ 立即验证**（SDK 轨是进程内接口缝、不走 HTTP——本步的观察出口是启动日志；`export DEMO05_HR_ACCESSOR_KEY=hr-ltk-2026` 后重启应用）：

```bash
# 启动日志中出现（成功路径——INFO 行）：
#   开放凭证已签发 accessorId=hr expiresAt=1725513600000
# 且不出现「首次凭证签发失败」。expiresAt 减当前时间 ≈ 900000 毫秒（15 分钟 TTL）
```

对照实验（fail-safe：缺密钥不炸启动）：

```bash
unset DEMO05_HR_ACCESSOR_KEY && mvn spring-boot:run -Dspring-boot.run.profiles=demo05
# 预期：应用照常启动（yaml 默认空串 + 登记跳过 + 签发失败仅 WARN），日志出现两条告警——
#   未配置 DEMO05_HR_ACCESSOR_KEY：hr 接入方未登记（SDK 轨不可用）
#   首次凭证签发失败（10 分钟后自动重试）: 接入方未登记或长期密钥错误
# 演练后重新 export 并重启，恢复成功路径。
```

失败排查：无「开放凭证已签发」且无 WARN → 装配类没被扫到（`OpenSdkAutoConfiguration` 缺 `@AutoConfiguration` 或不在包扫描范围）；签发一直失败但 hr 已登记 → `GATEWAY_CREDENTIAL_SECRET` 未 export（`CredentialVerifier.sign` 初始化失败）或与 v2 网关注册的密钥不一致；`block` 抛超时 → 签发链路卡死（查 `AccessorRegistry` 登记与环境变量）。

---

### 步骤 5：SDK 客户端门面——hr 线一天自助接入

**为什么（原理先行——SDK 凭什么把接入周期从两周压到一天）**：两周去哪了？人肉对接模式下，每一周都耗在"约定"上：端点地址、鉴权方式、请求体字段、事件协议、降级语义……SDK 的做法是**把约定固化成代码**：端点/身份/能力声明收敛为一份配置（`demo05.open.sdk.*`，步骤 4），鉴权与续期收敛为一个后台组件（步骤 4 的续期器），调用收敛为一个门面接口（本步 `OpenAgentClient`）。业务方写的每一行代码都只剩"业务"。门面把三类参数各归其位——**身份**来自配置（accessorId），**凭证**来自续期器（业务方不可见、不可错），**能力集**来自声明（每次对话都带上，网关据此做订阅校验）。业务方函数签名里只有 `(sessionId, userId, message)` 三个业务参数——这就是"SDK 体验"的字面含义。

**先答三问（open/sdk 整体）**：①它是干什么的？——业务线接入中台的"遥控器"：声明式配置 + 凭证自动续期 + 对话门面。②为什么此刻需要？——v9 的痛点是接入靠人肉对接；SDK 把"约定"固化为"代码与配置"，中台团队从对接中解放。③为什么这么写？——三个纪律：门面接口放 `api` 子包（业务方唯一可见面）、实现与属性类放 `internal`（SDK 内部可自由重构）、装配类用 `@AutoConfiguration`（生产态可整体发布为 jar）。

**自动装配**是压垮最后一公里的一环：业务方连"创建客户端 Bean"都不用写——引依赖即得门面。这件事在 Spring Boot 里的标准机制是**自动配置类 + 注册文件**：

- **自动配置类**：一个标注 `@AutoConfiguration` 的配置类，用 `@Bean` 方法把门面、续期器、属性类装配成 Bean。它等价于普通 `@Configuration`，只是语义上声明"我是给别的工程用的装配件"。
- **注册文件**：真正的魔法在 `META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports`——一行一个自动配置类的全限定名。Boot 启动时由 `ImportCandidates.load` 读取这个文件加载装配（这是 Boot 2.7+ 的机制；Boot 2.6 及以前走 `spring.factories` 文件，Boot 3 起该旧机制对自动配置已失效——所以今天只写 imports 文件）。**接入方应用根本不扫描 SDK 的包**，装配照样发生：这就是"引依赖即用"的机制本质。
- **两轨互斥的扫描行为**（Boot 4.1.0 字节码实证）：`AutoConfigurationExcludeFilter` 只排除"是 `@Configuration` **且**已登记进 imports 文件"的类。学习态下 `OpenSdkAutoConfiguration` 在本工程包内、**未登记** imports 文件 → 组件扫描正常发现它（`match()` 返回 false 的分支）；生产态登记后 → 接入方组件扫描自动跳过它（防重复装配）。

`demo/demo05/open/sdk/api/OpenAgentClient.java`——业务方唯一可见面：

```java
package demo.demo05.open.sdk.api;

import java.util.List;

import demo.demo05.platform.chat.api.AgentEvent;
import demo.demo05.toolhub.registry.api.CapabilityCard;

import org.springframework.http.codec.ServerSentEvent;

import reactor.core.publisher.Flux;

/** 中台能力门面：业务方只 import 本包（生产态 = agent-sdk jar 的对外契约）。 */
public interface OpenAgentClient {

    /** 对话：命名空间/凭证/降级标记全部由 SDK 处理，业务方只见对话流。 */
    Flux<ServerSentEvent<AgentEvent>> chat(
            String sessionId, String userId, String message);

    /** 能力目录（市场自助：搜得到、看得到 SLA 与价格）。 */
    List<CapabilityCard> catalog();
}
```

`demo/demo05/open/sdk/internal/DefaultOpenAgentClient.java`：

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

**关键点解读**：**启动自检放在装配里而不是第一次调用时**——声明了一个目录里不存在的能力（拼错 id、能力已下线）属于配置错误，必须在启动时爆炸（fail-fast），而不是等到线上第一个请求 404——SDK 产品化的基本功。

`OpenSdkAutoConfiguration` 增量（新增门面 Bean；import 补 `OpenAgentClient/DefaultOpenAgentClient`）：

```java
    @Bean
    public OpenAgentClient openAgentClient(OpenSdkProperties props,
                                           SdkCredentialRefresher refresher,
                                           CapabilityGateway gateway) {
        DefaultOpenAgentClient client = new DefaultOpenAgentClient(props, refresher, gateway);
        client.validateOnboarding();   // 启动自检：声明能力必须全部在目录——fail-fast，配置错误不放过夜
        return client;
    }
```

**关键点解读**：装配顺序由 Bean 方法参数决定——`sdkCredentialRefresher` 先创建（构造期完成首次凭证签发），`openAgentClient` 后创建并做目录校验。

`demo/demo05/business/hr/api/HrAssistantController.java`——示意接入方（5 条新线的第一个：**只依赖 `open.sdk.api`，与 platform 零依赖**——"自助接入"的代码证据）：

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

**接入时序**（hr 线视角的"一天"——此刻 SDK 栈完整，回看全景）：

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

**生产态升级（agent-sdk 独立 jar + SPI 自动装配完整原理）**：
- **发布形态**：`open/sdk` 包整体搬入独立工程 `agent-sdk`，`mvn deploy` 到集团仓库；接入方 pom 引依赖即得门面（学习态不造 jar，无需此步）：

```xml
<dependency>
    <groupId>demo</groupId>
    <artifactId>agent-sdk</artifactId>
    <version>1.0.0</version>
</dependency>
```

- **装配登记**：在 jar 内放 `META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports`，内容一行：`demo.sdk.OpenAgentAutoConfiguration`（Boot 2.7+ 机制；`spring.factories` 是 2.6 及以前的旧通道，Boot 3 起对自动配置失效，新 SDK 一律写 imports 文件）。登记后 `AutoConfigurationExcludeFilter` 会在接入方的组件扫描里跳过它，装配由 Boot 的 `ImportCandidates.load` 统一驱动——**一份代码，两种扫描行为**，这正是 `@AutoConfiguration` 与普通 `@Configuration` 的全部区别。
- **线上协议转译**：生产态 SDK 与网关隔进程，`CapabilityGateway` 的实现换成 WebClient，事件流从进程内 `ServerSentEvent<AgentEvent>` 对象变为 SSE 文本协议。转译映射（保留知识，为写真实 SDK 时对照）：

> | 网关线上事件 | SDK 转译 | 业务方可见 |
> |---------|---------|-----------|
> | `data: {"delta":"..."}` | `ServerSentEvent<String>` 直接透传 | `Flux<ServerSentEvent<String>>` 逐条增量 |
> | `event: degraded` + 头 `X-Agent-Degraded: tier\|budget` | 事件元数据带降级标记（`comment/event`——SSE 单事件无响应头，标记走元数据） | 业务方从事件元数据读取降级原因 |
> | `event: recoverable-error` + `data: {"partialLength":N}` | 可恢复错误事件家族 | 提示用户"重试"而非重头再来（v8 ADR-026 语义） |
> | `event: error` + `data: {"message":...}` | 终态错误事件 | 展示错误 |

> 学习态无需转译：`AgentEvent` 是强类型对象，降级/错误语义在类型系统内（`Flux<ServerSentEvent<AgentEvent>>` 原样透传）；上表的价值在写真实 jar SDK 时——**线上协议是字符串世界，转译层是 SDK 的防腐层**。

**✅ 立即验证**（`export DEMO05_HR_ACCESSOR_KEY=hr-ltk-2026` 已就位、应用重启后）：

```bash
# ① SDK 栈首条对话（hr 线的全部接入代码就是一份 yaml + 一个薄壳）
curl -N -X POST "http://localhost:8081/hr/chat" \
  -H "Content-Type: application/json" \
  -d '{"sessionId":"s-hr-1","userId":"emp-42","message":"查一下员工差旅政策"}'
# 预期：SSE 流（多帧增量 + Done 结束），hr.policy-qa / agent.chat 能力被使用

# ② SDK 门面的目录（业务方视角同一货架）
curl -s "http://localhost:8081/hr/catalog" \
  | python3 -c "import json,sys; print([c['capabilityId'] for c in json.load(sys.stdin)])"
# 预期输出：['agent.chat', 'order.query', 'ticket.create', 'doc.search', 'hr.policy-qa', 'sql.query', 'schema.describe']

# ③ 启动日志应出现：能力目录校验通过：[agent.chat, hr.policy-qa, order.query]
```

fail-fast 实验（配置错误不放过夜）：

```bash
# 把 yaml 里 capability id 故意改成 hr.policy 再重启
# 预期：启动失败，错误信息「声明的能力不在能力目录: [hr.policy]」
```

缺凭证实验（可读错误，不裸栈）：

```bash
unset DEMO05_HR_ACCESSOR_KEY && mvn spring-boot:run -Dspring-boot.run.profiles=demo05
# 应用启动成功（fail-safe），探针 /hr/chat 失败，但日志/错误体可读到
# 「尚无有效开放凭证（签发失败待重试）——检查接入方登记与长期密钥配置」——指向排查方向，而非模糊 500
# 演练后重新 export 并重启。
```

失败排查：③目录校验失败 → 声明的能力 id 不在步骤 2 目录种子（命名不一致或未上架）；①报"尚无有效开放凭证" → 续期器构造期 block 抛超时（签发链路卡死，查 `AccessorRegistry` 登记与环境变量）；会话无记忆 → 会话键没带接入方前缀（步骤 3 `chatFor` 第④步）。

---

### 步骤 6：SLA 分级与市场治理面（SLA 参数 / 压力开关 / 密钥吊销）

**为什么（原理先行——SLA 是"映射"不是"隔离"）**：市场承诺了 SLA，就要回答"金/银/铜差别在哪"。ADR-032 的答案是：**SLA 翻译成三组既有机制的参数**——队列优先级（v2 网关排队）、降级顺序（v9 降档链的插入点）、预算保护（v6 配额的守卫参数）——**用治理参数实现分级，而不是用物理资源实现隔离**。金牌的 99.95% 承诺**不要求**专属集群：中台的故障大头在供应商与模型层（v8/v9 的教训），物理隔离的集群救不了供应商级故障，却让成本翻倍、金铜峰谷互补的利用率红利消失。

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

`demo/demo05/controlplane/policy/service/SlaPolicyService.java`（SLA 分级的全部运行时逻辑——三个纯函数 + 一个开关）：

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

    /** 容量压力开关：单写多读的 volatile 最简正确形态（治理面写入；生产态 = 订阅 v5 观测指标自动翻转）。 */
    private volatile boolean capacityPressure = false;

    public void setCapacityPressure(boolean on) {
        this.capacityPressure = on;
    }

    public boolean capacityPressure() {
        return capacityPressure;
    }

    private boolean underCapacityPressure() {
        return capacityPressure;
    }
}
```

**关键点解读**：三个方法都是**纯函数 + 一个开关**：可注入、可被 12 篇的容量预算门直接复用；`capacityPressure` 用 `volatile` 裸开关——单写多读的最简正确形态，生产态它是一个订阅了观测指标的压力探测器，接口不变。

`Accessor` 增量演化（本步新增 `sla` 字段——接入方定档是市场登记的一部分；SLA 枚举步骤 2 已就位，此刻才有消费场景）：

```java
public record Accessor(
        String accessorId,
        String partner,
        SlaTier sla,                        // 步骤 6 新增：SLA 档（本表三档）
        String mappedLine,
        List<String> allowedCapabilities,
        String longTermKeyHash
) {
    public static final String CONTEXT_KEY = "open.accessor";
}
```

（import 补 `demo.demo05.controlplane.policy.api.SlaTier`；`OpenConfig` 两处 `register(...)` 的构造各补一个 `SlaTier.SILVER` 实参——本篇演练接入方默认银牌档。）

`demo/demo05/controlplane/policy/api/MarketPolicyController.java`（市场治理面：SLA 参数巡检、压力开关、密钥吊销——三个"内部状态看不到"的能力在此获得接口可观察出口；学习态内网直达、不走 `/open/**` Key——与 [03-ControlPlane建设.md] `PolicyAdminController` 同一治理路由前缀；生产态 = policy-service 治理 API）：

```java
package demo.demo05.controlplane.policy.api;

import java.util.Map;

import demo.demo05.controlplane.policy.service.SlaPolicyService;
import demo.demo05.open.gateway.internal.AccessorRegistry;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 市场治理面：SLA 三档参数巡检 / 容量压力开关 / API Key 单点吊销（学习态内网直达）。 */
@RestController
@RequestMapping("/controlplane/policy")
public class MarketPolicyController {

    private final SlaPolicyService slaPolicy;
    private final AccessorRegistry accessors;

    public MarketPolicyController(SlaPolicyService slaPolicy, AccessorRegistry accessors) {
        this.slaPolicy = slaPolicy;
        this.accessors = accessors;
    }

    /** 三档参数巡检（运维核对 / 接入方自助查询"我买的档位享什么"）。 */
    @GetMapping("/sla")
    public Map<String, Object> sla(@RequestParam SlaTier tier, @RequestParam String ns) {
        return Map.of(
                "tier", tier,
                "queuePriority", slaPolicy.queuePriority(ns, tier),
                "shouldDegradeTier", slaPolicy.shouldDegradeTier(ns, tier),
                "quotaGuards", slaPolicy.quotaGuards(ns, tier),
                "capacityPressure", slaPolicy.capacityPressure());
    }

    /** 容量压力开关（生产态：订阅 v5 观测指标自动翻转——12 篇容量模型的数据源）。 */
    @PostMapping("/sla/pressure/{onOff}")
    public Map<String, Boolean> pressure(@PathVariable String onOff) {
        slaPolicy.setCapacityPressure("on".equals(onOff));
        return Map.of("capacityPressure", slaPolicy.capacityPressure());
    }

    /** API Key 单点吊销：哈希表摘除即生效（学习态演练后重启应用即恢复种子登记）。 */
    @PostMapping("/accessors/{accessorId}/revoke-key")
    public Map<String, String> revoke(@PathVariable String accessorId,
                                      @RequestBody RevokeRequest req) {
        accessors.revokeApiKey(req.apiKey());
        return Map.of("revoked", accessorId);
    }

    public record RevokeRequest(String apiKey) {}
}
```

`AccessorRegistry` 增量（本步新增最后一个方法——登记表随轨道长全：API Key 轨（步骤 1）→ 凭证回查（步骤 3）→ 长期密钥轨（步骤 4）→ 治理吊销（本步））：

```java
    /** 吊销 API Key：哈希表摘除，下一次请求即 401（<1min 生效，验收口径）。 */
    public void revokeApiKey(String apiKey) {
        accessorIdByApiKeyHash.remove(sha256(apiKey));
    }
```

**✅ 立即验证**（应用带新 Bean 重启后）：

```bash
# ① 巡检三档参数（金/银/铜各一次——注意 GOLD 与 BRONZE 的差异位）
curl -s "http://localhost:8081/controlplane/policy/sla?tier=GOLD&ns=cs"
# 预期输出：{"tier":"GOLD","queuePriority":100,"shouldDegradeTier":false,"quotaGuards":{"protected":"true"},"capacityPressure":false}
curl -s "http://localhost:8081/controlplane/policy/sla?tier=SILVER&ns=cs"
# 预期输出：{"tier":"SILVER","queuePriority":50,"shouldDegradeTier":false,"quotaGuards":{},"capacityPressure":false}
curl -s "http://localhost:8081/controlplane/policy/sla?tier=BRONZE&ns=cs"
# 预期输出：{"tier":"BRONZE","queuePriority":10,"shouldDegradeTier":false,"quotaGuards":{},"capacityPressure":false}

# ② 注入容量压力 → 铜牌先降档，金牌纹丝不动（SLA 分级的核心断言）
curl -s -X POST "http://localhost:8081/controlplane/policy/sla/pressure/on"
# 预期输出：{"capacityPressure":true}
curl -s "http://localhost:8081/controlplane/policy/sla?tier=BRONZE&ns=cs" | python3 -c "import json,sys; d=json.load(sys.stdin); print(d['queuePriority'], d['shouldDegradeTier'])"
# 预期输出：-10 True（铜牌降为负优先级、进入降档链）
curl -s "http://localhost:8081/controlplane/policy/sla?tier=GOLD&ns=cs" | python3 -c "import json,sys; d=json.load(sys.stdin); print(d['queuePriority'], d['shouldDegradeTier'], d['quotaGuards'])"
# 预期输出：100 False {'protected': 'true'}（金牌零降档 + 预算保护）

# ③ 解除压力
curl -s -X POST "http://localhost:8081/controlplane/policy/sla/pressure/off"
# 预期输出：{"capacityPressure":false}

# ④ API Key 单点吊销演练（泄露响应）
curl -s -X POST "http://localhost:8081/controlplane/policy/accessors/partner-x/revoke-key" \
  -H "Content-Type: application/json" -d "{\"apiKey\":\"${DEMO05_PARTNER_API_KEY}\"}"
# 预期输出：{"revoked":"partner-x"}
curl -s -o /dev/null -w "%{http_code}\n" "http://localhost:8081/open/catalog" -H "X-Api-Key: ${DEMO05_PARTNER_API_KEY}"
# 预期输出：401（哈希表摘除即生效——远快于"1 分钟内"的验收口径）
# 演练后重启应用即恢复种子登记（bootstrap 种子重新注册）。
```

失败排查：②金/银档也翻转 → `shouldDegradeTier`/`queuePriority` 的 switch 分支写反（金牌分支不得读压力开关）；④吊销后仍 200 → 摘除未生效或存在未失效缓存（学习态直查登记表无缓存，生产态注意密钥表的本地缓存 TTL）；吊销 Key 却想同时封 SDK 轨 → 双钥匙语义如此：`revokeApiKey` 只摘 API Key 哈希表，长期密钥轨的吊销是登记表整行摘除（生产态由 policy-service 密钥表下发生效）——两把钥匙、两条吊销路径。

---

### 步骤 7：计费计量与评分闭环（市场运营的双引擎）

**为什么（原理先行——计费为什么是"视图"而不是"系统"，ADR-034）**：计量（每次调用记了多少 Token、哪个 ns、哪条能力）在 v2/v6 已经逐笔落账；计费只是**计量 × 价格线的一次聚合投影**。另建计费系统 = 第二套口径，月末对账必然对不上（v6 三方对账纪律的直接推论）。价格线维护在能力卡上（`CapabilityCard.pricing`，步骤 2 已上架），价格调整 = 改卡片元数据，不碰计量链路。

| 运营能力 | 数据来源（复用） | 产出 |
|---------|----------------|------|
| 计费 | v2/v6 的 `gen_ai.client.token.usage` 按 ns×能力聚合 × 能力卡价格线（学习态：`curl /actuator/metrics/...` 取数，[05-全链路可观测.md §3.5]；生产态：Prometheus 聚合月度批处理） | 月度内部转账单（业务线预算 ↔ 中台收入） |
| 配额 | v6 `QuotaService`（学习态进程内原子扣减；生产态 Redis Lua，见 [06-业务线隔离与资源治理.md §3.2 生产态升级]）按 SLA 档分级：金牌预扣保护、铜牌共享池 | 超限行为：金牌告警+人工、铜牌自动降档（v9） |
| 评分 | v5 观测（错误率/P99）+ 调用方点赞点踩反馈（`feedback` 透传链，本步打通） | 能力健康分 → 反哺 `HealthStatus`（v4 的 deprecating 决策有了数据依据） |

**评分闭环的意义**：v4 下线一个工具靠"人工拍板 + 7 天宽限"；有了评分，连续 30 天满意度 < 3.0 且调用量衰减 > 50% 的能力自动进入 `DEPRECATING` 候选清单——**市场淘汰机制替代委员会评审**。学习态下这条规则演练为：用调用方点踩接口压低满意度 + 观察 `refreshStats` 注入的劣化统计（errorRate/trend30d 维度生产态由观测聚合供给）；生产态由定时任务按观测数据自动判定（判定函数与学习态同一份）。

本步把评分链路从头到尾接通（四处增量演化——每处都是既有类加一个方法）：

`CapabilityDirectory` 接口增量（评分回写进接口——消费者是网关执行体）：

```java
    /** 评价回写（feedback 透传）：点赞/点踩滚动进健康分，返回更新后的卡片。 */
    CapabilityCard recordFeedback(String capabilityId, boolean upvote);
```

`InMemoryCapabilityDirectory` 增量（评分滚动均值——本篇目录里唯一新增的有状态物；`toCard` 中的 `DEFAULT_SATISFACTION` 一行改为 `satisfaction.getOrDefault(capabilityId, DEFAULT_SATISFACTION)`）：

```java
    // 新增字段（stats 之后）：
    private final Map<String, Double> satisfaction = new ConcurrentHashMap<>();
    private static final double FEEDBACK_ALPHA = 0.1;   // 指数滑动：新评分权重 0.1

    @Override
    public CapabilityCard recordFeedback(String capabilityId, boolean upvote) {
        satisfaction.merge(capabilityId, upvote ? 5.0 : 1.0,
                (oldValue, fresh) -> oldValue * (1 - FEEDBACK_ALPHA) + fresh * FEEDBACK_ALPHA);
        return card(capabilityId).orElseThrow(
                () -> new IllegalArgumentException("能力不在目录: " + capabilityId));
    }
```

**关键点解读**：`merge` + 指数滑动（新评分权重 0.1）让评分对近期反馈更敏感又不会被单条评价打穿——4.2 分的卡片一次点踩只跌到约 3.88，连续点踩才逼近 1.0。满意度维度是本类唯一计算的分数；errorRate/trend30d 仍是观测输入（步骤 2 的纪律不变）。

`CapabilityGateway` 接口增量（评分透传进接口缝）：

```java
    /** 能力评价透传（评分闭环）。 */
    Mono<Void> feedback(String capabilityId, boolean upvote);
```

`DefaultCapabilityGateway` 增量（import 补 `reactor.core.publisher.Mono`）：

```java
    @Override
    public Mono<Void> feedback(String capabilityId, boolean upvote) {
        return Mono.fromRunnable(() -> directory.recordFeedback(capabilityId, upvote));
    }
```

`OpenAgentClient` 接口与 `DefaultOpenAgentClient` 增量（SDK 门面补齐第三个方法——业务方点赞点踩的入口；接口加 `Mono<Void> feedback(String capabilityId, boolean upvote);`，实现一行透传，import 各自补 `reactor.core.publisher.Mono`）：

```java
    // OpenAgentClient 接口新增：
    /** 能力评价（点赞/点踩透传——市场评分闭环的数据源之一）。 */
    Mono<Void> feedback(String capabilityId, boolean upvote);

    // DefaultOpenAgentClient 新增：
    @Override
    public Mono<Void> feedback(String capabilityId, boolean upvote) {
        return gateway.feedback(capabilityId, upvote);
    }
```

两个 HTTP 出口（评分本就是"调用方"的反馈——两轨都该能打分）：

`OpenGatewayController` 增量（import 补 `PostMapping/RequestBody`、`reactor.core.publisher.Mono`）：

```java
    @PostMapping("/open/v1/feedback")
    public Mono<Void> feedback(@RequestBody FeedbackRequest req) {
        return gateway.feedback(req.capabilityId(), req.upvote());
    }

    public record FeedbackRequest(String capabilityId, boolean upvote) {}
```

`HrAssistantController` 增量（import 补 `PostMapping/RequestBody`、`reactor.core.publisher.Mono`）：

```java
    @PostMapping("/feedback")
    public Mono<Void> feedback(@RequestBody FeedbackRequest req) {
        return openAgent.feedback(req.capabilityId(), req.upvote());
    }

    public record FeedbackRequest(String capabilityId, boolean upvote) {}
```

**能力生命周期**（市场视角——评分是生命周期的判决输入）：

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

> 「市场机制只是"有人来用"的一半：Golden Path、采纳度量与平台团队运营模式 → [附录 07-架构决策方法论/01-平台工程与组织采纳 §2-§4]」

**✅ 立即验证**（评分闭环 + 计费对账，两条 curl 链）：

```bash
# ① 评分闭环：hr 轨对 hr.policy-qa 点踩 → 目录健康分滑落
curl -s -X POST "http://localhost:8081/hr/feedback" \
  -H "Content-Type: application/json" \
  -d '{"capabilityId":"hr.policy-qa","upvote":false}' -o /dev/null -w "%{http_code}\n"
# 预期输出：200
curl -s "http://localhost:8081/open/catalog" -H "X-Api-Key: ${DEMO05_PARTNER_API_KEY}" \
  | python3 -c "import json,sys; card=[c for c in json.load(sys.stdin) if c['capabilityId']=='hr.policy-qa'][0]; print(card['score']['satisfaction'])"
# 预期输出：3.8800000000000003（4.2×0.9 + 1.0×0.1 ≈ 3.88——指数滑动生效）

# ② HTTP 轨也能打分（partner 对 agent.chat 点赞）
curl -s -X POST "http://localhost:8081/open/v1/feedback" \
  -H "X-Api-Key: ${DEMO05_PARTNER_API_KEY}" -H "Content-Type: application/json" \
  -d '{"capabilityId":"agent.chat","upvote":true}' -o /dev/null -w "%{http_code}\n"
# 预期输出：200
# agent.chat 满意度：4.2×0.9 + 5.0×0.1 = 4.28

# ③ 计费对账（ADR-034：计量 × 价格线的聚合投影——先产生一笔真实用量，再看账本）
curl -s -N -X POST "http://localhost:8081/hr/chat" -H "Content-Type: application/json" \
  -d '{"sessionId":"s-bill","userId":"emp-42","message":"用一句话说明销售额口径"}' > /dev/null
curl -s "http://localhost:8081/actuator/metrics/gen_ai.client.token.usage?tag=business_line:hr"
# 预期输出（节选）：{"name":"gen_ai.client.token.usage",...,"measurements":[{"statistic":"COUNT","value":2.0},{"statistic":"TOTAL","value":N},...],"availableTags":[...]}
# COUNT/TOTAL 出现增量 = hr 线（mappedLine=hr）的开放调用已按线落账——月度转账单 = 该计数 × agent.chat 价格线（千次调用 8.0）
```

失败排查：①satisfaction 仍 4.2 → `recordFeedback` 没接到（透传链四处增量漏一处：接口→目录实现→网关→门面，逐段 curl 定位）；点踩报 500「能力不在目录」→ capabilityId 与步骤 2 种子不一致（逐字核对）；③metrics 无 business_line:hr 标签 → hr 会话的 `ChatCommand.businessLine` 不是 `mappedLine`（回查步骤 3 `chatFor` 第④步——计量 tag 取自 ChatCommand 第一参数）；对账差异大 → 价格线或档位映射错（回查步骤 2 种子与 [05-全链路可观测.md §3.5] 指标口径）。

---

## 4. 全篇回归验证（v10 端到端）

> 分主题验证已内联到各步骤（鉴权→步骤 1/3、目录→步骤 2、凭证→步骤 4、SDK→步骤 5、SLA/吊销→步骤 6、计费/评分→步骤 7）。本节只做市场运营级回归。

| # | 操作 | 预期（PASS 判据） |
|---|------|------------------|
| 1 | 计费对账（月度演练） | `/actuator/metrics/gen_ai.client.token.usage` 按 business_line 聚合 × 能力卡价格线逐笔核对（学习态脚本形态：对每条线 curl 取数 × 步骤 2 种子价格线），差异 < 0.5%（与 v6 三方对账同一口径纪律） |
| 2 | hr 线试点全流程计时 | 申请到首条对话 ≤ 1 个工作日（本机演练：写 yaml 配置 + 重启 + `/hr/chat` 打通，对照原两周人肉对接） |
| 3 | 目录巡检 | `GET /open/catalog` 全部能力 100% 有能力卡（文档/SLA/价格/评分四要素非空——步骤 2 的 python 巡检命令复用，输出 `7 True`） |
| 4 | 评分闭环演练 | 对 `hr.policy-qa` 连续 `POST /hr/feedback` 点踩（约 8 次后满意度跌破 3.0：4.2→3.88→3.59→…）→ 结合 `refreshStats` 注入的劣化统计（trend30d 为负）满足 DEPRECATING 候选判定条件（步骤 7 生命周期图 `ga → deprecating` 迁移；判定函数生产态由定时任务按观测数据驱动，与学习态同一份） |

**失败排查**：对账差异大 → 价格线或档位映射错（回查步骤 7 计费视图与步骤 2 目录种子）；接入超时 → 目录校验/凭证签发链路卡点定位（步骤 4/5 的日志与 fail-fast 实验）；巡检缺卡 → 步骤 2 `listable` 判定（工具未注册）。

**人工核对清单**（依赖规则等纯静态纪律——验收前过一遍，违反任意一条即回改；学习态不引入 ArchUnit，那属于构建期单测，不属于接口验证）：

- [ ] `business/hr` 只 import `open.sdk.api` / `platform.chat.api` / `toolhub.registry.api` 三个 api 面（"自助接入"的依赖证据，与 01 篇步骤 9 依赖核对清单口径一致）
- [ ] `business/*` 内没有任何类 import 另一个 `business/*` 的类
- [ ] `open/gateway` 只依赖既有包的 api 层与 `gateway.security`，`open/sdk` 只被接入方依赖——依赖方向无环

## 5. 验收对照

| 验收项 | 目标 | 实测口径 |
|--------|------|---------|
| 自助接入 | 新业务线从申请到首条对话 ≤ 1 个工作日 | hr 线试点实测（§4 步骤 2；原两周） |
| 能力目录 | 全部能力 100% 有能力卡（文档/SLA/价格/评分） | 目录巡检（步骤 2 + §4 步骤 3） |
| SLA 分级可验证 | 容量压力注入下金牌零降级、铜牌先降 | 步骤 6 curl ②（-10/True vs 100/False/protected） |
| 开放鉴权 | API Key 泄露可单点吊销（哈希表摘除 < 1min 生效） | 吊销演练（步骤 6 curl ④——实测即时生效） |
| 内部头防伪造 | 外部伪造 X-Agent-Ns 100% 被剥除 | 步骤 1 验证④ + 步骤 3 探针③ |
| 订阅边界 | 未订阅能力 100% 被 403 拒绝 | 步骤 3 探针④ |
| 计费对账 | 转账单与计量聚合差异 < 0.5% | 月度批处理对账（§4 步骤 1） |
| 评分闭环 | 淘汰候选清单月更；deprecating 决策引用评分数据 | 步骤 7 点踩滑落演练 + §4 步骤 4（市场看板为生产态） |

### 5.1 本节核对（验收对照）

- 每项验收的"实测口径"均可由本篇步骤或 §4 回归直接执行（自助接入→步骤 5、SLA→步骤 6、鉴权/防伪造/订阅→步骤 1/3、对账/评分→步骤 7/§4），无仅有目标无口径的条目。

## 6. 本迭代的 ADR

| # | 决策 | 理由 |
|---|------|------|
| ADR-031 | 能力市场复用 registry（不另建市场服务） | 目录的本质就是注册中心的消费者视图；两个"真相源"必然漂移。**学习态备注**：复用不是数据同步，是判定权移交——`InMemoryCapabilityDirectory.listable()` 直接查 `ToolCatalogService`（步骤 2） |
| ADR-032 | SLA 用资源映射（优先级/降级顺序/预算保护）不用物理隔离 | 金铜同池提高利用率；隔离集群成本翻倍且金牌也救不了供应商级故障。**落点**：`SlaPolicyService` 三组参数 + 治理面巡检（步骤 6） |
| ADR-033 | 开放鉴权 API Key（手写 WebFilter）先行、OAuth 二期 | 内部主场景 Key 够用；OAuth 引入 spring-security 全套过滤器链，等外部接入量证明必要性再付复杂度。**学习态备注**：SDK 轨短期凭证直接复用 v2 `CredentialVerifier` 签名链（步骤 4 同进程 Bean 注入）；OAuth 依赖本地仓库未下载，按铁律 0 只给概念骨架（步骤 3） |
| ADR-034 | 计费复用 v2/v6 计量口径，只加价格线 | 计费是计量的视图变换；另建计费系统 = 两套口径必然对不上账。**学习态备注**：计量源 = Actuator 指标端点（[05-全链路可观测.md §3.5]），生产态换 Prometheus 聚合，口径不变（步骤 7） |

### 6.1 本节核对（ADR）

- 四条 ADR 可回指落点：ADR-031→步骤 2 目录复用、ADR-032→步骤 6 SLA 映射、ADR-033→步骤 1/3/4 双轨取舍（OAuth 二期已按铁律 0 标注未实证依赖）、ADR-034→步骤 7 计费视图。
- 学习态备注与 [00-需求分析与架构设计 §3.1] 的映射规则口径一致：决策内核不因学习态降级而改变。

## 7. v10 的痛点（驱动下一迭代）

市场开放后接入方数量翻倍，两件事同时暴露：① v8 的容灾演练是**季度手工剧本**，接入方越多"演练覆盖不过来"，且监管要求常态化证据链；② 新接入方没有容量意识，营销线一次活动把共享容量打满，银牌全线受影响——**扩容靠拍脑袋，且扩容不看预算**（步骤 6 的 `capacityPressure` 开关此刻还靠人工翻转，12 篇给它真实数据源与容量模型）。→ [12-混沌工程与容量治理.md](12-混沌工程与容量治理.md)

### 7.1 本节核对（v10 痛点衔接）

- 痛点与本篇一致：v10 只解决"商品化接入"（鉴权/目录/SLA/计费），演练仍是 v8 的季度手工剧本、扩容无容量模型；常态化演练与容量治理由 12 篇承接，SLA 的容量压力开关（步骤 6 `capacityPressure`）将由 12 篇的容量模型供给真实数据源。
