# 26. MCP 外接与工具准入治理：外部系统接不动，工具越加越乱

> **定位**：本篇 = **迭代 26**（30 个迭代中的第 26 篇）。**动手件**：MCP server 双进程(8093) + ToolGate 三重交集。
> **过关判据**：双清单对照；勾白名单外 403；下线工具变更事件；server kill 主工程自愈。
> **导航**：[00 篇](00-学习路线卡与开工准备.md)（路线/环境/键域账本/包结构/症状台账）｜上一篇：[25-灰度发布与安全护栏](25-灰度发布与安全护栏.md)｜下一篇：[27-治理合规与审计](27-治理合规与审计.md)
> **术语**：「N 篇」= 本文件夹第 N 个文件；「N 篇 §N.M」= 该篇第 N.M 节；「手册」= 31 篇总称。


迭代 25 收尾立案的两个症状现在开工。症状一：**外部系统接不动**——查订单、退款全是自己写的 `@Tool`，ERP、物流、第三方客服工具每接一家就要为它写一遍胶水；症状二：**工具越加越乱**——模型看得见全部工具，谁都能调、没有准入、没有审计，接得越多攻击面越大。一句话定位：**外部能力走标准协议进平台（MCP 双进程：独立 server 工程 + 主工程客户端接入），模型的工具可见面第一次成为被治理的对象（双清单收缩 + 每请求三重交集准入 + 变更事件感知）**——[教程 05-SpringAI核心机制/10-MCP协议] × [教程 05-SpringAI核心机制/11-MCP服务端开发与治理] × [教程 11-企业级架构主干/17-防腐层与工具集成] × [教程 15-架构师进阶/08-检索权限与文档级裁剪]（衔接：检索的权限裁剪思想在工具面的同构复用）。

**迭代四问**：

| 新增了什么需求 | 上一版的痛点 |
|---|---|
| ① **MCP server 小工程**：两个客服工具（订单详情/退款政策）上标准插座（Streamable HTTP 单端点 /mcp），transport 层 Bearer 鉴权逐请求做，动态上/下线工具并广播变更；② **主工程客户端接入**：`initialized: false` 启动成功首调自动补握手（server 晚上线不炸）、`McpToolFilter` 白名单收缩模型可见面、鉴权头逐请求注入；③ **每请求准入门**：白名单 ∩ 用户勾选 ∩ 实时清单三重交集，空交集两语义（没传=纯聊、传了全拒=显式 403），`requested/allowed/denied` 审计行 | ① 外部系统直连耦合：每接一家写一遍胶水，接口变了双端一起改（无防腐层）；② 工具全量暴露模型：模型可见面=Server 暴露面，没有裁剪层；③ 无准入无审计：谁在什么时候调了什么工具，平台答不出来 |

| 影响了哪些模块 | 架构如何演进 |
|---|---|
| 新建独立进程 `test/test15/mcpserver/`（McpServerApplication + config 2 + tools 1 + admin 1，端口 8093）；主工程 `toolhub/` +3 类（McpAccessConfig/ToolGateService/McpBridgeController，按 00 篇 §0.4 地图落位）；主工程 yaml 删 MCP exclude 三行、加 client 角色段 | 平台从"单进程 + 进程内工具"升级为"**双进程 + 协议外接**"：工具执行第一次跨进程（JSON-RPC over Streamable HTTP），控制面第一次长到进程外（server 端治理四件套）——这是"多微服务"真分身的第一步，防腐原则不变：**消费方定义接口，跨包/跨进程只走 HTTP**（迭代 6 立的规矩） |

三个术语先立白话：**MCP**（Model Context Protocol——模型连外部工具的标准插座，谁实现协议谁就能被接入）；**模型可见面**（模型真正"看得见"的工具清单——Server 的暴露面经客户端过滤后的子集，"看不见就调不到"是准入的第一道物理防线）；**三重交集**（白名单 ∩ 用户勾选 ∩ 请求时实时清单——每一重都在收缩模型本次请求能看到的工具集合）。

## 26.1 全景时序图

```mermaid
sequenceDiagram
    autonumber
    participant U as 你(curl)
    participant B as McpBridgeController<br/>(主工程 8082·client 角色)
    participant T as ToolGateService<br/>(三重交集准入门)
    participant S as MCP server<br/>(8093·/mcp+admin)
    participant M as ChatClient(原型 Builder)

    U->>B: GET /test15/mcp/tools
    B->>S: McpSyncClient.listTools()(initialized=false 首调自动补握手)
    S-->>B: 协议层清单 2 个(order_query_detail/refund_policy_query)
    B-->>U: 协议层 2 个 | 模型可见面 1 个(McpToolFilter 白名单收缩)
    U->>B: GET /test15/mcp/gated-chat?tools=refund_policy_query
    B->>T: resolve(勾选)
    alt 白名单外(refund_policy_query 不在准入清单)
        T-->>U: 显式 403(传了但全被拒≠纯聊——静默会让人误以为工具生效)
    else 勾选 order_query_detail(交集非空)
        T->>S: listTools() 第三重实时清单(不信客户端快照)
        T->>M: builder.build().prompt().toolCallbacks(交集).user(question)
        M->>S: tools/call(JSON-RPC·Mcp-Session-Id·Bearer 逐请求)
        S-->>M: 工具结果(isError=false)
        M-->>U: 回答(形态档)+【工具门】审计行 requested/allowed/denied
    end
    U->>S: POST admin/tools/order_query_track(动态上线)
    S->>S: addTool + notifyToolsListChanged
    S-->>B: tools/list_changed 通知 → McpToolsChangedEvent
    B->>B: @EventListener 审计行(前置=至少一次协议调用已发生)
    U->>B: GET /test15/mcp/tools → 3:2(协议层 3/可见面 2)
```

图上说三件事：**双清单是治理的第一面镜子**——协议层清单是 server 的真实暴露面（`McpToolFilter` 管不到），模型可见清单是白名单过滤后的子集，两份清单一起看才知道"裁剪掉了什么"；**准入门在请求级**——不是启动时一次性挂载，而是每个对话请求现场算三重交集、只为交集里的工具构造回调（"模型本次只见交集"）；**变更事件是活的清单**——server 端 `addTool/removeTool` 广播 `tools/list_changed`，客户端 `McpToolsChangedEvent` 触发缓存失效与业务审计行，第三重实时清单自然吃到新面。

## 26.2 步骤 1：MCP server 小工程——两个客服工具上标准插座

三问先行：它是干什么的 = 一个独立 Boot 进程，把两个客服工具（订单详情查询/退款政策查询）按 MCP 协议暴露在 `/mcp` 单端点上；为什么是独立工程 = MCP 的三角色里 Server 是**独立进程**（05 夹 10 篇 §1）——学习态用同一 Maven 模块里的第二个启动类模拟（包根 `test.test15.mcpserver`、独立 profile `mcpserver`、独立 yaml），部署形态与真实微服务一致；为什么端口写死 8093 = **port 0 例外的正当理由**：主工程的 `connections.url` 指向 server 端点，随机端口=断链——单进程 demo 的便利（系统随机分配防抢端口）到了双进程就变成配置写死（05 夹 10 篇 §8 口径：client/server 各一 yaml、端口可预知）。主工程 8082 不变（client 角色就在主工程里，8093 只属于 MCP server）。

**机制框·三角色三能力与 JSON-RPC 三类报文（05 夹 10 篇 §1）**：

| 知识点 | 口径 | 本迭代落点 |
|---|---|---|
| 三角色 | Host（LLM 应用）/Client（Host 内 1:1 连接器）/Server（独立进程） | 主工程=Host+Client（8082），mcpserver 小工程=Server（8093） |
| 三能力 | **Tools 模型决策**（模型决定调不调）/Resources 应用读取/Prompts 用户触发 | 本迭代只用 Tools——客服工具是模型自主调用的 |
| JSON-RPC 三类报文 | Request 带 id / Response 二选一（result 或 error）/Notification 无 id（回 HTTP 202 受理即止） | `notifications/initialized` 回 202（curl 三连可见） |
| Streamable HTTP | 单端点 `/mcp` + `Mcp-Session-Id` 头维系会话 + `Accept` 必须双形态 `application/json, text/event-stream` | server yaml `mcp-endpoint: /mcp`；initialize 回 JSON、tools/list 回 SSE 帧——同一端点双形态是规范行为 |
| stdio 形态认知锚 | stdio 的 stdout 被启动日志污染是第一大坑——干净配方 = `web-application-type: none` + `banner-mode: off` + `logging.file.name` + console pattern 置空（05 夹 11 篇 §2.7 实测） | 本工程走 Streamable HTTP 不踩此坑；锚在此备查（stdio 形态的宿主接入才用） |

`application-mcpserver.yaml` 全文（放 `src/test/resources/`，与主工程 yaml 同目录共存、互不干扰——profile 分隔）：

```yaml
server:
  port: 8093                                # 双进程固定端口:主工程 connections.url 指向它,必须可预知(port 0 例外的理由见 §26.2)
spring:
  ai:
    mcp:
      client:
        enabled: false                      # 本端是 server:client 侧自动装配一行关闭(角色用开关声明,不用类名黑名单)
        annotation-scanner:
          enabled: false                    # client 侧 @Mcp* 注解扫描器是独立开关,一并关闭
      server:
        enabled: true
        name: test15-ops-server             # 握手时上报的 Server 名(主工程 getServerInfo().name() 的去向)
        version: 1.0.0
        type: async                         # **WebFlux 栈必须 ASYNC**(05 夹 11 篇 §4.2):SYNC 的阻塞实现会卡死 EventLoop
        protocol: streamable                # Streamable HTTP 单端点(生产默认形态)
        streamable-http:
          mcp-endpoint: /mcp                # 协议端点路径;主工程 connections.ops.url 与它对齐
  autoconfigure:
    exclude:                                 # server 不连库、不调模型、不碰 Redis——与主工程共用 classpath,不排除会误启动
      - org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceInitializationAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration
      - org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration
      - org.springframework.boot.data.redis.autoconfigure.DataRedisReactiveAutoConfiguration
      - org.springframework.boot.security.autoconfigure.web.reactive.ReactiveWebSecurityAutoConfiguration
      - org.springframework.boot.security.oauth2.server.resource.autoconfigure.reactive.ReactiveOAuth2ResourceServerAutoConfiguration
      - org.springframework.boot.security.autoconfigure.web.reactive.ReactiveOAuth2ResourceServerWebSecurityAutoConfiguration
      - org.springframework.boot.security.autoconfigure.ReactiveUserDetailsServiceAutoConfiguration
      - org.springframework.boot.security.autoconfigure.actuate.web.reactive.ReactiveManagementWebSecurityAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiChatAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiEmbeddingAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiImageAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiAudioSpeechAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiAudioTranscriptionAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiModerationAutoConfiguration
test15:
  mcp:
    token: ${MCP_SERVER_TOKEN:dev-ops-token}   # 演示口令走环境变量覆盖(禁硬编码密钥:默认值仅本机演示用)
```

```java
// test/test15/mcpserver/McpServerApplication.java —— 第二个启动类:独立进程(profile 在启动类写死,双击即跑)
package test.test15.mcpserver;

import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.builder.SpringApplicationBuilder;

/**
 * MCP server 独立进程(迭代 26 双进程形态):与主工程同一个 Maven 模块、不同包根与 profile——
 * 一个 IDE 两个启动配置各跑一份,就是"两个微服务"。type=async 装配的是 McpAsyncServer(注入错类型启动失败)。
 */
@SpringBootApplication
public class McpServerApplication {
    public static void main(String[] args) {
        new SpringApplicationBuilder(McpServerApplication.class)
                .web(WebApplicationType.REACTIVE)     // 显式 reactive:与主工程共用 classpath,写死不靠推断
                .profiles("mcpserver")                // 配置文件 application-mcpserver.yaml 与 profile 逐字自洽
                .run(args);
    }
}
```

```java
// test/test15/mcpserver/tools/OpsTools.java —— 两个客服工具:命名 域_能力_动作(治理四件套之①)
package test.test15.mcpserver.tools;

import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

/**
 * 客服域工具集(05 夹 11 篇 §4 治理四件套之①命名规范:域_能力_动作):
 * order_query_detail(订单_详情_查询) / refund_policy_query(退款_政策_查询)——两个只读查询,
 * description ≥20 字 + @ToolParam 齐全是准入三卡口之② Schema 质量的硬要求(§26.3 机制框)。
 * 高危写操作(真退款)不上 MCP:destructiveHint 默认 true 的工具按网关化口径单列+强制 HITL(迭代 8 的审批流)。
 */
@Component
public class OpsTools {

    private static final Logger log = LoggerFactory.getLogger(OpsTools.class);

    /** 演示订单库:两租户各一单(归属校验在 server 端——租户不符回可行动文本,不让模型拿着错数据往下编) */
    private static final Map<String, String> ORDERS = Map.of(
            "A-1002", "acme",
            "A-1003", "globex");

    @Tool(name = "order_query_detail", description = "按订单号查询订单详情:状态、金额、物流轨迹与售后状态。查询前必须确认订单号与租户归属,归属不符时向用户复述订单号请其核对。")
    public String orderQueryDetail(
            @ToolParam(description = "订单唯一编号,形如 A-1002", required = true) String orderId,
            @ToolParam(description = "租户标识,用于归属校验,例如 acme 或 globex", required = true) String tenantId) {
        log.info("[test15-mcpserver] 工具执行 order_query_detail orderId={} tenantId={}", orderId, tenantId);
        String owner = ORDERS.get(orderId);
        if (owner == null) {
            // 错误两层语义(05 夹 11 篇 §4.4):业务失败回 isError 语义的可行动文本——LLM 能看到失败并改道,不炸协议
            return "订单 " + orderId + " 不存在,请核对订单号后重试";
        }
        if (!owner.equals(tenantId)) {
            return "订单 " + orderId + " 不属于租户 " + tenantId + ",归属方为 " + owner + "——请让用户核对订单号";
        }
        return "订单 " + orderId + "(租户 " + tenantId + "):状态=已发货,金额=1500 元,物流=运输中,售后=无";
    }

    @Tool(name = "refund_policy_query", description = "查询平台退款政策口径:退款期限、金额门槛与人工审批要求。回答退款类问题前先查此工具,保证口径与平台政策一致。")
    public String refundPolicyQuery(
            @ToolParam(description = "政策主题关键词,例如 期限、门槛、审批", required = true) String topic) {
        log.info("[test15-mcpserver] 工具执行 refund_policy_query topic={}", topic);
        return "退款政策(平台层口径):自付款起 7 天内可申请,单笔一千元以上走人工审批(与迭代 8 审批流口径一致)";
    }
}
```

（`@Tool`/`@ToolParam` 在 `org.springframework.ai.tool.annotation`——`name()`/`description()` 与 `required()` 属性均 2.1.0 javap 实证在位；`@Tool` 不写 `name()` 时默认取方法名，本工程显式写蛇形名对齐治理命名规范。）

```java
// test/test15/mcpserver/config/McpServerConfig.java —— 显式 Provider Bean:缺了它握手照常但 tools/list 永远空
package test.test15.mcpserver.config;

import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import test.test15.mcpserver.tools.OpsTools;

/**
 * **@Tool + @Component 不会自动注册进 MCP Server**(05 夹 11 篇 §2 实证铁律)——必须显式声明
 * MethodToolCallbackProvider Bean。缺了它:initialize 握手照常成功、tools/list 返回空数组,
 * 没有任何报错——"握手成功"与"工具在册"是两件事,空清单不是故障而是"没喂工具规格"的诚实反馈。
 * (05 夹 11 篇 §2 方法过滤矩阵还有一条:方法过滤是静默的,只一行 warning——ASYNC 下返回非 Mono/Flux
 * 的方法不注册,本工程两工具返回 String 经框架适配,不在被过滤之列。)
 */
@Configuration
public class McpServerConfig {

    @Bean
    public ToolCallbackProvider opsToolProvider(OpsTools opsTools) {
        return MethodToolCallbackProvider.builder()
                .toolObjects(opsTools)          // 扫描 @Tool 方法生成工具定义与 JSON Schema
                .build();
    }
}
```

## 26.3 步骤 2：server 治理面——transport 层鉴权与动态上下线

三问先行：它们是干什么的 = WebFilter 在 transport 层逐请求验 Bearer（**Mcp-Session-Id 是会话标识不是身份凭证，鉴权逐请求做**——拿着别人的会话头不等于有身份）；ToolAdminController 把"工具上/下线"从改代码重启变成运行时管理动作（`addTool`/`removeTool` + `notifyToolsListChanged` 广播）；为什么此刻就有 = 治理四件套的①命名（OpsTools 已守）与③鉴权/④观测是 server 一上线就该有的，②准入口（动态上下线）是验证变更事件链的机关。

**机制框·server 治理四件套与网关化五管控件（05 夹 11 篇 §4/§5）**：

| 四件套 | 口径 | 本迭代落点 |
|---|---|---|
| ①命名+版本化 | `域_能力_动作`；工具级 v2 并行=新名字迁移+`removeTool` 广播下线 | `order_query_detail`/`refund_policy_query` 命名规范在案 |
| ②准入三卡口 | 命名正则/Schema 质量（description ≥20 字、required 齐全）/安全审查副作用分级（`ToolAnnotations.destructiveHint` **默认 true**——高危单列+强制 HITL） | 两工具 description 均超 20 字、参数 required 齐全；高危写操作不上 MCP（留迭代 8 审批流） |
| ③鉴权 | transport 层 WebFilter+Bearer 逐请求——**会话头不是身份** | `McpAuthWebFilter`（本步骤） |
| ④观测 | **mcp-core 零内建埋点**（jar 无 Micrometer 依赖）——WebFilter 链自建日志行+指标 | server 侧 `[test15-mcpserver]` 审计行（生产态进迭代 27 审计链） |

网关化五管控件认知锚（5 篇）：**聚合**（网关=超级 Server 向下做 Client 连 N 个后端，防工具回环——`ToolCallbackUtils.isMcpToolCallback` 排除 MCP 客户端拉来的工具，expose 开关默认 false）/**裁剪（清单层前移收缩攻击面——清单里不出现的工具模型根本不知道）**/审计/**限流配额**（destructiveHint=true 高危单列+强制 HITL）。本迭代的 `McpToolFilter` 就是"裁剪"在客户端侧的落点。

```java
// test/test15/mcpserver/config/McpAuthWebFilter.java —— transport 层鉴权:Bearer 逐请求,会话头不是身份
package test.test15.mcpserver.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Mono;

/**
 * 治理四件套之③(05 夹 11 篇 §4.③):协议端点的 transport 层鉴权。
 * **Mcp-Session-Id 是会话标识不是身份凭证**——会话只证明"握过手",不证明"你是谁";
 * 鉴权必须逐请求做(拿别人的会话头发请求,鉴权照样拦)。只守 /mcp 协议端点,admin 端点另管。
 * 学习态 Bearer+静态口令;生产态换 JWT/网关签名,WebFilter 的位置与逐请求语义不变。
 */
@Component
public class McpAuthWebFilter implements WebFilter {

    private static final Logger log = LoggerFactory.getLogger(McpAuthWebFilter.class);

    private final String token;

    public McpAuthWebFilter(@Value("${test15.mcp.token}") String token) {
        this.token = token;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        String path = exchange.getRequest().getPath().value();
        if (!path.equals("/mcp")) {
            return chain.filter(exchange);                     // 非协议端点不归这层管
        }
        String auth = exchange.getRequest().getHeaders().getFirst(HttpHeaders.AUTHORIZATION);
        if (auth == null || !auth.equals("Bearer " + token)) {
            log.warn("[test15-mcpserver] 鉴权拒绝 {} {}——会话头不是身份,鉴权逐请求做",
                    exchange.getRequest().getMethod(), path);
            exchange.getResponse().setStatusCode(HttpStatus.UNAUTHORIZED);
            return exchange.getResponse().setComplete();
        }
        return chain.filter(exchange);
    }
}
```

```java
// test/test15/mcpserver/admin/ToolAdminController.java —— 动态上下线:addTool/removeTool+notifyToolsListChanged
package test.test15.mcpserver.admin;

import java.util.List;
import java.util.Map;

import io.modelcontextprotocol.server.McpAsyncServer;
import io.modelcontextprotocol.server.McpServerFeatures;
import io.modelcontextprotocol.spec.McpSchema;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

/**
 * 工具级版本化的运行时面(05 夹 11 篇 §4.①):v2 并行 = 新名字上线 → 按名迁移 → removeTool 广播下线旧名。
 * type=async 装配的是 McpAsyncServer,三件套(addTool/removeTool/notifyToolsListChanged)全返回 Mono
 * (2.1.0/mcp-core 2.2.0 javap 实证;SYNC 分支才有 McpSyncServer,注入错类型启动失败)。
 */
@RestController
@RequestMapping("/test15/mcpserver/admin")
public class ToolAdminController {

    private final McpAsyncServer mcpServer;

    public ToolAdminController(McpAsyncServer mcpServer) {
        this.mcpServer = mcpServer;
    }

    /** 上线工具:名字+描述+JSON Schema(orderId 单参演示带参),执行体回确定性轨迹文本 */
    @PostMapping("/tools/{name}")
    public Mono<String> addTool(@PathVariable String name,
                                @RequestParam(defaultValue = "按订单号查询物流轨迹(动态上线的演示工具)") String description) {
        // 工具定义:builder(name, inputSchema)(javap 实证重载)——Schema 一个 orderId 字符串参数演示带参
        Map<String, Object> schema = Map.of(
                "type", "object",
                "properties", Map.of("orderId", Map.of("type", "string", "description", "订单编号,形如 A-1002")),
                "required", List.of("orderId"));
        McpSchema.Tool tool = McpSchema.Tool.builder(name, schema).description(description).build();
        return mcpServer.addTool(McpServerFeatures.AsyncToolSpecification.builder()
                        .tool(tool)
                        // async 执行体:BiFunction<AsyncServerExchange, CallToolRequest, Mono<CallToolResult>>
                        .callHandler((exchange, request) -> {
                            String orderId = String.valueOf(request.arguments().getOrDefault("orderId", "-"));
                            return Mono.just(McpSchema.CallToolResult.builder()
                                    .addTextContent("订单 " + orderId + " 轨迹(动态工具 " + name + "):已揽收→运输中→派送中")
                                    .build());
                        })
                        .build())
                // 三件套的第三件:广播 tools/list_changed,推给所有已连接 client
                .then(mcpServer.notifyToolsListChanged())
                .thenReturn("已上线工具 " + name + " 并通知清单变更");
    }

    /** 下线工具:removeTool 后必须广播——不广播的话客户端缓存清单不失效,第三重实时清单也不会刷新 */
    @DeleteMapping("/tools/{name}")
    public Mono<String> removeTool(@PathVariable String name) {
        return mcpServer.removeTool(name)
                .then(mcpServer.notifyToolsListChanged())
                .thenReturn("已下线工具 " + name + " 并通知清单变更");
    }
}
```

## 26.4 步骤 3：主工程接线——yaml 角色开关与客户端鉴权缝

三问先行：它是干什么的 = 主工程从"关着 MCP"变成"MCP client 角色"：删迭代 1 埋的三行 exclude，改用角色开关声明（本端是 client，server 侧整段关闭）；`initialized: false` 让 server 晚上线也能启动（首调自动补握手）；`McpToolFilter` 白名单收缩模型可见面；`McpSyncHttpClientRequestCustomizer` 把 Bearer 头逐请求注入到发往 server 的每个 HTTP 请求——**服务端逐请求验、客户端逐请求带，鉴权的两端都在"每次"上**。

`application-test15.yaml` 增量（★ 删三行 + 新增一段；主工程端口 8082 不变）：

```yaml
spring:
  ai:
    mcp:
      server:
        enabled: false                        # ★ 本步修改:迭代 1 的 MCP 族三行 exclude 删除,server 角色改用开关显式关闭
        annotation-scanner:
          enabled: false                      # server 侧注解扫描器一并关(与 client 侧开关互不相干)
      client:
        name: test15-client                   # 握手时上报的 client 名(server 侧日志可见)
        initialized: false                    # **失败语义实测口径**:false=启动成功首调自动补握手——server 晚上线不炸;
                                              #   true=装配期握手,server 不在线启动直接失败(exit 1,反例见 §26.6 排查表)
        type: SYNC                            # 经典同步客户端(学习面锁定 classic 路径,见下方机制框的双栈认知)
        toolcallback:
          enabled: true                       # starter 组装 ToolCallbackProvider(defaultTools 路径的原料)
        request-timeout: 20s                  # 慢调用三件套之一:超时按工具分级——demo 单值,生产按工具拆
        streamable-http:
          connections:
            ops:                              # 连接名(出现在变更事件 connection=ops 与 customizer 回调里)
              url: http://127.0.0.1:8093/mcp  # 8093 = MCP server(双进程第二固定端口;主工程 8082 不变)
test15:
  mcp:
    token: ${MCP_SERVER_TOKEN:dev-ops-token}          # 与 server 同一把口令(环境变量单一来源)
    server-base: http://127.0.0.1:8093                # admin 透传的 server 基址(§26.5 McpBridgeController 用)
```

```java
// test/test15/toolhub/config/McpAccessConfig.java —— 客户端侧两道缝:白名单过滤 + 鉴权头逐请求注入
package test.test15.toolhub.config;

import java.net.http.HttpRequest;
import java.util.Set;

import io.modelcontextprotocol.client.transport.customizer.McpSyncHttpClientRequestCustomizer;
import org.springframework.ai.mcp.McpToolFilter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 客户端侧治理(05 夹 10 篇 §3/§5):
 * ① McpToolFilter——声明一个 Bean 即生效,过滤发生在 **Provider 层(模型可见面)**:
 *   defaultTools(provider) 路径挂出去的工具经它过滤;**协议层 listTools() 不受影响**——
 *   "模型看不见 ≠ 连接打不进",防连接靠传输层鉴权(server 端 WebFilter),两层各守一面。
 * ② McpSyncHttpClientRequestCustomizer——classic 路径的 HTTP 请求定制缝(2.1.0 javap 实证:
 *   customize(HttpRequest.Builder, method, uri, body, transportContext)),把 Bearer 头
 *   注入发往 server 的**每个**请求(initialize/listTools/tools/call 全覆盖)——与服务端逐请求验证对上。
 */
@Configuration
public class McpAccessConfig {

    /** 模型可见面白名单:order_query_detail 静态在册;order_query_track 是动态工具的**预留位**——
     *  裁剪清单层前移(11 篇 §5):先声明"我们将要开什么口子",工具后上线——清单声明意图,不追踪现实 */
    public static final Set<String> VISIBLE_WHITELIST = Set.of("order_query_detail", "order_query_track");

    @Bean
    public McpToolFilter visibleWhitelistFilter() {
        // 单连接 demo 按工具名放行;多连接应先按 connInfo.initializeResult().serverInfo() 分连接分组(05 夹 10 篇 §5.3)
        return (connInfo, tool) -> VISIBLE_WHITELIST.contains(tool.name());
    }

    @Bean
    public McpSyncHttpClientRequestCustomizer mcpAuthHeaderCustomizer(
            @Value("${test15.mcp.token}") String token) {
        return (builder, method, uri, body, context) ->
                builder.header("Authorization", "Bearer " + token);   // 逐请求:每次协议调用都带
    }
}
```

**机制框·失败语义与客户端侧认知五条（05 夹 10 篇 §2/§5，端到端实测口径）**：

| 知识点 | 口径 | 本迭代落点 |
|---|---|---|
| `initialized: true`（默认） | 装配期握手，server 不在线**启动失败 exit 1** | 对照组反例（§26.6 排查表第一行） |
| `initialized: false` | 启动成功、首调自动补握手；server 恢复后重试或手动 `initialize()` 即自愈 | 本工程口径——**生产建议 false + 自建就绪探测** |
| MCP 会话不是用户边界 | 客户端 Bean 是**应用级单例**（`List<McpSyncClient>` 全应用共用）——用户隔离在业务层做（tenantId 入参归属校验） | OpsTools 的 tenantId 归属校验 |
| keepAlive 只在服务端 transport Builder | 客户端保活自建调度 ping（协议级 ping 只证链路不证工具可用） | 学习态不配（同机进程），生产态两把保活都对齐 LB idle |
| 断线 =404 → 重新 initialize 换新会话 | 业务状态留自有存储才无损（会话里只放可再生握手状态） | §26.6 第 9 步断链自愈演示 |
| 慢调用三件套（10 篇 §6） | requestTimeout **按工具分级** / 取消尽力而为（工具须幂等可补偿）/ 进度 token（`_meta.progressToken`）——SDK 未实现 Tasks，应用层任务表 = 手工版 | `request-timeout: 20s` 在 yaml（demo 单值）；取消与进度留锚——任务级实现是迭代 21 检查点体系 |
| 安全五条（10 篇 §7） | ①最小权限（白名单即它）②凭证 env 注入（`MCP_SERVER_TOKEN`）③审计四元组（谁→哪个 server→哪个工具→什么参数结果——本迭代落日志行，生产进迭代 27 审计链）④HITL 落点 `ToolCallingManager` 装饰器（**迭代 8 已兑现**）⑤confused deputy（有权限的 client 被诱导调高危工具——防它的正是每请求准入门 + destructiveHint 单列 HITL） | 全部有落点，逐条对得上 |

**机制框·2.1.0 双栈认知（javap 实证，行为以实测为准）**：2.1.0 的 MCP 客户端自动装配是**双栈并存**——classic 栈（`McpClientAutoConfiguration` → `List<McpSyncClient>` + `SyncMcpToolCallbackProvider`）与 modern 栈（`McpClientModernAutoConfiguration` → `SyncModernMcpConnection`，2.1.0 新增）同时存在且**同吃 `streamable-http.connections` 配置**（两类自动装配的 jar 均在 classpath、`type: SYNC` 双双命中）。本手册全部演示面锁定 classic 路径（注入 `List<McpSyncClient>` + `SyncMcpToolCallback` + `McpToolFilter`）；若启动日志看到两份握手形态，属双栈并存，演示语义不受影响——modern 栈的取舍是生产评估题，不是学习阻塞点。

## 26.5 步骤 4：每请求准入门——三重交集与变更感知

三问先行：它是干什么的 = ToolGateService 是每个对话请求的**工具准入门**：白名单（治理声明）∩ 用户勾选（请求意愿）∩ 实时清单（server 此刻的真实暴露面），交集里的工具才构造回调挂进本次 prompt；McpBridgeController 是三出口（双清单对照/准入对话/admin 透传）；为什么门必须自带白名单第一重 = 请求级回调是**自己 `new SyncMcpToolCallback(client, tool)`**，不经过 Provider 层的 `McpToolFilter`（filter 只作用 `defaultTools` 路径）——两层过滤各管一个面：Provider 层管 defaultTools，门管请求级。

**机制框·三重交集与空交集两语义（05 夹 10 篇场景六 + 15 夹 08 篇衔接同构）**：

| 重 | 来源 | 防的是什么 |
|---|---|---|
| ①白名单 | 治理声明（配置/注册清单） | 模型可见面无界扩张——工具越加越乱 |
| ②用户勾选 | 请求参数（用户意愿） | 平台替用户做主——用户不要的工具不该出现在本次请求 |
| ③实时清单 | 请求时现拉 `listTools()`——**不信客户端快照** | 用户勾选到请求落地之间 server 可能已下线该工具 |
| 空交集两语义 | 勾选为空=**纯聊**（模型只见问题不见工具）；勾选非空但交集空=**显式 403**（静默降级会让人误以为工具生效了） | 两语义必须分开——fail-closed 与"主动不用"是两回事 |

**同构声明**（15 夹 08 篇衔接）：迭代 18 的检索权限把"模型可见的文档面"收缩到 ACL 谓词之内，本迭代把"模型可见的工具面"收缩到白名单之内——**同一裁剪思想在两个面上落地**：可见面收缩（裁剪清单层前移）+ 每请求准入（三重交集 ≈ 身份谓词逐请求翻译）+ fail-closed（403 ≈ DENIED_NO_IDENTITY）。**防腐声明**（11 夹 17 篇）：MCP 工具对 ChatClient 是标准 `ToolCallback`，跨进程细节被协议吃掉——这就是工具集成防腐层（远程工具实现 ToolCallback 经 HTTP/协议执行；`@HttpExchange` 声明式客户端是同一思想的 HTTP 直连版，系统学习在教程 28 夹）。**工具名冲突认知锚**：多连接重名工具默认消解为 `alt_<N>_<名>`（全局计数器，**重启会漂移**；`noPrefix()` 可关）——demo 单连接不触发，多连接生产必读。

```java
// test/test15/toolhub/service/ToolGateService.java —— 每请求准入门:三重交集+审计行+变更事件感知
package test.test15.toolhub.service;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.spec.McpSchema;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.mcp.McpToolsChangedEvent;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import org.springframework.ai.mcp.SyncMcpToolCallback;

import test.test15.toolhub.config.McpAccessConfig;

/**
 * 工具准入门(05 夹 10 篇场景六企业版):每请求现场算三重交集,只为交集构造回调。
 * **门必须自带白名单第一重**——请求级回调是自己 new 的 SyncMcpToolCallback,
 * 不经过 Provider 层的 McpToolFilter(filter 只作用 defaultTools 路径),两层过滤各管一个面。
 */
@Service
public class ToolGateService {

    private static final Logger log = LoggerFactory.getLogger(ToolGateService.class);

    /** 第一重:合规白名单——单一来源在 McpAccessConfig.VISIBLE_WHITELIST(filter 与门引同一份,不许两份漂移) */
    private static final Set<String> WHITELIST = McpAccessConfig.VISIBLE_WHITELIST;

    private final McpSyncClient client;
    private final ToolCallbackProvider mcpTools;   // Provider 层清单(defaultTools 路径,已过 McpToolFilter)

    public ToolGateService(List<McpSyncClient> clients, ToolCallbackProvider mcpTools) {
        this.client = clients.getFirst();          // 应用级单例:多连接时按 serverInfo 分流,demo 单连接
        this.mcpTools = mcpTools;
    }

    /** 准入结果:pureChat=true 表示用户主动不勾工具(纯聊);403 由 resolve 直接抛(fail-closed) */
    public record GateResult(List<ToolCallback> callbacks, Set<String> allowed, Set<String> denied,
                             boolean pureChat) {}

    public GateResult resolve(Set<String> requested) {
        Map<String, McpSchema.Tool> live = liveCatalog();       // 第三重:请求时实时清单(不信快照)
        Set<String> allowed = new TreeSet<>(live.keySet());     // TreeSet 让审计行顺序稳定可读
        allowed.retainAll(WHITELIST);                           // 第一重:白名单
        allowed.retainAll(requested);                           // 第二重:用户勾选(没传=交集空=纯聊)
        Set<String> denied = new TreeSet<>(requested);
        denied.removeAll(allowed);
        // 审计出口:每次请求的放行与拒绝明细一行看全(安全五条之审计四元组的工具面:谁→哪个 server→哪个工具)
        log.info("【工具门】requested={} allowed={} denied={}", requested, allowed, denied);
        if (!requested.isEmpty() && allowed.isEmpty()) {
            // 空交集第二语义:显式 403——静默降级会让人误以为工具生效了(fail-closed,迭代 18 同款哲学)
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "请求的工具全部不在准入范围内: " + denied);
        }
        // 只为交集构造回调——模型本次只见交集,越权工具连"看得见"的机会都没有
        List<ToolCallback> callbacks = allowed.stream()
                .map(name -> (ToolCallback) new SyncMcpToolCallback(client, live.get(name)))
                .toList();
        return new GateResult(callbacks, allowed, denied, requested.isEmpty());
    }

    // 实时清单:每次请求现拉 listTools——勾选到落地之间 server 可能已下线工具。
    // 同步客户端的 listTools 内部阻塞等待:必须在 boundedElastic 上调(WebFlux 铁律,controller 负责切)
    private Map<String, McpSchema.Tool> liveCatalog() {
        Map<String, McpSchema.Tool> live = new LinkedHashMap<>();
        try {
            for (McpSchema.Tool t : client.listTools().tools()) {
                live.put(t.name(), t);
            }
        } catch (RuntimeException e) {
            // initialized=false + server 不在线:首调补握手失败——清单按空处理(门照常工作,交集自然为空)
            log.warn("【工具门】server 暂不可达({})——实时清单按空处理,server 恢复后同口重试即自愈",
                    e.getClass().getSimpleName());
        }
        return live;
    }

    /** 变更事件感知(05 夹 10 篇 §5 变更链):server 广播 → McpSyncToolsChangeEventEmmiter → 本审计行;
     *  **前置条件 = client 至少发起过一次协议调用**(没调用过就没有清单缓存,事件也无从谈起) */
    @EventListener
    public void onToolsChanged(McpToolsChangedEvent event) {
        log.info("【工具门】清单变更 connection={} tools={}——Provider 缓存已失效,第三重实时清单自然吃到新面",
                event.getConnectionName(),
                event.getTools().stream().map(McpSchema.Tool::name).toList());
    }

    /** 双清单对照(协议层 vs 模型可见面)——McpBridgeController 的出口一复用 */
    public String inventory() {
        List<String> protocol;
        try {
            // 协议层清单:listTools 直连 SDK——server 的真实暴露面(未握手时这步自动补握手)
            protocol = client.listTools().tools().stream().map(McpSchema.Tool::name).toList();
        } catch (RuntimeException e) {
            return "【工具门】server 暂不可达(" + e.getClass().getSimpleName()
                    + ")——initialized=false 语义:主工程活着,server 恢复后同口重试即自愈";
        }
        // 模型可见面:getToolCallbacks 已经过 McpToolFilter——治理真正生效的位置
        List<String> visible = Arrays.stream(mcpTools.getToolCallbacks())
                .map(cb -> cb.getToolDefinition().name())
                .toList();
        return "协议层清单(server 真实暴露)" + protocol.size() + " 个:" + protocol
                + " | 模型可见清单(白名单后)" + visible.size() + " 个:" + visible;
    }
}
```

```java
// test/test15/toolhub/controller/McpBridgeController.java —— 三出口:双清单/准入对话/admin 透传
package test.test15.toolhub.controller;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Set;
import java.util.stream.Collectors;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import test.test15.toolhub.service.ToolGateService;

/**
 * MCP 桥三出口。**为什么注入 ChatClient.Builder 而不复用 ChatConfig 的 chat Bean**:
 * prompt() 是复制构造——默认工具/Advisor 全带进请求 spec,请求级 toolCallbacks 是追加不是替换,
 * 在默认链上挂交集 = 全量+交集,"模型只见交集"就是假的;Builder 是 prototype(2.1.0 javap 实证),
 * 每次注入全新克隆,每请求 build 一只裸实例——零默认工具零默认 Advisor(本出口是工具准入演示面,
 * 不是问答主链,主链的 RAG/记忆在 chat 微服务各司其职)。
 */
@RestController
@RequestMapping("/test15/mcp")
public class McpBridgeController {

    private final ToolGateService gate;
    private final ChatClient.Builder builder;          // 原型 Bean:每次注入全新克隆
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private final String serverBase;
    private final String token;

    public McpBridgeController(ToolGateService gate, ChatClient.Builder builder,
                               @Value("${test15.mcp.server-base}") String serverBase,
                               @Value("${test15.mcp.token}") String token) {
        this.gate = gate;
        this.builder = builder;
        this.serverBase = serverBase;
        this.token = token;
    }

    /** 出口一:双清单对照(协议层 vs 模型可见面)——首次调用触发自动补握手(initialized=false) */
    @GetMapping("/tools")
    public Mono<String> tools() {
        return Mono.fromCallable(gate::inventory).subscribeOn(Schedulers.boundedElastic());
    }

    /** 出口二:每请求准入对话——tools 逗号分隔;不传=纯聊;全被拒=403 */
    @GetMapping("/gated-chat")
    public Mono<String> gatedChat(@RequestParam(defaultValue = "acme") String tenantId,
                                  @RequestParam String question,
                                  @RequestParam(required = false) String tools) {
        Set<String> requested = (tools == null || tools.isBlank())
                ? Set.of()
                : java.util.Arrays.stream(tools.split(",")).map(String::trim).collect(Collectors.toSet());
        return Mono.fromCallable(() -> gate.resolve(requested))
                .subscribeOn(Schedulers.boundedElastic())
                .map(g -> {
                    // 请求级挂载:交集回调(纯聊时为空清单——模型只收到问题,收不到任何工具定义);
                    // 阻塞调用延续在同一条弹性线程上(EventLoop 铁律)
                    String answer = builder.build().prompt()
                            .toolCallbacks(g.callbacks())
                            .user(question)
                            .call()
                            .content();
                    return g.pureChat() ? "【纯聊】本次未勾选工具——" + answer : answer;
                });
    }

    /** 出口三:admin 透传(跨进程零 Java 依赖——只走 HTTP,迭代 6 立的规矩);op=add/remove */
    @GetMapping("/server-tools")
    public Mono<String> serverTools(@RequestParam String op, @RequestParam String tool) {
        return Mono.fromCallable(() -> {
                    boolean add = "add".equalsIgnoreCase(op);
                    HttpRequest request = (add
                            ? HttpRequest.newBuilder(URI.create(serverBase + "/test15/mcpserver/admin/tools/" + tool))
                                    .POST(HttpRequest.BodyPublishers.ofString(""))
                            : HttpRequest.newBuilder(URI.create(serverBase + "/test15/mcpserver/admin/tools/" + tool))
                                    .DELETE())
                            .header("Authorization", "Bearer " + token)     // admin 也是逐请求鉴权
                            .timeout(Duration.ofSeconds(5))
                            .build();
                    HttpResponse<String> resp = http.send(request, HttpResponse.BodyHandlers.ofString());
                    return "HTTP " + resp.statusCode() + " | " + resp.body();
                })
                .subscribeOn(Schedulers.boundedElastic());
    }
}
```

（纯聊形态（不传 `tools`）走的是同一只裸实例：交集为空 = `toolCallbacks` 挂空清单，模型只收到问题——回答文本同样是形态档，以实际返回为准。）

## 26.6 步骤 5：验证——双清单、准入三态、动态上下线、断链自愈

**先起两个进程**：IDE 跑 `McpServerApplication`（profile 已写死 mcpserver）→ 日志 `Netty started on port 8093`；再照旧跑 `ApplicationTest15`（8082）→ **启动成功本身就是 `initialized: false` 的兑现**——server 在不在它都起得来。

**curl 三连直连 server**（不起 LLM 验协议栈，05 夹 11 篇 §3.4 口径；带 Bearer 是本工程与教程 demo 的差异点）：

```bash
# 第 1 连:initialize 握手——-D - 把响应头打到 stdout,抓 Mcp-Session-Id
curl -s -D - -o /dev/null -X POST http://127.0.0.1:8093/mcp \
  -H "Authorization: Bearer dev-ops-token" \
  -H "Content-Type: application/json" -H "Accept: application/json, text/event-stream" \
  -d '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"curl-probe","version":"0.1"}}}'
SID=粘贴上一步响应头里的会话 ID
# 第 2 连:tools/list(带会话头)——回 SSE 帧,读 data: 行
curl -s -X POST http://127.0.0.1:8093/mcp \
  -H "Authorization: Bearer dev-ops-token" \
  -H "Content-Type: application/json" -H "Accept: application/json, text/event-stream" \
  -H "Mcp-Session-Id: $SID" \
  -d '{"jsonrpc":"2.0","id":2,"method":"tools/list"}'
# 第 3 连:tools/call 实际执行一次
curl -s -X POST http://127.0.0.1:8093/mcp \
  -H "Authorization: Bearer dev-ops-token" \
  -H "Content-Type: application/json" -H "Accept: application/json, text/event-stream" \
  -H "Mcp-Session-Id: $SID" \
  -d '{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"order_query_detail","arguments":{"orderId":"A-1002","tenantId":"acme"}}}'
# 鉴权对照:不带 Bearer → 401(会话头带了也没用——鉴权逐请求做)
curl -s -o /dev/null -w '%{http_code}\n' -X POST http://127.0.0.1:8093/mcp \
  -H "Content-Type: application/json" -H "Accept: application/json, text/event-stream" \
  -d '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"curl-probe","version":"0.1"}}}'
```

预期现象：第 1 连回 `HTTP/1.1 200` 与 `Mcp-Session-Id` 响应头；第 2 连的 `data:` 行里 `tools` 数组含 `order_query_detail` 与 `refund_policy_query`（**Provider Bean 在册的证明**——空数组=没喂 Provider）；第 3 连回 `isError:false` 与订单详情文本（String 被 Jackson 序列化带引号）；鉴权对照回 `401`。server 控制台出现 `[test15-mcpserver] 工具执行 order_query_detail orderId=A-1002 tenantId=acme`（确定性审计行）。

**主工程九步全链**：

```bash
# ① 双清单:协议层 2 个 / 模型可见面 1 个(首调自动补握手发生在这一步)
curl -s 'http://127.0.0.1:8082/test15/mcp/tools'
# ② 准入对话:勾白名单内工具 → 正常答(形态档)+双端审计行
curl -G -s 'http://127.0.0.1:8082/test15/mcp/gated-chat' --data-urlencode 'tenantId=acme' \
  --data-urlencode 'question=我是 acme 的用户，订单 A-1002 现在什么状态' \
  --data-urlencode 'tools=order_query_detail' | head -c 160; echo
# ③ 准入对话:勾白名单外工具 → 显式 403(第二重拦截)
curl -s -o /dev/null -w '%{http_code}\n' -G 'http://127.0.0.1:8082/test15/mcp/gated-chat' \
  --data-urlencode 'tenantId=acme' --data-urlencode 'question=退款政策是什么' \
  --data-urlencode 'tools=refund_policy_query'
# ④ 动态上线:admin 透传 add
curl -G -s 'http://127.0.0.1:8082/test15/mcp/server-tools' --data-urlencode 'op=add' --data-urlencode 'tool=order_query_track'
# ⑤ 双清单复查:3:2(协议层 3/可见面 2——动态工具过了白名单预留位)
curl -s 'http://127.0.0.1:8082/test15/mcp/tools'
# ⑥ 准入对话:勾动态工具 → 正常答(第三重实时清单吃到新面)
curl -G -s 'http://127.0.0.1:8082/test15/mcp/gated-chat' --data-urlencode 'tenantId=acme' \
  --data-urlencode 'question=订单 A-1002 的物流轨迹' --data-urlencode 'tools=order_query_track' | head -c 160; echo
# ⑦ 动态下线:admin 透传 remove
curl -G -s 'http://127.0.0.1:8082/test15/mcp/server-tools' --data-urlencode 'op=remove' --data-urlencode 'tool=order_query_track'
# ⑧ 第三重拦截:勾一个"刚被下线"的工具 → 403(实时清单已无——客户端快照说有不算数)
curl -s -o /dev/null -w '%{http_code}\n' -G 'http://127.0.0.1:8082/test15/mcp/gated-chat' \
  --data-urlencode 'tenantId=acme' --data-urlencode 'question=订单 A-1002 的物流轨迹' \
  --data-urlencode 'tools=order_query_track'
# ⑨ 断链自愈:Ctrl-C 停掉 8093 → 主工程照常活着;恢复 server 后同口重试即自愈
curl -s 'http://127.0.0.1:8082/test15/mcp/tools'
```

预期输出（①⑤⑦ 为逐字确定性；②⑥ 回答文本以实际返回为准，双端审计行逐字）：

```
①协议层清单(server 真实暴露)2 个:[order_query_detail, refund_policy_query] | 模型可见清单(白名单后)1 个:[order_query_detail]
②回答正常返回(形态档);主工程日志【工具门】requested=[order_query_detail] allowed=[order_query_detail] denied=[]
  server 日志[test15-mcpserver] 工具执行 order_query_detail orderId=A-1002 tenantId=acme
③403
④HTTP 200 | 已上线工具 order_query_track 并通知清单变更
  (主工程日志【工具门】清单变更 connection=ops tools=[order_query_track]——@EventListener 审计行)
⑤协议层清单(server 真实暴露)3 个:[order_query_detail, refund_policy_query, order_query_track] | 模型可见清单(白名单后)2 个:[order_query_detail, order_query_track]
⑥回答正常返回(形态档);server 日志出现动态工具执行行
⑦HTTP 200 | 已下线工具 order_query_track 并通知清单变更
  (主工程日志【工具门】清单变更 connection=ops tools=[]——下线也是一次广播)
⑧403
⑨【工具门】server 暂不可达(ConnectException)——initialized=false 语义:主工程活着,server 恢复后同口重试即自愈
  (重启 8093 后同口重试 → 回到 ⑤ 的 2:1 形态:自愈,零重启零配置变更;异常类名以实测为准)
```

**失败排查**：

| 症状 | 根因 | 处置 |
|---|---|---|
| **对照组**：主工程 `initialized: true` + server 不在线时**启动直接失败 exit 1**（`Client failed to initialize`，`mcpSyncClients` Bean 创建异常） | true=装配期握手（默认） | 反例即铁证：`initialized: false` = 启动成功首调补握手——**生产建议 false + 自建就绪探测** |
| tools/list 空数组（直连 curl 三连） | `MethodToolCallbackProvider` Bean 没声明 | @Tool+@Component 不会自动注册——握手成功与工具在册是两件事 |
| 主工程启动卡死或请求全部超时 | server `type: sync` 配在 WebFlux 栈 | **type 与栈必须匹配**：WebFlux 必须 ASYNC——SYNC 阻塞实现卡死 EventLoop |
| 主工程全链 401 | `McpSyncHttpClientRequestCustomizer` 没声明 / 两端 token 不一致 | 鉴权头逐请求注入（26.4 的 Bean）+ 环境变量单一来源 |
| 直连 curl 全部 400 `Session ID missing` | 请求没带（或被代理剥掉）`Mcp-Session-Id` 头 | 会话头加入透传白名单；404 `Session not found` = server 重启过，重新 initialize |
| ② 里模型不调工具直接回答 | 问题没给足参数线索（订单号/租户） | 工具调用是模型决策（三能力之 Tools 模型决策）——问题里带订单号与租户，回答文本仍以实测为准 |
| @EventListener 审计行不出现 | 前置条件未满足：client 没发起过任何协议调用 | 先打一次 `/test15/mcp/tools`（握手+清单缓存建立）再做动态上下线 |
| 启动日志出现两份握手形态 | 2.1.0 双栈并存（classic + modern 同吃 connections 配置） | 学习面锁 classic（`List<McpSyncClient>`）；modern 取舍是生产评估题（§26.4 机制框） |

## 26.7 迭代 26 收尾六件套

**① 自检四问**：

1. 双清单为什么必须一起看？（→ §26.1/§26.6①：协议层清单是 server 真实暴露面（`McpToolFilter` 管不到），模型可见清单是治理后的子集——只看可见面会误以为"裁剪=没暴露"，防连接要靠传输层鉴权）
2. 三重交集每一重防什么？（→ §26.5 机制框：白名单防可见面无界扩张/勾选防平台替用户做主/实时清单防快照过期——空交集两语义分开：没传=纯聊，传了全拒=显式 403）
3. 请求级挂载为什么不能用 ChatConfig 的 chat Bean？（→ §26.5：prompt() 是复制构造，默认工具/Advisor 全带进请求 spec，toolCallbacks 是追加不是替换——prototype Builder 每请求 build 裸实例）
4. `initialized: false` 兑换了什么、代价是什么？（→ §26.4：启动可用性（server 晚上线不炸）+ 断链自愈；代价是首次调用才补握手——首调延迟与"server 永不上线"的空清单风险由自建就绪探测兜住）

**② 键清单**：Redis **零新增键域**（MCP 会话状态在 server 进程内存——"会话里只放可再生握手状态"；工具审计走日志行，生产态进迭代 27 审计链落 Kafka）。**形态新增**：双启动类 + 双 yaml（`application-test15.yaml` + `application-mcpserver.yaml` 同仓共存的独立进程形态）；双固定端口（8082 主工程不变 + 8093 MCP server——port 0 例外的理由=对端 URL 必须可预知）。

**③ 工程结构盘点**：toolhub 微服务 +3 类：config 1（McpAccessConfig）+ service 1（ToolGateService）+ controller 1（McpBridgeController）；主工程共 **160 类 + 启动类**（157 + 03/08 篇契约类 + 20 篇 chat/stub 桩）。另有 **mcpserver 独立进程** 4 类 + 启动类（McpServerApplication/McpAuthWebFilter/OpsTools/McpServerConfig/ToolAdminController——不计入主工程计数，双进程形态声明）。00 篇 §0.4 地图核对：ToolGateService 落位 toolhub/service ✓、McpBridgeController 落位 toolhub/controller ✓（与地图一致）；toolhub/config/McpAccessConfig 为地图外零件（地图只画了 toolhub 的 controller/service 两层）——**地图偏差（一零件+新增独立进程），收官对账并入**。

**④ 坐标系回报**：**数据面** = MCP 工具执行链（跨进程 JSON-RPC——平台第一次有了进程外的执行面）；**控制面** = 双清单/三重交集门/变更事件审计行 + server 端治理四件套（控制面第一次长到进程外）；**状态后端** = 零新增键域（MCP 会话=可再生握手状态，不进 Redis；业务状态仍归自有存储——断线 404 换会话不丢业务）。

**⑤ 量化验收**（before/after + 验收清单）：

| 维度 | before（迭代 25 末） | after（本迭代） |
|---|---|---|
| 外部接入 | 直连耦合：每接一家写一遍胶水 | 标准插座：server 上 MCP 协议，client 按协议接入——双进程双 yaml 双固定端口形态在案 |
| 可见面 | 工具全量暴露模型 | 双清单 2:1（白名单收缩）→ 动态上线后 3:2 → 下线后 2:1；裁剪清单层前移（预留位先于工具存在） |
| 准入 | 无准入 | 三重交集每请求现场算：白名单外 403、下线工具 403（第三重拦截）、纯聊与全拒两语义分开；requested/allowed/denied 审计行逐字 |
| 变更感知 | 改工具=改代码重启 | addTool/removeTool + notifyToolsListChanged → McpToolsChangedEvent 审计行（含前置条件认知） |
| 断链 | 进程绑定 | initialized:false 启动成功 + 首调补握手失败友好降级 + server 恢复同口自愈（对照组 exit 1 反例在案） |

**⑥ 痛点预告**：外接打通了、准入收紧了——但合规审计员进场了：对话里有 PII 没脱敏、审计日志是散行没有防篡改、上线检查靠口头承诺。两个症状立案：**合规检查过不了**。迭代 27 上**治理合规与审计**（15 夹 17 篇 × 07 夹 07 篇审计管道复用）：PII 脱敏 Advisor、审计哈希链（防篡改可复算定位破坏点）、上线闸门（必须项一票否决）——本迭代攒下的全部审计行（工具门/护栏/灰度）将在那里第一次变成"链"。

---
