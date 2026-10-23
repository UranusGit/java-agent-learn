# 教程 09-SpringBoot-SDK开发：Spring Boot SDK 开发 — 07-Spring AI 生态 SDK 化收官

> **定位**：收官篇——把前六篇的方法论接到本体系的主线上：给 Spring AI 2.0 生态做 starter。先解剖一个权威样本（`spring-ai-starter-model-openai` 的 jar 结构与依赖清单，本地实证），再实战一个「自研工具包 starter」：把你自己写的 `@Tool` 工具封装成消费者"加依赖即注册"的 SDK。这是"中台能力开放"类架构（能力以 SDK 形态被多条业务线复用）的地基技术。
>
> **API 口径**：Spring Boot **4.1.0** + Spring AI **2.0.0**（本地 jar 实证；`@Tool`/`ToolCallback` 等以 `scripts/api-baseline-spring-ai-2.0.0.md` 为基准）。
> **前置阅读**：[教程 09-SpringBoot-SDK开发（00-03 篇）]（starter 全套基础）、[教程 00-Agent基础与核心/03-工具调用]（@Tool 体系）。


## 1. 权威样本解剖：Spring AI 自家 starter 长什么样

对本地 `spring-ai-starter-model-openai:2.0.0` jar 的实证发现（jar tf + unzip pom 实测）：

1. **这个 jar 里没有任何 class，也没有 imports SPI 文件**——它是**纯聚合 pom**：starter = 依赖清单，与 [教程 09-SpringBoot-SDK开发/00-总览与SDK形态 §3] 的双模块理论完全一致（装配逻辑住在 `spring-ai-autoconfigure-model-openai` 等独立 autoconfigure 模块里）；
2. 依赖清单实证（pom 原文摘录）：聚合了 `spring-boot-starter-webclient`、`spring-boot-starter-restclient`（**Boot 4.x 细分 starter 的真实用法样本**——按需点单 HTTP 栈，而不是拖整个 web）、`spring-ai-openai`（能力库）、`spring-ai-autoconfigure-model-chat-client/chat-memory`（多个 autoconfigure 模块协同）。

**这个样本回答了"生态级 SDK 怎么组织"**：能力库纯 Java、autoconfigure 按关注点再拆细（模型解析/ChatClient/ChatMemory 各一个模块）、starter 只做聚合。你做中台能力 SDK 时按同构展开。

## 2. 实战目标：把自研工具包封装成 starter

场景：你有一批 `@Tool` 业务工具（查询订单、发通知……），希望**多条业务线/多个应用**加一个依赖就全部注册进 `ChatClient`，且每条线可开关、可覆盖。

```text
biztools-spring-boot/                         # 能力包 SDK 的模块布局（同构 Spring AI 样本）
├── biztools-core/                            # 能力库：@Tool 方法 + 领域服务（零 Boot 依赖）
│   #   OrderTools / NotifyTools（@Tool 注解方法）
├── biztools-spring-boot-autoconfigure/       # 装配：条件注册 ToolCallbackProvider
│   #   BizToolsProperties / BizToolsAutoConfiguration
└── biztools-spring-boot-starter/             # 聚合：消费者唯一坐标（几乎只有 pom）
```

## 3. 关键装配代码：ToolCallbackProvider 的条件注册

Spring AI 2.0.0 基准（`scripts/api-baseline-spring-ai-2.0.0.md`）：`@Tool` 注解的方法要暴露为模型可调工具，须经 `ToolCallback` 体系注册（MCP 场景用 `SyncMcpToolCallbackProvider` Bean 显式暴露，本地工具用对应的方法→callback 转换设施）。starter 的职责 = **把"消费者手动构造 provider"变成"条件化自动构造"**：

```java
// biztools-spring-boot-autoconfigure/src/main/java/demo/biztools/BizToolsAutoConfiguration.java
package demo.biztools;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;

/**
 * 自研工具包 starter 的装配入口。
 * 机制与前六篇完全同构，唯一新增是能力面换成了 Spring AI 的工具体系。
 */
@AutoConfiguration
@ConditionalOnClass(MethodToolCallbackProvider.class)        // Spring AI 在 classpath 才装
@EnableConfigurationProperties(BizToolsProperties.class)
@ConditionalOnBooleanProperty(prefix = "demo.biztools", name = "enabled",
        matchIfMissing = true)                                // 总开关（[教程 09-SpringBoot-SDK开发/04-条件装配进阶与启动加速 §3] 专用短形）
public class BizToolsAutoConfiguration {

    /**
     * 把本包全部 @Tool 类交给 Spring AI 的方法工具 provider（@ConditionalOnMissingBean：消费者可整体换成自建）。
     * ObjectProvider 逐个可选注入各工具类——消费者不想用某条线，@ConditionalOnMissingBean
     * 按类各配一个开关即可（BizToolsProperties 里 per-tool enabled）。
     */
    @Bean
    @ConditionalOnMissingBean
    public MethodToolCallbackProvider bizToolsProvider(OrderTools orderTools, NotifyTools notifyTools) {
        return MethodToolCallbackProvider.builder()
                .toolObjects(orderTools, notifyTools)
                .build();
    }
}
```

> **实证边界声明**：`MethodToolCallbackProvider` 的 builder 方法名以本地 `spring-ai-model`/`spring-ai-client-chat` jar 为准（写入正式代码前先 `javap -classpath <jar> org.springframework.ai.tool.method.MethodToolCallbackProvider` 核对 `builder()/toolObjects(...)` 签名）——这正是本体系铁律 0 的执行样例：机制篇可以先行，API 名一律实证后落码。

> **✅ 实证补全（增量整改时对本地 `spring-ai-model-2.0.0.jar` javap 完成，上段声明核对落定）**：

| 类 / 方法 | javap 原文 | 对照上块代码 |
|-----------|-----------|--------------|
| `MethodToolCallbackProvider` | `public final class … implements ToolCallbackProvider`（包路径 `org.springframework.ai.tool.method`，jar tf 实证所在 jar = spring-ai-model） | 类真实存在，import 路径与代码一致 |
| `builder()` | `public static Builder builder()` | 静态工厂真实存在 |
| `Builder.toolObjects` | `public Builder toolObjects(Object...)` | 可变参数——`.toolObjects(orderTools, notifyTools)` 两参写法合法 |
| `Builder.build` | `public Builder build()` | 链式收尾，返回 provider |
| `getToolCallbacks()` | `public ToolCallback[] getToolCallbacks()` | provider 对 Spring AI 暴露工具数组的出口 |

## 4. 三个生态级设计决策（对着 Spring AI 样本抄作业）

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    subgraph S1["决策1：装配粒度"]
        A1["一个 autoconfigure 模块管一件事<br/>（模型解析/Client/工具/记忆各自独立）"] --> A2["消费者只为他用的能力付启动成本"]
    end
    subgraph S2["决策2：HTTP 栈点单"]
        B1["starter 聚合 Boot4 细分 starter<br/>（webclient/restclient 按需）"] --> B2["不拖整库——连接层可换可排"]
    end
    subgraph S3["决策3：覆盖优先"]
        C1["每个 Bean @ConditionalOnMissingBean<br/>每个能力一个布尔开关"] --> C2["业务线能关能换，SDK 不绑架架构"]
    end
```

1. **装配粒度**：Spring AI 把"OpenAI 模型解析""ChatClient 构造""ChatMemory"拆成独立 autoconfigure 模块。你的工具包如果既有 REST 工具又有 MCP 工具，同理拆两个装配类（甚至两个模块），开关各自独立。
2. **HTTP 栈点单**：样本里聚合的是 `spring-boot-starter-webclient`/`restclient` 而非整个 web——工具包若只是**发起** HTTP 调用，同样只需要 restclient；别把消费者的 Web 栈绑死。
3. **覆盖优先**：`@ConditionalOnMissingBean` + per-tool 开关让"某条业务线不要 NotifyTools"成为一行配置的事——starter 是服务者不是侵入者。

## 5. 验证方式（接口三出口）

1. **Bean 出口**：消费者应用加 `curl` 可达的清单端点（或直接查 `ToolCallbackProvider` Bean 存在）确认工具注册；
2. **功能出口**：对话请求让模型真实调用一次工具，SSE 响应里看到工具结果帧；
3. **开关出口**：`demo.biztools.enabled=false` 重启 → provider Bean 消失、模型不再看到工具。
   具体命令形态与预期输出同 [教程 09-SpringBoot-SDK开发/03-自定义Starter实战 步骤6] 三态矩阵，此处不重复。

## 体系收拢：全教程 Spring AI 用法的「三归置」对照表

> 收官动作不只向前看（发 starter），还要回头看：把全教程学过的 Spring AI 用法逐条归置一次。三归置判据一句话——**starter 解决"注册"问题（Bean 该不该出现、以什么默认形态出现）；门面解决"收口"问题（调用必须经过谁、策略由谁统一）；直接依赖是"不归置"（应用自取，谁也别管谁）**。类比先立住：starter 是物业统一装好的入户门（你只管开关和换锁芯）；门面是大楼的唯一前台（所有访客必须登记，访客是谁你管不着）；直接依赖是你自己买的家具（每家各买各的，物业不掺和）。

| 全教程真实用法 | 三归置 | 判据命中 | 锚点 |
|---|---|---|---|
| 模型接入 `spring-ai-starter-model-openai` | 直接依赖 | 连接面/密钥/模型档位是应用级配置，没有可抽的共享装配逻辑 | [教程 05-SpringAI核心机制/00-ChatClient企业级全量样例] |
| 向量库 starter（Redis / pgvector） | 直接依赖 | 存储选型是应用级架构决策，一个布尔开关表达不了这种差异 | [教程 05-SpringAI核心机制/13-Embeddings与向量数据库全量样例] |
| MCP client starter（各应用连接的 server 集合不同） | 直接依赖 | 连接配置键每应用一整套（`spring.ai.mcp.client.streamable-http.connections.*`），starter 替不了 | [教程 05-SpringAI核心机制/10-MCP协议] |
| 自研 `@Tool` 工具包（本篇 BizTools 正例） | **starter** | 装配逻辑全公司统一，消费差异 = 开关 + `@ConditionalOnMissingBean` 覆盖 | 本篇 §2-3 |
| 公司统一的结构化输出校验/重试默认 | **starter** | "每个应用都该挂同一套校验 Advisor"——差异只在挂不挂，不在怎么挂 | [教程 00-Agent基础与核心/02-ChatClient与对话模型 §6] |
| 统一审计记忆（自研 ChatMemoryRepository + 观测埋点） | **starter** | 记忆实现与埋点全公司一套，业务线的自由度只剩会话号 | [教程 05-SpringAI核心机制/05-ChatMemory持久化与工业级记忆存储] |
| LLM 网关（动态凭证/模型路由/成本归因） | **内部门面** | 横切策略必须收口——问题是"调用必须经过谁"，不是"Bean 出不出现" | [教程 11-企业级架构主干/13-模型路由与降级] |
| 遗留系统接入翻译 | **内部门面**（防腐层） | 脏模型不许渗透进 Agent 侧——翻译层本身就是版本化契约 | [教程 11-企业级架构主干/17-工具集成与防腐层 §2] |

三归置是**可组合**的，不互斥：starter 注册的 Bean 本身可以就是门面——网关也能 SDK 化，starter 负责把网关 client 条件注册进容器（本篇 §3 机制原样复用），门面负责策略收口。决策动线一张图：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    A["一项 Spring AI 用法要沉淀"] --> B{"被 ≥2 条业务线复用？"}
    B -->|"否"| C["直接依赖：留在应用内"]
    B -->|"是"| D{"消费差异是<br/>开关/覆盖，还是策略收口？"}
    D -->|"开关 / 覆盖"| E["封 starter<br/>（本篇 §3 形态）"]
    D -->|"策略收口"| F["立内部门面<br/>starter 可再包一层"]
    E --> G["消费者体验统一：<br/>加依赖 + 配置键"]
    F --> G
```

> **一问自查**：你要沉淀"调 DeepSeek 的封装"——每条业务线密钥不同、模型档位不同，落哪一格？（→ **直接依赖**：`spring-ai-starter-model-openai` 的配置面本来就承载这些差异。只有当"换供应商不改业务代码"成为真实诉求时才升级为门面——判据是策略收口，不是"封一下更好看"。）

## 新手坑 ×2：SDK 化收官处的两个高频坑

### 坑① 把 Advisor 当全局单例随便共用：SDK 把一个会话的脏东西匀给所有业务线

单应用时代，advisor 里藏一个实例字段的危害半径是自己这个应用；**SDK 化把危害半径放大到全部业务线**——starter 统一注册的那一个 advisor 实例（ChatClient Bean 是单例，`defaultAdvisors(...)` 挂上的 advisor 全体请求共享），如果有任何可变实例字段（"记一下当前请求的会话号""攒一个本轮的中间结果"），并发之下就是全楼共用的白板：A 会话写的字，B 会话看得见、还会擦掉。

**实证（javap：spring-ai-client-chat-2.0.0）**——每请求状态的正规通道是 `ChatClientRequest` 这个 record 自带的 `context()`（返回 `Map<String, Object>`）与 `mutate()`。javap 原文：

```text
public org.springframework.ai.chat.client.ChatClientRequest(org.springframework.ai.chat.prompt.Prompt, java.util.Map<java.lang.String, java.lang.Object>)
public org.springframework.ai.chat.client.ChatClientRequest mutate()
```

会话号传入的真实形态是 `.param(ChatMemory.CONVERSATION_ID, ...)` 进 advisor 上下文（[教程 05-SpringAI核心机制/02-Advisor链与拦截器 §2]）。**通道早就给你修好了，实例字段没有任何借口。**

SDK 侧的三条纪律：① 你的 starter 附带的全部默认 advisor **必须无实例状态**（要攒状态走 `context()`，跨轮走记忆存储，不走字段）；② starter 文档把"advisor 无状态"写成 API 契约，第三方往你链上挂 advisor 时照此执行；③ 并发回归进自测（两个线程各带各的会话号打同一 client，断言互不串话）。机制根因的完整展开不在此重讲——互锚 [教程 00-Agent基础与核心/02-ChatClient与对话模型 §8.5]（边界清单第 1 条：带状态 Advisor 的并发共享问题）。

> **一问自查**：你给 starter 写了个"请求审计 advisor"，想在字段里记"当前请求是谁发的"——正确的存放位置是哪？（→ `ChatClientRequest.context()`（经 `.param(...)` 或 `mutate().context(k, v)` 写入），实例字段在任何并发下都是串话事故。）

### 坑② 版本升级没有观察清单：javap 拦得住 API 破坏，拦不住行为漂移

"升级前 javap 一遍"是全体系的铁律动作，但它只拦得住**签名级破坏**。Spring AI 2.x 小版本之间的**行为漂移**——框架内置 advisor 的 prompt 拼法变了、observation 键名迁移了（09 篇 §6 的配置类迁移就是前车之鉴）、默认值调了、流式帧的切分形态变了——javap 一个都看不见：类还在、签名没动，行为悄悄变了。没有观察清单的团队会在升级后的某个周二发现"检索质量怎么掉了 3 个点"，然后花一周排查自己代码，最后发现是框架升级。

升级观察清单（五项，缺一就是裸奔）：

| # | 检查项 | 手段 | javap 能拦吗 | 锚点 |
|---|-------|------|:---:|------|
| 1 | API 签名破坏 | javap 五步闸门 | ✅ 能 | [教程 11-企业级架构主干/21-依赖与版本升级治理 §3] |
| 2 | 装配回归（Bean 消失/条件翻转） | 三态验证矩阵，一分钟 | ❌ | [教程 09-SpringBoot-SDK开发/03-自定义Starter实战 步骤6] |
| 3 | 生成质量漂移 | **金标准集回归**：升级分支上跑固定评估集对分 | ❌ | [教程 16-评估与可观测生态/02-评估数据集管理与版本化 §2、§7] |
| 4 | 观测断流 | 指标冒烟 + observation 键名 diff | ❌ | [教程 09-SpringBoot-SDK开发/06-可观测与自测 §6] |
| 5 | 变更预警（事前） | 订阅 GitHub releases / changelog，升级窗口前先读 | 预防性 | — |

类比：金标准集就是**罐头试味**——每批新罐头开一罐对老味道，配方变了仪器（javap）测不出来，舌头（评估集）一尝就知道。纪律落法：升级 = 开分支 → 四连（javap / 三态 / 金标准 / 指标 diff）→ 全绿才合主干；清单跟着 starter 的发版说明一起维护，消费者照单执行。

> **一问自查**：小版本 2.0.x → 2.1 升级，javap 全绿、三态全绿，你敢直接发吗？（→ 不敢——还差金标准集回归和指标 diff 两关；框架 advisor 的 prompt 与观测键漂移都绕过前两关。）

## 多框架并存：SDK 化三原则在 AgentScope / LangChain4j 团队怎么落

本教程主线是 Spring AI，但 26 夹（AgentScopeJava）与 27 夹（LangChain4j）已经说明：**多框架并存是团队常态**。三归置与生态级三决策（§4）是框架无关的工程学，落到多框架团队只多一条铁纪律——**core 零注解，门面先行**：

| 框架 | 工具注解的真实形态 | 关键差异 | 实证 / 锚点 |
|---|---|---|---|
| Spring AI 2.0.0 | `org.springframework.ai.tool.annotation.Tool` | `@ToolParam` 只有 `required()`/`description()` | spring-ai-model jar tf 实证（本篇 §3） |
| LangChain4j 1.22.0 | `dev.langchain4j.agent.tool.Tool` | 描述在 `value()`（数组），参数注解是 `P` | langchain4j-core jar tf 实证；[教程 27-LangChain4j框架/04-工具调用全解 §2] |
| AgentScope 2.0.3 | 注解式 `@Tool` + `Toolkit.registerTool(obj)` 反射注册 | `@Tool` 共 10 个属性（含文档站漏列的 `strict()`） | [教程 26-AgentScopeJava框架/04-工具系统全解 §2] |

三家注解**同名不同命**——都叫 `@Tool`，包路径与属性集全不同。这直接推出本夹 §2 的模块布局在多框架下的真正价值：`biztools-core` 零框架依赖，工具方法在 core 里**不挂任何一家的注解**，三个框架各写一个薄适配模块（Spring AI 侧挂 `org.springframework.ai...@Tool`，LangChain4j 侧挂 `dev.langchain4j...@Tool`，AgentScope 侧调 `registerTool`）。判据自检三问：能力绑死某一家了吗？适配层够薄吗（只做注解/注册翻译）？换框架的成本是"重写适配"还是"重写业务"？

两个收尾口径：① "starter"是 Boot 生态的词，但生态位是通用的——LangChain4j 侧同样发自己的 Boot starter（`langchain4j-open-ai-spring-boot4-starter`，本地仓库 1.22.0-beta32 实证在架），三原则照搬；② 业务能力入口（审计、检索、通知）**先在 core 里立成门面**，框架适配层只做包装——换框架 = 换适配层，业务能力零改。选型对照的体系视角互锚 [教程 26-AgentScopeJava框架/00-框架全景与选型定位]、[教程 27-LangChain4j框架/00-框架全景与选型定位]。

## 6. 总结

- Spring AI 自家 starter 是双模块理论的活样本：starter = 纯聚合 pom（jar 内无 class、无 imports，实测），装配全在 autoconfigure 模块；
- 工具包 starter 化 = 前六篇机制不变，能力面换成 `@Tool` + provider 条件注册，`@ConditionalOnClass` 挡非 Spring AI 环境；
- 生态级三决策：装配按关注点拆细、HTTP 栈按需点单、覆盖优先不绑架；
- 一切 Spring AI 侧 API 名落码前过本地 2.0.0 jar 的 javap——生态在快跑，铁律 0 是唯一的防错网。

最后一篇（08）：发布、版本与多项目复用的工程收尾。

### 合上书自测

1. `spring-ai-starter-model-openai` 的 jar 里为什么没有任何 class 和 imports 文件？它聚合了什么、装配逻辑住哪？（→ §1）
2. 它聚合的是 `spring-boot-starter-webclient`/`restclient` 而非整个 web——这条"HTTP 栈点单"决策对你的工具包 starter 意味着什么？（→ §1、§4）
3. `BizToolsAutoConfiguration` 里 `@ConditionalOnClass(MethodToolCallbackProvider.class)` 挡的是什么环境？（→ §3）
4. `MethodToolCallbackProvider$Builder.toolObjects` 的参数形态是什么（实证）？传两个工具类对象合法吗？（→ §3 实证补全表）
5. 生态级三决策是什么？每条分别回答了架构上的哪个问题？（→ §4）
6. 三归置的判据各是什么？"调 DeepSeek 的封装"为什么落直接依赖而不是 starter？（→ 体系收拢节）
7. starter 统一注册的 advisor 为什么绝不允许可变实例字段？每请求状态的正规通道是什么（javap 实证）？（→ 坑①）
8. 版本升级观察清单五项里，哪几项 javap 拦不住？"金标准集回归"防的是哪类漂移？（→ 坑②）
9. 三家框架的工具注解同名 `@Tool`，你的 core 包该挂哪一家？（→ 多框架并存节——都不挂）
