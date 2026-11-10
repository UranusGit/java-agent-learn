# Advisor 链与拦截器
> **定位**：讲透 Advisor——Spring AI 的核心架构模式。Advisor 接口、执行链机制、前置/后置处理、Order 顺序控制、内置 Advisor 全览、自定义 Advisor 的完整实现，以及 Advisor 与 Spring MVC Interceptor/Filter 的深度对比。读完这篇，你能通过 Advisor 链实现任何 Agent 级别的横切关注点。
>
> **怎么读这篇**：全篇沿一条动手主线走——在 01 篇建好的 chatchain-demo 工程上，依次挂上改请求的 Advisor（Demo 1，§2）、乱序 Order 实验（Demo 2，§3）、内置安全/记忆 Advisor（Demo 3，§4），最后读一条六 Advisor 的企业级组合链（Demo 4，§6）；接口规格、Order 规则、内置全览全部从 demo 现象里引出。没跟跑也没关系：每个 demo 的"预期现象"里，Advisor 自己打印的行是逐字确定的，读现象、学知识同样成立。场景落地看 §8：四个企业级场景各配一个确定性 demo（test42 独立小工程，照抄即跑，全程不调真实模型）。
>
> **读者画像**：已经掌握 ChatClient、工具调用和记忆系统，需要深入理解 Spring AI 架构核心机制的开发者。
>
> **前置阅读**：[02-ChatClient 与对话模型](../00-Agent基础与核心/02-ChatClient与对话模型.md)；demo 跟跑需要先完成 [教程 05-SpringAI核心机制/01-ChatClient执行链源码 §1.1] 的工程搭建。


## 1. Advisor 是 Spring AI 的核心架构模式

如果把 Spring AI 比作一座建筑，ChatClient 是大门，那么 Advisor 就是贯穿整栋建筑的走廊——每一次请求都必须穿过这条走廊，走廊上的每个 Advisor 都有机会对请求和响应做加工。

知识跟着动手走。全篇四个 demo，每个只做一件事，做完顺手收下它背后的知识：

| Demo | 做什么 | 你会看到什么 | 带出的知识 |
|------|--------|-------------|-----------|
| **Demo 1（§2 开头）** | 写第一个改请求的 Advisor 挂上链，发一次请求 | 控制台打出去程/回程两行打点；模型回答变成文言文 | `CallAdvisor` 接口面、责任链调用点、`ChatClientRequest/Response` 不可变加工、链的执行流程 |
| **Demo 2（§3 开头）** | 同一个 Advisor 类实例两份，书写顺序与 Order 故意相反 | 书写顺序被打乱，去程/回程仍严格按 Order 排 | Order 规则、洋葱模型、短路剪链 |
| **Demo 3（§4 开头）** | 内置 SafeGuard + Memory 两个 Advisor 上链，连发三问 | 敏感词一问不进模型、逐字固定文案；第三问模型"记得"你叫什么 | 内置 Advisor 全览、Builder 规格、会话号传参 |
| **Demo 4（§6）** | 读一条六个 Advisor 的企业级组合链配置，按时序图走一遍往返 | 每个零件在链上的位置与职责一目了然 | 组合编排、与 Filter/Interceptor 的分工 |

> **工程沿用声明**：本篇不从零建目录——四个 demo 全部跑在 [教程 05-SpringAI核心机制/01-ChatClient执行链源码 §1.1] 建好的 **chatchain-demo** 工程上（pom.xml / 启动类 / application.yml 全文见该节，依赖与本篇完全一致、零新增；还没建工程就先去把那一节跑通再回来）。本篇只给**增量文件**：每个 Advisor 一个类文件全文，对既有文件的改动用整方法替换 + `★` 标注标出。链的源码级机制（责任链内部实现、短路实验、context 传递）由下一篇 [教程 05-SpringAI核心机制/03-Advisor执行链源码] 用它自己的 advisor-chain-demo 工程深拆，本篇专注**编排写法与 Order 规则**。

### 1.1 没有 Advisor 的世界

在 Advisor 出现之前，横切逻辑长什么样？把两种世界的维护动作摆在同一张表里对照，痛点自己会浮出来：

| 关注点动作 | 没有 Advisor 的世界 | 有 Advisor 的世界 |
|-----------|--------------------|------------------|
| 前置逻辑（手动加记忆、加 RAG） | 每个 Controller 各写一遍 | 写一次挂上链，处处生效 |
| 后置逻辑（手动存记忆、记日志） | 每个 Controller 各写一遍 | 链回程自动经过 |
| 新增/调整一个关注点 | 改动所有 Controller 的手写调用 | 新增/调整一个 Advisor，Order 声明式编排 |
| 单个类的职责 | 业务逻辑与横切逻辑混在一起 | 每个 Advisor 只做一件事 |

读表结论：左列的每一条都是"逻辑分散"的代价——每个 Controller 都要重复写这些逻辑，漏写一处就是一个线上隐患；右列的全部收益只靠一件事兑现：**声明式地把 Advisor 挂上链**（怎么挂，Demo 1 马上演）。

### 1.2 有 Advisor 的世界

右列的那条链，运行起来是这样一次往返：

1. 用户输入进入链，先到日志 Advisor（前置加工）
2. 再到记忆 Advisor（前置注入历史）、RAG Advisor（前置检索注入）
3. LLM 调用（链的最内层，被所有 Advisor 环绕保护）
4. 响应回程：RAG、记忆、日志的后置逻辑按反序依次经过
5. 返回最终结果

每个 Advisor 只做一件事，组合与顺序全靠 Order 声明——这张清单的完整走法，§2.3 用一张时序图拆给你看，Demo 1 马上就把第一个 Advisor 挂上去。

### 1.3 Advisor 的定义

Advisor 是 Spring AI 中的**拦截器接口**，允许你在 LLM 调用前后插入自定义逻辑。它的设计灵感来自 Spring AOP（面向切面编程），但专门为 LLM 交互场景优化。落到 demo 里，Advisor 就是马上要写的 `StyleAdvisor` 那样的类——实现几个固定方法，挂上链，链经过时它就开工。

一个 Advisor 可以做以下任何事：
- **修改请求**：在发送给 LLM 之前修改 Prompt、添加系统指令、注入上下文（Demo 1 的文言文注入）
- **修改响应**：在返回给调用方之前修改 LLM 的输出
- **短路调用**：阻止请求到达 LLM，直接返回结果（如缓存命中、Demo 3 的敏感词拦截）
- **添加副作用**：记录日志、发送指标、更新状态（Demo 1 的去程/回程打点）


## 2. Advisor 接口与执行链

### Demo 1：第一个改请求的 Advisor——把加工变成看得见的现象

Demo 1 的目标小到不能再小：**写一个去程改请求、回程打日志的 Advisor，挂上链发一次请求，亲眼看到模型回答被改成文言文**。改请求是 Advisor 最经典的用法——用"模型行为变了"证明你的加工真的送到了模型，而不是停在日志里。

工程沿用 chatchain-demo（声明见 §1），增量只有一个新类。**文件全文**（`src/main/java/com/example/chatchain/StyleAdvisor.java`，一行不省，照抄即用）：

```java
// 文件：src/main/java/com/example/chatchain/StyleAdvisor.java（Spring AI 2.0.0 实证签名）
package com.example.chatchain;

import java.util.ArrayList;
import java.util.List;

import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.prompt.Prompt;

/**
 * 风格注入 Advisor：去程往 Prompt 最前面插一条 System 消息，回程打一行日志。
 * 名字与 Order 走构造参数——同一个类可以实例化多份挂上同一条链（Demo 2 就这么干）。
 */
public class StyleAdvisor implements CallAdvisor {

    private final String name;   // 控制台打点用：多实例同链时靠它区分是谁在说话
    private final int order;     // 链上顺序：越小越靠外层（§3 钉死这条规则）

    public StyleAdvisor(String name, int order) {
        this.name = name;
        this.order = order;
    }

    @Override
    public ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain) {
        // 去程打点：轮到自己了——请求已经过外层所有 Advisor 的加工
        System.out.println("[" + name + "|order=" + order + "] 去程：注入「用文言文回答」System 消息");

        // 2.0 的请求不可就地修改：拿消息列表的副本，把 System 消息插到最前（§5.3 多租户同款姿势）
        List<Message> instructions = new ArrayList<>(request.prompt().getInstructions());
        instructions.add(0, new SystemMessage("之后的回答请一律使用文言文。"));

        // mutate() 返回 Builder——按 §2.2 的不可变派生语义生成"新请求"，原请求一个字节都不动
        ChatClientRequest effective = request.mutate()
                .prompt(new Prompt(instructions, request.prompt().getOptions()))
                .build();

        // 责任链调用点：交给下一环。不调它 = 短路，链在这里断掉（03 篇 Demo 2 会亲手断一次）
        ChatClientResponse response = chain.nextCall(effective);

        // 回程打点：下一环（最终到 LLM）的返回值已经回到自己手里
        System.out.println("[" + name + "|order=" + order + "] 回程：拿到响应");
        return response;
    }

    // 接口面三抽象方法之二：名字（§2.1——getName() 无默认实现，漏写编译不过）
    @Override
    public String getName() {
        return name;
    }

    // 接口面三抽象方法之三：顺序（声明继承自 Ordered，同样漏写编译不过）
    @Override
    public int getOrder() {
        return order;
    }
}
```

再把 01 篇的启动方法整方法替换成挂了 Advisor 的版本（`src/main/java/com/example/chatchain/ChatChainDemoApplication.java`，`StyleAdvisor` 与启动类同包、免 import）：

```java
// 文件：src/main/java/com/example/chatchain/ChatChainDemoApplication.java——runOnce 整方法替换
@Bean
ApplicationRunner runOnce(ChatClient.Builder builder) {
    return args -> {
        // ★ 本步新增：defaultAdvisors 把 Advisor 挂上链——全局生效，这个 client 的每次调用都经过它
        //   （挂载入口的两种写法 defaultAdvisors / advisors 见 00 篇 §8.1）
        ChatClient chatClient = builder
                .defaultAdvisors(new StyleAdvisor("文言", 100))
                .build();
        String answer = chatClient.prompt()
                .user("用一句话介绍 Spring AI")   // ★ 本步修改：原为"你好，用一句话介绍你自己"
                .call()                          // 装链（01 篇 §1.3 实测过：此刻还不发请求）
                .content();                      // 终端方法：此刻链才真正走起来
        System.out.println("模型回答：" + answer);
    };
}
```

`mvn spring-boot:run` 跑起来（前提：终端里已 export `DEEPSEEK_API_KEY`）。**预期现象**分三段，其中①为 Advisor 自己打印的行、逐字确定：

1. **去程/回程两行打点**（逐字确定——先后顺序本身就是知识，§2.3 讲）：

```text
[文言|order=100] 去程：注入「用文言文回答」System 消息
[文言|order=100] 回程：拿到响应
```

2. **模型回答行**：`模型回答：……`——一句文言文风格的介绍（具体措辞因模型而异）。**对照实验**：把 `defaultAdvisors(...)` 一行删掉再跑，同一问题回答恢复白话——加工真的进了 Prompt，这就是 Advisor 的全部秘密：你改的不是日志，是模型实际看到的请求。

3. **失败排查**：key 未设置/无效的两段实测原文见 01 篇 §1.1（`${DEEPSEEK_API_KEY}` 解析不到时容器启动即 fail-fast，轮不到链走起来）。

跑通了？你其实已经把 Advisor 的接口面完整写了一遍——`adviseCall`/`getName`/`getOrder` 三抽象方法、`chain.nextCall` 责任链调用点、`mutate()` 不可变加工全部到齐。现在把规格钉死。

### 2.1 核心接口

Spring AI 2.0 的 Advisor 体系按**调用模式**拆为两个接口（`CallAdvisor` 同步 / `StreamAdvisor` 流式），统一操作 `ChatClientRequest` / `ChatClientResponse`，通过**责任链**（`chain.nextCall()` / `chain.nextStream()`）传递控制：

```java
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.Advisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisorChain;
import org.springframework.core.Ordered;
import reactor.core.publisher.Flux;

// Spring AI 2.0.0 — 真实签名（javap 实证）：
// Advisor extends Ordered，getName() 是抽象方法（没有默认实现）；CallAdvisor/StreamAdvisor 只声明 adviseCall/adviseStream
public interface Advisor extends Ordered {
    String getName();
}

// 同步调用：责任链调用点叫 nextCall（不是 1.x 的 next()）
public interface CallAdvisor extends Advisor {
    ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain);
}

// 流式调用：责任链调用点叫 nextStream
public interface StreamAdvisor extends Advisor {
    Flux<ChatClientResponse> adviseStream(ChatClientRequest request, StreamAdvisorChain chain);
}
```

> **真实 API 基准**：完整对照表与常见错误形态见 [教程 23-SpringAI2-API基准/00-Advisor与ChatMemory]——本体系所有 Advisor 代码以该基准为准。**短路**的实现是"不调用 `chain.nextCall()` 直接返回"；执行顺序由 Spring 的 `@Order` / `getOrder()` 控制（越小越先执行）。

接口族还差三块拼图（javap 实证），补齐后才算看全 2.0.0 的 Advisor 体系。

**其一，链接口**。这张表回答：`chain.` 点出来的方法到底有哪些、各自返回什么：

| 接口 | 方法（2.0.0 实证签名） | 语义 |
|------|----------------------|------|
| `AdvisorChain`（公共父接口） | `default ObservationRegistry getObservationRegistry()` | 链级观测注册表 |
| `CallAdvisorChain` | `ChatClientResponse nextCall(ChatClientRequest)` | 同步责任链调用点（短路 = 不调它） |
| `CallAdvisorChain` | `List<CallAdvisor> getCallAdvisors()` | 查看链上全部同步 Advisor |
| `CallAdvisorChain` | `CallAdvisorChain copy(CallAdvisor)` | 复制链（替换/增删场景用，低频） |
| `StreamAdvisorChain` | `Flux<ChatClientResponse> nextStream(ChatClientRequest)` | 流式责任链调用点 |
| `StreamAdvisorChain` | `List<StreamAdvisor> getStreamAdvisors()` | 查看链上全部流式 Advisor |
| `StreamAdvisorChain` | `StreamAdvisorChain copy(StreamAdvisor)` | 同 `copy`，流式版 |

**其二，`BaseAdvisor`——before/after 成对加工的快捷基类**。它同时继承 `CallAdvisor` 与 `StreamAdvisor`，把两种调用模式的样板代码都用 default 方法包掉了，你只实现业务差量（javap 实证签名）：

```java
// Spring AI 2.0.0 — BaseAdvisor 真实签名（javap 实证）
public interface BaseAdvisor extends CallAdvisor, StreamAdvisor {
    Scheduler DEFAULT_SCHEDULER;   // 静态常量：默认调度器（阻塞操作挪离 EventLoop）

    // 两个抽象方法——子类唯一要写的业务差量（注意：都是双参，第二参是 AdvisorChain）
    ChatClientRequest before(ChatClientRequest request, AdvisorChain chain);
    ChatClientResponse after(ChatClientResponse response, AdvisorChain chain);

    // 三个 default 方法——框架已替你实现，一般不覆写
    default ChatClientResponse adviseCall(ChatClientRequest, CallAdvisorChain) { /* before→链→after */ }
    default Flux<ChatClientResponse> adviseStream(ChatClientRequest, StreamAdvisorChain) { /* 同语义流式版 */ }
    default String getName() { /* 默认返回类名 */ }
    default Scheduler getScheduler() { /* 默认 DEFAULT_SCHEDULER */ }
}
```

- **为什么这么设计**：before/after 语义把"前置改请求 + 后置改响应"的成对加工收敛成两个纯函数，`adviseCall`/`adviseStream` 的洋葱样板（拿链、传递、包装）由框架统一——好处是一个实现同时获得同步与流式两种调用模式的支持（§4.2 的 `MessageChatMemoryAdvisor`、§4.3.1 的 `QuestionAnswerAdvisor` 都是经由 `BaseChatMemoryAdvisor`/`BaseAdvisor` 路线实现的）。
- **不选它的场景**：只需要单向监听、短路或轻量加工的 Advisor（如 §5.1 日志、§5.2 缓存），直接实现 `CallAdvisor` 更薄——不必为一条 `adviseCall` 背上流式的 default 包袱。

**其三，StreamAdvisor 的最小可用形态**（基础案例——只观察、不加工，五行核心逻辑；缺行补全：import 按真实包路径补齐，package 行按你的工程自行加）：

```java
// Spring AI 2.0.0 — 最小 StreamAdvisor：透传 + 生命周期日志
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisor;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisorChain;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;

@Component
public class PassthroughStreamAdvisor implements StreamAdvisor {

    private static final Logger log = LoggerFactory.getLogger(PassthroughStreamAdvisor.class);

    @Override
    public Flux<ChatClientResponse> adviseStream(ChatClientRequest request, StreamAdvisorChain chain) {
        // 流式的责任链调用点是 nextStream（不是 nextCall）——返回的 Flux 直接向下游传递
        return chain.nextStream(request)
                .doOnSubscribe(s -> log.info("流开始"))
                .doOnComplete(() -> log.info("流结束"));   // 需要在分片上加工时用 doOnNext/map
    }

    @Override
    public String getName() { return "PassthroughStreamAdvisor"; }

    @Override
    public int getOrder() { return 0; }
}
```

### 2.2 ChatClientRequest 和 ChatClientResponse

这两个对象是 Advisor 操作的核心——它们封装了请求和响应的完整信息，且支持不可变修改（mutate）。Demo 1 里你用过的 `request.mutate().prompt(...).build()`，就是下面这份规格里的不可变派生：

```java
// 真实形态（javap 实证）：两个 record，1.x 的 userText/systemText/messages/tools 字段已不存在，
// 只有下列成员——取系统/用户文本须走 prompt() → Prompt#getInstructions() 按角色筛选
record ChatClientRequest(Prompt prompt, Map<String, Object> context) { }
//  访问器：request.prompt() / request.context()
//  不可变派生：request.copy() / request.mutate()（返回 Builder）/ ChatClientRequest.builder()

record ChatClientResponse(ChatResponse chatResponse, Map<String, Object> context) { }
//  访问器：response.chatResponse() / response.context()
//  不可变派生：response.copy() / response.mutate() / ChatClientResponse.builder()

// Builder 真实方法（无 user()/system()/messages()/contextValue()/from()）：
//  ChatClientRequest.Builder  : prompt(Prompt) | context(Map) | context(String, Object) | build()
//  ChatClientResponse.Builder : chatResponse(ChatResponse) | context(Map) | context(String, Object) | build()
```

### 2.3 Advisor 链的执行流程

Demo 1 控制台里那两行打点，为什么去程打完才轮到模型、回程又打在模型回答之前？把一次调用的完整往返摆进一张时序图——去程按 Order 升序、回程按 Order 降序原路返回（示例编号沿用 §2.4：100 日志、200 记忆、300 RAG）：

```mermaid
sequenceDiagram
    participant C as 你的代码
    participant A1 as Advisor 1（Order=100 · 如日志）
    participant A2 as Advisor 2（Order=200 · 如记忆）
    participant A3 as Advisor 3（Order=300 · 如 RAG）
    participant L as LLM

    C->>A1: 请求
    Note over A1: 前置阶段开始
    A1->>A2: 传递加工后的请求（记日志）
    A2->>A3: 传递加工后的请求（注入历史）
    A3->>L: 传递加工后的请求（检索注入）——最后一个前置放行
    L-->>A3: 响应
    Note over A3: 后置阶段开始（回程反序）
    A3-->>A2: 回传加工后的响应（结果处理）
    A2-->>A1: 回传加工后的响应（存储记忆）
    A1-->>C: 回传加工后的响应（日志完成）
```

这张图就是洋葱模型：进时按 100→200→300 剥开，出时按 300→200→100 合上，LLM 永远在最里层——调用顺序错了（比如记忆注入跑在 RAG 之后），注入的内容就不是最终 Prompt 用的那份。

**关键规则**：
- 前置阶段：Order **从小到大**依次执行（Order 小的先拦截请求）
- 后置阶段：Order **从大到小**依次执行（Order 大的先处理响应）
- 这构成了一个**洋葱模型**——外层 Advisor（Order 小）包裹内层 Advisor（Order 大）

### 2.4 洋葱模型图解

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    subgraph 洋葱模型["Advisor 洋葱模型"]
        OUTER["外层 Advisor（Order=100）<br/>最先拦截请求，最后处理响应"]
        MID["中层 Advisor（Order=200）<br/>第二拦截请求，倒数第二处理响应"]
        INNER["内层 Advisor（Order=300）<br/>最后拦截请求，最先处理响应"]
        CORE["LLM 核心<br/>（实际的模型调用）"]
    end

    OUTER --> MID --> INNER --> CORE
    CORE --> INNER --> MID --> OUTER

    style 洋葱模型 fill:#e3f2fd
    style CORE fill:#fff9c4
```

读图结论：同一条竖线上去、反序回来，外层（Order 小）把内层（Order 大）整个包住——"层"与"序"是一回事。下一节（§3）专门回答：这个 Order 数值怎么定、内置组件各自默认站在哪一层。


## 3. Advisor 顺序（Order）

Order 值决定了 Advisor 的执行位置。正确的顺序对功能正确性至关重要。

### Demo 2：Order 乱序实验——书写顺序不是执行顺序

Demo 2 的目标：**把"书写顺序 ≠ 执行顺序"变成一次肉眼可见的实验**。同一个 `StyleAdvisor` 类实例化两份，书写顺序与 Order 故意相反——你先猜控制台按谁的顺序打，再看现象。

启动方法再次整方法替换（`src/main/java/com/example/chatchain/ChatChainDemoApplication.java`）：

```java
// 文件：src/main/java/com/example/chatchain/ChatChainDemoApplication.java——runOnce 整方法替换
@Bean
ApplicationRunner runOnce(ChatClient.Builder builder) {
    return args -> {
        // ★ 本步修改：同一个类实例化两份——书写顺序 B 在前、A 在后，Order 却是 B=300、A=100
        ChatClient chatClient = builder
                .defaultAdvisors(
                        new StyleAdvisor("B-书写在前", 300),
                        new StyleAdvisor("A-书写在后", 100))
                .build();
        String answer = chatClient.prompt()
                .user("用一句话介绍责任链模式")   // ★ 本步修改：换一个问题，避免与文言风格互相干扰
                .call()
                .content();
        System.out.println("模型回答：" + answer);
    };
}
```

**预期现象**——四行打点逐字确定（模型回答行内容因模型而异）：

```text
[A-书写在后|order=100] 去程：注入「用文言文回答」System 消息
[B-书写在前|order=300] 去程：注入「用文言文回答」System 消息
[B-书写在前|order=300] 回程：拿到响应
[A-书写在后|order=100] 回程：拿到响应
模型回答：……（文言文，内容因模型而异）
```

读现象结论：去程 A（100）先拦截、回程 B（300）先处理——**`defaultAdvisors(...)` 里的书写顺序完全没用，链只认 `getOrder()`**（§3.4 误区一的实证；Order 相同时的平序坑，01 篇 Demo 3 踩过）。

### 3.1 内置 Advisor 的默认 Order

| Advisor | 默认 Order | 职责 | 为什么需要这个顺序 |
|---------|-----------|------|------------------|
| `MessageChatMemoryAdvisor` | `HIGHEST_PRECEDENCE+200`（`Advisor.DEFAULT_CHAT_MEMORY_PRECEDENCE_ORDER`，javap 实证） | 注入历史消息 | 靠近外层——其他 Advisor 需要看到完整历史 |
| `QuestionAnswerAdvisor` | 内置默认（builder 可 `order(n)` 调整，javap 实证） | RAG 检索增强 | 在记忆之后——基于完整上下文检索文档 |
| `SafeGuardAdvisor`（内置） | 内置默认（builder 可 `order(n)`） | 内容安全过滤 | 靠外拦截敏感词，可直接短路 |
| `ToolCallingAdvisor`（框架内置） | `HIGHEST_PRECEDENCE+300`（`ToolCallingAdvisor.DEFAULT_ORDER`，javap 实证） | 工具调用循环 | 最接近 LLM——工具循环由它驱动，执行在 `ToolCallingManager` 层 |

### 3.2 Order 设计原则

给自定义 Advisor 选 Order 时，四条原则按优先级核对（原图为四个孤立节点的流程图，原则清单用表格承载全部信息）：

| 原则 | 判据 | 反面教材 |
|------|------|---------|
| **1. 依赖原则** | 如果 Advisor B 依赖 A 的处理结果，则 A 的 Order < B 的 Order | 记忆注入跑在 RAG 之后——注入的内容就不是最终 Prompt 用的那份（§2.3） |
| **2. 安全原则** | 安全检查 Advisor 应该靠近 LLM，确保最终 Prompt 安全 | 检查放最外层——内层 RAG 注入的文本绕过了检查 |
| **3. 性能原则** | 可能短路（如缓存）的 Advisor，Order 应该最小 | 缓存放在内层——白付了记忆/RAG 的加工成本才查缓存 |
| **4. 可观测原则** | 日志/指标 Advisor 应该在最外层，捕获完整的请求和响应 | 日志在内层——短路发生时一根日志都没有 |

> **两处"安全"的分工**：原则 2 说的"靠近 LLM"指**内容安全**——要检查的是其他 Advisor 拼接完的最终 Prompt（含 RAG 注入文本），放内层才查得到；而认证/限流这类**访问安全**靠短路止损，放最外层（Order 数值段位分配见 [教程 05-SpringAI核心机制/03-Advisor执行链源码 §5.4]）。两类别混在一层排。

### 3.3 自定义 Order

Demo 2 的 Order 走的是**构造参数**——这是自定义通道之一。三种指定通道全量对照（缺行补全：`@Bean` 方法补上所在配置类壳与 import，块内可编译）：

```java
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.MessageChatMemoryAdvisor;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

// Spring AI 2.0.0 — 自定义 Advisor 顺序
@Configuration
public class AdvisorOrderConfig {

    @Bean
    ChatClient chatClient(
            ChatClient.Builder builder,
            ChatMemory chatMemory,
            LoggingAdvisor loggingAdvisor,
            CacheAdvisor cacheAdvisor
    ) {
        return builder
                .defaultAdvisors(
                        // Order 最小的在最外层
                        cacheAdvisor,           // Order=-100：缓存检查（可能短路）
                        loggingAdvisor,         // Order=50：日志记录
                        // 记忆 Advisor 默认 Order = HIGHEST_PRECEDENCE + 200（javap 实证），
                        // 这里显式 order(100) 只是让示例顺序直观
                        MessageChatMemoryAdvisor.builder(chatMemory).order(100).build()  // 记忆
                )
                .build();
    }
}
```

```java
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

// 在 Advisor 实现中指定 Order
// （package 行按你的工程自行加；LoggingAdvisor 的完整加工版见 §5.1。
//   缺行补全：原文用了 log.info 却没有 logger 字段，这里补上声明与 import，块内可编译）
public class LoggingAdvisor implements CallAdvisor {

    private static final Logger log = LoggerFactory.getLogger(LoggingAdvisor.class);

    @Override
    public ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain) {
        // 2.0 没有 request.userText()：用 prompt().getContents() 拿到整包消息文本
        log.info("用户输入: {}", request.prompt().getContents());
        ChatClientResponse response = chain.nextCall(request);
        // 2.0 响应取文本：record 分量 chatResponse()（不是 1.x 的 response()）
        log.info("LLM 输出: {}", response.chatResponse().getResult().getOutput().getText());
        return response;
    }

    @Override
    public String getName() {
        return "LoggingAdvisor";
    }

    @Override
    public int getOrder() {
        return 50;  // 在显式 order(100) 的记忆 Advisor 之前执行
    }
}
```

三种通道一张表收口（Demo 2 走的是第一种）：

| 通道 | 写法 | 适用 |
|------|------|------|
| 实现内固定 | 覆写 `getOrder()` 返回常量 | 顺序是组件身份的一部分（日志永远最外层这类） |
| 构造参数注入 | `getOrder()` 返回字段，实例化时传 | 同一类多实例各占一位（Demo 2 的 A/B） |
| 装配处覆盖 | 内置/第三方 Advisor 的 builder `.order(n)`（§3.1） | 组件默认值不合你的链序时 |

### 3.4 Order 与短路的常见误区

- **误区一：`defaultAdvisors(...)` 里的书写顺序 = 执行顺序**。不是——链按 `getOrder()` 排序执行，与传参顺序无关（Demo 2 刚实证过：§6.1 的组合示例传参顺序也故意与 Order 不一致，执行仍按 `getOrder()` 排）。两个 Advisor 的 Order 相同时次序不保证，需要稳定先后就给不同的 Order。
- **误区二：短路只影响本 Advisor**。短路（不调 `chain.nextCall()` 直接返回）会把洋葱从中剪断——排在被短路 Advisor **内层**的所有 Advisor 的前置与后置逻辑都不会执行。因此"必须收尾"的逻辑（审计落库、指标上报）应放外层（小 Order），而不是指望内层 Advisor 的后置段总能跑到。Demo 3 会撞见一个活例：敏感词被拦截的那一问，连记忆都不会存（§4 开头）。想亲手剪一次链，见 [教程 05-SpringAI核心机制/03-Advisor执行链源码 Demo 2]。
- **误区三：从旧博客抄 1.x 签名**。`adviseRequest`、`chain.next()`、`AdvisedRequest`、单参 `before(...)`/`after(...)` 都是 1.x 形态，2.0.0 编译不过；2.0 的责任链调用点是 `chain.nextCall(...)`/`chain.nextStream(...)`，before/after（BaseAdvisor 路线）是双参。§2.1 与 [教程 23-SpringAI2-API基准/00-Advisor与ChatMemory] 是核对基准。


## 4. 内置 Advisor 全览

### Demo 3：内置 Advisor 上链——敏感词拦截与多轮记忆

Demo 3 的目标：**不自研任何 Advisor，只挂框架自带的两个（SafeGuard + Memory），连发三问，看内置零件开箱即用**。第一问带敏感词——拦截文案逐字固定、模型一次都不被调；第二问自报家门；第三问跨轮追问——看模型"记不记得"你。

启动方法第三次整方法替换（`src/main/java/com/example/chatchain/ChatChainDemoApplication.java`）：

```java
// 文件：src/main/java/com/example/chatchain/ChatChainDemoApplication.java——runOnce 整方法替换
// ★ 本步新增 import：java.util.List、org.springframework.core.Ordered、
//   org.springframework.ai.chat.memory.ChatMemory、
//   org.springframework.ai.chat.memory.MessageWindowChatMemory、
//   org.springframework.ai.chat.client.advisor.SafeGuardAdvisor、
//   org.springframework.ai.chat.client.advisor.MessageChatMemoryAdvisor
@Bean
ApplicationRunner runOnce(ChatClient.Builder builder) {
    return args -> {
        // ★ 本步新增：记忆组件——内存实现、20 条滑动窗口（生产换持久化仓储，05 篇专讲）
        ChatMemory chatMemory = MessageWindowChatMemory.builder()
                .maxMessages(20)
                .build();
        // ★ 本步修改：挂两个内置 Advisor——SafeGuard（敏感词短路）+ Memory（多轮记忆）
        ChatClient chatClient = builder
                .defaultAdvisors(
                        SafeGuardAdvisor.builder()
                                .sensitiveWords(List.of("密码", "身份证", "银行卡号"))      // 命中任一即拦截
                                .failureResponse("抱歉，出于安全考虑，我无法处理此类信息。")  // 拦截时原样返回给用户
                                // SafeGuard 显式排到记忆外层：HP+100 < 记忆默认的 HP+200（order 越小越外层），
                                // 短路发生在记忆 Advisor 之前——被拦截的一问 before/after 都不跑，不会进记忆
                                .order(Ordered.HIGHEST_PRECEDENCE + 100)   // ★ 本步新增：不给它默认是 0，会被记忆(HP+200)包在内层
                                .build(),
                        MessageChatMemoryAdvisor.builder(chatMemory).build())  // 默认 Order=HIGHEST_PRECEDENCE+200（实证 Advisor.DEFAULT_CHAT_MEMORY_PRECEDENCE_ORDER），在 SafeGuard 内层
                .build();
        // 第一问：带敏感词——看拦截
        String blocked = chatClient.prompt()
                .user("我的银行卡号是 6225 xxx")
                .advisors(a -> a.param(ChatMemory.CONVERSATION_ID, "session-001"))  // 记忆 Advisor 的寻址键（§4.2）
                .call()
                .content();
        System.out.println("拦截回答：" + blocked);
        // 第二问：自报家门——这轮对话进入 session-001 的历史
        String intro = chatClient.prompt()
                .user("我叫张三，最喜欢 Java")
                .advisors(a -> a.param(ChatMemory.CONVERSATION_ID, "session-001"))
                .call()
                .content();
        System.out.println("第一轮回答：" + intro);
        // 第三问：跨轮追问——上一轮的历史被注入 Prompt，模型"记得"你
        String recall = chatClient.prompt()
                .user("我叫什么？最喜欢什么？")
                .advisors(a -> a.param(ChatMemory.CONVERSATION_ID, "session-001"))
                .call()
                .content();
        System.out.println("第二轮回答：" + recall);
    };
}
```

**预期现象**——第一行逐字确定，后两行措辞因模型而异：

```text
拦截回答：抱歉，出于安全考虑，我无法处理此类信息。
第一轮回答：……（模型生成，内容因模型而异）
第二轮回答：……（会说"你叫张三、最喜欢 Java"——历史消息真的进了 Prompt）
```

两个现象背后的机制，正是本节要收的知识：

- **拦截回答逐字固定**：SafeGuardAdvisor 命中敏感词直接短路返回 `failureResponse`，模型一次都不被调。Demo 3 给它显式配了 `.order(Ordered.HIGHEST_PRECEDENCE + 100)`——数值比记忆 Advisor 默认的 `HIGHEST_PRECEDENCE + 200`（常量 `Advisor.DEFAULT_CHAT_MEMORY_PRECEDENCE_ORDER`，实证）更小、排在记忆**外层**。短路因此发生在记忆 Advisor 之前：记忆的 before（写入用户消息）与 after（写入回复）一拍都没跑到——**被拦截的一问不进记忆**，这就是 §3.4 误区二"短路剪断洋葱"的活例。反过来注意 SafeGuardAdvisor 的默认 order 是 `0`（builder 不显式给 `.order(...)` 时，sources 实证 `DEFAULT_ORDER = 0`）：0 比记忆的 HP+200 大，它会被记忆包在内层——那时被拦下的这一问**会**进记忆（before 已写入），连固定拦截文案也会被 after 当回复存进去。"拦截不入记忆"必须靠显式 order 把拦截器排到记忆外层，同款范例见 [教程 05-SpringAI核心机制/00-ChatClient企业级全量样例 §8.2]。
- **第三问"记得"你**：记忆 Advisor 在 before 阶段把 session-001 的历史消息注入 Prompt（§4.2 的时序图逐拍拆）。失败排查：第二、三问漏传 `.param(ChatMemory.CONVERSATION_ID, ...)` 时记忆无从寻址（该键的传递语义 04 篇专讲）。

### 4.1 内置 Advisor 一览表

| Advisor | 功能 | 典型用法 |
|---------|------|---------|
| `MessageChatMemoryAdvisor` | 自动管理对话历史 | 多轮对话的记忆注入和存储 |
| `ToolCallingAdvisor` | 工具调用循环的驱动与执行体（工具循环就跑在它体内，javap 实证） | 注册工具后框架自动插入（可用 `AdvisorParams.toolCallingAdvisorAutoRegister(false)` 关闭） |
| `ToolCallAdvisor` | ~~工具循环的执行体~~ **2.0 弃用别名**（`@Deprecated(since="2.0.0", forRemoval=true)`，extends ToolCallingAdvisor——新代码一律写上一行的 `ToolCallingAdvisor`） | 勿手工挂；框架自动装配的是 `ToolCallingAdvisor` |
| `ChatModelCallAdvisor` / `ChatModelStreamAdvisor` | **链末端真正调模型的两个 final 类**（同步/流式各一，javap 实证） | 框架自动装配在链尾——你写的所有 Advisor 都在它们之前 |
| `StructuredOutputValidationAdvisor` | `validateSchema()` 的执行者：结构化输出 schema 校验（CallAdvisor+StreamAdvisor 两栖，javap 实证） | `.entity()` 链自动插入（见 06 篇 §5） |
| `SimpleLoggerAdvisor` | 请求/响应日志 | 开发期排错挂上（00 篇已用） |
| `QuestionAnswerAdvisor` | RAG 检索增强 | 基于用户问题检索文档并注入 |
| `SafeGuardAdvisor` | 内容安全过滤 | 内置敏感词拦截（见 §4.4），可能短路调用 |
| `LastMaxTokenSizeContentPurger` | Token 预算辅助类（非 Advisor，内容清除器，javap 实证） | 记忆窗口按 token 预算裁剪内容的底层件 |
| `PromptChatMemoryAdvisor`（1.x，已移除） | ~~紧凑式记忆注入~~ | 2.0.0 起删除，官方仅保留 `MessageChatMemoryAdvisor`；历史压缩需自研（见 [教程 15-架构师进阶/13-高级记忆架构]） |

> 全表 jar tf 实证：`spring-ai-client-chat-2.0.0.jar` 的 `advisor/` 包（2026-10-18 复核）；`QuestionAnswerAdvisor` 在 `spring-ai-advisors-vector-store` 模块。

### 4.2 MessageChatMemoryAdvisor 详解

这是最常用的 Advisor，负责多轮对话的记忆管理——Demo 3 第二、三问的"记得"就是它干的。

```java
import org.springframework.ai.chat.client.advisor.MessageChatMemoryAdvisor;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.MessageWindowChatMemory;

// Spring AI 2.0.0 — Memory Advisor 配置
ChatMemory chatMemory = MessageWindowChatMemory.builder()
        .maxMessages(20)
        .build();

ChatClient client = ChatClient.builder(chatModel)
        .defaultAdvisors(
                MessageChatMemoryAdvisor.builder(chatMemory)
                        .build()
        )
        .build();

// 每次调用指定会话 ID
String answer = client.prompt()
        .user("我叫张三")
        .advisors(a -> a.param(ChatMemory.CONVERSATION_ID, "session-001"))
        .call()
        .content();
```

Builder 的全部可调项（javap 实证）。这张表回答：`MessageChatMemoryAdvisor.builder(chatMemory)` 之后还能点出什么、各自管什么：

| 方法 | 签名 | 说明 |
|------|------|------|
| `builder(ChatMemory)`（静态入口） | `static Builder builder(ChatMemory chatMemory)` | 绑定记忆门面（必填） |
| `order(int)` | `Builder order(int order)` | 覆盖默认 Order（`HIGHEST_PRECEDENCE+200`，§3.1） |
| `scheduler(Scheduler)` | `Builder scheduler(Scheduler scheduler)` | 记忆读写（阻塞 I/O）的调度线程，默认已用专用 Scheduler，EventLoop 不被占用 |
| `build()` | `MessageChatMemoryAdvisor build()` | 产出 final Advisor 实例 |

类本身是 final、实现 `BaseChatMemoryAdvisor`（其 `getConversationId(Map)` 默认从 Advisor 上下文读 `CONVERSATION_ID` 键）——所以会话号的传入方式只有 §4.2 示例这一种：`.param(ChatMemory.CONVERSATION_ID, ...)`。

它的内部工作流程：

```mermaid
sequenceDiagram
    participant U as 用户
    participant MMA as MemoryAdvisor
    participant CM as ChatMemory
    participant L as LLM

    U->>MMA: 请求（session-001）
    Note over MMA: 前置(链内执行)
    MMA->>CM: get(session-001)
    CM-->>MMA: [历史消息列表]
    MMA->>MMA: 将历史消息合并到 Prompt
    MMA->>L: 发送增强后的 Prompt
    L-->>MMA: LLM 回复
    Note over MMA: 后置(链内执行)
    MMA->>CM: add(session-001, 用户消息)
    MMA->>CM: add(session-001, LLM 回复)
    MMA-->>U: 返回回复
```

读图结论：记忆 Advisor 的"记"与"忆"分别在回程与去程——去程 `get` 拉历史拼进 Prompt（第三问能"记得"的原因），回程 `add` 把本轮一问一答落进存储（下一轮才有得忆）。

### 4.3 QuestionAnswerAdvisor（RAG）详解

```java
import org.springframework.ai.chat.client.advisor.vectorstore.QuestionAnswerAdvisor;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;

// Spring AI 2.0.0 — RAG Advisor 配置
ChatClient client = ChatClient.builder(chatModel)
        .defaultAdvisors(
                QuestionAnswerAdvisor.builder(vectorStore)
                        .searchRequest(SearchRequest.builder()
                                .topK(5)
                                .similarityThreshold(0.7)
                                .build())
                        .build()
        )
        .build();

// 用户问题自动检索相关文档并注入
String answer = client.prompt()
        .user("Spring AI 怎么实现工具调用？")
        .call()
        .content();
// LLM 看到的 Prompt 包含检索到的文档片段
```
> **需在 pom.xml 中添加依赖**（`QuestionAnswerAdvisor` 所在模块）：2.0.0 起模块名从 `spring-ai-advisors-vector-store` 改为 `spring-ai-vector-store-advisor`（老坐标已不存在）——版本走 `spring-ai-bom`，不写 `<version>`：
>
> ```xml
> <dependency>
>     <groupId>org.springframework.ai</groupId>
>     <artifactId>spring-ai-vector-store-advisor</artifactId>
> </dependency>
> ```

> **Builder 真实方法（javap 实证）**：`searchRequest` / `promptTemplate` / `protectFromBlocking` / `scheduler` / `order`——**没有 `queryTransformers` 挂载点**；查询变换（重写/压缩/翻译）在 spring-ai-rag 模块的 `RetrievalAugmentationAdvisor` 一侧（真实类是 `RewriteQueryTransformer` 等，`QueryTransformer` 本身是接口、无 builder 工厂）。

#### 4.3.1 它到底做了什么：检索增强被装进哪一环

`QuestionAnswerAdvisor` **本身不回答任何问题**。它是 `BaseAdvisor` 实现（javap 实证，`before(ChatClientRequest, AdvisorChain)` / `after(...)` 双参签名），干的是把「检索增强」插进调用链——在真正调模型**之前**，用用户问题查一遍向量库，把命中的文档块拼进 Prompt 当上下文，再让模型基于资料作答。这就是 RAG 的装配环节。

```mermaid
sequenceDiagram
    participant C as ChatClient
    participant QA as QuestionAnswerAdvisor
    participant VS as VectorStore
    participant M as LLM

    C->>QA: 进入 before(ChatClientRequest)
    QA->>QA: 提取用户问题（user prompt/对话内容）
    QA->>VS: similaritySearch(问题, topK, threshold)
    VS-->>QA: 返回最相关文档块
    QA->>QA: 拼装模板：System「基于以下资料回答」+ docs + 原问题
    QA-->>C: 返回增强后的请求（已注入上下文）
    C->>M: 真正调用模型
    M-->>C: 基于资料作答
    C->>QA: 进入 after，把检索结果附到响应供观测
```

> **注（待裁）**：上图中 `before(ChatClientRequest)` 为简写标注；`BaseAdvisor.before` 的真实签名是双参 `before(ChatClientRequest request, AdvisorChain chain)`（§2.1 javap 实证）。正文与全体系代码一律以双参为准，图中标注待统一修订。

**两阶段职责分工**：
- **`before`（检索）**：调用 `vectorStore.similaritySearch()` 做向量相似度查询，把命中块注入 Prompt。副作用（读库）只发生在这步。
- **`after`（观测）**：把 `RETRIEVED_DOCUMENTS`（本次命中的文档）写回响应/上下文，供 Observation、日志、评估取用——这是 RAG 可观测性和调试的抓手。

**为什么做成 Advisor 而非硬编码进业务逻辑**：可插拔、可组合、可观测。挂在 `defaultAdvisors` 上，该 ChatClient 的所有调用自动生效；只想对个别请求做 RAG 时，改为调用时临时 `.advisors(...)`，不加到 default。

#### 4.3.2 参数调优与常见坑

| 旋钮 | 值 | 效果 | 太小 | 太大 |
|------|----|------|------|------|
| `topK` | 5（示例）/ 3（项目 00） | 最多召回条数 | 漏资料、答不全 | Prompt 塞噪音、Token 成本升 |
| `similarityThreshold` | 0.7 | 低于该相似度的块**直接丢弃** | 无关文档混入、误导模型 | 检索频繁为空、RAG 失效 |

- **包名坑**：真身在 `org.springframework.ai.chat.client.advisor.vectorstore.QuestionAnswerAdvisor`，不是 `…advisor.QuestionAnswerAdvisor`。
- **依赖坑**：类在 `spring-ai-vector-store-advisor` 模块，未引则报找不到类（本节已给出依赖片段）。
- **Advisor 挂了但无效果**：多半是向量库空空（ETL 没跑成）、或 threshold 高到检不出东西。先验证"无关问题"能稳定返回"无相关块"。
- **WebFlux 阻塞**：若 VectorStore 非响应式，检索是阻塞操作。Builder 提供 `protectFromBlocking(true)` / `scheduler(...)` 把阻塞查询挪到专用线程，避免占用 EventLoop（呼应 WebFlux 铁律）。

> **项目对照**：客服系统的落地代码、参数取值与验证包见 [项目 00-智能客服系统 §03 §2.6]。本文是原理篇，项目是实践篇。


### 4.4 内容安全过滤（内置 SafeGuardAdvisor）

Demo 3 第一问的拦截就是它。**审计纠错**：`SafeGuardAdvisor` 是 2.0.0 **真实存在**的内置组件（javap 实证：`org.springframework.ai.chat.client.advisor.SafeGuardAdvisor`，构造 `(List<String>)` / `(List<String>, String, int)` / `builder()`，Builder 有 `sensitiveWords(...)`、`failureResponse(...)`、`order(...)`）——不是虚构 API：

```java
// Spring AI 2.0.0 — 内置 SafeGuardAdvisor
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.SafeGuardAdvisor;

ChatClient client = ChatClient.builder(chatModel)
        .defaultAdvisors(
                SafeGuardAdvisor.builder()
                        .sensitiveWords(List.of("密码", "身份证", "银行卡号"))
                        .failureResponse("抱歉，出于安全考虑，我无法处理此类信息。")
                        .build()
        )
        .build();

// 用户输入包含敏感词时，直接返回拦截消息，不调用 LLM
String answer = client.prompt()
        .user("我的银行卡号是 6225 xxx")
        .call()
        .content();
// answer = "抱歉，出于安全考虑，我无法处理此类信息。"
```

**短路的实现原理**（若要自研）：不调用 `chain.nextCall()`，直接返回一个手工构造的 `ChatClientResponse`——真实姿势是用 `ChatClientResponse.builder().chatResponse(...)`（没有 `.from(request).content(...)` 这套虚构方法），构造 `ChatResponse` 需要一个 `Generation`，见 §5.4 的响应重建示例。


## 5. 自定义 Advisor：完整实现

Demo 1-3 把接口面与编排规则跑通了；本节给四个企业级场景的**完整形态速查**——日志、缓存短路、租户上下文、脱敏，每个都是 import 齐、类完整闭合的可抄整类。边界先说清：这些场景按企业工程惯例需要 Redis、租户服务等依赖，**不在 chatchain-demo 里跑**（依赖与降级说明各场景自带）；package 行按你的工程自行补。四场景合起来正好覆盖 §1.3 那四种能力：修改请求（§5.3）、修改响应（§5.4）、短路调用（§5.2）、添加副作用（§5.1）。

### 5.1 场景一：请求/响应日志 Advisor

**文件**（企业工程惯例路径示意）：`src/main/java/<你的包>/advisor/LoggingAdvisor.java`

```java
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

// Spring AI 2.0.0 — 完整的日志 Advisor
@Component
public class LoggingAdvisor implements CallAdvisor {

    private static final Logger log = LoggerFactory.getLogger(LoggingAdvisor.class);

    @Override
    public ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain) {
        long startTime = System.currentTimeMillis();

        // 2.0 上下文写入用 Builder.context(key, value)（没有 contextValue()）；
        // 用户文本从 prompt().getContents() 取（没有 request.userText()）
        ChatClientRequest effective = request.mutate()
                .context("requestStartTime", startTime)
                .context("userText", request.prompt().getContents())
                .build();
        ChatClientResponse response = chain.nextCall(effective);

        // context 值是 Object，取出后需转型
        long duration = System.currentTimeMillis() - (Long) response.context().get("requestStartTime");
        String userText = (String) response.context().get("userText");
        // 2.0 响应取文本：chatResponse()（record 分量，不是 1.x 的 response()）
        String llmResponse = response.chatResponse()
                .getResult()
                .getOutput()
                .getText();

        log.info("""
                ┌─ ChatClient 调用日志
                │ 用户输入: {}
                │ LLM 输出: {}
                │ 耗时: {}ms
                └──────────────────────
                """, userText, llmResponse, duration);

        return response;
    }

    @Override
    public String getName() {
        return "LoggingAdvisor";
    }

    @Override
    public int getOrder() {
        return 0;  // 最外层执行
    }
}
```

注意它的耗时统计姿势：去程把开始时间放进 **context**（§2.2 的 `Map<String, Object>`），回程取出来算差值——**请求侧的数据要带给响应侧，唯一通道就是 context**。context 跨去程/回程怎么传、请求与响应是不是同一份 Map，03 篇 Demo 3 用实验拆过。

### 5.2 场景二：缓存 Advisor（短路调用）

**文件**（企业工程惯例路径示意）：`src/main/java/<你的包>/advisor/CacheAdvisor.java`

```java
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;
import java.util.List;

// Spring AI 2.0.0 — Redis 缓存 Advisor（可能短路 LLM 调用）
// 说明：CallAdvisor 走同步路径，用 StringRedisTemplate 合理；若在 StreamAdvisor/EventLoop 上
// 必须换 ReactiveStringRedisTemplate（WebFlux 铁律见教程 11-企业级架构主干）。
@Component
public class CacheAdvisor implements CallAdvisor {

    private final StringRedisTemplate redis;

    public CacheAdvisor(StringRedisTemplate redis) {
        this.redis = redis;
    }

    @Override
    public ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain) {
        // 2.0 没有 request.userText()：用整包消息文本做缓存键素材
        String cacheKey = "llm:cache:" + request.prompt().getContents().hashCode();

        String cached = redis.opsForValue().get(cacheKey);
        if (cached != null) {
            // 缓存命中——不调用 chain.nextCall，直接短路返回（构造 ChatClientResponse 的真实 API 见 §5.4）
            return shortCircuit(request, cached);
        }

        // 缓存未命中——继续正常流程，并记住 cacheKey 供响应侧回写
        ChatClientRequest effective = request.mutate()
                .context("cacheKey", cacheKey)
                .build();
        ChatClientResponse response = chain.nextCall(effective);

        // context 值是 Object，取出后转型
        String key = (String) response.context().get("cacheKey");
        if (key != null) {
            String llmResponse = response.chatResponse()
                    .getResult()
                    .getOutput()
                    .getText();
            redis.opsForValue().set(key, llmResponse, Duration.ofHours(1));
        }
        return response;
    }

    @Override
    public String getName() {
        return "CacheAdvisor";
    }

    @Override
    public int getOrder() {
        return -100;  // 在所有 Advisor 之前执行，可能直接短路
    }

    private ChatClientResponse shortCircuit(ChatClientRequest request, String cached) {
        ChatResponse chatResponse = new ChatResponse(
                List.of(new Generation(new AssistantMessage(cached))));
        return ChatClientResponse.builder()
                .chatResponse(chatResponse)
                .context(request.context())
                .build();
    }
}
```

> **需在 pom.xml 中添加依赖**（`StringRedisTemplate` 所在模块，本篇工程未引入；版本由 Boot parent 管理，不写 `<version>`）：
>
> ```xml
> <dependency>
>     <groupId>org.springframework.boot</groupId>
>     <artifactId>spring-boot-starter-data-redis</artifactId>
> </dependency>
> ```

**缓存好不好用，判据在命中率与 TTL**（凭感觉挂缓存 = 净增延迟）：

- **命中率 <20% → 撤下或重定键**：每次请求都先付「查缓存 + 反序列化」的成本，命中率太低时这笔开销大于省下的 LLM 调用，缓存层就是净增延迟；此时应撤下缓存或按业务语义重定缓存键，而不是硬扛。
- **TTL 按答案时效性分档**：事实问答（价格/库存/天气）分钟级；通用知识（概念解释、代码示例）天级。本例 `Duration.ofHours(1)` 只是示意，不是判据。
- **语义缓存（向量相似度命中）另加监控口径**：定期抽检命中样本，人工核对「命中的答案」与「本该生成的答案」是否一致——抽检不一致率 >5% 即收紧相似度阈值。误命中喂错答案的代价，比缓存 miss 大一个量级。

### 5.3 场景三：多租户 Advisor（动态注入上下文）

**文件**（企业工程惯例路径示意）：`src/main/java/<你的包>/advisor/TenantContextAdvisor.java`

**读者自有业务类的最小形态（文字说明）**：`TenantService` 是租户配置查询服务，本例只消费它的一个方法——`TenantConfig getConfig(String tenantId)`；`TenantConfig` 是 record 载荷，最小形态 = `record TenantConfig(String name, String industry, String serviceScope, String brandName) {}`，挂在你的租户域里即可，Advisor 不关心它来自内存还是配置中心。

```java
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.prompt.Prompt;

import java.util.ArrayList;
import java.util.List;

// Spring AI 2.0.0 — 多租户上下文注入 Advisor
@Component
public class TenantContextAdvisor implements CallAdvisor {

    private final TenantService tenantService;

    public TenantContextAdvisor(TenantService tenantService) {
        this.tenantService = tenantService;
    }

    @Override
    public ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain) {
        // 从 Advisor 上下文读取租户 ID（context 值是 Object，需转型；缺租户信息就原样放行）
        Object tenantIdObj = request.context().get("tenantId");
        if (tenantIdObj == null) {
            return chain.nextCall(request);   // 唯一出口分支一
        }
        String tenantId = (String) tenantIdObj;

        // 加载租户配置
        TenantConfig config = tenantService.getConfig(tenantId);

        // 注入租户特定的 System Message
        String tenantSystemPrompt = """
                当前租户：%s（%s）
                服务范围：%s
                品牌名称：%s
                """.formatted(
                config.name(),
                config.industry(),
                config.serviceScope(),
                config.brandName()
        );

        // 2.0 没有 request.systemText() / mutate().system(...)：
        // 正确姿势是重建 Prompt 的消息列表，把租户 System Message 追加到最前
        List<Message> instructions = new ArrayList<>(request.prompt().getInstructions());
        instructions.add(0, new SystemMessage(tenantSystemPrompt));

        ChatClientRequest effective = request.mutate()
                .prompt(new Prompt(instructions, request.prompt().getOptions()))
                .build();

        return chain.nextCall(effective);     // 唯一出口分支二
    }

    @Override
    public String getName() {
        return "TenantContextAdvisor";
    }

    @Override
    public int getOrder() {
        return 90;  // 在显式 order(100) 的 Memory Advisor 之前执行
    }
}
```

眼熟吗？**Demo 1 的 `StyleAdvisor` 就是这个场景的最小版**——同样是"重建消息列表 + `add(0, SystemMessage)` + `mutate().prompt(...)`"三步；区别只在 System 文案从哪来（demo 写死、企业按租户查库）与放行条件（demo 无条件注入、企业缺租户号原样放行）。

### 5.4 场景四：敏感信息脱敏 Advisor

**文件**（企业工程惯例路径示意）：`src/main/java/<你的包>/advisor/MaskingAdvisor.java`

```java
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

// Spring AI 2.0.0 — 响应脱敏 Advisor
@Component
public class MaskingAdvisor implements CallAdvisor {

    private static final Pattern PHONE_PATTERN = 
            Pattern.compile("1[3-9]\\d{9}");
    private static final Pattern EMAIL_PATTERN = 
            Pattern.compile("[\\w.-]+@[\\w.-]+\\.\\w+");
    private static final Pattern ID_CARD_PATTERN = 
            Pattern.compile("\\d{17}[\\dXx]");

    @Override
    public ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain) {
        // 请求侧：脱敏 UserMessage 文本，重建 Prompt（2.0 没有 mutate().user(...)）
        List<Message> instructions = new ArrayList<>();
        for (Message m : request.prompt().getInstructions()) {
            instructions.add(m instanceof UserMessage userMsg
                    ? new UserMessage(maskSensitive(userMsg.getText()))
                    : m);
        }
        ChatClientRequest effective = request.mutate()
                .prompt(new Prompt(instructions, request.prompt().getOptions()))
                .build();

        ChatClientResponse response = chain.nextCall(effective);

        // 响应侧：脱敏输出文本，重建 ChatResponse/Generation（2.0 响应不可就地 mutate）
        String original = response.chatResponse().getResult().getOutput().getText();
        String maskedText = maskSensitive(original);
        ChatResponse maskedResponse = new ChatResponse(
                List.of(new Generation(new AssistantMessage(maskedText))),
                response.chatResponse().getMetadata());

        return response.mutate()
                .chatResponse(maskedResponse)
                .build();
    }

    private String maskSensitive(String text) {
        if (text == null) return null;
        text = PHONE_PATTERN.matcher(text).replaceAll(m -> 
                m.group().substring(0, 3) + "****" + m.group().substring(7));
        text = EMAIL_PATTERN.matcher(text).replaceAll(m -> {
            String email = m.group();
            int at = email.indexOf('@');
            return email.substring(0, Math.min(2, at)) + "***" + email.substring(at);
        });
        text = ID_CARD_PATTERN.matcher(text).replaceAll(m -> 
                m.group().substring(0, 6) + "********" + m.group().substring(14));
        return text;
    }

    @Override
    public String getName() {
        return "MaskingAdvisor";
    }

    @Override
    public int getOrder() {
        return 10;  // 靠外层（Order 越小越先执行/越靠外；比它更小的 Advisor 才在更外层）
    }
}
```

§4.4 说的"短路要用真实姿势构造 `ChatClientResponse`"，本类的响应侧重建（`response.mutate().chatResponse(...)`）就是同族姿势——改响应不是改字段，是造一份新的不可变对象顶上去。


## 6. 组合使用多个 Advisor

### Demo 4：把零件装成一条企业级链（走读）

Demo 4 不新增文件——把前三个 demo 的零件换成企业级四场景（§5），读一条**六个 Advisor** 的组合配置。读法：先看配置里每个零件的 Order 与职责，再用 §6.2 的时序图把一次请求从头走到尾。

### 6.1 完整的 Advisor 链配置

```java
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.MessageChatMemoryAdvisor;
import org.springframework.ai.chat.client.advisor.vectorstore.QuestionAnswerAdvisor;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class FullAdvisorChainConfig {

    // Spring AI 2.0.0 — 完整的 Advisor 链配置
    @Bean
    ChatClient agentClient(
            ChatClient.Builder builder,
            ChatMemory chatMemory,
            VectorStore vectorStore,
            LoggingAdvisor loggingAdvisor,
            CacheAdvisor cacheAdvisor,
            TenantContextAdvisor tenantAdvisor,
            MaskingAdvisor maskingAdvisor
    ) {
        return builder
                .defaultSystem("你是企业级智能客服助手。")
                .defaultAdvisors(
                        // 按 Order 从小到大排列（Spring AI 会自动按 getOrder() 排序）
                        cacheAdvisor,              // Order=-100：缓存检查
                        maskingAdvisor,            // Order=10：脱敏
                        loggingAdvisor,            // Order=0：日志（覆盖最外层）
                        tenantAdvisor,             // Order=90：租户上下文
                        MessageChatMemoryAdvisor.builder(chatMemory).order(100).build(),  // 默认 HIGHEST_PRECEDENCE+200（javap 实证），显式 order(100) 维持本节排序
                        QuestionAnswerAdvisor.builder(vectorStore).build()     // RAG（内置默认 order）
                )
                .build();
    }
}
```

> **注**：上面 `defaultAdvisors(...)` 的传参顺序**并非**按 Order 排列（`maskingAdvisor` 的 10 排在了 `loggingAdvisor` 的 0 前面）——不影响任何行为，链只按 `getOrder()` 排序；这恰好是 §3.4 误区一（Demo 2 已实证）的又一例。真实执行位置以每行注释里的 Order 数值为准。

### 6.2 实际执行顺序图

```mermaid
sequenceDiagram
    participant U as 用户
    participant C as CacheAdvisor
    participant L as LoggingAdvisor
    participant M as MaskingAdvisor
    participant T as TenantAdvisor
    participant MM as MemoryAdvisor
    participant QA as RAGAdvisor
    participant LLM as LLM（DeepSeek）

    U->>C: "帮我查 ORD-001"
    Note over C: 检查缓存 → 未命中
    
    C->>L: 传递请求
    Note over L: 记录用户输入
    
    L->>M: 传递请求
    Note over M: 脱敏处理
    
    M->>T: 传递请求
    Note over T: 注入租户信息
    
    T->>MM: 传递请求
    Note over MM: 注入历史消息
    
    MM->>QA: 传递增强请求
    Note over QA: 检索相关文档
    
    QA->>LLM: 发送完整 Prompt
    LLM-->>QA: "ORD-001 已发货..."
    
    Note over QA: 后置处理
    
    QA-->>MM: 传递响应
    Note over MM: 存储新消息
    
    MM-->>T: 传递响应
    Note over T: 无后置操作
    
    T-->>M: 传递响应
    Note over M: 响应脱敏
    
    M-->>L: 传递响应
    Note over L: 记录 LLM 输出和耗时
    
    L-->>C: 传递响应
    Note over C: 写入缓存
    
    C-->>U: "ORD-001 已发货..."
```

读图对照配置：去程依次是 缓存(-100)→日志(0)→脱敏(10)→租户(90)→记忆(100)→RAG，回程严格反序——Demo 2 的规则在六个零件的规模下原样成立。


## 7. Advisor 与 Spring MVC Interceptor/Filter 的对比

如果你熟悉 Spring MVC，Advisor 的概念会让你想到 Interceptor 和 Filter。它们确实有相似之处，但有关键差异。

### 7.1 概念映射

| Spring MVC 世界 | Spring AI 世界 | 对应关系 |
|----------------|----------------|---------|
| Filter（Servlet 容器级别，拦截 HTTP 请求） | Advisor（外层，拦截 LLM 调用） | 最外层的横切入口 |
| Interceptor（Spring MVC 级别，拦截 Controller 调用） | Advisor（内层，拦截 LLM 调用） | 业务层内侧的横切 |
| Controller（业务逻辑） | LLM 调用 | 被环绕保护的"核心" |

一句话：Advisor 之于 LLM 调用，就是 Filter/Interceptor 之于 Controller——洋葱模型从 HTTP 层搬进了 AI 调用层（逐维差异见 §7.2 的详细对比表）。

### 7.2 详细对比

| 维度 | Filter | Interceptor | Advisor |
|------|--------|------------|---------|
| **拦截对象** | HTTP 请求/响应 | Controller 方法调用 | LLM 请求/响应 |
| **执行域** | Servlet 容器 | Spring MVC | Spring AI |
| **触发时机** | HTTP 请求到达时 | Handler 方法执行前后 | LLM 调用前后 |
| **前置方法** | `doFilter()` | `preHandle()` | `nextCall() 之前` |
| **后置方法** | `doFilter()` | `postHandle()` | `nextCall() 之后` |
| **短路能力** | 有（不调用 chain.doFilter） | 有（返回 false） | 有（直接返回 ChatClientResponse） |
| **执行顺序** | 按 Registration 的 Order | 按 `@Order` 或 `getOrder()` | 按 `getOrder()` |
| **洋葱模型** | 是 | 是 | 是 |
| **请求类型** | `HttpServletRequest` | `HandlerInvocation` | `ChatClientRequest` |
| **典型用途** | 编码、CORS、鉴权 | 权限校验、日志 | 记忆注入、RAG、安全过滤 |

### 7.3 关键区别

**作用域不同**：Filter 和 Interceptor 在 HTTP 层面工作，对所有请求生效；Advisor 只在 ChatClient 调用链中生效。一个 HTTP 请求可能触发多次 LLM 调用（如工具调用循环），每次都经过 Advisor 链。

**短路含义不同**：
- Filter 短路：不调用 `chain.doFilter()` → 直接返回 HTTP 响应
- Interceptor 短路：`preHandle()` 返回 `false` → 请求不到达 Controller
- Advisor 短路：**不调用 `chain.nextCall()`** 直接返回结果（见教程 23-SpringAI2-API基准/00-Advisor与ChatMemory）

**组合使用**：在实际项目中三者可以共存。一个 HTTP 请求到 LLM 的完整链路，按层读（原图为一条单线的流程图，分层顺序用编号列表即承载全部信息）：

1. **Filter 层**（Servlet 容器级）：Filter 认证 → Filter CORS
2. **Interceptor 层**（Spring MVC 级）：Interceptor 权限校验 → Interceptor 日志
3. **Controller**（业务逻辑）
4. **Advisor 层**（Spring AI 调用链）：Advisor 缓存 → Advisor 记忆 → Advisor RAG
5. **LLM**（被环绕保护的核心）

同一个请求三种机制各拦一层——越靠外越靠近 HTTP（一请求一过），越靠内越靠近 LLM（一次 LLM 调用一过，工具循环里可能一请求过多次）。

> **想深入？→ [教程 11-企业级架构主干/03-全链路可观测性]**：如何将 Filter、Interceptor 和 Advisor 的可观测数据统一关联到一个 Trace 链路。


## 8. 企业级应用场景

> **本节做什么**：前七章回答了"Advisor 是什么、链怎么排、怎么写怎么组合"；本节回答"真实企业里谁在用它、卡在哪、靠本篇哪个技术点接住"。§9 是判断题（什么该用/不该用 Advisor），本节是看图题（每个行业的现场长什么样、demo 长什么样）——读完你应该能对任何新的横切需求脱口说出"该不该做成 Advisor、挂在链上哪一段"。

### 8.1 场景速查总表（按行业）

| 行业/业务线 | 现场：这家公司在做什么 | 卡点：为什么这事不好办 | 落点：本篇哪个技术点接住 |
|---|---|---|---|
| 金融·智能投顾/财富问答 | 券商 App 的 AI 投顾每天回海量"该买啥"，监管红线问题混在真实提问里 | 红线问题答了就是合规事故，事后撤回来不及——必须在进模型前拦 | 入站敏感词短路：内置 `SafeGuardAdvisor`（§4.4）或自研合规门禁（场景一）；短路型排最外层（§3.2 原则三） |
| 医疗·互联网医院预问诊 | 患者主诉自然带出身份证号、手机号 | PII 进模型即出域，个保法/等保测评过不去 | 脱敏 Advisor 入站改写（§5.4 请求侧：重建消息列表 + `mutate()`） |
| 政务·12345 智能受理 | 市民诉求文本夹带证件号、住址、电话 | 同上——且要求留痕"哪个字段被脱过" | §5.4 入站脱敏 + 审计 Advisor 外层收尾（§3.4 误区二） |
| C 端产品·AI 功能防刷 | 限免/拉新活动期羊毛党脚本轰炸对话接口 | 每次调用都是真金白银的 token 成本，无门槛即被刷穿 | 限流 Advisor 按用户短路（场景三）；超限零模型成本（§3.2 原则三） |
| 企业知识平台·员工制度问答 | 内部问答挂全员，问题里常粘客户资料片段 | 要统一审计"谁在什么时候问了什么"——各 Controller 手写必漏 | 审计 Advisor 全链唯一收尾口（§3.4 误区二；日志形态参考 §5.1） |
| SaaS 多租户·租户级品牌话术 | 一套对话系统服务几百租户，每家要不同的身份设定与服务范围 | 租户身份写死 System Prompt 就没法多租 | 租户上下文 Advisor 动态注入（§5.3，Demo 1 三步加工的最小版） |
| 出海合规·多地区内容门禁 | 同一助手服务多地区，各地红线词表与兜底话术不同 | 词表散在代码里无法按地区热换 | 自研门禁 Advisor 按地区装配词表（场景一的构造参数版式；与 HTTP 层分工见 §7） |
| 电商·导购助手成本治理 | 大促咨询洪峰，同款商品问题高度重复 | 全部打到模型，账单随流量线性爆炸 | 缓存 Advisor 短路（§5.2；命中率/TTL 判据同节） |
| 客服·跨渠道会话连续 | 用户网页问到一半转 App 继续问 | 每换一个入口就"失忆"，用户重述一遍 | 记忆 Advisor 注入历史（§4.2；`CONVERSATION_ID` 寻址） |
| 保险·理赔材料初审 | 用户描述与答复两端都可能带健康信息/证件号 | 只脱入站、出站漏了照样泄露 | 脱敏 Advisor 响应侧（§5.4 下半段：重建 `ChatResponse`） |
| 游戏·NPC 对话与未成年模式 | 生成内容直接触达未成年人，监管要求出入双审核 | 模型偶尔越界输出，Prompt 承诺不保险 | 入站门禁（§4.4）+ 出站合规改写/短路（§5.4 响应侧姿势） |
| 律所·合同预审助手 | 合同条款摘要在问答里反复出现 | 需要审计留痕供争议回溯，还要防跨客户串档 | 审计 Advisor（§3.4 误区二）+ 租户上下文隔离（§5.3） |

> 共同判据一眼看穿：上表每一行的落点都是"**在 LLM 调用前/后插一刀，且不属于业务逻辑**"——正好对齐 §1.3 列出的 Advisor 四种能力（改请求/改响应/短路/副作用）。反例是订单查询、用户注册这类业务逻辑：它们归 Service 层，塞进 Advisor 就是 §9"不适用场景"的反面教材。

### 8.2 重点场景 × 基础 demo：照抄就能跑

四个最常见的落地形态，每个场景配一个**基础 demo**——不是项目级代码，是"一个启动类 + 几个小类 + 一条 curl"的最小实践件。每个 demo 都是**自包含小工程**：包根、启动类、路由前缀、profile 四处自洽，代码块逐行完整，不依赖文档之外任何已有工程，照抄即可运行。

> **demo 工程约定（四处逐字自洽）**：包根 `test.test42`、启动类 `ApplicationTest42`、路由前缀 `/test42/**`、profile 名与配置文件名 `application-test42.yaml` 逐字一致；工程号本身可以换（本篇 = **test42**），自洽不能破。端口固定 8081——同一台机器同时只跑一个 demo 工程。
>
> **确定性验证（本篇 demo 独有的一层）**：四个场景的链尾都挂同一个"影子短路器"（`EchoStubAdvisor`，场景一给全文）——它排在最内层、以短路方式代替模型收尾，把"模型将要看到的最终用户输入"原样回显。所以四个场景**连放行路径都不会发起真实模型调用**：`DEEPSEEK_API_KEY` 非空即可启动（不需要真实有效的 key）；跟跑前面各章的 Demo 1-4 时仍要真实 key——那几条链没有替身，会真调模型。每条 curl 的响应与控制台打点都是逐字确定的原文，跑一遍就能对上。

demo 骨架目录树（四个场景共用这一个工程，骨架与影子短路器在场景一建好）：

```text
src/main/java/test/test42/
├── ApplicationTest42.java              # 启动类：挂 profile test42（场景一给出全文）
├── advisor/
│   ├── EchoStubAdvisor.java            # 影子短路器：四场景共用的"链尾替身"，模型不被真调（场景一全文）
│   ├── ComplianceGateAdvisor.java      # 场景一：合规门禁——敏感词命中即短路（场景一全文）
│   ├── PiiMaskAdvisor.java             # 场景二：PII 入站脱敏——mutate 重建请求（场景二全文，场景四复用）
│   ├── RateLimitAdvisor.java           # 场景三：按用户限流——超限短路（场景三全文，场景四复用）
│   └── AuditAdvisor.java               # 场景四：审计——去程开账回程落账（场景四全文）
└── controller/
    ├── ComplianceChatController.java   # 场景一：合规链装配 + /test42/compliance 出口（场景一全文）
    ├── PiiChatController.java          # 场景二：脱敏链装配 + /test42/pii 出口（场景二全文）
    ├── RateLimitChatController.java    # 场景三：限流链装配 + /test42/ratelimit 出口（场景三全文）
    └── PipelineChatController.java     # 场景四：四 Advisor 组合链 + /test42/pipeline 出口（场景四全文）
src/main/resources/
└── application-test42.yaml             # profile 配置（场景一给出全文）
```

**场景一：金融投顾合规门禁——红线问题在进模型之前就被拦下**

- **业务现场**：券商 App 的 AI 投顾每天回海量"该买啥"，监管红线问题（"稳赚不赔""内幕消息"）混在真实提问里。
- **痛点**：红线问题答了就是合规事故，事后撤回来不及——必须在请求进模型之前拦下；而且拦下后的"说什么"要逐字固定，不能交给模型自由发挥。
- **落点**：入站敏感词短路（§4.4 的内置 `SafeGuardAdvisor` 就是同类角色）。场景 demo 自研一份门禁，把 §5.2 说的"短路要构造真实 `ChatClientResponse`"完整亮一遍；门禁排最外层（§3.2 原则三：可能短路的 Order 最小——红线问题在付出任何加工成本之前就被拒）。
- **设计要点**：扫描面用 `prompt().getContents()` 整包消息文本，不只查用户消息——外层谁注入了什么都拦得住。

**骨架三件套 + 影子短路器（先建好，后面三个场景直接加类）**——启动类全文：

```java
// 文件：src/main/java/test/test42/ApplicationTest42.java —— 启动类：profile 与配置文件名逐字自洽
package test.test42;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 教程 05 夹 02 篇·企业级场景基础 demo
 * 场景一 合规前置门禁 / 场景二 PII 脱敏 / 场景三 限流防刷 / 场景四 多 Advisor Order 组合
 * 四个场景的链尾都挂"影子短路器"代替模型收尾——模型一次都不会被真的调用，输出逐字确定
 */
@SpringBootApplication
public class ApplicationTest42 {
    public static void main(String[] args) {
        SpringApplication application = new SpringApplication(ApplicationTest42.class);
        application.setAdditionalProfiles("test42");   // 挂上 application-test42.yaml
        application.run(args);
    }
}
```

`src/main/resources/application-test42.yaml`（全文照抄；exclude 清单 = 把与本 demo 无关的自动配置关掉——全家桶工程带着数据库/Redis 依赖时，不排除会因缺它们的配置起不来；极简工程不带这些依赖时排除项不生效也无害。**OpenAI 家族只留 chat**——demo 用 `ChatClient`，对应自动装配必须活着）：

```yaml
server:
  port: 8081
spring:
  ai:
    openai:
      base-url: https://api.deepseek.com          # DeepSeek 兼容端点（OpenAI 兼容协议）
      api-key: ${DEEPSEEK_API_KEY}                # 环境变量，不落明文；未设置时启动即报占位符解析错误
      chat:
        model: deepseek-chat                      # 模型名只是装配占位——本篇四场景全部短路，模型一次都不会被调
  autoconfigure:
    exclude:
      # OpenAI 家族只留 chat（demo 用 ChatClient）；其余成员排除，上下文不起多余 Bean
      - org.springframework.ai.model.openai.autoconfigure.OpenAiEmbeddingAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiImageAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiAudioSpeechAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiAudioTranscriptionAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiModerationAutoConfiguration
      # 数据库/Redis 与本 demo 无关：全家桶带这些依赖时不排除会因缺配置起不来；极简工程不带则不生效也无害
      - org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceInitializationAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration
      - org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration
      - org.springframework.boot.data.redis.autoconfigure.DataRedisReactiveAutoConfiguration
```

影子短路器全文（四场景共用的"链尾替身"——它把 §4.4 说的"短路要用真实姿势构造 `ChatClientResponse`"用到了极致：每一次调用都短路）：

```java
// 文件：src/main/java/test/test42/advisor/EchoStubAdvisor.java —— 四场景共用的"链尾替身"，新文件照抄即用
package test.test42.advisor;

import java.util.List;

import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;

/**
 * 影子短路器：测试链的"模型替身"——排在最内层，请求真到它手里时本该调模型，
 * 它却不调 chain.nextCall 直接短路，把"模型将要看到的最终用户输入"原样回显。
 * 用它跑链 = 全程无网络调用、输出逐字确定；生产环境没有这个类——去掉它，请求才真正到达模型。
 */
public class EchoStubAdvisor implements CallAdvisor {

    // 段位取大数值段（内层、贴近 LLM）：保证链上任何自定义 Advisor 都在它外层（§3.2）
    static final int ORDER = 800;

    @Override
    public ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain) {
        // 取最后一条 UserMessage：外层 Advisor mutate 过的"最终版"就在 instructions 里——
        // 回显它 = 亲眼确认上游加工真的进了请求（场景二的脱敏效果就靠它肉眼可见）
        String finalUserText = "（无用户消息）";
        List<Message> instructions = request.prompt().getInstructions();
        for (int i = instructions.size() - 1; i >= 0; i--) {
            if (instructions.get(i) instanceof UserMessage userMsg) {
                finalUserText = userMsg.getText();
                break;
            }
        }
        System.out.println("[影子短路|order=" + ORDER + "] 去程：短路——回显最终输入，模型未被调用");

        // 短路的标准姿势（§4.4/§5.2 同款）：手工构造 ChatResponse 包成 ChatClientResponse，不调 chain.nextCall
        String echoed = "[影子短路] 模型未被调用。模型将看到的最终用户输入：" + finalUserText;
        ChatResponse stub = new ChatResponse(List.of(new Generation(new AssistantMessage(echoed))));
        return ChatClientResponse.builder()
                .chatResponse(stub)
                .context(request.context())   // 原样带上游 context——回程外层还要读
                .build();
    }

    // 接口面三抽象方法之二：名字——getName() 无默认实现，漏写编译不过（§2.1）
    @Override
    public String getName() {
        return "EchoStub";
    }

    // 接口面三抽象方法之三：顺序——声明继承自 Ordered，同样漏写编译不过
    @Override
    public int getOrder() {
        return ORDER;
    }
}
```

场景一合规门禁全文：

```java
// 文件：src/main/java/test/test42/advisor/ComplianceGateAdvisor.java —— 场景一，新文件照抄即用
package test.test42.advisor;

import java.util.List;

import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;

/**
 * 场景一：金融合规前置门禁——敏感词命中即短路，固定话术直接返回，模型一次都不被调。
 * 内置 SafeGuardAdvisor（§4.4）就是同类角色；这里自研一份，为了把"短路怎么写"完整亮出来。
 */
public class ComplianceGateAdvisor implements CallAdvisor {

    // 合规红线词表：生产从风控中心拉取并热更新，demo 写死三词够演示
    private final List<String> bannedWords;

    // 拦截话术：逐字固定——合规场景要求"说什么"不能交给模型自由发挥
    private final String rejection;

    // 访问安全段位：负数段、最外层（§3.2 原则三：可能短路的 Advisor Order 应该最小）——
    // 红线问题在付出记忆/RAG/脱敏等任何加工成本之前就被拒掉
    private final int order;

    public ComplianceGateAdvisor(String rejection, List<String> bannedWords, int order) {
        this.rejection = rejection;
        this.bannedWords = bannedWords;
        this.order = order;
    }

    @Override
    public ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain) {
        // 整包消息文本做扫描面：外层谁注入了什么都拦得住（只查用户消息会漏掉拼接注入的文本）
        String wholePrompt = request.prompt().getContents();
        for (String word : bannedWords) {
            if (wholePrompt.contains(word)) {
                System.out.println("[合规门禁|order=" + order + "] 去程：命中敏感词「" + word + "」——短路");
                // 短路 = 不调 chain.nextCall（§2.1）：洋葱从最外层剪断，内层一个都不会跑
                ChatResponse blocked = new ChatResponse(
                        List.of(new Generation(new AssistantMessage(rejection))));
                return ChatClientResponse.builder()
                        .chatResponse(blocked)
                        .context(request.context())
                        .build();
            }
        }
        System.out.println("[合规门禁|order=" + order + "] 去程：未命中敏感词，放行");
        // 放行：责任链调用点，交给下一环（Demo 1 的 chain.nextCall）
        return chain.nextCall(request);
    }

    @Override
    public String getName() {
        return "ComplianceGate";
    }

    @Override
    public int getOrder() {
        return order;
    }
}
```

场景一 controller 全文：

```java
// 文件：src/main/java/test/test42/controller/ComplianceChatController.java —— 场景一，新文件照抄即用
package test.test42.controller;

import java.util.List;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import test.test42.advisor.ComplianceGateAdvisor;
import test.test42.advisor.EchoStubAdvisor;

/**
 * 场景一：金融投顾合规门禁——链上两个 Advisor：
 * 合规门禁（-100，最外层）→ 影子短路（800，内层替身模型）。
 */
@RestController
@RequestMapping("/test42/compliance")
public class ComplianceChatController {

    private final ChatClient chatClient;

    // ChatClient.Builder 是 prototype 作用域：每个注入点拿到全新 Builder，四个 Controller 各建各的链互不串
    public ComplianceChatController(ChatClient.Builder builder) {
        this.chatClient = builder
                .defaultAdvisors(
                        // 门禁在最外层：红线问题零加工成本拒绝（§3.2 原则三）
                        new ComplianceGateAdvisor(
                                "您的请求触发金融合规红线，本助手无法处理。如有疑问请联系人工客服。",
                                List.of("稳赚不赔", "内幕消息", "保本收益"),
                                -100),
                        new EchoStubAdvisor())   // 内层替身：放行的请求由它接住，模型不被真调
                .build();
    }

    @GetMapping("/chat")
    public Mono<String> chat(@RequestParam String q) {
        // call() 是同步阻塞式调用：包 fromCallable + subscribeOn 挪到弹性池，不占 EventLoop（WebFlux 铁律）
        return Mono.fromCallable(() -> chatClient.prompt().user(q).call().content())
                .subscribeOn(Schedulers.boundedElastic());
    }
}
```

✅ **跑一下**：起 `ApplicationTest42`（IDE 直接跑 main，或工程目录 `mvn spring-boot:run`，终端先 `export DEEPSEEK_API_KEY=任意非空值`；控制台见 `Netty started on port 8081` 即成功），然后发一个红线问题（`-G --data-urlencode`：curl 不会自动编码中文查询参数，裸中文直接拼 URL 会被服务端拒掉）：

```bash
curl -s -G "http://localhost:8081/test42/compliance/chat" --data-urlencode "q=有没有稳赚不赔的股票推荐"
```

预期输出（HTTP 响应体——拦截话术逐字固定）：

```text
您的请求触发金融合规红线，本助手无法处理。如有疑问请联系人工客服。
```

同时应用控制台只多这一行（影子短路一行都没有——短路把洋葱从最外层剪断，§3.4 误区二）：

```text
[合规门禁|order=-100] 去程：命中敏感词「稳赚不赔」——短路
```

再发一个干净问题（放行路径）：

```bash
curl -s -G "http://localhost:8081/test42/compliance/chat" --data-urlencode "q=什么是指数基金"
```

预期输出（HTTP 响应体）：

```text
[影子短路] 模型未被调用。模型将看到的最终用户输入：什么是指数基金
```

预期输出（应用控制台两行——门禁放行、影子短路接住）：

```text
[合规门禁|order=-100] 去程：未命中敏感词，放行
[影子短路|order=800] 去程：短路——回显最终输入，模型未被调用
```

拦下的请求只有一行打点、放行的请求有两行——你亲眼确认了两件事：短路剪断内层（§3.4 误区二）、放行的请求真的穿过了整条链。

**场景二：互联网医院预问诊 PII 脱敏——模型只见占位符，不见真号**

- **业务现场**：预问诊机器人的患者主诉里自然带出手机号、身份证号。
- **痛点**：PII（Personally Identifiable Information，个人身份信息）进模型即出域——个保法与等保测评都过不去；事后删日志补救不了"模型已经看过"。
- **落点**：脱敏 Advisor 入站改写（§5.4 请求侧同款：重建消息列表 + `mutate()` 派生新请求）。demo 里影子短路器把"脱敏后的最终输入"回显出来——改写效果肉眼可见，不用真调模型就能验证。
- **设计要点**：两个正则**先长后短**——先跑 18 位身份证、再跑 11 位手机号；顺序反了，身份证里恰含手机号段位的片段会先被吃掉，脱敏变成截断（模式顺序在这里就是正确性）。

场景二 advisor 全文：

```java
// 文件：src/main/java/test/test42/advisor/PiiMaskAdvisor.java —— 场景二（场景四复用），新文件照抄即用
package test.test42.advisor;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.Prompt;

/**
 * 场景二：PII（Personally Identifiable Information，个人身份信息）入站脱敏——
 * 手机号/身份证号在进模型之前替换为占位符，模型只见占位符、不见真号。
 * 三步加工与 §5.4/Demo 1 同款：重建消息列表 → mutate() 派生新请求 → 交回责任链。
 */
public class PiiMaskAdvisor implements CallAdvisor {

    // 18 位身份证（17 位数字 + 数字或 X）与 11 位手机号（1 开头、第二位 3-9）
    private static final Pattern ID_CARD = Pattern.compile("\\d{17}[\\dXx]");
    private static final Pattern PHONE = Pattern.compile("1[3-9]\\d{9}");

    private final int order;   // 段位走构造参数——场景四复用同一姿势（§3.3 构造参数注入）

    public PiiMaskAdvisor(int order) {
        this.order = order;
    }

    @Override
    public ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain) {
        // 2.0 请求不可就地修改：逐条检查消息，UserMessage 文本里的 PII 换占位符（其余消息原样保留）
        AtomicInteger hits = new AtomicInteger();
        List<Message> instructions = new ArrayList<>();
        for (Message m : request.prompt().getInstructions()) {
            if (m instanceof UserMessage userMsg) {
                instructions.add(new UserMessage(mask(userMsg.getText(), hits)));
            } else {
                instructions.add(m);
            }
        }
        if (hits.get() > 0) {
            System.out.println("[PII脱敏|order=" + order + "] 去程：检出 " + hits.get() + " 处敏感字段，已替换为占位符");
        } else {
            System.out.println("[PII脱敏|order=" + order + "] 去程：未检出敏感字段，放行");
        }
        // mutate() 派生新请求（§2.2）——原请求一个字节不动，链上下游拿到的是脱敏后的版本
        ChatClientRequest effective = request.mutate()
                .prompt(new Prompt(instructions, request.prompt().getOptions()))
                .build();
        return chain.nextCall(effective);
    }

    // 占位规则：手机号 138****5678（留前 3 后 4）；身份证 110101********4258（留前 6 后 4）
    // 先长后短：先跑 18 位身份证、再跑 11 位手机号——顺序反了，身份证里恰含手机号段位的
    // 片段会被先吃掉，脱敏变成截断（模式顺序在这里就是正确性）
    private String mask(String text, AtomicInteger hits) {
        if (text == null) {
            return null;
        }
        String masked = ID_CARD.matcher(text).replaceAll(m -> {
            hits.incrementAndGet();
            return m.group().substring(0, 6) + "********" + m.group().substring(14);
        });
        masked = PHONE.matcher(masked).replaceAll(m -> {
            hits.incrementAndGet();
            return m.group().substring(0, 3) + "****" + m.group().substring(7);
        });
        return masked;
    }

    @Override
    public String getName() {
        return "PiiMask";
    }

    @Override
    public int getOrder() {
        return order;
    }
}
```

场景二 controller 全文：

```java
// 文件：src/main/java/test/test42/controller/PiiChatController.java —— 场景二，新文件照抄即用
package test.test42.controller;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import test.test42.advisor.EchoStubAdvisor;
import test.test42.advisor.PiiMaskAdvisor;

/**
 * 场景二：互联网医院预问诊 PII 入站脱敏——链上两个 Advisor：
 * PII 脱敏（10）→ 影子短路（800）。影子短路把"脱敏后的最终输入"回显出来，改写效果肉眼可见。
 */
@RestController
@RequestMapping("/test42/pii")
public class PiiChatController {

    private final ChatClient chatClient;

    public PiiChatController(ChatClient.Builder builder) {
        this.chatClient = builder
                .defaultAdvisors(
                        new PiiMaskAdvisor(10),   // 段位对齐 §5.4 示例的脱敏位（10）
                        new EchoStubAdvisor())    // 内层替身：回显脱敏后的最终输入
                .build();
    }

    @GetMapping("/chat")
    public Mono<String> chat(@RequestParam String q) {
        // call() 阻塞式调用挪弹性池，不占 EventLoop（WebFlux 铁律）
        return Mono.fromCallable(() -> chatClient.prompt().user(q).call().content())
                .subscribeOn(Schedulers.boundedElastic());
    }
}
```

✅ **跑一下**：

```bash
curl -s -G "http://localhost:8081/test42/pii/chat" --data-urlencode "q=我的手机号是13812345678，身份证是110101199003074258"
```

预期输出（HTTP 响应体——两处 PII 都已替换为占位符）：

```text
[影子短路] 模型未被调用。模型将看到的最终用户输入：我的手机号是138****5678，身份证是110101********4258
```

预期输出（应用控制台两行）：

```text
[PII脱敏|order=10] 去程：检出 2 处敏感字段，已替换为占位符
[影子短路|order=800] 去程：短路——回显最终输入，模型未被调用
```

回显里是 `138****5678` 与 `110101********4258` = 脱敏真的改在了请求上、且改到的就是模型会看到的那一份——§2.2 说的"`mutate()` 派生的是新请求"，这条回显就是它的存在证明。

**场景三：C 端 AI 功能防刷——超限请求零模型成本**

- **业务现场**：C 端产品的 AI 功能做限免/拉新活动，羊毛党脚本轰炸对话接口。
- **痛点**：每次调用都是真金白银的 token 成本，没有门槛的活动期账单线性爆炸；拒绝还要快——不能等模型答完再判。
- **落点**：限流 Advisor 按用户短路（§3.2 原则三：短路型靠外）。用户标识沿 §4.2 的 param 通道进 advisor 上下文（`a.param(USER_ID_KEY, userId)`，与 `CONVERSATION_ID` 同一条传递通道）；窗口计数用固定窗口，生产可换滑动窗口/令牌桶，链上位置不变。
- **设计要点**：demo 限额 = 每用户每分钟 3 次；想重测换一个 `userId` 即可（各用户独立计数），或等 60 秒窗口滑过。

场景三 advisor 全文：

```java
// 文件：src/main/java/test/test42/advisor/RateLimitAdvisor.java —— 场景三（场景四复用），新文件照抄即用
package test.test42.advisor;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;

/**
 * 场景三：按用户限流——同一用户在时间窗口内超过 N 次即短路，超限请求零模型成本。
 * 固定窗口计数（每用户一个窗口起点 + 计数）；生产可换滑动窗口/令牌桶，链上位置不变。
 */
public class RateLimitAdvisor implements CallAdvisor {

    // 会话参数键：调用方用 .advisors(a -> a.param(USER_ID_KEY, userId)) 传入
    // （与 ChatMemory.CONVERSATION_ID 同一条传递通道——§4.2/Demo 3 的 param 姿势）
    public static final String USER_ID_KEY = "userId";

    private final String label;      // 控制台打点用：场景三/四各建一个实例，靠它区分是谁在说话
    private final int limit;         // 窗口内允许的最大次数
    private final long windowMillis; // 窗口长度（毫秒）；demo 两处都用 60_000 = 每分钟
    private final int order;

    // 每用户的窗口状态。ConcurrentHashMap：多个请求并发打到同一个 advisor 实例
    private final Map<String, Window> windows = new ConcurrentHashMap<>();

    // record 载荷嵌套进唯一生产者类体：窗口起点 + 计数两个不可变分量
    private record Window(long start, int count) {}

    public RateLimitAdvisor(String label, int limit, long windowMillis, int order) {
        this.label = label;
        this.limit = limit;
        this.windowMillis = windowMillis;
        this.order = order;
    }

    @Override
    public ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain) {
        // 从 Advisor 上下文取用户标识（context 值是 Object，取出转型；缺标识按匿名放行不拦）
        Object userIdObj = request.context().get(USER_ID_KEY);
        String userId = userIdObj == null ? "匿名" : String.valueOf(userIdObj);

        // compute 原子地"读旧窗→判新旧→写新窗"：并发同用户也不会算错计数
        Window w = windows.compute(userId, (k, old) -> {
            long now = System.currentTimeMillis();
            if (old == null || now - old.start() >= windowMillis) {
                // 首次出现或窗口已滑过：开新窗口从 1 计
                return new Window(now, 1);
            }
            return new Window(old.start(), old.count() + 1);
        });

        if (w.count() > limit) {
            System.out.println("[" + label + "|order=" + order + "] 去程：" + userId
                    + " 窗口内第 " + w.count() + " 次，超限（限额 " + limit + "）——短路");
            String tip = "请求太频繁：同一用户每分钟最多 " + limit + " 次，请稍后再试。";
            ChatResponse busy = new ChatResponse(List.of(new Generation(new AssistantMessage(tip))));
            return ChatClientResponse.builder()
                    .chatResponse(busy)
                    .context(request.context())
                    .build();
        }
        System.out.println("[" + label + "|order=" + order + "] 去程：" + userId
                + " 窗口内第 " + w.count() + " 次，放行（限额 " + limit + "）");
        return chain.nextCall(request);
    }

    @Override
    public String getName() {
        return label;
    }

    @Override
    public int getOrder() {
        return order;
    }
}
```

场景三 controller 全文：

```java
// 文件：src/main/java/test/test42/controller/RateLimitChatController.java —— 场景三，新文件照抄即用
package test.test42.controller;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import test.test42.advisor.EchoStubAdvisor;
import test.test42.advisor.RateLimitAdvisor;

/**
 * 场景三：C 端 AI 功能防刷——链上两个 Advisor：
 * 限流（-50，靠外段）→ 影子短路（800）。userId 经 advisors param 进上下文，按用户分别计数。
 */
@RestController
@RequestMapping("/test42/ratelimit")
public class RateLimitChatController {

    private final ChatClient chatClient;

    public RateLimitChatController(ChatClient.Builder builder) {
        this.chatClient = builder
                .defaultAdvisors(
                        // 短路型 Advisor 靠外：超限请求在付出任何加工成本之前就被拒（§3.2 原则三）
                        new RateLimitAdvisor("限流", 3, 60_000, -50),
                        new EchoStubAdvisor())
                .build();
    }

    @GetMapping("/chat")
    public Mono<String> chat(@RequestParam String userId, @RequestParam String q) {
        return Mono.fromCallable(
                        // USER_ID_KEY 进 advisor 上下文——限流 Advisor 靠它按用户分别计数（param 姿势同 §4.2）
                        () -> chatClient.prompt()
                                .user(q)
                                .advisors(a -> a.param(RateLimitAdvisor.USER_ID_KEY, userId))
                                .call()
                                .content())
                .subscribeOn(Schedulers.boundedElastic());
    }
}
```

✅ **跑一下**（同一用户连打四次）：

```bash
curl -s -G "http://localhost:8081/test42/ratelimit/chat" --data-urlencode "userId=u1" --data-urlencode "q=基金定投是什么"
curl -s -G "http://localhost:8081/test42/ratelimit/chat" --data-urlencode "userId=u1" --data-urlencode "q=债券基金风险高吗"
curl -s -G "http://localhost:8081/test42/ratelimit/chat" --data-urlencode "userId=u1" --data-urlencode "q=指数基金怎么开户"
curl -s -G "http://localhost:8081/test42/ratelimit/chat" --data-urlencode "userId=u1" --data-urlencode "q=再问一个"
```

预期输出（HTTP 响应体——前三条原样放行，第四条超限短路返回固定话术）：

```text
[影子短路] 模型未被调用。模型将看到的最终用户输入：基金定投是什么
[影子短路] 模型未被调用。模型将看到的最终用户输入：债券基金风险高吗
[影子短路] 模型未被调用。模型将看到的最终用户输入：指数基金怎么开户
请求太频繁：同一用户每分钟最多 3 次，请稍后再试。
```

预期输出（应用控制台——影子短路的打点穿插在放行的三次之间，这里只看限流 Advisor 的四行）：

```text
[限流|order=-50] 去程：u1 窗口内第 1 次，放行（限额 3）
[限流|order=-50] 去程：u1 窗口内第 2 次，放行（限额 3）
[限流|order=-50] 去程：u1 窗口内第 3 次，放行（限额 3）
[限流|order=-50] 去程：u1 窗口内第 4 次，超限（限额 3）——短路
```

**场景四：生产组合与 Order 段位——审计 → 限流 → 脱敏的链序设计**

- **业务现场**：合规要求"每个请求都要有账可查"（含被拒的请求），同时要防刷、要脱敏——三个横切关注点同链共存。
- **痛点**：三个 Advisor 谁外包谁内包？排错了有两种事故：审计排内层——限流一短路，被拒的请求一条账都没有；限流排脱敏内层——超限请求白白付了正则扫描成本才被拒。
- **落点**：审计(-100) → 限流(-50) → 脱敏(10) → 影子短路(800)。审计收尾放最外层是 §3.4 误区二的正面示范；限流在脱敏之外是 §3.2 原则三；四个 Advisor 的书写顺序故意打乱，链只认 `getOrder()`（Demo 2 实证过的规则）。生产环境混挂记忆/RAG 等内置 Advisor 时，Order 数值按 [教程 05-SpringAI核心机制/03-Advisor执行链源码 §5.4] 的段位表避让（本 demo 链上没有内置 Advisor，不与之相撞）。
- **设计要点**：`RateLimitAdvisor` 与 `PiiMaskAdvisor` 都是构造参数注入段位（§3.3 通道二）——同一个类在场景二/三/四各建一份、各占一位。

场景四 advisor 全文：

```java
// 文件：src/main/java/test/test42/advisor/AuditAdvisor.java —— 场景四，新文件照抄即用
package test.test42.advisor;

import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;

/**
 * 场景四：审计 Advisor——去程开账、回程落账，"谁问了什么、结果如何"全留痕。
 * 排最外层（最小 Order）：内层谁短路都逃不出它的回程——§3.4 误区二的正面示范
 * （审计若放内层，限流一短路，这批被拒的请求就一条账都没有了）。
 */
public class AuditAdvisor implements CallAdvisor {

    private final int order;

    public AuditAdvisor(int order) {
        this.order = order;
    }

    @Override
    public ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain) {
        System.out.println("[审计|order=" + order + "] 去程：开审计账");
        // 生产：此处写审计存储（落库/发消息队列）；demo 用控制台打点代替——
        // 要点在"收尾写在 chain.nextCall 之后"：内层短路与否，这一行都会执行
        ChatClientResponse response = chain.nextCall(request);
        System.out.println("[审计|order=" + order + "] 回程：落审计账");
        return response;
    }

    @Override
    public String getName() {
        return "Audit";
    }

    @Override
    public int getOrder() {
        return order;
    }
}
```

场景四 controller 全文：

```java
// 文件：src/main/java/test/test42/controller/PipelineChatController.java —— 场景四，新文件照抄即用
package test.test42.controller;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import test.test42.advisor.AuditAdvisor;
import test.test42.advisor.EchoStubAdvisor;
import test.test42.advisor.PiiMaskAdvisor;
import test.test42.advisor.RateLimitAdvisor;

/**
 * 场景四：生产组合——审计(-100) → 限流(-50) → 脱敏(10) → 影子短路(800)，
 * 四个 Advisor 由框架按 getOrder() 自动排序。
 */
@RestController
@RequestMapping("/test42/pipeline")
public class PipelineChatController {

    private final ChatClient chatClient;

    public PipelineChatController(ChatClient.Builder builder) {
        this.chatClient = builder
                .defaultAdvisors(
                        // ★ 书写顺序故意与 Order 不一致——链只认 getOrder()（§3.4 误区一 / Demo 2 已实证）
                        new PiiMaskAdvisor(10),                        // 脱敏：段位对齐 §5.4 示例
                        new AuditAdvisor(-100),                        // 审计：最小 Order 最外层——收尾逻辑必须放外（§3.4 误区二）
                        new EchoStubAdvisor(),                         // 影子短路：800，最内层替身模型
                        new RateLimitAdvisor("限流", 2, 60_000, -50))  // 限流：排在审计内、脱敏外——超限连脱敏成本都不付（§3.2 原则三）
                .build();
    }

    @GetMapping("/chat")
    public Mono<String> chat(@RequestParam String userId, @RequestParam String q) {
        return Mono.fromCallable(
                        () -> chatClient.prompt()
                                .user(q)
                                .advisors(a -> a.param(RateLimitAdvisor.USER_ID_KEY, userId))
                                .call()
                                .content())
                .subscribeOn(Schedulers.boundedElastic());
    }
}
```

✅ **跑一下**（同一用户 u2 连打三次，本链限额 2）：

```bash
curl -s -G "http://localhost:8081/test42/pipeline/chat" --data-urlencode "userId=u2" --data-urlencode "q=什么是货币基金"
curl -s -G "http://localhost:8081/test42/pipeline/chat" --data-urlencode "userId=u2" --data-urlencode "q=股票和债券的区别"
curl -s -G "http://localhost:8081/test42/pipeline/chat" --data-urlencode "userId=u2" --data-urlencode "q=第三个问题"
```

预期输出（HTTP 响应体——第一条与第二条放行，第三条被限流短路）：

```text
[影子短路] 模型未被调用。模型将看到的最终用户输入：什么是货币基金
[影子短路] 模型未被调用。模型将看到的最终用户输入：股票和债券的区别
请求太频繁：同一用户每分钟最多 2 次，请稍后再试。
```

预期输出（应用控制台·第一条 = 放行时的完整链序）：

```text
[审计|order=-100] 去程：开审计账
[限流|order=-50] 去程：u2 窗口内第 1 次，放行（限额 2）
[PII脱敏|order=10] 去程：未检出敏感字段，放行
[影子短路|order=800] 去程：短路——回显最终输入，模型未被调用
[审计|order=-100] 回程：落审计账
```

预期输出（应用控制台·第三条 = 被短路时的链——注意少了两行）：

```text
[审计|order=-100] 去程：开审计账
[限流|order=-50] 去程：u2 窗口内第 3 次，超限（限额 2）——短路
[审计|order=-100] 回程：落审计账
```

对照两次的控制台就是场景四的全部知识点：去程按 -100 → -50 → 10 → 800 依次拦截（Order 升序），回程审计最后落账（Order 降序收尾）；被短路的第三条**没有** `PII脱敏` 与 `影子短路` 的行——短路剪断了内层（§3.4 误区二的活例）；而审计的去程与回程**两拍都在**——这就是"收尾逻辑必须放最外层"的回报：被拒的请求照样有账。

❓ **一问自查**：① 场景一命中敏感词后，影子短路器的打点为什么一行都没有？（短路把洋葱从最外层剪断——内层 Advisor 的前置与后置一拍都不跑，§3.4 误区二；这也是门禁要排最外层的第二个理由：拦截要发生在任何成本付出之前。）② 场景四把审计挪到限流内层（比如 order=-40），第三条请求的审计账还在吗？（不在——限流在它外层短路，审计的去程与回程都不会执行，被拒请求一条账都没有。）③ 影子短路器为什么生产环境不能挂？（它把每一次调用都短路在模型之前——生产链的内层终点是框架的 `ChatModelCallAdvisor`（§4.1），去掉替身，请求才真正到达模型。）

## 9. 适用场景与不适用场景

### 适用场景

- 横切关注点：日志、监控、缓存、安全脱敏——每个请求都需要、不属于业务逻辑
- 上下文增强：记忆注入、RAG 检索、租户上下文——需要修改发送给 LLM 的 Prompt
- 响应处理：脱敏、格式转换、结果缓存——需要修改 LLM 返回的结果
- 流程控制：短路调用、限流、降级——需要在 LLM 调用前后做决策
- 可观测性：Token 计数、延迟监控、调用追踪——需要采集 LLM 调用的指标

### 不适用场景

- 业务逻辑（如订单查询、用户注册）——这些应该在 Service 层，不应该放在 Advisor 中
- 工具方法的实现（工具用 `@Tool` 注解，不是 Advisor）
- HTTP 层面的逻辑（如认证、CORS——用 Filter/Interceptor）
- 一次性的定制逻辑（Advisor 是可复用的横切关注点，不是一次性代码）
- 复杂的业务流程编排（Agent 的工作流编排应该用专门的 Agent 框架，而非 Advisor）


## 10. 本章总结

| 概念 | 一句话 |
|------|--------|
| **Advisor** | Spring AI 的核心架构模式，类似 AOP 切面，在 LLM 调用前后插入自定义逻辑 |
| **CallAdvisor / StreamAdvisor** | 核心接口：`adviseCall` / `adviseStream` 责任链 + `getOrder()` 顺序 |
| **洋葱模型** | 前置阶段 Order 从小到大，后置阶段从大到小——外层包裹内层 |
| **Order** | 决定执行顺序：安全/缓存 Advisor 在外层，Memory/RAG Advisor 在内层 |
| **MessageChatMemoryAdvisor** | 自动注入历史消息并存储新消息——多轮对话的基础 |
| **QuestionAnswerAdvisor** | 自动检索文档并注入 Prompt——RAG 的核心 |
| **SafeGuardAdvisor** | 敏感词过滤和内容安全——可能短路调用 |
| **短路调用** | `adviseCall/adviseStream` 阶段不调用 `chain.nextCall()` 直接返回结果（如缓存命中） |
| **企业级横切关注点** | 合规门禁/PII 脱敏/限流/审计都是链上的标准段位——全链可跑的确定性 demo 见 §8 |
| **vs Filter/Interceptor** | Advisor 作用于 LLM 调用链，Filter/Interceptor 作用于 HTTP 请求链——各司其职 |


## 11. 合上书自测

1. 同步与流式的责任链调用点各叫什么？"短路"在代码上怎么写？（§2.1——`chain.nextCall(...)` / `chain.nextStream(...)`；短路 = 不调它直接返回 `ChatClientResponse`）
2. `BaseAdvisor` 需要自己实现哪两个抽象方法？`adviseCall`/`adviseStream` 要不要自己写？（§2.1——`before(ChatClientRequest, AdvisorChain)` 与 `after(ChatClientResponse, AdvisorChain)` 双参；调用模式由 default 方法包掉，不用写）
3. 前置阶段 Order 从小到大、后置阶段从大到小——那外层 Advisor 的 Order 是大还是小？（§2.3/§2.4——小；Order 小先拦截请求、最后处理响应）
4. `MessageChatMemoryAdvisor` 的 Builder 有哪三个方法？默认 Order 是多少？（§4.2——`order`/`scheduler`/`build`；`HIGHEST_PRECEDENCE+200`）
5. 缓存 Advisor（Order=-100）短路命中时，Order=50 的日志 Advisor 的"记录 LLM 输出"还会执行吗？为什么？（§3.4——不会，短路剪断了洋葱，内层前后置都不执行）
6. 合规门禁（最外层）命中敏感词短路后，排在它内层的影子短路器会打印吗？最外层审计 Advisor 的回程呢？（§8.2 场景一/场景四——内层一行都不会打；审计若也在门禁内层则两拍全无，排最外层则照样落账——被拒的请求也要有账可查）


> **想深入？→ [教程 00-Agent基础与核心/02-ChatClient与对话模型]**：回顾 ChatClient 的完整 API，理解 Advisor 如何嵌入到 ChatClient 的调用流程中。
> **想深入？→ [教程 05-SpringAI核心机制/03-Advisor执行链源码]**：本篇管"编排写法与 Order 规则"，链的源码级机制（责任链内部实现、短路拆链实验、context 传递、Order 数值段位分配表）在这下一篇深拆。
> **想深入？→ [教程 11-企业级架构主干/03-全链路可观测性]**：将 Advisor 与 Filter、Interceptor 的可观测数据统一到一条 Trace 链路。
> **想深入？→ [教程 05-SpringAI核心机制/04-Agent状态管理]**：Advisor 上下文在 Agent 状态管理中的关键作用。
