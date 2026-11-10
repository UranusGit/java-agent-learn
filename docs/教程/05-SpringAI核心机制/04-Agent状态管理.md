# Agent 状态管理
> **定位**：讲透 Agent 为什么需要状态管理（把上一轮的产出变成下一轮的输入）、Agent 状态机（运行时怎么在"思考/执行工具/回复"之间迁移）、会话生命周期（创建→活跃→挂起→过期→归档）、上下文管理（Token 预算与压缩）与 Spring AI 基于 ChatMemory + Advisor + CONVERSATION_ID 的完整状态管理实现。读完这篇，你能设计出健壮的多轮 Agent 会话系统。
>
> **怎么读这篇**：全篇沿一条动手主线走——五个 demo 层层加深（**亲历失忆 → 挂上记忆 → 多用户并发 → 对话变长压缩 → 长任务检查点**），每个 demo 先动手做、看到现象，再把现象背后的知识讲透。五个 demo 共用同一个工程（§2.1 从空目录建起来），一路增量演化。没有环境跟跑也没关系：每个 demo 的"预期现象"都给了可对照的要点，读现象、学知识同样成立。
>
> **读者画像**：已经掌握记忆系统和工具调用，需要理解 Agent 运行时状态流转的开发者。
>
> **前置阅读**：[04-记忆与会话管理](../00-Agent基础与核心/04-记忆与会话管理.md)。
>
> **API 真实性基准**：本篇所有 API 以本地 2.0.0 jar javap 实证为准——`ChatMemory.get` 单参、官方记忆仓库仅 `InMemoryChatMemoryRepository` 已实证（JDBC starter 为 BOM 构件名，jar 未下载）；`Advisor` 接口继承 Spring 的 `Ordered`，`getName()`/`getOrder()` 必须都实现。全量签名见 [教程 23-SpringAI2-API基准/00-Advisor与ChatMemory]。


## 1. 学这篇之前：状态是什么、状态机长什么样

一个没有状态管理的 Agent，就像一个失忆的服务员——每上一道菜都忘了之前上过什么。但 Agent 的状态远不止"记忆"这么简单。这一节先把"状态"和"状态机"两个词说清（都锚定在下文的 demo 上），§2 起动手。

### 1.1 无状态 Agent 的问题

同一个会话的两轮对话，无状态与有状态 Agent 的命运。先看无状态——第二轮的「退款」成了谜：

```mermaid
sequenceDiagram
    autonumber
    participant U as 用户
    participant A as Agent（无状态）
    participant S as 状态存储

    U->>A: 帮我查一下 ORD-001
    A->>S: （没有记忆可依）查询订单
    A-->>U: 订单已发货
    U->>A: 那帮我退款
    Note over A: 不知道「退款」指的是 ORD-001
    A-->>U: 请问哪个订单？❌
```

再看有状态——上一轮的查询结果被写进了状态，第二轮直接续上：

```mermaid
sequenceDiagram
    autonumber
    participant U as 用户
    participant A as Agent（有状态）
    participant S as 状态存储

    U->>A: 帮我查一下 ORD-001
    A->>S: 写入：已知订单 ORD-001（已发货）
    A-->>U: 订单已发货
    U->>A: 那帮我退款
    A->>S: 读取：退款指的就是 ORD-001
    A-->>U: 为 ORD-001 发起退款流程 ✅
```

两图对照即"状态"的全部价值：第一轮的产出（ORD-001、已发货）成为第二轮的输入——没有这个衔接，每一轮都是陌生人对话。Demo 1 会把这个❌现场亲手跑出来，Demo 2 再把它变成✅。

### 1.2 Agent 状态的三个层次

Agent 的状态不仅仅是"对话历史"。完整的 Agent 状态包含三个层次：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    subgraph 状态层次["Agent 状态的三个层次"]
        L1["会话状态（Session）<br/>会话 ID、用户身份、会话开始时间"]
        L2["对话状态（Conversation）<br/>消息历史、当前话题、工具调用记录"]
        L3["任务状态（Task）<br/>当前执行步骤、中间结果、待办事项"]
    end

    style 状态层次 fill:#e3f2fd
```

这张图讲的是：三个层次由外到内一层管一类事——**会话层**管"这是谁的对话"（身份与标识），**对话层**管"说过什么"（消息历史），**任务层**管"事情做到哪了"（执行进度）。它们生命周期不同、承载组件不同，一张表对齐：

| 状态层次 | 内容 | 生命周期 | Spring AI 实现 |
|---------|------|---------|---------------|
| **会话状态** | 会话 ID、用户 ID、租户 ID | 从会话开始到结束 | `CONVERSATION_ID` 参数 |
| **对话状态** | 消息历史、工具调用记录 | 滑动窗口内的消息 | `ChatMemory` |
| **任务状态** | 当前步骤、中间变量、待办 | 单次任务执行期间 | Advisor 上下文 / 外部存储 |

对照着记 demo 里是谁：会话状态 = §4.2 拼出的 `conversationId` 键；对话状态 = §3.2 的 `ChatMemory` 窗口；任务状态 = §6 的任务表与检查点。


### 1.3 状态机：Agent 运行的骨架

Agent 的运行本质上是一个状态机（状态机 = 一个主体只有有限的几种"状态"，在明确的事件下从一个状态迁到另一个状态——像红绿灯只在红黄绿之间切换）。每次用户输入会触发状态迁移，Agent 根据当前状态决定如何响应。

#### 核心状态定义

```mermaid
stateDiagram-v2
    [*] --> 空闲

    空闲 --> 思考 : 用户发送消息
    
    思考 --> 执行工具 : LLM 决定调用工具
    思考 --> 回复 : LLM 直接回答
    
    执行工具 --> 等待结果 : 工具异步执行
    等待结果 --> 思考 : 工具返回结果<br/>（进入下一轮推理）
    
    执行工具 --> 思考 : 工具同步返回
    
    回复 --> 空闲 : 回复完成
    回复 --> 思考 : 用户追问
    
    空闲 --> [*] : 会话结束

    note right of 思考
        LLM 推理阶段
        消耗 Token，可能耗时较长
    end note

    note right of 执行工具
        Java 代码执行阶段
        可能调用外部 API
        可能产生副作用
    end note

    note right of 等待结果
        异步等待阶段
        Agent 可能在此阶段
        被中断或超时
    end note
```

这张图讲的是：一次用户输入点燃的迁移链——空闲起火，思考是枢纽（既可能直接回复、也可能调工具），工具结果回到思考形成内环，回复落回空闲。五个状态的职责、触发与退出条件，一张表认全：

#### 每个状态的详细职责

| 状态 | 职责 | 触发条件 | 退出条件 |
|------|------|---------|---------|
| **空闲** | 等待用户输入 | 会话初始化 / 回复完成 | 用户发送消息 |
| **思考** | LLM 推理，决定下一步行动 | 用户输入 / 工具结果返回 | LLM 返回回复或工具调用 |
| **执行工具** | 执行 LLM 决定调用的工具方法 | LLM 返回工具调用请求 | 工具执行完成或失败 |
| **等待结果** | 等待异步工具执行完成 | 工具需要异步处理 | 工具返回结果 |
| **回复** | 生成最终回复并发送给用户 | LLM 返回文本回复 | 回复发送完成 |

#### 状态转换中的数据流

把状态迁移落到数据上——一次"查询订单再退款"的完整请求里，每个状态进出时什么数据在哪两个组件之间流动：

```mermaid
sequenceDiagram
    participant U as 用户
    participant S as 状态管理器
    participant M as ChatMemory
    participant L as LLM（DeepSeek）
    participant T as 工具

    U->>S: "帮我查 ORD-001 然后退款"
    Note over S: 状态：空闲 → 思考

    S->>M: 检索会话历史
    M-->>S: [之前的消息]
    
    S->>L: Prompt + 历史 + 工具定义
    Note over S: 状态：思考

    L-->>S: 工具调用：queryOrder("ORD-001")
    Note over S: 状态：思考 → 执行工具

    S->>T: queryOrder("ORD-001")
    Note over S: 状态：执行工具 → 等待结果
    T-->>S: 订单详情（已发货，金额 299）
    Note over S: 状态：等待结果 → 思考

    S->>M: 存储工具调用记录
    S->>L: 工具结果 + 历史
    L-->>S: 工具调用：createRefund("ORD-001", 299)
    Note over S: 状态：思考 → 执行工具

    S->>T: createRefund("ORD-001", 299)
    T-->>S: 退款已创建，工单 RF-2024-001
    Note over S: 状态：执行工具 → 思考

    S->>L: 工具结果 + 历史
    L-->>S: "已为 ORD-001 创建退款，工单号 RF-2024-001"
    Note over S: 状态：思考 → 回复

    S->>M: 存储用户消息和 AI 回复
    S-->>U: "已为 ORD-001 创建退款，工单号 RF-2024-001"
    Note over S: 状态：回复 → 空闲
```

读图要点：图中的"状态管理器"在 Spring AI 里**没有对应类**——它是 ChatClient + Advisor 链 + ToolCallingManager 的组合在概念上的投影（检索历史、存储记录这两步正是 §3.2 记忆 Advisor 干的活）。看懂迁移顺序即可，别去找叫这个名字的 Bean。

### 1.4 本篇的 demo 旅程：五个 demo 层层加深

知识跟着动手走。全篇五个 demo，共用同一个工程（§2.1 从空目录建起来），每个只做一件事，做完顺手收下它背后的知识：

| Demo | 做什么 | 你会看到什么 | 带出的知识 |
|------|--------|-------------|-----------|
| **Demo 1（§2）** | 空目录建工程，两轮独立调用把订单信息说给 Agent | 第二轮模型反问"哪个订单"——失忆现场 | 工程起步包、调用的独立性、状态三层次 |
| **Demo 2（§3）** | 挂上 ChatMemory + 记忆 Advisor + CONVERSATION_ID，创建/恢复/过期会话 | 同一会话两轮续上；过期会话被归档清理 | 三要素装配、ChatMemory 签名面、会话生命周期 |
| **Demo 3（§4）** | 多用户并发：会话隔离、越权校验、Advisor 上下文与 Reactor Context | 两个用户互不串台；越权恢复被 403 拦下 | conversationId 隔离、上下文的两套传递机制 |
| **Demo 4（§5）** | 连发 16 轮把窗口挤爆，配 Token 预算与压缩 Advisor | 超阈值后历史被"摘要 + 最近 5 条"替换 | 上下文组成、Token 预算、压缩策略 |
| **Demo 5（§6）** | 长任务挂检查点，任务快照注入 System Prompt | 断点从第 N 步续跑；任务表与记忆分工 | 检查点、任务状态模型、双通道记忆 |

Demo 5 之后是"推向生产"：§7 并发与集群的三个一致性坑（竞态/定时器重复/多实例记忆），§8 企业级应用场景（行业速查表 + 三个可照抄 demo），§9 收官总结与自测。


## 2. Demo 1：第一次对话——亲历"失忆"

Demo 1 的目标小到不能再小：把一个客服 Agent 跑起来，然后**亲眼看着它"失忆"**——第一轮告诉它订单号，第二轮让它退款，看它的反应。不挂记忆、不配 Advisor——先把"没有状态管理"的痛感亲手跑出来，后面四个 demo 都在治这个病。

### 2.1 从零建工程：空目录到可启动

**假设你手里就是一个空目录**。整个工程一共三个文件，先看全景，再逐个给全文——一行不省，照抄即用：

```text
agent-state-demo/
├── pom.xml                                          # 工程清单：依赖与版本全在这
└── src/main/
    ├── java/com/example/agentstate/
    │   └── AgentStateDemoApplication.java           # 启动类：Spring Boot 应用的入口
    └── resources/
        └── application.yml                          # 配置文件：模型三要素（密钥/端点/模型名）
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
    <artifactId>agent-state-demo</artifactId>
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
        <!-- WebFlux 栈：§3 起的 REST 端点与流式响应都跑在响应式容器上（本体系主栈，非 MVC） -->
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-webflux</artifactId>
        </dependency>
        <!-- OpenAI 模型 starter：自动装配 ChatModel 与 ChatClient.Builder；
             接 DeepSeek 等兼容端点不用换依赖，application.yml 里 base-url 改指向即可 -->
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

**② 启动类全文**（`src/main/java/com/example/agentstate/AgentStateDemoApplication.java`）：

```java
package com.example.agentstate;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class AgentStateDemoApplication {

    public static void main(String[] args) {
        SpringApplication.run(AgentStateDemoApplication.class, args);
    }
}
```

**③ application.yml 全文**（`src/main/resources/application.yml`——模型三要素：密钥、端点、模型名）：

```yaml
# application.yml — 模型三要素：密钥、端点、模型名
spring:
  application:
    name: agent-state-demo               # 应用名：日志与运维标识
  ai:
    openai:
      api-key: ${DEEPSEEK_API_KEY}         # 密钥走环境变量，禁止硬编码；未设置时启动即报占位符解析错误（fail-fast）
      base-url: https://api.deepseek.com   # DeepSeek 的 OpenAI 兼容端点：SDK 在其后拼接 chat/completions
      chat:
        model: deepseek-chat               # 2.0.0 的键是 chat.model（1.x 的 chat.options.model 中缀已废弃——层级写错键会无声失效）
```

到这里工程已经能启动。starter 自动装配出 `ChatClient.Builder` Bean——Demo 1 直接用它。跑一下找找感觉（此刻还没有任何业务逻辑，启动完成即算过关）：

```bash
export DEEPSEEK_API_KEY=你的密钥    # 密钥从环境变量注入，不进代码
mvn spring-boot:run                 # 看到 Started AgentStateDemoApplication 即工程就绪
```

> 看不到 Started？① 先查密钥：`echo $DEEPSEEK_API_KEY` 为空说明环境变量没生效——占位符解析失败会在启动日志里直接报错；② 再查端口：默认 8080 被占用时换 `server.port` 配置项。

### 2.2 跑两轮对话：第二轮不认识 ORD-001

工程就绪，现在写 Demo 1 的主角：一个**不挂任何 Advisor** 的裸客户端，连发两轮对话。文件（`src/main/java/com/example/agentstate/NoMemoryRunner.java`）：

```java
package com.example.agentstate;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.boot.CommandLineRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

// Spring AI 2.0.0 — Demo 1：两轮互不相识的调用（无会话号、无记忆 Advisor）
@Configuration
public class NoMemoryRunner {

    @Bean
    CommandLineRunner forgetfulChat(ChatClient.Builder builder) {
        // 裸客户端：不挂任何 Advisor——Demo 1 就要这个"失忆"效果
        ChatClient chatClient = builder.build();
        return args -> {
            // 第一轮：把订单信息告诉 Agent
            String first = chatClient.prompt()
                    .user("我的订单号是 ORD-001，它已经发货了。请记住这个订单号。")
                    .call()
                    .content();
            System.out.println("第一轮回复：" + first);

            // 第二轮：重新发起一次调用——对上一轮发生的一切一无所知
            String second = chatClient.prompt()
                    .user("帮我给刚才那个订单退款")
                    .call()
                    .content();
            System.out.println("第二轮回复：" + second);
        };
    }
}
```

重启应用（`CommandLineRunner` 在启动完成后自动执行），控制台的**预期现象**：

```text
第一轮回复：好的，已为您记录订单号 ORD-001，该订单目前已发货。如还有其他需要，请随时告诉我。
第二轮回复：请问您要为哪个订单办理退款？麻烦提供一下订单号，我来帮您处理。❌
```

措辞每次可能不同，**判定要点只有一条**：第二轮不知道 ORD-001 是什么——模型在反问。刚才 §1.1 时序图里的❌，在你自己的控制台上复现了。

### 2.3 现象背后的知识：状态去哪了

两次调用之间没有发生任何"传递"，这就是失忆的全部原因。拆开说：

- **每次 `prompt()` 都是一张空白考卷**：本轮发给模型的信息 = §1.3 数据流图里的"Prompt + 历史 + 工具定义"——但 Demo 1 里没有历史这一项，只有你 `.user(...)` 写的这一行。
- **没有任何组件搬运上一轮的产出**：对照 §1.2 三层次表逐层看——会话状态：连 `CONVERSATION_ID` 都没传，框架无从寻址；对话状态：没有 `ChatMemory`，没人存消息；任务状态：无从谈起。
- **模型侧没有隐藏记忆**：DeepSeek 的 chat 接口本身是无状态的——"上下文"全靠每次请求把历史带上，带多少模型就知道多少。

一句话：**失忆不是模型的病，是调用方没把上一轮的产出搬进下一轮**。Demo 2 就装这个搬运工。

#### 合上书自查

无状态调用里，"状态"丢在哪一步？（答：两次 `prompt()` 之间——上下文里只有本轮 user 输入，没有会话号、没有历史组件，上一轮产出自然进不来。错在哪一层，回 §1.2 的表对号。）


## 3. Demo 2：挂上记忆——CONVERSATION_ID 让两轮续上

### 3.1 场景：同一个会话，第二轮接得住

Demo 1 的痛点明确：没人搬运历史。Demo 2 把 Spring AI 的"搬运工三件套"装上——**ChatMemory（存历史的仓库）+ MessageChatMemoryAdvisor（每次调用自动取/存历史的 Advisor）+ CONVERSATION_ID（按会话寻址的键）**，让 Demo 1 的第二轮问话得到完全不同的答案。

动手前先清场：把 Demo 1 的 `NoMemoryRunner` 整类删掉（或注释掉 `@Bean` 方法）——否则每次启动它都会先跑一遍失忆对话，污染你的控制台。从这步起，demo 都走 REST 端点验证。

### 3.2 三要素装配：一张图 + 两个 Bean

Spring AI 2.0 没有提供显式的"状态机"抽象，但通过 `ChatMemory` + `Advisor` + `CONVERSATION_ID` 三者的组合，构成了完整的状态管理体系。三者怎么咬合，一张图看全：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    subgraph SpringAI状态管理["Spring AI 状态管理三要素"]
        CID["CONVERSATION_ID<br/>会话唯一标识<br/>驱动状态隔离"]
        MEM["ChatMemory<br/>对话状态存储<br/>消息历史管理"]
        ADV["Advisor<br/>状态流转控制<br/>前置/后置处理"]
    end

    CID --> MEM
    MEM --> ADV
    ADV --> CID

    style SpringAI状态管理 fill:#e3f2fd
```

这张图讲的是三者的循环咬合：**CONVERSATION_ID 是钥匙**——凭它才能在 ChatMemory 里定位"这一份"历史；**ChatMemory 是仓库**——按会话号分格存消息；**Advisor 是搬运工**——调用前按钥匙取历史拼进 Prompt，调用后把新消息存回仓库。CONVERSATION_ID 像外卖订单号：没有它，仓库里一堆历史不知道哪份是你的。

装配就是两个 Bean（`src/main/java/com/example/agentstate/AgentStateConfig.java` 全文）：

```java
package com.example.agentstate;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.MessageChatMemoryAdvisor;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.InMemoryChatMemoryRepository;
import org.springframework.ai.chat.memory.MessageWindowChatMemory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class AgentStateConfig {

    // Spring AI 2.0.0 — 完整的 Agent 状态管理配置
    // 官方仓库仅 InMemory（javap 实证，org.springframework.ai.chat.memory.InMemoryChatMemoryRepository，
    // 直接 new 构造即可，不必依赖 Bean 注入）；JDBC 持久化对应 starter 为 `spring-ai-starter-model-chat-memory-repository-jdbc`（BOM 实证构件名，jar 未下载、未实证）
    // 提供（本地未实证其仓库类坐标，勿写死 import，引入 starter 后按导出类型注入，见教程 23-SpringAI2-API基准/00-Advisor与ChatMemory）
    @Bean
    ChatMemory chatMemory() {
        return MessageWindowChatMemory.builder()
                .chatMemoryRepository(new InMemoryChatMemoryRepository())
                .maxMessages(20)  // 短期记忆：最近 20 条消息
                .build();
    }

    @Bean
    ChatClient agentClient(
            ChatClient.Builder builder,
            ChatMemory chatMemory
    ) {
        return builder
                .defaultSystem("你是企业级智能客服助手，回答专业、简洁、准确。")
                .defaultAdvisors(
                        // Memory Advisor：自动管理对话历史
                        MessageChatMemoryAdvisor.builder(chatMemory).build()
                )
                .build();
    }
}
```

读这个配置的两个关键点：① **记忆 Advisor 显式挂在 `defaultAdvisors`**——它不会自动上链，忘了挂 = Demo 1 的失忆照旧；② `maxMessages(20)` 是滑动窗口——超出就挤掉最老的消息（§5 专门处理"对话变长"的后果）。从此工程里的 ChatClient Bean 叫 `agentClient`——后面所有端点都注入它。

### 3.3 会话创建：用户画像注入 System Message

仓库和搬运工就位，现在建"会话"这个容器。真实的客服系统在会话开始时要做两件事：发一个会话号、把用户画像塞进 System Message——这两件事都发生在 `/session/create`。先给两个支撑类型（业务自建的最小形态，demo 用内存承载）。

**支撑类型一：用户画像服务**（`src/main/java/com/example/agentstate/UserProfileService.java` 全文）：

```java
package com.example.agentstate;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.stereotype.Service;

// Spring AI 2.0.0 demo — 用户画像服务（业务自建最小形态：内存两笔卡；真实工程接用户库）
@Service
public class UserProfileService {

    // 载荷 record 嵌套进唯一生产者类体（demo 最小形态；跨包共享时才拆独立文件）
    public record UserProfile(String name, String level, String preferences) {}

    private final Map<String, UserProfile> profiles = new ConcurrentHashMap<>(Map.of(
            "1001", new UserProfile("小白", "金牌会员", "偏好简洁直接的回答")));

    // 未登记用户给兜底画像，避免 System Prompt 拼出 null
    public UserProfile getProfile(String userId) {
        return profiles.getOrDefault(userId,
                new UserProfile("未登记用户", "普通会员", "暂无偏好记录"));
    }
}
```

**支撑类型二：会话生命周期状态枚举**（`src/main/java/com/example/agentstate/SessionStatus.java` 全文）——会话"活着还是已归档"的最小状态集：

```java
package com.example.agentstate;

// 会话生命周期状态（demo 最小形态：只用到 ACTIVE 与 ARCHIVED 两档；
// 挂起/过期等中间档的完整模型见 §3.7 生命周期全貌）
public enum SessionStatus {
    ACTIVE, ARCHIVED
}
```

**支撑类型三：会话登记表**（`src/main/java/com/example/agentstate/SessionStore.java` 全文）——回答三个问题：这个会话是谁的？它还活跃吗？它的状态是什么？（§3.5 过期清理与 §4.2 越权校验都查它）：

```java
package com.example.agentstate;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.stereotype.Component;

// Spring AI 2.0.0 demo — 会话登记表（业务自建最小形态：内存表；真实工程换数据库表）
@Component
public class SessionStore {

    // 会话元数据：归属人 + 最后活跃时间 + 生命周期状态（真实工程应在每次对话时刷新 lastActiveAt，demo 从简）
    public record SessionMeta(String userId, Instant lastActiveAt, SessionStatus status) {}

    private final Map<String, SessionMeta> sessions = new ConcurrentHashMap<>();

    // 会话创建时登记归属（本节的创建端点落到这里）
    public void register(String conversationId, String userId) {
        sessions.put(conversationId, new SessionMeta(userId, Instant.now(), SessionStatus.ACTIVE));
    }

    // 首次访问登记：putIfAbsent 保证"谁先带来这个键，归属就归谁"，已有归属不被覆盖
    public void registerIfAbsent(String conversationId, String userId) {
        sessions.putIfAbsent(conversationId, new SessionMeta(userId, Instant.now(), SessionStatus.ACTIVE));
    }

    // 找出空闲超过 maxIdle 的活跃会话（§3.5 过期清理用）
    public List<String> findExpired(Duration maxIdle) {
        Instant deadline = Instant.now().minus(maxIdle);
        List<String> expired = new ArrayList<>();
        sessions.forEach((id, meta) -> {
            // 只清 ACTIVE：已归档的会话不再重复命中（多实例重复执行的治理见 §7.2）
            if (meta.status() == SessionStatus.ACTIVE && meta.lastActiveAt().isBefore(deadline)) {
                expired.add(id);
            }
        });
        return expired;
    }

    // 归档后写回状态，下一轮扫描不再命中
    public void updateStatus(String conversationId, SessionStatus status) {
        sessions.computeIfPresent(conversationId,
                (id, meta) -> new SessionMeta(meta.userId(), meta.lastActiveAt(), status));
    }

    // 归属校验：conversationId 是否属于该用户（§4.2 越权校验用）
    public boolean isOwnedBy(String conversationId, String userId) {
        SessionMeta meta = sessions.get(conversationId);
        return meta != null && meta.userId().equals(userId);
    }
}
```

支撑类型齐了，主角登场（`src/main/java/com/example/agentstate/SessionController.java` 全文——原方法体逐字保留，构造器注入、会话登记与两个载荷 record 为补全的最小形态）：

```java
package com.example.agentstate;

import java.util.List;
import java.util.UUID;

import com.example.agentstate.UserProfileService.UserProfile;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

// Spring AI 2.0.0 — 会话初始化（§3.4 的恢复端点也在此类，见下节）
@RestController
public class SessionController {

    private final ChatClient chatClient;
    private final ChatMemory chatMemory;
    private final UserProfileService profileService;
    private final SessionStore sessionStore;

    // 构造器注入（学习态基线：不用 @Autowired 字段注入；参数名 agentClient 对应 §3.2 的 Bean 名）
    public SessionController(ChatClient agentClient,
                             ChatMemory chatMemory,
                             UserProfileService profileService,
                             SessionStore sessionStore) {
        this.chatClient = agentClient;
        this.chatMemory = chatMemory;
        this.profileService = profileService;
        this.sessionStore = sessionStore;
    }

    // Spring AI 2.0.0 — 会话初始化
    @PostMapping("/session/create")
    public SessionInfo createSession(@RequestBody CreateSessionRequest request) {
        String conversationId = UUID.randomUUID().toString();

        // 加载用户 Profile 作为长期记忆
        UserProfile profile = profileService.getProfile(request.userId());

        // 将关键信息注入 System Message
        String systemPrompt = """
                你是企业客服助手。当前用户信息：
                - 姓名：%s
                - 等级：%s
                - 偏好：%s
                """.formatted(
                profile.name(),
                profile.level(),
                profile.preferences()
        );

        // 初始化会话的 System Message（add 接收 List<Message>）
        chatMemory.add(conversationId, List.of(new SystemMessage(systemPrompt)));

        // 登记会话归属与活跃时间：过期清理（§3.5）与越权校验（§4.2）都查这张表
        sessionStore.register(conversationId, request.userId());

        return new SessionInfo(conversationId, "会话已创建");
    }

    // 载荷 record 嵌套进唯一生产者类体（demo 最小形态）
    public record SessionInfo(String conversationId, String message) {}
    public record CreateSessionRequest(String userId) {}
}
```

三个值得驻足的点：① **会话号是 UUID**——不只是唯一性：不可预测的 ID 天然防遍历（配套纪律见 §4.2）；② **画像进的是 System Message 而不是每次调用现查**——它属于"长期记忆"，一次注入全程可见（§3.7 生命周期图里的"加载用户 Profile"就是这一步）；③ `chatMemory.add` 一次只注入了 System Message——对话历史是记忆 Advisor 在后续调用中自动追加的，创建端点不用管。

上面代码用到的 `ChatMemory` 门面全量签名（javap 实证）。这张表回答：**会话状态的三对读写操作各收什么参数、返回什么**：

| 成员 | 签名（2.0.0 实证） | 说明 |
|------|-------------------|------|
| `add`（单条） | `default void add(String conversationId, Message message)` | 便捷重载，逐条追加 |
| `add`（批量） | `void add(String conversationId, List<Message> messages)` | 会话创建用它一次注入 System Message（§3.3） |
| `get` | `List<Message> get(String conversationId)` | **单参**——只传会话号；返回当前窗口内的消息（窗口大小由 `MessageWindowChatMemory.maxMessages` 决定，默认 20） |
| `clear` | `void clear(String conversationId)` | 清空会话（§3.5 过期清理用） |
| 常量 | `String CONVERSATION_ID` | Advisor 参数键，会话号的标准传入通道 |

窗口门面 `MessageWindowChatMemory` 的 Builder 只有三个方法（`chatMemoryRepository(ChatMemoryRepository)` / `maxMessages(int)` / `build()`），全量签名与窗口行为详见 [教程 05-SpringAI核心机制/05-ChatMemory持久化与工业级记忆存储 §2.4/§2.6]。

### 3.4 会话恢复：老用户回来接着聊

会话建好了，接下来是每天都会发生的场景：用户离开又回来，换了一次连接、甚至换了一台设备——只要还会话号，历史就能接上。往 `SessionController` 里加恢复端点（方法体原样，即"带会话号发一轮消息"）：

```java
// Spring AI 2.0.0 — 会话恢复
@PostMapping("/session/{conversationId}/resume")
public String resumeSession(
        @PathVariable String conversationId,
        @RequestBody String userMessage
) {
    return chatClient.prompt()
            .user(userMessage)
            .advisors(a -> a.param(ChatMemory.CONVERSATION_ID, conversationId))
            .call()
            .content();
    // MessageChatMemoryAdvisor 自动从存储中加载历史消息
}
```

代码里真正干活的只有一行 `.advisors(a -> a.param(...))`：把会话号塞进本次请求的 Advisor 上下文——记忆 Advisor 从那里读到钥匙，去仓库取历史。这个 lambda 的类型是 `Consumer<ChatClient.AdvisorSpec>`。这张表回答：**lambda 里能调什么、参数写进去之后去哪了**（javap 实证；四个方法全部返回 `AdvisorSpec` 自身、可链式）：

| 方法 | 签名 | 说明 |
|------|------|------|
| `param` | `AdvisorSpec param(String key, Object value)` | 逐个写入本次请求的 Advisor 上下文 |
| `params` | `AdvisorSpec params(Map<String, Object> params)` | 批量写入 |
| `advisors` | `AdvisorSpec advisors(Advisor... advisors)` | 在本次请求上嵌套补充 Advisor |
| `advisors` | `AdvisorSpec advisors(List<Advisor> advisors)` | 同上，List 形态 |

参数的去向：写入的键值对进入 `ChatClientRequest.context()`，链上 Advisor 用 `request.context().get(key)` 读回。`CONVERSATION_ID` 是记忆 Advisor 的**必传键**——不给会话号，记忆注入无从寻址。Advisor 挂载层级与执行机制本体见 [教程 05-SpringAI核心机制/02-Advisor链与拦截器 §2]。

> 本节恢复端点暂未做"这个会话是不是你的"校验——`conversationId` 直接来自 URL 路径，谁拿到键谁能读。这不是遗漏，是 §4.2 专门要治的问题，那里会给出整方法替换版。

### 3.5 会话过期与清理

会话不能只生不灭：用户走丢了、窗口里的历史成了无人认领的数据。清理前要做两件有价值的事——**把关键信息提取进长期记忆、把完整历史归档**（审计/回放用），然后才清空。先给两个清理协作类的最小形态（println 承载演示出口，真实工程接长期记忆表/归档存储）。

**支撑类型四**（`src/main/java/com/example/agentstate/MemoryExtractionService.java` 全文）：

```java
package com.example.agentstate;

import java.util.List;

import org.springframework.ai.chat.messages.Message;
import org.springframework.stereotype.Service;

// Spring AI 2.0.0 demo — 长期记忆提取（最小形态：println 承载；真实工程接长期记忆表/向量库）
@Service
public class MemoryExtractionService {

    public void extractAndStore(String conversationId, List<Message> history) {
        // 演示出口：真实工程在这里把关键事实并入长期记忆（语义抽取可再走一次 LLM）
        System.out.println("[记忆提取] 会话 " + conversationId + " 共 " + history.size()
                + " 条消息，关键信息已并入长期记忆");
    }
}
```

**支撑类型五**（`src/main/java/com/example/agentstate/SessionArchiveService.java` 全文）：

```java
package com.example.agentstate;

import java.util.List;

import org.springframework.ai.chat.messages.Message;
import org.springframework.stereotype.Service;

// Spring AI 2.0.0 demo — 会话归档（最小形态：println 承载；真实工程写归档存储，审计/回放用）
@Service
public class SessionArchiveService {

    public void archive(String conversationId, List<Message> history) {
        // 演示出口：真实工程在这里序列化完整历史并落归档存储
        System.out.println("[归档] 会话 " + conversationId + " 完整历史 " + history.size()
                + " 条已写入归档存储");
    }
}
```

清理本体（`src/main/java/com/example/agentstate/SessionHousekeepingService.java` 全文——`expireIdleSessions` 方法体逐字保留）：

```java
package com.example.agentstate;

import java.time.Duration;
import java.util.List;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.messages.Message;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

// Spring AI 2.0.0 — 会话过期清理服务
@Component
@EnableScheduling   // demo 就近开启调度；工程惯例放在专门的配置类上
public class SessionHousekeepingService {

    private final ChatMemory chatMemory;
    private final SessionStore sessionStore;
    private final MemoryExtractionService memoryExtractionService;
    private final SessionArchiveService sessionArchiveService;

    public SessionHousekeepingService(ChatMemory chatMemory,
                                      SessionStore sessionStore,
                                      MemoryExtractionService memoryExtractionService,
                                      SessionArchiveService sessionArchiveService) {
        this.chatMemory = chatMemory;
        this.sessionStore = sessionStore;
        this.memoryExtractionService = memoryExtractionService;
        this.sessionArchiveService = sessionArchiveService;
    }

    // Spring AI 2.0.0 — 会话过期处理
    @Scheduled(fixedRate = 300_000) // 每 5 分钟检查一次
    public void expireIdleSessions() {
        List<String> expiredSessions = sessionStore.findExpired(Duration.ofMinutes(30));

        for (String conversationId : expiredSessions) {
            // 1. 将关键信息提取到长期记忆
            List<Message> history = chatMemory.get(conversationId);   // Spring AI 2.0.0：单参数；窗口大小由 MessageWindowChatMemory.maxMessages 决定
            memoryExtractionService.extractAndStore(conversationId, history);

            // 2. 归档完整对话历史
            sessionArchiveService.archive(conversationId, history);

            // 3. 清理内存中的会话数据
            chatMemory.clear(conversationId);

            // 4. 标记会话状态为已归档
            sessionStore.updateStatus(conversationId, SessionStatus.ARCHIVED);
        }
    }
}
```

清理顺序不能乱：**先提取、再归档、才清空**——顺序反了历史就没了，提取和归档拿到的都是空窗口。归档为什么放 `chatMemory.clear` 之前最后落状态标记？因为 `updateStatus` 改完状态，下一轮扫描就不再命中它（`findExpired` 只挑 `ACTIVE`）。

> ⚠️ **多实例必读**：`@Scheduled` 在每个实例上都会跑——部署 3 个实例，同批过期会话会被归档/清理 3 次。锁方案与取舍见 §7.2（分布式锁 / ShedLock / 单调度器）。

### 3.6 验证：curl 走一遍 创建 → 两轮对话

端点就绪，现在亲手把 Demo 1 的❌改成✅。启动应用（`mvn spring-boot:run`），问它两个问题：创建会话能不能拿到号？同一会话的第二轮认不认识第一轮的订单号？

**① 创建会话**（拿回 conversationId）：

```bash
curl -s -X POST http://localhost:8080/session/create \
  -H "Content-Type: application/json" \
  -d '{"userId":"1001"}'
```

预期输出（会话号每次不同，形如）：

```text
{"conversationId":"3f2a9e0c-5d1b-4a77-9c2e-8b6f0a1d2e3f","message":"会话已创建"}
```

**② 第一轮：把订单信息告诉 Agent**（URL 里的会话号换成①拿到的）：

```bash
curl -s -X POST http://localhost:8080/session/3f2a9e0c-5d1b-4a77-9c2e-8b6f0a1d2e3f/resume \
  -H "Content-Type: text/plain;charset=UTF-8" \
  -d "我的订单号是 ORD-001，它已经发货了。请记住这个订单号。"
```

预期输出（形如）：

```text
好的，已为您记录：订单 ORD-001 目前状态为已发货。如需其他帮助请随时告诉我。
```

**③ 第二轮：直接说"刚才那个订单"**：

```bash
curl -s -X POST http://localhost:8080/session/3f2a9e0c-5d1b-4a77-9c2e-8b6f0a1d2e3f/resume \
  -H "Content-Type: text/plain;charset=UTF-8" \
  -d "帮我给刚才那个订单退款"
```

预期输出（形如）——和 Demo 1 反向提问的差别，就是记忆三件套的差别：

```text
已为您的订单 ORD-001 发起退款流程。✅ 第二轮认识 ORD-001 了
```

一行失败排查：若第二轮仍在反问订单号——先核对②③是不是用了**同一个** conversationId（记忆按会话号寻址，号不同 = 两个陌生人会话）；再确认 `NoMemoryRunner` 已删（裸客户端没挂记忆 Advisor）。

### 3.7 会话生命周期全貌

Demo 2 你已经亲手走过"创建 → 活跃 → 恢复"三站，也写过了"过期清理"的定时器。把全生命周期摊开成一张图，给走过的路定位，也给没走到的站（挂起/归档）立路标：

```mermaid
stateDiagram-v2
    [*] --> 创建 : 用户发起对话

    创建 --> 活跃 : 初始化完成<br/>分配会话 ID<br/>加载用户 Profile

    活跃 --> 活跃 : 多轮对话<br/>（思考→工具→回复循环）

    活跃 --> 挂起 : 用户离开<br/>（未关闭会话）
    挂起 --> 活跃 : 用户回来<br/>（超时窗口内）
    挂起 --> 过期 : 超过 TTL<br/>（如 30 分钟）

    活跃 --> 结束 : 用户主动关闭<br/>或任务完成
    过期 --> 结束 : 清理资源

    结束 --> 归档 : 存储到长期存储<br/>（审计/回放用）
    归档 --> [*]

    note right of 创建
        初始化操作：
        - 生成 conversationId
        - 加载用户偏好
        - 设置 System Message
    end note

    note right of 归档
        归档操作：
        - 序列化会话历史
        - 提取关键信息到长期记忆
        - 清理内存中的临时状态
    end note
```

这张图讲的是：**会话的一生只有一条主线（创建→活跃→结束→归档），两条支线（挂起后回来 vs 超时过期）**。对照 demo 落座："创建"分支的三个初始化动作正是 §3.3 `createSession` 干的三件事；"挂起→活跃"是 §3.4 恢复端点接住的老用户；"过期→结束→归档"是 §3.5 定时器按 T=30 分钟执行的清理链。demo 没实现的"用户主动关闭"在生产里对应显式的 `chatMemory.clear` + 状态标记——同一个清理函数，不同的触发者。

#### 合上书自查

`ChatMemory.get` 收几个参数、为什么不用传消息类型？（答：单参 `conversationId`——记忆按会话寻址，窗口里装什么由 `MessageWindowChatMemory` 决定；签名正本在 §3.3 的表。）


## 4. Demo 3：多用户同时聊——隔离与上下文流动

### 4.1 场景：两个用户、一个 Agent

Demo 2 是"一个用户聊得欢"。真实系统一上线就是**多个用户同时聊**：小白在问订单，小红在问发票，同一秒钟两个请求打进来。这一站回答三个递进的问题：① 各自的历史怎么做到互不串台（隔离）；② 有人拿着别人的会话号来读怎么办（越权）；③ 请求里那些"不是对话内容"的元数据（用户 ID、租户、traceId）怎么流过整条响应式链（上下文传递）。

### 4.2 多用户隔离：conversationId 是门牌不是钥匙

隔离的实现薄到意外：**不引入任何新组件**——同一个 `agentClient`、同一个 `ChatMemory`，只是给每个请求带上不同的 `CONVERSATION_ID`。新建控制器（`src/main/java/com/example/agentstate/AgentController.java` 全文；`chatWithSession` 的方法体逐字保留，归属校验与首次登记两行为并入的 demo 胶水）：

```java
package com.example.agentstate;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import reactor.core.publisher.Flux;

@RestController
public class AgentController {

    private final ChatClient chatClient;
    private final SessionStore sessionStore;

    // 参数名 agentClient 对应 §3.2 的 Bean 名（工程里有多个 ChatClient Bean 时按名注入）
    public AgentController(ChatClient agentClient, SessionStore sessionStore) {
        this.chatClient = agentClient;
        this.sessionStore = sessionStore;
    }

    // Spring AI 2.0.0 — 多用户并发，每个用户独立会话状态
    @PostMapping("/agent/chat")
    public Flux<String> chat(
            @RequestHeader("X-User-Id") String userId,
            @RequestParam String message
    ) {
        // 用 userId 作为 conversationId，确保每个用户的会话独立
        String conversationId = "user-" + userId;

        return chatClient.prompt()
                .user(message)
                .advisors(a -> a.param(ChatMemory.CONVERSATION_ID, conversationId))
                .stream()
                .content();
    }

    // Spring AI 2.0.0 — 同一用户多个独立会话
    @PostMapping("/agent/chat/{sessionId}")
    public Flux<String> chatWithSession(
            @RequestHeader("X-User-Id") String userId,
            @PathVariable String sessionId,
            @RequestParam String message
    ) {
        // userId + sessionId 组合，支持同一用户的多会话
        String conversationId = "user-" + userId + "-session-" + sessionId;

        // 首次访问登记归属（demo 胶水：谁先带来这个 sessionId，归属就归谁；真实工程由创建接口登记）
        sessionStore.registerIfAbsent(conversationId, userId);

        // 校验 1（推荐）：会话表登记归属，每次访问比对
        if (!sessionStore.isOwnedBy(conversationId, userId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "会话不存在或无权访问");
        }

        // 校验 2（纵深防御）：即使会话表被绕过，拆出的会话键也必须落在当前用户命名空间内
        // （前缀构造天然把 userId 编进键里——注意拼接顺序必须让 userId 参与最终键，不能是纯 sessionId）

        return chatClient.prompt()
                .user(message)
                .advisors(a -> a.param(ChatMemory.CONVERSATION_ID, conversationId))
                .stream()
                .content();
    }
}
```

三个用户同时聊，各自的历史在仓库里长什么样：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    subgraph 并发会话["多用户并发会话隔离"]
        UA["用户 A<br/>conversationId: user-A"] 
        UB["用户 B<br/>conversationId: user-B"]
        UC["用户 C<br/>conversationId: user-C"]
    end

    UA --> MA["ChatMemory[user-A]<br/>[消息历史 A...]"]
    UB --> MB["ChatMemory[user-B]<br/>[消息历史 B...]"]
    UC --> MC["ChatMemory[user-C]<br/>[消息历史 C...]"]

    MA --> LLM["LLM 推理"]
    MB --> LLM
    MC --> LLM

    Note["三个会话完全隔离<br/>历史消息互不可见<br/>共享同一个 ChatClient 实例"]

    style 并发会话 fill:#e3f2fd
```

这张图讲的是：隔离的粒度是**会话号**，不是客户端、不是线程——三个会话在同一个 ChatMemory 仓库的不同"格子"里（仓库内部按 conversationId 分格），共享同一个 ChatClient 实例照样互不可见。Demo 2 单用户时你没感知它，多用户时它就是全部。

**conversationId 越权校验（必做，不是可选项）**。`chatWithSession` 接受客户端传来的任意 `sessionId`——如果只拼接不校验，用户 A 把 sessionId 换成 `user-B-session-x` 就能读到用户 B 的会话历史（ChatMemory 的读完全由 conversationId 决定）。**conversationId 是寻址键，不是凭证**。必须在拼出 conversationId 后、调用 ChatClient 前做归属校验：

> 上面的校验代码已并入 `chatWithSession`（校验 1 查会话表 + 校验 2 前缀纵深防御）。两句诚实的边界注：
> ① 校验 1 的攻击场景要搭在"X-User-Id 可伪造"上才成立——demo 里这个 header 没有鉴权，攻击者把自己标成 B 就能拼出 B 的键。真实工程 userId 必须来自**鉴权上下文**（token/session），归属校验是它后面的第二道闸。
> ② 本工程真正"裸键直读"的接口是 §3.4 的 `resume`——conversationId 直接来自 URL 路径，谁拿到键谁就能读。给它补上同款校验（整方法替换，新增行已标注）：

```java
// Spring AI 2.0.0 — 会话恢复（§3.4 版本的整方法替换：并入归属校验）
// import 区补三行：RequestHeader / HttpStatus / ResponseStatusException
@PostMapping("/session/{conversationId}/resume")
public String resumeSession(
        @PathVariable String conversationId,
        @RequestHeader("X-User-Id") String userId,   // ★ 本步新增：归属校验要知道调用者是谁（真实工程从鉴权上下文取，demo 用 header 承载）
        @RequestBody String userMessage
) {
    // ★ 本步新增：conversationId 是寻址键不是凭证——恢复前先验归属
    if (!sessionStore.isOwnedBy(conversationId, userId)) {
        throw new ResponseStatusException(HttpStatus.FORBIDDEN, "会话不存在或无权访问");
    }

    return chatClient.prompt()
            .user(userMessage)
            .advisors(a -> a.param(ChatMemory.CONVERSATION_ID, conversationId))
            .call()
            .content();
    // MessageChatMemoryAdvisor 自动从存储中加载历史消息
}
```

立即验证——好人和坏人各来一次（会话号用 §3.6① 创建并归小白 `1001` 所有的那个）：

```bash
# 主人自己恢复自己的会话 → 正常回复
curl -s -X POST http://localhost:8080/session/3f2a9e0c-5d1b-4a77-9c2e-8b6f0a1d2e3f/resume \
  -H "X-User-Id: 1001" \
  -H "Content-Type: text/plain;charset=UTF-8" \
  -d "我上一轮说了什么订单号？"

# 别人拿同一个会话号来读 → 403
curl -s -X POST http://localhost:8080/session/3f2a9e0c-5d1b-4a77-9c2e-8b6f0a1d2e3f/resume \
  -H "X-User-Id: 2002" \
  -H "Content-Type: text/plain;charset=UTF-8" \
  -d "这个用户聊了什么？"
```

预期输出——看到 `200` + 历史内容 = 校验放行主人；看到 `403` + `{"status":403,"error":"Forbidden",...}` = 越权被拦下：

```text
主人：好的，您上一轮提到的订单号是 ORD-001。✅
他人：{"timestamp":"...","path":"/session/3f2a9e0c-.../resume","status":403,"error":"Forbidden","message":"会话不存在或无权访问","requestId":"..."} ❌ 越权被拦
```

配套纪律：会话列表接口只返回本人会话（列表页不泄露他人 conversationId）；会话 ID 用不可预测值（UUID）而非自增（防遍历）；越权访问记审计事件。多租户体系下的完整隔离（租户/用户/会话三级）见 [教程 11-企业级架构主干/07-多租户隔离与资源治理]。

### 4.3 Advisor 之间的状态传递

隔离解决"各聊各的"，但 Agent 在执行过程中还可能需要**在 Advisor 之间传递中间状态**。Spring AI 的 Advisor 上下文（`ChatClientRequest` 上的 advisor context）随调用链流动，前置 Advisor 写入、后置 Advisor 可读：

```java
// 文件：src/main/java/com/example/agentstate/TaskStateAdvisor.java（原类逐字保留；
// getOrder() 为本次补全——Advisor 继承 Ordered，缺它编译不过）
package com.example.agentstate;

import java.util.Map;

import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.stereotype.Component;

// Spring AI 2.0.0 — 自定义 Advisor 用于状态传递（正确签名，单一出口）
@Component
public class TaskStateAdvisor implements CallAdvisor {

    public static final String CURRENT_TASK = "currentTask";
    public static final String TASK_STEP = "taskStep";

    @Override
    public ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain) {
        // 前置处理：从 Advisor 上下文读取任务状态（context 值是 Object，取值后判空转型）
        Map<String, Object> ctx = request.context();
        String task = (String) ctx.get(CURRENT_TASK);
        Integer step = ctx.get(TASK_STEP) instanceof Number n ? n.intValue() : null;

        // 有任务状态才注入 context 键；没有就原样放行——两个分支都只走一个 return
        // 真实姿势：request.mutate().context(key, value).build()（无 builder().from()/contextEntry()）
        ChatClientRequest effective = (task == null)
                ? request
                : request.mutate()
                        .context("task_brief",
                                "当前任务：" + task + "，执行步骤：" + (step != null ? step : 0))
                        .build();

        return chain.nextCall(effective);
    }

    // Advisor 继承 Ordered——getOrder() 必须实现：段位值越小越先执行；
    // 返回 0 即排在记忆 Advisor（段位 DEFAULT_CHAT_MEMORY_PRECEDENCE_ORDER，近乎最小、最先跑）之后
    @Override
    public int getOrder() { return 0; }

    @Override
    public String getName() {
        return "TaskStateAdvisor";
    }
}
```

调用方写入上下文、注入位置消费——一次调用内"带状态进链"：

```java
// 写入侧：业务代码把任务状态放进本次请求的 Advisor 上下文
chatClient.prompt()
        .user(userMessage)
        .advisors(a -> a
                .param(ChatMemory.CONVERSATION_ID, conversationId)
                .param(TaskStateAdvisor.CURRENT_TASK, taskDescription)   // 自定义参数随链流动
                .param(TaskStateAdvisor.TASK_STEP, currentStep))
        .call()
        .content();
```

> 注意与 §5.4 压缩 Advisor 的差别：TaskStateAdvisor 只做**注入**（读上下文、改造请求），不做"后置回写上下文"——响应侧改写需要操作 `ChatClientResponse`，2.0 里响应由链返回、不可就地 mutate，跨调用持久化任务状态应走 §6 的任务存储，而不是塞回上下文。

### 4.4 WebFlux 落地：请求元数据经 Reactor Context 传给 Advisor

流式链路（`stream()`）上，§4.3 的"调用前 `.advisors(param)` 写入"依然可用；但还有一类上下文**不是每次调用手动传的**——`userId`、`tenantId`、traceId 这类**请求作用域元数据**，它们应该在 Controller 入口出现一次、自动流经整条响应式链。WebFlux 铁律：**禁止用 ThreadLocal/MDC 承载**（事件循环线程会被多个请求共享，切线程即丢，且污染他人请求）；正确载体是 **Reactor Context**——随订阅传播、与链路绑定。先把审计用的最小出口建好（`src/main/java/com/example/agentstate/RequestAudit.java` 全文）：

```java
package com.example.agentstate;

import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.stereotype.Component;

// Spring AI 2.0.0 demo — 审计出口最小形态：println 承载（真实工程换结构化审计日志/审计存储）
@Component
public class RequestAudit {

    public void write(String userId, ChatClientResponse resp) {
        // 演示出口：每帧打一行——真实工程按帧聚合或只记首尾帧，避免日志风暴
        System.out.println("[audit] userId=" + userId + " 帧类型=" + resp.getClass().getSimpleName());
    }
}
```

① 消费侧：自定义 StreamAdvisor 从 Reactor Context 取值（而不是 ThreadLocal）。文件（`src/main/java/com/example/agentstate/UserContextStreamAdvisor.java` 全文——原类逐字保留，构造器注入 audit 与 `getOrder()` 为补全的最小形态）：

```java
package com.example.agentstate;

import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisor;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisorChain;

import reactor.core.publisher.Flux;

// Spring AI 2.0.0 — 消费侧：从 Reactor Context 取请求元数据
// 挂链方式：本次请求 .advisors(...) 嵌套传入（见下方 chat 方法）——Advisor Bean 不会自动上链
public class UserContextStreamAdvisor implements StreamAdvisor {

    private final RequestAudit audit;   // 审计出口（最小形态见上）

    public UserContextStreamAdvisor(RequestAudit audit) {
        this.audit = audit;
    }

    @Override
    public Flux<ChatClientResponse> adviseStream(ChatClientRequest request,
                                                 StreamAdvisorChain chain) {
        return chain.nextStream(request)
                // deferContextual：拿到的是"订阅时"的 Context，链上任何位置写入都可见
                .transformDeferredContextual((flux, ctx) ->
                        flux.doOnNext(resp -> audit.write(
                                ctx.getOrDefault("userId", "anonymous"),  // ← 这里取 userId
                                resp)));
    }

    // Advisor 继承 Ordered——getOrder() 必须实现（本次补全）：0 = 排在记忆 Advisor 之后
    @Override
    public int getOrder() { return 0; }

    @Override
    public String getName() { return "UserContextStreamAdvisor"; }
}
```

② 写入侧：`AgentController` 的 `chat` 方法整方法替换——两处新增（audit 字段/构造参数与挂链一行、`contextWrite` 一行）：

```java
// Spring AI 2.0.0 — 请求元数据写入 Reactor Context（§4.2 版 chat 的整方法替换；类字段/构造器补 audit 一项）
// ① Controller 入口：把请求元数据写入 Context（contextWrite 自下而上传播）
@PostMapping("/agent/chat")
public Flux<String> chat(@RequestHeader("X-User-Id") String userId,
                         @RequestParam String message) {
    String conversationId = "user-" + userId;

    return chatClient.prompt()
            .user(message)
            .advisors(a -> a
                    .param(ChatMemory.CONVERSATION_ID, conversationId)
                    // ★ 本步新增：审计 Advisor 本次请求挂上链——Advisor Bean 不会自动上链，须显式挂
                    .advisors(new UserContextStreamAdvisor(audit)))
            .stream()
            .content()
            // ★ 本步新增：自下而上，让上游（包括 Advisor 链）都能读到这个上下文
            .contextWrite(ctx -> ctx.put("userId", userId));
}
```

跑起来看现象：`curl -N` 打流式端点（`-N` 禁缓冲，逐帧看 SSE），控制台与审计输出各出现一种东西：

```bash
curl -N -X POST "http://localhost:8080/agent/chat?message=帮我看看有什么可以帮忙的" \
  -H "X-User-Id: 1001"
```

预期现象：响应逐帧吐出（SSE `data:` 行）；同一时刻应用控制台每帧一行 `[audit] userId=1001 帧类型=ChatClientResponse`——**userId 不是从 ThreadLocal 读的，也不是 Advisor 里重新查的，是订阅时随 Reactor Context 流过来的**。把 header 换成 `X-User-Id: 2002` 再打一次，审计行跟着变成 `userId=2002`——元数据与请求一一对应，谁也污染不了谁。

三条纪律（WebFlux 上下文传递铁律的落地）：① `contextWrite` 只影响**上游**（订阅方向），所以写在链的最末端才能被整条链读到；② 取值用 `deferContextual`/`transformDeferredContextual`，不能在组装期读 Context（那时还没订阅）；③ `call()` 同步调用链没有 Reactor Context 可用，请求元数据走 `.advisors(param)` 显式传——两套机制按调用模式选，别在同步路径上硬套 Context。完整原理见 [教程 03-WebFlux与响应式编程/01-Reactor核心]。

#### 合上书自查

conversationId 是凭证吗？调用前必须做什么？（答：不是——它是寻址键，谁拿到键谁能读；所以恢复接口每次访问前都要做归属校验，§4.2 的 403 就是这道闸在工作。）


## 5. Demo 4：对话变长之后——Token 预算与上下文压缩

### 5.1 场景：第 16 轮，窗口告急

Demo 2 的记忆窗口是 `maxMessages(20)`：用户聊到第 10 轮出头，窗口就满了。这时每轮调用发给模型的 instructions（发给模型的全部消息）逼近上限——继续硬塞，旧消息被窗口挤掉、Token 成本一路上涨。这一站回答两个问题：一次 LLM 调用的上下文到底由什么组成、预算怎么分；窗口真超了怎么办——直接丢老消息会丢关键信息，聪明的做法是**压缩成摘要**。

### 5.2 上下文的组成

Agent 的上下文（Context）是每次 LLM 调用时实际发送的全部信息。上下文管理决定了 Agent 的推理质量和 Token 成本。先把一份上下文摊开看：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    subgraph 上下文["每次 LLM 调用的上下文"]
        SM["System Message<br/>Agent 人格 + 用户 Profile"]
        HM["历史消息<br/>（滑动窗口内的消息）"]
        CM["当前消息<br/>用户的最新输入"]
        TR["工具调用记录<br/>（当前轮次的）"]
        ER["额外上下文<br/>（RAG 检索结果等）"]
    end

    SM --> TOKEN["Token 预算<br/>（模型上下文窗口）"]
    HM --> TOKEN
    CM --> TOKEN
    TR --> TOKEN
    ER --> TOKEN

    style 上下文 fill:#e3f2fd
    style TOKEN fill:#ffcdd2
```

这张图讲的是：五个来源汇进同一个"窗口预算池"——System 与 Profile（§3.3 注入的）、历史（记忆 Advisor 装的）、当前输入（你写的）、工具记录、RAG 证据，全都从同一个窗口额度里扣。**窗口是共享的硬约束**，所以预算要分配着花：

### 5.3 Token 预算分配

模型的上下文窗口是有限的（DeepSeek 通常 64K-128K Token）。必须合理分配 Token 预算。Spring AI 没有内置的预算组件——预算 Advisor 自研（⚠ 修正注保留原文：TokenBudgetAdvisor 不是 Spring AI 内置组件，见教程 23-SpringAI2-API基准/00-Advisor与ChatMemory）。

**配置形态**（示意——`@Bean` 方法逐字保留；并回工程时不要新建第二个 ChatClient Bean，把两个 Advisor 内容并回 §3.2 `agentClient` 的 `defaultAdvisors`，TokenBudgetAdvisor 单独成文件）：

```java
// 文件（示意）：src/main/java/com/example/agentstate/BudgetConfig.java
package com.example.agentstate;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.MessageChatMemoryAdvisor;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

// ⚠ 修正: TokenBudgetAdvisor 不是 Spring AI 内置组件（教程 23-SpringAI2-API基准/00-Advisor与ChatMemory）——
// 上下文预算需自研实现 CallAdvisor/StreamAdvisor（在 adviseCall 里按 Token 预算压缩 prompt 消息）
@Configuration
public class BudgetConfig {

    @Bean
    ChatClient chatClient(ChatClient.Builder builder, ChatMemory chatMemory) {
        return builder
                .defaultAdvisors(
                        // 记忆 Advisor：管理历史消息
                        MessageChatMemoryAdvisor.builder(chatMemory)
                                .build(),
                        // 自研 Token 预算 Advisor（示意，见下）
                        new TokenBudgetAdvisor(4096)   // 限制历史消息最多 4096 Token
                )
                .build();
    }
}
```

**预算 Advisor 本体**（`src/main/java/com/example/agentstate/TokenBudgetAdvisor.java` 全文——原类逐字保留，`getOrder()` 为本次补全）：

```java
package com.example.agentstate;

import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;

// 自研 Token 预算 Advisor（真实实现要点: 在 adviseCall 中调用 chain 前，
// 按 tokenBudget 裁剪/压缩 request.prompt().getInstructions()，见教程 23-SpringAI2-API基准）
class TokenBudgetAdvisor implements CallAdvisor {
    private final int tokenBudget;
    TokenBudgetAdvisor(int budget) { this.tokenBudget = budget; }
    @Override
    public ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain) {
        // trimMessagesToBudget(request, tokenBudget);   // 实现见教程 11-企业级架构主干/00-管控分离架构 §上下文压缩
        return chain.nextCall(request);
    }
    // Advisor 继承 Ordered——getOrder() 必须实现（缺它会编译不过，不是抽象类可以不写）
    @Override
    public int getOrder() { return 0; }
    @Override
    public String getName() { return "TokenBudgetAdvisor"; }
}
```

**分段占比参考**（以 128K 窗口为基数，64K 窗口等比收紧；上例 4096 只是历史预算的示意值）：

| 分段 | 建议占比 | 128K 下约 |
|------|---------|----------|
| System Prompt | ~5% | 6K |
| 工具 Schema | ~5% | 6K |
| RAG 证据 | ~20% | 26K |
| 历史消息 | ~20% | 26K |
| 输出预留 | ~15% | 19K |
| 任务输入与余量 | ~35% | 45K |

回收判据：**历史预算调大后 P99 延迟与成本同步抬升，就回收到「证据优先」**——预算向 RAG 证据倾斜、历史压缩为摘要，而不是放任历史挤占窗口。

### 5.4 上下文压缩：用一次 LLM 调用换窗口空间

当对话过长时，直接丢弃旧消息会丢失重要信息。更智能的策略是**压缩摘要**——压缩动作在时间线上是这样发生的：

```mermaid
sequenceDiagram
    autonumber
    participant W as 旧窗口（20 条 ≈ 5000 Token）
    participant L as LLM（摘要器）
    participant N as 新窗口（6 条 ≈ 1500 Token）

    Note over W: 触发压缩：窗口即将超限
    W->>L: 消息 1-15 整体交出
    L-->>N: 回填摘要（涵盖前 15 条的要点）
    W->>N: 消息 16-20 原样保留
    Note over W,N: 5000 Token → 1500 Token，语义主线不断
```

读图要点：压缩的本质是**用一次 LLM 调用换窗口空间**——旧消息没有消失而是"降维"成摘要，近期消息原文保留（越近的上下文越不能失真）；代价是每次压缩多一次 LLM 调用 + 摘要可能丢细节（所以摘要只承接"背景"，证据类内容仍走 RAG 现查）。

实现（`src/main/java/com/example/agentstate/ContextCompressionAdvisor.java` 全文——原类逐字保留；`getOrder()` 为本次补全——Advisor 继承 Ordered，缺它编译不过；摘要客户端按"参数名 = Bean 名"解析，见类头注释）：

```java
package com.example.agentstate;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

// Spring AI 2.0.0 — 上下文压缩 Advisor（正确签名：adviseCall(ChatClientRequest, CallAdvisorChain)）
// 字段级修改采用 request.mutate().prompt(...) 的不可变派生（教程 23-SpringAI2-API基准 基准 §1.2；
// ChatClientRequest 是 record(prompt, context)，没有 messages()/builder().from()）
// 按名注入：构造参数名 summarizeClient 对应 AgentStateConfig 的 summarizeClient Bean
//（Boot parent 默认 -parameters 编译，参数名参与 Bean 解析；工程里有多个 ChatClient Bean 时不歧义）
@Component
public class ContextCompressionAdvisor implements CallAdvisor {

    private static final int COMPRESS_THRESHOLD = 15;
    private static final int KEEP_RECENT = 5;

    private final ChatClient summarizeClient;          // 专用摘要客户端（可用便宜模型）

    public ContextCompressionAdvisor(ChatClient summarizeClient) {
        this.summarizeClient = summarizeClient;
    }

    @Override
    public ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain) {
        List<Message> messages = request.prompt().getInstructions();

        if (messages.size() <= COMPRESS_THRESHOLD) {
            return chain.nextCall(request);            // 未超阈值：原样放行（唯一出口）
        }

        // 1. 切分：老消息压缩，最近 KEEP_RECENT 条原文保留
        List<Message> toCompress = messages.subList(0, messages.size() - KEEP_RECENT);
        List<Message> toKeep = messages.subList(messages.size() - KEEP_RECENT, messages.size());

        // 2. 用 LLM 生成摘要
        String summary = summarizeMessages(toCompress);

        // 3. 用摘要替换原始消息，构建新请求（不可变派生，不改原 request）
        List<Message> compressed = new ArrayList<>();
        compressed.add(new SystemMessage("之前的对话摘要：" + summary));
        compressed.addAll(toKeep);

        ChatClientRequest effective = request.mutate()
                .prompt(new Prompt(compressed, request.prompt().getOptions()))
                .build();

        // 4. 用新请求继续链——注意只有一个 return，没有"先 return request 再 nextCall"
        return chain.nextCall(effective);
    }

    // Advisor 继承 Ordered——getOrder() 必须实现：段位 0 排在记忆 Advisor（近乎最小段位，最先执行）之后，
    // 正好满足"先出记忆窗口、再压缩剩余消息"的顺序要求（本次补全，原类缺失）
    @Override
    public int getOrder() { return 0; }

    @Override
    public String getName() {
        return "ContextCompressionAdvisor";
    }

    private String summarizeMessages(List<Message> messages) {
        // 调用 LLM 对历史消息进行摘要（摘要失败时的兜底：直接截断，见 §5.3 预算策略）
        return summarizeClient.prompt()
                .system("将以下对话压缩为简洁摘要，保留关键信息")
                .user(messages.stream().map(Message::getText).collect(Collectors.joining("\n")))
                .call()
                .content();
    }
}
```

> 两个实现要点：① `summarizeMessages` 在 Advisor 内又发起一次 LLM 调用——**压缩本身有成本与延迟**，只在超阈值时触发，且摘要客户端建议走便宜模型；② 该 Advisor 要排在记忆 Advisor **之后**（先生效记忆窗口、再压缩剩余消息），顺序控制见 [教程 05-SpringAI核心机制/02-Advisor链与拦截器]。
>
> 一个值得注意的边界（教学示例从简、原类未处理）：第 3 步的 `compressed` 列表**整体替换**了 instructions——原来承载人格与画像的 System Message 也在其中，会被一起换掉。生产实现应决定摘要与人格消息的拼接位置（保留原 System、把摘要降为消息序列的首条），mutate 语义见 [教程 05-SpringAI核心机制/02-Advisor链与拦截器]。

**挂上链 + 摘要客户端**（`AgentStateConfig` 整类替换——在 §3.2 版本上挂压缩 Advisor、补摘要专用客户端 Bean）：

```java
package com.example.agentstate;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.MessageChatMemoryAdvisor;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.InMemoryChatMemoryRepository;
import org.springframework.ai.chat.memory.MessageWindowChatMemory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

// Spring AI 2.0.0 — Agent 状态管理配置（§5.4 整类替换后的终态：挂上压缩 Advisor + 摘要客户端）
@Configuration
public class AgentStateConfig {

    private final ContextCompressionAdvisor contextCompressionAdvisor;

    public AgentStateConfig(ContextCompressionAdvisor contextCompressionAdvisor) {
        this.contextCompressionAdvisor = contextCompressionAdvisor;
    }

    // 官方仓库仅 InMemory（javap 实证，org.springframework.ai.chat.memory.InMemoryChatMemoryRepository，
    // 直接 new 构造即可，不必依赖 Bean 注入）；JDBC 持久化对应 starter 为 `spring-ai-starter-model-chat-memory-repository-jdbc`（BOM 实证构件名，jar 未下载、未实证）
    // 提供（本地未实证其仓库类坐标，勿写死 import，引入 starter 后按导出类型注入，见教程 23-SpringAI2-API基准/00-Advisor与ChatMemory）
    @Bean
    ChatMemory chatMemory() {
        return MessageWindowChatMemory.builder()
                .chatMemoryRepository(new InMemoryChatMemoryRepository())
                .maxMessages(20)  // 短期记忆：最近 20 条消息
                .build();
    }

    // ★ 本步新增：摘要专用客户端——demo 里与主客户端同模型（真实工程换便宜模型，见上方要点①）
    @Bean
    ChatClient summarizeClient(ChatClient.Builder builder) {
        return builder.build();
    }

    @Bean
    ChatClient agentClient(
            ChatClient.Builder builder,
            ChatMemory chatMemory
    ) {
        return builder
                .defaultSystem("你是企业级智能客服助手，回答专业、简洁、准确。")
                .defaultAdvisors(
                        // Memory Advisor：自动管理对话历史
                        MessageChatMemoryAdvisor.builder(chatMemory).build(),
                        // ★ 本步新增：压缩 Advisor 排在记忆 Advisor 之后（先生效记忆窗口、再压缩剩余消息）
                        contextCompressionAdvisor
                )
                .build();
    }
}
```

**跑实验：连发 16 轮，看压缩何时触发**。新建实验 Runner（`src/main/java/com/example/agentstate/CompressionExperimentRunner.java` 全文）：

```java
package com.example.agentstate;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.boot.CommandLineRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

// Spring AI 2.0.0 — Demo 4 压缩实验：往同一会话连发 16 轮短消息，观察压缩何时触发（§5.4）
@Configuration
public class CompressionExperimentRunner {

    @Bean
    CommandLineRunner compressionExperiment(ChatClient agentClient) {
        return args -> {
            String conversationId = "compress-demo";

            for (int i = 1; i <= 16; i++) {
                String reply = agentClient.prompt()
                        // 固定话术：每轮短句，让消息条数可推算（每轮净增 2 条：user + assistant）
                        .user("第 " + i + " 轮：请只回复\"已收到第 " + i + " 号\"。")
                        .advisors(a -> a.param(ChatMemory.CONVERSATION_ID, conversationId))
                        .call()
                        .content();
                System.out.println("第 " + i + " 轮回复：" + reply);
            }
        };
    }
}
```

**预期现象**（由常量推导：`COMPRESS_THRESHOLD=15`、窗口 20、每轮净增 2 条、每轮 1 条 System——第 k 次调用的 instructions = min(2(k-1), 20) + 2 条，第 8 次起达到 16 条 > 15，压缩分支开始触发）：

- 第 1-7 轮：每轮一次模型调用，秒回；
- **第 8 轮起：每轮先多一次摘要调用**（`summarizeClient` 先把旧消息压成摘要，再放行主调用）——单轮耗时约翻倍，这就是要点①说的"压缩本身有成本"；
- 发给模型的 instructions 从十几条变成"1 条摘要 + 最近 5 条"——窗口瘦身、语义主线保留。想亲眼看替换结果，在 `summarizeMessages` 里临时加一行 `System.out.println(summary)` 即可。

跑完记得把实验 Runner 也注释掉——16 连发对配额不友好，demo 目的已达成。

#### 合上书自查

压缩的本质代价是什么？（答：每次触发多一次 LLM 摘要调用 + 摘要可能丢细节；换来的是窗口空间与语义主线的平衡。所以摘要只承接"背景"，证据类内容仍走 RAG 现查。）


## 6. Demo 5：长任务——检查点与任务状态

### 6.1 场景：五步退款任务，跑到第 3 步断了

Agent 可能执行长时间运行的任务（多步骤、需要等待外部事件）。任务状态需要持久化到外部存储，支持中断恢复。一个五步任务长什么样、断在哪、怎么续：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    subgraph 长任务状态["长任务状态持久化"]
        direction TB
        T1["步骤 1：查询订单 ✅"]
        T2["步骤 2：验证退款条件 ✅"]
        T3["步骤 3：创建退款工单 ⏳<br/>（当前执行到这里）"]
        T4["步骤 4：通知用户（待执行）"]
        T5["步骤 5：关闭订单（待执行）"]
    end

    STORE["持久化存储<br/>（数据库 / Redis）"]
    T3 -.->|"每步完成后<br/>保存检查点"| STORE

    RECOVER["中断恢复<br/>从步骤 3 继续"]
    STORE -.->|"读取检查点"| RECOVER

    style 长任务状态 fill:#e3f2fd
    style STORE fill:#fff9c4
```

这张图讲的是：任务的每一步完成就把"我到哪了"写进**外部**存储（检查点，像游戏存档——打到哪关存一次，挂了读档继续）；进程崩了、会话断了，恢复方读存档从断点续跑，而不是从头再来。**为什么必须外部存储？** ChatMemory 是内存仓库（§3.2 的 InMemory），进程一挂全没了；检查点落在数据库/Redis，才扛得住重启。

### 6.2 检查点：每步存档，断了从断点续

检查点的最小实现只有两件东西：一个"只记执行到第几步"的载荷，一个存取它的仓库。**支撑类型**（`src/main/java/com/example/agentstate/TaskCheckpoint.java` 全文）：

```java
package com.example.agentstate;

// Spring AI 2.0.0 demo — 检查点最小载荷：只记"执行到第几步"（丰富版任务模型见 §6.3 的 TaskRecord）
public record TaskCheckpoint(
        String conversationId,   // 归属会话：恢复时按会话找断点
        String description,      // 任务目标（自然语言，重启后还能对上任务）
        int lastCompletedStep    // 最后完成的步骤号：0 = 还没开始，恢复时从 lastCompletedStep + 1 继续
) {}
```

（`src/main/java/com/example/agentstate/TaskCheckpointRepository.java` 全文——内存表承载，真实工程换数据库/Redis，多实例一致性见 §7.3）：

```java
package com.example.agentstate;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.stereotype.Component;

// Spring AI 2.0.0 demo — 检查点仓储（最小形态：内存表；真实工程换数据库/Redis——多实例一致性见 §7.3）
@Component
public class TaskCheckpointRepository {

    private final Map<String, TaskCheckpoint> checkpoints = new ConcurrentHashMap<>();

    public TaskCheckpoint findByConversationId(String conversationId) {
        return checkpoints.get(conversationId);
    }

    public void save(TaskCheckpoint checkpoint) {
        checkpoints.put(checkpoint.conversationId(), checkpoint);
    }
}
```

任务执行服务（`src/main/java/com/example/agentstate/LongRunningTaskService.java` 全文——`executeTask` 方法体逐字保留）：

```java
package com.example.agentstate;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.stereotype.Service;

// Spring AI 2.0.0 — 长任务状态持久化（参数名 agentClient 对应 §3.2 Bean 名）
@Service
public class LongRunningTaskService {

    private final ChatClient chatClient;
    private final TaskCheckpointRepository checkpointRepo;

    public LongRunningTaskService(ChatClient agentClient,
                                   TaskCheckpointRepository checkpointRepo) {
        this.chatClient = agentClient;
        this.checkpointRepo = checkpointRepo;
    }

    public String executeTask(String conversationId, String taskDescription) {
        // 检查是否有未完成的检查点
        TaskCheckpoint checkpoint = checkpointRepo.findByConversationId(conversationId);

        int startStep = (checkpoint != null) ? checkpoint.lastCompletedStep() : 0;

        // Agent 执行任务
        String result = chatClient.prompt()
                .system("你是一个任务执行 Agent。当前任务：" + taskDescription 
                        + "，从步骤 " + (startStep + 1) + " 开始。")
                .user("执行任务")
                .advisors(a -> a
                        .param(ChatMemory.CONVERSATION_ID, conversationId)
                        .param("startStep", startStep))
                .call()
                .content();

        // 保存检查点
        checkpointRepo.save(new TaskCheckpoint(conversationId, taskDescription, startStep + 1));

        return result;
    }
}
```

恢复逻辑全在开头三行：先查检查点 → 有断点就从 `lastCompletedStep + 1` 续，没有就从 0 起步——**同一段代码，首跑与恢复两条路都走它**，不需要两套执行逻辑。

### 6.3 任务状态数据模型

上面的检查点只记了"执行到第几步"——真实任务状态要丰富得多，值得为它建独立的数据模型。

ChatMemory 存的是**对话**（消息序列），任务状态存的是**进度**（步骤、中间产物、失败原因）。两者分离存储，任务表建议至少有这些字段。**载荷 record**（`src/main/java/com/example/agentstate/TaskRecord.java` 全文——原字段逐字保留；`withStepAdvanced` 为补全的派生方法，§6.5 的调用需要它）：

```java
package com.example.agentstate;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

// Spring AI 2.0.0 — 任务状态数据模型（业务自建，Spring AI 无内置任务抽象）
public record TaskRecord(
        String taskId,                  // 任务唯一 ID（UUID）
        String conversationId,          // 归属会话——一个会话可挂多个任务（见 §6.4）
        String userId,                  // 冗余存 userId：越权校验与配额统计都要用
        String description,             // 任务目标（自然语言）
        TaskStatus status,              // PENDING / RUNNING / AWAITING_INPUT / DONE / FAILED / CANCELLED
        int currentStep,                // 当前执行到的步骤号
        int totalSteps,                 // 计划总步数（可动态追加）
        Map<String, String> stepResults,// 步骤号 → 中间结果摘要（见 §6.5）
        String lastError,               // 最近一次失败原因（恢复与诊断用）
        Instant createdAt,
        Instant updatedAt
) {
    // 本次补全：§6.5 的 task.withStepAdvanced(result) 调用所需的派生方法（最小形态）
    // 语义：当前步骤摘要落账、步骤号 +1、更新时间刷新——record 不可变，返回新实例
    public TaskRecord withStepAdvanced(String stepResultSummary) {
        Map<String, String> results = new LinkedHashMap<>(this.stepResults);
        results.put(String.valueOf(this.currentStep), stepResultSummary);
        return new TaskRecord(taskId, conversationId, userId, description, status,
                currentStep + 1, totalSteps, results, lastError, createdAt, Instant.now());
    }
}
```

**状态枚举**（`src/main/java/com/example/agentstate/TaskStatus.java` 全文）：

```java
package com.example.agentstate;

// 任务生命周期状态（与 §6.3 的 TaskRecord.status 配套）
public enum TaskStatus {
    PENDING, RUNNING, AWAITING_INPUT,   // 等待用户输入/HITL 审批——不是失败，是暂停
    DONE, FAILED, CANCELLED
}
```

（任务表的仓储最简形态：`Map<String, TaskRecord>` + `findById` 返回 `Optional` + `save`，照 §6.2 的 `TaskCheckpointRepository` 同款写法即可，此处不重复展示——真实工程换数据库表，上面的字段即建表蓝本。）

设计要点：**`AWAITING_INPUT` 与 `FAILED` 必须区分**——前者是正常暂停（等用户确认、等 HITL 审批，恢复即继续），后者要人工介入；`stepResults` 只存**摘要**（每步结果压到几百字符），完整产物放对象存储/文件表，别把任务表当文档库；`userId` 冗余一份，避免每次校验都回查会话表（呼应 §4.2 越权校验）。

### 6.4 一个会话，多个任务

用户在一个会话里可以先后发起多个任务："先帮我订机票"（任务 A）、"顺便查下签证材料"（任务 B）。会话与任务是**一对多**关系，conversationId 不能再当任务键用：

| 场景 | 键的用法 |
|------|---------|
| 对话记忆 | `ChatMemory` 按 `conversationId` 存（跨任务共享——"刚才说的那个航班"要能指代任务 A） |
| 任务进度 | `TaskRecord` 按 `taskId` 存（每个任务独立的步骤链） |
| 恢复/列表 | 按 `conversationId` 查任务列表，按 `taskId` 恢复单个任务 |

歧义处理是多任务会话的真实难点：用户说"继续"指哪个任务？工程上给 Agent 的 System Prompt 注入当前会话的**任务清单摘要**（各任务一行状态），让模型显式消解指代——"会话里有 2 个任务：A 订机票（RUNNING，第 3/5 步）、B 查签证（AWAITING_INPUT）。用户说'继续'，判断指向…"。

### 6.5 中间结果注入后续 Prompt：双通道记忆

任务跨轮次执行时，新一轮调用怎么"知道"上一轮干到了哪？答案不是指望 ChatMemory（窗口有限、细节会被淹没），而是**把任务状态的最新快照注入 System Prompt**——这正好复用 §4.3 的 Advisor 上下文机制。

仓储与执行服务（`src/main/java/com/example/agentstate/TaskRecordRepository.java` 全文——§6.3 提到的仓储，`continueTask` 要用）：

```java
package com.example.agentstate;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.stereotype.Component;

// Spring AI 2.0.0 demo — 任务表仓储（最小形态：内存表；真实工程换数据库表，§6.3 的字段即建表蓝本）
@Component
public class TaskRecordRepository {

    private final Map<String, TaskRecord> tasks = new ConcurrentHashMap<>();

    public Optional<TaskRecord> findById(String taskId) {
        return Optional.ofNullable(tasks.get(taskId));
    }

    public void save(TaskRecord task) {
        tasks.put(task.taskId(), task);
    }
}
```

（`src/main/java/com/example/agentstate/TaskContinuationService.java` 全文——`continueTask` 方法体逐字保留）：

```java
package com.example.agentstate;

import java.util.stream.Collectors;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.stereotype.Service;

// Spring AI 2.0.0 — 任务快照注入（参数名 agentClient 对应 §3.2 Bean 名）
@Service
public class TaskContinuationService {

    private final ChatClient chatClient;
    private final TaskRecordRepository taskRepo;

    public TaskContinuationService(ChatClient agentClient, TaskRecordRepository taskRepo) {
        this.chatClient = agentClient;
        this.taskRepo = taskRepo;
    }

    // Spring AI 2.0.0 — 任务快照注入：每轮调用前，把任务进度摘要拼进 System Prompt
    public String continueTask(String conversationId, String taskId, String userMessage) {
        TaskRecord task = taskRepo.findById(taskId).orElseThrow();

        // 步骤结果 → 紧凑快照（控制 Token：每步只留摘要行）
        String snapshot = task.stepResults().entrySet().stream()
                .map(e -> "第" + e.getKey() + "步：" + e.getValue())
                .collect(Collectors.joining("\n"));

        String systemPrompt = """
                你正在执行一个多步任务。
                任务目标：%s
                进度：第 %d/%d 步（状态：%s）
                已完成步骤摘要：
                %s
                用户最新输入可能与任务相关，请结合进度决定：继续下一步 / 向用户澄清 / 标记完成。
                """.formatted(task.description(), task.currentStep(),
                task.totalSteps(), task.status(), snapshot);

        String result = chatClient.prompt()
                .system(systemPrompt)
                .user(userMessage)
                .advisors(a -> a.param(ChatMemory.CONVERSATION_ID, conversationId))
                .call()
                .content();

        taskRepo.save(task.withStepAdvanced(result));   // 摘要回写任务表（非 ChatMemory）
        return result;
    }
}
```

**双通道记忆的分工**由此定型：ChatMemory 管"对话怎么说的"（语气、指代、用户偏好），任务表管"事情做到哪了"（步骤、产物、状态机）。中间结果注入 Prompt 是这两个通道的汇合点——也是 [教程 15-架构师进阶/00-上下文工程] 五层拼接策略中"记忆摘要层"的具体实现之一。

> **遇到阻塞？→ [教程 15-架构师进阶/14-长任务持久化与中断恢复]**：长任务的完整持久化方案——检查点机制、故障恢复、幂等设计。

#### 合上书自查

"继续之前的任务"为什么不能只靠 ChatMemory？（答：窗口有限、细节会被淹没——任务进度走任务表，每轮把最新快照注入 System Prompt，§6.5 的 continueTask 就是这条通道的汇合点。）


## 7. 并发与集群：状态管理的三个一致性坑

单机单线程跑 demo 时一切美好；一上并发/多实例，状态管理就有三个必踩的坑。

### 7.1 同会话并发请求的竞态

用户在两个标签页对**同一会话**同时发消息，两个请求并发执行"读历史 → 追加新消息 → 写回"——经典 read-modify-write 竞态：后写者覆盖前写者，一轮对话凭空消失；更糟的是两轮回复基于同一份历史生成，Agent 会给出两份互相矛盾的答案。

两条治理路线（通常叠加使用）：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    REQ["同会话并发请求"] --> GATE{"会话级串行化闸门"}
    GATE -->|"方案 A：会话锁<br/>（per-conversation 串行）"| QUEUE["排队执行<br/>后来的等前一个完成"]
    GATE -->|"方案 B：乐观锁<br/>（版本号 CAS）"| CHECK{"写入时版本<br/>还匹配？"}
    CHECK -->|"匹配"| COMMIT["提交 + 版本+1"]
    CHECK -->|"不匹配<br/>（有人先写了）"| RETRY["重读历史重试<br/>或拒绝并提示用户"]
    QUEUE --> EXEC["每个请求基于<br/>最新历史执行"]

    style GATE fill:#fff9c4
    style RETRY fill:#ffcdd2
    style EXEC fill:#c8e6c9
```

- **会话级串行化（方案 A，体验优先）**：同一 conversationId 的请求排队执行（单机用 `ConcurrentHashMap<String, ReentrantLock>` 或 Reactor 的按 key 分组；分布式用 Redis 锁）。适合对话场景——反正同一会话同时说两句话本来就不合常理，同一策略在流式侧的形态就是"同会话最多一条活动流"。
- **乐观锁（方案 B，吞吐优先）**：ChatMemory 记录带版本号，写入时校验"读时的版本 == 现在的版本"，不匹配则重读重试。官方 JDBC 仓库不内置版本列——自研 `ChatMemoryRepository` 时补上（写记忆用 `ChatMemoryRepository` 真实签名，见 [教程 23-SpringAI2-API基准/00-Advisor与ChatMemory]）。
- **兜底原则**：消息追加用 INSERT 而非整段覆盖——append-only 让竞态的代价从"丢消息"降为"乱序"，后者可按时间戳重排。

### 7.2 @Scheduled 的多实例重复执行

§3.5 的会话过期清理用的是 `@Scheduled`——单机没问题，**部署 3 个实例就有 3 份定时器同时跑**：同一会话被归档三次、`chatMemory.clear` 执行三遍、清理日志三份、通知用户三次。这不是概率问题，是必然问题。解法按重量级排：

| 方案 | 做法 | 适用 |
|------|------|------|
| **分布式锁**（轻量首选） | 定时方法入口抢锁（如 Redis `SET key value NX PX ttl`，Reactor 场景用 `ReactiveRedisTemplate`），抢到才执行 | 任务短、允许偶发跳过 |
| **ShedLock**（工程化） | `@SchedulerLock` 注解 + JDBC/Redis 锁表，锁超时与续期都管好 | 常规定时任务，接入成本低 |
| **单调度器**（架构级） | 把清理类任务拆成独立 worker 部署 1 实例，或上调度平台（XXL-Job 等） | 任务多、要可视化运维 |

注意锁 TTL 要大于任务最长执行时间（否则任务没跑完锁先过期，第二实例进场），又要小于故障恢复容忍度——这对矛盾的平衡就是 ShedLock 存在的理由。

### 7.3 多实例 ChatMemory 的一致性

用官方 `InMemoryChatMemoryRepository` 时，每个实例各存各的——请求落到实例 A 写的消息，路由到实例 B 就读不到，Agent"间歇性失忆"。多实例部署的记忆一致性只有两条正路：

- **共享存储（首选）**：JDBC 仓库（对应 starter `spring-ai-starter-model-chat-memory-repository-jdbc`，BOM 实证构件名；jar 未下载、类签名未实证，勿硬写 import）指向同一个数据库——写谁都能读。代价是每轮调用都有读库延迟，可用会话粘性路由（同一会话固定路由到同一实例）+ 读缓存缓解，但缓存要处理失效（§7.1 的版本号可复用）。
- **自研 Redis 仓库**：官方没有 Redis 实现（虚构的 `RedisChatMemoryRepository` 不存在）——需要时自己 `implements ChatMemoryRepository`，WebFlux 栈用 `ReactiveRedisTemplate`，参考 [教程 15-架构师进阶/13-高级记忆架构]。

粘性路由只是优化手段不是正确性手段：实例缩容/发布时路由重分配，没有共享存储照样丢记忆。**一致性靠共享存储保证，性能靠粘性路由优化**，别把两者混为一谈。


## 8. 企业级应用场景

> **本节做什么**：前文五个 demo 回答了"Agent 状态管理怎么做"（失忆 → 挂记忆 → 多用户隔离 → 窗口压缩 → 检查点续跑）；本节回答"**真实企业里谁在用它、卡在哪、靠本篇哪个技术点接住**"。§8.1 是看图题（每个行业的现场长什么样），§8.2 是照抄题（三个场景各配一个自包含小工程）。读完你应该能对任何多轮/多用户/长任务的场景，脱口说出三件事：**状态存哪、窗口怎么管、断了怎么续**。

### 8.1 场景速查总表（按行业）

| 行业/业务线 | 现场：这家公司在做什么 | 卡点：为什么这事不好办 | 落点：本篇哪个技术点接住 |
|---|---|---|---|
| 智能客服·工单续聊 | 用户报完订单号挂断，第二天换设备回来接着问 | 每轮都是一次新 HTTP 请求，服务端不知道"上轮聊到哪"——§2 的失忆现场在工单里就是逼用户重复报单号 | 工单号映射 CONVERSATION_ID 三要素 + 会话恢复（§3.2/§3.4）：同号续聊，历史自动带入 |
| 电商大促·多人同时在线咨询 | 峰值几百用户并发，小白问订单、小红问发票 | 会话串台（A 的回复里出现 B 的单号/抬头）是事故级泄露 | 会话号分格隔离 + 归属校验（§4.2）：同一个 ChatMemory 不同格子，越权 403 |
| AI 陪伴/长对话产品 | 用户和 AI 连聊上百轮，越聊越投入 | 窗口挤爆：旧消息硬挤掉丢关键信息，全量硬塞 Token 成本一路涨 | Token 预算 + 压缩摘要（§5.3/§5.4）：摘要换空间，语义主线不断 |
| 任务型 Agent（退款/订票/理赔） | 五步任务跑到第 3 步，进程重启 | 从头再来：用户重复提供信息，前两步全白做 | 检查点存档 + 断点续跑（§6.2）：`lastCompletedStep + 1` 继续 |
| 银行/证券·多步业务办理 | 开户/贷款申请中途等用户补材料，一等几小时几天 | "等材料"不是失败也不能算完成，状态机分不清就乱续跑 | 任务状态机 `AWAITING_INPUT`（§6.3）：暂停 ≠ 失败，恢复即继续 |
| 销售 CRM 跟进助手 | 商机跟进跨天跨周，销售随时回来问"上次聊到哪" | 会话放内存，进程重启或过期清理后历史蒸发 | 会话生命周期管理（§3.5/§3.7）：过期先提取归档再清理，凭会话号恢复 |
| IT 服务台·工单机器人 | 一线客服处理完转专家，专家要接住全部上下文 | 上下文靠人肉复述，交接必丢信息 | 任务快照注入 System Prompt（§6.5）：进度摘要每轮自动带上 |
| 教育·AI 辅导 | 学员带着画像（年级/进度/偏好）来上课，期待老师"记得我" | 千人千面要进 Prompt，又不能每轮现查用户库 | 画像注入 System Message（§3.3）：会话创建一次注入，全程可见 |
| 同会话双端并发 | 用户在网页和 App 同时给**同一会话**发消息 | 读-改-写竞态：后写覆盖前写，一轮对话凭空消失 | 会话级串行化 / 乐观锁（§7.1）：同会话排队，或版本号校验重试 |
| 多实例部署的在线客服 | 服务扩到 3 个实例扛流量 | `@Scheduled` 三份定时器把同一会话归档 3 次；实例间记忆不互通"间歇性失忆" | 分布式锁（§7.2）+ 共享存储仓库（§7.3）：锁治重复执行，共享存储治一致性 |
| 医疗随访·多任务会话 | 患者一个会话里先后发起"复诊预约"和"报告解读" | "继续"指哪个任务说不清，两条任务的进度互相污染 | 会话一对多任务 + 清单消解（§6.4）：conversationId 管对话、taskId 管任务 |

> 共同判据一眼看穿：上表能落地的行，全部出现"**同一份历史要被多轮、多人或多次请求反复使用**"。反例是一次性问答、翻译摘要这类无状态调用（§9.1 的不适用场景）——没有"上一轮"可继承，硬加状态只是多付一份存储与 Token 成本。

### 8.2 重点场景 × 基础 demo：照抄就能跑

三个最高频的落地形态——**多轮续聊、会话隔离、窗口压缩**（正是 Demo 2/3/4 的企业版）。每个场景配一个**基础 demo**：不是项目级代码，是"一个启动类 + 两三个小类 + 一条 curl"的最小实践件，自包含、照抄即可运行。

> **demo 工程约定（四处逐字自洽）**：包根 `test.test44`、启动类 `ApplicationTest44`、路由前缀 `/test44/**`、profile 名与配置文件名 `application-test44.yaml` 逐字一致；工程号本身可以换（本篇 = **test44**），自洽不能破。端口固定 8081——同一台机器同时只跑一个 demo 工程。yaml 保留 `OpenAiChatAutoConfiguration`（场景一要真调模型），其余与本 demo 无关的自动配置全部排除。

demo 骨架目录树（三个场景共用这一个工程，骨架在下面"三件套"建好）：

```text
src/main/java/test/test44/
├── ApplicationTest44.java                # 启动类：挂 profile test44（下面给出全文）
├── config/
│   └── StateDemoConfig.java              # ChatMemory + agentClient 装配：§3.2 三要素最小版（下面给出全文）
└── controller/
    ├── TicketChatController.java         # 场景一：工单多轮续聊（真实调 2 次模型）
    ├── IsolationController.java          # 场景二：多用户并发隔离（零模型调用）
    └── WindowCompressionController.java  # 场景三：窗口裁剪与压缩对比（零模型调用）
src/main/resources/
└── application-test44.yaml               # profile 配置（下面给出全文）
```

**骨架三件套（先建好，三个场景直接加类）**——启动类全文：

```java
// test/test44/ApplicationTest44.java —— 启动类：profile 与配置文件名逐字自洽
package test.test44;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 教程 05 夹 04 篇·企业级场景基础 demo
 * 场景一 工单多轮续聊 / 场景二 多用户隔离 / 场景三 窗口裁剪与压缩对比
 */
@SpringBootApplication
public class ApplicationTest44 {
    public static void main(String[] args) {
        SpringApplication application = new SpringApplication(ApplicationTest44.class);
        application.setAdditionalProfiles("test44");   // 挂上 application-test44.yaml
        application.run(args);
    }
}
```

`src/main/resources/application-test44.yaml` 全文照抄（exclude 清单 = 把与本 demo 无关的自动配置关掉，否则全家桶依赖会让上下文因缺它们的配置而起不来；**`OpenAiChatAutoConfiguration` 不排除**——场景一要用 ChatModel）：

```yaml
server:
  port: 8081                              # 同一台机器同时只跑一个 demo 工程
spring:
  ai:
    openai:
      base-url: https://api.deepseek.com  # DeepSeek 的 OpenAI 兼容端点（§2.1 同款：SDK 在其后拼接 chat/completions）
      api-key: ${DEEPSEEK_API_KEY}        # 密钥走环境变量，禁止硬编码
      chat:
        model: deepseek-chat              # 2.0.0 的键是 chat.model（§2.1 同款）
  autoconfigure:
    exclude:
      # ---- 数据与存储：记忆仓库是内存态，不连数据库/Redis ----
      - org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceInitializationAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration
      - org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration
      - org.springframework.boot.data.redis.autoconfigure.DataRedisReactiveAutoConfiguration
      # ---- 安全：demo 端点不做鉴权（生产必须补，见 §4.2 归属校验）----
      - org.springframework.boot.security.autoconfigure.web.reactive.ReactiveWebSecurityAutoConfiguration
      - org.springframework.boot.security.oauth2.server.resource.autoconfigure.reactive.ReactiveOAuth2ResourceServerAutoConfiguration
      - org.springframework.boot.security.autoconfigure.web.reactive.ReactiveOAuth2ResourceServerWebSecurityAutoConfiguration
      - org.springframework.boot.security.autoconfigure.ReactiveUserDetailsServiceAutoConfiguration
      - org.springframework.boot.security.autoconfigure.actuate.web.reactive.ReactiveManagementWebSecurityAutoConfiguration
      # ---- OpenAI 非 chat 能力：本 demo 只用对话模型（chat 的自动配置保留）----
      - org.springframework.ai.model.openai.autoconfigure.OpenAiEmbeddingAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiImageAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiAudioSpeechAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiAudioTranscriptionAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiModerationAutoConfiguration
      # ---- MCP：本 demo 不接 MCP 工具 ----
      - org.springframework.ai.mcp.client.common.autoconfigure.McpClientAutoConfiguration
      - org.springframework.ai.mcp.client.common.autoconfigure.McpToolCallbackAutoConfiguration
      - org.springframework.ai.mcp.server.common.autoconfigure.McpServerAutoConfiguration
```

三要素装配全文（§3.2 的最小版：仓库 + 搬运工；会话号不在装配期定死、调用时传——§3.2 装配要点）：

```java
// test/test44/config/StateDemoConfig.java —— 记忆三要素装配（对照 §3.2）
package test.test44.config;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.MessageChatMemoryAdvisor;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.InMemoryChatMemoryRepository;
import org.springframework.ai.chat.memory.MessageWindowChatMemory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Spring AI 2.0.0 — 记忆三要素装配（对照教程本篇 §3.2）
 * ChatMemory = 仓库；MessageChatMemoryAdvisor = 搬运工；会话号调用时经 CONVERSATION_ID 传入
 */
@Configuration
public class StateDemoConfig {

    // 滑动窗口 20 条：超出挤掉最老消息（窗口机制的细节实验在场景三）
    @Bean
    ChatMemory chatMemory() {
        return MessageWindowChatMemory.builder()
                .chatMemoryRepository(new InMemoryChatMemoryRepository())   // 官方内存仓库（§3.2 同款）
                .maxMessages(20)
                .build();
    }

    // agentClient：挂记忆 Advisor 的对话客户端；不设 defaultSystem——让窗口消息条数可推算（轨迹可对照）
    @Bean
    ChatClient agentClient(ChatClient.Builder builder, ChatMemory chatMemory) {
        return builder
                .defaultAdvisors(
                        // 记忆 Advisor：调用前取历史拼进 Prompt，调用后把新消息存回仓库
                        MessageChatMemoryAdvisor.builder(chatMemory).build()
                )
                .build();
    }
}
```

**场景一：客服工单多轮续聊——第二轮答案认识第一轮的订单号，状态管理才算生效**

- **业务现场**：电商客服系统，用户报完订单号挂断，第二天从另一台设备回来接着问"给上面那个订单申请换货"。
- **痛点**：§2 亲手跑过的失忆现场——每轮都是新请求，不挂记忆的第二问就是陌生人对话；工单场景里等于逼用户重复报订单号。
- **落点**：工单号映射会话号（§3.2 三要素）+ `CONVERSATION_ID` 调用时传参（§3.4）——记忆 Advisor 每轮自动取历史、存新消息。
- **设计要点**：这个 demo 故意**不设 defaultSystem、第二轮不复述订单号**——答案必须凭窗口里的历史认出 ORD-2024-8899；确定性看控制台的消息轨迹（条数与顺序照抄级），模型正文按 §3.6 同款口径"以实际返回为准"。

controller 全文（新文件，照抄即用）：

```java
// test/test44/controller/TicketChatController.java —— 场景一：工单多轮续聊（真实调 2 次模型）
package test.test44.controller;

import java.util.List;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.messages.Message;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 场景一：客服工单多轮续聊（对照本篇 §3.2 三要素 + §3.4 续聊）
 * 同一个 CONVERSATION_ID 连打两轮：第一轮种下订单号上下文，第二轮追问"上面说的订单"。
 * 看的不是模型文采，是控制台的消息轨迹——两轮之后窗口里凑齐 4 条、顺序确定。
 */
@RestController
@RequestMapping("/test44/ticket")
public class TicketChatController {

    private final ChatClient agentClient;   // §3.2 装配的带记忆客户端
    private final ChatMemory chatMemory;    // 演示出口：每轮之后读窗口，打印消息轨迹

    // 参数名 agentClient 对应 StateDemoConfig 的 Bean 名
    public TicketChatController(ChatClient agentClient, ChatMemory chatMemory) {
        this.agentClient = agentClient;
        this.chatMemory = chatMemory;
    }

    @PostMapping("/handle")
    public String handle(@RequestParam String ticketId) {
        // 工单号 → 会话号：同一工单的所有对话天然落在同一份历史里（§3.2 的"钥匙"）
        String conversationId = "ticket-" + ticketId;

        // 第 1 轮：把订单号种进会话（真实模型调用；first 不再消费——新消息落库由记忆 Advisor 自动完成）
        String first = agentClient.prompt()
                .user("我的订单号是 ORD-2024-8899，已发货但外箱破损。请记住这个订单号。")
                .advisors(a -> a.param(ChatMemory.CONVERSATION_ID, conversationId))
                .call()
                .content();
        // get 单参（§3.3 签名表）：窗口里此刻应有 USER + ASSISTANT 共 2 条
        System.out.println("[场景一] 第 1 轮完成：窗口 " + chatMemory.get(conversationId).size() + " 条消息");

        // 第 2 轮：不复述订单号，直接问"上面说的"——能不能接住全看记忆 Advisor 有没有搬历史
        String second = agentClient.prompt()
                .user("我要给上面说的那个订单申请换货，需要提供哪些信息？")
                .advisors(a -> a.param(ChatMemory.CONVERSATION_ID, conversationId))
                .call()
                .content();
        System.out.println("[场景一] 第 2 轮完成：窗口 " + chatMemory.get(conversationId).size() + " 条消息");

        // 打印完整消息轨迹：类型与顺序确定；模型生成的正文每次不同
        System.out.println("[场景一] 会话 " + conversationId + " 的消息轨迹：");
        List<Message> window = chatMemory.get(conversationId);
        for (int i = 0; i < window.size(); i++) {
            Message m = window.get(i);
            // getMessageType() 返回 MessageType 枚举 USER/ASSISTANT/SYSTEM/TOOL（2.0.0 javap 实证）
            System.out.println("  #" + (i + 1) + " " + m.getMessageType() + " " + m.getText());
        }

        // 响应体只回第 2 轮答案——它必须认识 ORD-2024-8899，认识 = 状态管理生效
        return second;
    }
}
```

✅ **跑一下**（先起 `ApplicationTest44`，控制台见 `Netty started on port 8081` 即成功）：

```bash
curl -s -X POST "http://localhost:8081/test44/ticket/handle?ticketId=T-1099"
```

预期响应（结构形态——模型自然语言内容每次生成不同，**以实际返回为准，但必须点名 ORD-2024-8899**，且给的是换货所需信息的清单）：

```text
针对订单 ORD-2024-8899 申请换货，需要准备：订单号与下单账号、商品信息与换货原因（外箱破损）、
破损照片等凭证材料、物流单号……（实测返回完整列出五类材料并复述了订单号）
```

同一时刻控制台出现**确定性轨迹**（条数与顺序照此原文；ASSISTANT 正文每次生成不同）：

```text
[场景一] 第 1 轮完成：窗口 2 条消息
[场景一] 第 2 轮完成：窗口 4 条消息
[场景一] 会话 ticket-T-1099 的消息轨迹：
  #1 USER 我的订单号是 ORD-2024-8899，已发货但外箱破损。请记住这个订单号。
  #2 ASSISTANT <模型确认已记录订单号——正文每次生成不同>
  #3 USER 我要给上面说的那个订单申请换货，需要提供哪些信息？
  #4 ASSISTANT <模型给出的换货材料清单——正文每次生成不同，但必须点名 ORD-2024-8899>
```

看到 `4 条` + 轨迹顺序 USER→ASSISTANT→USER→ASSISTANT = 记忆 Advisor 的"取历史、存新消息"都在工作。**第二轮响应若反问"哪个订单"**：先核对两轮是不是同一个 `conversationId`（同一 ticketId 才同一份历史），再确认 yaml 没把 `OpenAiChatAutoConfiguration` 排掉。再按**同一个 ticketId** 打一次——窗口从 4 条继续涨：**记忆跨请求存活，这正是工单续聊要的效果**。

**场景二：多用户并发隔离——隔离粒度是会话号，不是客户端也不是线程**

- **业务现场**：大促峰值几百用户同时在线，小白问订单、小红问发票。
- **痛点**：会话串台是事故级泄露——A 的回复里出现 B 的发票抬头；§4.2 那张图的三个格子一旦串了，客服与合规一起炸。
- **落点**：§4.2——不引入任何新组件，**同一个** ChatMemory 按会话号分格；生产上还要配归属校验（越权 403）与来自鉴权上下文的 userId。
- **设计要点**：本 demo 零模型调用——直接往两个格子写消息、再各读各的，两条会话的消息列表 + 交叉检查全在控制台，输出完全确定。写窗口用的 `UserMessage(String)` 构造用户消息（2.0.0 javap 实证，正文经 `getText()` 读出）。

controller 全文（新文件，照抄即用）：

```java
// test/test44/controller/IsolationController.java —— 场景二：多用户并发隔离（零模型调用）
package test.test44.controller;

import java.util.List;

import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 场景二：多用户同时在线，会话互不串台（对照本篇 §4.2）
 * 隔离的实现薄到意外：同一个 ChatMemory、同一个客户端，只是会话号不同——仓库按会话号分格。
 * 两个窗口各自有什么、交叉检查读不读得到对方，控制台逐行打印，输出完全确定。
 */
@RestController
@RequestMapping("/test44/isolation")
public class IsolationController {

    private final ChatMemory chatMemory;   // 场景一共用的那个仓库 Bean——隔离不靠新组件

    public IsolationController(ChatMemory chatMemory) {
        this.chatMemory = chatMemory;
    }

    @PostMapping("/demo")
    public String demo() {
        // 两个用户各自的会话号（真实系统里来自鉴权上下文；§4.2 的"门牌"）
        String convA = "user-1001";
        String convB = "user-2002";

        // 各往自己的格子里写一条用户消息（add 单条重载，§3.3 签名表）
        chatMemory.add(convA, new UserMessage("用户小白：我的订单 ORD-111 什么时候发货？"));
        chatMemory.add(convB, new UserMessage("用户小红：帮我开发票，抬头是星辰贸易有限公司。"));

        // 各读各的格子（get 单参，§3.3 签名表）
        List<Message> windowA = chatMemory.get(convA);
        List<Message> windowB = chatMemory.get(convB);

        System.out.println("[场景二] 会话 " + convA + " 的窗口（" + windowA.size() + " 条）：");
        windowA.forEach(m -> System.out.println("  " + m.getMessageType() + " " + m.getText()));
        System.out.println("[场景二] 会话 " + convB + " 的窗口（" + windowB.size() + " 条）：");
        windowB.forEach(m -> System.out.println("  " + m.getMessageType() + " " + m.getText()));

        // 交叉检查：A 的内容出现在 B 的格子（或反之）就是串台事故
        boolean leaked = windowA.stream().anyMatch(m -> m.getText().contains("发票"))
                || windowB.stream().anyMatch(m -> m.getText().contains("ORD-111"));
        System.out.println("[场景二] 交叉检查：对方内容出现在对方窗口外？ " + leaked + "（false = 隔离生效）");

        return "两个会话各 " + windowA.size() + " 条消息，交叉检查 leaked=" + leaked;
    }
}
```

✅ **跑一下**：

```bash
curl -s -X POST http://localhost:8081/test44/isolation/demo
```

预期响应：

```text
两个会话各 1 条消息，交叉检查 leaked=false
```

控制台预期输出（逐字对照）：

```text
[场景二] 会话 user-1001 的窗口（1 条）：
  USER 用户小白：我的订单 ORD-111 什么时候发货？
[场景二] 会话 user-2002 的窗口（1 条）：
  USER 用户小红：帮我开发票，抬头是星辰贸易有限公司。
[场景二] 交叉检查：对方内容出现在对方窗口外？ false（false = 隔离生效）
```

对照实验：把 `convB` 改成与 `convA` 同值再跑——两条消息落进同一格子，交叉检查变 `true`。这就是"忘了分格"的串台事故现场：**隔离的全部秘密就是会话号不同**。

**场景三：长对话 Token 预算与窗口压缩——三种形态的条数与字符数摆在一起看**

- **业务现场**：AI 陪伴/长对话产品，用户连聊几十轮。
- **痛点**：§5.1 的窗口告急——全量带上 Token 成本一路涨；`maxMessages` 硬窗口省钱，却把"收货地址改过"这类关键信息挤丢。
- **落点**：§5.3 预算分配 + §5.4 压缩——**摘要换空间，语义主线不断**。
- **设计要点**：真实压缩的摘要是 LLM 生成的（§5.4 的 summarizeClient）；本 demo 用固定文本模拟摘要、**零模型调用**——把"完整历史 / 硬窗口 / 摘要版"三种形态的条数与字符数打成确定数字对比，压缩的收益与代价一目了然。

controller 全文（新文件，照抄即用）：

```java
// test/test44/controller/WindowCompressionController.java —— 场景三：窗口裁剪与压缩对比（零模型调用）
package test.test44.controller;

import java.util.ArrayList;
import java.util.List;

import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.InMemoryChatMemoryRepository;
import org.springframework.ai.chat.memory.MessageWindowChatMemory;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 场景三：长对话的窗口裁剪与压缩对比（对照本篇 §5.3 预算 + §5.4 压缩）
 * 一段 10 轮的客服对话，看三种形态各自的消息数与字符数：
 * ① 完整历史（全量带——Token 成本基准）；② maxMessages(5) 硬窗口（省但丢前半段）；
 * ③ 摘要 + 最近 5 条（§5.4 的压缩形态——空间接近窗口，语义主线保留）。
 */
@RestController
@RequestMapping("/test44/compression")
public class WindowCompressionController {

    @PostMapping("/demo")
    public String demo() {
        // 本地建一个小窗口仓库：maxMessages(5)，只服务这次演示（§3.2 builder 三方法）
        ChatMemory windowMemory = MessageWindowChatMemory.builder()
                .chatMemoryRepository(new InMemoryChatMemoryRepository())
                .maxMessages(5)
                .build();
        String conversationId = "long-chat-demo";

        // 模拟 10 轮客服对话的用户消息（真实对话里每轮还夹一条 ASSISTANT 回复）
        List<Message> fullHistory = new ArrayList<>();
        String[] rounds = {
                "第 1 轮：我想查询订单 DEL-2024-7701 的物流。",
                "第 2 轮：收货地址改成上海市徐汇区漕溪北路 100 号。",   // 关键信息：被硬窗口挤掉就出事故
                "第 3 轮：这个订单的包装结实吗？怕压坏。",
                "第 4 轮：运费能不能便宜一点？",
                "第 5 轮：你们几点下班？人工客服还在吗？",
                "第 6 轮：算了，帮我直接申请换货吧。",
                "第 7 轮：换货原因写外箱破损。",
                "第 8 轮：寄回的运费谁出？",
                "第 9 轮：大概几天能收到新的？",
                "第 10 轮：好，就按这个方案办。"
        };
        for (String round : rounds) {
            UserMessage message = new UserMessage(round);
            fullHistory.add(message);                    // 本地留一份完整历史：充当"全量带"的成本基准
            windowMemory.add(conversationId, message);   // 写进窗口仓库，超 5 条自动挤掉最老
        }

        // ① 完整历史：条数与字符数（每条 getText() 的长度求和——字符数不是 Token，量级够看趋势）
        int fullChars = fullHistory.stream().mapToInt(m -> m.getText().length()).sum();
        System.out.println("[场景三] ① 完整历史：" + fullHistory.size() + " 条 / 共 " + fullChars + " 字符");

        // ② 硬窗口：get 只回最近 5 条——前 5 轮已被挤出窗口（§3.2 的窗口行为）
        List<Message> windowed = windowMemory.get(conversationId);
        int windowedChars = windowed.stream().mapToInt(m -> m.getText().length()).sum();
        System.out.println("[场景三] ② maxMessages(5) 窗口裁剪后：" + windowed.size() + " 条 / 共 " + windowedChars
                + " 字符（被挤出：第 1-" + (fullHistory.size() - windowed.size()) + " 轮）");
        windowed.forEach(m -> System.out.println("  窗口内 " + m.getText()));

        // ③ 压缩形态（§5.4）：1 条摘要 + 最近 5 条——摘要文本固定模拟，零模型调用
        List<Message> compressed = new ArrayList<>();
        compressed.add(new SystemMessage(
                "【摘要】前 5 轮要点：用户查订单 DEL-2024-7701 物流；地址改为上海市徐汇区漕溪北路 100 号；关心包装抗压与运费。"));
        compressed.addAll(windowed);
        int compressedChars = compressed.stream().mapToInt(m -> m.getText().length()).sum();
        System.out.println("[场景三] ③ 摘要 + 最近 5 条：" + compressed.size() + " 条 / 共 " + compressedChars + " 字符");

        // 响应体给一行三形态对比，控制台给全量明细
        return "完整历史 " + fullHistory.size() + " 条(" + fullChars + " 字符) → 窗口 " + windowed.size()
                + " 条(" + windowedChars + " 字符) → 摘要版 " + compressed.size() + " 条(" + compressedChars + " 字符)";
    }
}
```

✅ **跑一下**：

```bash
curl -s -X POST http://localhost:8081/test44/compression/demo
```

预期响应：

```text
完整历史 10 条(200 字符) → 窗口 5 条(82 字符) → 摘要版 6 条(148 字符)
```

控制台预期输出（逐字对照）：

```text
[场景三] ① 完整历史：10 条 / 共 200 字符
[场景三] ② maxMessages(5) 窗口裁剪后：5 条 / 共 82 字符（被挤出：第 1-5 轮）
  窗口内 第 6 轮：算了，帮我直接申请换货吧。
  窗口内 第 7 轮：换货原因写外箱破损。
  窗口内 第 8 轮：寄回的运费谁出？
  窗口内 第 9 轮：大概几天能收到新的？
  窗口内 第 10 轮：好，就按这个方案办。
[场景三] ③ 摘要 + 最近 5 条：6 条 / 共 148 字符
```

数字怎么读：**硬窗口**只压掉 118 字符，却把第 2 轮"地址改成漕溪北路 100 号"挤丢了——后面寄换货件就寄错地址；**摘要版** 148 字符比全量省 52 字符，被挤出的前 5 轮语义（地址、包装诉求）由摘要承接。真实工程里摘要由 §5.4 的 `summarizeClient` 生成（多一次 LLM 调用、走便宜模型），窗口条数与预算占比按 §5.3 的分段表配。

❓ **一问自查**：

1. 场景一里第二轮答案认识 ORD-2024-8899，靠的是哪一行代码？（`.advisors(a -> a.param(ChatMemory.CONVERSATION_ID, conversationId))`——钥匙把两轮调用接到同一份历史，机制本体在 §3.4。）
2. 场景二隔离生效，是因为给两个用户各建了一个 ChatMemory 吗？（不是——同一个仓库 Bean，只是会话号不同；§4.2 的图：仓库按 conversationId 分格，共享同一个客户端实例。）
3. 场景三"摘要版"比"硬窗口"多花的成本是什么、换到的是什么？（多花一次摘要生成——真实实现是 §5.4 的 LLM 调用；换到的是被挤出窗口的前 5 轮语义主线不丢。）

## 9. 适用场景、总结与自测

### 9.1 适用场景与不适用场景

**适用场景**：

- 多轮对话场景（客服、咨询、辅导），需要保持上下文连贯
- 多步骤任务执行（需要跟踪当前执行到哪一步）
- 多用户并发（需要会话隔离，互不干扰）
- 长时间运行的 Agent（需要状态持久化，支持中断恢复）
- 个性化服务（根据用户 Profile 定制 Agent 行为）

**不适用场景**：

- 一次性问答（无状态的 API 调用，不需要历史上下文）
- 简单的文本生成（如翻译、摘要，不涉及状态）
- 对上下文窗口极度敏感的场景（历史消息会消耗 Token，可能不适合）
- 严格无状态的微服务架构（每个请求必须完全独立）

### 9.2 本章总结

| 概念 | 一句话 |
|------|--------|
| **Agent 状态** | 三个层次：会话状态、对话状态、任务状态 |
| **状态机** | 空闲 → 思考 → 执行工具 → 等待结果 → 回复 → 空闲 |
| **会话生命周期** | 创建 → 活跃 → 挂起/过期 → 结束 → 归档 |
| **CONVERSATION_ID** | 会话唯一标识，驱动状态隔离，每个请求必填——它是寻址键不是凭证，必须做归属校验 |
| **ChatMemory** | 对话状态的存储抽象，官方仓库仅 InMemory/JDBC；Redis 需自研 ChatMemoryRepository |
| **Advisor** | 状态流转的拦截器，adviseCall(ChatClientRequest, CallAdvisorChain) 前置注入上下文 |
| **Reactor Context** | WebFlux 下请求元数据（userId 等）的传递载体，禁 ThreadLocal/MDC |
| **上下文管理** | Token 预算分配 + 上下文压缩，平衡推理质量与成本 |
| **任务状态模型** | TaskRecord（状态机 + 步骤 + 中间结果），会话一对多任务，快照注入 Prompt |
| **长任务持久化** | 检查点机制，每步完成后保存状态，支持中断恢复 |
| **并发与集群** | 会话级串行化/乐观锁治竞态，分布式锁治 @Scheduled 重复执行，共享存储治多实例记忆一致性 |

### 9.3 合上书自测

1. Agent 状态的三个层次各是什么？分别由 Spring AI 的什么机制承载？（§1.2——会话状态 `CONVERSATION_ID`、对话状态 `ChatMemory`、任务状态 Advisor 上下文/外部存储）
2. `ChatMemory.get` 收几个参数？`add` 有哪两个重载？（§3.3——单参；`add(String, Message)` default 与 `add(String, List<Message>)`）
3. 为什么说 conversationId 是"寻址键不是凭证"？调用前必须做什么校验？（§4.2——归属校验；它可被客户端伪造/替换，谁拿到键谁就能读会话）
4. WebFlux 下 userId 这类请求元数据用什么载体传给 Advisor？为什么禁止 ThreadLocal/MDC？（§4.4——Reactor Context；EventLoop 线程共享、切线程即丢且污染他人请求）
5. 双通道记忆怎么分工？"继续之前的任务"这类中间状态为什么不能只靠 ChatMemory？（§6.5——ChatMemory 管对话怎么说，任务表管事做到哪；窗口有限、细节被淹没，快照注入 System Prompt 才可靠）

**下一篇**：[06-结构化输出](06-结构化输出.md) — entity() 映射、BeanOutputConverter 原理与 Schema 治理。


> **想深入？→ [教程 00-Agent基础与核心/04-记忆与会话管理]**：ChatMemory API 的完整使用细节和持久化方案。
> **遇到阻塞？→ [教程 15-架构师进阶/14-长任务持久化与中断恢复]**：检查点恢复、幂等设计、故障转移的完整方案。
> **想深入？→ [教程 05-SpringAI核心机制/02-Advisor链与拦截器]**：Advisor 链的执行机制和自定义 Advisor 的完整实现。
> **想深入？→ [教程 23-SpringAI2-API基准/00-Advisor与ChatMemory]**：Advisor 与 ChatMemory 的全部真实签名与虚构 API 对照。
> **想深入？→ [教程 03-WebFlux与响应式编程/01-Reactor核心]**：Reactor Context 的传播原理（contextWrite/deferContextual）。
> **想深入？→ [教程 07-Kafka事件骨干/04-日志存储与高可用复制]**：事件溯源日志的保留/压实策略——压实主题如何充当"每会话最新快照"的物化载体。

> **想深入？→ [教程 24-开源代码深度分析/01-codex-harness/00-总体架构与会话Actor]**：单写者 Actor + 版本号快照的会话状态管理参考实现。

### 本篇补全与待裁说明

本篇按「样例先行律 + demo 代码零省略」整改：新增 Demo 1 起步包（pom/启动类/application.yml 全文）与 `NoMemoryRunner`、`CompressionExperimentRunner` 两个 Runner（全部 API 经本地 jar javap + /tmp 端到端编译实证：Spring Boot 4.1.0 + Spring AI 2.0.0 + WebFlux + Java 21，`mvn clean compile` 通过）；各既有示例代码块补齐 package/import/构造器注入与支撑类型最小形态（`UserProfileService`/`SessionStore`/`SessionStatus`/`MemoryExtractionService`/`SessionArchiveService`/`RequestAudit`/`TaskCheckpoint`/`TaskCheckpointRepository`/`TaskRecordRepository`，原代码行逐字保留）。**实证修订一处（缺行补全）**：`Advisor` 接口继承 Spring 的 `Ordered`（javap 实证）——原四个 Advisor 类（TokenBudgetAdvisor/TaskStateAdvisor/UserContextStreamAdvisor/ContextCompressionAdvisor）均缺 `getOrder()` 实现，照抄编译不过，已逐一补上（返回 0，排在记忆 Advisor `DEFAULT_CHAT_MEMORY_PRECEDENCE_ORDER=-2147483448` 之后）。**待裁两处（技术层按原文保留、已加注）**：① §4.2 越权 prose"把 sessionId 换成 user-B-session-x"的攻击场景与"前缀构造把 userId 编进键里"（校验 2 自注）不自洽——该攻击要搭在 X-User-Id 未鉴权可伪造上才成立；本工程真正裸键直读面是 resume 接口，已给出整方法替换补校验（§4.2）；② §5.4 `ContextCompressionAdvisor` 第 3 步整体替换 instructions，把 `defaultSystem` 的人格消息一并换掉（教学示例从简）——已加边界注，未改原代码。**补全连带的两处形态说明**：① `TaskCheckpoint` 按本仓 record 惯例补全——原 `executeTask` 里的 `checkpoint.getLastCompletedStep()` 随之改为 record 访问器 `lastCompletedStep()`（record 无 getXxx() 形态，照原样调用编译不过）；② 多个 ChatClient Bean 并存（agentClient/summarizeClient）后，注入靠"构造参数名 = Bean 名"解析（Boot parent 默认 `-parameters`），涉及构造器参数名统一为 `agentClient`/`summarizeClient`，已在代码注释中标注。

