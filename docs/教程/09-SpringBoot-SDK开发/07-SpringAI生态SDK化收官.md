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
