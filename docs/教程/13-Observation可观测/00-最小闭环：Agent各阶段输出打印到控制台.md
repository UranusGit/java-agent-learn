# 最小闭环：让 Agent 的每次思考与工具调用打印到控制台

> **定位**：本系列的起点不是"Observation 概念课"，而是一个你在工业场景里真实关心的问题——**我的 Agent 到底经历了哪些阶段？LLM 收到了什么？工具带了什么参数、返回了什么？** 这一篇先把这些"看见"，最朴素地落在 console 上。跑通它，你就拥有了整个系列的实验田。
>
> **读者画像**：已经在用 Spring AI 2.0 写 Agent（ChatClient + @Tool），想让调用过程可观测的 Java 工程师。默认你已跑通 demo01 基础工程（demo profile：webflux + spring-ai-openai + lombok）。
>
> **前置阅读**：[教程 00-Agent基础与核心/02-ChatClient与对话模型]、[教程 00-Agent基础与核心/03-工具调用]。
> **版本基准**：Spring Boot 4.1.0 + Spring AI 2.0.0 + WebFlux + Java 21，全部 API 经本地 jar javap 实证（铁律 0）。


## 0.1 为什么 Observation 是你在 Spring AI 2.0 里"捡到的宝"

你在学 Spring AI 2.0 时无意撞见 Observation——这不是偶然。Spring AI 2.0 在**每一个关键阶段都预埋了观测点**（本地 jar 实证）：

| 观测点 | 所在 jar | 领域 Context（真实类名） | 你能看到什么 |
|---|---|---|---|
| ChatClient 调用 | spring-ai-client-chat | `ChatClientObservationContext` | 一次 `.prompt().call()` 的整体耗时、请求参数 |
| ChatModel 调用 | spring-ai-model | `ChatModelObservationContext` | 发给 LLM 的完整 Prompt、返回的 ChatResponse、**Token 用量** |
| 工具调用 | spring-ai-model | `ToolCallingObservationContext` | `getToolDefinition()`（工具名/描述/Schema）、`getToolCallArguments()`（入参 JSON）、`getToolCallResult()`（返回值） |
| Advisor | spring-ai-client-chat | `AdvisorObservationContext` | 每个 Advisor 的执行耗时 |
| 向量检索 | spring-ai-vector-store | `VectorStoreObservationContext` | 检索维度、TopK、命中文档数 |

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    subgraph 一次Agent请求["一次 Agent 请求的隐藏观测点"]
        H["HTTP 入口<br/>http.server.requests"] --> CC["ChatClient 观测"]
        CC --> CM["ChatModel 观测<br/>Prompt + Token"]
        CC --> AD["Advisor 观测"]
        CC --> TC["工具调用观测<br/>参数 + 结果"]
        CC --> VS["向量检索观测"]
    end
```

关键认知：**你一行观测代码都不用写，这些观测点已经在框架里**。你要做的只是"接上收音机"——注册一个 `ObservationHandler`，把观测事件收下来。工业场景里这意味着：巡检 Agent 调了哪个设备的接口、参数对不对、LLM 幻觉前收到了什么上下文——全部有据可查。

> 「想深入 Micrometer Observation 通用原理？→ [教程 11-企业级架构主干/03-全链路可观测性 §2]」

### 0.1.1 新手第一问："我 System.out.println 不也能看见吗？"

动笔写 Handler 之前，先拆掉几乎每个初学者都会冒出来的念头："打印谁不会？在 controller 里 `System.out.println` 一下入参和返回值，不也看见了吗？"——能看见，但这叫**打日志**，不叫**可观测**。两者隔着三条本质差距：

| 维度 | System.out.println | Observation + Handler（本篇做法） |
|---|---|---|
| **无结构** | 纯文本一行黏到底：工具名、参数、结果混在字符串里，想统计得靠肉眼或正则去抠 | `Observation.Context` 是结构化对象——`getToolDefinition().name()`、`getToolCallResult()` 直接取字段，取出来就是能计算的值 |
| **无关联** | 两行 println 之间没有任何身份相连——第 1 轮 LLM 调用和那次工具调用是不是同一次请求？并发一高就认不出谁是谁 | 观测事件天然带**父子嵌套**关系（0.2.2 的"外层套内层"），06 关还会加上 traceId 链路身份，跨 HTTP/LLM/工具都能认亲 |
| **无开关与采样** | 写死在代码里：加打印要改代码，去掉还得再改一次；每行必打，请求量一大 console 刷屏还拖慢服务 | 观测点由框架预埋，业务代码**零侵入**；事件采不采集、发给谁，由 `ObservationRegistry` 在运行期决定（`ObservationPredicate` 采样 + Handler 挂载，micrometer-observation 1.17.0 javap 实证 `observationConfig().observationPredicate(...)`） |

一个类比帮你记住：println 是"往墙上随手贴便利贴"——贴的时候痛快，想按门牌号找回某一张就是大海捞针；Observation 是"每条消息都挂号进了收发室"——谁发的、发给谁、要不要存档，规则全在收发室（Registry）里。

**println 什么时候仍然够用**：本地临时看一个变量值，看完就删——够用。凡是**要留痕、要统计、要给别人看**的信息，一律走 Handler 这条正路，这也是整个系列的基调。

## 0.2 Context 深读：每一类在哪个阶段执行、能拿到什么

0.1 的一览表回答了"有什么"，这一节回答三个更关键的问题：**每类 Context 何时被创建（执行阶段）、stop 时能从里面取到什么信息、写代码怎么取**。所有类名与方法名均经本地 jar javap 实证（铁律 0）。聚焦本篇主线**工具调用路径**上的四类 Context；`VectorStoreObservationContext` 属 RAG 场景，留在 09 关随知识库一起讲（本篇不引其依赖、不写其样例）。

### 0.2.1 先拆掉最容易混的雷：ChatClientObservationContext vs ChatModelObservationContext

这两个类名字只差 `Client`/`Model` 三个词，console 里都长得像"AI 调用观测"，但它们是**两个层级、两个 jar、两种触发节奏**的东西：

| 维度 | `ChatClientObservationContext` | `ChatModelObservationContext` |
|---|---|---|
| 所在 jar / 包 | spring-ai-client-chat / `org.springframework.ai.chat.client.observation` | spring-ai-model / `org.springframework.ai.chat.observation` |
| 观测事件名 | `spring.ai.chat.client` | `gen_ai.client.operation`（语义约定命名，非 spring.ai 前缀） |
| 继承结构 | 直接继承 `Observation.Context` | 继承 `ModelObservationContext<Prompt, ChatResponse>`（泛型固定为"发给模型的请求/模型原始返回"） |
| **触发位置** | `ChatClient` 编排层：包住**整个 Advisor 链**的执行 | `ChatModel` 调用层：Advisor 链走完后真正发起的**每一次 LLM 往返** |
| **触发次数** | 一次 `.prompt().call()` **恰好 1 个** | 工具循环有几轮 LLM 往返就有**几个**（本篇 demo：问时间 = 第 1 次决定调工具 + 第 2 次汇总结果 = **2 个**） |
| 请求侧能看到 | `getRequest()` → `ChatClientRequest`（record：`prompt()` + `context()`——业务侧上下文） | `getRequest()` → `Prompt`（`getSystemMessage()`/`getUserMessage()`/`getOptions()`——真正发给模型的原文） |
| 响应侧能看到 | `getResponse()` → `ChatClientResponse`（编排层结果） | `getResponse()` → `ChatResponse`（`getResult().getOutput().getText()` + `getMetadata().getUsage()` **Token 用量**） |
| 其他信息 | `getAdvisors()`（本次生效的 Advisor 列表）、`isStream()` | `isStreaming()` |
| 排查视角 | "这次问答整体经历了什么、编排是否正确"（应用层） | "模型实际收到了什么、花了多少 Token"（模型层/成本层） |

**一个必须建立的心智模型**：两者是**外层套内层**的关系，不是二选一——

```mermaid
sequenceDiagram
    participant C as Controller
    participant CC as ChatClient 编排层
    participant CM as ChatModel 调用层
    participant T as ToolCallingManager
    C->>CC: prompt().call()
    Note over CC: ChatClientObservationContext 创建（全程仅 1 个）
    CC->>CC: Advisor 链依次执行
    CC->>CM: 第 1 轮 LLM 往返
    Note over CM: ChatModelObservationContext ①
    CM->>T: LLM 决定调 getCurrentTime
    Note over T: ToolCallingObservationContext
    T-->>CM: 工具结果
    CC->>CM: 第 2 轮 LLM 往返（带工具结果）
    Note over CM: ChatModelObservationContext ②
    CM-->>C: 最终回答
```

对照 0.8 的实测现象你会豁然开朗：console 里出现**两段** LLM 观测、却只有**一段** `spring.ai.chat.client`——因为 ChatModel 层观测跟着"往返次数"走，ChatClient 层观测跟着"业务请求"走。**做 Token 成本统计要去 ChatModel 层**（Usage 挂在 `ChatResponse` 上，每个 Context 各记一次，相加才是一次问答的总消耗）；**做请求级审计/耗时统计去 ChatClient 层**。

### 0.2.2 每类 Context 一个样例：亲手取一遍里面的信息

先看工具调用路径上四类观测点的**创建与闭合时序**（这是理解"能拿到什么"的前提——start 时只有请求侧信息，响应侧信息在 stop 前才被塞进 Context）：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    subgraph Context生命周期["Observation.Context 生命周期（外层观测后闭合）"]
        A["start：创建 Context<br/>只有请求侧信息"] --> B["执行：框架向 Context<br/>set 响应侧信息"] --> C["stop：Handler 收到<br/>信息最全的时刻"]
    end
```

demo01 的代码习惯：**每类 Context 一个 `ObservationHandler<具体Context>` Bean**——泛型直接写具体 Context 类型，`supportsContext` 用 instanceof 判型，回调里的 `context` 无需强转；日志用 `@Slf4j` 中文 `log.info`；模型响应取值前用 `ObjectUtils.isEmpty` 链式判空。下面这份 `ObservationContextHandler`（完整文件，四类各一个 Bean）既是本篇的取值样例，也是 0.5 Step 2 要落进工程的"收音机"。每个 getter 都真实存在于本地 2.0.0 jar：

```java
// src/main/java/demo/demo01/config/ObservationContextHandler.java（完整文件）
package demo.demo01.config;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.client.advisor.observation.AdvisorObservationContext;
import org.springframework.ai.chat.client.observation.ChatClientObservationContext;
import org.springframework.ai.chat.observation.ChatModelObservationContext;
import org.springframework.ai.tool.observation.ToolCallingObservationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.util.ObjectUtils;

@Configuration
@Slf4j
public class ObservationContextHandler {

    /** ① 工具调用：LLM 每决定调一次工具就有一个观测 */
    @Bean
    public ObservationHandler<ToolCallingObservationContext> toolCallingHandler() {
        return new ObservationHandler<>() {
            @Override
            public boolean supportsContext(Observation.Context context) {
                return context instanceof ToolCallingObservationContext;
            }

            @Override
            public void onStart(ToolCallingObservationContext context) {
                log.info("开始工具调用，工具名称：{}，工具参数：{}", context.getToolDefinition().name(), context.getToolCallArguments());
            }

            @Override
            public void onStop(ToolCallingObservationContext context) {
                log.info("工具调用结束，工具名称：{}，工具参数：{}，工具调用结果：{}",
                        context.getToolDefinition().name(), context.getToolCallArguments(), context.getToolCallResult());
            }
        };
    }

    /** ② ChatModel：每次 LLM 往返一个观测，看 Token 与原文 */
    @Bean
    public ObservationHandler<ChatModelObservationContext> chatModelHandler() {
        return new ObservationHandler<>() {
            @Override
            public boolean supportsContext(Observation.Context context) {
                return context instanceof ChatModelObservationContext;
            }

            @Override
            public void onStart(ChatModelObservationContext context) {
                log.info("开始调用模型，用户输入：{}", context.getRequest().getUserMessage().getText());
            }

            @Override
            public void onStop(ChatModelObservationContext context) {
                // 响应侧信息 stop 前才写入，取值前链式判空
                if (!ObjectUtils.isEmpty(context.getResponse()) && !ObjectUtils.isEmpty(context.getResponse().getResult())) {
                    var output = context.getResponse().getResult().getOutput();
                    // 工具轮的模型"响应"是 tool_calls 而非文本——content 为空串是协议层的正常表现，必须分流打印
                    if (output instanceof AssistantMessage am && am.hasToolCalls()) {
                        log.info("模型响应（工具调用）：{}", am.getToolCalls());
                    } else {
                        log.info("模型响应：{}", output.getText());
                    }
                }
            }
        };
    }

    /** ③ ChatClient：一次业务请求恰好一个观测，看整体 */
    @Bean
    public ObservationHandler<ChatClientObservationContext> chatClientHandler() {
        return new ObservationHandler<>() {
            @Override
            public boolean supportsContext(Observation.Context context) {
                return context instanceof ChatClientObservationContext;
            }

            @Override
            public void onStop(ChatClientObservationContext context) {
                log.info("本次问答结束，消息条数：{}，流式：{}，生效 Advisor 数：{}",
                        context.getRequest().prompt().getInstructions().size(),
                        context.isStream(), context.getAdvisors().size());
            }
        };
    }

    /** ④ Advisor：每个 Advisor 各一个观测，看编排顺序 */
    @Bean
    public ObservationHandler<AdvisorObservationContext> advisorHandler() {
        return new ObservationHandler<>() {
            @Override
            public boolean supportsContext(Observation.Context context) {
                return context instanceof AdvisorObservationContext;
            }

            @Override
            public void onStop(AdvisorObservationContext context) {
                log.info("Advisor 执行结束，名称：{}，order：{}", context.getAdvisorName(), context.getOrder());
            }
        };
    }
}
```

> **为什么 ② 里要有 `hasToolCalls()` 分流**（初学者最常撞的"假 bug"）：OpenAI 兼容协议（DeepSeek 同）下，模型**决定调工具**的那一轮响应，`content` 就是**空字符串**——它的"回答"不是文本，而是 `tool_calls` 数组。若只打 `getText()`，console 会出现一行孤零零的「模型响应：」（空），看起来像内容被吞了。`AssistantMessage` 的 `hasToolCalls()` / `getToolCalls()` 是真实 API（javap 实证 spring-ai-model 2.0.0），分流后工具轮会打出「模型响应（工具调用）：[{type=FUNCTION, name=getCurrentTime, arguments={}}]」这类内容，与紧随其后的「开始工具调用」日志正好首尾呼应——这也直观暴露了**问时间 = 2 轮 LLM 往返**的内部工具执行循环。
>
> **为什么泛型要写具体 Context 类型**：`ObservationHandler<T>` 的 `T` 决定了回调里拿到的就是该类型（无需 `instanceof` 强转），而 Spring 会把**所有** `ObservationHandler` Bean 注册进同一个 `ObservationRegistry`——所以每个 Handler 仍要在 `supportsContext` 里自己声明"我只处理这一类"。一个 Bean 管一类 Context，是"观测谁"与"怎么打日志"内聚在一处的最小结构。

> **`ObservationHandler<T>` 接口规格**（micrometer-observation 1.17.0 javap 实证——这张表回答"Handler 一共有哪些回调、哪个必须写、其余不写会怎样"）：

| 成员 | 签名 | 必须实现？ | 不实现时的默认行为 |
|---|---|---|---|
| supportsContext | `boolean supportsContext(Observation.Context context)` | **是**（接口唯一抽象方法，不写编译不过） | 无 |
| onStart | `void onStart(T context)` | 否 | 空实现（default 方法） |
| onStop | `void onStop(T context)` | 否（消费数据的 Handler 基本都写它） | 空实现 |
| onError | `void onError(T context)`（异常对象经 `context.getError()` 取） | 否 | 空实现 |
| onEvent | `void onEvent(Observation.Event event, T context)` | 否 | 空实现 |
| onScopeOpened / onScopeClosed / onScopeReset | `void onScopeOpened(T)` / `void onScopeClosed(T)` / `void onScopeReset(T)` | 否 | 空实现 |

泛型上界 `T extends Observation.Context`：写具体 Context 类型（如上例的 `ToolCallingObservationContext`），回调入参即是该类型、免强转。要点只有一条：**supportsContext 认领 + 按需覆写 default 回调**——不写的回调就是声明"我不消费这个事件"。

四类 Context 的"执行阶段 × 可取信息 × 何时信息最全"对照总表：

| Context | start 时机（创建） | 可取信息（响应侧何时可取） | 最典型的用途 |
|---|---|---|---|
| `ChatClientObservationContext` | `.prompt().call()`/`.stream()` 进入编排层 | `getResponse()` 在 Advisor 链全部走完后 set；`getRequest()`/`getAdvisors()`/`isStream()` 随时可取 | 请求级审计、单次问答总耗时 |
| `ChatModelObservationContext` | `ChatModel.call(Prompt)` 发起前 | `setResponse(ChatResponse)` 在模型返回后——**Usage/回复文本此刻才有**；`Prompt` 随时可取 | Token 计量、Prompt 内容审计、成本归因 |
| `ToolCallingObservationContext` | `ToolCallingManager` 执行该工具前 | `getToolDefinition()`/`getToolCallArguments()` 创建即可取；结果经 `setToolCallResult()` 在执行后写入 | 工具参数/结果留痕、工具失败归因 |
| `AdvisorObservationContext` | 每个 Advisor 被调用前 | `setChatClientResponse()` 在该 Advisor 的链路返回后写入 | Advisor 顺序/耗时排查、编排调试 |

> **注意闭合顺序**：观测是栈式嵌套的——console 里 stop 事件按"工具 → 模型 → Advisor → ChatClient → HTTP"**由内向外**打出。看到一行 `spring.ai.chat.client` 停止时，它内部的所有子观测早已各自打印完毕。

> **四类 Context 取值访问器规格**（spring-ai-model / spring-ai-client-chat 2.0.0 javap 实证——这张表回答"0.2.2 代码里那些 getter/setter 的真实签名、返回类型与空值情况"）：

| Context（真实类） | 访问器 | 返回类型 | 语义与空值 |
|---|---|---|---|
| `ToolCallingObservationContext` | `getToolDefinition()` / `getToolCallArguments()` / `getToolCallResult()` / `setToolCallResult(String)` | `ToolDefinition` / `String` / `String` / `void` | definition 创建即可取；参数与结果分别在工具执行前/后才写入，未到时机为 `null`（02 关 Postman 实测"参数为 null 属实"） |
| `ChatModelObservationContext` | `getRequest()` / `getResponse()`（继承自 `ModelObservationContext<Prompt, ChatResponse>`） | `Prompt` / `ChatResponse` | request 构造即有；response 在模型返回、框架 `setResponse` 后才有 |
| `ChatClientObservationContext` | `getRequest()` / `getResponse()` / `isStream()` / `getAdvisors()` / `getFormat()` | `ChatClientRequest` / `ChatClientResponse` / `boolean` / `List<? extends Advisor>` / `String` | response 在 Advisor 链走完后 `setResponse` 写入；advisors/stream 构造即定 |
| `AdvisorObservationContext` | `getAdvisorName()` / `getOrder()` / `getChatClientRequest()` / `getChatClientResponse()` | `String` / `int` / `ChatClientRequest` / `ChatClientResponse` | response 由 `setChatClientResponse(...)` 在该 Advisor 链路返回后写入 |

### 0.2.3 样例里的类从哪个依赖来？（零新增依赖）

写代码前先搞清 import 的类从哪来——本节样例的依赖账本如下（坐标均经本地仓库实证）。**结论：四类样例全部零新增依赖**，已由现有 pom 传递到位：

| 样例中的类 | 所在 jar | 来源 | 是否需要改 pom |
|---|---|---|---|
| `ChatClientObservationContext`、`AdvisorObservationContext` | spring-ai-client-chat | `spring-ai-starter-model-openai` 直接依赖（starter pom 实证） | **否**，已有 |
| `ChatModelObservationContext`、`ToolCallingObservationContext` | spring-ai-model | spring-ai-client-chat → spring-ai-model 传递引入（pom 依赖链实证） | **否**，已有 |
| `ObservationHandler` / `Observation.Context` | micrometer-observation | spring-ai-model 的 compile 依赖传递引入；actuator 也带 | **否**，已有 |

> 第五类观测 `VectorStoreObservationContext`（spring-ai-vector-store）本项目未声明依赖——它属于 09 关 RAG 场景，届时随知识库接入一起引入，本篇不涉及。

这也是一条通用经验：**Observation 的 Context 类跟着"能力 jar"走**——你用了哪块 Spring AI 能力（chat/tool/vector-store），那块能力的观测类就在对应 jar 里，经由 starter/BOM 传递到位，几乎从不需要为观测本身单独引依赖。

## 0.3 本系列的演进主线（先看清全貌）

整个系列在 demo01 **一个不断长大的工程**上推进，主线严格遵循你要的路径：**先 console → 再自定义 → 再前端 → 再 trace → 再治理**：

| 篇 | 内容 |
|---|---|
| 00 | console 看见框架原生观测 |
| 01 | 读懂输出——span 与生命周期 |
| 02 | 组件交互——Registry/Handler/Convention |
| 03 | 自定义 Handler——收集 Agent 阶段事件 |
| 04 | Convention/Filter——班次标签 + 收尾加工 |
| 05 | 前端展示——SSE 推送时间线 |
| 06 | Trace——traceId 全链路贯穿 |
| 07 | 指标治理——Token 计量 + 基数熔断 |
| 08 | 流式观测——span 闭合与中断 |
| 09 | RAG 观测——检索质量可观测 |
| 10 | 测试与传播——TestRegistry + traceparent |
| 11 | 深度整合——SpringAI2 与 Observation 全景 |
| 12 | 综合实战——工业巡检 Agent 闭环 |

业务载体统一为**工业现场巡检 Agent**：工具集从 `TimeTool` 起步（时间/班次感知），09 关再补 RAG 知识库检索——工具面刻意精简，观测面才能聚焦。

## 0.4 Step 1：确认 Actuator 依赖

Actuator 是钥匙：传递引入 `micrometer-observation`，并自动装配 `ObservationRegistry` Bean——Spring AI 的所有观测点都往这个 Registry 里发事件。demo01 的 pom.xml 中它是**直接依赖**（非 profile 管理）：

```xml
<!-- 已存在于 demo01/pom.xml，无需改动 -->
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-actuator</artifactId>
</dependency>
```

## 0.5 Step 2：装上"收音机"——ObservationContextHandler

demo01 的习惯是**每类 Context 一个类型化 Handler Bean**，统一收拢在 `ObservationContextHandler` 配置类里（`@Slf4j` 中文日志，不用 System.out）。四个 Handler 的完整代码就是 0.2.2 给出的那份 `ObservationContextHandler`——把它落到 `src/main/java/demo/demo01/config/` 下即生效，此处不再重复。

> 补充认知：Micrometer 还自带一个极简原型 `ObservationTextPublisher`（把每个观测事件 toString 后打 console），适合临时验证"观测点是否在发事件"。本工程不采用它——类型化 Handler 才能按环节取结构化字段，这也是 03 关自定义 Handler 的正路。

## 0.6 Step 3：写最小工业 Agent（一个工具类 + 一个配置类）

```java
// src/main/java/demo/demo01/tool/TimeTool.java（完整文件，与代码仓一致）
package demo.demo01.tool;

import org.springframework.ai.tool.annotation.Tool;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

public class TimeTool {
    @Tool(description = "获取系统的当前时间")
    public String getCurrentTime() {
        return LocalDateTime.now().format(DateTimeFormatter.ISO_LOCAL_DATE_TIME);
    }
}
```

**为什么从 TimeTool 起步**：LLM 自己没有时钟，问它"现在几点"必幻觉。给它 `getCurrentTime` 后，结论里的时间戳才是真的——这也是工业场景的经典坑（工单时间错误会导致追溯错位）。更妙的是，它是**最干净的观测实验对象**：无参数、执行快、结果确定，正好用来观察"LLM 何时决定调工具"（问时间才调，不问不调）。整个系列就用这一个工具类贯穿——01 关它会长出第二个方法（班次查询），业务面足够，观测面反而更聚焦。

按 demo01 习惯：包名是 `tool`（单数）；工具类**不挂 `@Component`**（`new TimeTool()` 注册进 Builder 即可）；ChatClient 统一在 `ChatConfig` 里用 Boot 自动装配的 `ChatClient.Builder` 建；controller 叫 `ChatController`、只注入现成 Bean、接口走隐式参数绑定：

```java
// src/main/java/demo/demo01/config/ChatConfig.java（完整文件，与代码仓一致）
package demo.demo01.config;

import demo.demo01.tool.TimeTool;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class ChatConfig {
    @Bean
    public ChatClient chatClient(ChatClient.Builder builder) {
        return builder
                .defaultTools(new TimeTool())
                .build();
    }
}
```

```java
// src/main/java/demo/demo01/controller/ChatController.java（完整文件，与代码仓一致）
package demo.demo01.controller;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/demo01")
public class ChatController {
    @Autowired
    private ChatClient client;

    @GetMapping("/chat")
    public String chat(String prompt) {   // 隐式参数绑定（demo01 习惯）
        return client.prompt()
                .user(prompt)
                .call()
                .content();
    }
}
```

配置文件按 demo01 的两段式习惯：`application.yaml` 只放 `.env` 导入与 profile 激活，业务配置全在 `application-demo01.yaml`（端口 8081；观测三开关默认全关、本系列学习期打开，均为 Spring AI 2.0.0 真实配置键）：

```yaml
# src/main/resources/application.yaml（完整文件，与代码仓一致）
spring:
  config:
    import: optional:file:.env[.properties]
  profiles:
    active: demo01
```

```yaml
# src/main/resources/application-demo01.yaml（完整文件，与代码仓一致的最简配置）
server:
  port: 8081
spring:
  ai:
    openai:
      base-url: https://api.deepseek.com          # DeepSeek 兼容 OpenAI 协议
      api-key: ${MODEL_API_KEY}                # 环境变量，不落明文
      chat:
        model: deepseek-v4-flash
        timeout: 600s
```

> **为什么没有 observations 配置键也能看到全部观测内容**：本地 console 观测走的是"自研 Handler 直接读 Context 对象"这条路，内容进 Context 是框架执行的无条件动作（`DefaultToolCallingManager` 字节码实证，见 11 关 §11.6.2 的三层结论）；`spring.ai.*.observations.*` 开关门控的是**框架自带内容出口**的开关——chat 两层（log-prompt/log-completion）门控的是**日志出口**（内容 Handler `logger.info`，不进 span 属性），工具内容（include-content）门控的是进 span 属性的 Filter。学习期全关即可；要接 Jaeger/OTel 看正文时再开（全键版见 11 关）。

上面说的"开关"，本系列主线涉及的四个键规格如下（键名/类型/默认值经 spring-ai-autoconfigure-model-chat-observation 与 spring-ai-autoconfigure-model-tool 2.0.0 的 spring-configuration-metadata.json 实证——这张表回答"每个开关管什么内容、默认为什么是关"）：

| 配置键 | 类型 | 默认值 | 作用 |
|---|---|---|---|
| `spring.ai.chat.observations.log-prompt` | Boolean | `false` | 把发给 LLM 的 Prompt 内容打进**日志**（内容 Handler `logger.info` 出口，不进 span 属性） |
| `spring.ai.chat.observations.log-completion` | Boolean | `false` | 把模型返回的 Completion 内容打进**日志**（同上） |
| `spring.ai.chat.observations.include-error-logging` | Boolean | `false` | 观测链路出错时是否记录错误日志 |
| `spring.ai.tools.observations.include-content` | Boolean | `false` | 工具调用的入参/结果内容注入观测（`ToolCallingContentObservationFilter` 的开关，即 02 关全家桶里的那个 Filter） |

四个键全为 Boolean、默认全关是合规设计（Prompt/工具参数可能含敏感数据，生产打开前先过 04 关脱敏）；它们不影响本关自研 Handler 直接读 Context。

## 0.7 Step 4：跑起来，亲眼看

```bash
mvn spring-boot:run -Dspring-boot.run.profiles=demo01
```

### 0.7.1 跑了却什么都没打印？新手第一坑三连排查

满心期待地启动，console 却安静得可怕——这是本关最高频的求助。别急着重写代码，先想清楚观测信号的传递链：**观测点发事件 → ObservationRegistry 转发 → Handler 收下打日志**。三环任何一环断了，表现都是"看不见"；排查就按这条链从前往后过，一层一层排：

**第 1 层｜事件发了吗——Registry 存在吗（autoconfigure 层）**

pom 里没引 `spring-boot-starter-actuator`（或被误删）时，容器里没有 `ObservationRegistry` Bean。后果不是启动失败，而是更隐蔽的：OpenAiChatModel 自动装配的字节码实证（spring-ai-autoconfigure-model-openai 2.0.0）——Registry 经 `ObjectProvider.getIfUnique(Supplier)` 获取，**无 Bean 时兜底为 `ObservationRegistry.NOOP` 空注册表**（javap 实证合成 lambda 内 `getstatic ObservationRegistry.NOOP`）。应用照常启动、对话照常工作，但所有事件发进了 no-op——**发了等于没发**。
✅ 一眼验证：`curl http://localhost:8081/actuator/health`——返回 404 就是 actuator 没在，回 0.4 补依赖。

**第 2 层｜事件有人收吗——Handler 挂上了吗（接入层）**

Registry 活着，但 0.2.2 的 `ObservationContextHandler` 没落进工程或没生效，表现为"HTTP 启动日志有、观测日志全无"。最常见的三种没生效：
- 类不在 `demo.demo01` 及其子包下——启动类组件扫描扫不到，`@Configuration` 白挂；
- 四个 Bean 方法抄漏了某一个——那一类 Context 就没人认领；
- `supportsContext` 的 `instanceof` 判错了类型——Handler 收到**所有**事件却全数拒收，console 照样安静。
✅ 一眼验证：文件路径是 `src/main/java/demo/demo01/config/ObservationContextHandler.java`、类上 `@Configuration` 在、四个 Bean 方法一个不少、四个 `instanceof` 与四类 Context 一一对应。

**第 3 层｜收了为什么没显示——日志级别（显示层）**

Handler 确实在跑，输出却被日志级别滤掉了。两处高发：回调里手滑写成 `log.debug`（Boot 默认 root 级别是 INFO，debug 直接被吞）；或 `application-demo01.yaml` 里调高过级别（如 `logging.level.root: WARN`）。
✅ 一眼验证：确认四个回调里都是 `log.info`；必要时在 `application-demo01.yaml` 显式补 `logging.level.demo.demo01: info`。

三连排查小结（按"发送方 → 接收方 → 显示方"顺序过）：

| 现象 | 最可能断点 | 一眼验证动作 |
|---|---|---|
| `/actuator/health` 打出 404 | 第 1 层：actuator 缺失，Registry 兜底成 NOOP | 回 0.4 补依赖再启动 |
| health 正常、观测日志全无 | 第 2 层：Handler 未挂/扫不到/全拒收 | 核对文件路径、`@Configuration`、Bean 与 `supportsContext` |
| Handler 断点确认在跑，console 却无输出 | 第 3 层：日志级别过滤 | 改回 `log.info`，必要时显式声明 `logging.level.demo.demo01: info` |

三环都对上，0.8 的 T1 观测计数一定会出现。

## 0.8 用 Postman 测试：接口级测试用例

| 项 | 内容 |
|---|---|
| 方法 | `GET` |
| URL | `http://localhost:8081/demo01/chat?prompt=现在几点了？给今天的巡检记录写个带时间戳的开头` |
| Headers | 无特殊要求 |

**预期现象**：

1. Postman 返回一段自然语言结论，**时间部分是真实系统时间**（非模型幻觉）；
2. **IDEA console 打出多段观测文本**，按事件名你会看到（事件名经 javap 字节码实证）：
   - `name='http.server.requests'`（HTTP 入口观测）
   - `name='spring.ai.chat.client'`（ChatClient 编排层，**全程恰好 1 个**）
   - `name='gen_ai.client.operation'`（ChatModel 层，第 1 次 LLM 往返，带 `gen_ai.*` 标签与 prompt 内容）
   - `name='spring.ai.tool'`（工具调用，标签里有工具名 `getCurrentTime` 与结果时间戳）
   - 再一段 `gen_ai.client.operation`（第 2 次 LLM 往返，拿工具结果生成结论）
3. 把 prompt 换成不含时间诉求的闲聊（如"你好"），对比发现**没有 tool 观测、`gen_ai.client.operation` 也只剩 1 个**——LLM 没决定调工具时，观测如实反映。

**这几行 console 输出就是本篇的全部目标**：Agent 的"思考（LLM）→ 决策（选工具）→ 行动（执行）→ 总结（再调 LLM）"每一步都被框架观测点捕获了。

### 0.8.1 接口级测试用例（curl 可复现，观测计数断言）

三个用例覆盖"有工具/无工具/对照"三条路径。逐条 curl 后对照右侧断言，全部命中即本关验收通过：

| # | 用例 | curl 命令 | 响应断言 | 日志断言（各类观测触发次数） |
|---|---|---|---|---|
| T1 | 时间诉求（走工具） | `curl 'http://localhost:8081/demo01/chat?prompt=现在几点了？给今天的巡检记录写个带时间戳的开头'` | 含**当前系统时间**（与 `date '+%F %T'` 一致，证明非幻觉） | `http.server.requests`=1、`spring.ai.chat.client`=1、`gen_ai.client.operation`=**2**、`spring.ai.tool`=**1**（工具名 `getCurrentTime`） |
| T2 | 闲聊（不走工具） | `curl 'http://localhost:8081/demo01/chat?prompt=你好'` | 正常回复，无时间戳诉求 | `http.server.requests`=1、`spring.ai.chat.client`=1、`gen_ai.client.operation`=**1**、`spring.ai.tool`=**0** |
| T3 | 重复 T1（计数可复现） | 再次执行 T1 的 curl | 再次含新的系统时间 | 各事件计数与 T1 完全相同——观测计数稳定，是 07 关做 Token 指标治理的前提 |

若已注册 0.2.2 的 `ObservationContextHandler`，T1 还应打出中文日志各就各位：`开始工具调用…/工具调用结束…` **1 组**、`开始调用模型…` **2 次**（其中第 1 次的响应是 `模型响应（工具调用）：…`、第 2 次是文本回答）、`本次问答结束…` **1 行**、`Advisor 执行结束…` 若干行——工具 : 模型 : 问答 = 1 : 2 : 1 的数量比正是 0.2.1"外层套内层"心智模型的实测印证。

**用例设计说明**：T1/T2 是一组**对照实验**——唯一变量是"LLM 是否决定调工具"，其余全同；观测计数的差异（tool 0↔1、往返 1↔2）让你亲眼确认**观测不撒谎**。这也是后面所有关卡的验证基调：每引入一个新观测行为，先用接口调用制造对照，再用事件计数断言。

### 0.8.2 第一次看不懂输出很正常：控制台观测文本的阅读姿势

T1 跑完，console 一口气滚出几百行，每段都是密密麻麻的 `key=value`——初学者最常见的反应是"这什么天书"，然后默默关掉窗口放弃。先给你吃颗定心丸：**本关不需要你逐行读懂它**，会用"三步扫描法"读出骨架就达标：

1. **先扫事件名**：在输出里搜 `name='`，把出现的每种事件名数一遍（`http.server.requests` / `spring.ai.chat.client` / `gen_ai.client.operation` / `spring.ai.tool`），再对个数——对上 0.8.1 的计数断言（1 + 1 + 2 + 1），说明观测点全在发事件，骨架就拿到了；
2. **再扫关键 kv**：只挑关心的字段读——`gen_ai.client.operation` 段里找 Prompt 原文与 Token 用量，`spring.ai.tool` 段里找工具名与返回的时间戳，其余字段**先当不存在**；
3. **最后看出现顺序**：stop 类输出按"工具 → 模型 → Advisor → ChatClient"由内向外打（0.2.2 的闭合顺序），start/stop 交替出的层次感就是 0.2.1"外层套内层"心智模型的直观形状。

剩下那些读不懂的字段——线程名、时间戳格式、日志框架自带的壳——与观测本体无关，不必强迫症发作。真正的"逐行读懂 + span 树"是下一关的正事：console 文本只是观测的**文字转写**，它背后的树形结构与一次观测的完整生命周期，下一篇专门拆。
「想深入？→ [教程 13-Observation可观测/01-读懂输出：span树与观测生命周期]」

## 0.9 本关沉淀

- Spring AI 2.0 已埋好五类观测点，你只需注册 Handler 消费；
- 每类 Context 一个类型化 `ObservationHandler<T>` Bean，收拢在 `ObservationContextHandler`（`@Slf4j` 中文日志）；Actuator 提供 `ObservationRegistry`；
- `spring.ai.*.observations.*` 配置键门控的是内容向 span 属性/后端的**导出出口**，本地 console 观测不依赖它们，学习期全关（要接后端时再开，全键版见 11 关、脱敏见 04 关）；
- **ChatClient 层观测（`spring.ai.chat.client`，一次请求 1 个）与 ChatModel 层观测（`gen_ai.client.operation`，一次往返 1 个）是外层套内层**——前者管审计与总耗时，后者管 Token 与成本。

**下一关**：这些输出每一行什么意思？`Observation.Context` 是什么？→ [教程 13-Observation可观测/01-读懂输出：span树与观测生命周期]

## 0.10 企业级应用场景

> **本节做什么**：前文把"看见 Agent"的最小闭环建成了——四类 Context 在哪个阶段执行、`ObservationHandler` 怎么接（§0.2）、Actuator 怎么供 `ObservationRegistry`（§0.4）、跑起来怎么验收（§0.7-§0.8）。这些都是**机制**；本节把它们装进真实企业的业务现场：**新服务接入观测的第一天**——SaaS 平台、客服系统、内部工具平台的第一天都做同一件事："上线前先看见 Agent 在干什么"。六个 demo 把六种第一天就交得出的验收物（观测计数验收 / 工具留痕审计 / 走不走工具对照 / Token 总账 / 接入自检 / 闭合顺序账本）跑出真实输出。与 §0.11 的分工：那边回答"这类业务要不要用 console 观测"的选型判断题，本节回答"决定接入之后，观测第一天在各行业怎么落"的行业现场题。
>
> **零真实 LLM 声明**：六个场景的"模型行为"由剧本化桩模型扮演（桩 = 替身对象，替我们固定模型行为；桩外的 ChatClient、advisor 链、工具循环、四类 Context 全是框架真件），观测打点与控制台输出全是确定性逻辑——每个 demo 照抄即可独立运行，输出可逐字复现（本批两次冷启动比对一致）。

### 0.10.1 场景速查总表（按行业）

| 行业/业务线 | 现场：接入观测的第一天 | 卡点：为什么"加几行 System.out.println"不够 | 落点：本篇哪个机制接住 |
|---|---|---|---|
| SaaS 平台·新 Agent 服务 | 研发说"Agent 接好了"，验收人没法核对它真会调工具、真走两轮 | println 散落业务代码里当不了验收物；人工盯屏没有"过/不过"的判定标准 | 观测计数断言：chatClient : chatModel : tool = 1 : 2 : 1（§0.8.1，场景一） |
| 客服系统·工单 Agent | 客诉回放要答"那天工具带了什么参数、返回了什么" | println 与请求无身份关联，并发一高就认不出谁是谁（§0.1.1 三差距） | `ToolCallingObservationContext` 名/参/果三件套留痕（§0.2.2，场景二） |
| 内部工具平台·多业务 Agent | 十几个 Agent 各自接入，"到底走没走工具"各说各话 | 只看回复文本猜不出内部路径，验收退化成"看起来有日志" | T1/T2 对照实验 + 计数差异断言（§0.8.1，场景三） |
| 全行业·成本对账第一天 | 老板问"一次问答花多少钱"，没人答得出 | ChatClient 层观测没有用量字段；只数请求数算不出 Token | ChatModel 层逐轮 Usage 取数再相加（§0.2.1/§0.2.2，场景四） |
| 平台工程·观测接入自检 | 新服务报"接了观测没输出"，平台组逐个人肉猜断点 | 三环断点（Registry/Handler/日志级）症状一模一样，都是 console 安静 | 三连排查接口化：doctor 自检端点（§0.7.1，场景五） |
| 研发效能·链路行为回归 | 升级 Spring AI / 改链路配置后，内部行为变了没人发现 | 日志还在，但"先后顺序变了"没有可机读凭据 | 观测事件顺序账本逐字断言（§0.2.2 闭合顺序，场景六） |
| 金融·问答留痕合规 | 合规要"模型收到了什么原文"，又不敢随手归档 | 内容出口有合规开关，默认全关；乱打开有 PII 风险 | `spring.ai.chat.observations.log-prompt` 门控日志出口（§0.6；打开前先做 04 关脱敏） |
| 医疗·诊断助手阶段核对 | 一次问答到底几轮模型往返——多一轮都算行为变更 | 往返数藏在框架内部，黑盒数不出来 | ChatModel 层观测数 = LLM 往返数（§0.2.1） |
| 电商·大促前压测 | 压测时想确认"每个请求走的真实内部路径" | 高并发下 println 互相穿插，认不出哪两行是同一次请求 | 观测事件天然父子嵌套，由 Registry 统一转发（§0.1.1/§0.2.2） |
| 物流·轨迹查询 Agent | LLM 传给工具的单号常被截断/编造，要一眼看出传错 | 参数混在一行字符串里靠肉眼抠 | `getToolCallArguments()` 原文留痕（§0.2.2） |
| 教育·Agent 课堂实验台 | 学生要亲眼看到"思考→决策→行动→总结"四阶段 | 讲概念没有实物可看，第一课就劝退 | console 观测文本 + 三步扫描法（§0.8.2） |
| 游戏/内容·人设问答 | 想确认"没调工具的闲聊"真没走工具（幻觉风险面） | 无对照基线，"没走"只是口头承诺 | 闲聊对照：tool=0、往返=1（§0.8.1，场景三的另一半） |
| 运营商·客服质检抽样 | 质检从"人听录音"升级为"机器看工具调用对不对" | 录音听不出工具传错参、返回空值 | 工具留痕三件套做质检凭据（同场景二落点） |
| HR/值班·上线值班手册 | 值班同学遇"机器人答错"，不知道第一步看哪 | 排查靠重试碰运气，没有按层排查的固定动作 | 按"发送方→接收方→显示方"三层排查表（§0.7.1） |
| 全行业·无链路身份期的最小留痕 | tracing 还没接，先要一份"谁在什么时候干了什么"的凭据 | println 无结构、无关联、无开关与采样（§0.1.1 三差距） | Handler 挂 Registry：零侵入、可开关、可采样（§0.1.1 收发室类比） |

### 0.10.2 重点场景 × 基础 demo：照抄就能跑

六个落地形态共用同一个 demo 工程：场景一到场景六各一条 curl（doctor 不经过模型，其余五条各触发一次真实客户端栈调用），全部走 HTTP、一个 Boot 应用一次冷启全跑完。全部场景**零真实 LLM 调用**：观测打点、计数、留痕、顺序是纯确定性逻辑，输出可逐字复现；"模型行为"由剧本化桩模型扮演，桩外的客户端栈（advisor 链、消息封装、工具循环）全是真的。六个场景的响应全部取自**快照差值**（问一次前记账本下标、问完取增量）：不依赖请求顺序与冷启动次数，重启即复现、重跑顺序不影响输出。

> **demo 工程约定（四处逐字自洽）**：包根 `test.test160`、启动类 `ApplicationTest160`、路由前缀 `/test160/**`、profile 名与配置文件名 `application-test160.yaml` 逐字一致；工程号本身可以换（本篇 = **test160**），自洽不能破。端口写 `0` 由系统随机分配——启动日志出现 `INFO Netty started on port 50955 (http)` 后，执行 `export PORT=50955`，下文 curl 统一用 `http://localhost:$PORT/...`（50955 是本批实跑值，你的端口几乎必然不同，以你的启动日志为准；同一台机器可同时跑多个 demo 工程互不抢端口）。console 还做了一处小配置（yaml 里 `logging.pattern.console: "%p %msg%n"`）：把时间戳/线程名从输出里去掉，观测日志才能与预期原文**逐字**对照——它只影响显示格式，不影响观测本体。

骨架目录树（六个场景共用这一个工程）：

```text
test160/
├── pom.xml                                            # 场景一给出全文:Boot 4.1 parent + Spring AI BOM + webflux + actuator + client-chat
└── src/main/
    ├── java/test/test160/
    │   ├── ApplicationTest160.java                    # 启动类:挂 profile test160(骨架节给出全文)
    │   ├── config/
    │   │   ├── AgentStackConfig.java                  # 场景一:桩模型 Bean + 架在桩上的 ChatClient(挂真 Registry 与工具循环)
    │   │   ├── ObservationRadioConfig.java            # 场景一:「收音机」四类 Context 各一个类型化 Handler Bean
    │   │   └── ProbeCountHandler.java                 # 场景五:探针 Handler,只认领 doctor.probe 一个观测名
    │   ├── controller/
    │   │   ├── AcceptanceController.java              # 场景一:上线验收——观测计数 1:2:1 断言端点
    │   │   ├── AuditController.java                   # 场景二:工具参数留痕审计端点
    │   │   ├── ContrastController.java                # 场景三:走工具 vs 闲聊对照端点
    │   │   ├── TokenLedgerController.java             # 场景四:Token 逐轮用量与总账端点
    │   │   ├── ObservationDoctorController.java       # 场景五:三连自检 doctor 端点
    │   │   └── OrderController.java                   # 场景六:观测事件顺序账本端点
    │   ├── service/
    │   │   ├── AgentAskService.java                   # 场景一:六端点共用的「问一次」执行器(快照差值取本请求观测)
    │   │   └── ObservationLedger.java                 # 场景一:观测账本——Handler 写入,Controller 快照读出
    │   ├── stub/
    │   │   └── FakeChatModel.java                     # 场景一:剧本化桩模型(零真实 LLM,观测行为与真模型同构)
    │   └── tool/
    │       └── TicketStatusTool.java                  # 场景一:@Tool 工单状态查询(客服 Agent 的"行动"环节)
    └── resources/
        └── application-test160.yaml                   # profile 配置(骨架节给出全文)
```

工程 pom.xml 全文（新建工程第一步；BOM 管理 Spring AI 2.0.0 全家桶版本）：

```xml
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 https://maven.apache.org/xsd/maven-4.0.0.xsd">
    <modelVersion>4.0.0</modelVersion>

    <groupId>test</groupId>
    <artifactId>test160</artifactId>
    <version>1.0-SNAPSHOT</version>

    <!-- Boot 4.1 parent:统一依赖版本与 Java 21 编译基线,六个场景共用这一个工程 -->
    <parent>
        <groupId>org.springframework.boot</groupId>
        <artifactId>spring-boot-starter-parent</artifactId>
        <version>4.1.0</version>
        <relativePath/>
    </parent>

    <properties>
        <java.version>21</java.version>
        <spring-ai.version>2.0.0</spring-ai.version>
    </properties>

    <!-- Spring AI BOM:2.0.0 全家桶版本管理,下面的依赖一律不写版本号 -->
    <dependencyManagement>
        <dependencies>
            <dependency>
                <groupId>org.springframework.ai</groupId>
                <artifactId>spring-ai-bom</artifactId>
                <version>${spring-ai.version}</version>
                <type>pom</type>
                <scope>import</scope>
            </dependency>
        </dependencies>
    </dependencyManagement>

    <dependencies>
        <!-- WebFlux 栈:六个场景的 HTTP 出口全在这一个容器里(响应式栈,非 MVC) -->
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-webflux</artifactId>
        </dependency>
        <!-- Actuator:观测的钥匙——自动装配 ObservationRegistry,四类 Context 的事件才有真实总线可发 -->
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-actuator</artifactId>
        </dependency>
        <!-- Spring AI 客户端栈:ChatClient + advisor 链 + 桩模型所在 ChatModel SPI,BOM 管版本 -->
        <dependency>
            <groupId>org.springframework.ai</groupId>
            <artifactId>spring-ai-client-chat</artifactId>
        </dependency>
    </dependencies>

    <build>
        <plugins>
            <!-- 六个场景都是 HTTP 出口:打成可执行 jar 直接跑 Boot 应用 -->
            <plugin>
                <groupId>org.springframework.boot</groupId>
                <artifactId>spring-boot-maven-plugin</artifactId>
            </plugin>
        </plugins>
    </build>
</project>
```

profile 配置全文（无关自动配置全部关掉，上下文才起得来；exclude 的类不在 classpath 时 Boot 静默忽略，不报错）：

```yaml
server:
  port: 0        # 随机端口:启动日志出现 Netty started on port <端口> 后取实际值,禁止写死 8081(同机多 demo 不抢端口)
logging:
  pattern:
    console: "%p %msg%n"   # 控制台只留级别与消息:观测输出与预期原文逐字对照,不被时间戳/线程名干扰
spring:
  autoconfigure:
    exclude:
      # 本 demo 不连数据库/Redis,也刻意不用真实模型供应商(模型由桩替身扮演)——
      # 把无关自动配置关掉,上下文才起得来;exclude 的类不在 classpath 时 Boot 静默忽略,不报错
      - org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceInitializationAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration
      - org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration
      - org.springframework.boot.data.redis.autoconfigure.DataRedisReactiveAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiChatAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiEmbeddingAutoConfiguration
```

启动类全文：

```java
// test/test160/ApplicationTest160.java —— 启动类:挂 profile test160,与 application-test160.yaml 逐字自洽
package test.test160;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication   // 组件扫描覆盖 test.test160 全部子包:config/controller/service/stub/tool 全被收进来
public class ApplicationTest160 {
    // main 只做两件事:挂 profile、启动——启动类里不写业务,可运行的最小入口就是最好的入口
    public static void main(String[] args) {
        // 用代码方式挂 profile 而非写进 yaml:profile 名与配置文件名互为镜像,谁也不会漏。
        // 这样 yaml 里的 server.port: 0 等键只在 test160 profile 生效,不污染同一工程里的其他 demo
        SpringApplication app = new SpringApplication(ApplicationTest160.class);
        app.setAdditionalProfiles("test160");
        app.run(args);
    }
}
```

**场景一：SaaS 平台·新 Agent 上线前验收——观测计数 1 : 2 : 1 不达标不放行**

**业务现场**：SaaS 平台新接一个客服 Agent，验收人只有一句话需求——"证明它真会调工单工具、真用两轮把答案汇总出来"。研发口头保证不算数，验收要的是机器能判定的凭据。**痛点**：println 打一屏幕文本不是验收物——没有"过/不过"；人工盯屏更没法回归（难道每次发版盯一遍？）。**落点**：§0.8.1 的观测计数断言——ChatClient 层恰好 1 个、ChatModel 层 2 个（两轮往返）、tool 层 1 个，计数对了才放行。**设计要点**：收音机（四类 Handler，§0.2.2 同款结构）把每类观测写进账本；「问一次」执行器用快照差值取本请求增量；验收结论由控制器对计数做布尔断言，`passed=false` 就是不放行。

先看这次验收要跑通的完整交互（事件名全部来自场景六的实测流水）：

```mermaid
sequenceDiagram
    participant FE as 验收人（curl）
    participant AC as AcceptanceController
    participant SVC as AgentAskService
    participant CC as ChatClient
    participant TCA as ToolCallingAdvisor
    participant CM as FakeChatModel（桩）
    participant TL as TicketStatusTool
    FE->>AC: GET /test160/agent/acceptance
    AC->>SVC: ask(工单问题)
    SVC->>CC: prompt().user(...).call()
    Note over CC: chatClient:start（一次请求恰好 1 个）
    CC->>TCA: 顾问链进入工具循环
    Note over TCA: advisor:start:Tool Calling Advisor
    TCA->>CM: 第 1 轮 LLM 往返
    Note over CM: advisor:start:call → chatModel:start/stop
    CM-->>TCA: tool_calls：决定调 ticketStatus
    TCA->>TL: ticketStatus("TCK-20261121-006")
    Note over TL: tool:start/stop:ticketStatus
    TL-->>TCA: 工单状态文本
    TCA->>CM: 第 2 轮 LLM 往返（带工具结果）
    Note over CM: advisor:start:call → chatModel:start/stop
    CM-->>TCA: 汇总文字答复
    Note over TCA: advisor:stop:Tool Calling Advisor
    Note over CC: chatClient:stop（外层观测最后闭合）
    CC-->>SVC: 最终答案
    SVC-->>AC: AskReport（计数 1 : 2 : 1）
    AC-->>FE: 200 JSON（passed=true）
```

这张图讲一遍观测事件的发生顺序：ChatClient 观测在最外层开场、最后闭合；工具循环顾问包住两轮 LLM 往返，每轮各有一段 ChatModel 观测；工具观测夹在两轮之间（2.0 的工具循环跑在 advisor 层）。计数断言 1 : 2 : 1 就是这张图的行数账。

第一步，客服 Agent 的"行动"环节——一个 @Tool 工具（不挂 `@Component`，经 `ToolCallbacks.from(new ...)` 注册）：

```java
// test/test160/tool/TicketStatusTool.java —— @Tool 工单状态查询:客服 Agent 的"行动"环节
// 不挂 @Component:工具对象经 ToolCallbacks.from(new ...) 注册进 ChatClient 的 defaultTools
package test.test160.tool;

import org.springframework.ai.tool.annotation.Tool;

public class TicketStatusTool {

    /**
     * 返回值是固定文案:工具的"执行结果"由 demo 定死,确定性才谈得上逐字对照。
     * 参数名 ticketId 依赖 -parameters 编译开关(Boot parent 默认已开),改名要同步剧本里的入参 JSON
     */
    @Tool(description = "按工单号查询客服工单的当前处理状态")
    public String ticketStatus(String ticketId) {
        return "工单 " + ticketId + " 当前状态：处理中，负责人：客服小艾，优先级：P2";
    }
}
```

第二步，剧本化桩模型——零真实 LLM 的结构保证（`ChatModel` 唯一 abstract 方法是 `call(Prompt)`，javap 实证 spring-ai-model 2.0.0；观测包裹与 OpenAiChatModel 2.0.0 源码同构）：

```java
// test/test160/stub/FakeChatModel.java —— 剧本化桩模型:替身替我们固定"模型行为",桩外全是真的
// 只覆写 ChatModel 唯一抽象方法 call(Prompt)(javap 实证 spring-ai-model 2.0.0)与 getOptions()。
// 剧本:用户话里带"工单"→ 第 1 轮发 tool_calls 决定调工具;带工具结果回来 → 第 2 轮汇总文字答复;
//      其余话 → 不调工具直接答复。观测层面与真模型完全同构:每轮 call 都包一层 ChatModel 观测,
//      事件名同为 gen_ai.client.operation,Token 用量由剧本定死(确定性,可逐字复现)
package test.test160.stub;

import java.util.List;

import io.micrometer.observation.ObservationRegistry;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.observation.ChatModelObservationContext;
import org.springframework.ai.chat.observation.ChatModelObservationDocumentation;
import org.springframework.ai.chat.observation.DefaultChatModelObservationConvention;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.DefaultToolCallingChatOptions;
import tools.jackson.databind.json.JsonMapper;

public class FakeChatModel implements ChatModel {

    /** 注入容器里那支真 ObservationRegistry:桩发出的模型观测才进真总线,四类 Handler 才收得到 */
    private final ObservationRegistry registry;

    /** Jackson 3 映射器:工具入参 JSON 由 record 序列化产出(线格式),不手写 JSON 字符串 */
    private final JsonMapper mapper = JsonMapper.builder().build();

    /** registry 由装配方传入:桩自己不取 Bean,保持"可脱离容器单测"的纯度 */
    public FakeChatModel(ObservationRegistry registry) {
        this.registry = registry;
    }

    /** 桩模型"自己决定要不要调工具"的剧本开关:话里带"工单"才走工具路径,其余直接答复 */
    @Override
    public ChatResponse call(Prompt prompt) {
        // 每进一次 call 就是一轮 LLM 往返:观测包裹写在 call 里而不是剧本里,
        // 这样"几轮往返产生几个观测"由真实调用次数决定,计数断言才有意义
        // 与 OpenAiChatModel 2.0.0 同构:每轮 LLM 往返包一层 ChatModel 观测(start→执行→stop),
        // 响应在 supplier 里 set 进 Context——onStop 阶段 Handler 才能读到文字与 Token 用量
        ChatModelObservationContext obsContext = ChatModelObservationContext.builder()
                .prompt(prompt)
                .provider("fake")                     // 标签里的供应商位:桩就是桩,如实叫 fake
                .build();
        ChatModelObservationDocumentation.CHAT_MODEL_OPERATION
                // 首参传 null = 不挂自定义 Convention,走 DefaultChatModelObservationConvention(框架默认口径)
                .observation(null, new DefaultChatModelObservationConvention(), () -> obsContext, this.registry)
                .observe(() -> {
                    ChatResponse response = scriptedResponse(prompt);
                    obsContext.setResponse(response);  // 响应侧信息 stop 前写入,与真模型行为一致
                    return response;
                });
        return obsContext.getResponse();
    }

    /** 返回可装工具的选项基座:ChatClient 组装请求时以它为底座 mutate,defaultTools 的工具回调
     *  才会被并进 ToolCallingChatOptions,工具循环顾问(ToolCallingAdvisor)才接管执行 */
    @Override
    public ChatOptions getOptions() {
        return DefaultToolCallingChatOptions.builder().build();
    }

    /** 剧本正文:按"最后一条消息是谁"判轮次,全程确定性,重启即复现 */
    private ChatResponse scriptedResponse(Prompt prompt) {
        List<Message> instructions = prompt.getInstructions();
        Message last = instructions.get(instructions.size() - 1);
        // 第 2 轮:工具结果已回来(最后一条是 ToolResponseMessage),汇总成文字答复
        if (last instanceof ToolResponseMessage) {
            AssistantMessage summary = new AssistantMessage(
                    "工单 TCK-20261121-006 已答复：当前处于处理中，负责人客服小艾，无需重复提交。");
            return respond(summary, 58, 21);
        }
        String userText = last instanceof UserMessage um ? um.getText() : String.valueOf(last);
        // 第 1 轮:话里带"工单"→ 剧本替模型做"决定调工具"这个动作,发 tool_calls 而非文字。
        // 判据用 contains 而非全等:与真模型"听懂意图才调工具"的形态同构,又保持确定性
        if (userText.contains("工单")) {
            AssistantMessage.ToolCall call = new AssistantMessage.ToolCall(
                    // 四参构造(id/type/name/arguments):arguments 必须是合法 JSON,工具执行器要反序列化它
                    "call_001", "FUNCTION", "ticketStatus", argumentsJson());
            AssistantMessage decision = AssistantMessage.builder()
                    .content("")                       // 工具轮 content 是空串:协议层的正常表现(§0.2.2 实测)
                    .toolCalls(List.of(call))
                    .build();
            return respond(decision, 12, 8);
        }
        // 闲聊路径:不调工具,单轮直接答复
        AssistantMessage chat = new AssistantMessage("你好，我是值班客服助手，工单进度随时可以帮你查。");
        return respond(chat, 9, 15);
    }

    /** 组装带 Token 用量的响应:用量数字由剧本定死,是确定性演示数据,不是真实计量 */
    private ChatResponse respond(AssistantMessage message, int promptTokens, int completionTokens) {
        ChatResponseMetadata metadata = ChatResponseMetadata.builder()
                // DefaultUsage(Integer,Integer):prompt/completion 两个数——真模型从账单头来,桩从剧本来
                .usage(new DefaultUsage(promptTokens, completionTokens))
                .build();
        return new ChatResponse(List.of(new Generation(message)), metadata);
    }

    /** 工具入参 JSON:由 record 经映射器序列化产出(线格式字段生成方式=record+Jackson,不手写字面量) */
    private String argumentsJson() {
        return mapper.writeValueAsString(new TicketQuery("TCK-20261121-006"));
    }

    /** 工具入参契约 record:序列化后即发给工具执行器的 arguments 线格式 */
    public record TicketQuery(String ticketId) {
    }
}
```

> **桩的两个真实 API 细节**（javap 实证，首次出现给一行规格）：① `ChatModel.getOptions()` 是 default 方法（返回 `ChatOptions`）——ChatClient 组装请求时以模型的 `getOptions().mutate()` 为**底座**，`.defaultTools(...)` 注册的工具回调只有在底座是 `ToolCallingChatOptions` 时才会被并入（spring-ai-client-chat 2.0.0 DefaultChatClientUtils 源码实证），所以桩覆写它返回 `DefaultToolCallingChatOptions.builder().build()`；② 工具循环由 `ToolCallingAdvisor`（spring-ai-client-chat 2.0.0，链上自动注册的唯一 `ToolAdvisor`）驱动：每轮检查响应 `hasToolCalls()`，是则经 `ToolCallingManager.executeToolCalls(...)` 执行工具、带着结果进入下一轮——桩只要"第 1 轮发 tool_calls、第 2 轮发文本"，两轮循环、工具观测就全是真的。

第三步，装配——桩模型 Bean + 架在桩上的 ChatClient（观测总线与工具执行器都挂容器那支真 Registry）：

```java
// test/test160/config/AgentStackConfig.java —— Agent 装配:桩模型 Bean + 架在桩上的 ChatClient
// 客户端栈(advisor 链、消息封装、工具循环)全是真的,只有"模型行为"由桩扮演:
// ChatClient 用五参 builder 显式传入容器 ObservationRegistry 与观测版 ToolCallingManager,
// 保证 ChatClient/ChatModel/Tool 三层观测走同一条真总线——这就是"上线前先看见"的结构保证
package test.test160.config;

import io.micrometer.observation.ObservationRegistry;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.ToolCallingAdvisor;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import test.test160.stub.FakeChatModel;
import test.test160.tool.TicketStatusTool;

@Configuration
public class AgentStackConfig {

    /** 桩是本应用唯一的 ChatModel Bean:yaml 已排除 OpenAI 自动配置,容器里不存在真实供应商——
     *  "零真实 LLM 调用"是结构保证,不靠自觉。手工 @Bean 注册,桩类保持在 stub 包纯净 */
    @Bean
    public FakeChatModel fakeChatModel(ObservationRegistry registry) {
        return new FakeChatModel(registry);
    }

    /** ChatClient 架在桩上:registry 挂进客户端观测与工具观测,工具循环顾问
     *  (ToolCallingAdvisor,链上自动注册的唯一 ToolAdvisor)拿它执行 @Tool 并发工具观测 */
    @Bean
    public ChatClient chatClient(FakeChatModel stub, ObservationRegistry registry) {
        ToolCallingManager manager = ToolCallingManager.builder()
                .observationRegistry(registry)     // 工具观测(spring.ai.tool)从这里发进真总线
                .build();
        return ChatClient.builder(stub, registry, null, null,
                        ToolCallingAdvisor.builder().toolCallingManager(manager))
                .defaultTools(ToolCallbacks.from(new TicketStatusTool()))   // @Tool 对象转回调并挂默认工具
                .build();
    }
}
```

第四步，观测账本——Handler 往里写、Controller 快照读出（保序容器 + 增量切片，输出与请求顺序、冷启动次数无关）：

```java
// test/test160/service/ObservationLedger.java —— 观测账本:Handler 们往里写,Controller 快照式读出
// 快照差值(ask 前记 base 下标,ask 后取增量)让每个场景的响应只含"本请求"的观测,
// 与请求顺序、冷启动次数彻底无关——重复 curl 同一端点,输出逐字相同
package test.test160.service;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import org.springframework.stereotype.Component;

@Component
public class ObservationLedger {

    /** 事件流水:start/stop 逐条追加,格式「层:事件[:名字]」——场景六按它断言闭合顺序 */
    public final List<String> events = new CopyOnWriteArrayList<>();

    /** 工具审计留痕:工具名/入参 JSON/返回值,场景二按它出审计报告 */
    public final List<ToolAudit> toolAudits = new CopyOnWriteArrayList<>();

    /** 模型层逐轮 Token 用量:场景四按它相加得一次问答总消耗 */
    public final List<UsageRound> usageRounds = new CopyOnWriteArrayList<>();

    /** 工具调用的一次完整留痕(name+arguments 在 start 记,result 在 stop 补) */
    public record ToolAudit(String tool, String arguments, String result) {
    }

    /** 一次 LLM 往返的 Token 用量(prompt/completion 各自计数,总账由消费方相加) */
    public record UsageRound(int promptTokens, int completionTokens) {
    }
}
```

第五步，收音机——四类 Context 各一个类型化 Handler Bean（§0.2.2 同款结构），回调里中文日志照打、账本照记：

```java
// test/test160/config/ObservationRadioConfig.java —— 「收音机」:四类 Context 各一个类型化 Handler Bean
// 与 00 关正文的 ObservationContextHandler 同构(supportsContext 认领 + 按需覆写回调),
// 区别只在回调里多写一笔账本——账本是可断言的数据出口,console 是人看的出口,两条腿缺一不可
package test.test160.config;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
// 四个 Context 分属两个 jar:ChatClient/Advisor 在 spring-ai-client-chat,ChatModel/Tool 在 spring-ai-model
// (依赖账本见正文 §0.2.3——观测类跟着能力 jar 走,零新增依赖)
import org.springframework.ai.chat.client.advisor.observation.AdvisorObservationContext;
import org.springframework.ai.chat.client.observation.ChatClientObservationContext;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.observation.ChatModelObservationContext;
import org.springframework.ai.tool.observation.ToolCallingObservationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.util.ObjectUtils;

import test.test160.service.ObservationLedger;
import test.test160.service.ObservationLedger.ToolAudit;
import test.test160.service.ObservationLedger.UsageRound;

/**
 * 四个 Bean 与正文 §0.2.2 一一对应:泛型写具体 Context 类型,回调入参即该类型、免强转;
 * supportsContext 里 instanceof 认领,不认领的事件放行给别的 Handler。
 * console 打印与账本记录并行:人看 console 对预期原文,机器对账本 JSON,两份证据同一事件源。
 * Bean 一旦挂上就会被 Boot 收进 ObservationRegistry(§0.5)——之后所有 Spring AI 观测点自动流经这里
 */
@Configuration
public class ObservationRadioConfig {

    // 不用 @Slf4j 而显式取 Logger:JDK 23+ 默认关闭 classpath 隐式注解处理,lombok 在 mvn 命令行下不生效,
    // 显式 LoggerFactory 是不挑编译环境的写法——中文 log.info 的日志风格与正文完全一致
    private static final Logger log = LoggerFactory.getLogger(ObservationRadioConfig.class);

    /**
     * ① ChatClient:一次业务请求恰好 1 个观测——验收断言用它计数。
     * start/stop 都记:计数数的是 start 行,而"外层观测最后闭合"的顺序断言靠 stop 行(场景六)。
     * 数据去向:events 流水(chatClient:start/stop 两行),场景一的计数与场景六的顺序都取自它
     */
    @Bean
    public ObservationHandler<ChatClientObservationContext> chatClientHandler(ObservationLedger ledger) {
        return new ObservationHandler<>() {
            @Override
            public boolean supportsContext(Observation.Context context) {
                // 每个 Handler 都会收到全量事件,靠这里声明"我只处理这一类"——认领语义(§0.2.2)
                return context instanceof ChatClientObservationContext;
            }

            @Override
            public void onStart(ChatClientObservationContext context) {
                // 一次请求一行 start:后面所有 start 都是它的内层——压轴的 chatClient:stop 与它配对
                ledger.events.add("chatClient:start");
            }

            @Override
            public void onStop(ChatClientObservationContext context) {
                // 整体口径在 stop 打一条:消息条数/是否流式/生效 Advisor 数,请求级审计的最小落点
                log.info("本次问答结束，消息条数：{}，流式：{}，生效 Advisor 数：{}",
                        context.getRequest().prompt().getInstructions().size(),
                        context.isStream(), context.getAdvisors().size());
                ledger.events.add("chatClient:stop");
            }
        };
    }

    /**
     * ② ChatModel:每轮 LLM 往返 1 个观测——逐轮 Token 用量在 stop 时刻取,那时信息最全。
     * 用量挂在 ChatResponse 上,只有这一层拿得到:成本归因必须数这层的观测再相加(§0.2.1)。
     * 数据去向:events 两行(start/stop)+ usageRounds 逐轮一条,场景四的明细账全在这里
     */
    @Bean
    public ObservationHandler<ChatModelObservationContext> chatModelHandler(ObservationLedger ledger) {
        return new ObservationHandler<>() {
            @Override
            public boolean supportsContext(Observation.Context context) {
                return context instanceof ChatModelObservationContext;
            }

            @Override
            public void onStart(ChatModelObservationContext context) {
                // 请求侧信息创建即可取:每轮都打用户输入,两轮日志首尾呼应,一眼看出"这轮在答什么"
                log.info("开始调用模型，用户输入：{}", context.getRequest().getUserMessage().getText());
                ledger.events.add("chatModel:start");
            }

            @Override
            public void onStop(ChatModelObservationContext context) {
                // 响应侧信息 stop 前才写入;metadata/usage 逐层判空——桩每轮都带用量,但防御式取值是纪律
                var response = context.getResponse();
                if (response != null && response.getMetadata() != null
                        && response.getMetadata().getUsage() != null) {
                    var usage = response.getMetadata().getUsage();
                    // 逐轮记账:总账由消费方相加,Handler 只管如实记每一轮(§0.2.1 外层套内层)
                    ledger.usageRounds.add(new UsageRound(usage.getPromptTokens(), usage.getCompletionTokens()));
                }
                // 工具轮的模型"响应"是 tool_calls 而非文本——content 为空串是协议层正常表现,必须分流打印
                if (!ObjectUtils.isEmpty(response) && !ObjectUtils.isEmpty(response.getResult())) {
                    var output = response.getResult().getOutput();
                    if (output instanceof AssistantMessage am && am.hasToolCalls()) {
                        // 分流打印(§0.2.2 拆过的"假 bug"):不打印 tool_calls 行,工具轮就是一行空响应
                        log.info("模型响应（工具调用）：{}", am.getToolCalls());
                    }
                    else {
                        log.info("模型响应：{}", output.getText());
                    }
                }
                ledger.events.add("chatModel:stop");
            }
        };
    }

    /**
     * ③ 工具:LLM 每决定调一次工具 1 个观测——start 记名字与入参,stop 补结果(此刻才写入)。
     * 名/参/果三件套就是客诉回放的审计凭据:入参在 start 已可取,结果要等工具真跑完(§0.2.2 规格表)。
     * 数据去向:events 两行(名字拼在事件里)+ toolAudits 一条留痕,场景二整节吃的就是它
     */
    @Bean
    public ObservationHandler<ToolCallingObservationContext> toolCallingHandler(ObservationLedger ledger) {
        return new ObservationHandler<>() {
            @Override
            public boolean supportsContext(Observation.Context context) {
                return context instanceof ToolCallingObservationContext;
            }

            @Override
            public void onStart(ToolCallingObservationContext context) {
                log.info("开始工具调用，工具名称：{}，工具参数：{}", context.getToolDefinition().name(),
                        context.getToolCallArguments());
                // start 先落一条 result 为 null 的留痕,stop 时再补结果——留痕的时序与取值时序严格对应
                ledger.toolAudits.add(new ToolAudit(context.getToolDefinition().name(),
                        context.getToolCallArguments(), null));
                ledger.events.add("tool:start:" + context.getToolDefinition().name());
            }

            @Override
            public void onStop(ToolCallingObservationContext context) {
                log.info("工具调用结束，工具名称：{}，工具参数：{}，工具调用结果：{}", context.getToolDefinition().name(),
                        context.getToolCallArguments(), context.getToolCallResult());
                // 本 demo 单工具串行执行:结果补进最近一条 result 还是 null 的留痕(逆序找,嵌套也不怕)
                for (int i = ledger.toolAudits.size() - 1; i >= 0; i--) {
                    ToolAudit audit = ledger.toolAudits.get(i);
                    if (audit.result() == null) {
                        ledger.toolAudits.set(i, new ToolAudit(audit.tool(), audit.arguments(),
                                context.getToolCallResult()));
                        break;
                    }
                }
                ledger.events.add("tool:stop:" + context.getToolDefinition().name());
            }
        };
    }

    /**
     * ④ Advisor:每个 Advisor 各 1 个观测——事件名带 Advisor 名,顺序一目了然。
     * console 只在 stop 打一行(名称+order);账本 start/stop 都记,场景六的顺序断言靠它们。
     * 数据去向:events 每个 Advisor 两行(start/stop 各带名字),advisor 计数也由 start 行数出
     */
    @Bean
    public ObservationHandler<AdvisorObservationContext> advisorHandler(ObservationLedger ledger) {
        return new ObservationHandler<>() {
            @Override
            public boolean supportsContext(Observation.Context context) {
                return context instanceof AdvisorObservationContext;
            }

            @Override
            public void onStart(AdvisorObservationContext context) {
                // 只记 start 不打日志:Advisor 的可见出口留给 stop(名称+order 一起给,少刷屏)
                ledger.events.add("advisor:start:" + context.getAdvisorName());
            }

            @Override
            public void onStop(AdvisorObservationContext context) {
                // order 是排查顾问排序的第一现场:谁在外层谁在内层,数字不会撒谎
                log.info("Advisor 执行结束，名称：{}，order：{}", context.getAdvisorName(), context.getOrder());
                ledger.events.add("advisor:stop:" + context.getAdvisorName());
            }
        };
    }
}
```

第六步，「问一次」执行器——六个场景的共用底座（快照差值在这里算）：

```java
// test/test160/service/AgentAskService.java —— 六个场景共用的「问一次」执行器
// 职责:ask 前给账本记 base 下标,执行一次 ChatClient 调用,ask 后取增量快照拼出 AskReport——
// 报告里的每条观测都属于本请求,重复调用、乱序调用都不影响逐字复现。
// 为什么是服务层而不是各控制器自己做:快照差值只写一次,六个端点才不会各抄一份时序敏感代码;
// 观测读取集中在一处,以后换账本实现(比如换成环形容器)也只动这一个类
package test.test160.service;

import java.util.List;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Service;

import test.test160.service.ObservationLedger.ToolAudit;
import test.test160.service.ObservationLedger.UsageRound;

@Service
public class AgentAskService {

    /** 工单路径的标准问法:话里带"工单"——桩的剧本据此替模型做"调工具"的决定 */
    public static final String TICKET_QUESTION = "查一下工单TCK-20261121-006的处理状态";

    /** 闲聊路径的标准问法:不含工具诉求,桩直接答复——与工单路径构成对照实验 */
    public static final String CHAT_QUESTION = "你好";

    // 问法收拢成常量:六个端点用同一份问题,输出才可跨场景对账;散在各控制器里迟早改漂
    private final ChatClient client;
    private final ObservationLedger ledger;

    /** 构造注入:ChatClient 由 AgentStackConfig 装配,账本是唯一的观测读取通道 */
    public AgentAskService(ChatClient client, ObservationLedger ledger) {
        this.client = client;
        this.ledger = ledger;
    }

    /** 问一次:返回答案 + 本请求的全部观测快照(计数/工具留痕/逐轮 Token/事件顺序) */
    public AskReport ask(String question) {
        // 快照差值三连:ask 前记下标——账本是累加的,切片只取本请求新增的那段
        int eventBase = ledger.events.size();
        int auditBase = ledger.toolAudits.size();
        int usageBase = ledger.usageRounds.size();

        // 真实的客户端栈:advisor 链(含自动注册的工具循环顾问)→ ChatModel → 工具,只有模型是桩
        String answer = client.prompt().user(question).call().content();

        // List.copyOf 固化切片:账本后续再增删不影响已取出的报告(不可变快照)
        List<String> eventSlice = List.copyOf(ledger.events.subList(eventBase, ledger.events.size()));
        List<ToolAudit> auditSlice = List.copyOf(ledger.toolAudits.subList(auditBase, ledger.toolAudits.size()));
        List<UsageRound> usageSlice = List.copyOf(ledger.usageRounds.subList(usageBase, ledger.usageRounds.size()));
        // 计数从事件流水里数出来,不另设计数器:单一事实源,顺序账与计数账永远对得上
        int chatClientCount = (int) eventSlice.stream().filter(e -> e.startsWith("chatClient:start")).count();
        int chatModelCount = (int) eventSlice.stream().filter(e -> e.equals("chatModel:start")).count();
        int toolCallCount = (int) eventSlice.stream().filter(e -> e.startsWith("tool:start:")).count();
        // advisor 计数是"执行次数"不是"链上顾问数":外层 1 次 + 内层每轮 1 次(§0.2.2 两口径勿混)
        int advisorCount = (int) eventSlice.stream().filter(e -> e.startsWith("advisor:start:")).count();
        return new AskReport(question, answer,
                new Counts(chatClientCount, chatModelCount, toolCallCount, advisorCount),
                auditSlice, usageSlice, eventSlice);
    }

    /** 一次问答的完整观测报告:六个场景各自投影其中一部分 */
    public record AskReport(String question, String answer, Counts counts,
                            List<ToolAudit> toolAudits, List<UsageRound> usageRounds, List<String> events) {
    }

    /** 四层观测计数:1:2:1 是工具路径的验收形状(chatClient:chatModel:tool) */
    public record Counts(int chatClient, int chatModel, int toolCall, int advisor) {
    }
}
```

场景一的验收端点——把四层计数与布尔断言一并交出：

```java
// test/test160/controller/AcceptanceController.java —— 场景一:SaaS 平台新 Agent 上线前验收
// 观测计数对不上 1:2:1 就不放行:验收结论是机器断言出来的,不是"看起来有日志"
package test.test160.controller;

import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import test.test160.service.AgentAskService;
import test.test160.service.AgentAskService.AskReport;

/**
 * 上线验收端点:一次请求跑通"工具路径"并当场给出过/不过结论。
 * 验收三口径来自 §0.8.1——chatClient=1(一次业务请求 1 个)、chatModel=2(两轮 LLM 往返)、
 * toolCall=1(工具循环跑了一圈);advisor 计数随版本装配组合浮动,不进断言、只作事实呈现
 */
@RestController
@RequestMapping("/test160")
public class AcceptanceController {

    private final AgentAskService askService;

    /** 只注入执行器:控制器不做观测逻辑,读快照、出结论就是它的全部职责 */
    public AcceptanceController(AgentAskService askService) {
        this.askService = askService;
    }

    /** 问一次工单问题,把四层观测计数与验收判定一并交出 */
    @GetMapping("/agent/acceptance")
    public Map<String, Object> acceptance() {
        AskReport report = askService.ask(AgentAskService.TICKET_QUESTION);
        // LinkedHashMap 保序:JSON 键序即写入序,跨冷启动不漂移(Map.of 键序未定义,禁用)
        Map<String, Object> body = new LinkedHashMap<>();
        // 先给原始证据(问题/答案/计数)再给结论:报告可复核,结论才有说服力
        body.put("question", report.question());
        body.put("answer", report.answer());
        body.put("counts", report.counts());
        Map<String, Object> acceptance = new LinkedHashMap<>();
        // 三项布尔断言逐条给,passed 是合取——哪项 false 一眼定位是哪个口径破了
        acceptance.put("chatClientIs1", report.counts().chatClient() == 1);
        acceptance.put("chatModelIs2", report.counts().chatModel() == 2);
        acceptance.put("toolCallIs1", report.counts().toolCall() == 1);
        // 合取式放最后一键:读 JSON 时先看 passed,再看单项——人工核对顺序与键序一致
        acceptance.put("passed", report.counts().chatClient() == 1 && report.counts().chatModel() == 2
                && report.counts().toolCall() == 1);
        body.put("acceptance", acceptance);
        return body;
    }
}
```

跑起来（一个 Boot 应用一次冷启，六条 curl 依次执行）：

```bash
export PORT=50955
curl -s "http://localhost:$PORT/test160/agent/acceptance"
```

预期输出（单行 JSON 原文，逐字对照）：

```
{"question":"查一下工单TCK-20261121-006的处理状态","answer":"工单 TCK-20261121-006 已答复：当前处于处理中，负责人客服小艾，无需重复提交。","counts":{"chatClient":1,"chatModel":2,"toolCall":1,"advisor":3},"acceptance":{"chatClientIs1":true,"chatModelIs2":true,"toolCallIs1":true,"passed":true}}
```

同一时刻 console 打出的 10 行观测（`%p %msg%n` 格式，逐字对照）：

```
INFO 开始调用模型，用户输入：查一下工单TCK-20261121-006的处理状态
INFO 模型响应（工具调用）：[ToolCall[id=call_001, type=FUNCTION, name=ticketStatus, arguments={"ticketId":"TCK-20261121-006"}]]
INFO Advisor 执行结束，名称：call，order：2147483647
INFO 开始工具调用，工具名称：ticketStatus，工具参数：{"ticketId":"TCK-20261121-006"}
INFO 工具调用结束，工具名称：ticketStatus，工具参数：{"ticketId":"TCK-20261121-006"}，工具调用结果："工单 TCK-20261121-006 当前状态：处理中，负责人：客服小艾，优先级：P2"
INFO 开始调用模型，用户输入：查一下工单TCK-20261121-006的处理状态
INFO 模型响应：工单 TCK-20261121-006 已答复：当前处于处理中，负责人客服小艾，无需重复提交。
INFO Advisor 执行结束，名称：call，order：2147483647
INFO Advisor 执行结束，名称：Tool Calling Advisor，order：-2147483348
INFO 本次问答结束，消息条数：1，流式：false，生效 Advisor 数：2
```

**怎么读这 10 行**（每行都能对回 §0.2.2 的四类 Context）：

1. 第 1-2 行：第 1 轮 ChatModel 观测——"模型响应（工具调用）"正是 `hasToolCalls()` 分流打印：工具轮的 content 是空串，模型的"回答"是 tool_calls（§0.2.2 拆过的"假 bug"）；
2. 第 3 行：内层 Advisor 观测——观测名 `call` 是 `ChatModelCallAdvisor.getName()` 的真实返回值（javap 实证），order 2147483647 = Integer.MAX_VALUE（最内层），每轮往返各打一行；
3. 第 4-5 行：工具观测——名字/参数/结果三件套；结果带 JSON 引号不是 bug：`DefaultToolCallResultConverter` 会把工具返回值序列化成线格式（字符串 → 带引号），观测留的是转换后的原文（场景二展开）；
4. 第 6-7 行：第 2 轮 ChatModel 观测——这次是文本答复；
5. 第 8-9 行：又一行业内层 `call`，加一行外层 Tool Calling Advisor（order −2147483348 = Ordered.HIGHEST_PRECEDENCE + 300，2.0.0 源码常量）——外层顾问包住整个循环、只执行一次，所以只打一行；
6. 第 10 行：ChatClient 层观测收尾压轴——"生效 Advisor 数：2"是链上顾问数（外层工具循环顾问 + 内层模型调用顾问），与 advisor 观测的 **3 个**（按执行次数计：call 两轮 2 次 + 外层 1 次）是两个口径，别混。

失败排查：counts 与 1 : 2 : 1 对不上 → 先过一遍 §0.7.1 三连排查（收音机四个 Bean 抄漏一个是最高频断点）；启动失败报 `ChatModel` 缺 Bean → `AgentStackConfig` 没被组件扫描扫到，确认它在 `test.test160` 包下；`advisor` 计数与 3 不一致 → 正常，该数取决于版本自动装配的顾问组合，验收断言只锁 1 : 2 : 1 三项。

**场景二：客服系统·客诉回放的留痕审计——先看工具三件套**

**业务现场**：客诉工单进来："机器人说我工单挂了，可我没收到任何通知"。处理客诉第一件事不是猜模型，是回放"那天工具带了什么参数、返回了什么"。**痛点**：println 的两行文本没有身份关联（§0.1.1 第二条差距），事后翻日志认不出哪次是那一单。**落点**：`ToolCallingObservationContext` 的 `getToolDefinition().name()` / `getToolCallArguments()` / `getToolCallResult()` 三件套（§0.2.2 规格表）——start 记名字与参数、stop 补结果，结果在 stop 前取是 null，这正是 §0.2.2 实测过的时序。**设计要点**：审计端点只投影账本里的 `toolAudits` 切片；留痕在 Handler 回调里完成，业务代码零侵入。

场景二新增的端点全文（骨架与场景一相同，无新增依赖）：

```java
// test/test160/controller/AuditController.java —— 场景二:客服系统的工具参数留痕审计
// 客诉回放的问题从来不是"答了什么",而是"工具带了什么参数、返回了什么"——三件套一次交齐
package test.test160.controller;

import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import test.test160.service.AgentAskService;
import test.test160.service.AgentAskService.AskReport;

/**
 * 留痕审计端点:返回值只有 toolAudits 一组,每条留痕 = 工具名 + 入参原文 + 返回值原文。
 * 三件套取自 ToolCallingObservationContext(§0.2.2):start 记名与参、stop 补结果,
 * 所以任何一条 result 都保证是"工具真跑完之后"的值——这正是留痕可信的时序保证
 */
@RestController
@RequestMapping("/test160")
public class AuditController {

    private final AgentAskService askService;

    /** 与验收端点同一个执行器:同一套快照差值,投影哪一段由场景决定 */
    public AuditController(AgentAskService askService) {
        this.askService = askService;
    }

    /** 问一次工单问题,交出本请求的全部工具调用留痕 */
    @GetMapping("/agent/audit")
    public Map<String, Object> audit() {
        AskReport report = askService.ask(AgentAskService.TICKET_QUESTION);
        // 只投影 toolAudits:审计报告就该窄——多一个字段都可能是脱敏要补的洞(生产接 04 关)
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("toolAudits", report.toolAudits());
        return body;
    }
}
```

```bash
curl -s "http://localhost:$PORT/test160/agent/audit"
```

预期输出（单行 JSON 原文，逐字对照）：

```
{"toolAudits":[{"tool":"ticketStatus","arguments":"{\"ticketId\":\"TCK-20261121-006\"}","result":"\"工单 TCK-20261121-006 当前状态：处理中，负责人：客服小艾，优先级：P2\""}]}
```

**怎么读**：一条留痕三个字段——工具名 `ticketStatus`、入参原文 `{"ticketId":"TCK-20261121-006"}`、返回值原文。入参里工单号完整无截断，客诉"机器人查错单"当场证伪/证实。返回值最外层的引号是 `DefaultToolCallResultConverter` 的 JSON 序列化产物（字符串返回值 → 带引号的线格式），不是工具方法多打了引号——这正是"观测里看到的是转换后的线格式原文"的活例子。

**场景三：内部工具平台·接入对照实验——闲聊不走工具，计数当场变脸**

**业务现场**：平台接了十几个业务 Agent，平台组要一个统一验收动作："说一句带工具诉求的话、再说一句闲聊，两条路径的观测计数当场对质"。**痛点**：各业务线自己贴的日志口径不一，"没走工具"只是口头承诺；没有对照基线，验收退化成"看起来有日志"。**落点**：§0.8.1 的 T1/T2 对照——唯一变量是"有没有工具诉求"，计数差异（往返 2↔1、工具 1↔0）让观测自己说话。**设计要点**：一个端点连问两句，两条路径的计数并排交出；对照的另一半（闲聊 console 只有 5 行）也逐字给出。

场景三新增的端点全文：

```java
// test/test160/controller/ContrastController.java —— 场景三:内部工具平台的对照实验
// 同一个服务问两句话,唯一变量是"有没有工具诉求"——计数差异证明观测不撒谎
package test.test160.controller;

import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import test.test160.service.AgentAskService;
import test.test160.service.AgentAskService.AskReport;

/**
 * 对照实验端点:两条路径各问一次,响应并排交出。
 * 这是 §0.8.1 T1/T2 对照的自包含版——toolPath 应为 chatModel=2/toolCall=1,
 * chitChatPath 应为 chatModel=1/toolCall=0;差异不对,说明链路或桩剧本被动过
 */
@RestController
@RequestMapping("/test160")
public class ContrastController {

    private final AgentAskService askService;

    /** 注入同一个执行器:对照实验的可信度恰恰来自"两次问法走同一条代码路径" */
    public ContrastController(AgentAskService askService) {
        this.askService = askService;
    }

    /** 工单路径与闲聊路径各问一次,两条路径的计数并排放 */
    @GetMapping("/agent/contrast")
    public Map<String, Object> contrast() {
        Map<String, Object> body = new LinkedHashMap<>();
        // 先问带工具诉求的、再问闲聊的:两条 ask 各自独立取快照,互不污染。
        // 键序即展示序:toolPath 在前 chitChatPath 在后,对照从上往下读
        body.put("toolPath", sideBySide(askService.ask(AgentAskService.TICKET_QUESTION)));
        body.put("chitChatPath", sideBySide(askService.ask(AgentAskService.CHAT_QUESTION)));
        return body;
    }

    /** 对照投影:只保留问题/答案/计数,差异一眼可读 */
    private Map<String, Object> sideBySide(AskReport report) {
        Map<String, Object> view = new LinkedHashMap<>();
        // 刻意不带 toolAudits/usageRounds:对照只看计数,细节各归各的场景,信息密度才立得住
        view.put("question", report.question());
        view.put("answer", report.answer());
        view.put("counts", report.counts());
        return view;
    }
}
```

```bash
curl -s "http://localhost:$PORT/test160/agent/contrast"
```

预期输出（单行 JSON 原文，逐字对照）：

```
{"toolPath":{"question":"查一下工单TCK-20261121-006的处理状态","answer":"工单 TCK-20261121-006 已答复：当前处于处理中，负责人客服小艾，无需重复提交。","counts":{"chatClient":1,"chatModel":2,"toolCall":1,"advisor":3}},"chitChatPath":{"question":"你好","answer":"你好，我是值班客服助手，工单进度随时可以帮你查。","counts":{"chatClient":1,"chatModel":1,"toolCall":0,"advisor":2}}}
```

同一时刻 console 打出的 15 行观测（前 10 行是工单路径、与场景一逐字相同；后 5 行是闲聊路径，逐字对照）：

```
INFO 开始调用模型，用户输入：查一下工单TCK-20261121-006的处理状态
INFO 模型响应（工具调用）：[ToolCall[id=call_001, type=FUNCTION, name=ticketStatus, arguments={"ticketId":"TCK-20261121-006"}]]
INFO Advisor 执行结束，名称：call，order：2147483647
INFO 开始工具调用，工具名称：ticketStatus，工具参数：{"ticketId":"TCK-20261121-006"}
INFO 工具调用结束，工具名称：ticketStatus，工具参数：{"ticketId":"TCK-20261121-006"}，工具调用结果："工单 TCK-20261121-006 当前状态：处理中，负责人：客服小艾，优先级：P2"
INFO 开始调用模型，用户输入：查一下工单TCK-20261121-006的处理状态
INFO 模型响应：工单 TCK-20261121-006 已答复：当前处于处理中，负责人客服小艾，无需重复提交。
INFO Advisor 执行结束，名称：call，order：2147483647
INFO Advisor 执行结束，名称：Tool Calling Advisor，order：-2147483348
INFO 本次问答结束，消息条数：1，流式：false，生效 Advisor 数：2
INFO 开始调用模型，用户输入：你好
INFO 模型响应：你好，我是值班客服助手，工单进度随时可以帮你查。
INFO Advisor 执行结束，名称：call，order：2147483647
INFO Advisor 执行结束，名称：Tool Calling Advisor，order：-2147483348
INFO 本次问答结束，消息条数：1，流式：false，生效 Advisor 数：2
```

**怎么读**：两条路径的 counts 差异就是结论——闲聊路径 chatModel=1、toolCall=0，工具路径 2 和 1。观测不撒谎：桩的剧本只是"替模型做决定"，而计数断言的是框架真实执行出的路径。平台上任何新 Agent 接入，跑一遍这条对照 curl，"走没走工具"就再也不是口头问题。

**场景四：全行业·成本对账第一天——Token 总账必须取 ChatModel 层逐轮相加**

**业务现场**：老板问"一次问答花多少钱"，成本归因的第一天就要能报出"每次问答用了多少 Token"。**痛点**：ChatClient 层观测没有用量字段——只数请求数算不出钱；Usage 挂在 `ChatResponse` 上，只有模型层观测拿得到（§0.2.1 的外层套内层）。**落点**：`ChatModelObservationContext` 的 `getResponse().getMetadata().getUsage()`（§0.2.2 规格表），逐轮取数再相加。**设计要点**：`usageRounds` 账本逐轮记录；总账 = 各轮 promptTokens 之和 + 各轮 completionTokens 之和；demo 的 12/8/58/21 是桩剧本定死的演示数据——真实系统的数字来自模型账单，但"逐轮取数再相加"的口径完全相同。

场景四新增的端点全文：

```java
// test/test160/controller/TokenLedgerController.java —— 场景四:成本归因的 Token 总账
// 用量挂在 ChatResponse 上,只有 ChatModel 层观测拿得到——逐轮取数再相加才是总消耗
package test.test160.controller;

import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import test.test160.service.AgentAskService;
import test.test160.service.AgentAskService.AskReport;

/**
 * Token 总账端点:rounds(往返数) + 逐轮用量 + 三个合计。
 * 输出形状刻意做成"明细在前、合计在后":对账时先核每轮、再看总和,
 * 这也是成本归因报表的最小形态(按租户/按用户聚合前的第一张表)
 */
@RestController
@RequestMapping("/test160")
public class TokenLedgerController {

    private final AgentAskService askService;

    /** 执行器里的 usageRounds 快照就是明细账:控制器只做合计,不再自己数 */
    public TokenLedgerController(AgentAskService askService) {
        this.askService = askService;
    }

    /** 问一次工单问题,逐轮 Token 与总账一并交出(总账 = 各轮相加,这就是 §0.2.1 的外层套内层) */
    @GetMapping("/agent/tokens")
    public Map<String, Object> tokens() {
        AskReport report = askService.ask(AgentAskService.TICKET_QUESTION);
        // 总账必须自己相加:框架不替你合计——工具路径一轮问答有多个模型观测,只取一轮必错账
        int promptTotal = report.usageRounds().stream().mapToInt(r -> r.promptTokens()).sum();
        int completionTotal = report.usageRounds().stream().mapToInt(r -> r.completionTokens()).sum();
        Map<String, Object> body = new LinkedHashMap<>();
        // rounds 放最前:先报"几轮"再报每轮明细——轮数本身就是 §0.2.1 说的行为口径
        body.put("rounds", report.usageRounds().size());
        body.put("usageRounds", report.usageRounds());
        body.put("promptTotal", promptTotal);
        body.put("completionTotal", completionTotal);
        // grandTotal = 两个合计再相加:对账判据是 rounds×2 项明细之和 = grandTotal
        body.put("grandTotal", promptTotal + completionTotal);
        return body;
    }
}
```

```bash
curl -s "http://localhost:$PORT/test160/agent/tokens"
```

预期输出（单行 JSON 原文，逐字对照）：

```
{"rounds":2,"usageRounds":[{"promptTokens":12,"completionTokens":8},{"promptTokens":58,"completionTokens":21}],"promptTotal":70,"completionTotal":29,"grandTotal":99}
```

**怎么读**：`rounds=2` 对应两轮 LLM 往返；`usageRounds` 两行就是两轮各自的账；`grandTotal=99` 是 12+8+58+21 相加的结果。为什么必须相加？因为工具路径的一次问答有**两个** ChatModel 层观测（§0.2.1），任何只取其中一轮的统计都会把成本算少一半——这是成本归因最常见的错账。

**场景五：平台工程·接入自检 doctor——三连排查的前两层接口直出**

**业务现场**：接入观测第一天的最高频求助就是 §0.7.1 那一幕——"跑了却什么都没打印"。平台组不想每次都人肉猜断点。**痛点**：三环断点（Registry/Handler/日志级）症状一模一样，全是 console 安静；而 Registry 不提供"已挂了哪些 Handler"的读取出口（`ObservationConfig` 的读取方法是包私有，micrometer-observation 1.17.0 javap 实证）——想直接问 Registry 问不出来。**落点**：把 §0.7.1 的前两层做成接口直出——第 1 层看 `isNoop()`（false = 真总线活着），第 2 层发一个名为 `doctor.probe` 的探针观测、由一个只认领这个名字的 Handler 收它。**设计要点**：探针 Handler 是 `supportsContext` 认领语义的活教材（全局 Handler 面前只挑自己那一个观测名）；第三层（日志级别）没有运行时出口，doctor 诚实报不出——仍按 §0.7.1 看 console。

场景五新增的两个类全文（探针 Handler + doctor 端点）：

```java
// test/test160/config/ProbeCountHandler.java —— 场景五:探针 Handler,只认领 doctor.probe 一个观测名
// 作用:证明「Registry→Handler」两环都通——探针观测送达一次,计数 +1,doctor 端点据此出诊断结论
// 独立成一个类而非匿名 Bean:doctor 控制器要读它的计数,具名类才能跨包注入
package test.test160.config;

import java.util.concurrent.atomic.AtomicInteger;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import org.springframework.stereotype.Component;

@Component   // ObservationHandler Bean 由 Boot 自动挂进 ObservationRegistry,无需手工 observationConfig
public class ProbeCountHandler implements ObservationHandler<Observation.Context> {

    // 原子计数:doctor 用前后差值判断,不怕并发与历史累计
    private final AtomicInteger delivered = new AtomicInteger();

    @Override
    public boolean supportsContext(Observation.Context context) {
        // supportsContext 认领语义的活教材:全局 Handler 面前只挑自己那一个观测名,
        // 其余事件全部放行给别的 Handler——拒收不等于拦截
        return "doctor.probe".equals(context.getName());
    }

    @Override
    public void onStop(Observation.Context context) {
        delivered.incrementAndGet();   // 探针走完一生(start→stop)才计数:证明的是全生命周期送达
    }

    /** 当前累计送达次数(doctor 用前后差值判断本次探针是否送达) */
    public int delivered() {
        return delivered.get();
    }
}
```

```java
// test/test160/controller/ObservationDoctorController.java —— 场景五:接入观测第一天的三连自检
// §0.7.1 的三层排查里,前两层(Registry 活不活、Handler 收不收)可以接口直出;
// 第三层(日志级别)没有运行时出口,仍按 §0.7.1 看 console——doctor 把"猜断点"变成"读结论"
package test.test160.controller;

import java.util.LinkedHashMap;
import java.util.Map;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import test.test160.config.ProbeCountHandler;

/**
 * 自检端点:一次调用回答两个问题——总线是不是 NOOP、探针能不能送达 Handler。
 * 不试图回答第三个问题(日志级别):Registry 没有运行时出口能查日志级别,
 * doctor 只承诺它真能验的层,验不了的诚实交回 §0.7.1 的表
 */
@RestController
@RequestMapping("/test160")
public class ObservationDoctorController {

    private final ObservationRegistry registry;
    private final ProbeCountHandler probeHandler;

    /** Registry 来自 Actuator 自动装配;探针 Handler 是场景五专门注册的那一个 */
    public ObservationDoctorController(ObservationRegistry registry, ProbeCountHandler probeHandler) {
        this.registry = registry;
        this.probeHandler = probeHandler;
    }

    /** 第 1 层看 noop,第 2 层看探针送达——两层都绿再去看 console(第 3 层) */
    @GetMapping("/obs/doctor")
    public Map<String, Object> doctor() {
        Map<String, Object> body = new LinkedHashMap<>();
        // 实现类名给出来但不做断言值:不同 Boot/micrometer 小版本的实现类可能不同,以实测为准
        body.put("registryClass", registry.getClass().getName());
        body.put("noop", registry.isNoop());
        // 前后差值法:探针送达与否看计数增量,与历史累计值无关
        int before = probeHandler.delivered();
        // 发一个名为 doctor.probe 的探针观测:只有探针 Handler 认领它,走完 start→stop 即送达
        Observation.createNotStarted("doctor.probe", registry).observe(() -> "探针执行完毕");
        body.put("probeDelivered", probeHandler.delivered() - before == 1);
        return body;
    }
}
```

```bash
curl -s "http://localhost:$PORT/test160/obs/doctor"
```

预期输出（单行 JSON 原文，逐字对照；console 无观测行——探针 Handler 不打日志，静默计数）：

```
{"registryClass":"io.micrometer.observation.SimpleObservationRegistry","noop":false,"probeDelivered":true}
```

三个字段对照 §0.7.1 的三层判读：

| 字段 | 判读 | 对应哪一层 |
|---|---|---|
| `registryClass` | Registry 实现类名（本批实跑 `io.micrometer.observation.SimpleObservationRegistry`；不同 Boot/micrometer 小版本可能有差异，以你的实测为准） | 第 1 层：Registry 存在吗 |
| `noop` | `false` = 真总线；`true` = NOOP 空注册表，actuator 不在（回 §0.4 补依赖） | 第 1 层 |
| `probeDelivered` | `true` = 探针走完 start→stop 全程送达 Handler；`false` = Handler 没挂/判型全拒收 | 第 2 层 |
| （console 有没有观测行） | doctor 管不到——这是第三层日志级别的事，回 §0.7.1 排查 | 第 3 层 |

**场景六：研发效能·闭合顺序账本——顺序漂了就是有人动了链路**

**业务现场**：平台升级 Spring AI 版本、或有人调了 advisor 链配置，回归只看"答案对不对"就漏掉了内部行为变化。**痛点**：日志还在，但"事件先后顺序变了"没有可机读凭据——人翻日志翻不出顺序漂移。**落点**：§0.2.2 的闭合顺序（外层观测最后停）+ 四类 Handler 的 start/stop 流水账本——把"一次请求的观测事件先后因果"落成 14 条 append-only 记录，逐字断言。**设计要点**：账本顺序追加；快照差值只取本请求；顺序不变式写成可断言的三条（chatClient 最后闭合 / 模型观测成对出现 / 工具观测夹在两轮之间）。

场景六新增的端点全文：

```java
// test/test160/controller/OrderController.java —— 场景六:平台团队断言闭合顺序
// 同一请求的观测事件先后因果是确定的:顺序账本一漂,就是有人动了链路配置
package test.test160.controller;

import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import test.test160.service.AgentAskService;
import test.test160.service.AgentAskService.AskReport;

/**
 * 顺序账本端点:返回本请求的 14 条观测事件流水。
 * 断言口径(§0.2.2 闭合顺序):chatClient:stop 永远最后、chatModel:start/stop 永远成对、
 * tool:start/stop 永远紧挨成对——三条全成立才算链路行为无漂移
 */
@RestController
@RequestMapping("/test160")
public class OrderController {

    private final AgentAskService askService;

    /** 注入同一个执行器:顺序账本与计数同源(事件流水),两个场景不会各说各话 */
    public OrderController(AgentAskService askService) {
        this.askService = askService;
    }

    /** 问一次工单问题,交出本请求的观测事件流水(append-only,顺序即真相) */
    @GetMapping("/agent/order")
    public Map<String, Object> order() {
        AskReport report = askService.ask(AgentAskService.TICKET_QUESTION);
        Map<String, Object> body = new LinkedHashMap<>();
        // events 是快照切片,顺序即 Handler 收到事件的顺序——不排序、不去重,原样交出
        body.put("events", report.events());
        return body;
    }
}
```

```bash
curl -s "http://localhost:$PORT/test160/agent/order"
```

预期输出（单行 JSON 原文，逐字对照）：

```
{"events":["chatClient:start","advisor:start:Tool Calling Advisor","advisor:start:call","chatModel:start","chatModel:stop","advisor:stop:call","tool:start:ticketStatus","tool:stop:ticketStatus","advisor:start:call","chatModel:start","chatModel:stop","advisor:stop:call","advisor:stop:Tool Calling Advisor","chatClient:stop"]}
```

14 条流水的逐段解读（对照场景一时序图）：

1. `chatClient:start` 开场、`chatClient:stop` 压轴——一次业务请求恰好 1 个 ChatClient 观测，且它的 stop 永远最后（§0.2.2 闭合顺序的核心不变式）；
2. `advisor:start:Tool Calling Advisor` 一行——工具循环顾问包住整个循环，自己只执行一次；
3. 两组 `advisor:start:call` + `chatModel:start` + `chatModel:stop`——内层顾问（观测名 `call`）与模型观测**每轮各一次**，2 轮 = 2 组，这就是 1 : 2 : 1 里那个 2；
4. `tool:start/stop:ticketStatus` 夹在两轮之间——2.0 的工具循环跑在 advisor 层：第 1 轮模型观测闭合后，顾问执行工具，再发起第 2 轮；
5. 三条可断言的不变式：**chatClient:stop 永远最后**；**chatModel:start/stop 永远成对**（出现几次 = 几轮往返）；**tool:start/stop 永远紧挨成对**。任何一条漂了，就是有人动了链路——比"答案错了"早很多步暴露问题。

❓ **一问自查**：六个场景都在零真实 LLM 的前提下拿到了可断言的观测数据——计数（场景一）、留痕（场景二）、对照（场景三）、用量（场景四）、探针（场景五）、顺序（场景六）分别取自哪一类 Context 的哪个回调？为什么工具结果必须等 onStop 才补得进留痕、而工具名与入参在 onStart 就拿得到？（判据：计数 → ChatClient/ChatModel/ToolCalling 三类 Context 的 start 事件各数一次（§0.2.2）；留痕 → `ToolCallingObservationContext` 的 onStart 记名与参、onStop 经 `getToolCallResult()` 补结果——结果经 `setToolCallResult` 在执行后才写入，未到时机为 null（§0.2.2 规格表）；对照 → 同一服务两条问法的计数差异（§0.8.1）；用量 → `ChatModelObservationContext` 的 onStop 取 `getResponse().getMetadata().getUsage()` 逐轮相加（§0.2.1）；探针 → 自建 Observation 经 Registry 送达 `supportsContext` 认领的 Handler（§0.2.2 认领语义）；顺序 → 四类 Handler 的 start/stop 追加进账本，验证外层观测最后闭合（§0.2.2）。）


## 0.11 适用场景与不适用场景

**✅ 适用场景**：

- 快速验证"框架观测点是否在发事件"——零新增依赖，注册 Handler 即在 console 看到五类观测点的事件流；
- 排查"LLM 到底收到了什么、工具带了什么参数/返回了什么"——ChatModel 层看 Prompt 原文与 Token，ToolCalling 层看参数与结果留痕；
- 演示/理解 Agent 内部工具执行循环——问时间 = 2 次 LLM 往返 + 1 次工具调用，`hasToolCalls()` 分流打印让"空响应假 bug"现形；
- 作为整个系列的实验田——T1/T2 对照实验 + 观测计数断言（工具 : 模型 : 问答 = 1 : 2 : 1）是后续每关的验证基调；
- 请求级审计的最小落点——ChatClient 层观测一次请求恰好 1 个，适合记整体耗时与生效 Advisor 数。

**❌ 不适用场景**：

- 需要真实 traceId/spanId 的跨阶段链路排查——console 观测没有链路身份，06 关引入 tracing 后才成立；
- 生产环境的内容导出——`spring.ai.*.observations.*` 开关默认全关是合规设计，正文上 span 属性前必须先做 04 关的脱敏；
- 聚合指标与成本治理——console 是"单次视角"，Token 计量/SLO 要走 MeterRegistry（07 关）；
- 给前端/审计方的实时展示——散落文本无法订阅，需结构化事件流 + SSE（03/05 关）；
- 流式 `.stream()` 场景的完整观测——span 闭合时机与中断记录是另一套行为（08 关）。

## 0.12 本章总结

| 核心概念 | 一句话要点 |
|---|---|
| ObservationHandler | 消费方：`@Bean` 即挂进 Registry，在 onStart/onStop/onError 回调里取数 |
| ChatClientObservationContext | 编排层观测（`spring.ai.chat.client`）：一次业务请求恰好 1 个，管审计与总耗时 |
| ChatModelObservationContext | 模型层观测（`gen_ai.client.operation`）：一次 LLM 往返 1 个，管 Prompt 原文与 Token |
| ToolCallingObservationContext | 工具观测（`spring.ai.tool`）：工具名/参数/结果留痕，结果 stop 前才写入 |
| 外层套内层 | ChatClient 套 ChatModel 套 Tool：stop 事件由内向外栈式打出 |
| ObservationRegistry | Actuator 自动装配的事件总线，Handler/Filter/Convention 的挂载点 |
| 内容开关门控出口 | `spring.ai.*.observations.*` 门控"内容向 span 属性/后端导出"，本地 Handler 读 Context 不受它影响 |
| hasToolCalls() 分流 | 工具轮模型响应 content 为空串是协议正常表现，分流打印避免"假 bug" |

**合上书自测**（卡住再回对应小节，规格细节优先自查）：

1. 一次 `.prompt().call()` 触发工具时，ChatClient 层与 ChatModel 层观测各产生几个？做 Token 成本统计为什么必须取 ChatModel 层再相加？（§0.2.1）
2. `ObservationHandler` 接口唯一必须实现的方法是哪个？为什么审计类 Handler 的取数代码都写在 `onStop`？（§0.2.2）
3. `ToolCallingObservationContext` 的 `getToolCallResult()` 在什么时机之前取到的是 `null`？这解释了 02 关 Postman 实测的什么现象？（§0.2.2）
4. `spring.ai.chat.observations.log-prompt` 默认开还是关？它门控的"出口"和自研 Handler 直接读 Context 有什么区别？（§0.6）
5. 跑完 T1 console 一片安静，观测信号链的三层排查顺序是什么？每层的"一眼验证"动作分别是什么？（§0.7.1）
6. `System.out.println` 与 Observation + Handler 的三条本质差距是什么？为什么说 println "能看见，但不可观测"？（§0.1.1）

**下一篇**：[教程 13-Observation可观测/01-读懂输出：span树与观测生命周期]——逐行读懂这些输出，拆开一次观测的一生。

## 0.13 13 夹学习路线：带着问题跳关

§0.3 给过全 13 关的内容主线表；收尾再换一个视角——**遇到什么困惑，翻到哪一关解决**。全夹 13 篇均已就位，入口就是本篇：

| 你的困惑 | 去哪关 |
|---|---|
| console 输出还是读不出重点，`Observation.Context` 到底是什么 | **01 读懂输出：span树与观测生命周期**（下一篇，默认直走） |
| Registry / Handler / Convention / Filter 这四件套到底怎么协作的 | 02 组件交互：Registry、Handler、Convention、Filter协作 |
| 打印不够用了，想自己定义"收什么事件、怎么收进业务" | 03 自定义Handler：收集Agent阶段事件流 |
| 两行日志怎么确认是同一次请求？跨服务怎么串起来 | 06 Trace链路：traceId贯穿HTTP、LLM、工具与日志 |
| 想算总量——Token 花了多少、SLO 达没达标 | 07 指标治理：Token计量、SLO与基数熔断 |
| 换成 `.stream()` 后观测对不上号了 | 08 流式响应的观测：stream模式下的span闭合 |

其余各关沿 §0.3 主线自然抵达、不必提前跳：04（工业标签与脱敏——生产打开内容导出前必过）、05（SSE 推送观测时间线，吃 03 关的事件流）、09（RAG 观测——随知识库接入一起讲）、10（观测测试与跨服务传播）、11（SpringAI2 与 Observation 全景）、12（工业巡检综合实战收官）。节奏建议：00 → 01 → 02 直线走完建立地基，之后按困惑与项目需要插跳——每一关都以本篇的工程为实验田。

## 变更史

- **2026-11-21 企业级应用场景补充**：新增 §0.10 企业级应用场景（15 行行业速查总表 + 6 个重点场景 test160 demo 工程〔包根 test.test160，Boot 单工程一次冷启、六场景全 HTTP：①SaaS 平台上线验收——四类 Context 观测计数 1:2:1 机器断言（chatClient:chatModel:tool=1:2:1 实跑）+ console 十行逐字对照；②客服工单工具留痕审计——ToolCallingObservationContext 名/参/果三件套，实证 DefaultToolCallResultConverter 把工具返回值 JSON 序列化（字符串结果带引号是转换后的线格式）；③内部工具平台对照实验——工单 vs 闲聊两条路径计数 2:1 vs 1:0 当场变脸 + 15 行 console 对照；④Token 总账——ChatModel 层逐轮 Usage 相加（12+8+58+21=99，桩剧本定死演示数据）；⑤接入自检 doctor——三连排查前两层接口直出（isNoop + doctor.probe 探针送达计数），实证 ObservationConfig 读取方法是包私有、Handler Bean 由 Boot 自动挂 Registry；⑥闭合顺序账本——14 条事件流水逐字断言，实证 2.0 工具循环在 advisor 层：内层观测名 call（ChatModelCallAdvisor.getName() javap 实证）两轮各一次、工具观测夹在两轮模型观测之间、chatClient:stop 永远压轴〕；FakeChatModel 桩只覆写 call(Prompt) 唯一 abstract（javap 实证）+ getOptions() 返回 DefaultToolCallingChatOptions（工具循环顾问接管的开关：ChatClient 以模型 getOptions().mutate() 为底座并入 defaultTools，DefaultChatClientUtils 源码实证），观测包裹与 OpenAiChatModel 2.0.0 同构（CHAT_MODEL_OPERATION.observation + setResponse）；全部零真实 LLM、零编造模型回复实跑取证：pom+yaml+启动类+13 个 java 共 16 个源码块与 /tmp/test160 盘上文件、6 份 JSON 输出与两段 console 增量（10 行/15 行）程序化逐字节 diff 全 MATCH，两次冷启动（50955/50987）输出一致，logging.pattern.console=%p %msg%n 去时间戳保逐字对照）；原 §0.10/0.11/0.12 顺移 §0.11/0.12/0.13（篇内零 §0.10-0.12 自引；全库外部引用 grep 逐处核实——仅 11 篇引 §0.2.2 且在插入点前，零受累）；铁律 0 javap：ChatModel.call(Prompt) 唯一 abstract/getOptions() default、DefaultToolCallingChatOptions.builder、ToolCallingManager.builder().observationRegistry、ToolCallingAdvisor.Builder.toolCallingManager（DEFAULT_ORDER=HIGHEST_PRECEDENCE+300，实跑 order=-2147483348）、ChatClient.builder 五参重载、ToolCallbacks.from、AssistantMessage.builder().content().toolCalls()/ToolCall record 四参构造、ChatResponse(List,ChatResponseMetadata)、ChatResponseMetadata.builder().usage、DefaultUsage(Integer,Integer)、Generation(AssistantMessage)、ChatModelObservationContext.builder().prompt().provider、CHAT_MODEL_OPERATION.observation、DefaultChatModelObservationConvention、Observation.createNotStarted(name,registry).observe(Supplier)、ObservationRegistry.isNoop default（micrometer-observation 1.17.0）全实证；自检三件套全绿——结构自检 0 发现、mermaid audit 0 阻断、mermaid.parse 4 块全过（存量 3 + 新增 1））。
