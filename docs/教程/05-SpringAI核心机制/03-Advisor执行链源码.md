# Advisor 执行链源码解析：拦截链原理与自定义

> 「本文是对 [教程 05-SpringAI核心机制/02-Advisor链与拦截器] 的源码级深入——02 篇讲 Advisor 怎么用，本篇拆开链子看执行机制」

> **定位**：深入分析 Spring AI 2.0 Advisor 机制的设计原理、责任链模式实现、同步与流式链的差异，以及如何编写生产级 Advisor（安全审计、语义缓存、多模型路由）。
>
> **怎么读这篇**：全篇沿一条 demo 主线走——四个 demo 层层加深（最小 Advisor 上链看顺序 → 短路实验拆责任链源码 → context 传递的真实语义 → 生产级三件套），每个 demo 先动手跑出现象，再拆现象背后的源码与规格。没有环境跟跑也没关系：每个 demo 的"预期输出"都按真实行为逐行给出，读现象、学知识同样成立。
>
> **读者画像**：理解 ChatClient 基本用法，想要利用 Advisor 机制实现横切关注点（日志、安全、缓存、限流）的开发者。


## 1. 学这篇之前：Advisor 在链上是什么

### 1.1 从一个需求开始：横切关注点没有"钩子"可挂

02 篇里你已经会给 ChatClient 挂 Advisor 了——`defaultAdvisors(...)` 一挂，记忆、RAG 都能注入。但你想过没有：**框架凭什么让你在"请求发出去之前"和"响应回来之后"插进自己的代码？** 这个"插进去"的机制就是本篇要拆开看的东西。

先解决一个常见需求：日志、安全审计、缓存、限流这些**横切关注点**（每个请求都要过一遍、又不属于业务逻辑本身的处理），如果手写在每个业务方法里，就是到处复制粘贴。你需要一个**统一的钩子层**，让这类处理挂在一个固定位置上、按固定顺序执行。

Advisor 就是 Spring AI 给出的这个钩子层——它是 Spring AI 的**拦截器抽象**——类似于 Servlet Filter 或 Spring AOP Around Advice，但专门为 LLM 调用链设计。Servlet Filter 你可能见过：请求先穿过一串 Filter 再到 Servlet，响应沿原路穿回来；Advisor 在 LLM 调用链上干的正是这件事。Demo 1（§2）里你手写的 `AuditAdvisor` 就是一环 Filter——先跑通它，再回头看这张图就有实感了：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    REQ["ChatClient 请求"] --> A["Advisor 层<br/>（拦截/修改/短路）"]
    A --> M["ChatModel<br/>（调用 LLM）"]
    M --> A
    A --> RESP["返回给调用者"]

    subgraph Advisor能做什么["Advisor 能做什么"]
        AD1["修改 Prompt（注入上下文）"]
        AD2["修改参数（温度/模型）"]
        AD3["短路返回（缓存命中）"]
        AD4["后置处理（日志/脱敏）"]
        AD5["重试/降级"]
    end

    style A fill:#e1bee7
```

图上读出两件事：**主链路**是请求穿过 Advisor 层到达 ChatModel、再原路返回；**Advisor 能做的五种事**（改 Prompt、改参数、短路、后置处理、重试降级）全发生在"穿过"的那一瞬间。Demo 1 只做第一种之外的最简单事——打点看顺序；Demo 2 做"短路"；Demo 4 把五种都用上。

### 1.2 为什么不用 AOP

| 维度 | Spring AOP | Spring AI Advisor |
|------|-----------|-------------------|
| 拦截粒度 | 方法级 | LLM 请求/响应级 |
| 流式支持 | 不支持 | 原生支持 Flux |
| 上下文传递 | 通过参数 | 通过 `context` Map |
| 链式调用 | 不直观 | 显式 Chain |
| 可短路 | 需要抛异常 | 直接返回响应 |

表里最关键的一行是**可短路**：缓存命中时直接把答案还回去、根本不发 LLM 请求——AOP 做不到（只能抛异常中断），Advisor 里就是"不调用下一环"这么自然（Demo 2 亲手做一遍）。

### 1.3 本篇的 demo 旅程：四个 demo 层层加深

知识跟着动手走。全篇四个 demo，每个只做一件事，做完顺手收下它背后的源码知识：

| Demo | 做什么 | 你会看到什么 | 带出的知识 |
|------|--------|-------------|-----------|
| **Demo 1（§2）** | 从空目录建工程，写两个打点 Advisor 挂上链，发一次请求 | 控制台按 order 升序打出"去程"、按降序打出"回程"——洋葱现象 | 工程起步包、`CallAdvisor` 接口面（三抽象方法）、Order 顺序 |
| **Demo 2（§3）** | 加一个短路 Advisor：命中"暗号"直接回固定答案 | 模型一次都不被调，内层两个 Advisor 整个消失 | 责任链源码走读：`DefaultAroundAdvisorChain`、一次性游标、`copy`/`mutate`、流式链 |
| **Demo 3（§4）** | 两个 Advisor 通过 context 传 trace_id | 下游读到上游写入的同一个值 | `ChatClientRequest`/`ChatClientResponse` 真实 record、请求/响应 context 两份语义、响应改写 |
| **Demo 4（§5）** | 生产级三件套：语义缓存、限流、多模型路由 | 各 Advisor 的 Order 段位与短路/放行设计 | 生产级 Advisor 写法、Order 数值段分配表 |

Demo 4 之后是"推向工程化"的三章：§6 流式 Advisor 的特殊考量（before/after 时机不对称），§7 常见陷阱（链断裂/阻塞/Order 冲突），§8 测试 Advisor；§9 把三件套推向行业现场——企业级应用场景（速查总表 + 三个可实跑的落地 demo）。


## 2. Demo 1：最小 Advisor 上链——亲眼看到链怎么走

### 2.1 从零建工程：空目录到可启动

Demo 1 的目标小到不能再小：**写两个只在去程/回程打一行日志的 Advisor，挂到 ChatClient 上发一次请求，亲眼看到链的顺序**。不打 LLM 的主意、不做任何加工——先把"链子长什么样"变成肉眼可见。

**假设你手里就是一个空目录**。整个工程一共四个文件，先看全景，再逐个给全文——一行不省，照抄即用（`CacheStubAdvisor`/`TenantTagAdvisor`/`TraceLogAdvisor` 三个文件是 Demo 2/3 才建成的，这里先在目录树里占位标明引入章节）：

```text
advisor-chain-demo/
├── pom.xml                                          # 工程清单：依赖与版本全在这
└── src/main/
    ├── java/com/example/advisordemo/
    │   ├── AdvisorChainDemoApplication.java         # 启动类 + Demo 1 主线：装配链、发一次请求
    │   └── advisor/
    │       ├── AuditAdvisor.java                    # Demo 1（本节）：打点 Advisor——去程/回程可见
    │       ├── CacheStubAdvisor.java                # Demo 2（§3.1 引入）：短路 Advisor
    │       ├── TenantTagAdvisor.java                # Demo 3（§4.1 引入）：context 写入方
    │       └── TraceLogAdvisor.java                 # Demo 3（§4.1 引入）：context 读取方
    └── resources/
        └── application.yml                          # 连模型端点 + 环境变量密钥
```

**① pom.xml 全文**（本体系基线 = Spring Boot 4.1.0 + Spring AI 2.0.0 + WebFlux + Java 21；每一行的作用见行内注释）：

```xml
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 http://maven.apache.org/xsd/maven-4.0.0.xsd">
    <modelVersion>4.0.0</modelVersion>

    <!-- Boot 4.1.0 parent：统一管所有 spring-boot-* 依赖与插件的版本 -->
    <parent>
        <groupId>org.springframework.boot</groupId>
        <artifactId>spring-boot-starter-parent</artifactId>
        <version>4.1.0</version>
        <relativePath/>
    </parent>

    <groupId>com.example</groupId>
    <artifactId>advisor-chain-demo</artifactId>
    <version>1.0.0</version>

    <properties>
        <java.version>21</java.version>
        <!-- Spring AI 版本单独提属性：BOM 与依赖两处引用同一个值，升级只改这里 -->
        <spring-ai.version>2.0.0</spring-ai.version>
        <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
    </properties>

    <dependencyManagement>
        <dependencies>
            <!-- Spring AI 全家桶版本对齐：所有 spring-ai-* 坐标不写版本号，由 BOM 统一管 -->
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
        <!-- WebFlux 栈：本体系响应式基线（自动配置 reactive 容器，无 MVC） -->
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-webflux</artifactId>
        </dependency>
        <!-- OpenAI 模块 starter：自动装配 OpenAiChatModel——DeepSeek 兼容端点也走它（OpenAI 兼容协议） -->
        <dependency>
            <groupId>org.springframework.ai</groupId>
            <artifactId>spring-ai-starter-model-openai</artifactId>
        </dependency>
    </dependencies>

    <build>
        <plugins>
            <!-- Boot Maven 插件：mvn spring-boot:run 与打可执行 jar 都靠它；版本由 parent 管 -->
            <plugin>
                <groupId>org.springframework.boot</groupId>
                <artifactId>spring-boot-maven-plugin</artifactId>
            </plugin>
        </plugins>
    </build>
</project>
```

**② 启动类全文**（`src/main/java/com/example/advisordemo/AdvisorChainDemoApplication.java`——`main` 只负责启动，Demo 主线放在 `CommandLineRunner` Bean 里：容器就绪后自动执行一次，控制台直接看现象）：

```java
package com.example.advisordemo;

import com.example.advisordemo.advisor.AuditAdvisor;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.boot.CommandLineRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;

@SpringBootApplication
public class AdvisorChainDemoApplication {

    public static void main(String[] args) {
        SpringApplication.run(AdvisorChainDemoApplication.class, args);
    }

    // Demo 1 主线：装配链 → 发一次请求 → 控制台看去程/回程顺序
    @Bean
    CommandLineRunner advisorChainDemo(ChatModel chatModel) {
        return args -> {
            // ChatModel 由 starter 按 application.yml 自动装配（DeepSeek 兼容端点）
            ChatClient client = ChatClient.builder(chatModel)
                    .defaultAdvisors(          // Advisor 从这里挂上链（编排写法详解归 02 篇，这里只求链转起来）
                            new AuditAdvisor("A", 100),
                            new AuditAdvisor("B", 200))
                    .build();

            String answer = client.prompt()
                    .user("用一句话解释责任链模式")
                    .call()
                    .content();                // 终端方法：此刻链才真正走起来（01 篇拆到终端方法为止）
            System.out.println("模型回复：" + answer);
        };
    }
}
```

**③ application.yml 全文**（`src/main/resources/application.yml`——Demo 1 的完整配置 = 应用名 + 端点三要素，其余什么都不用配）：

```yaml
# application.yml — 端点三要素 + 应用名；密钥一律环境变量，禁止硬编码
spring:
  application:
    name: advisor-chain-demo              # 应用名：日志与运维标识，与链机制无关
  ai:
    openai:
      api-key: ${DEEPSEEK_API_KEY}        # 连接密钥（配置键前缀 spring.ai.openai，javap 实证 AbstractOpenAiProperties）
      base-url: https://api.deepseek.com  # DeepSeek 兼容端点：chat 路径相对段由 SDK 硬编码，版本段由 base-url 承载
      chat:
        model: deepseek-chat              # 模型名（配置键 spring.ai.openai.chat.model，javap 实证 OpenAiChatProperties——2.0 起配置键扁平化，旧的 chat.options.model 层级已整体弃用）
```

到这里工程已经能启动（前提：终端里先 `export DEEPSEEK_API_KEY=...`，占位符取不到值 Spring 会 fail-fast）。下一步写 Advisor，把链挂起来。

### 2.2 写两个打点 Advisor：跑出"去程/回程"

Advisor 怎么写？先给最小可用的全文——一个类、一个文件（`src/main/java/com/example/advisordemo/advisor/AuditAdvisor.java`），照抄即用：

```java
package com.example.advisordemo.advisor;

import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;

// 审计打点 Advisor：去程打印一次、回程打印一次——把"链怎么走"变成肉眼可见。
// 同一个类实例化两次（A/B），靠构造参数区分名字与顺序。
public class AuditAdvisor implements CallAdvisor {

    private final String name;
    private final int order;

    public AuditAdvisor(String name, int order) {
        this.name = name;
        this.order = order;
    }

    @Override
    public ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain) {
        // 去程：轮到自己 →（此处可加工请求）→ 交给下一环
        System.out.println("[Audit-" + name + "|order=" + order + "] 去程：接到请求");
        ChatClientResponse response = chain.nextCall(request);   // 不调它，链就断在这（Demo 2 亲手断一次）
        // 回程：下一环的返回值回到自己手里 →（此处可加工响应：日志/脱敏/审计都在这一拍）
        System.out.println("[Audit-" + name + "|order=" + order + "] 回程：拿到响应");
        return response;
    }

    // 真实接口面：getName() 与 getOrder() 都是抽象方法，实现类必须给值——
    // Advisor extends Ordered（javap 实证），Order 数值决定链上顺序，段位约定见 §5.4
    @Override
    public String getName() {
        return "Audit-" + name;
    }

    @Override
    public int getOrder() {
        return order;
    }
}
```

**跑起来看现象**。`mvn spring-boot:run`（或 IDE 直跑启动类），启动日志略过，Demo 相关的控制台输出逐行如下：

```text
[Audit-A|order=100] 去程：接到请求
[Audit-B|order=200] 去程：接到请求
[Audit-B|order=200] 回程：拿到响应
[Audit-A|order=100] 回程：拿到响应
模型回复：责任链模式是让多个处理者串成一条链，请求沿链逐环传递，每环决定处理或传给下一环。
```

（最后一行是模型生成的，每次内容可能不同，以你实际调用为准；前四行是确定性的，逐字对得上。）

**从现象里读出三件事**——这就是"链"的全部直觉，后面三章都在拆这三件事的源码：

1. **去程按 order 升序**：order 小的先接到请求（100 → 200）。
2. **回程按 order 降序**：响应沿原路返回（200 → 100）——先到的后走，这就是"洋葱模型"。
3. **`chain.nextCall(request)` 是去程与回程的分界**：A 的"去程"打印在 B 之前、"回程"打印在 B 之后，因为 A 的去程是**调用了** `chain.nextCall` 之后才开始等 B 干活。

### 2.3 现象背后：链上的接口体系

你刚写的 `AuditAdvisor implements CallAdvisor` 到底实现了什么？一张类图看全接口层次：

```mermaid
classDiagram
    class Advisor {
        <<interface>>
        +getName() String
        +getOrder() int
    }

    class CallAdvisor {
        <<interface>>
        +adviseCall(ChatClientRequest, CallAdvisorChain) ChatClientResponse
    }

    class StreamAdvisor {
        <<interface>>
        +adviseStream(ChatClientRequest, StreamAdvisorChain) Flux~ChatClientResponse~
    }

    class BaseAdvisor {
        <<interface>>
        +before(ChatClientRequest, AdvisorChain) ChatClientRequest
        +after(ChatClientResponse, AdvisorChain) ChatClientResponse
    }

    Advisor <|-- CallAdvisor
    Advisor <|-- StreamAdvisor
    CallAdvisor <|-- BaseAdvisor
    StreamAdvisor <|-- BaseAdvisor
    %% 注意: BaseAdvisor 在 2.0.0 是真实 interface（不是抽象类），before/after 双参（javap 实证；真实签名见教程 23-SpringAI2-API基准 §3）
```

对照 Demo 1 读图：你实现的 `CallAdvisor` 走的是"同步链"这条分支（`adviseCall`）；`StreamAdvisor` 是流式链的对应分支（`adviseStream`，§6 专门讲它的坑）；`BaseAdvisor` 同时继承两条分支，给"前后各改一次"的场景提供 before/after 简化形态。顶层的 `Advisor` 只约定"你是谁（getName）、排第几（getOrder）"——你刚写的两个方法正是它的抽象方法。

> **声明**：本文中的接口与源码为**简化示意模型**，用于讲解执行链机制；真实签名以 [教程 23-SpringAI2-API基准] 与引入版本文档为准。

```java
// 顶层标记接口
public interface Advisor {
    default String getName() {
        return this.getClass().getSimpleName();
    }
    default int getOrder() {
        return Ordered.LOWEST_PRECEDENCE;
    }
}

// 同步调用拦截器
public interface CallAdvisor extends Advisor {
    ChatClientResponse adviseCall(ChatClientRequest request,
                                   CallAdvisorChain chain);
}

// 流式调用拦截器
public interface StreamAdvisor extends Advisor {
    Flux<ChatClientResponse> adviseStream(ChatClientRequest request,
                                           StreamAdvisorChain chain);
}

// 双模式基类（推荐继承）——简化示意模型（讲解用）
// ⚠️ 概念代码：真实 2.0.0 中 BaseAdvisor 的 before/after 是「带 AdvisorChain 参数」的抽象方法：
//    before(ChatClientRequest, AdvisorChain) / after(ChatClientResponse, AdvisorChain)
//    （javap 实证 spring-ai-client-chat-2.0.0.jar；完整真实签名见 [教程 23-SpringAI2-API基准 §3]）
public abstract class BaseAdvisor implements CallAdvisor, StreamAdvisor {

    @Override
    public ChatClientResponse adviseCall(ChatClientRequest request,
                                           CallAdvisorChain chain) {
        ChatClientRequest processed = before(request);
        ChatClientResponse response = chain.nextCall(processed);
        return after(response);
    }

    @Override
    public Flux<ChatClientResponse> adviseStream(ChatClientRequest request,
                                                   StreamAdvisorChain chain) {
        ChatClientRequest processed = before(request);
        return chain.nextStream(processed).map(this::after);
    }

    // 子类覆盖这两个方法即可（真实签名需带 AdvisorChain 参数）
    protected ChatClientRequest before(ChatClientRequest request) {
        return request;
    }

    protected ChatClientResponse after(ChatClientResponse response) {
        return response;
    }
}
```

**真实接口规格**：上方代码是讲解用的简化示意模型；`Advisor`/`CallAdvisor`/`StreamAdvisor`/`AdvisorChain`（含 `nextCall`/`nextStream`/`getCallAdvisors`/`copy`）/`BaseAdvisor`（**是 interface 不是抽象类**，`before`/`after` 双参 abstract，`DEFAULT_SCHEDULER` 常量与 `getScheduler()` default 方法）的完整实证规格以 [教程 05-SpringAI核心机制/02-Advisor链与拦截器 §2.1] 为准（javap 实证，包 `org.springframework.ai.chat.client.advisor.api`；`DEFAULT_CHAT_MEMORY_PRECEDENCE_ORDER` 常量见其 §3.1；另有一处与示意代码的差异值得点出——真实 `Advisor` 的 `getName()` 是**抽象方法没有默认实现**，`getOrder()` 来自继承的 `Ordered` 接口，所以 Demo 1 的 `AuditAdvisor` 才必须自己实现这两个方法）。本篇其余各节专注机制：责任链内部实现（§3）、context 传递（§4）、生产级示例（§5）、流式差异（§6）。


## 3. Demo 2：短路实验——把链子拆开看责任链

### 3.1 现象：不调 nextCall，模型一次都不被调

Demo 1 里两个 Advisor 都规规矩矩调了 `chain.nextCall`。现在反过来：**写一个 Advisor 不调它，直接还一个自制响应回去**——链会发生什么？

在 `advisor/` 包里新增一个文件（`src/main/java/com/example/advisordemo/advisor/CacheStubAdvisor.java`）：

```java
package com.example.advisordemo.advisor;

import java.util.List;

import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;

// 短路实验：order=50 排在两个 Audit 前面，问句里带"cache-hit"暗号就命中——
// 直接回自制固定答案，chain.nextCall 不调用，模型与内层 Advisor 全部跳过。
public class CacheStubAdvisor implements CallAdvisor {

    @Override
    public ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain) {
        // 最小"缓存"：问句含暗号即命中（真实的语义缓存命中判断见 §5.1）
        if (request.prompt().getContents().contains("cache-hit")) {
            System.out.println("[CacheStub|order=50] 命中，短路——不再调 chain.nextCall");
            // 造一个不经过模型的响应：ChatResponse.builder() 组装，只包一条 Generation
            ChatResponse stub = ChatResponse.builder()
                    .generations(List.of(new Generation(
                            new AssistantMessage("（缓存答案）责任链：处理者串成链，逐环处理或下传。"))))
                    .build();
            return ChatClientResponse.builder()
                    .chatResponse(stub)
                    .context(request.context())   // 请求 context 原样带给调用方（两份 context 的讲究见 §4.2）
                    .build();
        }
        // 未命中 → 放行，链继续往下走
        System.out.println("[CacheStub|order=50] 未命中，放行");
        return chain.nextCall(request);
    }

    @Override
    public String getName() {
        return "CacheStub";
    }

    @Override
    public int getOrder() {
        return 50;   // 比 A(100)/B(200) 都小——它是最外层（最先执行）的一环
    }
}
```

然后把启动类 `AdvisorChainDemoApplication` 的装配行改成把三个 Advisor 全挂上（**整方法替换**，改动点见 ★）：

```java
    // Demo 2 主线：短路实验——三个 Advisor 全挂上，看命中/未命中两种走法
    @Bean
    CommandLineRunner advisorChainDemo(ChatModel chatModel) {
        return args -> {
            // ChatModel 由 starter 按 application.yml 自动装配（DeepSeek 兼容端点）
            ChatClient client = ChatClient.builder(chatModel)
                    .defaultAdvisors(          // Advisor 从这里挂上链（编排写法详解归 02 篇，这里只求链转起来）
                            new CacheStubAdvisor(),   // ★ 本步新增：短路 Advisor，order=50 最外层
                            new AuditAdvisor("A", 100),
                            new AuditAdvisor("B", 200))
                    .build();

            String answer = client.prompt()
                    .user("cache-hit 用一句话解释责任链模式")   // ★ 本步修改：原为"用一句话解释责任链模式"——带暗号触发短路
                    .call()
                    .content();                // 终端方法：此刻链才真正走起来（01 篇拆到终端方法为止）
            System.out.println("模型回复：" + answer);
        };
    }
```

**跑起来，先看命中**（问句带 `cache-hit`）：

```text
[CacheStub|order=50] 命中，短路——不再调 chain.nextCall
模型回复：（缓存答案）责任链：处理者串成链，逐环处理或下传。
```

只有 CacheStub 一行——**A 和 B 整个消失，模型请求根本没发出**（网络面板/账单里都不会有这次调用）。再把问句里的 `cache-hit` 删掉跑一次，看未命中：

```text
[CacheStub|order=50] 未命中，放行
[Audit-A|order=100] 去程：接到请求
[Audit-B|order=200] 去程：接到请求
[Audit-B|order=200] 回程：拿到响应
[Audit-A|order=100] 回程：拿到响应
模型回复：责任链模式是……（每次生成不同）
```

两个现象对照着看：**短路 = 从命中点截断，命中点之后的链一概不执行**；未命中则链完整走完。这就是 §1.2 那张对比表里"可短路"的实体。链凭什么能这样"走到谁、谁决定放不放"？拆开它的源码。

### 3.2 链的骨架：责任链数据结构

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    subgraph Chain["AdvisorChain 执行链"]
        A1["Advisor #1<br/>order=100"] --> A2["Advisor #2<br/>order=200"]
        A2 --> A3["Advisor #3<br/>order=300"]
        A3 --> MODEL["ChatModel<br/>（链末端）"]
    end

    RESPONSE["ChatResponse"] --> A3
    A3 --> A2
    A2 --> A1
    A1 --> RESULT["最终返回"]

    style A1 fill:#bbdefb
    style A2 fill:#c8e6c9
    style A3 fill:#fff9c4
    style MODEL fill:#ffcdd2
```

图上读出的结构：去程沿 order 升序走到链末端 ChatModel，响应沿链逆序穿回来——正是 Demo 1 控制台现象的图形版。下面这段代码是这张图的骨架（**讲解用简化模型**；2.0.0 的真实实现类叫 `DefaultAroundAdvisorChain`，一个类同时实现 `CallAdvisorChain` 与 `StreamAdvisorChain`，源码实证——不存在 `DefaultCallAdvisorChain`/`DefaultStreamAdvisorChain` 这两个类。真实语义见 §3.3）：

```java
public class DefaultCallAdvisorChain implements CallAdvisorChain {

    private final List<CallAdvisor> advisors;
    private final ChatModel chatModel;
    private int currentIndex = 0;

    public DefaultCallAdvisorChain(List<Advisor> allAdvisors, ChatModel chatModel) {
        // 过滤 + 排序
        this.advisors = allAdvisors.stream()
            .filter(a -> a instanceof CallAdvisor)
            .map(a -> (CallAdvisor) a)
            .sorted(Comparator.comparingInt(Advisor::getOrder))
            .toList();
        this.chatModel = chatModel;
    }

    @Override
    public ChatClientResponse nextCall(ChatClientRequest request) {
        if (currentIndex < advisors.size()) {
            CallAdvisor advisor = advisors.get(currentIndex++);
            return advisor.adviseCall(request, this);
        }
        // 所有 Advisor 执行完毕 → 调用 ChatModel
        return invokeModel(request);
    }

    private ChatClientResponse invokeModel(ChatClientRequest request) {
        ChatResponse response = chatModel.call(request.prompt());
        return ChatClientResponse.builder()
            .chatResponse(response)
            .context(request.context())
            .build();
    }
}
```

**关键设计点**：
- **链不可重用**——链在每次 `call()`/`stream()` 时构建（`DefaultChatClient.buildAdvisorChain`），内部用 `ConcurrentLinkedDeque` 逐次 `pop()`；同一个响应规格对象只能消费一次（详见 01 篇 §1.3）。
- **排序在构造时完成**——`OrderComparator.sort` 按 `getOrder()` 升序排列；该排序是稳定的，同 Order 的 Advisor 保持注册顺序（显式依赖这一点的代码很脆，见 §7.3）。
- **链末端是 ChatModel**——`buildAdvisorChain()` 在业务 Advisor 之后追加两个 final 类 `ChatModelCallAdvisor`/`ChatModelStreamAdvisor`（两者 `getOrder()` 都是 `LOWEST_PRECEDENCE`），由它们发起模型调用（javap 实证）。

对照 Demo 2 再读一遍简化模型：`nextCall` 只有三行逻辑——队列还有人就取下一个，队列空了就打模型。**短路之所以能"截断"，就是因为短路 Advisor 拿到控制权后选择不调 `nextCall`**，队列里排在它后面的 Advisor 永远轮不上。

### 3.3 真实实现：DefaultAroundAdvisorChain 的五个事实

`DefaultAroundAdvisorChain`（`org.springframework.ai.chat.client.advisor`）同时实现 `CallAdvisorChain` 与 `StreamAdvisorChain`，2.0.0 源码给出的可依赖事实：

| # | 事实 | 工程含义 |
|---|------|---------|
| 1 | 构造器把 Advisor 列表拆成 **call 队列**与 **stream 队列**（只实现 `CallAdvisor` 的进前者，只实现 `StreamAdvisor` 的进后者，两栖的进两个队列） | 一个 Advisor 只实现 `adviseCall`，在 `stream()` 路径上根本不在队列里——静默绕过 |
| 2 | `nextCall`/`nextStream` 每次 `pop()` 队首；队列空时抛 `IllegalStateException` | 链是**一次性游标**，不是可重放管道；响应规格不能二次消费 |
| 3 | `copy(CallAdvisor after)` / `copy(StreamAdvisor after)` 取 `getCallAdvisors()` 原始列表中 **after 之后**的 `subList`，重建一条新链 | 供 `ToolCallingAdvisor` 在工具循环里"跳过自己、从下一环重新走"；`after` 不在链里则抛 `IllegalArgumentException` |
| 4 | `mutate()` 用 `LinkedHashSet` 合并 call + stream 两份原始列表后重建 | 运行时增删 Advisor 的入口（如结构化输出校验临时插入 `StructuredOutputValidationAdvisor`） |
| 5 | 每个 Advisor 的执行都被 `AdvisorObservationDocumentation.AI_ADVISOR` 包成 span（`advisorName`/`order` 进上下文） | 链上每环的耗时与顺序在观测里逐环可见；排查"谁拖慢了"按 span 看 |

`copy(after)` 的一个细节：它按 **identity** 在原始列表中找 `after`（Advisor 没重写 `equals`），所以传一个"内容相同的新实例"会找不到而抛异常——必须传链里那个对象本身。

### 3.4 流式链：另一条队列

简化模型里同步链一次返回一个值；流式链返回的是 Flux（流式 Advisor 怎么写见 §6）。骨架同构——队列、游标、链末端（**本段类名同样是简化示意**；真实形态仍是 §3.3 的 `DefaultAroundAdvisorChain`——它另有一个 stream 队列，`nextStream` 从该队列 `pop()`，队列空时抛 `No StreamAdvisors available to execute`）：

```java
public class DefaultStreamAdvisorChain implements StreamAdvisorChain {

    private final List<StreamAdvisor> advisors;
    private final ChatModel chatModel;
    private int currentIndex = 0;

    @Override
    public Flux<ChatClientResponse> nextStream(ChatClientRequest request) {
        if (currentIndex < advisors.size()) {
            StreamAdvisor advisor = advisors.get(currentIndex++);
            return advisor.adviseStream(request, this);
        }
        // 链末端：调用 ChatModel.stream()
        return chatModel.stream(request.prompt())
            .map(chatResponse -> ChatClientResponse.builder()
                .chatResponse(chatResponse)
                .context(request.context())
                .build());
    }
}
```


## 4. Demo 3：context——链上传递数据的真实语义

### 4.1 现象：上游写入、下游读到

链上的 Advisor 互相不认识（`AuditAdvisor` 不知道 `CacheStubAdvisor` 存在），但它们经常需要共享数据：网关层写入租户 ID、检索层读取；检索层写入命中文档、审计层读取。**链给它们的公共管道就是请求对象上的 context Map**。

两个新文件跑一遍这个现象。第一个是写入方（`src/main/java/com/example/advisordemo/advisor/TenantTagAdvisor.java`）：

```java
package com.example.advisordemo.advisor;

import java.util.UUID;

import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;

// 写入方：order=100，把请求级数据放进 request context——下游所有 Advisor 都能读到。
// 真实场景这里写的是租户 ID、用户身份、trace 标签等"下游都要看"的请求级数据。
public class TenantTagAdvisor implements CallAdvisor {

    @Override
    public ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain) {
        String traceId = UUID.randomUUID().toString();
        // context() 在链内共享同一个 Map：put 一次，下游直接可见（真实类型与共享语义见 §4.2）
        request.context().put("trace_id", traceId);
        System.out.println("[TenantTag|order=100] 写入 trace_id=" + traceId);
        return chain.nextCall(request);
    }

    @Override
    public String getName() {
        return "TenantTag";
    }

    @Override
    public int getOrder() {
        return 100;
    }
}
```

第二个是读取方（`src/main/java/com/example/advisordemo/advisor/TraceLogAdvisor.java`）：

```java
package com.example.advisordemo.advisor;

import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;

// 读取方：order=200，回程时从 context 里读上游写入的数据——
// 注意读的是"请求 context"：请求链已经走完，但它携带的 Map 还在手里。
public class TraceLogAdvisor implements CallAdvisor {

    @Override
    public ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain) {
        ChatClientResponse response = chain.nextCall(request);
        // 回程读请求 context：拿到的是 TenantTag 写入的同一个值
        String traceId = (String) request.context().get("trace_id");
        System.out.println("[TraceLog|order=200] 读到 trace_id=" + traceId);
        return response;
    }

    @Override
    public String getName() {
        return "TraceLog";
    }

    @Override
    public int getOrder() {
        return 200;
    }
}
```

把两个新 Advisor 挂上链（把 `defaultAdvisors(...)` 换成 `new TenantTagAdvisor(), new TraceLogAdvisor()` 即可），跑起来，控制台两行一一对应：

```text
[TenantTag|order=100] 写入 trace_id=3f8a2c1e-...（每次运行不同）
[TraceLog|order=200] 读到 trace_id=3f8a2c1e-...（与上一行逐字相同）
```

写入的与读到的是同一个值——**这就是 context 作为"链上通信管道"的现象**。下面的时序图把它推广到多环往返的场景（谁在什么时机写、谁在什么时机读）：

```mermaid
sequenceDiagram
    participant RAG as RAG Advisor
    participant SEC as Security Advisor
    participant MOD as ChatModel

    RAG->>RAG: before(): context.put("retrieved_docs", docs)
    RAG->>SEC: nextCall(request with context)
    SEC->>SEC: before(): context.put("user_id", "u123")
    SEC->>MOD: nextCall(request with context)
    MOD-->>SEC: response
    SEC->>SEC: after(): 读取 context.get("user_id")
    SEC-->>RAG: response
    RAG->>RAG: after(): 读取 context.get("retrieved_docs")
```

（图中 before()/after() 是 BaseAdvisor 系 Advisor 的两个挂点——§6 会讲流式下它们的真实时机。）

配合时序图的机制示意代码（**本块沿用 §2.3 示意模型的 before/after 单参写法，属概念代码、不追求可编译**——真实 `CallAdvisor` 只有 `adviseCall`，单参 before 编译不过；`CallAdvisor` 无单参 `before()` 的修正先例见 §5.1 的 ⚠ 注释，两段正确示范见本节上方 `TenantTagAdvisor`/`TraceLogAdvisor`）：

```java
// Advisor 1: 注入上下文
public class RAGAdvisor implements CallAdvisor {
    @Override
    protected ChatClientRequest before(ChatClientRequest request) {
        List<Document> docs = vectorStore.search(request.prompt());
        // 向 context 写入
        request.context().put("retrieved_docs", docs);

        // 修改 Prompt 注入检索结果
        String enrichedPrompt = request.prompt() + "\n参考信息：" + docs;
        return request.mutate().prompt(new Prompt(enrichedPrompt));
    }
}

// Advisor 2: 读取上下文
public class LoggingAdvisor implements CallAdvisor {
    @Override
    protected ChatClientResponse after(ChatClientResponse response) {
        List<Document> docs = (List<Document>) response.context().get("retrieved_docs");
        log.info("RAG 使用了 {} 个文档", docs != null ? docs.size() : 0);
        return response;
    }
}
```

### 4.2 请求 context 与响应 context 是两份东西

上面两段（demo 的正确示范与示意代码）都把"context"写得像同一个 Map，真实语义要拆开看。先看装数据的两个载体长什么样：

```java
public class ChatClientRequest {
    private Prompt prompt;
    private Map<String, Object> context;   // 贯穿整个链的上下文

    public ChatClientRequest mutate() {
        // 不可变模式：每次修改返回新实例
        return new ChatClientRequest(this.prompt, new HashMap<>(this.context));
    }
}
```

**真实类型规格**（javap 实证）——`ChatClientRequest` 与 `ChatClientResponse` 在 2.0.0 中都是 **record**（上方是简化示意）：

| 类型 | record 组件 | 访问器 | 派生方法 |
|------|------------|--------|---------|
| `ChatClientRequest` | `(Prompt prompt, Map<String, Object> context)` | `prompt()` / `context()` | `copy()`（同值新实例）；`mutate()` → `ChatClientRequest.Builder`（方法：`prompt(Prompt)` / `context(Map)` / `context(String, Object)` / `build()`）；静态 `builder()` |
| `ChatClientResponse` | `(ChatResponse chatResponse, Map<String, Object> context)` | `chatResponse()` / `context()` | `copy()`；`mutate()` → `ChatClientResponse.Builder`（`chatResponse(...)` / `context(...)` ×2 / `build()`）；静态 `builder()` |

注意 record 访问器是 `prompt()` 而非 `getPrompt()`；`context()` 返回的 Map 在 Advisor 间共享同一实例（这是 §4.1 借 context 通信的前提）。

载体确认完，两份 context 的语义差异逐维对照（2.0.0 sources + /tmp 探针实证）：

| 维度 | 请求 `ChatClientRequest.context()` | 响应 `ChatClientResponse.context()` |
|------|-----------------------------------|-------------------------------------|
| 底层类型 | 初始为 `ConcurrentHashMap`（`toChatClientRequest` 用 `new ConcurrentHashMap<>(advisorParams)`）；经 `mutate()` 派生后是普通 `HashMap` | 每个响应新建的 `HashMap`（`ChatClientResponse.Builder` 的字段） |
| 来源 | 请求级 `AdvisorSpec.param(...)` + 各 Advisor 的写入 | 由链末端从请求 context 复制；流式下 `ChatClientMessageAggregator` 用**同一个 HashMap** 跨 chunk 累积 |
| 修改语义 | 同一请求对象在链内共享，直接 `put` 对下游可见；`mutate()` 则复制出新 Map/新请求 | 修改只对拿到该响应对象的**外层** Advisor 可见，**不会回写请求 context** |
| 正确用途 | 传租户、用户身份、trace 标签等"下游都要看"的请求级数据 | 回传本次结果元数据（命中文档、缓存标记、审计结论）给调用方 |

两个直接后果：

1. **从响应往请求方向传数据不可行**。在 `after()` 里 `response.context().put("k", v)`，外层 Advisor 能读到（同一个响应对象往外传），但请求链已经走完，`ChatClientRequest.context()` 里没有这个键。需要让外层在**请求阶段**看到的数据，必须在 `before()`/`adviseCall` 调 `nextCall` 之前写进 `request.mutate().context(...)`。
2. **响应 context 可直接改但不是不可变契约**。它是 HashMap，`put` 能成功（探针实测）；但下次框架实现换成 `Map.copyOf` 就会抛 `UnsupportedOperationException`。跨 Advisor 回传请统一走 `response.mutate().context(k, v).build()`，语义显式且不依赖实现细节。

### 4.3 响应改写：不可变对象怎么换内容

后置处理最常见的重活是**改写响应**——脱敏、缓存回放、审计标注。坑在于 `ChatResponse` 本身是不可变对象，"改一个字段"必须构造新对象。完整可编译的示范类（基于真实 `BaseAdvisor` 接口，`after` 为双参签名）：

```java
// Spring AI 2.0.0 —— 响应改写：ChatResponse 不可变，用 builder().from(...) 派生
// （本类为原文 after 方法片段的完整类补全：实现真实 BaseAdvisor——before/after 双参 abstract、
//   getOrder 来自 Ordered；getName 走 BaseAdvisor 的 default 实现，不必覆写）
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.AdvisorChain;
import org.springframework.ai.chat.client.advisor.api.BaseAdvisor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;

public class PiiMaskingAdvisor implements BaseAdvisor {

    @Override
    public ChatClientResponse after(ChatClientResponse response, AdvisorChain chain) {
        ChatResponse original = response.chatResponse();
        if (original == null || original.getResult() == null) {
            return response;
        }
        // 只改文本、保留 usage/metadata/工具调用：from(original) 先全量复制
        String masked = maskPii(original.getResult().getOutput().getText());
        ChatResponse rewritten = ChatResponse.builder()
                .from(original)
                .generations(java.util.List.of(new Generation(
                        new AssistantMessage(masked), original.getResult().getMetadata())))
                .build();
        return response.mutate()
                .chatResponse(rewritten)
                .context("audit.masked", true)
                .build();
    }

    // BaseAdvisor 的另一个 abstract 方法：本 Advisor 只改响应，请求原样放行
    @Override
    public ChatClientRequest before(ChatClientRequest request, AdvisorChain chain) {
        return request;
    }

    // Ordered 抽象方法的实现：脱敏属后置处理段位（数值段表见 §5.4）
    @Override
    public int getOrder() {
        return 700;
    }

    // PII 脱敏的最小形态：正则替换 11 位手机号；生产替换为完整脱敏规则引擎
    private String maskPii(String text) {
        return text == null ? "" : text.replaceAll("1\\d{10}", "1**********");
    }
}
```

**返回值重写的边界**：`ChatResponse`/`Generation`/`AssistantMessage` 都是不可变对象，任何"改一个字段"都必须构造新对象；`builder().from(original)` 是保留 metadata/usage 的安全起点。改写时容易丢的三样东西——`Generation.getMetadata()`（finishReason）、`ChatResponse.getMetadata()`（usage/模型名）、`AssistantMessage.getToolCalls()/getMedia()`——脱敏或缓存回放场景务必逐项确认。上面示例按"单 Generation"写；`n > 1` 的多候选场景要遍历 `getResults()` 逐条重建，不能只取 `getResult()`。


## 5. Demo 4：生产级三件套——缓存、限流、路由与 Order 段位

### 5.1 语义缓存 Advisor

第一个生产级形态：问句来了先查语义缓存（向量相似度），命中就短路、未命中才放行并把新答案回填缓存——Demo 2 的 `CacheStubAdvisor` 换成真实弹药：

```java
import java.util.List;
import java.util.Map;

import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisor;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisorChain;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;

@Component
@Order(50)  // 最先执行，缓存命中时短路（段位约定见 §5.4）
public class SemanticCacheAdvisor implements CallAdvisor, StreamAdvisor {

    private final VectorStore vectorStore;

    public SemanticCacheAdvisor(VectorStore vectorStore) {
        this.vectorStore = vectorStore;
    }

    // 打点出口的最小形态：生产替换为 Micrometer MeterRegistry.counter(name).increment()
    private final Metrics metrics = new Metrics();

    static class Metrics {
        void increment(String name) {
            System.out.println("[metrics] " + name);
        }
    }

    // ⚠ 修正（javap 实证）：CallAdvisor 无单参 before()——缓存查找逻辑并入 adviseCall；
    // SearchRequest 无静态 query()（用 builder().query(String)）；context() 只读，不直接 put
    @Override
    public ChatClientResponse adviseCall(ChatClientRequest request,
                                           CallAdvisorChain chain) {
        // 1. 在缓存中按查询文本搜索相似
        List<CacheEntry> similar = vectorStore.similaritySearch(
            SearchRequest.builder()
                .query(request.prompt().getContents())
                .topK(1)
                .similarityThreshold(0.95)
                .build()
        );

        if (!similar.isEmpty()) {
            // 2. 缓存命中 → 短路（不调用 chain.nextCall）
            metrics.increment("cache.hit");
            return ChatClientResponse.builder()
                .chatResponse(buildResponse(similar.get(0).answer()))
                .context(request.context())
                .build();
        }

        // 3. 缓存未命中 → 放行并缓存新结果
        metrics.increment("cache.miss");
        ChatClientResponse response = chain.nextCall(request);
        vectorStore.add(List.of(
            Document.builder().text(request.prompt().getContents())
                .metadata(Map.of("answer", response.chatResponse().getResult().getOutput().getText()))
                .build()
        ));
        return response;
    }

    @Override
    public Flux<ChatClientResponse> adviseStream(ChatClientRequest request,
                                                   StreamAdvisorChain chain) {
        List<CacheEntry> similar = vectorStore.similaritySearch(
            SearchRequest.builder()
                .query(request.prompt().getContents())
                .topK(1)
                .similarityThreshold(0.95)
                .build()
        );
        if (!similar.isEmpty()) {
            return Flux.just(ChatClientResponse.builder()
                .chatResponse(buildResponse(similar.get(0).answer()))
                .context(request.context())
                .build());
        }
        return chain.nextStream(request);
    }

    @Override
    public String getName() { return "SemanticCacheAdvisor"; }

    @Override
    public int getOrder() { return 50; }   // 与 @Order(50) 同值：注解管 Bean 注入排序，getOrder() 管链上排序

    // 缓存命中时的响应构造：把答案文本包成单 Generation 的 ChatResponse
    private ChatResponse buildResponse(String answer) {
        return ChatResponse.builder()
            .generations(List.of(new Generation(new AssistantMessage(answer))))
            .build();
    }
}
```

> **两处照抄前须知**（补全时保留原代码行不动，编译裁决见本节末尾）：① `CacheEntry` 是你的语义缓存条目封装，最小形态 = `record CacheEntry(String answer)`；② 真实 `VectorStore.similaritySearch(SearchRequest)` 的返回类型是 `List<Document>`（javap 实证），与上面 `List<CacheEntry>` 的赋值不匹配——命中后取答案的真实写法应从 `Document.getMetadata().get("answer")` 取（与下方 `add` 时存入的 metadata 键对应）。此类型不一致按原文保留、待裁决（见 §10 后的待裁清单说明）。

`cache.hit` / `cache.miss` 埋点上来之后，命中率这样判读：

- **命中率过低（<20%）**：白付检索与 Embedding 成本——语义缓存每次未命中都要跑一次向量检索，命中率兜不住这笔开销时，应撤下缓存或重定键（如按业务意图分桶后再做相似度匹配）。
- **命中率突增（如 30% → 70%）**：先别庆祝，大概率是**大面积误命中**——典型诱因是上游 Prompt 改动导致问句聚集，相似度阈值被批量击穿。立即抽检命中样本的答案一致性，不一致就收紧阈值或回滚。

### 5.2 限流 Advisor

第二个形态：请求进链先过限流闸门，超限直接回错误响应，连检索和模型的成本都省掉：

```java
import java.time.Duration;

import java.util.List;

import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

@Component
@Order(10)  // 安全检查最先执行（段位约定见 §5.4）
public class RateLimitAdvisor implements CallAdvisor {

    private final RateLimiter rateLimiter;  // Redis + 令牌桶
    // RateLimiter：你的限流器封装（读者自有类），最小形态 =
    //   boolean tryAcquire(String userId, int permits, Duration window)——窗口内拿不到配额返回 false

    public RateLimitAdvisor(RateLimiter rateLimiter) {
        this.rateLimiter = rateLimiter;
    }

    @Override
    public ChatClientResponse adviseCall(ChatClientRequest request,
                                           CallAdvisorChain chain) {
        String userId = (String) request.context().get("user_id");

        if (!rateLimiter.tryAcquire(userId, 10, Duration.ofMinutes(1))) {
            // 限流 → 直接返回错误，不调用 LLM
            metrics.increment("rate_limit.exceeded");
            return ChatClientResponse.builder()
                .chatResponse(buildErrorResponse("请求过于频繁，请稍后再试"))
                .context(request.context())
                .build();
        }

        return chain.nextCall(request);
    }

    @Override
    public String getName() { return "RateLimitAdvisor"; }

    @Override
    public int getOrder() { return 10; }   // 与 @Order(10) 同值

    // 限流错误响应的最小构造：单 Generation 包提示文本（与 §5.1 的 buildResponse 同型）
    private ChatResponse buildErrorResponse(String message) {
        return ChatResponse.builder()
            .generations(List.of(new Generation(new AssistantMessage(message))))
            .build();
    }

    // 打点出口最小形态：同 §5.1 的 Metrics
    private final Metrics metrics = new Metrics();

    static class Metrics {
        void increment(String name) {
            System.out.println("[metrics] " + name);
        }
    }
}
```

（`user_id` 从哪来？上游的认证 Advisor 在请求阶段写入请求 context——写入姿势见 §4.1 的 `TenantTagAdvisor`。）

### 5.3 多模型路由 Advisor

第三个形态：按请求特征把流量分给不同模型——长上下文走 Claude、代码任务走 GPT、其余走本地 Ollama：

```java
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisor;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisorChain;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

@Component
@Order(100)  // 路由段位（段位约定见 §5.4）
public class ModelRoutingAdvisor implements CallAdvisor, StreamAdvisor {

    private final ChatModel gptModel;
    private final ChatModel claudeModel;
    private final ChatModel ollamaModel;

    public ModelRoutingAdvisor(ChatModel gptModel, ChatModel claudeModel, ChatModel ollamaModel) {
        this.gptModel = gptModel;
        this.claudeModel = claudeModel;
        this.ollamaModel = ollamaModel;
    }

    @Override
    public ChatClientResponse adviseCall(ChatClientRequest request,
                                           CallAdvisorChain chain) {
        // 根据请求特征选择模型（selectModel 判据见下——逻辑照搬可用，落点在 ChatClient 层）
        ChatModel selected = selectModel(request);

        // ⚠ 机制留白（诚实声明）：单个 ChatModel 请求发出后，链末端用哪个模型已定——
        // Advisor 内"换模型"没有干净的公开挂点（context 是只读视图，直接 put 不是有效机制）。
        // 生产正解是**多 ChatClient Bean 架构**：路由在 ChatClient 层完成（每模型一个 Bean），
        // 完整实现见 [教程 11-企业级架构主干/13-模型路由与降级]；本类的 selectModel 判据逻辑照搬可用。
        return chain.nextCall(request);
    }

    @Override
    public Flux<ChatClientResponse> adviseStream(ChatClientRequest request,
                                                   StreamAdvisorChain chain) {
        // 流式路径同样只做判别；换模型的机制留白与同步路径相同
        selectModel(request);
        return chain.nextStream(request);
    }

    @Override
    public String getName() { return "ModelRoutingAdvisor"; }

    @Override
    public int getOrder() { return 100; }   // 与 @Order(100) 同值

    private ChatModel selectModel(ChatClientRequest request) {
        String prompt = request.prompt().getContents();

        if (prompt.length() > 50000) {
            return claudeModel;  // 长上下文用 Claude
        }
        if (isCodeTask(prompt)) {
            return gptModel;     // 代码任务用 GPT
        }
        return ollamaModel;      // 其他用本地 Ollama（成本最低）
    }

    // 任务类型判别的最小形态：关键词示意；生产替换为意图分类器
    private boolean isCodeTask(String prompt) {
        return prompt.contains("代码") || prompt.contains("实现") || prompt.contains("调试");
    }
}
```

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    REQ["请求进入"] --> ROUTE{"模型路由 Advisor"}
    ROUTE -->|"长上下文"| CLAUDE["Claude"]
    ROUTE -->|"代码任务"| GPT["GPT-4"]
    ROUTE -->|"通用/低成本"| OLLAMA["Ollama（本地）"]

    CLAUDE --> CACHE{"语义缓存 Advisor"}
    GPT --> CACHE
    OLLAMA --> CACHE

    CACHE -->|"命中"| RETURN_C["返回缓存"]
    CACHE -->|"未命中"| RATE{"限流 Advisor"}
    RATE -->|"放行"| LLM["调用 LLM"]
    RATE -->|"超限"| RETURN_R["返回限流错误"]
    LLM --> LOG{"日志 Advisor"}
    LOG --> RESULT["最终返回"]

    style ROUTE fill:#e1bee7
    style CACHE fill:#c8e6c9
    style RATE fill:#ffcdd2
```

三个 Advisor 在链上的协作顺序就是这张图：路由（100）→ 缓存短路（50，图上在路由内层）→ 限流（10）→ 放行调模型 → 后置日志。等等——**图上缓存在路由后面、Order 却是 50 比 100 小**？这正是要刻意体会的点：Order 越小越靠外层（越先执行），图只是画"决策流"不画"链序"。三个生产级 Advisor 的 order 到底怎么选，看段位表。

（流式路径的补充：`ModelRoutingAdvisor` 同时实现了 `adviseStream`——否则按 §3.3 事实 1，它会在流式路径上被静默绕过。）

### 5.4 Order 数值段分配：给自定义 Advisor 选段位

执行顺序的洋葱模型图解（前置按 Order 升序、后置按降序回程）见 [教程 05-SpringAI核心机制/02-Advisor链与拦截器 §2.3-§2.4]；内置 Advisor 的默认 Order 清单与设计四原则（依赖/安全/性能/可观测）见其 §3。本篇补一张工程上的**数值段分配约定表**——给自定义 Advisor 选 Order 时按段入座，避免全挤在默认值上互相踩（本篇 §5 的三个示例 Advisor 就是按这张表选的值）：

| Order 范围 | 用途 | 示例 |
|-----------|------|------|
| 1-50 | 安全/认证（最先执行） | 限流、Token 验证 |
| 50-100 | 缓存（可能短路） | 语义缓存 |
| 100-200 | 路由/选择 | 模型路由、A/B 测试 |
| 200-500 | 内容增强 | RAG 检索、上下文注入 |
| 500+ | 后置处理（可观测性） | 日志、指标、脱敏 |


## 6. 流式 Advisor 的特殊考量

### 6.1 流式中的 before/after 不对称——而且 after 不是逐 chunk 执行

同步模式下 `before` 与 `after` 一次配对；流式模式下两者**执行时机完全不同**，且真实 `BaseAdvisor` 的语义比"after 对每个 chunk 执行"更窄：

| 阶段 | 同步 `adviseCall`（BaseAdvisor 默认实现） | 流式 `adviseStream`（BaseAdvisor 默认实现） |
|------|------------------------------------------|---------------------------------------------|
| `before` | 调 `chain.nextCall` 之前，调用线程上执行一次 | `Mono.just(request).publishOn(getScheduler())` 后执行一次——**默认在 `boundedElastic` 线程**（`DEFAULT_SCHEDULER`，javap + 源码实证） |
| 下游 | `chain.nextCall(request)` 单值返回 | `chain.nextStream(request)` 返回 Flux（订阅才真正开始） |
| `after` | 收到响应后执行一次 | **只在带 `finishReason` 的那个 chunk 上执行一次**——`AdvisorUtils.onFinishReason()` 判定，不是每个 chunk |
| 异常 | 原样传播 | 下游任意错误被包装成 `IllegalStateException("Stream processing failed", cause)` 后外抛 |

这一条直接决定流式审计/脱敏 Advisor 怎么写：如果按"每个 chunk 调 after"写，你的脱敏会**只对最后一个 chunk 生效**；如果按"after 一次性处理整段"，又拿不到逐帧视图。正确分工是：

```java
// Spring AI 2.0.0 —— 直接实现 StreamAdvisor：逐帧逻辑放 map/doOnNext，整段逻辑放 doOnComplete
// 注：metrics/audit 为你的依赖，此处给最小形态保证块内可编译（生产替换为 Micrometer 与审计服务客户端）
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisor;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisorChain;
import org.springframework.ai.chat.model.ChatResponse;

import reactor.core.publisher.Flux;
import reactor.core.publisher.SignalType;

public class StreamingAuditAdvisor implements StreamAdvisor {

    // 依赖出口的最小形态（文字说明版）：Metrics 打点帧长度与终止方式；Audit 落审计记录
    Metrics metrics = new Metrics();
    Audit audit = new Audit();

    static class Metrics {
        void countChunk(int length) { System.out.println("[metrics] chunk " + length); }
        void terminated(SignalType signal) { System.out.println("[metrics] 终止方式 " + signal); }
    }

    static class Audit {
        void record(ChatClientRequest request, String wholeText) { System.out.println("[audit] 整段 " + wholeText.length() + " 字"); }
        void failed(ChatClientRequest request, Throwable e) { System.out.println("[audit] 失败留证：" + e.getMessage()); }
    }

    @Override
    public Flux<ChatClientResponse> adviseStream(ChatClientRequest request,
                                                 StreamAdvisorChain chain) {
        StringBuilder whole = new StringBuilder();
        return chain.nextStream(request)
                .doOnNext(r -> {                       // 逐帧：这里才是"每个 chunk 一次"
                    String text = textOf(r.chatResponse());
                    whole.append(text);
                    metrics.countChunk(text.length());
                })
                .doOnComplete(() -> audit.record(request, whole.toString()))  // 整段：完成时一次
                .doOnError(e -> audit.failed(request, e))                     // 失败：留证后原样外传
                .doFinally(signal -> metrics.terminated(signal));              // 终止方式分桶
    }

    private String textOf(ChatResponse r) {
        return r == null || r.getResult() == null ? "" : r.getResult().getOutput().getText();
    }

    @Override
    public String getName() { return "StreamingAuditAdvisor"; }

    @Override
    public int getOrder() { return 600; }
}
```

> **为什么不用 `BaseAdvisor` 写这个**：继承 `BaseAdvisor` 会得到"`before` 在 boundedElastic、`after` 只在 finishReason chunk、异常被包一层"的三件套。只有确实需要"请求前改一次、结束时看一次"的 Advisor（如记忆注入、RAG 增强）才适合它；需要逐帧处理的 Advisor 直接实现 `StreamAdvisor`，心智负担更低（RAG Advisor 正是 `BaseAdvisor`，所以流式下它只在最后一帧回填文档元数据——[教程 05-SpringAI核心机制/12-模块化RAG与RetrievalAugmentationAdvisor §9.3] 的 `.last()` 读法不是巧合）。

### 6.2 流式聚合 Advisor

有些 Advisor 需要看到完整的流式输出才能做决策（如内容审查）：

```java
// 流式能力必须实现 StreamAdvisor（CallAdvisor 只有 adviseCall，挂 adviseStream 编译不过）
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisor;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisorChain;

import reactor.core.publisher.Flux;

@Component
public class StreamingContentFilter implements StreamAdvisor {

    @Override
    public Flux<ChatClientResponse> adviseStream(ChatClientRequest request,
                                                   StreamAdvisorChain chain) {
        StringBuilder buffer = new StringBuilder();

        return chain.nextStream(request)
            .doOnNext(response -> {
                buffer.append(response.chatResponse().getResult().getOutput().getText());
            })
            .filter(response -> {
                // 累积检查
                String soFar = buffer.toString();
                return !containsForbidden(soFar);
            });
    }

    // 违禁内容判别的最小形态：关键词示意；生产替换为内容安全服务
    private boolean containsForbidden(String text) {
        return text.contains("违禁词示例");
    }

    @Override
    public String getName() { return "StreamingContentFilter"; }

    @Override
    public int getOrder() { return 600; }   // 后置处理段位（数值段表见 §5.4）
}
```

> **行为边界（照抄前须知）**：上面用 `filter` 做"累积检查"有个值得知道的特性——违禁词出现后，`buffer` 里已经含违禁内容，后续每一帧都会被 `filter` 滤掉，表现为"违禁点之后内容静默消失"，但**流不会被取消**（模型端会继续生成完）。需要"发现即掐断"的语义要用 `takeWhile`/`cancel` 路线，此处按原文形态保留，作为"累积检查"的最小示意。

（`@Component` 注解需 `import org.springframework.stereotype.Component;`——与 §5 各类相同，不再重复列出。）


## 7. 常见陷阱

### 7.1 忘记调用 chain.nextCall()

```java
// 错误：不调用 nextCall，链断裂
@Override
public ChatClientResponse adviseCall(ChatClientRequest request,
                                       CallAdvisorChain chain) {
    log.info("处理请求");
    // 没有 chain.nextCall() → LLM 永远不会被调用！
    return ChatClientResponse.builder().build();
}
```

Demo 2 的 `CacheStubAdvisor` 正是这个形态的**故意版**——区别只在：短路是"命中后主动不调"，陷阱是"忘了调"，现象完全一样（模型静默失联），排错时先查这里。

### 7.2 在 before 中做阻塞操作

```java
// 错误：阻塞 Event Loop（aside：private 方法加 @Override 也编译不过——接口实现必须 public）
@Override
public ChatClientRequest before(ChatClientRequest request) {
    Thread.sleep(5000); // ← 在 Event Loop 上阻塞
    return request;
}
```

（本块沿 §2.3 示意模型的单参 before 写法；WebFlux 铁律"禁止 EventLoop 上阻塞"与 Thread.sleep 的替代方案见 [教程 05-SpringAI核心机制/09-流式执行链源码解析] 与 §6.1 的 `DEFAULT_SCHEDULER` 机制。）

### 7.3 Order 冲突

```java
// 两个 Advisor 都用默认 Order
@Component
public class AdvisorA implements CallAdvisor {} // order = LOWEST_PRECEDENCE
@Component
public class AdvisorB implements CallAdvisor {} // order = LOWEST_PRECEDENCE
// 实际顺序 = 注册顺序（OrderComparator 稳定排序），但这不是可依赖的契约
```

**修正一个常见说法**：同 Order 时执行顺序**并非"不确定"**——`DefaultAroundAdvisorChain` 用 `OrderComparator.sort(...)`，底层是稳定排序，同值元素保持进入列表的顺序（本地探针：两个 order=0 的 Advisor 按声明顺序 `A before → B before → B after → A after`）。真正的问题是**"进入列表的顺序"本身不可控**：来自不同 `@Configuration` 的 Bean 注入顺序、`@Order` 注解与接口方法混用、运行期 `mutate()` 插入，都可能改变相对位置。所以工程纪律仍然是：**每个 Advisor 显式 `getOrder()`，且按 §5.4 的数值段分配，不依赖注册顺序**。默认值 `LOWEST_PRECEDENCE` 是"你没有排序意图"的标记，不是"最后执行"的可靠保证——链末端的 `ChatModelCallAdvisor` 也用同一个值。


## 8. 测试 Advisor

Advisor 是纯 Java 接口实现，测试不必起真实模型——用 Mockito 模拟链，断言"短路时 chain 不被碰"：

```java
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.util.HashMap;

import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest
class AdvisorTest {

    // 被测 Advisor：@SpringBootTest 下由容器注入（§5.1 的 @Component Bean）；
    // 不想连容器就直接 new 一个并注入假 VectorStore，退化为纯单元测试
    private final SemanticCacheAdvisor cacheAdvisor;

    AdvisorTest(SemanticCacheAdvisor cacheAdvisor) {
        this.cacheAdvisor = cacheAdvisor;
    }

    @Test
    void testCacheAdvisor_shouldShortcut() {
        ChatClientRequest request = ChatClientRequest.builder()
            .prompt(new Prompt("hello"))
            .context(new HashMap<>())
            .build();

        // 预置缓存命中（直接把答案写进缓存，模拟上一次请求已回填）
        // cache / generateKey：你的缓存访问与键生成封装——§5.1 的 vectorStore 语义缓存形态下，
        // 此行替换为向 vectorStore 预置一条与 "hello" 高分相似的 Document（metadata 带 answer）
        cache.put(generateKey(request), "cached answer");

        CallAdvisorChain mockChain = mock(CallAdvisorChain.class);
        // 2.0.0 真实签名：adviseCall(请求, 链)——命中即短路，chain 不该被碰
        ChatClientResponse response = cacheAdvisor.adviseCall(request, mockChain);

        // 验证 chain 没有被调用（短路）
        verify(mockChain, never()).nextCall(any());
        assertThat(response.chatResponse().getResult().getOutput().getText())
            .isEqualTo("cached answer");
    }
}
```


## 9. 企业级应用场景

> **本节做什么**：前八个 § 回答了"Advisor 链怎么走、怎么写、怎么测"；本节回答"真实企业里谁在用这条链、卡在哪、靠本篇哪个技术点接住"。读完你应该能对任何横切治理需求脱口说出三件事：**该写成哪个段位的 Advisor（§5.4）、短路该不该发生（§3.1）、审计被剪了算不算事故（§5.4 + 02 篇 §3.4）**。

### 9.1 场景速查总表（按行业）

| 行业/业务线 | 现场：这家公司在做什么 | 卡点：为什么这事不好办 | 落点：本篇哪个技术点接住 |
|---|---|---|---|
| 金融·投顾/风控问答 | 客户问持仓、产品、合规问题，监管要求每问可追溯 | 模型回复不落库 = 合规裸奔；更糟的是连"当时问的原句"都没留 | 审计 Advisor 分两种段位：内容审计贴模型（§5.4 的 500+ 段位，§6.1 的 StreamingAuditAdvisor 同款 600）、请求级合规审计放最外层（[教程 05-SpringAI核心机制/02-Advisor链与拦截器 §3.4] 误区二；两种审计的取舍场景三实跑拆解） |
| 电商·智能客服 | "怎么预约洗涤/怎么开发票"同型问法每天上万次，答案高度重复 | 每问都真调模型，峰值账单爆炸、高峰还排队 | 语义缓存命中短路：模型零调用（§5.1 形态，场景一实跑）；命中率两阈值判读（§5.1 的 <20% 与突增警报） |
| 多供应商接入平台 | DeepSeek/GPT/Claude 多家按任务分单，便宜模型扛量、贵模型解难 | 判据散在各业务方法里没法统一治理；在 Advisor 里换模型没有干净挂点（§5.3 机制留白） | 判据照搬 §5.3 的 selectModel，换模型落点在 ChatClient 层 per-request options（§5.3 生产正解，场景二实跑） |
| 高并发 C 端助手 | 热点事件带来流量尖峰，模型侧吞吐与配额有限 | 上游配额打爆就全线报错，钱花光服务瘫 | 限流 Advisor 最外层短路止损（§5.2）；与缓存组合——命中不占额度（场景三外内层实跑） |
| 出海 SaaS·多区域部署 | 欧盟用户走欧盟端点、东南亚走本地节点，数据不出区 | 区域判定与模型选择混在业务代码里，各区一改全改 | 路由判据归一（§5.3）+ 区域标签走 context 传递（§4.1 的 TenantTag 形态） |
| 企业知识库 RAG 问答 | 员工查制度手册，答案必须带引用来源 | 检索结果要注入 Prompt，命中文档还要传给下游审计 | BaseAdvisor before 注入 + context 写 retrieved_docs（§4.1 时序图）；流式下文档元数据走 finishReason 帧（§6.1） |
| 医疗·预问诊助手 | 患者描述症状，回复常带手机号等隐私 | 原文直达模型再原样回显患者端，泄露风险 | 响应改写脱敏：ChatResponse 不可变，`builder().from(original)` 派生（§4.3 的 PiiMaskingAdvisor） |
| 内容平台·AI 生成 | 逐字流式输出，内容安全要求整段审查 | 逐帧处理与整段审查时机不同，写错只审到最后一帧 | 直接实现 StreamAdvisor：逐帧 `doOnNext`、整段 `doOnComplete`（§6.1/§6.2） |
| 开放平台·API 计费 | 按 token 向开发者计费，每请求要留 usage 凭证 | usage 藏在响应 metadata 里，散取易漏、改写易丢 | 后置 Advisor 读 ChatResponse metadata 留痕；改写时保 metadata 的姿势（§4.3"容易丢的三样东西"反向用） |
| 智能办公·会议纪要 | 一小时会议转写文本几万字，一次丢给模型 | 常规模型窗口装不下，长窗口模型又贵 | 长度分档路由（§5.3 的 length 判据：长文本走长上下文模型，其余走常规） |
| 多租户 SaaS 平台 | 几百租户共用一条 Agent 链，配额按租户算 | "这是谁的请求"在链上传不动，限流只能全局一刀切 | 租户/用户标签上游写入 context（§4.1），限流 Advisor 从 context 取 user_id（§5.2 原文形态） |

> 共同判据一眼看穿：上表每一行的落点都是同一件事——**把治理逻辑做成 Advisor 挂上链（或按 §5.3 落在 ChatClient 层），靠 Order 段位排布执行序（§5.4），而不是抄进业务方法**。判断"该写 Advisor 还是该写业务代码"的尺子：这件事是不是**每个请求都要过一遍**？过的时候要不要**看或改 Prompt/响应**？两个都答"是"，就是 Advisor。

### 9.2 重点场景 × 基础 demo：照抄就能跑

三个最常见的落地形态，每个场景配一个**基础 demo**——不是项目级代码，是"一个启动类 + 几个小类 + 一条 curl"的最小实践件。每个 demo 都是**自包含小工程**：包根、启动类、路由前缀、profile 四处自洽，代码块逐行完整，不依赖文档之外任何已有工程，照抄即可运行。**预期输出两档口径**：确定性现象（Advisor 打点、命中输出、限流文案）给实跑原文逐字；模型生成内容给实跑取证示例 + 「模型自然语言内容每次生成不同，以实际返回为准」。

> **demo 工程约定（四处逐字自洽）**：包根 `test.test43`、启动类 `ApplicationTest43`、路由前缀 `/test43/**`、profile 名与配置文件名 `application-test43.yaml` 逐字一致；工程号本身可以换（本篇 = **test43**），自洽不能破。端口固定 8081——同一台机器同时只跑一个 demo 工程。pom 依赖与本篇 §2.1 的 advisor-chain-demo **零差异**（WebFlux + OpenAI starter），场景一给全文。

demo 骨架目录树（三个场景共用这一个工程，骨架在场景一建好）：

```text
test43/
└── src/main/
    ├── java/test/test43/
    │   ├── ApplicationTest43.java                # 启动类：挂 profile test43（场景一全文）
    │   ├── advisor/                              # 自定义 Advisor 目录：每个 Advisor 一个类文件（与 §2.2 同规）
    │   │   ├── SemanticCacheAdvisor.java         # 场景一引入，场景三复用：语义缓存，命中短路，order=50
    │   │   ├── AuditTrailAdvisor.java            # 场景三：审计打点，order=600（后置段位）
    │   │   └── FixedWindowRateLimitAdvisor.java  # 场景三：固定窗口限流，order=10（安全段位）
    │   └── controller/                           # 对外 REST 出口：三个场景各一条路由
    │       ├── CacheChatController.java          # 场景一：/test43/cache/chat（单缓存链）
    │       ├── RouteChatController.java          # 场景二：/test43/route/chat（ChatClient 层路由）
    │       └── TrioChainController.java          # 场景三：/test43/trio/chat（三件套 10→50→600）
    └── resources/
        └── application-test43.yaml               # profile 配置（场景一全文）
```

**场景一：语义缓存命中省钱——同题只花一次模型的钱**

- **业务现场**：智能客服每天上万条"怎么预约洗涤"式重复提问，答案高度收敛。
- **痛点**：每条都真调模型——峰值时段账单与延迟双爆，而答案明明九成相同。
- **落点**：语义缓存 Advisor 挂链（缓存段位）：**命中 → 短路零模型调用；未命中 → 放行并把新答案回填缓存**（§5.1 同步路径的最小可跑形态）。
- **设计要点**：demo 缓存用 `ConcurrentHashMap` 按"问题全文"精确匹配，并启动时预热一条固定问答——让"命中输出"有逐字可核对的确定性原文；生产按 §5.1 换 `VectorStore` 相似度检索（同义问法也能命中），命中率的健康判读见 §5.1 的两个阈值。

工程三件套全文。**① pom.xml**（与 §2.1 的依赖完全一致，照抄即用）：

```xml
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 http://maven.apache.org/xsd/maven-4.0.0.xsd">
    <modelVersion>4.0.0</modelVersion>

    <!-- Boot 4.1.0 parent：统一管所有 spring-boot-* 依赖与插件的版本 -->
    <parent>
        <groupId>org.springframework.boot</groupId>
        <artifactId>spring-boot-starter-parent</artifactId>
        <version>4.1.0</version>
        <relativePath/>
    </parent>

    <groupId>test</groupId>
    <artifactId>test43</artifactId>
    <version>1.0.0</version>

    <properties>
        <java.version>21</java.version>
        <!-- Spring AI 版本单独提属性：BOM 与依赖两处引用同一个值 -->
        <spring-ai.version>2.0.0</spring-ai.version>
        <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
    </properties>

    <dependencyManagement>
        <dependencies>
            <!-- Spring AI 全家桶版本对齐：所有 spring-ai-* 坐标不写版本号，由 BOM 统一管 -->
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
        <!-- WebFlux 栈：响应式容器（Netty），demo 的 REST 出口跑在这上面 -->
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-webflux</artifactId>
        </dependency>
        <!-- OpenAI 模块 starter：自动装配 OpenAiChatModel——DeepSeek 兼容端点也走它 -->
        <dependency>
            <groupId>org.springframework.ai</groupId>
            <artifactId>spring-ai-starter-model-openai</artifactId>
        </dependency>
        <!-- Lombok：按本仓全家桶习惯保留；本 demo 三个 Advisor 都是手写构造器，未用到，删除亦可编译 -->
        <dependency>
            <groupId>org.projectlombok</groupId>
            <artifactId>lombok</artifactId>
            <scope>provided</scope>
        </dependency>
    </dependencies>

    <build>
        <plugins>
            <!-- Boot Maven 插件：mvn spring-boot:run 与打可执行 jar 都靠它 -->
            <plugin>
                <groupId>org.springframework.boot</groupId>
                <artifactId>spring-boot-maven-plugin</artifactId>
            </plugin>
        </plugins>
    </build>
</project>
```

**② 启动类**（`src/main/java/test/test43/ApplicationTest43.java`）：

```java
// test/test43/ApplicationTest43.java —— 启动类：profile 与配置文件名逐字自洽
package test.test43;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 教程 05 夹 03 篇·企业级场景基础 demo
 * 场景一 语义缓存命中省钱 / 场景二 多模型路由 / 场景三 三件套 Order 段位组合
 */
@SpringBootApplication
public class ApplicationTest43 {
    public static void main(String[] args) {
        SpringApplication application = new SpringApplication(ApplicationTest43.class);
        application.setAdditionalProfiles("test43");   // 挂上 application-test43.yaml
        application.run(args);
    }
}
```

**③ application-test43.yaml**（`src/main/resources/application-test43.yaml`，全文照抄；exclude 清单 = 把与本 demo 无关的自动配置关掉——`OpenAiChatAutoConfiguration` **保留**，demo 本身用 ChatClient）：

```yaml
# application-test43.yaml — 端点三要素 + 应用名；profile 名与本文件名逐字自洽
server:
  port: 8081
spring:
  application:
    name: test43
  ai:
    openai:
      api-key: ${DEEPSEEK_API_KEY}        # 环境变量，不落明文（取不到值 Spring 启动即 fail-fast）
      base-url: https://api.deepseek.com  # DeepSeek 兼容端点：OpenAI 兼容协议，chat 相对段由 SDK 硬编码
      chat:
        model: deepseek-chat              # 默认模型——场景二"简单"路由的落点；复杂题被 per-request options 改写
  autoconfigure:
    exclude:                              # 关掉与本 demo 无关的自动配置；OpenAiChatAutoConfiguration 保留（demo 本身用 ChatClient）
      - org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceInitializationAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration
      - org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration
      - org.springframework.boot.data.redis.autoconfigure.DataRedisReactiveAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiEmbeddingAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiImageAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiAudioSpeechAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiAudioTranscriptionAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiModerationAutoConfiguration
```

语义缓存 Advisor 全文（`src/main/java/test/test43/advisor/SemanticCacheAdvisor.java`）：

```java
// test/test43/advisor/SemanticCacheAdvisor.java —— 语义缓存 Advisor（场景一/场景三共用）
package test.test43.advisor;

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
 * 语义缓存 Advisor——本篇 §5.1 的最小可跑形态（精确键版）。
 * 命中：短路返回缓存答案，chain.nextCall 不调——模型与内层 Advisor 全部跳过（§3.1 短路机制）；
 * 未命中：放行走完整链，回程把新答案回填缓存，下一次同题就命中。
 * 演示版缓存 = ConcurrentHashMap 按"问题全文"精确匹配；
 * 生产形态按 §5.1 换 VectorStore 相似度检索（同义问法也能命中）。
 */
public class SemanticCacheAdvisor implements CallAdvisor {

    // 缓存仓：问题全文 → 答案全文。ConcurrentHashMap：多个请求并发读写同一张表不会损坏
    private final Map<String, String> cache = new ConcurrentHashMap<>();

    public SemanticCacheAdvisor() {
        // 预热一条固定问答：让"命中输出"有逐字可核对的确定性原文（生产无此步，靠真实请求回填）
        cache.put("用一句话解释责任链模式",
                "（缓存答案）处理者串成一条链，请求沿链逐环传递，每环决定处理或传给下一环。");
    }

    @Override
    public ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain) {
        // 键 = 问题全文：getContents() 取 Prompt 全文文本，Demo 2 的 CacheStubAdvisor 同款访问器
        String question = request.prompt().getContents();
        String hit = cache.get(question);
        if (hit != null) {
            // 命中：短路——不调 chain.nextCall，模型零调用（账单里不会有这一次）
            System.out.println("[Cache|order=50] 命中，短路返回缓存答案（模型零调用）");
            ChatResponse stub = ChatResponse.builder()
                    .generations(List.of(new Generation(new AssistantMessage(hit))))
                    .build();
            return ChatClientResponse.builder()
                    .chatResponse(stub)
                    .context(request.context())   // 请求 context 原样带给调用方（两份 context 的讲究见 §4.2）
                    .build();
        }
        // 未命中：放行——真答案从下一环回来后回填缓存
        System.out.println("[Cache|order=50] 未命中，放行并准备回填");
        ChatClientResponse response = chain.nextCall(request);
        cache.put(question, response.chatResponse().getResult().getOutput().getText());
        return response;
    }

    @Override
    public String getName() {
        return "SemanticCache";
    }

    // order=50：缓存段位（§5.4 数值段表 50-100）——比审计(600)靠外，命中时整个剪掉内层
    @Override
    public int getOrder() {
        return 50;
    }
}
```

场景一 controller 全文（`src/main/java/test/test43/controller/CacheChatController.java`）：

```java
// test/test43/controller/CacheChatController.java —— 场景一：语义缓存命中省钱
package test.test43.controller;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import test.test43.advisor.SemanticCacheAdvisor;

/**
 * 场景一：语义缓存命中省钱——同题只花一次模型的钱。
 * 链上只挂语义缓存一个 Advisor：命中短路零模型调用，未命中放行调模型并回填。
 */
@RestController
@RequestMapping("/test43/cache")
public class CacheChatController {

    private final ChatClient client;

    public CacheChatController(ChatModel chatModel) {
        // ChatModel 由 starter 按 yaml 自动装配（DeepSeek 兼容端点）；Advisor 从 defaultAdvisors 挂上链
        this.client = ChatClient.builder(chatModel)
                .defaultAdvisors(new SemanticCacheAdvisor())
                .build();
    }

    // .call() 是阻塞调用：包 fromCallable 挪到弹性池执行——EventLoop 上不许阻塞
    // （铁律出处见 [教程 03-WebFlux与响应式编程/00-WebFlux从零入门 §7]；Advisor 内阻塞的陷阱见本篇 §7.2）
    @GetMapping("/chat")
    public Mono<String> chat(@RequestParam String q) {
        return Mono.fromCallable(() ->
                        client.prompt().user(q).call().content())
                .subscribeOn(Schedulers.boundedElastic());
    }
}
```

✅ **跑一下**：先起 `ApplicationTest43`（前提：终端里 `export DEEPSEEK_API_KEY=...`；控制台见 `Started ApplicationTest43` 即成功），按顺序打三条 curl：

```bash
# ① 预热题：必命中（缓存里启动时就预置了这条问答）
curl -sS -G http://localhost:8081/test43/cache/chat --data-urlencode 'q=用一句话解释责任链模式'
# ② 新问题：未命中，真实调一次模型
curl -sS -G http://localhost:8081/test43/cache/chat --data-urlencode 'q=用一句话解释语义缓存'
# ③ 同题再问：命中，答案与 ② 逐字相同
curl -sS -G http://localhost:8081/test43/cache/chat --data-urlencode 'q=用一句话解释语义缓存'
```

预期输出（混合验证口径——①③命中输出固定原文，②未命中真实调模型）。

① 返回（**固定原文**，逐字可核对）：

```text
（缓存答案）处理者串成一条链，请求沿链逐环传递，每环决定处理或传给下一环。
```

② 返回（模型自然语言内容每次生成不同，以实际返回为准；本次实跑取证示例）：

```text
语义缓存是一种通过存储并复用大语言模型对相似或相同请求的历史响应，从而降低计算成本、减少延迟的优化技术。
```

③ 返回：与 ② **逐字相同**——这就是"命中"的铁证（同一句话，模型零调用）。

同时应用控制台三行（逐字，与三次 curl 一一对应）：

```text
[Cache|order=50] 命中，短路返回缓存答案（模型零调用）
[Cache|order=50] 未命中，放行并准备回填
[Cache|order=50] 命中，短路返回缓存答案（模型零调用）
```

第一行与第三行同文不同源——①吃的是启动预置、③吃的是②的回填；两条命中路径的共同点：`chain.nextCall` 都没调，模型账单里查不到这次调用。**省的钱就长这样**。

**场景二：多模型路由——判定可以确定，换模型落在 ChatClient 层**

- **业务现场**：平台同时接常规对话模型（deepseek-chat，便宜快）与深度思考模型（deepseek-reasoner，慢但会分步推理）；简单题走便宜的，难题才配深度推理。
- **痛点**：把判据抄进每个业务方法就没法统一治理；而在 Advisor 里直接换模型——§5.3 已声明"机制留白"，链末端用哪个模型在请求发出时就定了。
- **落点**：§5.3 的生产正解——**判据（selectModel 逻辑照搬）留在组件里、换模型的动作落在 ChatClient 层**：`options()` 传 Builder 改 model（javap 实证签名 `<B extends ChatOptions.Builder<?>>`，传 Builder 本身不 `.build()`；model 是每请求生效的 body 字段），同一个 client 服务两种模型，不必建两个 Bean。
- **设计要点**：路由决策打印成控制台**确定性行**；两条路由各真实调一次，答案形态肉眼可辨——简单题一句话收工，复杂题分步展开。

场景二 controller 全文（`src/main/java/test/test43/controller/RouteChatController.java`；pom/启动类/yaml 复用场景一骨架，零改动）：

```java
// test/test43/controller/RouteChatController.java —— 场景二：多模型路由
package test.test43.controller;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * 场景二：多模型路由——§5.3 生产正解的落地形态。
 * 判据在组件里（selectModel，照搬 §5.3 的逻辑），换模型的落点在 ChatClient 层：
 * options() 收 Builder（javap 实证签名 <B extends ChatOptions.Builder<?>>），
 * model 是每请求生效的 body 字段——同一个 client 服务两种模型，不必建两个 Bean。
 */
@RestController
@RequestMapping("/test43/route")
public class RouteChatController {

    private final ChatClient client;

    public RouteChatController(ChatModel chatModel) {
        // 默认模型 deepseek-chat（yaml）；复杂题在每次请求里按需改写 model
        this.client = ChatClient.builder(chatModel).build();
    }

    @GetMapping("/chat")
    public Mono<String> chat(@RequestParam String q) {
        return Mono.fromCallable(() -> {
            // 阻塞调用链整体挪进弹性池（WebFlux 铁律：EventLoop 上不许阻塞）
            String model = selectModel(q);   // 先判定并打印路由决策（控制台确定性行）
            return client.prompt()
                    .user(q)
                    .options(OpenAiChatOptions.builder().model(model))   // per-request options：传 Builder 本身，不 .build()
                    .call()
                    .content();
        }).subscribeOn(Schedulers.boundedElastic());
    }

    // 路由判据（§5.3 selectModel 的演示版）：长问题或带推理信号词 → 深度思考模型，否则常规对话模型
    private String selectModel(String q) {
        boolean complex = q.length() > 200
                || q.contains("推理") || q.contains("证明") || q.contains("为什么");
        String model = complex ? "deepseek-reasoner" : "deepseek-chat";
        System.out.println("[Route] 判定:" + (complex ? "复杂" : "简单") + " → 路由到 " + model);
        return model;
    }
}
```

✅ **跑一下**（同一个工程不用重启）：

```bash
# ① 简单题：无推理信号词 → deepseek-chat
curl -sS -G http://localhost:8081/test43/route/chat --data-urlencode 'q=1 加 1 等于几？一句话回答'
# ② 复难题：带"推理"信号词 → deepseek-reasoner
curl -sS --max-time 120 -G http://localhost:8081/test43/route/chat --data-urlencode 'q=9.11 和 9.9 谁大？请逐步推理'
```

预期输出——应用控制台两行路由决策（**确定性**，逐字）：

```text
[Route] 判定:简单 → 路由到 deepseek-chat
[Route] 判定:复杂 → 路由到 deepseek-reasoner
```

两次返回（模型自然语言内容每次生成不同，以实际返回为准；本次实跑取证示例）。

① deepseek-chat——一句话收工：

```text
1 加 1 等于 2。
```

② deepseek-reasoner——分步展开、先比十分位再下结论（深度思考模型的形态特征，与 ① 的短平快肉眼可辨；下面为实跑输出节选，完整输出还带差值说明与结论重复段）：

```text
按普通数值比较：

1. 两个数的整数部分都是 9。
2. 比较十分位：
   - 9.11 的十分位是 1
   - 9.9 = 9.90，十分位是 9
3. 因为 9 > 1，所以 9.90 > 9.11。

因此：9.9 比 9.11 大。
```

决策行在控制台逐字可核对，答案归模型——**判定的确定性**与**生成的随机性**分属两件事，路由治理只管前者。把 ② 的问句换成不带信号词的"9.11 和 9.9 谁大？"再跑一遍：判定行变成"简单"，答案由 deepseek-chat 给（这道经典陷阱题它经常答错）——路由器不负责答案对错，只负责把题分给对的人。

**场景三：三件套 Order 段位组合——短路剪掉的是谁，一眼看清**

- **业务现场**：C 端助手高峰期三件事同时要：省钱（缓存）、护额度（限流）、留痕（审计）。
- **痛点**：三个 Advisor 挂一条链，谁先谁后？命中缓存之后审计还跑不跑？拍脑袋排 order 就是事故源。
- **落点**：§5.4 数值段表落位——**限流(10，安全段)最外、缓存(50，缓存段)居中、审计(600，后置段)最内**；两个短路口（超限/命中）各自剪掉谁，控制台逐行可见。
- **设计要点**：全链路控制台打点 + 命中输出固定原文，三连 curl 的控制台序列逐字可核对；"内容审计被剪是否合理"的裁决写在 Advisor 注释与下面第三条读法里。

场景三两个新 Advisor 全文。审计（`src/main/java/test/test43/advisor/AuditTrailAdvisor.java`）：

```java
// test/test43/advisor/AuditTrailAdvisor.java —— 审计打点 Advisor（场景三）
package test.test43.advisor;

import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;

/**
 * 审计打点 Advisor：去程登记请求、回程落审计留痕——Demo 1 的 AuditAdvisor 生产形态。
 * order=600 = §5.4 数值段表的"500+ 后置处理"段位（与 §6.1 的 StreamingAuditAdvisor 同段位）：
 * 它是最内层——回程第一个拿到"最终内容"，审计看到的就是用户真正收到的文本。
 * 代价：它排在缓存(50)的内层——缓存命中短路时它整个被剪掉，一条审计都不会留。
 * 对这个现象要分两种"审计"来裁决（本节下方第三条读法展开）：内容审计被剪是合理的——命中的
 * 缓存答案在首次生成时已审过，没有新模型输出就没有新内容可审；而"每个请求都必须留合规痕"的
 * 请求审计，要按 [教程 05-SpringAI核心机制/02-Advisor链与拦截器 §3.4] 误区二另立一个外层
 * Advisor（order ≤ 50 段位），不是把本类挪外。
 */
public class AuditTrailAdvisor implements CallAdvisor {

    @Override
    public ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain) {
        // 去程：轮到自己，登记"谁在何时问了什么"（真实场景这里落审计表/发审计事件）
        System.out.println("[Audit|order=600] 去程：请求登记审计");
        ChatClientResponse response = chain.nextCall(request);
        // 回程：下一环的返回值回到手里——答案落留痕（真实场景连同 trace_id/租户一起入库）
        System.out.println("[Audit|order=600] 回程：答案落审计留痕");
        return response;
    }

    @Override
    public String getName() {
        return "AuditTrail";
    }

    // order=600：最内层的后置处理段位（§5.4 数值段表 500+）——与缓存(50)、限流(10)构成场景三的外内层组合
    @Override
    public int getOrder() {
        return 600;
    }
}
```

限流（`src/main/java/test/test43/advisor/FixedWindowRateLimitAdvisor.java`）：

```java
// test/test43/advisor/FixedWindowRateLimitAdvisor.java —— 固定窗口限流 Advisor（场景三）
package test.test43.advisor;

import java.time.Duration;
import java.util.List;

import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;

/**
 * 固定窗口限流 Advisor——§5.2 限流形态的最小演示版。
 * 60 秒窗口最多放行 2 个请求；超限直接回固定文案短路，检索与模型的成本都省掉。
 * 演示版计数器 = 单机字段（顺序 curl 下行为确定，重启工程即重置）；生产按 §5.2 换
 * Redis+令牌桶，tryAcquire(userId, permits, window) 的语义与本类一致。
 */
public class FixedWindowRateLimitAdvisor implements CallAdvisor {

    private static final int LIMIT = 2;                 // 每窗口放行额度
    private static final long WINDOW_MS = Duration.ofSeconds(60).toMillis();

    private long windowStart = System.currentTimeMillis();
    private int allowed = 0;                            // 本窗口已放行数

    @Override
    public ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain) {
        long now = System.currentTimeMillis();
        if (now - windowStart > WINDOW_MS) {
            // 窗口滚动：超过 60 秒就开新窗口、额度重置（重启工程同样重置计数）
            windowStart = now;
            allowed = 0;
        }
        if (allowed >= LIMIT) {
            // 超限：短路——不调 chain.nextCall，模型零调用，返回固定文案兜住用户体验
            System.out.println("[RateLimit|order=10] 超限，短路返回固定文案（模型零调用）");
            return ChatClientResponse.builder()
                    .chatResponse(fixedResponse("请求过于频繁，请稍后再试"))
                    .context(request.context())
                    .build();
        }
        // 未超限：记一笔额度、放行
        allowed++;
        System.out.println("[RateLimit|order=10] 放行（本窗口已放 " + allowed + "/" + LIMIT + "）");
        return chain.nextCall(request);
    }

    // 限流错误响应的最小构造：单 Generation 包提示文本（与 §5.2 的 buildErrorResponse 同型）
    private ChatResponse fixedResponse(String message) {
        return ChatResponse.builder()
                .generations(List.of(new Generation(new AssistantMessage(message))))
                .build();
    }

    @Override
    public String getName() {
        return "FixedWindowRateLimit";
    }

    // order=10：安全段位（§5.4 数值段表 1-50）——全链最外层，最先决策"这个请求配不配花模型的钱"
    @Override
    public int getOrder() {
        return 10;
    }
}
```

场景三 controller 全文（`src/main/java/test/test43/controller/TrioChainController.java`）：

```java
// test/test43/controller/TrioChainController.java —— 场景三：三件套 Order 段位组合
package test.test43.controller;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import test.test43.advisor.AuditTrailAdvisor;
import test.test43.advisor.FixedWindowRateLimitAdvisor;
import test.test43.advisor.SemanticCacheAdvisor;

/**
 * 场景三：限流(10) → 缓存(50) → 审计(600) 三件套的外内层执行序。
 * order 越小越靠外层先执行：限流最外（先算"配不配花钱"），缓存其次（能省则省），审计最内（贴着模型看最终内容）。
 */
@RestController
@RequestMapping("/test43/trio")
public class TrioChainController {

    private final ChatClient client;

    public TrioChainController(ChatModel chatModel) {
        this.client = ChatClient.builder(chatModel)
                .defaultAdvisors(
                        new FixedWindowRateLimitAdvisor(),   // order=10 最外层：安全/限流段位
                        new SemanticCacheAdvisor(),          // order=50 中间层：缓存段位（可能短路）
                        new AuditTrailAdvisor())             // order=600 最内层：贴模型的后置段位
                .build();
    }

    @GetMapping("/chat")
    public Mono<String> chat(@RequestParam String q) {
        return Mono.fromCallable(() ->
                        client.prompt().user(q).call().content())
                .subscribeOn(Schedulers.boundedElastic());
    }
}
```

✅ **跑一下**（重启一次工程，重置限流计数与缓存——固定窗口 60 秒 2 个额度）：

```bash
# ① 预热题：限流放行 → 缓存命中短路
curl -sS -G http://localhost:8081/test43/trio/chat --data-urlencode 'q=用一句话解释责任链模式'
# ② 新问题：限流放行 → 缓存未命中 → 全链走通（真实调一次模型）
curl -sS -G http://localhost:8081/test43/trio/chat --data-urlencode 'q=用一句话解释洋葱模型'
# ③ 再问任何题：窗口额度(2)用完 → 限流超限短路
curl -sS -G http://localhost:8081/test43/trio/chat --data-urlencode 'q=随便再问一句'
```

预期输出——三次返回：

① （**固定原文**，命中预置答案）：

```text
（缓存答案）处理者串成一条链，请求沿链逐环传递，每环决定处理或传给下一环。
```

② （模型自然语言内容每次生成不同，以实际返回为准；本次实跑取证示例）：

```text
洋葱模型是指系统的核心被一层层可替换的外围包裹，每层只与相邻层交互，改动外层不影响内层。
```

③ （**固定原文**——限流文案不走模型）：

```text
请求过于频繁，请稍后再试
```

应用控制台逐字序列（七行，前三行对应 ①，中间四行对应 ②，最后一行对应 ③）：

```text
[RateLimit|order=10] 放行（本窗口已放 1/2）
[Cache|order=50] 命中，短路返回缓存答案（模型零调用）
[RateLimit|order=10] 放行（本窗口已放 2/2）
[Cache|order=50] 未命中，放行并准备回填
[Audit|order=600] 去程：请求登记审计
[Audit|order=600] 回程：答案落审计留痕
[RateLimit|order=10] 超限，短路返回固定文案（模型零调用）
```

从这七行读出三件事：

1. **回程的静默**：② 的四行里 Audit 回程紧跟 Audit 去程——Cache 与 RateLimit 的回程不打点所以"看不见"，真实顺序仍是 `10去 → 50去 → 600去 → 模型 → 600回 → 50回（回填）→ 10回`，§5.4 的洋葱序没有变，打点密度 ≠ 执行密度。
2. **命中剪掉了谁**：① 里没有 Audit 行——缓存(50)短路时，排在它**内层**的审计(600)一拍不跑（§3.1 短路机制 + Demo 2 同款现象）。这不是 bug：命中的答案在首次生成时已审过，没有新模型输出就没有新内容可审——**内容审计被缓存短路剪掉，恰好是它段位语义的一部分**。
3. **合规审计另立门户**：若监管要求"每个请求必须留痕"（含命中请求），按 [教程 05-SpringAI核心机制/02-Advisor链与拦截器 §3.4] 误区二另写一个 order ≤ 50 的请求审计 Advisor 挂最外层——短路发生在它内层，它先于一切执行。别把内容审计(600)挪外去兼职合规：它"贴着模型看最终内容"的站位就废了。

❓ **一问自查**：① 场景一的 ③ 为什么能与 ② 逐字相同而不再花一次模型的钱？（② 未命中时回程把答案回填进缓存 Map，③ 同题命中取的就是回填值——§5.1 的"未命中回填"路径。）② 场景二为什么不在 Advisor 里改 model？（§5.3 机制留白——链末端用哪个模型在请求发出时已定；生产正解 = 判据留在组件、换模型落在 ChatClient 层 per-request options。）③ 场景三的 ① 里 Audit 一行都没打，什么诉求下"审计必跑"才成立？（内容审计被缓存短路剪掉是合理的；请求级合规审计要放 order ≤ 50 的最外段位——短路发生在它内层，它先于一切执行——02 篇 §3.4 误区二。）

## 10. 总结

Advisor 是 Spring AI 最强大的扩展机制，掌握它等于掌握了 Agent 的横切关注点：

1. **责任链模式**——`chain.nextCall()` 是核心，不调用就短路。
2. **Order 决定顺序**——安全 > 缓存 > 路由 > 增强 > 日志。
3. **context Map 是通信管道**——Advisor 间通过 `context` 传递数据。
4. **同步与流式需要分别实现**——`adviseCall` 和 `adviseStream` 逻辑不同。
5. **`BaseAdvisor` 是真实接口（不是抽象类）**——`before(ChatClientRequest, AdvisorChain)`/`after(ChatClientResponse, AdvisorChain)` 双参；流式下 `before` 在 `getScheduler()`（默认 boundedElastic）执行一次、`after` 只在带 `finishReason` 的末端 chunk 执行一次，异常被包装为 `IllegalStateException("Stream processing failed", cause)`（权威口径见 [教程 23-SpringAI2-API基准/00-Advisor与ChatMemory]）。
6. **生产级 Advisor 必须考虑**——短路、错误处理、流式聚合、上下文清理。

### 合上书自测

1. `BaseAdvisor` 在 2.0.0 中是抽象类还是接口？它的 `before`/`after` 各有几个参数、参数类型是什么？
2. `Advisor` 接口继承自 Spring Framework 的哪个接口？不写 `getOrder()` 时 Advisor 的 order 值从哪来？
3. `CallAdvisorChain` 除 `nextCall` 外还有哪两个方法？`copy(CallAdvisor)` 的用途是什么？
4. `ChatClientRequest` 是普通类还是 record？想"基于旧请求改 Prompt 得到新请求"，`mutate()` 与 `copy()` 各返回什么、各适合什么场景？
5. 真实的责任链实现类叫什么？它内部的 call/stream 队列用什么数据结构、为什么同一个响应规格消费第二次会抛异常？（§3.3）
6. 请求 `context()` 与响应 `context()` 的底层类型和修改语义差在哪？在 `after()` 里 `response.context().put(...)` 能把数据回传给请求链吗？（§4.2）
7. 继承 `BaseAdvisor` 的流式 Advisor，`after()` 对一个 100 帧的流会执行几次？判定依据是什么？异常经过它时类型会变吗？（§6.1）
8. 两个 Advisor 的 `getOrder()` 相同，执行顺序真的"不确定"吗？工程上仍然要求显式 Order 的理由是什么？（§7.3）

### 本篇补全与待裁说明

本篇按「demo 代码零省略」规则整改：§2-§4 的三个 demo 为本次新增（全部 API 经本地 jar javap 实证，配置键前缀 `spring.ai.openai`/`spring.ai.openai.chat` 实证自 `OpenAiChatProperties`——2.0 起配置键扁平化，旧 `spring.ai.openai.chat.options.*` 层级已整体弃用）；§4.3/§5/§6/§8 各示例代码块补齐 import 与未定义成员的最小形态（原代码行逐字保留）。**遗留待裁两处**（技术层按原文保留）：① §4.1 末尾示意代码块 `implements CallAdvisor` 却覆写单参 `before()`——真实接口无此方法，照抄编译不过（已加概念代码声明）；② §5.1 `List<CacheEntry> similar = vectorStore.similaritySearch(...)` 与真实返回类型 `List<Document>` 不匹配（已在块后给出照抄须知）。

下一篇进入 [04-Agent状态管理]——Advisor 之上，会话状态与跨请求上下文怎么管（测试 Advisor 的正确姿势在 [教程 17-测试策略/00-单元测试]，与 TestObservationRegistry 观测测试见 [教程 13-Observation可观测/10-观测测试与跨服务传播：TestObservationRegistry与trace透传]）。
