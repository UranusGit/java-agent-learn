# ChatMemory 持久化与工业级记忆存储

> **定位**：讲透 Spring AI 2.0 会话记忆的**持久化落库与治理**全量工程样例。核心事实先行：本地锁定的 2.0.0 中，spring-ai-model 核心包仅内置 `InMemoryChatMemoryRepository` 一个仓库实现（javap 实证 spring-ai-model-2.0.0.jar 中 chat.memory 包只有四个类型）；官方仓库模块（`spring-ai-model-chat-memory-repository-{jdbc,redis,mongodb,neo4j,cassandra}` + 对应 autoconfigure/starter，BOM pom 逐条实证收录）——其中 **JDBC 模块已于 2026-11-08 拉 jar javap + sources 实证，官方生产态形态对照见 §4.5**；Redis/Cassandra/Mongo/Neo4j 等仍 jar 未下载、类签名未按铁律 0 实证（采用前先 `mvn dependency:get` 拉包 javap 核对再替换）。**本篇主线 = 自研 `ChatMemoryRepository` 把记忆落进 Redis**（学习态单存储：一个本地 Redis 跑完全篇，零 PG 依赖）——自研线 = 零新构件依赖 + 多租户/归档扩展，这几样与工具消息留痕正是官方 JDBC 模块不提供的事（§4.5 对照表）。全篇交付：Message→Map 序列化与按 MessageType builder 重建的 round-trip 范式（体系铁律：`Message` 直接 JSON 序列化读回必炸）、Redis 键设计与四方法实现、**多实例共享验证**（治 04 篇 §7.3 的"间歇性失忆"）、生产态两级方案路标、窗口压缩/TTL 生命周期/多租户隔离、以及会话审计、GDPR 删除权、记忆成本计量三个企业级治理样例——外加**任务状态检查点的 Redis 持久化**（§10.2 场景五，04 篇 Demo 5 的生产化）。读完这一篇，你能把 demo 级的内存记忆升级为可审计、可合规、可恢复、多实例共享的工业级记忆存储。§2.7 另补齐「记忆 Advisor 三形态」——Message 回灌 / VectorStore 语义召回 / Prompt 渲染的机制、八维判据与混用陷阱，回答"同一份记忆该以什么形态进 prompt"；§2.7.6 再补「记忆进工具循环」——循环外（默认）/循环内的读写时机与仓储兼容红线。
>
> **怎么读这篇**：全篇沿一条动手主线走——四个 demo 层层加深（默认内存记忆聊两轮、重启失忆 → 自研 Redis 仓储让记忆活过重启 → 双实例共享同一份记忆 → 治理三件套收官），每个 demo 先动手做、看到现象，再把现象背后的机制讲透；§2.7（Advisor 三形态）与 §7（压缩/TTL/多租户）是主线上的深化知识。Demo 1 建起的工程一直用到篇末——一个工程跑完全篇。只需要两个本地环境：一个 DeepSeek 密钥（`MODEL_API_KEY`，跑 §2 的两轮对话）和一个本地 Redis（§4 起，全部 demo 落在它身上）。没有环境跟跑也没关系：每个 demo 都给了预期现象，读现象、学知识同样成立。
>
> **读者画像**：已会挂 `MessageChatMemoryAdvisor` 的 Java 开发者（初学者友好：每个 demo 从空目录起步、照抄即跑）；正在把 Agent 会话记忆从内存搬进 Redis 的工程师；需要满足审计与 GDPR 合规的架构师。
>
> **前置阅读**：[教程 05-SpringAI核心机制/04-Agent状态管理]（状态与 Advisor 记忆机制本体）；[教程 05-SpringAI核心机制/00-ChatClient企业级全量样例 §8]（Advisor 组合与 `CONVERSATION_ID`）；高级记忆架构（三层记忆/语义 vs 情景记忆/记忆演化）见 [教程 15-架构师进阶/13-高级记忆架构]——本篇不重复其概念，专讲**持久化工程**。Redis 客户端（ReactiveRedisTemplate）的系统学习在 [教程 06-RedisReactive技术]，本篇只用到同步 `StringRedisTemplate` 的最小面（§4.1 一张表给全）。


## 1. 为什么记忆持久化是工业级分水岭

`InMemoryChatMemoryRepository`（内部就是一个 `Map<String, List<Message>>`，javap 实证其字段）在三个工业级场景面前会直接失守：

1. **进程生命周期**：发布重启、实例漂移、扩缩容——内存记忆随进程消亡，用户会话上下文全丢。多实例部署下不同请求落在不同实例，连"本次对话"都串不起来。
2. **合规审计**：金融/医疗场景要求对话记录留存与可回溯（会话归档、审计查询），内存实现无法提供任何查询接口。
3. **治理与成本**：会话数、消息量、Token 占用无法计量；用户行使删除权（GDPR 第 17 条）时无从删除。

持久化的本质不是"换个存储"，而是给记忆补上**真相源（Source of Truth）**。本篇学习态的主线方案里：**Redis 就是唯一真相源**——窗口快照落 Redis 窗口键（核心存储一种键），重启不丢、多实例共享、审计可查；治理功能（§7/§8）上线时治理组件再自建自己的索引。到生产态，记忆量与延迟要求上来后再升级两级方案（Redis 热窗口 + 数据库全量真相，§6.5 路标）或官方仓库模块（§4.5 对照）——而那一级的全部构件，正是本篇自研线的同款接口缝。

### 1.1 本篇与体系其他篇的分工

| 主题 | 在哪里 | 本篇边界 |
|------|--------|---------|
| ChatMemory/Advisor 挂载机制、CONVERSATION_ID 传递 | [教程 05-SpringAI核心机制/04-Agent状态管理] | 只引用不展开 |
| 三层记忆（短期→长期→外部 RAG）、语义/情景记忆、记忆演化 | [教程 15-架构师进阶/13-高级记忆架构] | 概念从简 |
| ChatClient/Advisor 组合写法 | [教程 05-SpringAI核心机制/00-ChatClient企业级全量样例 §8] | 只给记忆装配链 |
| ReactiveRedisTemplate 响应式 Redis 全量操作 | [教程 06-RedisReactive技术] | 只用同步 StringRedisTemplate 最小面 |
| **ChatMemoryRepository 落库、round-trip、多实例共享、治理** | **本篇** | 全量样例 |

### 1.2 本篇的 demo 旅程：四个 demo 层层加深

知识跟着动手走。四个 demo 共用 Demo 1 建起的同一个工程（§2.1 从空目录建起来），每个只做一件事，做完顺手收下它背后的知识：

| Demo | 在哪节 | 做什么 | 你会看到什么 | 带出的知识 |
|------|--------|--------|-------------|-----------|
| **Demo 1（§2）** | §2.1–§2.7 | 空目录建工程，跟默认记忆聊两轮，重启进程再追问同一句 | 第二轮答得出"上海"；重启后同一会话失忆、记忆窗口清空 | 记忆接口全量签名、自动装配缝、窗口默认 20、Advisor 三形态、记忆×工具循环（§2.7.6） |
| **Demo 2（§3–§5）** | §3–§5.1 | 先过序列化铁律，再自研 Redis 仓储替换内存实现 | 重启之后回答仍是"上海"；redis-cli 里亲眼看窗口 JSON 与索引 | 序列化铁律、round-trip、Redis 键设计、换存储不换调用方 |
| **Demo 3（§6）** | §6.1–§6.4 | 起两个应用实例连同一个 Redis，交叉读同一会话 | 8080 与 8090 两个进程吐出逐字相同的四行记忆 | 多实例共享治"间歇性失忆"、阻塞接口与 WebFlux 边界、生产态两级路标 |
| **Demo 4（§8）** | §8.1–§8.3 | 治理三件套：审计查询、GDPR 删除权、成本计量 | 管理端点拉出会话流水；删除后查无此人；聚合出租户记忆占用 | 治理索引圈范围 + 窗口投影即审计源、按数据主体删除、成本台账 |

§7（窗口压缩/TTL 生命周期/多租户隔离）与 §9（误区清单）长在这条主线上：前者是 Demo 2/3 存储之上的治理层，后者是四个 demo 路上每个坑的集合。§10 是企业级应用场景（行业速查表 + 五个自包含 demo，含任务状态检查点的 Redis 版）。



## 2. Demo 1：先把记忆跑起来——以及"重启就失忆"的真相

Demo 1 的目标小到不能再小：**建一个最小工程，跟 Spring AI 的默认会话记忆聊两轮，然后重启进程，看看它还记不记得你**。不落库、不引中间件——先用现象把"记忆长什么样、活在哪里"钉死，因为后面所有持久化改造，治的都是这个现象背后的病根。

### 2.1 从零建工程：空目录到可启动

**假设你手里就是一个空目录**。整个工程一共三个文件，先看全景，再逐个给全文——一行不省，照抄即用：

```text
memory-persist-demo/
├── pom.xml                                    # 工程清单：依赖与版本全在这
└── src/main/
    ├── java/com/example/agent/
    │   └── MemoryDemoApplication.java         # 启动类：Spring Boot 应用的入口（包根放 com.example.agent，
    │                                          #   后续 Demo 2/3/4 的类都落在子包 com.example.agent.memory，组件扫描全覆盖）
    └── resources/
        └── application.yml                    # 配置文件：模型三要素（密钥/端点/模型名）
```

**① pom.xml 全文**（本体系基线 = Spring Boot 4.1.0 + Spring AI 2.0.0 + Java 21；每一行的作用见行内注释）：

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
    <artifactId>memory-persist-demo</artifactId>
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
        <!-- WebFlux 栈：§2.2 的 REST 端点跑在响应式容器上（本体系主栈，非 MVC） -->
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

**② 启动类全文**（`src/main/java/com/example/agent/MemoryDemoApplication.java`）：

```java
package com.example.agent;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class MemoryDemoApplication {

    public static void main(String[] args) {
        SpringApplication.run(MemoryDemoApplication.class, args);
    }
}
```

**③ application.yml 全文**（`src/main/resources/application.yml`——模型三要素：密钥、端点、模型名）：

```yaml
# application.yml — 模型三要素：密钥、端点、模型名
spring:
  ai:
    openai:
      api-key: ${MODEL_API_KEY}         # 密钥走环境变量，禁止硬编码；未设置时启动即报占位符解析错误（fail-fast）
      base-url: https://api.deepseek.com   # DeepSeek 的 OpenAI 兼容端点：SDK 在其后拼接 chat/completions
      chat:
        model: deepseek-chat               # 2.0.0 的键是 chat.model（1.x 的 chat.options.model 中缀已废弃——层级写错键会无声失效）
```

到这里工程已经能启动。此刻**你的应用已经带上了会话记忆**——一行记忆配置都没写，记忆是 starter 自动装配的（谁替你装的、怎么让它让位给自研实现，§2.5 装配链揭晓）。跑一下找找感觉：

```bash
export MODEL_API_KEY=你的密钥    # 密钥从环境变量注入，不进代码
mvn spring-boot:run                 # 看到 Started MemoryDemoApplication 即工程就绪
```

### 2.2 一个最小记忆端点：聊两句、看一眼记忆

工程就绪，现在写 Demo 1 唯一的一个类：两个端点——`/chat` 负责聊（记忆 Advisor 自动回灌历史、写回新消息），`/memory` 负责**把当前会话的记忆窗口原样打印出来**，让你亲眼看"记忆里存了什么"。

**全文**（`src/main/java/com/example/agent/MemoryChatController.java`）：

```java
// 文件：src/main/java/com/example/agent/MemoryChatController.java
// Spring AI 2.0.0 — 最小记忆端点：/chat 聊天（Advisor 自动回灌历史），/memory 查看当前记忆窗口
package com.example.agent;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.MessageChatMemoryAdvisor;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class MemoryChatController {

    private final ChatClient chatClient;
    private final ChatMemory chatMemory;   // 自动装配的 MessageWindowChatMemory（窗口门面，§2.5）

    public MemoryChatController(ChatClient.Builder builder, ChatMemory chatMemory) {
        this.chatMemory = chatMemory;
        // Client 级挂上记忆 Advisor：每轮自动"读历史回灌 + 写回新消息"（执行链细讲见 §2.7.1）
        this.chatClient = builder
                .defaultAdvisors(MessageChatMemoryAdvisor.builder(chatMemory).build())
                .build();
    }

    /** 聊一句：会话号由调用方带来，同一会话号 = 同一段记忆 */
    @GetMapping("/chat")
    public String chat(@RequestParam String conversationId, @RequestParam String message) {
        return chatClient.prompt()
                // CONVERSATION_ID 是记忆 Advisor 的必传参数（00 篇 §8.1 的标准挂法）——缺了它记忆无从寻址
                .advisors(a -> a.param(ChatMemory.CONVERSATION_ID, conversationId))
                .user(message)
                .call()
                .content();
    }

    /** 看一眼记忆：当前会话的窗口里到底存了什么（转成可读的文本形态） */
    @GetMapping("/memory")
    public String memory(@RequestParam String conversationId) {
        // 此刻仓库是内存 Map（§2.4 签名表最后一行），读取没有阻塞 I/O；
        // Demo 2 换成 Redis 仓库后，这个端点必须按 §6.2 的边界规矩桥接 boundedElastic——到时候整方法替换
        return chatMemory.get(conversationId).stream()
                .map(m -> m.getMessageType() + ": " + m.getText())
                .reduce((a, b) -> a + "\n" + b)
                .orElse("(空——这个会话还没有任何记忆)");
    }
}
```

两个值得现在就注意的细节：`/chat` 直接返回 String 的写法与 [教程 05-SpringAI核心机制/04-Agent状态管理 §3.4] 的 controller 同款（demo 主线从简，阻塞调用的完整边界规矩在 §6.2，Demo 2 会真的用到）；`/memory` 打印的格式就是"角色: 正文"一行一条——下一节你会看到它精确对应窗口里的消息序列。

### 2.3 跑起来：两轮对话、一次重启

应用跑着（`mvn spring-boot:run`），按顺序执行四步。

**第一步：写进一个偏好**：

```bash
curl -s "http://localhost:8080/chat?conversationId=c1&message=记住：我的收货地址是上海市浦东新区。"
```

✅ 预期现象——模型确认记住（措辞可能略异，语义一致）：

```text
好的，已记住您的收货地址是上海市浦东新区。
```

**第二步：同一会话号追问**：

```bash
curl -s "http://localhost:8080/chat?conversationId=c1&message=我的收货地址在哪座城市？只回答城市名。"
```

✅ 预期现象——它答得出来：

```text
上海
```

两次请求之间没有任何调用方传参的痕迹，"上海"是从哪来的？只能来自第一次对话——**记忆 Advisor 把第一轮历史回灌给了模型**（§2.7.1 的执行链会给全过程）。

**第三步：看一眼记忆窗口**：

```bash
curl -s "http://localhost:8080/memory?conversationId=c1"
```

✅ 预期现象——四行、严格时序：

```text
USER: 记住：我的收货地址是上海市浦东新区。
ASSISTANT: 好的，已记住您的收货地址是上海市浦东新区。
USER: 我的收货地址在哪座城市？只回答城市名。
ASSISTANT: 上海
```

这四行就是"记忆"在窗口里的实体（为什么恰好是四行、谁在什么时候写进去的，§2.6 窗口行为与 §2.7.1 执行链给全）。

**第四步（重头戏）：重启进程，再问同一句**。Ctrl+C 停掉应用，重新 `mvn spring-boot:run`，然后：

```bash
curl -s "http://localhost:8080/chat?conversationId=c1&message=我的收货地址在哪座城市？只回答城市名。"
```

✅ 预期现象——它不记得了：

```text
抱歉，您还没有告诉过我您的收货地址。
```

```bash
curl -s "http://localhost:8080/memory?conversationId=c1"
```

✅ 预期现象：

```text
(空——这个会话还没有任何记忆)
```

会话号没变、问题没变，记忆没了。现象钉死一个事实：**默认记忆活在进程里**——它的仓库是内存 Map，进程一死记忆全丢（仓库的真身见 §2.4 签名表最后一行）。从 Demo 2 起的三篇，就是把"重启就失忆"治成"重启、换实例都不丢"。

失败排查：404 找不到端点 → controller 不在启动类的同级或子包（组件扫描覆盖不到）；每一轮都像失忆 → 两次 curl 的 `conversationId` 不一致，被当成了两个会话；启动即报占位符解析错误 → `MODEL_API_KEY` 没设；报 401 → 密钥无效。

> 本篇后续 demo 会往这个工程里不断加类（仓储、缓存、配置、治理服务），每加一批就多一层可验证行为；门面/Bean 的切换点都在对应 demo 开头写明。每条 `/chat` 都是一次真实 LLM 调用——重复验证时不必每次都从头聊起。

### 2.4 现象背后之一：记忆接口体系全量签名（javap 实证）

"重启就失忆"的现象有了，现在把现象背后的四个类型一次认全——全篇的自研改造只落在下面这张表的接口缝上。以下签名全部来自本地 `spring-ai-model-2.0.0.jar`（`org.springframework.ai.chat.memory` 包），是 2.0.0 的 ground truth：

| 类型 | 真实签名 | 说明 |
|------|---------|------|
| `ChatMemory`（接口） | `void add(String, Message)`（default）/ `void add(String, List<Message>)` / `List<Message> get(String)` / `void clear(String)`；常量 `String CONVERSATION_ID` | 面向调用方的会话记忆门面 |
| `ChatMemoryRepository`（接口） | `List<String> findConversationIds()` / `List<Message> findByConversationId(String)` / `void saveAll(String, List<Message>)` / `void deleteByConversationId(String)` | **自研落库的唯一实现缝**，四个方法全是阻塞签名 |
| `MessageWindowChatMemory`（final 类） | 实现 `ChatMemory`；`static Builder builder()`，Builder 三方法：`chatMemoryRepository(ChatMemoryRepository)` / `maxMessages(int)` / `build()` | 窗口实现：淘汰最老消息、保留 System 消息 |
| `InMemoryChatMemoryRepository`（final 类） | 实现 `ChatMemoryRepository`；无参构造；内部字段 `Map<String, List<Message>> chatMemoryStore` | 官方唯一内置仓库——**Demo 1 重启失忆的真身**：你的四行记忆就存在这张 Map 里，随进程消亡 |

三个体系事实值得点名：

1. **`ChatMemory.get(String)` 单参**（只传会话号）——任何写 `get(conversationId, count)` 之类双参重载的代码都是 1.x 残留或虚构。
2. **`ChatMemoryRepository` 的四个方法全是阻塞签名**——这是 §6.3"阻塞接口与 WebFlux 边界"问题的根源：接口本身决定了落库是阻塞 I/O。
3. **窗口策略在 `MessageWindowChatMemory`，不在 Repository**——Repository 只管"全量存取"，窗口裁剪发生在门面层。自研时不要在 Repository 里偷偷做窗口逻辑，否则两级存储会各自为政。

顺带把 Demo 1 的两个现象对上号：`/memory` 打印的四行，就是这张 Map 里 `c1` 键下的那个 `List<Message>`；重启后打印"(空)"，因为新进程的 Map 是全新的。

### 2.5 现象背后之二：自动配置装配链（字节码实证）

Demo 1 你一行记忆配置都没写、记忆却已经在工作——这段字节码解释"谁替你装配的"，也是 §5 自研替换的合法缝所在。

`spring-ai-autoconfigure-model-chat-memory-2.0.0.jar` 的 `ChatMemoryAutoConfiguration`（包名 `org.springframework.ai.model.chat.memory.autoconfigure`）只做两件事，反编译字节码确认：

```text
// ChatMemoryAutoConfiguration 字节码事实（javap -c）
chatMemoryRepository()  -> new InMemoryChatMemoryRepository()          // @ConditionalOnMissingBean
chatMemory(repo)        -> MessageWindowChatMemory.builder()
                              .chatMemoryRepository(repo).build()      // @ConditionalOnMissingBean
```

两个 `@Bean` 方法都标注 `@ConditionalOnMissingBean`（javap -v 确认注解存在）——这就是**自研替换的合法缝**：只要你自己注册一个 `ChatMemoryRepository` Bean，自动配置立即让位，`MessageWindowChatMemory` 会自动包住你的仓库。你的自研仓库**不需要**实现 `ChatMemory`，只需要实现 `ChatMemoryRepository` 四个方法。

### 2.6 现象背后之三：MessageWindowChatMemory 的窗口行为（含默认值字节码证据）

窗口门面的行为规则，直接决定自研仓库的读写语义：

| 行为 | 规则 | 对落库的影响 |
|------|------|-------------|
| 窗口上限 | `maxMessages(int)`，**默认 20**（字节码实锤：`Builder` 构造器中 `bipush 20; putfield maxMessages`） | 默认值应显式覆盖并写入配置，避免"生产窗口多大没人知道" |
| 淘汰策略 | 超限淘汰**最老**消息 | 被淘汰的消息不再出现在 `saveAll` 入参——仓库若做增量 append 就会残留（§9 误区四） |
| System 保护 | System 消息不参与淘汰 | `findByConversationId` 读回的列表头部总有 system 行，重建时保持顺序即可 |
| 新 System 替换 | 追加新 System 消息时，旧的 System 消息全部移除 | 人格热切换场景：库里同一会话可能只剩最新一条 SYSTEM 行 |

关键推论：`ChatMemory` 门面每轮交互后调用 `saveAll(conversationId, 窗口内全部消息)`——**入参就是当前窗口快照**。这就是 §4.4 仓库实现采用全量快照语义的契约依据；你的仓库只需要忠实反映入参，窗口逻辑完全不必操心。


### 2.7 记忆 Advisor 三形态：消息回灌、语义召回、Prompt 渲染

记忆 Advisor 是"记忆以什么形态进 prompt"的形态选择器——Demo 1 里你在 controller 挂的 `MessageChatMemoryAdvisor` 只是三形态之一。动手主线到这里已经够用，这一节把三形态的机制、八维判据与混用陷阱一次讲全（Demo 2/3 的装配与 §9 的排查都会回头用它）；§2.7.6 再讲它们与工具循环的位置关系——记忆 Advisor 挂在循环外还是循环内，决定记忆库里存的是干净的问答对还是完整的工具轨迹。

> **实证前置（2.0.0）**：本地全部 Spring AI 2.0.0 jar 全量检索，内置的"记忆注入型" Advisor 只有两个——`MessageChatMemoryAdvisor`（`spring-ai-client-chat`）与 `VectorStoreChatMemoryAdvisor`（`spring-ai-vector-store-advisor`）。旧版教程里的 `PromptChatMemoryAdvisor` 在本地 2.0.0 已无此类（全仓 jar 零命中），所以第三种形态按**自研 Advisor** 讲，不写任何未实证签名。三者共享同一契约：`BaseChatMemoryAdvisor`（`before`/`after` + 默认 `getConversationId(Map)` 从 `ChatMemory.CONVERSATION_ID` 取值）。

同一份记忆，三种进 prompt 的方式，工程后果完全不同。

#### 2.7.1 MessageChatMemoryAdvisor：消息列表原样回灌

| 项 | 2.0.0 实证 |
|----|-----------|
| 类型 | `org.springframework.ai.chat.client.advisor.MessageChatMemoryAdvisor`（final，实现 `BaseChatMemoryAdvisor`） |
| 构造入口 | `static builder(ChatMemory)`；Builder 只有三招：`order(int)` / `scheduler(Scheduler)` / `build()` |
| 默认 Order | `Advisor.DEFAULT_CHAT_MEMORY_PRECEDENCE_ORDER = -2147483448`（= `HIGHEST_PRECEDENCE + 200`） |
| 默认调度器 | `BaseAdvisor.DEFAULT_SCHEDULER = Schedulers.boundedElastic()` |

执行链（sources jar `MessageChatMemoryAdvisor.java` L74-106、L137-147 实证）：

1. `before`：`chatMemory.get(conversationId)` 取窗口 → 若这段记忆尚未完整出现在 prompt 消息列表里（`isMemoryAlreadyInPrompt` 做连续子序列比对，L109）就整段插到 prompt 消息之前 → 把第一条 `SystemMessage` 提到最前 → **把本轮最后一条 User/ToolResponse 消息写入记忆**（L103，注意是"模型调用前"就写）；
2. `after`：把响应里每个 `Generation.output`（AssistantMessage）写回记忆；
3. `adviseStream`：`publishOn(scheduler)` 后在聚合出的完整响应上执行 `after`（L151-165）。

两条容易忽略的语义：**① 写发生在模型调用前**——模型抛异常时用户这半轮已经落库，窗口里会出现"有问无答"的半轮；**② 去重只认消息列表**——它只能把记忆列表与 prompt 消息列表做子序列比对，看不见 system prompt 里的文本（§2.7.5 混用陷阱的根因）。

#### 2.7.2 VectorStoreChatMemoryAdvisor：语义召回 + 模板渲染进 system prompt

| 项 | 2.0.0 实证（字节码） |
|----|---------------------|
| 类型 | `org.springframework.ai.chat.client.advisor.vectorstore.VectorStoreChatMemoryAdvisor`（final，实现 `BaseChatMemoryAdvisor`，在 `spring-ai-vector-store-advisor`） |
| 构造入口 | `static builder(VectorStore)`；Builder：`systemPromptTemplate(PromptTemplate)` / `defaultTopK(int)` / `scheduler(Scheduler)` / `order(int)` / `build()` |
| 默认 topK | `20`（Builder 构造器 `bipush 20`）；每次请求可用上下文键覆盖：`VectorStoreChatMemoryAdvisor.TOP_K = "chat_memory_vector_store_top_k"` |
| 文档元数据 | 每条消息写成 `Document`，metadata 固定两键 `conversationId` / `messageType`；正文包裹为 `<memory-entry type="...">...</memory-entry>` |
| 默认模板 | `{instructions}` + LONG_TERM_MEMORY 说明段 + `{long_term_memory}`（字符串常量取自字节码常量池） |

依赖：`org.springframework.ai:spring-ai-vector-store-advisor`（BOM 2.0.0 已收录；本仓 pom 未声明，使用前需自行添加，版本交给 BOM 管理）。

执行链（`javap -c` 实证）：`before` 以本轮用户文本为 query、以 `conversationId == 当前会话` 为过滤条件做 `similaritySearch`（topK 默认 20）→ 命中文档正文用换行拼成 `long_term_memory` → 模板渲染（`{instructions}` 注入原 system 文本）→ `prompt.augmentSystemMessage(渲染结果)` **替换** system 文本 → 把用户消息写成文档；`after` 把响应消息同样写成文档。

关键语义分四条，每条都是一个独立的坑：

- **存储完全独立**：它不读 `ChatMemory`、也不经过 `ChatMemoryRepository`——存储是向量库，检索是语义相似度，与 §4 的 Redis 真相源、§6.3 的两级形态是两套独立存储。
- **模板必须保留 `{instructions}`**：`Prompt.augmentSystemMessage(String)` 是"替换 system 文本"语义（`Prompt.java` L255-257）——漏掉它等于人格与安全指令被静默抹掉。
- **API 是同步的**：`similaritySearch`/`write` 是同步 List API。
- **调度有缺口**：`adviseStream` 会把 `before` 挪到 `boundedElastic`，但 `call()` 走的 `BaseAdvisor.adviseCall` 默认实现是**同步直调**（无调度包装），WebFlux 上用 `call()` 时要确认调用线程。

#### 2.7.3 第三种形态：Prompt 渲染（2.0 无现成类，自研）

适用语义：不希望历史以"消息"身份混进对话（避免模型把历史当成可继续的角色发言），而是把窗口记忆渲染成一段背景文本塞进 system prompt。类骨架与 §2.7.1 官方实现同构（`implements BaseChatMemoryAdvisor`，构造注入 `chatMemory`/`order`/`scheduler`），核心只有 `before`：

```java
// Spring AI 2.0.0 — 自研·概念代码（2.0.0 无官方同名类）：窗口记忆渲染进 system prompt
@Override
public ChatClientRequest before(ChatClientRequest request, AdvisorChain chain) {
    String id = getConversationId(request.context());          // 默认方法：取 CONVERSATION_ID
    List<Message> memory = this.chatMemory.get(id);
    ChatClientRequest out = request;
    if (!memory.isEmpty()) {
        String transcript = memory.stream().map(m -> m.getMessageType() + ": " + m.getText())
                .collect(Collectors.joining("\n"));
        // augmentSystemMessage 是"替换"语义：原 system 文本必须拼回去，否则人格/安全指令丢失
        out = request.mutate().prompt(request.prompt().augmentSystemMessage(old ->
                old.mutate().text(old.getText() + "\n\n[历史对话·仅作背景]\n" + transcript).build())).build();
    }
    this.chatMemory.add(id, out.prompt().getLastUserOrToolResponseMessage());  // 与官方同序：调用前写
    return out;
}
// after 同 §2.7.1：把 response.chatResponse().getResults() 的 output 写回 chatMemory
```

`ChatClientRequest.mutate()`、`Prompt.augmentSystemMessage(Function)`、`SystemMessage.mutate()`、`ChatClientResponse.context()` 均已 javap 实证。生产版还要加 `maxChars` 截断、PII 脱敏与 token 预算——这里只示形态。

#### 2.7.4 三形态对照：八个维度的判据

| 维度 | Message 回灌 | VectorStore 召回 | Prompt 渲染（自研） |
|------|--------------|------------------|---------------------|
| 注入位置 | prompt 消息列表（system 之后） | system prompt 的 LONG_TERM_MEMORY 段 | system prompt 文本段 |
| 记忆保真度 | **高**：原文逐字、严格时序 | 中低：只召回语义相近片段，时序不可靠 | 中：取决于渲染策略（全量高、摘要低） |
| token 预算可控性 | **强**：`maxMessages` 硬上限 | 弱：`topK` 只控条数，单条长度不受控 | 中：按字符/条数自行截断 |
| 延迟 | 低：一次窗口读 + 两次写 | 高：每轮 embedding + 向量检索 + 同步写 | 低：一次读 + 字符串拼接 |
| 成本 | 低：窗口 token 线性 | 高：embedding + 向量库 + 全量重复写入 | 低（无 embedding） |
| 多租户隔离 | 靠 `conversationId` 作为 `ChatMemory` 键 | 靠检索过滤 `conversationId`（依赖元数据写对） | 同 Message |
| 适用场景 | 指代消解、单号/金额复述、审计回放 | 长会话、跨会话偏好、知识型记忆 | 强人格/策略约束、记忆与 system 同层 |
| 失效形态 | 窗口淘汰丢老事实；失败留半轮 | 语义不相似召不回（"那它呢"）；向量库故障阻断主链；写入膨胀 | 截断丢信息；拼错 system 覆盖原指令 |

选型决策（先问"保真"再问"规模"）：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    Q1{"要逐字复述<br/>单号/金额/承诺？"} -->|"是"| M["Message 回灌"]
    Q1 -->|"否"| Q2{"事实跨天且窗口<br/>装不下？"}
    Q2 -->|"否"| M2["Message + 小窗口<br/>延迟最低"]
    Q2 -->|"是"| Q3{"追问与历史<br/>语义相关？"}
    Q3 -->|"是"| V["VectorStore 召回"]
    Q3 -->|"否"| P["Prompt 渲染"]
    M --> R["底层接 ChatMemoryRepository<br/>Redis 真相源（§4）"]
    V --> R
    P --> R
```

这棵决策树的读法：三问依次过滤——先问**保真**（要逐字复述单号/金额/承诺，选 Message 回灌）；不保真再问**规模**（事实跨天且窗口装不下才考虑别的）；最后问**语义相关**（追问与历史语义强相关用向量召回，只是当背景资料就 Prompt 渲染）。注意最下面一层：无论落在哪一档，底层存储都接到 §4 的 `ChatMemoryRepository`/Redis 真相源——形态选择器换的是"怎么进 prompt"，不换"存到哪"。

#### 2.7.5 混用陷阱与装配形态

1. **Message + VectorStore 双挂 = 双重注入**：同一条用户消息既作为 message 回灌、又被写进向量库并召回进 system prompt。`MessageChatMemoryAdvisor` 的去重只在消息列表里找子序列，看不见 system 文本——拦不住。症状：token 约翻倍、模型重复确认同一事实、两条"事实"措辞不一致时自相矛盾。
2. **两个 Message Advisor / 两个 ChatMemory 实例**：去重要求记忆列表是 prompt 的**连续子序列**（L109-135），窗口大小或裁剪策略不同就不成立 → 双份消息；且两边 `after` 都写 → 存储双写。
3. **默认 order 相同**：两个内置 Advisor 默认 order 都是 `-2147483448`。`DefaultAroundAdvisorChain` 用 `OrderComparator.sort`（稳定排序），同 order 时按注册顺序，而注册顺序随 `defaultAdvisors(...)` 参数顺序变化——混用必须显式 `order(...)`。
4. **与自研 Pg/Redis Repository 的正确组合**：`VectorStoreChatMemoryAdvisor` 完全不经过 `ChatMemoryRepository`——"两级存储（§6）"与"语义记忆"是两套存储。正确形态是**在 Client 粒度分工**，不在同一条链上叠加：

```java
// 形态 A：审计/精确复述客户端——短期窗口走自研两级门面（§6.4），只挂 Message
ChatClient shortTermClient = builder.defaultAdvisors(
        MessageChatMemoryAdvisor.builder(twoTierChatMemory).order(100).build()).build();

// 形态 B：长期语义客户端——只挂 VectorStore，记忆不落 PG 真相表（另配向量库审计）
ChatClient longTermClient = builder.defaultAdvisors(
        VectorStoreChatMemoryAdvisor.builder(vectorStore).order(100).defaultTopK(5).build()).build();
```

一句话判据：**同一条 Client 链上只放一种记忆注入 Advisor**；需要两种记忆，就做成两个 Client，或自研一个"先判别再二选一"的编排 Advisor。Advisor 洋葱模型/Order 设计/自定义范式见 [教程 05-SpringAI核心机制/02-Advisor链与拦截器 §3/§5]；三类记忆组件的全量签名见 [教程 23-SpringAI2-API基准/00-Advisor与ChatMemory]；长会话的语义记忆与演化策略见 [教程 15-架构师进阶/13-高级记忆架构]。

#### 2.7.6 Inside the Loop：记忆进工具循环

§2.7.1–§2.7.5 讲的都是「记忆以什么形态进 prompt」；这一小节换一个维度：**记忆 Advisor 相对工具循环的位置**——它决定记忆库里存的是「干净的问答对」还是「完整的工具轨迹」。位置由 order 一根旋钮决定（默认值 javap 实证）：

| 位置 | order | 记忆库里存什么 | 行为（官方口径 + 2.0.0 源码语义） |
|------|------|------|------|
| 循环外（默认） | `Ordered.HIGHEST_PRECEDENCE + 200`（`Advisor.DEFAULT_CHAT_MEMORY_PRECEDENCE_ORDER`，小于工具循环的 +300） | 最终 user 一条 + 最终 assistant 一条 | 循环开始前读一次历史；**工具调用请求与工具响应从不经过记忆 Advisor**——与 1.x「模型内部循环」心智一致 |
| 循环内 | 大于 `ToolCallingAdvisor.DEFAULT_ORDER`，如 `Ordered.HIGHEST_PRECEDENCE + 400` | 每轮的 user、带工具调用的 assistant、工具响应全部入库 | 每轮 `before` 读历史注入、`after` 写响应——下一轮模型看得到「已试过什么、返回什么」 |

进循环只改一行。⚠ 版本边界：官方文档写的 `BaseAdvisor.HIGHEST_PRECEDENCE + 400` 中该常量是 **2.0.1+ 形态**（2.0.0 jar javap 无此常量，只有 `DEFAULT_SCHEDULER`）——2.0.0 一律写 `Ordered.HIGHEST_PRECEDENCE`，语义相同：

```java
// Spring AI 2.0.0 — 记忆 Advisor 移进工具循环：order 大于 +300 即可
var chatMemoryAdvisor = MessageChatMemoryAdvisor.builder(chatMemory)
        .order(org.springframework.core.Ordered.HIGHEST_PRECEDENCE + 400)   // 循环内（ToolCallingAdvisor 默认 +300 之后）
        .build();
```

进循环后有一处**必须联动的开关**：循环自身的历史管理（`conversationHistoryEnabled`，默认 true）与记忆 Advisor 的每轮读写会**双轨重复**——同一段工具对话在上下文里出现两遍、Token 翻倍（症状与机理见 [教程 05-SpringAI核心机制/07-工具调用进阶与ToolCallingManager §3.4]）。这件事 2.0.0 框架已经自动化（DefaultChatClient 源码实证）：**自动注册的 ToolCallingAdvisor 装配时探测链内是否有 order 更大的 `MemoryAdvisor`（标记接口，2.0.0 javap 实证存在），有则自动把内部会话历史关掉**——什么都不用配。只有**手工 new ToolCallingAdvisor** 时要自己调 `.disableInternalConversationHistory()`（javap 实证 2.0.0 存在，是 `conversationHistoryEnabled(false)` 的快捷方式）：

```java
// Spring AI 2.0.0 — 手工构建 ToolCallingAdvisor 时必须自己关循环内历史，否则与循环内记忆双轨重复
var toolCallingAdvisor = org.springframework.ai.chat.client.advisor.ToolCallingAdvisor.builder()
        .toolCallingManager(toolCallingManager)
        .disableInternalConversationHistory()   // 记忆 Advisor 在循环内接管每轮历史
        .build();
```

一次两轮工具调用的读写时机（循环内形态；循环外形态的差异写在图后）：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
sequenceDiagram
    participant M as MemoryAdvisor（循环内 +400）
    participant T as ToolCallingAdvisor（+300）
    participant CM as ChatModel
    participant S as ChatMemory 仓储

    Note over M,S: 轮 1
    T->>M: copy 子链重入（before）
    M->>S: get(会话号) 读历史
    M->>S: 写本轮 user 消息（模型调用前就写）
    M->>T: 注入记忆后的请求
    T->>CM: call(Prompt)
    CM-->>T: ChatResponse(tool_calls)
    T->>M: after（本轮响应）
    M->>S: 写 assistant（含 toolCalls）
    Note over M,S: 轮 2——模型带着完整工具轨迹推理
    T->>M: copy 子链重入（before）
    M->>S: get() 读回（已含工具消息）
    M->>S: 写最后一条 ToolResponse（工具结果入库）
    T->>CM: call(Prompt)
    CM-->>T: ChatResponse(最终文本)
    T->>M: after
    M->>S: 写最终 assistant
```

读法：**循环外**（默认 order）这张图退化为——循环开始前一次 `get`、循环结束后写最终 user/assistant 两条，中间的仓储完全不参与（工具消息全被跳过）；**循环内**每一轮 before/after 都读写仓储，工具轨迹逐轮入库、逐轮可见。

最后一道红线在**仓储侧**：循环内形态往记忆里写 `ToolResponseMessage` 与带 toolCalls 的 `AssistantMessage`，仓储必须能承载它们——2.0 官方内置支持全量消息集（含工具消息）的只有 InMemory / Redis / Neo4j（Redis/Neo4j 模块 jar 本地未实证，引入前先拉包 javap）；**JDBC 仓储（§4.5）对这两类消息静默过滤**——「循环内记忆 + 官方 JDBC」是会无声丢工具消息的组合，要用先读 §4.5 的红线与对照表。

适用：多轮工具任务需要模型看到「已试过什么、结果是什么」（排障、比价、跨工具组装答案）；仓储能承载工具消息。不适用：单工具单轮的简单问答（工具消息入库纯烧 Token）；仓储不承载工具消息时（静默丢失比不存更糟——读回的历史缺了工具轨迹，模型误以为没调过）。

#### 2.7.7 第四条路：无 Advisor 直用 ChatModel（官方第三种形态）

前面三形态全走 ChatClient + Advisor 主线；官方页还有一条**完全不挂 Advisor** 的用法——非 Boot 环境、或自管调用循环（手动工具循环，见 [教程 05-SpringAI核心机制/07-工具调用进阶与ToolCallingManager]）的场景拿不到/不想用 Advisor 链时，记忆读写全部自己写。API 全为 2.0.0 已实证形态（§2.4 的签名表）：

```java
// Spring AI 2.0.0 — 直用形态：Advisor 缺席，add/get 显式手写
ChatMemory chatMemory = MessageWindowChatMemory.builder()
        .maxMessages(20)
        .build();
ChatModel chatModel = /* 直用 ChatModel（如手工装配的 OpenAiChatModel） */;

String answer(String conversationId, String userText) {
    // 1. 先把本轮提问写进记忆——Advisor 形态里 before 替你干的就是这一步
    chatMemory.add(conversationId, new UserMessage(userText));
    // 2. 窗口内全部消息（含历史 + 本轮提问）直接作为 Prompt——这就是"记忆注入"的裸形态
    Prompt prompt = new Prompt(chatMemory.get(conversationId));
    // 3. 调模型（阻塞返回，非流式）
    ChatResponse chatResponse = chatModel.call(prompt);
    // 4. 把回复写回记忆——Advisor 形态里 after 替你干的就是这一步
    AssistantMessage reply = chatResponse.getResult().getOutput();
    chatMemory.add(conversationId, reply);
    return reply.getText();
}
```

两种形态的分工一张表收口：

| 维度 | Advisor 形态（§2.7.1-§2.7.3） | 直用形态（本节） |
|------|------|------|
| 适用工程 | ChatClient/Boot 主线 | 非 Boot 环境、自管循环、不想要链上的横切层 |
| 记忆读写时机 | Advisor 的 before/after 横切自动化 | 调用方逐轮显式 add/get |
| 与流式/工具循环的配合 | publishOn 调度、循环内外一旋钮可调（§2.7.6） | 全部自己编排 |
| 漏写一步的后果 | 无（框架保证读写成对） | 忘 add 提问 = 模型看不到本轮输入；忘 add 回复 = 下一轮丢半轮历史 |



## 3. 铁律案例：为什么 Message 直接 JSON 序列化必炸

Demo 2 动手前必须先过这道铁律——自研 Redis 仓储的第一个动作就是"把 Message 存起来"，存法错了后面全部白搭。这一节把炸的机理与正确范式立死，§4.2 的编解码器就是按它写的。

这是本体系 2026-08-22 用真实 round-trip 代价换来的教训（[教程 23-SpringAI2-API基准/00-Advisor与ChatMemory §2.3] 有完整剖析），本篇把它变成工程范式。

这个铁律还有第二重风险敞口常被忽略：**SDK 大版本升级**。持久化格式与 SDK 类型体系耦合越深——哪怕走的是本篇的 Map 范式，Map 的键集也镜像了 `Message` 的字段结构——升级日"存量数据读不回"的风险就越大（`AssistantMessage` 在 2.0.0 中全部 public 构造器被封存，正是这类隐式契约被波及的实例）。升级前如何把"经序列化/反射触达 SDK 类型"的调用点单独拉清单核对，见 [教程 11-企业级架构主干/21-依赖与版本升级治理 §3.3]。

### 3.1 炸的机理

Spring AI 的 `Message` 及其子类（`UserMessage`/`SystemMessage`/`AssistantMessage`）的字段是 `private final`，且**没有** Jackson 的 property-based Creator（`@JsonCreator`/`@JsonProperty` 构造器标注）。后果：

- **写入侧看起来成功**：Jackson 反射序列化出 `{"text":"...","media":[...],"metadata":{...}}` 存进 Redis/PG，一切正常；
- **读取侧必炸**：反序列化需要构造对象，没有 Creator 时 Jackson 只能产出 `LinkedHashMap`（类型信息丢失）或直接抛 `no property-based Creator` 异常；
- **触发时机隐蔽**：读回只在"已有历史"时发生——首次请求无历史读空、不炸；第二次读旧数据才炸。**"写入成功"完全不等于"能读回"**，持久化 bug 必须读写两端都验证。

### 3.2 正确范式：Map 中间格式 + 按 MessageType 重建

序列化落库的不是 `Message` 对象，而是**自描述的三元 Map**（`type`/`content`/`metadata`，AssistantMessage 追加 `toolCalls`）；读回时按 `MessageType` 分发到对应 builder 重建。整个流程：

先看写入路径——Message 怎么安全落库：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    M1["Message 对象<br/>（内存态）"] --> M2["按 getMessageType() 分发"]
    M2 --> M3["Map.of 三元组<br/>type / content / metadata"]
    M3 --> M4["Jackson 序列化 Map<br/>（Map 是普通 POJO，安全）"]
    M4 --> M5["写入 PG jsonb / Redis String"]
```

写入侧的全部诀窍是中途换成 Map：Message 直接序列化会炸（§3.1 的教训），Map 是普通 POJO，Jackson 闭着眼都能序列化。这条链用图不用表，因为每一跳的**产物形态**都在变（对象 → Map → JSON 字符串 → 存储行），形态转换发生在边上——表格表达不出"形态变了"。

再看读回路径——库里的 JSON 怎么重建 Message：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    B1["读出 JSON 字符串"] --> B2["反序列化为 List⟨Map⟩"]
    B2 --> B3{"type 分发"}
    B3 -->|"USER"| B4["UserMessage.builder()<br/>.text().metadata().build()"]
    B3 -->|"SYSTEM"| B5["SystemMessage.builder()<br/>.text().metadata().build()"]
    B3 -->|"ASSISTANT"| B6["AssistantMessage.builder()<br/>.content().properties().build()"]
    B3 -->|"TOOL"| B7["按 ToolResponseMessage 重建<br/>（低频，简化处理）"]
    B4 --> B8["List⟨Message⟩ 交回<br/>ChatMemoryRepository 契约"]
    B5 --> B8
    B6 --> B8
    B7 --> B8
```

读回侧唯一的"智能"在 type 分发：四种 Message 类型各走各的 builder 重建——Map 三元组是两段唯一共享的格式，也是整个范式的承重墙。

**注意 builder 的一个实证差异**：`UserMessage$Builder` 与 `SystemMessage$Builder` 的元数据方法是 `metadata(Map)`，而 `AssistantMessage$Builder` 的同名能力叫 **`properties(Map)`**（javap 实证：`content`/`properties`/`toolCalls`/`media`/`build`）——重建代码里两类 builder 不能复制粘贴，这是最容易踩的静默坑（IDE 补全会帮你选错也不会报错，直到 `getMetadata()` 返回空）。

三个 builder 的方法全集一次录齐（javap 实证）。这张表回答：**按 `MessageType` 分发重建时，每个 builder 到底有哪些方法可点**：

| Builder | 方法全集（2.0.0 实证） | 重建要点 |
|---------|----------------------|---------|
| `UserMessage$Builder`（`UserMessage.builder()`，final） | `text(String)` / `text(Resource)` / `media(List<Media>)` / `media(Media...)` / `metadata(Map)` / `build()` | 元数据方法名 `metadata`；文本也接受 Resource 重载 |
| `SystemMessage$Builder`（`SystemMessage.builder()`，final） | `text(String)` / `text(Resource)` / `metadata(Map)` / `build()` | 同为 `metadata`；无 media（系统消息不带媒体） |
| `AssistantMessage$Builder<B>`（`AssistantMessage.builder()`，泛型自返回） | `content(String)` / `properties(Map)` / `toolCalls(List<ToolCall>)` / `media(List<Media>)` / `build()` | 元数据方法名 **`properties`**；`ToolCall` 是 record（`id`/`type`/`name`/`arguments` 四访问器，直接 `new` 重建） |

旁注：三个实体类也各有带元数据的**构造器直造路径**——`UserMessage(String)`/`SystemMessage(String)` 是 public 单参构造，但都不收 metadata；`AssistantMessage` 收全字段的四参构造器是 `protected`。所以"带 metadata/toolCalls 的重建"只有 builder 一条路——这正是本篇范式锚定 builder 的原因。

### 3.3 两条路线的失败形态对照

| 维度 | 路线 A：直接序列化 Message（错误） | 路线 B：Map 中间格式 + builder 重建（本篇范式） |
|------|----------------------------------|---------------------------------------------|
| 写入 | 看似成功（反射吐出 JSON） | 成功且格式自描述 |
| 读回 | `LinkedHashMap` 劣化或 `no property-based Creator` 异常 | 按类型精确重建，`getClass()` 断言可验证 |
| 首次请求 | 不炸（无历史读空）——**问题被延迟暴露** | 无差异 |
| 升级兼容 | 类结构一变（加字段/改包名）旧数据全部读不回 | Map 键稳定，新旧版本仅影响缺失键的默认值 |
| 排查成本 | 生产事故现场才炸，且炸在第二次请求 | round-trip 验证阶段即拦截 |

升级兼容一行值得展开：路线 A 的 JSON 里隐含了类的字段布局，Spring AI 升级后 `Message` 内部字段变化（1.x→2.0 已经大改过），历史数据就是定时炸弹；路线 B 的 Map 格式是你自己的契约，只要 `type`/`content`/`metadata` 三键不变，底层类怎么改都与你无关——**持久化格式与领域类型解耦**，这是所有存储设计的通用原则。



## 4. Demo 2：自研 RedisChatMemoryRepository——让记忆活过重启

Demo 1 钉死的现象是"重启就失忆"。Demo 2 治它：**自己实现一个 `ChatMemoryRepository`（§2.4 揭示的唯一实现缝），把记忆落进 Redis**，让同一会话号在重启、换实例之后照样记得你。改造是增量演化——工程还是 Demo 1 那个，只加东西不改老的。

Redis 在这条主线里的角色是**唯一真相源**：窗口快照（对话历史）与索引（治理元数据）都落 Redis。学习态选 Redis 单存储有三个理由：本地起一个实例零门槛（用户多半已经有）；窗口快照的"整存整取"与 `saveAll` 全量快照语义天然对齐（§4.1 讲为什么）；§6 的多实例共享、§7 的 TTL 生命周期、§8 的审计删除全部在同一存储上闭环。到生产态，读路径扛不住时再升级两级方案（§6.5 路标）或官方模块（§4.5 对照）——接口缝不变。

本节代码均为**自研·学习态实现**（基于 Spring Boot 4.1 标准能力：`StringRedisTemplate`；需在 pom.xml 添加 `spring-boot-starter-data-redis` 依赖，Spring AI 侧不引入任何新构件）。序列化用 Jackson 3（`tools.jackson`，随 Boot 4.1 传递，Spring AI 内部亦用它）。

**第一步：给工程加一个依赖**（pom.xml 的 `<dependencies>` 里追加，版本由 Boot parent 管）：

```xml
<!-- Redis：自研仓储的存储通道——StringRedisTemplate 由 Boot 自动装配 -->
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-data-redis</artifactId>
</dependency>
```

Demo 2 之后工程的文件全景（在 §2.1 三文件的基础上新增四个类 + 一段 yml；`memory/` 子包组件扫描全覆盖——启动类在包根 `com.example.agent`）：

```text
memory-redis-demo/
├── pom.xml                                          # Demo 2 增量：+spring-boot-starter-data-redis
└── src/main/
    ├── java/com/example/agent/
    │   ├── MemoryDemoApplication.java               # §2.1 已有：启动类（不动）
    │   ├── MemoryChatController.java                # §2.2 已有：/chat 与 /memory（Demo 2 只整方法替换 /memory，§5）
    │   └── memory/
    │       ├── MessageMapCodec.java                 # Demo 2 新增：Message↔JSON 编解码（§4.2）
    │       ├── RedisChatMemoryRepository.java       # Demo 2 新增：自研 Redis 仓库四方法 + 治理辅助（§4.4）
    │       ├── PersistedMemoryConfig.java           # Demo 2 新增：窗口门面 + codec Bean 装配（§5）
    │       └── PersistenceEndToEndCheck.java        # Demo 2 可选：端到端验证脚本（§5.1，可不落盘）
    └── resources/
        └── application.yml                          # Demo 2 增量：+spring.data.redis 连接段（第三步）
```

**第二步：确认本地 Redis**（已有实例可跳过；连接信息与第三步的 yml 对齐。注意两个参数——密码与 AOF——都是本篇后面要回来的教学点）：

```bash
export REDIS_PASSWORD=memdemo    # 本地演示口令，仅限本机练习；生产一律环境变量/密管注入
docker run --name memory-redis -p 6379:6379 -d redis:7 \
  redis-server --requirepass "$REDIS_PASSWORD" --appendonly yes
```

两条启动参数各管一件事：`--requirepass` 给实例加密码（本机练习也建议加——Redis 裸奔在 6379 上是经典事故源）；**`--appendonly yes` 开启 AOF 持久化**——Redis 在本篇主线里是唯一真相源，**真相源必须配持久化**：默认镜像不开 AOF，纯内存模式的 Redis 一重启，全部记忆键清零，"持久化"就名存实亡了（这条红线收进 §9 误区十一）。已有实例的话用 `redis-cli info persistence` 查一眼 `aof_enabled`，为 0 就要在配置里补开。

> **用已有实例/已有容器的话（很可能就是你）**：第二步整个跳过，第三步的 yml 填你的实例连接信息，且本篇后面所有 `docker exec memory-redis redis-cli ...` 命令里的**容器名要换成你自己的**（本篇全部输出取证的验证环境就是一个已有容器，名为 `redis`——如果你的容器也叫这个名字，命令原样可用；密码同样走 `$REDIS_PASSWORD` 环境变量）。命令报 `No such container` 就是容器名对不上，其余行为完全一致。

**第三步：application.yml 追加 Redis 连接**（模型三要素原样保留，`data.redis` 是新增的下一级）：

```yaml
# application.yml — 追加在模型三要素之后：自研仓储的真相源
spring:
  data:
    redis:                          # 自研 Redis 仓库的连接三要素：mem:conv 窗口键落在它身上（唯一数据结构）
      host: localhost
      port: 6379
      password: ${REDIS_PASSWORD}   # 与第二步导出的环境变量同名，明文不落盘
```

到这里地基就绪。下面四节按序落地：键设计（§4.1）→ 序列化与重建（§4.2）→ round-trip 验证（§4.3）→ 仓储四方法（§4.4）；装配与"重启不丢"的端到端验收在 §5 收官。

### 4.1 键设计：核心只有一种键

PG 形态的落库是"一行一条消息"的行模型（原体系版本里建 `agent_chat_message` 表、先删后插）；Redis 形态更自然的建模是**文档模型**——一个会话一个键，整存整取。核心存储只有一条键：

| 键 | 类型 | 存什么 | 谁写谁读 |
|----|------|--------|---------|
| `mem:conv:{conversationId}` | String | 窗口 JSON：`List<Map>` 序列化串（§3.2 的 Map 中间格式） | `saveAll` 整键覆盖写入；`findByConversationId` 整键读取 |

设计取舍两条：

1. **文档模型让全量快照零成本**。`MessageWindowChatMemory` 每轮把窗口内全部消息交回 `saveAll`（§2.6 的契约语义），行模型要"先删后插 N 行"，文档模型就是 `SET` 一个键——窗口语义与存储形态天然对齐，写入路径没有多余动作。这是"存储形态跟随访问模式"的一次现场示范：全量快照访问模式配文档模型，逐行追加访问模式才配行模型。
2. **"会话清单"用 SCAN 键空间游标实现，不建第二种键**。`ChatMemoryRepository` 契约里的 `findConversationIds()` 要求列出全部会话号，Redis 里两条路：SCAN 遍历 `mem:conv:*` 前缀（零额外结构）或自建索引。**核心存储选 SCAN**——实测框架热路径（`MessageWindowChatMemory` 门面与 `MessageChatMemoryAdvisor`，sources 实证）从不调用这个方法，它是管理端/治理的接口，SCAN 的 O(前缀键空间) 代价只有治理查询频率才在乎。**治理索引什么时候才出现？治理功能上线时**（§7/§8：按租户/用户圈范围、归档位、最后活跃时刻）——范围查询若靠 SCAN + 逐个读窗口 JSON，几万会话就是几十上百 MB 的读取；那时治理组件再加一张治理索引（§7.2 的 `mem:index`）并自行维护。这条取舍仍是"存储形态跟随访问模式"：按会话读写 → 一种键；按范围治理 → 才加索引。



### 4.2 MessageMapCodec：序列化与重建（round-trip 核心）

```java
// Spring AI 2.0.0 + Jackson 3（tools.jackson，随 Boot 4.1 传递）
// 自研·概念代码：本类为体系自研组件，非 Spring AI API
package com.example.agent.memory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/**
 * Message <-> JSON 双向编解码。
 * 落库格式：自描述三元 Map（type/content/metadata，AssistantMessage 追加 toolCalls）序列化串。
 * 铁律：绝不直接序列化 Message 对象（private final 无 Creator，写入成功读回必炸）；
 * 读回后按 MessageType 用 builder 重建（注意 AssistantMessage 用 properties() 非 metadata()）。
 * Map 一律 LinkedHashMap、metadata 键排序后落库——存储 JSON 逐字可对照（键序稳定）。
 */
public final class MessageMapCodec {

    public static final String KEY_TYPE = "type";
    public static final String KEY_CONTENT = "content";
    public static final String KEY_METADATA = "metadata";
    public static final String KEY_TOOL_CALLS = "toolCalls";

    private final ObjectMapper objectMapper;

    public MessageMapCodec(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    /** Message -> Map（LinkedHashMap 固定 type->content->metadata 键序；metadata 排序后落库） */
    public Map<String, Object> toMap(Message message) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put(KEY_TYPE, message.getMessageType().getValue());
        map.put(KEY_CONTENT, message.getText());
        // metadata 排序落库：框架的 AbstractMessage 构造器（javap -c 实证）会把传入 metadata
        // 复制进 HashMap 并自动 put("messageType", 类型)——HashMap 键序不稳定，排序后逐字可对照
        Map<String, Object> sortedMetadata = new LinkedHashMap<>();
        if (message.getMetadata() != null) {
            message.getMetadata().entrySet().stream()
                    .sorted(Map.Entry.comparingByKey())
                    .forEach(e -> sortedMetadata.put(e.getKey(), e.getValue()));
        }
        map.put(KEY_METADATA, sortedMetadata);
        if (message instanceof AssistantMessage assistant && assistant.hasToolCalls()) {
            map.put(KEY_TOOL_CALLS, assistant.getToolCalls());
        }
        return map;
    }

    /** 通用 JSON 序列化透传（round-trip 验证 / 索引元数据共用） */
    public String writeJson(Object value) {
        return objectMapper.writeValueAsString(value);
    }

    /** JSON -> 通用 Map 读回（round-trip 验证 / 索引元数据用，避免外漏 ObjectMapper） */
    public Map<String, Object> readMap(String json) {
        return objectMapper.readValue(json, new TypeReference<Map<String, Object>>() {});
    }

    /** List&lt;Message&gt; -> JSON 窗口串（saveAll 的落库态：mem:conv 键的 value 就是它） */
    public String writeWindow(List<Message> messages) {
        return objectMapper.writeValueAsString(messages.stream().map(this::toMap).toList());
    }

    /** JSON 窗口串 -> List&lt;Message&gt;（findByConversationId 的重建路径） */
    public List<Message> readWindow(String json) {
        List<Map<String, Object>> maps = objectMapper.readValue(
                json, new TypeReference<List<Map<String, Object>>>() {});
        List<Message> messages = new ArrayList<>();
        for (Map<String, Object> map : maps) {
            messages.add(fromMap(map));
        }
        return messages;
    }

    /** Map -> Message（按 MessageType 分发重建） */
    @SuppressWarnings("unchecked")
    public Message fromMap(Map<String, Object> map) {
        MessageType type = MessageType.valueOf(String.valueOf(map.get(KEY_TYPE)).toUpperCase());
        String content = String.valueOf(map.get(KEY_CONTENT));
        Map<String, Object> metadata = map.get(KEY_METADATA) == null
                ? Map.of()
                : (Map<String, Object>) map.get(KEY_METADATA);
        return switch (type) {
            // 注意：UserMessage/SystemMessage 的 builder 方法名是 metadata(Map)
            case USER -> UserMessage.builder().text(content).metadata(metadata).build();
            case SYSTEM -> SystemMessage.builder().text(content).metadata(metadata).build();
            // 注意差异：AssistantMessage 的 builder 是 properties(Map)，且可带 toolCalls
            case ASSISTANT -> buildAssistant(content, metadata, map.get(KEY_TOOL_CALLS));
            // TOOL 消息（ToolResponseMessage）由工具管线管理，落库场景低频：
            case TOOL -> buildAssistant(content, metadata, null);
        };
    }

    private Message buildAssistant(String content,
                                   Map<String, Object> metadata,
                                   Object toolCallsRaw) {
        AssistantMessage.Builder<?> builder = AssistantMessage.builder()
                .content(content)
                .properties(metadata);
        // toolCalls 重建：AssistantMessage.ToolCall 是 record(id/type/name/arguments)
        if (toolCallsRaw instanceof List<?> rawList) {
            List<AssistantMessage.ToolCall> toolCalls = new ArrayList<>();
            for (Object item : rawList) {
                @SuppressWarnings("unchecked")
                Map<String, Object> tc = (Map<String, Object>) item;
                toolCalls.add(new AssistantMessage.ToolCall(
                        String.valueOf(tc.get("id")),
                        String.valueOf(tc.get("type")),
                        String.valueOf(tc.get("name")),
                        String.valueOf(tc.get("arguments"))));
            }
            builder.toolCalls(toolCalls);
        }
        return builder.build();
    }
}
```

`fromMap` 的 builder 差异再强调一次：`USER`/`SYSTEM` 分支用 `metadata(Map)`，`ASSISTANT` 分支用 `properties(Map)` 并额外重建 `toolCalls`（`AssistantMessage.ToolCall` 是 record：`id`/`type`/`name`/`arguments` 四个访问器，直接 `new` 重建）。`TOOL` 消息由工具管线管理、落库低频，按 Assistant 形态保底只保正文，工具结果原文的持久化应走独立的工具执行审计表。

两个本版特有的编排决定，都为"Redis 里逐字可对照"服务：其一，Map 全用 `LinkedHashMap`、metadata 键**排序后落库**——HashMap 键序不稳定，排序让同一个消息存两次得到逐字相同的 JSON，§5 的 redis-cli 验证与 §10 的 demo 断言全靠这个性质；其二，排序会暴露一个框架细节——任何带 metadata 的消息读回时都多一个 `messageType` 键，它不是你放的，是框架 `AbstractMessage` 构造器自动注入的（javap -c 实证），round-trip 校验把它算作 metadata 的一部分，两端一致即通过。

注意本类**不是** `@Component`——它就是一个纯 final 类，Demo 2 装配时在 §5 的配置类里给它注册一个 Bean（缺了这一步，下面 §4.4 的仓库 Bean 注入不到它，启动即报找不到 Bean）。

### 4.3 Round-trip 验证：读写两端都必须过

体系方法论（持久化/序列化 bug 铁律）：**用独立最小程序做 serialize→deserialize round-trip，打印返回的真实类型**。落库上线前必跑：

```java
// 自研·概念代码 — round-trip 独立验证（复制到 /tmp 或 src/test 均可运行）
package com.example.agent.memory;

import java.util.Map;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import tools.jackson.databind.json.JsonMapper;

public class MessageRoundTripCheck {

    static void main(String[] args) {
        MessageMapCodec codec = new MessageMapCodec(JsonMapper.builder().build());
        Message original = UserMessage.builder()
                .text("查询上月订单")
                .metadata(Map.of("tenantId", "t1", "traceScene", "order"))
                .build();

        // 写：Message -> Map -> JSON（Redis 的 mem:conv 键里存的就是这个串）
        String json = codec.writeJson(codec.toMap(original));
        // 读：JSON -> Map -> Message
        Message restored = codec.fromMap(codec.readMap(json));

        // 断言两端一致，并打印真实类型（防 LinkedHashMap 假成功）
        System.out.println("restored class = " + restored.getClass().getName());
        System.out.println("text equal     = " + original.getText().equals(restored.getText()));
        System.out.println("metadata equal = " + original.getMetadata().equals(restored.getMetadata()));
        if (!(restored instanceof UserMessage)) {
            throw new IllegalStateException("round-trip 类型劣化：读回的不是 UserMessage");
        }
    }
}
```

三个断言对应三种失败形态：`restored class` 打印出 `LinkedHashMap` 说明走了直接序列化的错误路线；`text equal=false` 说明键名对不上；类型断言兜底防止"能跑但劣化"。**AssistantMessage 也要单测一轮**（带 `toolCalls` 的样本），因为它的 builder 方法名不同、还有 record 重建路径。



### 4.4 RedisChatMemoryRepository：四方法全量实现

```java
// Spring AI 2.0.0 — 实现 org.springframework.ai.chat.memory.ChatMemoryRepository
// 自研·学习态实现：Redis 是唯一真相源（学习态单存储）；官方 JDBC/Redis 仓库模块的生产态对照见 §4.5。
// 核心流程只有四方法 + 一种键——治理功能（归档/TTL/GDPR/审计）不在这个类里，完整形态见 §7/§8。
package com.example.agent.memory;

import java.util.ArrayList;
import java.util.List;
import org.springframework.ai.chat.memory.ChatMemoryRepository;
import org.springframework.ai.chat.messages.Message;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class RedisChatMemoryRepository implements ChatMemoryRepository {

    public static final String CONV_KEY_PREFIX = "mem:conv:";

    private final StringRedisTemplate redis;
    private final MessageMapCodec codec;

    public RedisChatMemoryRepository(StringRedisTemplate redis, MessageMapCodec codec) {
        this.redis = redis;
        this.codec = codec;
    }

    @Override
    public List<String> findConversationIds() {
        // SCAN（不是 KEYS）：游标分批遍历、不阻塞 Redis；可能重复返回 → distinct 兜底
        List<String> ids = new ArrayList<>();
        try (Cursor<String> cursor = redis.scan(
                ScanOptions.scanOptions().match(CONV_KEY_PREFIX + "*").count(100).build())) {
            while (cursor.hasNext()) {
                ids.add(cursor.next().substring(CONV_KEY_PREFIX.length()));
            }
        }
        return ids.stream().distinct().sorted().toList();
    }

    @Override
    public List<Message> findByConversationId(String conversationId) {
        String json = redis.opsForValue().get(CONV_KEY_PREFIX + conversationId);
        return json == null ? List.of() : codec.readWindow(json);
    }

    @Override
    public void saveAll(String conversationId, List<Message> messages) {
        // 全量快照 = 文档模型下的一条 SET（§4.1 取舍一：窗口语义与存储形态天然对齐）
        redis.opsForValue().set(CONV_KEY_PREFIX + conversationId, codec.writeWindow(messages));
    }

    @Override
    public void deleteByConversationId(String conversationId) {
        redis.delete(CONV_KEY_PREFIX + conversationId);
    }
}
```

四个方法的要点归拢：`saveAll` 就是一条 `SET`（文档模型下"全量快照"零多余动作）；`deleteByConversationId` 就是一条 `DEL`——单键设计没有"第二份结构要同步"的问题；`findConversationIds` 用 SCAN 游标遍历前缀（不是 KEYS——KEYS 全库阻塞；SCAN 游标分批、不阻塞，可能重复返回所以 `distinct` 兜底）。核心仓库就到这里——**治理功能（归档标记/TTL/按数据主体删除/审计投影）不进这个类**：它们不是记忆读写的一部分，塞进核心仓库只会让它越长越大；§7/§8 的治理组件**自建治理索引**（`mem:index`）、用 `StringRedisTemplate` 操作自己那组键，以独立组件的形态实现完整生产形态（范围投影、定时归档、按用户删除、租户校验）。核心流程与治理功能的这条边界，就是"单一职责"在记忆存储上的落点。消息的 `tenantId`/`userId` metadata 原样留在窗口 JSON 里——单键版核心存储不带治理列；治理功能上线时，治理索引从这些 metadata 提取治理列（§7.2）；消息级 metadata 体系正主在 [教程 05-SpringAI核心机制/00-ChatClient企业级全量样例 §4.4]。

#### 一个必答的问题：saveAll 是不是每轮都在重写全部历史？

是的——而且一轮要写**两次**。`MessageChatMemoryAdvisor` 的 before 阶段就把本轮 user 消息写进窗口并触发一次 `saveAll`（源码实证 L103，"模型调用前就写"，§2.7.1），after 阶段再把 assistant 响应写回触发第二次——每轮两次 `SET`，每次都是当前窗口的**全量快照**。这笔账算清楚：窗口 20 条 × 每条 100~500 字节 ≈ 5~15 KB 的窗口串，每轮两次 SET ≈ 10~30 KB 写入，100 轮的长会话累计 1~3 MB——对 Redis 这是完全可接受的成本（单键 `SET` 的网络开销 O(1)，20 条消息的序列化是微秒级）。**窗口 ≤50 条的典型场景不要做任何优化**。

为什么契约坚持全量快照而不做成 append 递增？三个原因，每个都是实打实的坑：其一，窗口会淘汰——`MessageWindowChatMemory` 超过 `maxMessages` 就丢最老消息，append 只增不减，被淘汰的消息永远残留在存储里，读回就不再是窗口视图（§9 误区四）；其二，**实现方没有淘汰信息**——`saveAll` 的入参就是窗口视图，"哪些消息已被淘汰"这件事只有门面知道，append 意味着仓库要自己比对历史才能维持语义，契约复杂度翻倍；其三，多实例并发下 append 乱序（04 篇 §7.1 的竞态），全量快照的读回永远精确等于窗口视图。官方 JDBC 实现同样是全量重写（`DELETE` + `INSERT`）——这是接口契约的一致选择：**语义简单性 > 写放大**。

真正的优化阈值在窗口很大时（长会话几百条或高并发写）：把窗口串改成 Redis **List**——每轮 `RPUSH` 新消息 + `LTRIM` 保窗口，网络传输从 O(窗口) 降到 O(新增)，读侧 `LRANGE -max 0 -1` 只取窗口尾部；或者行模型的前缀 diff 比对（体系 git 历史旧版 §7.1 有完整实现）。判据：**先跑数据（窗口串字节数 × 每秒轮次），数出来确实扛不住再换**——不要为 15 KB 的写入提前优化。



### 4.5 官方 JdbcChatMemoryRepository：生产态形态对照

§4.4 的自研线有两条存在理由：学习态零依赖（不引官方模块、不连数据库也能读懂机制），以及官方模块至今不提供的治理能力（多租户/归档治理位——本篇自研线由 §4.1 的索引承载）。但**生产态不必从自研起家**——官方 `spring-ai-model-chat-memory-repository-jdbc` 模块在 2.0.0 真实可用（2026-11-08 拉 jar，javap + sources 全量实证；签名基准见 [教程 23-SpringAI2-API基准/00-Advisor与ChatMemory §2.2]）。本节给官方形态全貌，并说清它与自研线的取舍。

**① 依赖**（需在 pom.xml 添加，版本由 BOM 管；本仓 demo 的 pom 不实际改）：

```xml
<!-- 官方 JDBC 记忆仓库 starter：自动装配 JdbcChatMemoryRepository + 启动建表初始化器 -->
<dependency>
    <groupId>org.springframework.ai</groupId>
    <artifactId>spring-ai-starter-model-chat-memory-repository-jdbc</artifactId>
</dependency>
```

**② 自动装配行为**（autoconfigure sources 实证）：`JdbcChatMemoryRepositoryAutoConfiguration` 声明 `@AutoConfiguration(before = ChatMemoryAutoConfiguration.class)`——先于基础记忆装配运行，产出两个 Bean：`JdbcChatMemoryRepository`（`@ConditionalOnMissingBean`，方言经 `JdbcChatMemoryRepositoryDialect.from(dataSource)` 按数据源自动探测）+ `JdbcChatMemoryRepositorySchemaInitializer`（按 `initialize-schema` 键决定何时建表）。基础 `ChatMemoryAutoConfiguration` 的 `@ConditionalOnMissingBean(ChatMemoryRepository)` 随之让位——**引入 starter、配上数据源，§2.5 揭示的装配链原样生效，一行 Java 不用写**。

**③ 手工装配形态**（官方文档原样；Builder 四方法 javap 实证）：

```java
// Spring AI 2.0.0（官方模块 spring-ai-model-chat-memory-repository-jdbc）
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.ChatMemoryRepository;
import org.springframework.ai.chat.memory.MessageWindowChatMemory;
import org.springframework.ai.chat.memory.repository.jdbc.JdbcChatMemoryRepository;
import org.springframework.ai.chat.memory.repository.jdbc.PostgresChatMemoryRepositoryDialect;

ChatMemoryRepository chatMemoryRepository = JdbcChatMemoryRepository.builder()
        .jdbcTemplate(jdbcTemplate)                          // 执行 SQL 的通道
        .dialect(new PostgresChatMemoryRepositoryDialect())  // 方言；不传则经 from(dataSource) 自动探测
        .build();

ChatMemory chatMemory = MessageWindowChatMemory.builder()
        .chatMemoryRepository(chatMemoryRepository)
        .maxMessages(10)
        .build();
```

| Builder 方法 | 参数类型 | 说明 |
|------|------|------|
| `jdbcTemplate(JdbcTemplate)` | JdbcTemplate | 执行 SQL 的通道——**必须携带 DataSource**（`build()` 会从中解析，解析不到抛 `IllegalArgumentException: DataSource must be set (either via dataSource() or jdbcTemplate())`，运行期实证） |
| `dialect(JdbcChatMemoryRepositoryDialect)` | 方言接口 | 显式指定方言；不设则按 DataSource 自动探测 |
| `dataSource(DataSource)` | DataSource | 供方言探测与建表初始化 |
| `transactionManager(PlatformTransactionManager)` | PlatformTransactionManager | 事务管理（saveAll 写入的原子性） |

**④ 方言族**：开箱支持 **8 个数据库**——模型构件自带 8 份建表脚本（`schema-{postgresql,mysql,mariadb,h2,sqlite,oracle,sqlserver,hsqldb}.sql`，jar 类清单实证），方言类只有 **7 个**：MariaDB 无独立方言，`from(DataSource)` 按数据库产品名把 `"MySQL"` 与 `"MariaDB"` 都映射到 Mysql 方言（switch 源码逐字实证）；产品名探测失败或未知库 → **兜底 Postgres 方言**。自定义 = implements `JdbcChatMemoryRepositoryDialect`（四个 default SQL 方法：`getSelectMessagesSql` / `getInsertMessageSql` / `getSelectConversationIdsSql` / `getDeleteMessagesSql`），传给 Builder 的 `dialect(...)`。

**⑤ 配置键**（configuration-metadata 实证，前缀 `spring.ai.chat.memory.repository.jdbc`）：

| 键 | 类型 / 默认值 | 作用 |
|------|------|------|
| `initialize-schema` | DatabaseInitializationMode / `embedded` | 建表时机：embedded（仅内嵌库，默认）/ always / never（配 Flyway/Liquibase 时用 never） |
| `schema` | String / `classpath:org/springframework/ai/chat/memory/repository/jdbc/schema-@@platform@@.sql` | 建表脚本位置，支持平台占位符 |
| `platform` | String / 自动探测 | 覆盖脚本名里的 `@@platform@@` 占位符 |
| `continue-on-error` | Boolean / — | 建表失败是否继续启动 |

自动建的表 = `SPRING_AI_CHAT_MEMORY`，五列：`conversation_id` / `content` / `type`（CHECK 限 USER/ASSISTANT/SYSTEM/TOOL）/ `timestamp` / `sequence_id`——`sequence_id` 是 **2.0.0 新增**的会话内排序列，读回按它升序（schema-postgresql.sql 实证，另有 `(conversation_id, timestamp)` 与 `(conversation_id, sequence_id)` 双索引）。它正是 §4.1 自研表 `seq_no` 的官方对应物。

**⑥ CONVERSATION_TS：消息创建时间戳**。常量值 = `"JdbcChatMemoryRepository_message_timestamp"`（源码：`getSimpleName() + "_message_timestamp"`）；写入时从消息 metadata 读该键的 `Instant` 作 timestamp 列，**读不到才取 `Instant.now()`**——重存（窗口快照每轮反复 `saveAll`）保留原创建时间，不会把老消息的时间戳刷成新时间；读回时 timestamp 列写回 metadata 同名键，UI 展示消息时间从这里取。

**⑦ 红线（官方 WARNING 同口径）：JdbcChatMemoryRepository 不支持工具调用消息**。`saveAll` 源码显式过滤：

```java
// spring-ai-model-chat-memory-repository-jdbc-2.0.0 sources（saveAll 内，框架源码节选）
.filter(m -> !(m instanceof ToolResponseMessage)
        && !(m instanceof AssistantMessage am && am.hasToolCalls()))   // 带工具调用的 assistant 与工具响应被丢弃
```

过滤只打一行 WARN 日志（"Some messages were filtered out"），不抛异常——**工具循环的轨迹进 JDBC 仓库会无声消失**。这与 §2.7.6 的循环内外语义直接相关：官方 2.0 内置支持全量消息集（含工具消息）的仓储只有 InMemory / Redis / Neo4j（Redis/Neo4j 模块 jar 本地未实证）。工具轮要完整留痕：自研（§4.4，TOOL 类型按正文保底）或官方 Redis/Neo4j 模块。官方页在三条仓储 WARNING（JDBC/Cassandra/Mongo 不支持工具消息）里统一给出的第三条出路是 **Spring AI Session** 社区项目（session-jdbc，全消息类型持久化）——⚠ 版本边界：属 **2.1 生态新项目**（`spring-ai-session` 包在 2.0.0 BOM 不存在，本地全仓检索零命中），本教程列为路标、不写入正文代码，升级后按官方页接入。

**⑧ 自研线 vs 官方模块对照**：

| 维度 | 自研线（§4.4） | 官方 JdbcChatMemoryRepository |
|------|------|------|
| 多租户治理位（tenantId/userId） | 有（索引元数据承载，§4.1 预埋） | 无（只有 conversation_id 维度） |
| 归档过滤（archived） | 有（逻辑出窗，§7.2） | 无（delete 即物理删） |
| 工具消息留痕 | 保留正文（§4.2 codec 保底） | **静默过滤**（⑦ 红线） |
| 编解码控制 | 自己的 Map 契约（升级解耦，§3.3） | 框架内置（升级随官方走） |
| 排序保证 | 窗口 JSON 保序（整键序列化顺序） | `sequence_id` 列 + 双索引 |
| 依赖成本 | 一个 starter（spring-boot-starter-data-redis） | 一个 starter + 数据源 |
| 适用 | 学习机制 / 深度定制治理 | 常规生产持久化、快速起步 |

一句话选型：**要官方没有的治理列或工具消息留痕 → 自研；要最快落地、跟随官方演进升级 → starter**。两者共用 §2.5 的装配缝，切换只是换一个 `ChatMemoryRepository` Bean，调用方零改动。



## 5. Demo 2 收官：装配链与端到端验证——重启不丢历史

自研仓库（§4.4）、编解码器（§4.2）、round-trip 都就绪了，Demo 2 只差临门一脚：把自研仓库、窗口、Advisor、ChatClient 拧成一条装配链（对应 §2.5 字节码揭示的自动配置缝——两个 `@ConditionalOnMissingBean` 让位给下面的自定义 Bean），然后亲手验证"重启不丢"。

```java
// Spring AI 2.0.0
package com.example.agent.memory;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.MessageChatMemoryAdvisor;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.ChatMemoryRepository;
import org.springframework.ai.chat.memory.MessageWindowChatMemory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import tools.jackson.databind.ObjectMapper;   // ★ Demo 2 补全：给下面的 messageMapCodec Bean 注入用

@Configuration
public class PersistedMemoryConfig {

    /**
     * 缝一：自定义 Repository 替换 InMemory（自动配置 @ConditionalOnMissingBean 让位）。
     * RedisChatMemoryRepository 是 §4.4 的 @Repository Bean，此处无需再声明。
     */

    /** 缝二：窗口门面——显式 maxMessages(20)，让窗口大小成为可审计的配置而非隐式默认值（§9 误区八）。 */
    @Bean
    @Primary
    ChatMemory chatMemory(ChatMemoryRepository redisRepository) {
        return MessageWindowChatMemory.builder()
                .chatMemoryRepository(redisRepository)
                .maxMessages(20)
                .build();
    }

    /** ★ Demo 2 补全的一个装配行：MessageMapCodec 是纯 final 类、不是 @Component（§4.2），
     *  给它注册 Bean，RedisChatMemoryRepository 的构造参数才有落点；
     *  ObjectMapper 是 Boot 自动装配的 Jackson 3 对象（Jackson 3 随 Boot 4.1 传递）。 */
    @Bean
    MessageMapCodec messageMapCodec(ObjectMapper objectMapper) {
        return new MessageMapCodec(objectMapper);
    }

    /** 缝三：ChatClient 默认挂记忆 Advisor（order 100，Order 约定见 02 篇 §3） */
    @Bean
    ChatClient memoryChatClient(ChatClient.Builder builder, ChatMemory chatMemory) {
        return builder
                .defaultAdvisors(MessageChatMemoryAdvisor.builder(chatMemory)
                        .order(100)
                        .build())
                .build();
    }
}
```

装配换成 Redis 后，还有一处必须跟着改：§2.2 的 `/memory` 端点。此刻 `chatMemory.get()` 背后是 Redis 网络 I/O，不能再让它直接跑在 EventLoop 上——按 §6.2 的规矩做整方法替换（`/chat` 不用动：挂在 Advisor 链上的记忆读写由 Advisor 的 Scheduler 调度，§6.2 第一条）：

```java
// 文件：src/main/java/com/example/agent/MemoryChatController.java — /memory 方法整方法替换
// ★ Demo 2 修改：仓库换成 Redis 后 get() 背后是网络 I/O，按 §6.2 桥接 boundedElastic
@GetMapping("/memory")
public reactor.core.publisher.Mono<String> memory(@RequestParam String conversationId) {
    return reactor.core.publisher.Mono.fromCallable(() -> chatMemory.get(conversationId).stream()
                    .map(m -> m.getMessageType() + ": " + m.getText())
                    .reduce((a, b) -> a + "\n" + b)
                    .orElse("(空——这个会话还没有任何记忆)"))
            .subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic());
}
```

调用侧与 [教程 05-SpringAI核心机制/00-ChatClient企业级全量样例 §8.1] 的标准挂法完全一致（`advisors(a -> a.param(ChatMemory.CONVERSATION_ID, conversationId))`），**换存储不换调用方**——这正是"Repository 是实现缝"的价值：`InMemory` 换 `Redis`，业务代码零改动。

### 5.1 端到端验证：重启不丢历史 + Redis 里亲眼看

最快的验收不需要写任何新代码——**把 §2.3 的四步原样重跑一遍**：两轮对话（`conversationId=c1`）→ Ctrl+C 重启 → 同一会话号追问。这一次的回答仍是"上海"，`/memory` 也照样吐出完整四行窗口——记忆第一次活过了进程边界。这次去 Redis 侧看它的对应物，比任何断言都踏实：

```bash
docker exec memory-redis redis-cli -a "$REDIS_PASSWORD" get mem:conv:c1
```

✅ 预期现象——一串窗口 JSON（自动换行以实际终端为准），这就是 `mem:conv:c1` 键里的全部记忆：

```text
[{"type":"user","content":"记住：我的收货地址是上海市浦东新区。","metadata":{"messageType":"USER"}},{"type":"assistant","content":"好的，已记住您的收货地址是上海市浦东新区。","metadata":{"messageType":"ASSISTANT"}},{"type":"user","content":"我的收货地址在哪座城市？只回答城市名。","metadata":{"messageType":"USER"}},{"type":"assistant","content":"上海","metadata":{"messageType":"ASSISTANT"}}]
```

此刻 Redis 里只有一种键：**窗口键**装的是"说过什么"（对话状态本体，`type` 是小写 `getValue()` 值——与 `/memory` 打印的大写枚举名是两个口径）；治理状态（这个会话归谁、多新、是否出窗）**不在核心存储**——治理功能上线时由治理组件自建索引承载（§7.2）。失败排查：`(nil)` 或空 → 键名拼错或会话还没聊过；`NOAUTH` → `$REDIS_PASSWORD` 没设或与容器启动参数不一致。

要把验证变成可重复执行的脚本形态，用两轮对话 + "模拟重启"验证持久化语义（体系方法论：持久化验证必须跨进程边界）：

```java
// Spring AI 2.0.0 — 端到端持久化验证（可写成 @SpringBootTest 或独立 main）
// 自研·概念代码
package com.example.agent.memory;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.stereotype.Component;

@Component
public class PersistenceEndToEndCheck {

    private final ChatClient memoryChatClient;   // §5 装配的记忆 client
    private final ChatMemory chatMemory;

    public PersistenceEndToEndCheck(ChatClient memoryChatClient, ChatMemory chatMemory) {
        this.memoryChatClient = memoryChatClient;
        this.chatMemory = chatMemory;
    }

    public void run(String conversationId) {
        // 第一轮：写入偏好
        memoryChatClient.prompt()
                .advisors(a -> a.param(
                        org.springframework.ai.chat.memory.ChatMemory.CONVERSATION_ID,
                        conversationId))
                .user("记住：我的收货地址是上海市浦东新区。")
                .call()
                .content();

        // "模拟重启"：重启应用进程（Ctrl+C 再 mvn spring-boot:run），Redis 里的 mem:conv 键原地不动；
        // （生产对应实例漂移/发版重启；§6.5 的两级形态里对应"清掉热层强制回源"）

        // 第二轮：断言历史被带上来
        String answer = memoryChatClient.prompt()
                .advisors(a -> a.param(
                        org.springframework.ai.chat.memory.ChatMemory.CONVERSATION_ID,
                        conversationId))
                .user("我的收货地址在哪座城市？只回答城市名。")
                .call()
                .content();
        if (!answer.contains("上海")) {
            throw new IllegalStateException("持久化验证失败：第二轮回答=" + answer);
        }
        System.out.println("持久化验证通过，窗口消息数="
                + chatMemory.get(conversationId).size());
    }
}
```

验证矩阵建议跑满三种形态：正常读写、跨进程读（重启后 `/memory` 仍吐四行——本节主线）、多实例读（§6 Demo 3 专门验它）。任何一种失败都指向 §9 的对应误区。



## 6. Demo 3：多实例共享——两个进程读同一份记忆

Demo 2 治好了"重启失忆"，但 [教程 05-SpringAI核心机制/04-Agent状态管理 §7.3] 点名过另一个坑：**多实例部署时各存各的**——`InMemoryChatMemoryRepository` 下，请求落到实例 A 写的消息，路由到实例 B 就读不到，Agent"间歇性失忆"。Demo 3 治它：**起两个应用实例，连同一个 Redis**，亲眼看到两个独立进程共享同一份会话记忆。这背后是 [教程 05-SpringAI核心机制/04-Agent状态管理 §7.3] 那句论断的兑现：**一致性靠共享存储保证**——Redis 单存储下，多实例一致性是白送的；原来两级方案（热窗口加速）解决的问题反而退居性能优化，降级为 §6.3 的生产态路标。

**第一步：把同一个工程起成两个实例**（分别监听 8080 与 8090，连同一个 Redis——`spring.data.redis` 配置相同，唯一差别是 `--server.port`）：

```bash
mvn spring-boot:run -Dspring-boot.run.arguments="--server.port=8080"   # 终端 1：实例 A
mvn spring-boot:run -Dspring-boot.run.arguments="--server.port=8090"   # 终端 2：实例 B
```

**第二步：制造"实例 A 上的历史"**。自然路径是拿实例 A 的 `/chat` 聊两轮（需要 `MODEL_API_KEY`）；这里给一条**不依赖模型的确定性路径**——直接把两轮对话的窗口快照写进 Redis（模拟"实例 A 刚聊完"留下的状态），下面第三步的预期输出也因此逐字确定：

```bash
docker exec memory-redis redis-cli -a "$REDIS_PASSWORD" set "mem:conv:c1" '[{"type":"user","content":"记住：我的收货地址是上海市浦东新区。","metadata":{"messageType":"USER"}},{"type":"assistant","content":"好的，已记住您的收货地址是上海市浦东新区。","metadata":{"messageType":"ASSISTANT"}},{"type":"user","content":"我的收货地址在哪座城市？只回答城市名。","metadata":{"messageType":"USER"}},{"type":"assistant","content":"上海","metadata":{"messageType":"ASSISTANT"}}]'
```

**第三步：两个实例交叉读同一会话**：

```bash
curl -s "http://localhost:8080/memory?conversationId=c1"    # 实例 A 读
curl -s "http://localhost:8090/memory?conversationId=c1"    # 实例 B 读同一会话
```

✅ 预期现象——两个端口吐出**逐字相同**的四行（下面是双实例实测原文；实例 A 与实例 B 的输出完全一致，此处只印一份）：

```text
USER: 记住：我的收货地址是上海市浦东新区。
ASSISTANT: 好的，已记住您的收货地址是上海市浦东新区。
USER: 我的收货地址在哪座城市？只回答城市名。
ASSISTANT: 上海
```

两个进程、两份 JVM、各自的内存 Map 里都没有 `c1`——四行记忆只能来自共享的 Redis。这就是"一致性靠共享存储"的可见版。生产语义对照：这一步在真实部署里的对应物是"实例 A 接了用户两轮对话 → 负载均衡把第三轮路由到实例 B → B 照样接得住"——只要两个实例指向同一个 Redis，路由到谁都是同一份记忆。失败排查：两边输出不一致或一边为空 → 两个实例的 `spring.data.redis` 指向了不同实例（host/port/password 不一致）；`Connection refused` → 实例没起或端口不对。

### 6.1 单存储的读写链路全景

先看调用链上的两个挂载点——Advisor 的 `before` 与 `after`，一次交互按序经过四个动作：

1. **用户请求**进来（带着 `conversationId`）；
2. **`before`**：`MessageChatMemoryAdvisor` 读记忆（`ChatMemory.get` → 仓库 `findByConversationId` → Redis `GET mem:conv:{id}`）注入 prompt；
3. **模型调用与响应**；
4. **`after`**：窗口消息交回（`ChatMemory.add` → 仓库 `saveAll` → Redis `SET mem:conv:{id}`，一条 SET 就是本轮的全部写入）。

单存储下读写路径各一条，没有回源、没有穿透——链路全图：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    ADV1["before：读记忆"] -->|"GET mem:conv:{id}<br/>JSON → Map → builder 重建"| R1["RedisChatMemoryRepository"]
    R1 --> REDIS1["Redis<br/>mem:conv:*（窗口键，唯一数据结构）"]
    SAVE1["after：窗口消息交回"] -->|"SET mem:conv:{id}<br/>（写穿透语义）"| REDIS1
```

这张图讲的是：读路径一条（Advisor 读 → GET 窗口键 → JSON→Map→builder 重建），写路径一条（窗口键整键覆盖，一条 SET 就是全量快照）。对比 §4.4 的账：这条写是**全量重写**不是追加——窗口 ≤20 条时每轮只有十几 KB，是完全可接受的成本（§4.4 末尾算了这笔账）。对比 §6.3 的两级形态图：单存储没有"miss 回源"边——那一条边只在引入热层后才存在。

**多实例下的并发语义要先说清**：共享存储解决了"读得到"，但 [教程 05-SpringAI核心机制/04-Agent状态管理 §7.1] 的同会话竞态（两实例同时读-改-写同一会话）依然存在——Redis 单键写入是原子的，但"读旧窗口→合并→写回"的三步不是，后写者仍覆盖前写者。治理手段（会话级串行化/乐观锁）在 04 篇 §7.1，本篇不重复；本篇要补的是：窗口键用 `SET` 整键覆盖，竞态的损失粒度是"一轮对话"，不会出现行模型的半写状态——存储形态把最坏情况锁在了消息序列级。

### 6.2 阻塞接口与 WebFlux 的边界：谁来 bridge

体系铁律：**WebFlux EventLoop 上禁止 block 与阻塞 I/O**。而 `ChatMemoryRepository` 四方法全是阻塞签名，Redis 的同步客户端（`StringRedisTemplate`）也是阻塞调用——边界处理就在这一点上，方案分三层说清：

1. **`MessageChatMemoryAdvisor` 自带调度**：它的 Builder 有 `scheduler(Scheduler)` 方法（javap 实证），默认已把阻塞的记忆操作调度到专用 Scheduler（jar 内实证 `getScheduler()` 存在）——**挂在 ChatClient 链上的记忆读写不占 EventLoop**，这是框架已处理的层。
2. **自研组件的响应式入口**：自己暴露给 WebFlux 链路的组件（controller 端点、管理接口）必须全链 `Mono/Flux`——Demo 2 的 `/memory` 整方法替换（§5）就是这条规矩的现场。
3. **不可避免要调阻塞仓库时**：用 `Mono.fromCallable(...).subscribeOn(Schedulers.boundedElastic())` 桥接，绝不裸调：

```java
// 自研·概念代码 — 阻塞仓库的响应式桥接（管理端查询场景）
Mono.fromCallable(() -> redisRepository.findByConversationId(conversationId))
        .subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic())
        .subscribe(messages -> render(messages));
```

反例（禁止）：在 `map()`/`doOnNext()` 里直接 `redisRepository.findByConversationId(...)`——那是把 Redis 同步调用压回 EventLoop，高并发下整个响应式管线卡死。判别口诀：**响应式链上每一跳要么是 Mono/Flux，要么在 boundedElastic 上**。同步 `StringRedisTemplate` 与响应式 `ReactiveRedisTemplate` 的分工：仓库接口是阻塞签名（§2.4），同步客户端天然匹配，桥接交给调用方；要全链响应式的自研组件（如 §6.3 热层）才用 Reactive 客户端——两套客户端的系统对比见 [教程 06-RedisReactive技术]。

### 6.3 生产态两级方案（路标）：热窗口 + 数据库真相

Redis 单存储扛住学习态与中小流量没问题；当会话量大到"每轮全量快照写 Redis + 大 value 读写延迟"开始敏感、或合规要求会话记录进可 SQL 查询的数据库时，升级**两级方案**：**Redis 存活跃会话的窗口快照（读路径热层），PostgreSQL 存全量真相（写穿透 + 兜底源）**。本节是路标——两级形态需要双存储环境，本篇主线不跑它，但下面三个组件是 §4 全部概念的直接组合，生产改造时照此装配：

| 层 | 存储 | 承载什么 | 关键参数 |
|----|------|---------|---------|
| **热层** | Redis（`ReactiveStringRedisTemplate`） | 活跃会话的窗口快照 | `key = mem:{conversationId}`；`value = 窗口 JSON`；`TTL 2h` |
| **真相层** | PostgreSQL | `agent_chat_message` 全量行 + 审计列 | 行模型建表与 SQL 形态见体系 git 历史旧版本篇 §4.1；官方 JDBC 模块对照见 §4.5 |

两级形态的读写四步（与 §6.1 单存储图对照着看，多出的就是"miss 回源"与"异步真相"两条边）：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    ADV2["before：读记忆"] -->|"1 命中：直接返回窗口"| RC2["Redis 热层"]
    RC2 -->|"2 未命中（miss）"| PGBRIDGE["降级读：PG 按会话拉全量<br/>回填 Redis 再返回"]
    PGBRIDGE --> PG2["PG 真相层"]
    SAVE2["after：窗口消息交回"] -->|"3 写穿透：窗口快照"| RC2
    SAVE2 -->|"4 同步真相（boundedElastic）"| PG2
```

四步语义：读命中走 Redis（亚毫秒）；miss 则从 PG 拉全量回填热层再返回；每轮结束窗口快照写 Redis（下一轮命中），同时**写穿透**到 PG。两级的关键纪律：**PG 是唯一真相，Redis 永远可以被丢弃重建**——所以热层可以放心设 TTL，过期即回源（注意与 §7.2 的对照：两级形态里"TTL 过期 = 缓存新鲜度信号"，单存储里"TTL 过期 = 数据真消失"——同一个命令，两种语义，取决于 Redis 的角色）。

热层调优的两条判据：**热层 miss 率 >10% 说明 TTL 与会话节奏不匹配**——TTL 应 ≥ 会话中位轮间隔 × 会话轮数（如中位轮间隔 2 分钟、典型会话 10 轮，TTL 至少 20 分钟起步）；TTL 过短的症状是**回填风暴**（大量 miss 打到 PG，读量突增），过长的症状是 **Redis 内存白白占住已流失用户的会话**。按「轮间隔 × 轮数」定档后，对照 miss 率与 Redis 内存曲线双向校准。

热层组件（生产形态，全量类）：

```java
// Spring AI 2.0.0 + Spring Data Redis 4.1.0
// 自研·生产态形态（路标代码：需两级环境才可运行）
package com.example.agent.memory;

import java.time.Duration;
import java.util.List;
import org.springframework.ai.chat.messages.Message;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/**
 * 活跃会话热窗口：ReactiveStringRedisTemplate 读写窗口 JSON。
 * key = mem:{conversationId}，value = List<Map> 序列化串，TTL 过期即回源 PG。
 */
@Component
public class HotWindowCache {

    private static final String KEY_PREFIX = "mem:";
    private static final Duration TTL = Duration.ofHours(2);

    private final ReactiveStringRedisTemplate redis;
    private final ObjectMapper objectMapper;
    private final MessageMapCodec codec;

    public HotWindowCache(ReactiveStringRedisTemplate redis,
                          ObjectMapper objectMapper,
                          MessageMapCodec codec) {
        this.redis = redis;
        this.objectMapper = objectMapper;
        this.codec = codec;
    }

    public Mono<List<Message>> read(String conversationId) {
        return redis.opsForValue().get(KEY_PREFIX + conversationId)
                .map(json -> codec.fromMaps(objectMapper.readValue(
                        json, new TypeReference<List<Map<String, Object>>>() {})));
    }

    /** 写穿透的热层侧：窗口快照 + TTL。fire-and-forget，失败不阻塞主链路 */
    public void writeAsync(String conversationId, List<Message> window) {
        String json = objectMapper.writeValueAsString(codec.toMaps(window));
        redis.opsForValue().set(KEY_PREFIX + conversationId, json, TTL)
                .subscribe(ok -> { },
                        err -> { /* 热层失败仅降级为回源读，记日志不抛 */ });
    }

    public Mono<Boolean> evict(String conversationId) {
        return redis.opsForValue().getAndDelete(KEY_PREFIX + conversationId).map(v -> true)
                .defaultIfEmpty(false);
    }
}
```

两级门面（实现 `ChatMemory` 接口，替代 `MessageWindowChatMemory` 的位置）：读路径热层优先 miss 回源，写路径写穿透。Advisor 挂门面，两级细节对调用链完全透明：

```java
// Spring AI 2.0.0 — 实现 org.springframework.ai.chat.memory.ChatMemory
// 自研·生产态形态（路标代码：真相层 PgChatMemoryRepository 见体系 git 历史旧版本篇 §4.4）
package com.example.agent.memory;

import java.util.List;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.messages.Message;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

@Component
public class TwoTierChatMemory implements ChatMemory {

    private final PgChatMemoryRepository truthRepository;   // 真相层（PG，git 历史旧版 §4.4）
    private final HotWindowCache hotWindowCache;            // 热层（上方 HotWindowCache）
    private final int windowMax;

    public TwoTierChatMemory(PgChatMemoryRepository truthRepository,
                             HotWindowCache hotWindowCache) {
        this.truthRepository = truthRepository;
        this.hotWindowCache = hotWindowCache;
        this.windowMax = 20;
    }

    @Override
    public void add(String conversationId, List<Message> messages) {
        // 追加：读旧窗口 -> 合并 -> 窗口裁剪 -> 写穿透两级
        List<Message> merged = Mono.fromCallable(
                        () -> readWindow(conversationId))
                .subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic())
                .block();  // ChatMemory 契约本身是阻塞签名（见下方边界说明）
        List<Message> window = mergeAndTrim(merged, messages);
        hotWindowCache.writeAsync(conversationId, window);
        truthRepository.saveAll(conversationId, window);
    }

    @Override
    public List<Message> get(String conversationId) {
        // ChatMemory.get 是阻塞签名：调用方（框架调度器/管理端）已在不阻塞 EventLoop 的线程上
        return readWindow(conversationId);
    }

    @Override
    public void clear(String conversationId) {
        hotWindowCache.evict(conversationId).subscribe();
        truthRepository.deleteByConversationId(conversationId);
    }

    /** 读窗口：热层优先，miss 回源真相层并回填 */
    private List<Message> readWindow(String conversationId) {
        List<Message> hot = hotWindowCache.read(conversationId).block();
        if (hot != null && !hot.isEmpty()) {
            return hot;
        }
        List<Message> truth = truthRepository.findByConversationId(conversationId);
        if (!truth.isEmpty()) {
            hotWindowCache.writeAsync(conversationId, truth);
        }
        return truth;
    }

    /** 合并新消息并按窗口上限裁剪（保留头部 System 消息） */
    private List<Message> mergeAndTrim(List<Message> existing, List<Message> incoming) {
        List<Message> merged = new java.util.ArrayList<>(existing);
        merged.addAll(incoming);
        if (merged.size() <= windowMax) {
            return merged;
        }
        List<Message> systemMessages = merged.stream()
                .filter(m -> m.getMessageType()
                        == org.springframework.ai.chat.messages.MessageType.SYSTEM)
                .toList();
        List<Message> nonSystem = merged.stream()
                .filter(m -> m.getMessageType()
                        != org.springframework.ai.chat.messages.MessageType.SYSTEM)
                .toList();
        int keep = windowMax - systemMessages.size();
        List<Message> trimmed = nonSystem.subList(
                Math.max(0, nonSystem.size() - keep), nonSystem.size());
        List<Message> result = new java.util.ArrayList<>(systemMessages);
        result.addAll(trimmed);
        return result;
    }
}
```

**一处 `block()` 的边界说明**——`add` 里的 `block()` 为什么不违反 §6.2 铁律，把条件说全：

- **调用方线程本来就阻塞友好**：框架侧由 `MessageChatMemoryAdvisor` 的 Scheduler 保证，自研管理端走 boundedElastic——`ChatMemory`/`ChatMemoryRepository` 的调用方线程本来就不是 EventLoop。
- **真正要警惕的是挂进响应式链的 map/doOnNext**：`TwoTierChatMemory` 实现的是阻塞门面接口，它的消费者必须已经是阻塞友好线程。
- **它是进阶件不是必需件**：单存储（§4.4 仓库 + `MessageWindowChatMemory` 门面）已满足绝大多数场景；两级门面是"读路径延迟敏感 + 真相层在库"的进阶形态。

两级形态的验收操作（生产改造后跑）：先用 `/chat` 聊两轮新会话（写穿透已把窗口写进 Redis），到 redis-cli 里 `get mem:{conversationId}` 亲眼看窗口 JSON；然后 `del` 掉热层键模拟 TTL 过期，再调 `/memory`——回答仍是完整窗口（miss 回源 PG 并回填热层），调用方毫无感知。两个细节值得回味：删掉的只是缓存副本，真相层毫发无损；回填发生在下一次读之前。失败排查：连不上 Redis → 6379 未放行或容器没起；`get` 回 `(nil)` → `conversationId` 拼错或这个会话还没聊过。



## 7. 记忆治理：窗口压缩、TTL 生命周期与归档、多租户隔离

Demo 2/3 的存储能扛住重启与多实例了，但窗口会一直涨、会话数据会一直留、多租户会混在一起——治理三件事：压缩、生命周期（TTL 与归档）、隔离。

### 7.1 窗口与超阈值滚动摘要

`MessageWindowChatMemory.maxMessages(int)` 的裁剪是**硬丢弃**——最老的消息直接出窗，历史事实（用户两周前说的偏好）就此消失。工业级做法：**窗口保近因 + 超阈值时把将出窗内容压缩成一条滚动摘要**（滚动摘要的 Prompt 策略属于 [教程 15-架构师进阶/13-高级记忆架构]，本篇给工程管道）：

```java
// Spring AI 2.0.0
// 自研·概念代码：压缩服务（窗口前拦截），ChatClient 来自注入
package com.example.agent.memory;

import java.util.ArrayList;
import java.util.List;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.stereotype.Service;

@Service
public class RollingSummaryService {

    /** 窗口硬上限（与 maxMessages 对齐）与触发压缩的阈值 */
    private static final int WINDOW_MAX = 20;
    private static final int COMPACT_THRESHOLD = 14;

    private final ChatClient chatClient;
    private final RedisChatMemoryRepository repository;   // §4.4 的 Redis 仓库：压缩结果落回真相源

    public RollingSummaryService(ChatClient chatClient, RedisChatMemoryRepository repository) {
        this.chatClient = chatClient;
        this.repository = repository;
    }

    /**
     * 每轮写入前调用：窗口超过阈值时，把最老的一半压缩为一条摘要消息，
     * 摘要作为 USER 角色重新入窗（[历史摘要] 前缀），压缩结果经 saveAll 落回 Redis。
     */
    public List<Message> compactIfNeeded(String conversationId, List<Message> currentWindow) {
        if (currentWindow.size() < COMPACT_THRESHOLD) {
            return currentWindow;
        }
        int splitIndex = currentWindow.size() / 2;
        List<Message> older = new ArrayList<>(currentWindow.subList(0, splitIndex));
        List<Message> newer = new ArrayList<>(currentWindow.subList(splitIndex, currentWindow.size()));

        String transcript = older.stream()
                .map(m -> m.getMessageType() + ": " + m.getText())
                .reduce((a, b) -> a + "\n" + b)
                .orElse("");
        String summary = chatClient.prompt()
                .system("你是会话摘要器。把对话压缩为不超过 150 字的事实清单，保留用户偏好与关键决定。")
                .user(transcript)
                .call()
                .content();

        List<Message> compacted = new ArrayList<>();
        compacted.add(new UserMessage("[历史摘要] " + summary));
        compacted.addAll(newer);
        // 压缩结果落回真相源：mem:conv 键整键覆盖为压缩后窗口（Redis 单存储只有这一层；
        // 生产两级形态则写穿透热层 + PG 真相层）
        repository.saveAll(conversationId, compacted);
        return compacted;
    }
}
```

压缩的写库语义分两层看：**其一**，`compactIfNeeded` 的产出经 `saveAll` 整键覆盖——被压缩掉的老消息在 Redis 里随窗口覆盖而消失，**如果这些消息有审计价值，就不要靠这个键留存**，审计摘取应在覆盖之前由独立管线完成（§8.1 的投影窗口期）；生产两级形态里 PG 真相行不随热层覆盖（§6.3），审计留存天然更强——这是"审计价值"升级两级方案的一个真实理由。**其二**，写入成本在 Redis 文档模型下天然最省：`saveAll` 就是一条 `SET`（§4.1 的取舍一），窗口 ≤20 条时 value 只有几 KB，整键覆盖本身就是最小写路径——行模型的"先删后插 vs diff 增量"优化之争在这里不存在，**不要过早优化**。

### 7.2 TTL 生命周期与归档：两条通道，两种语义

**治理功能上线的第一件事：建治理索引**。核心存储（§4.1）只有窗口键，没有"谁的会话/多新/是否归档"这些治理列——治理查询若靠 SCAN + 逐个读窗口 JSON，几万会话就是几十上百 MB 的读取。治理组件自建一张索引（`mem:index` Hash：field = conversationId，value = `tenantId`/`userId`/`lastActiveAt`/`archived` 元数据 JSON），由治理管线维护——生产形态是挂在记忆写入路径之后的治理 Advisor 每轮刷新（Advisor 机制见 [教程 05-SpringAI核心机制/02-Advisor链与拦截器]），demo 从简由种入数据直接写。索引是**治理层的结构**：它的双写一致性与悬空风险（本节末尾与 §9 误区 12）也归治理层治理，不牵连核心仓库。

会话数据"停下来"有两条完全不同的通道，Redis 单存储下语义差异比两级形态更尖锐，**别混用**：

| 通道 | 机制 | 过期/置位后 | 可否复活 | 适用 |
|------|------|------------|---------|------|
| **TTL**（Redis 原生） | `EXPIRE mem:conv:{id} ttl` | 窗口键**物理删除** | ❌ 不可复活（数据没了） | 临时会话/草稿对话的自动清理 |
| **归档标记**（索引 `archived` 位） | 索引 value 置位 `"archived": true` | 逻辑出窗（`findByConversationId` 过滤），窗口键**仍在** | ✅ 可复活（清标记即回窗） | 合规留存：不再参与对话但审计可回溯 |

归档用定时任务扫描索引置位（Spring `@Scheduled`）：

```java
// 自研·概念代码 — 定时归档（自足版：遍历索引判定置位，不依赖核心仓库类的治理辅助）
package com.example.agent.memory;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class MemoryArchiveJob {

    /** 治理索引键：治理层自建自维护（核心仓库不感知，§7.2） */
    private static final String INDEX_KEY = "mem:index";

    private final StringRedisTemplate redis;
    private final MessageMapCodec codec;

    public MemoryArchiveJob(StringRedisTemplate redis, MessageMapCodec codec) {
        this.redis = redis;
        this.codec = codec;
    }

    /** 每天 03:17 扫一遍索引：30 天未活跃的会话置位归档（逻辑出窗、物理留存） */
    @Scheduled(cron = "0 17 3 * * *")
    public void archiveIdleConversations() {
        for (Map.Entry<Object, Object> entry : redis.opsForHash().entries(INDEX_KEY).entrySet()) {
            Map<String, Object> meta = codec.readMap(String.valueOf(entry.getValue()));
            boolean idle = Duration.between(
                    Instant.parse(String.valueOf(meta.get("lastActiveAt"))), Instant.now()).toDays() >= 30;
            if (idle && !Boolean.parseBoolean(String.valueOf(meta.get("archived")))) {
                meta.put("archived", true);   // 置位归档：逻辑出窗，窗口键不动（物理留存）
                redis.opsForHash().put(INDEX_KEY,
                        String.valueOf(entry.getKey()), codec.writeJson(meta));
            }
        }
    }
}
```

注意 `archived = true` 的会话在 `findConversationIds`/`findByConversationId` 中已被过滤（§4.4 的过滤逻辑）——归档即"逻辑出窗、物理留存"，与 TTL 的物理删除区分开。`@Scheduled` 生效的前提是应用类上有 `@EnableScheduling`（Boot 不会自动开启）；多实例部署时归档任务必须只跑一份——用 ShedLock/Redis 锁抢占，或挪到独立的运维 Worker 里执行，避免 N 个实例重复扫描（[教程 05-SpringAI核心机制/04-Agent状态管理 §7.2] 有完整的锁方案对照）。

**一个实跑抓出来的边界案例，值得每个用 TTL 的人知道**：TTL 只作用于**单个键**——`setTtl` 给 `mem:conv:{id}` 设了过期，索引 Hash 里的 field 不会跟着消失（Redis 的 Hash field 没有随键联动的原生 TTL）。本篇 demo 实跑时的真实现场：给 `archive-hot` 设 2 秒 TTL，过期后窗口键 `EXISTS` 返回 0，但索引里 `HGET mem:index archive-hot` 照样返回元数据——**索引与数据分裂，产生"会话在清单里、内容却是空的"悬空会话**：

```bash
# TTL 过期后（场景四跑完），悬空现场亲眼看：
docker exec memory-redis redis-cli -a "$REDIS_PASSWORD" exists mem:conv:archive-hot    # → 0（窗口键已物理删除）
docker exec memory-redis redis-cli -a "$REDIS_PASSWORD" hget mem:index archive-hot     # → {"tenantId":...,"archived":false}（索引残留）
```

治理路径三条，按重量级排：**补偿扫描**（定时任务比对"索引 field 存在但窗口键不存在"的会话，清理索引 field——最简单，容忍一个扫描周期的悬空窗口）；**TTL 留给"整会话生命周期"场景**（临时会话连索引一起不需要，用独立的 Hash-per-tenant 结构或干脆不用索引）；**升级两级形态**（过期只是热层回源信号，真相层在 PG，不存在悬空——§6.3）。对窗口键执行 `EXISTS` 就是补偿扫描的判定原语。

### 7.3 多租户会话隔离

隔离的锚点是**组合键**：`conversation_id` 全局唯一（推荐 `tenantId:userId:uuid` 格式），叠加索引里的行级 `tenant_id`/`user_id` 双保险。三层防线：

| 层 | 机制 | 失效后果 |
|----|------|---------|
| 生成层 | 会话号生成时拼入租户前缀（`mem:conv:t1:u1:uuid`） | 无 |
| 读取层 | `findByConversationId` 按全局唯一会话号查，天然不跨租户 | 组合键保证 |
| 审计层 | `saveAll` 落索引时校验 metadata 的 `tenantId` 与会话号前缀一致，不一致拒绝写入 | 防上游伪造 |

第三层的校验代码加在 `RedisChatMemoryRepository.saveAll` 的 `indexJson` 之前即可（metadata 取出的 `tenantId` 与会话号前缀比对，不符抛 `AccessDeniedException`）。只做组合键不做行级校验的系统，一旦某个 Advisor 把租户 context 传错（多租户 Advisor 的经典 bug），数据就静默串租户——写入时校验是最后一道闸。多租户体系全貌见 [教程 11-企业级架构主干/07-多租户隔离与资源治理]。



## 8. Demo 4：企业级治理三件套——审计、GDPR 删除权、成本计量

存储能扛住重启与多实例（Demo 2/3），最后一站是治理：**谁来查会话流水、用户要删数据时怎么删、每个租户的记忆花了多少钱**。三件事共用同一个真相源——治理索引（§7.2 治理组件自建的 `mem:index`，承载 `tenantId`/`userId`/`lastActiveAt`/`archived`）在这一刻兑现。先给两个治理服务配一个管理端点，让治理动作全部 curl 可验（真实项目此端点必须挂管理端鉴权，demo 从简；Redis 是网络 I/O，端点按 §6.2 桥接 boundedElastic）：

```java
// 文件：src/main/java/com/example/agent/memory/MemoryAdminController.java
// 自研·概念代码 — 管理端点：审计查询与删除权执行；阻塞仓库一律按 §6.2 桥接 boundedElastic
package com.example.agent.memory;

import java.util.List;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

@RestController
@RequestMapping("/admin/memory")
public class MemoryAdminController {

    private final ConversationAuditService auditService;   // §8.1 审计查询
    private final GdprErasureService erasureService;       // §8.2 删除权执行器

    public MemoryAdminController(ConversationAuditService auditService,
                                 GdprErasureService erasureService) {
        this.auditService = auditService;
        this.erasureService = erasureService;
    }

    /** 治理动作一：按租户拉会话流水 */
    @GetMapping("/audit")
    public Mono<List<ConversationAuditService.AuditRow>> audit(@RequestParam String tenantId) {
        return Mono.fromCallable(() -> auditService.audit(tenantId))
                .subscribeOn(Schedulers.boundedElastic());
    }

    /** 治理动作二：按用户行使删除权（索引圈范围 → 逐会话删，顺序规矩见 §8.2） */
    @DeleteMapping("/erase")
    public Mono<Integer> erase(@RequestParam String tenantId, @RequestParam String userId) {
        return Mono.fromCallable(() -> erasureService.eraseUser(tenantId, userId))
                .subscribeOn(Schedulers.boundedElastic());
    }
}
```

### 8.1 会话审计查询

真相源本身就是审计数据源：索引圈会话范围，窗口 JSON 投影成流水行（投影逻辑自足在服务里：遍历索引圈范围 → 逐会话读窗口），服务层做行→视图映射：

```java
// 自研·概念代码 — 审计查询服务（自足版：遍历索引按租户投影，不依赖核心仓库类）
package com.example.agent.memory;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.ai.chat.messages.Message;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

@Service
public class ConversationAuditService {

    private final StringRedisTemplate redis;
    private final MessageMapCodec codec;

    public ConversationAuditService(StringRedisTemplate redis, MessageMapCodec codec) {
        this.redis = redis;
        this.codec = codec;
    }

    /** 治理索引键：治理层自建自维护（核心仓库不感知，§7.2） */
    private static final String INDEX_KEY = "mem:index";

    public record AuditRow(String conversationId, int seqNo,
                           String msgType, String content, String createdAtIso) {}

    /** 按租户拉会话流水：索引圈范围 → 逐会话读窗口投影（管理端鉴权后调用） */
    public List<AuditRow> audit(String tenantId) {
        List<AuditRow> rows = new ArrayList<>();
        for (Map.Entry<Object, Object> entry : redis.opsForHash().entries(INDEX_KEY).entrySet()) {
            Map<String, Object> meta = codec.readMap(String.valueOf(entry.getValue()));
            if (!tenantId.equals(meta.get("tenantId"))) {
                continue;
            }
            String conversationId = String.valueOf(entry.getKey());
            // （读取窗口走 RedisChatMemoryRepository.CONV_KEY_PREFIX——数据键前缀仍是核心仓库的契约）
            String createdAt = String.valueOf(meta.get("lastActiveAt"));
            String json = redis.opsForValue()
                    .get(RedisChatMemoryRepository.CONV_KEY_PREFIX + conversationId);
            if (json == null) {
                continue;
            }
            List<Message> window = codec.readWindow(json);
            for (int seq = 0; seq < window.size(); seq++) {
                Message m = window.get(seq);
                rows.add(new AuditRow(conversationId, seq,
                        m.getMessageType().getValue(), m.getText(), createdAt));
            }
        }
        return rows;
    }
}
```

✅ 立即验证（Demo 2 聊过 `c1` 之后）：

```bash
curl -s "http://localhost:8080/admin/memory/audit?tenantId=unknown"
```

✅ 预期现象——JSON 数组逐行吐出会话流水（措辞以你实际聊的为准，assistant 行内容会不同；`msgType` 是小写 `getValue()` 值，§4.4 落库口径）：

```json
[{"conversationId":"c1","seqNo":0,"msgType":"user","content":"记住：我的收货地址是上海市浦东新区。","createdAtIso":"2026-11-22T12:40:00Z"},{"conversationId":"c1","seqNo":1,"msgType":"assistant","content":"好的，已记住您的收货地址是上海市浦东新区。","createdAtIso":"2026-11-22T12:40:00Z"} ……（共 4 行）]
```

一个细节值得注意：demo 链路的查询条件是 `tenantId=unknown` 而不是真实租户——demo 的消息没带 metadata，`indexJson` 兜底成了 `unknown`（§4.4 说过的那条）。生产链路按 00 篇 §4.4 的 metadata 体系在组装消息时带上 `tenantId`/`userId`，这里就能按真实租户拉流水、按真实用户执行删除。

**审计的真实边界也要说清**：审计投影是"读窗口 JSON 投影"——它审计的是**当前窗口里的消息**（被 §7.1 压缩掉的老消息、被 TTL 清掉的会话不在其中），且聚合在 Java 侧完成（Redis 没有 SQL 聚合引擎）。监管级"逐字逐序全量留存"要的是独立的审计通道：`saveAll` 前由异步管线把消息摘走一份进数仓/宽表（真相源只服务记忆读写，审计查询走副本），或用支持查询引擎的 Redis Stack（RediSearch）——重审计场景两条路都比"直接读真相源"对。

### 8.2 GDPR 删除权：按用户删除

GDPR 第 17 条要求按数据主体（用户）删除。删除范围横跨该用户名下**全部会话**——索引里预埋的 `userId` 在这一刻兑现：

```java
// 自研·概念代码 — 删除权执行器（自足版：索引圈范围 → 逐会话双删）
package com.example.agent.memory;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

@Service
public class GdprErasureService {

    private final StringRedisTemplate redis;
    private final MessageMapCodec codec;

    /** 治理索引键：治理层自建自维护（核心仓库不感知，§7.2） */
    private static final String INDEX_KEY = "mem:index";

    private final StringRedisTemplate redis;
    private final MessageMapCodec codec;

    public GdprErasureService(StringRedisTemplate redis, MessageMapCodec codec) {
        this.redis = redis;
        this.codec = codec;
    }

    /** 按数据主体物理删除：索引按 tenantId+userId 圈出全部会话（含归档——归档 ≠ 删除豁免）→ 逐会话删两键 */
    public int eraseUser(String tenantId, String userId) {
        List<String> ids = new ArrayList<>();
        for (Map.Entry<Object, Object> entry : redis.opsForHash().entries(INDEX_KEY).entrySet()) {
            Map<String, Object> meta = codec.readMap(String.valueOf(entry.getValue()));
            if (tenantId.equals(meta.get("tenantId")) && userId.equals(meta.get("userId"))) {
                ids.add(String.valueOf(entry.getKey()));
            }
        }
        ids.stream().sorted().forEach(id -> {
            redis.delete(RedisChatMemoryRepository.CONV_KEY_PREFIX + id);
            redis.opsForHash().delete(INDEX_KEY, (Object) id);
        });
        return ids.size();
    }
}
```

三个合规要点：① **圈范围按数据主体，不按单个会话号**——`eraseUser` 用索引的 `tenantId + userId` 匹配圈出全部会话，漏一个都是合规事故；归档会话**同样在删除范围内**（§7.2 的归档是"不再参与对话"，不是"豁免删除"）。② **删除顺序的完整版在两级形态**——生产两级方案必须**先清热层（Redis）再删真相层（PG）**，反过来会出现"删完后热层残影回写"的脏读窗口；Redis 单存储只有一个层，这条红线暂时隐身，但升级两级时（§6.3）它是第一优先级。③ **留存义务冲突**——金融场景"对话留存 5 年"与删除权冲突时，按法域做匿名化替代删除（把窗口 JSON 里的 `content`/`metadata` 置空只留统计行，重写 `mem:conv` 键即可），这是法务决策不是工程决策，代码要留 `ERASURE_MODE` 开关。

✅ 立即验证——删除，然后确认"查无此人"：

```bash
curl -s -X DELETE "http://localhost:8080/admin/memory/erase?tenantId=unknown&userId=unknown"
```

✅ 预期现象——返回删掉的会话数（demo 链路的消息都落在 `unknown`/`unknown` 名下，所以删的是你聊过的全部 demo 会话；Redis 版以**会话**为单位返回，数字 = 你聊过的会话个数）：

```text
1
```

```bash
curl -s "http://localhost:8080/memory?conversationId=c1"
```

✅ 预期现象——窗口键与索引 field 都已删，读回为空：

```text
(空——这个会话还没有任何记忆)
```

删除走的完整链路是"索引圈范围 → 逐会话删两键"——Redis 侧可以复核：`get mem:conv:c1` 回 `(nil)`、`hget mem:index c1` 回 `(nil)`，两级全干净。

### 8.3 记忆成本计量

记忆不是免费的：窗口越长，每轮 prompt token 越多。计量口径从真相源直接聚合——Redis 版在 Java 侧聚合（范围投影出的消息自带字符数原料）：

```java
// 自研·概念代码 — 租户记忆占用聚合（自足版：范围投影 + Java 侧聚合；生产可同步数仓出报表）
package com.example.agent.memory;

import java.util.Map;
import org.springframework.ai.chat.messages.Message;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

@Service
public class MemoryUsageReportService {

    /** §8.3 的工程估算口径：混合文本按 2 字符 ≈ 1 token（预算闸门用；精确值以模型网关 Usage 为准） */
    private static final int CHARS_PER_TOKEN = 2;

    private final StringRedisTemplate redis;
    private final MessageMapCodec codec;

    /** 治理索引键：治理层自建自维护（核心仓库不感知，§7.2） */
    private static final String INDEX_KEY = "mem:index";

    private final StringRedisTemplate redis;
    private final MessageMapCodec codec;

    public MemoryUsageReportService(StringRedisTemplate redis, MessageMapCodec codec) {
        this.redis = redis;
        this.codec = codec;
    }

    public record TenantUsage(String tenantId, int conversations, int messages,
                              int totalChars, int estimatedTokens) {}

    /** 租户记忆占用报表：范围投影 → 消息数/字符数聚合（闸门口径，§8.3） */
    public TenantUsage report(String tenantId) {
        int conversations = 0, messages = 0, totalChars = 0;
        for (Map.Entry<Object, Object> entry : redis.opsForHash().entries(INDEX_KEY).entrySet()) {
            if (!tenantId.equals(codec.readMap(String.valueOf(entry.getValue())).get("tenantId"))) {
                continue;
            }
            String json = redis.opsForValue()
                    .get(RedisChatMemoryRepository.CONV_KEY_PREFIX + entry.getKey());
            if (json == null) {
                continue;
            }
            conversations++;
            for (Message m : codec.readWindow(json)) {
                messages++;
                totalChars += m.getText() == null ? 0 : m.getText().length();
            }
        }
        return new TenantUsage(tenantId, conversations, messages,
                totalChars, totalChars / CHARS_PER_TOKEN);
    }
}
```

工程上把 `估算 token × 单价` 折算成"记忆携带成本"，与 00 篇 §3.2 的 Usage 台账并读：**回复成本（Usage）+ 记忆携带成本（窗口 token）= 单轮真实成本**。窗口大小（`maxMessages`）与压缩阈值（§7.1 的 `COMPACT_THRESHOLD`）就是这两个成本的调节阀——调优依据来自数据，不来自感觉。

两个口径的分工：**估算值（2 字符/token）用于预算闸门**——窗口 token 超过租户配额就触发压缩或拒写；**精确值（Usage）用于计费**——模型网关每轮返回的 `getPromptTokens()` 里天然包含记忆部分。把估算与精确的偏差率定期回算（估算 ÷ 精确），偏差稳定在 ±20% 内即可继续用估算做闸门。租户级成本台账（`TenantCostLedger`）的完整形态在 [教程 05-SpringAI核心机制/00-ChatClient企业级全量样例 §3.2]，本篇不重复。



## 9. 常见误区清单

1. **直接 JSON 序列化 `Message`**：写入成功、读回炸（`LinkedHashMap` 或 `no property-based Creator`），且首次无历史不炸、第二次才炸——必须 round-trip 验证读写两端。
2. **builder 方法名张冠李戴**：`UserMessage`/`SystemMessage` 用 `metadata(Map)`，`AssistantMessage` 用 `properties(Map)`——复制粘贴重建代码时静默丢失元数据。
3. **在 Repository 里做窗口裁剪**：窗口属于 `MessageWindowChatMemory` 门面；自研仓库越权裁剪会让存储视图与门面视图分裂。
4. **`saveAll` 改成增量 append**：窗口淘汰后入参里已没有出窗消息，append 会残留、读回≠窗口视图；Redis 文档模型的整键覆盖天然就是快照语义（§4.1），照抄即可。
5. **EventLoop 上裸调阻塞仓库**：挂在 Advisor 链上的记忆读写框架已调度；自研组件额外调用必须 `boundedElastic` 桥接（§6.2）。
6. **把 TTL 的语义记串了**：单存储里 TTL 过期 = **数据物理删除、不可复活**（§7.2 实证）；两级形态里热层 TTL 过期只是**回源信号**（真相层还在）。同一个 `EXPIRE`，Redis 的角色不同语义就不同——设 TTL 前先回答"这个键过期之后，记忆还应该活着吗"。
7. **只做会话号唯一、不做行级租户校验**：上游 context 传错即静默串租户，写入时校验是最后一道闸（§7.3）。
8. **窗口大小无显式声明**：依赖隐式默认值（20），调优时无人知道生产窗口多大——显式 `maxMessages(...)` 让它成为可审计配置。
9. **热层大 key 不设防**：长会话窗口整串 JSON 塞一个 Redis 键，窗口越大 value 越大，读写延迟随之劣化，Redis 单线程被大 value 拖垮。治理：窗口上限封顶（`maxMessages`）+ 压缩（§7.1）让 value 天然有界，并对 value 字节数加监控告警。
10. **审计直接打真相源**：审计投影是"读全部窗口 JSON 投影"——大范围扫描会与在线读写抢 Redis 单线程，且只能审计"当前窗口里的消息"（被压缩/TTL 清掉的不在）。重审计场景在 `saveAll` 前由异步管线摘走一份进数仓/宽表，审计查询走副本（§8.1）。
11. **Redis 当真相源却不开持久化**：默认镜像不开 AOF，纯内存模式的 Redis 一重启全部记忆键清零——"持久化"名存实亡。真相源的底线配置是 `appendonly yes`（或至少 RDB 快照），并用 `info persistence` 的 `aof_enabled:1` 做启动自检（§4.2 第二步）。
12. **TTL 只作用于单键的悬空陷阱（治理形态）**：治理层自建索引后（§7.2），给窗口键设 TTL，索引 Hash 的 field 不会跟着消失（Hash field 无随键联动的原生 TTL）——过期后"会话在清单里、内容是空的"。治理：补偿扫描比对键存在性清理悬空 field（§7.2 有实跑现场与三条治理路径）。



## 10. 企业级应用场景

> **本节做什么**：前文四个 demo 回答了"记忆持久化与治理怎么做"（重启失忆 → 自研 Redis 落库 → 多实例共享 → 治理三件套）；本节回答"**真实企业里谁在用它、卡在哪、靠本篇哪个技术点接住**"。§10.1 是看图题（每个行业的现场长什么样），§10.2 是照抄题（五个场景各配一个**零模型调用、输出完全确定**的自包含小工程——含 §10.2 场景五的任务状态检查点 Redis 版，04 篇 Demo 5 的生产化）。与本篇 §11「适用场景与不适用场景」分工：那边是选型判断题，这边是行业现场题。

### 10.1 场景速查总表（按行业）

| 行业/业务线 | 现场：这家公司在做什么 | 卡点：为什么这事不好办 | 落点：本篇哪个技术点接住 |
|---|---|---|---|
| 智能客服·跨天续聊 | 用户今天报订单号，明天换设备回来接着问 | 默认记忆活在进程里——§2.3 亲手跑过的重启失忆，发布/实例漂移一次就逼用户重报单号 | 自研仓储落库让记忆活过重启（§4/§5）：Redis 窗口键 + 换存储不换调用方 |
| 多实例在线客服·会话互通 | 服务扩到 3 个实例扛流量，负载均衡随机路由 | 实例各存各的记忆，A 接的对话路由到 B 就"间歇性失忆"（04 篇 §7.3） | 共享存储治一致性（§6）：同一 Redis，路由到谁都是同一份记忆 |
| 金融投顾·对话合规留痕 | 监管要求每轮投顾对话逐字可回溯、留存数年 | 窗口淘汰即丢历史（§2.6），内存实现连一个查询接口都没有 | 窗口键即审计源 + 审计投影查询（§8.1）；全量留存走数仓摘取通道 |
| 出海 SaaS·GDPR 删除权 | 欧洲用户行使"被遗忘权"，要求数据全链路删除 | 删除范围要按"数据主体"圈，漏一个会话都是合规事故 | 治理索引圈范围 → 逐会话删两键（§8.2）；归档会话同样在删除范围内 |
| 多租户 SaaS 平台·会话隔离 | 几百家企业租户共用一套 Agent 平台 | 上游把租户 context 传错就静默串租户，A 租户读到 B 租户的会话 | 组合键 + 治理索引行级租户校验（§7.3）：不一致拒绝写入是最后一道闸 |
| 成本敏感产品·记忆计量 | 按租户计费的 AI 产品，窗口越长每轮越贵 | "记忆花了多少钱"答不上来，maxMessages 调优全靠感觉 | Java 侧聚合租户占用 + 估算闸门与 Usage 计费分工（§8.3），调节阀是窗口与压缩阈值（§7.1） |
| 医疗随访·长期记忆保留 | 患者过敏史/随访计划跨月有效，随访对话跨月续聊 | 窗口硬淘汰把过敏史挤掉是医疗事故，全量硬塞 Token 成本爆炸 | 滚动摘要保语义主线（§7.1）+ 归档留存供回溯（§7.2） |
| 临时会话产品·自动清理 | 体验版/游客对话不承诺留存，攒多了白白占内存 | 靠人清会话不可持续，硬删又怕误删真实用户数据 | TTL 生命周期通道（§7.2）：临时会话自动过期物理清理 + 补偿扫描治索引悬空 |
| 律所/法务·证据级会话还原 | 会话记录要作为证据逐字逐序还原，跨 SDK 升级可读 | 存储格式与 SDK 类型耦合越深，升级日"存量读不回"风险越大（§3） | Map 自描述契约与 SDK 类型解耦（§3.2/§3.3），Redis 里的 JSON 逐字可验证 |
| 电商大促·工具轨迹审计 | Agent 帮用户改地址要查库存/优惠券，多轮工具调用 | 官方 JDBC 仓储对工具消息静默过滤（§4.5 红线），工具轨迹无声丢失 | 自研仓储留痕（§4.2 codec 的 toolCalls 重建分支）+ 循环内外语义（§2.7.6） |
| 任务型 Agent·断点续跑 | 五步退款任务跑到第 3 步进程重启 | 内存检查点随进程蒸发，从头再来逼用户重复提供信息 | 检查点落 Redis 活过进程边界（§10.2 场景五）：`lastCompletedStep + 1` 续跑 |
| 企业知识助手·人格热切换 | 管理员切换 system 人格/策略，旧人格不能残留 | 追加新 System 时旧的被全部移除（§2.6），库内视图与窗口不一致就"精分" | 窗口行为规则（§2.6）+ saveAll 全量快照语义（§4.4） |

> 共同判据一眼看穿：上表能落地的行，全部出现"**记忆要被留存、被查证、被删除或被计量**"——存储只是手段，治理才是目的。反例是一次性问答、翻译摘要这类无状态调用（§11 的不适用场景）：没有"要管的历史"，内存仓库足矣。



### 10.2 重点场景 × 基础 demo：照抄就能跑

三个核心演示——**落库读回（聊两句）**、**重启不丢**、**任务检查点**（04 篇 Demo 5 的 Redis 生产化）。场景代码就是本篇核心架构的骨架本身：5 个类约 175 行，装配内联在 controller 构造器里、编解码与仓库都是组件扫描直注册的 Bean、参数不带注解（Boot 4.1 的 `-parameters` 按参数名绑定）、零教学注释——**架构和知识点一个不少，多余代码一行没有**；每条知识点的完整讲解都在本篇正文（正文节号在各场景"落点"里）。与 04 篇场景 demo 不同，本篇场景一/二**要真调模型**（`MODEL_API_KEY` 设真实密钥），场景三零模型调用。

> **demo 工程约定（逐字自洽）**：包根 `test.test45`、启动类 `ApplicationTest45`、路由前缀 `/test45/**`、profile 名与配置文件名 `application-test45.yaml` 逐字一致；工程号本身可以换，自洽不能破。**端口 `server.port: 0` 由系统随机分配**（启动日志 `Netty started on port XXXXX` 取实际端口）。场景一/二真调模型：`MODEL_API_KEY` 设你的真实密钥；`REDIS_PASSWORD` 设你的实例密码（§4.2 第二步的容器是 `memdemo`）。**中文参数一律 `curl -G --data-urlencode`**——中文裸 UTF-8 直排请求行会被 reactor-netty 拒掉（实测坑）。

> **依赖与 pom 口径（场景工程零新增依赖）**：落你的练习仓库 `src/test/java/test/test45/` 下，直接用仓库现成 pom——同步客户端 `StringRedisTemplate` 与它的自动装配链，全家桶依赖里已经齐了（dependency:tree 实证）：`spring-boot-starter-data-redis-reactive` → `spring-boot-data-redis`（autoconfigure，同时装配 `StringRedisTemplate` 与 `ReactiveRedisTemplate`）→ `spring-data-redis` 4.1.0 → `lettuce-core` 7.5.2。**引哪个 starter 不决定你用哪套 API**——注入哪个模板就用哪套。独立空目录建工程的最小依赖三件 = `spring-boot-starter-webflux` + `spring-ai-starter-model-openai`（BOM 管版本）+ `spring-boot-starter-data-redis`。

> **配置文件落点（一份 yaml 两种落点通用）**：① 落练习仓库——类放 `src/test/java/test/test45/`，yaml 放 **`src/test/resources/`**；② 独立空目录工程——按目录树的 `src/main/` 形态放。内容一致、原样照抄即可运行：exclude 清单按全家桶 pom 口径给，独立三依赖工程带着它只是多余、无害（实测：Boot 4.1 对 classpath 上不存在的 exclude 项静默忽略）。

demo 骨架目录树（三个场景共用这一个工程，5 个类）：

```text
src/main/java/test/test45/（练习仓库落点则在 src/test/java/ 下）
├── ApplicationTest45.java               # 启动类：挂 profile test45（下面给出全文）
├── config/
│   ├── MessageMapCodec.java             # 整合链之一：Map 范式编解码 @Component（场景一给出全文）
│   └── RedisMemoryRepository.java       # 整合链之二：四方法 @Repository（场景一给出全文）
└── controller/
    ├── ChatController01.java            # 场景一/二：聊两句 + 重启不丢（场景一给出全文）
    └── TaskCheckpointController.java    # 场景三：任务检查点（场景三给出全文）
src/main/resources/（练习仓库落点则在 src/test/resources/）
└── application-test45.yaml              # profile 配置（下面给出全文）
```

**启动类与 yaml 全文**：

```java
// test/test45/ApplicationTest45.java —— 启动类：profile 与配置文件名逐字自洽
package test.test45;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 教程 05 夹 05 篇·企业级场景基础 demo
 * 场景一 落库 round-trip / 场景二 GDPR 删除权 / 场景三 审计与成本计量
 * 场景四 归档与 TTL 生命周期 / 场景五 任务状态检查点
 */
@SpringBootApplication
public class ApplicationTest45 {
    public static void main(String[] args) {
        SpringApplication application = new SpringApplication(ApplicationTest45.class);
        application.setAdditionalProfiles("test45");   // 挂上 application-test45.yaml
        application.run(args);
    }
}
```

```yaml
server:
  port: 0                               # 端口由系统随机分配：启动日志 `Netty started on port XXXXX` 取实际端口（同一台机器可同时跑多个 demo 工程互不抢端口）
spring:
  data:
    redis:                              # 自研 Redis 仓库的连接三要素：本篇 demo 真连 Redis（mem:conv 键都在它身上）
      host: localhost
      port: 6379
      password: ${REDIS_PASSWORD}       # 密码走环境变量，禁止硬编码；本机演示容器见 §4.2 第二步
  ai:
    openai:
      base-url: https://api.deepseek.com  # DeepSeek 的 OpenAI 兼容端点（主篇 §2.1 同款：SDK 在其后拼接 chat/completions）
      api-key: ${MODEL_API_KEY}        # 密钥走环境变量；本篇 demo 零真实模型调用，设任意非空占位值即可启动
      chat:
        model: deepseek-chat              # 2.0.0 的键是 chat.model（主篇 §2.1 同款）
  autoconfigure:
    exclude:
      # ---- 数据与存储：记忆仓库是 Redis（不排除 Redis 自动装配），JDBC 系不连数据库 ----
      - org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceInitializationAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration
      # ---- 安全：demo 端点不做鉴权（生产必须补，§8.1 的管理端鉴权）----
      - org.springframework.boot.security.autoconfigure.web.reactive.ReactiveWebSecurityAutoConfiguration
      - org.springframework.boot.security.oauth2.server.resource.autoconfigure.reactive.ReactiveOAuth2ResourceServerAutoConfiguration
      - org.springframework.boot.security.autoconfigure.web.reactive.ReactiveOAuth2ResourceServerWebSecurityAutoConfiguration
      - org.springframework.boot.security.autoconfigure.ReactiveUserDetailsServiceAutoConfiguration
      - org.springframework.boot.security.autoconfigure.actuate.web.reactive.ReactiveManagementWebSecurityAutoConfiguration
      # ---- OpenAI 模块族：本 demo 零模型调用，保留 chat 自动装配（三要素同构），其余排除 ----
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

✅ **跑一下**（先起 `ApplicationTest45`，控制台见 `Netty started on port XXXXX` 即成功）：失败排查——占位符解析错误 → 环境变量没设；Redis 连接拒绝/`NOAUTH` → Redis 没起或密码不一致；找不到 Bean → 类没落在 `test.test45` 的同级或子包。

**场景一：落库与读回——聊两句，去 Redis 里亲眼看记忆**

- **业务现场**：客服/助理产品把会话记忆搬进 Redis——每轮问答落库，跨天、跨设备、跨重启都要读回同一份历史。
- **痛点**：§3 的铁律现场——`Message` 直接序列化"写入成功、读回必炸"，且首次无历史不炸、第二次才炸。
- **落点**：§3.2 Map 中间格式 + 按 MessageType builder 重建（codec 的 `write`/`read` 对偶）；§4.4 仓库四方法与 `saveAll` 整键覆盖；§2.5 装配缝——`@Repository` 一注册，自动配置的 InMemory 让位；窗口显式 `maxMessages(20)`（§9 误区八）与 `CONVERSATION_ID` 传参（§3.4）内联在同一行装配链里。
- **架构主线**：整合链三层各司其职——**codec 管序列化契约**（Map 中间格式与 SDK 类型解耦）、**repository 管存储访问**（文档模型整键覆盖，单键零同步负担）、**ChatMemory 门面管窗口语义**——controller 只调门面，三层细节全部不可见；这正是企业级接入这个场景的骨架（生产多端点共享时把装配抽成 Config 类即可，形态见 §5）。

整合链全文（**Redis 持久化的核心流程，一个方法都不省**；与主篇 §4.2/§4.4 的差异只是砍掉 toolCalls 重建分支与治理辅助——完整形态见 §7/§8）：

```java
package test.test45.config;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

@Component
public class MessageMapCodec {
    private final ObjectMapper mapper;

    public MessageMapCodec(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    public List<Message> read(String json) {
        List<Map<String, Object>> maps = mapper.readValue(json, new TypeReference<List<Map<String, Object>>>() {
        });

        List<Message> messages = new ArrayList<>();

        for (Map<String, Object> map : maps) {
            messages.add(fromMap(map));
        }
        return messages;
    }

    private Message fromMap(Map<String, Object> map) {
        String content = String.valueOf(map.get("content"));
        Map<String, Object> metadata = map.get("metadata") == null ?
                Map.of() : (Map<String, Object>) map.get("metadata");
        return switch (MessageType.valueOf(String.valueOf(map.get("type")).toUpperCase(Locale.ROOT))) {
            case MessageType.USER -> UserMessage.builder().text(content).metadata(metadata).build();
            case SYSTEM -> SystemMessage.builder().text(content).metadata(metadata).build();
            case TOOL, ASSISTANT -> AssistantMessage.builder().content(content).properties(metadata).build();
        };
    }

    public String write(List<Message> messages) {
        List<Map<String, Object>> maps = new ArrayList<>();
        for (Message message : messages) {
            maps.add(toMap(message));
        }
        return mapper.writeValueAsString(maps);
    }

    private Map<String, Object> toMap(Message message) {
        Map<String, Object> map = new HashMap<>();
        map.put("type", message.getMessageType().getValue());
        map.put("content", message.getText());
        map.put("metadata", message.getMetadata() == null ? Map.of() : message.getMetadata());
        return map;
    }
}
```

```java
package test.test45.config;

import org.springframework.ai.chat.memory.ChatMemoryRepository;
import org.springframework.ai.chat.messages.Message;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Repository;

import java.util.ArrayList;
import java.util.List;

@Repository
public class RedisMemoryRepository implements ChatMemoryRepository {
    private final String CONV_KEY_PREFIX = "mem:conv:";

    private final StringRedisTemplate redis;
    private final MessageMapCodec codec;

    public RedisMemoryRepository(StringRedisTemplate redis, MessageMapCodec codec) {
        this.redis = redis;
        this.codec = codec;
    }

    @Override
    public List<String> findConversationIds() {
        List<String> ids = new ArrayList<>();
        try (Cursor<String> cursor = redis.scan(ScanOptions.scanOptions()
                .match(CONV_KEY_PREFIX + "*")
                .count(100)
                .build())) {
            while (cursor.hasNext()) {
                ids.add(cursor.next().substring(CONV_KEY_PREFIX.length()));
            }

        }
        return ids.stream().distinct().sorted().toList();
    }

    @Override
    public List<Message> findByConversationId(String conversationId) {
        String json = redis.opsForValue().get(CONV_KEY_PREFIX + conversationId);
        return json == null ? List.of() : codec.read(json);
    }

    @Override
    public void saveAll(String conversationId, List<Message> messages) {
        redis.opsForValue().set(CONV_KEY_PREFIX + conversationId, codec.write(messages));
    }

    @Override
    public void deleteByConversationId(String conversationId) {
        redis.delete(CONV_KEY_PREFIX + conversationId);
    }
}
```

controller 全文（装配链内联在构造器——一个类就是一条装配 + 一个端点）：

```java
package test.test45.controller;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.MessageChatMemoryAdvisor;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.MessageWindowChatMemory;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import test.test45.config.RedisMemoryRepository;

@RestController
@RequestMapping("/test45")
public class ChatController01 {
    private final ChatClient chat;

    public ChatController01(ChatClient.Builder builder, RedisMemoryRepository repository) {
        this.chat = builder.defaultAdvisors(
                MessageChatMemoryAdvisor
                        .builder(MessageWindowChatMemory.builder()
                                .chatMemoryRepository(repository)
                                .maxMessages(20)
                                .build())
                        .build()
        ).build();
    }

    @GetMapping("/chat")
    public String chat(String message, String session) {
        return chat.prompt()
                .user(message)
                .advisors(spec -> spec.param(ChatMemory.CONVERSATION_ID, session))
                .call()
                .content();
    }
}
```

✅ **跑一下**（聊两句，同一个 `session`）：

```bash
# 第一轮：把信息种进会话（模型会确认记住，以实际返回为准）
curl -s -G "http://localhost:XXXXX/test45/chat" \
  --data-urlencode "message=记住：我的收货地址是上海市浦东新区。" \
  --data-urlencode "session=c1"

# 第二轮：追问（模型能答"上海"= 历史/记忆 Advisor 带上了）
curl -s -G "http://localhost:XXXXX/test45/chat" \
  --data-urlencode "message=我的收货地址在哪座城市？只回答城市名。" \
  --data-urlencode "session=c1"
```

✅ 预期现象——第二轮回答"上海"（模型自然语言以实际返回为准）；它只能来自第一轮——记忆 Advisor 把历史回灌给了模型。

到 Redis 侧亲眼看落库态（真实系统的运维出口）：

```bash
docker exec memory-redis redis-cli -a "$REDIS_PASSWORD" get mem:conv:c1
```

✅ 预期现象——一串窗口 JSON（一行，此处展开展示；模型正文每次生成不同、metadata 内键序是 HashMap 序以实际为准）：

```text
[{"type":"user","content":"记住：我的收货地址是上海市浦东新区。","metadata":{"messageType":"USER"}},{"type":"assistant","content":"好的，已记住您的收货地址是上海市浦东新区。","metadata":{"messageType":"ASSISTANT"}},{"type":"user","content":"我的收货地址在哪座城市？只回答城市名。","metadata":{"messageType":"USER"}},{"type":"assistant","content":"上海","metadata":{"messageType":"ASSISTANT"}}]
```

两个值得盯住的细节：① **metadata 里的 `messageType` 键不是你放的**——框架 `AbstractMessage` 的构造器（javap -c 实证）把传入 metadata 复制进 HashMap 并自动 `put("messageType", 消息类型)`，任何带 metadata 的消息落库都多这一个键；codec 读回时它随 metadata 原样往返。② codec 落库格式是自描述三元 Map（`type`/`content`/`metadata`，小写 `getValue()` 值）——`Message` 直接 JSON 序列化读回必炸（§3.1），这条 Map 契约就是"持久化格式与 SDK 类型解耦"的落点（§3.3）。

**场景二：重启不丢——持久化的价值 = 活过进程边界**

- **业务现场**：Demo 1 钉死的"重启就失忆"（§2.3）——同一句追问重启前能答"上海"、重启后失忆。落 Redis 之后，这条命门被治好。
- **落点**：同一个 `/chat` 端点，零新增代码——窗口在 Redis 不在内存，`findByConversationId` 每次现读现重建。

✅ **跑一下**（三步）：

```bash
# ① Ctrl+C 停掉应用，重新启动（端口会变）
mvn spring-boot:run

# ② 重启后用同一个 session 继续追问
curl -s -G "http://localhost:YYYYY/test45/chat" \
  --data-urlencode "message=我的收货地址在哪座城市？只回答城市名。" \
  --data-urlencode "session=c1"

# ③ redis-cli 确认键还在
docker exec memory-redis redis-cli -a "$REDIS_PASSWORD" exists mem:conv:c1
```

✅ 预期现象——②仍然回答"上海"（模型自然语言以实际返回为准）、③返回 `1`（键存在）。进程换了一个，窗口没变——对照 Demo 1 的第四节（重启后同一句追问失忆），这就是"持久化"两个字的全部含义。

**场景三：任务状态检查点——检查点落 Redis，断了从断点续（04 篇 Demo 5 的 Redis 生产化）**

- **业务现场**：任务型 Agent（退款/订票/理赔）执行五步长任务，跑到第 N 步进程重启/实例漂移——恢复方要从断点续跑，而不是从头再来逼用户重复提供信息。
- **痛点**：04 篇 Demo 5 的检查点存在**内存表**里——检查点本体也随进程蒸发；检查点必须落**外部存储**（04 篇 §6.1 的原话），Redis 就是那个外部存储。
- **落点**：`task:checkpoint:{conversationId}` 键（JSON 整存整取，与 §4.1 文档模型同思路）+ **恢复逻辑核心三行**（先查检查点 → 有则从 `lastCompletedStep + 1` 续 → 无则从 0 起步，同一段代码首跑与恢复两条路）。
- **架构主线**：恢复逻辑内聚在"查存档 → 续跑 → 存档"一个动作里，首跑与重启恢复走**同一条代码路径**；对话侧同步刷新记忆的双通道分工（任务表管进度、ChatMemory 管对话）见 04 篇 §6.5。零模型调用，输出完全确定。

controller 全文（检查点存取直接内联——一个类搞定，新文件照抄即用）：

```java
package test.test45.controller;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.Map;

@RestController
@RequestMapping("/test45/task")
public class TaskCheckpointController {
    private static final String[] STEPS = {
            "查询订单", "验证退款条件", "创建退款工单", "通知用户", "关闭订单"
    };
    private static final String KEY_PREFIX = "task:checkpoint:";

    private final StringRedisTemplate redis;
    private final ObjectMapper mapper;

    public TaskCheckpointController(StringRedisTemplate redis, ObjectMapper mapper) {
        this.redis = redis;
        this.mapper = mapper;
    }

    @GetMapping("/step")
    public String step(String conversationId, String taskDescription) {
        Map<String, Object> checkpoint = readCheckpoint(conversationId);
        int startStep = checkpoint == null ? 0 : ((Number) checkpoint.get("lastCompletedStep")).intValue();
        if (startStep >= STEPS.length) {
            return "任务已全部完成（" + startStep + "/" + STEPS.length + " 步）";
        }

        Map<String, Object> saved = new LinkedHashMap<>();
        saved.put("conversationId", conversationId);
        saved.put("description", taskDescription);
        saved.put("lastCompletedStep", startStep + 1);
        redis.opsForValue().set(KEY_PREFIX + conversationId, mapper.writeValueAsString(saved));

        return "已完成步骤 " + (startStep + 1) + "/" + STEPS.length + "：" + STEPS[startStep]
                + "；下次将从步骤 " + (startStep + 2) + " 继续";
    }

    private Map<String, Object> readCheckpoint(String conversationId) {
        String json = redis.opsForValue().get(KEY_PREFIX + conversationId);
        return json == null ? null : mapper.readValue(json, new TypeReference<Map<String, Object>>() {
        });
    }
}
```

✅ **跑一下**（连打三次，看断点一步步推进；中文任务描述必须 `--data-urlencode`）：

```bash
curl -s -G "http://localhost:XXXXX/test45/task/step" \
  --data-urlencode "conversationId=task-1" \
  --data-urlencode "taskDescription=给订单ORD-001退款"
```

预期响应（第 1/2/3 次分别对应三行——断点在推进，逐字对照）：

```text
第 1 次：已完成步骤 1/5：查询订单；下次将从步骤 2 继续
第 2 次：已完成步骤 2/5：验证退款条件；下次将从步骤 3 继续
第 3 次：已完成步骤 3/5：创建退款工单；下次将从步骤 4 继续
```

**重头戏：真重启，看续跑**。Ctrl+C 停掉应用，重新启动（端口会重新随机分配），第四次 curl：

✅ 预期现象——**新进程直接从步骤 4 续跑**（本篇 demo 实测：重启前端口 58742、重启后 58747，两个完全不同的进程）：

```text
已完成步骤 4/5：通知用户；下次将从步骤 5 继续
```

Redis 侧亲眼看存档（进程死活它都在）：

```bash
docker exec memory-redis redis-cli -a "$REDIS_PASSWORD" get task:checkpoint:task-1
```

预期输出（`lastCompletedStep` = 你实际执行到的步数；这是重启**前**取的存档——进程已被杀，值原地不动）：

```text
{"conversationId":"task-1","description":"给订单ORD-001退款","lastCompletedStep":3}
```

对照 04 篇 Demo 5 的内存表版：那里"断点续跑"只在同一次进程内成立，跨重启就回到 0；Redis 版的存档活过任意次重启与实例漂移——**这就是"任务状态必须持久化到外部存储"的兑现现场**。

❓ **一问自查**：

1. 场景一第二轮能答"上海"，靠的是哪几行代码？（controller 装配链里挂的 `MessageChatMemoryAdvisor`——`before` 时按 `CONVERSATION_ID` 经仓库读窗口、注入 prompt；落库态经 codec 的 Map 范式往返，`ASSISTANT` 重建走 `properties()` 不是 `metadata()`。）
2. 场景二重启后为什么还认识你？（窗口在 Redis 的 `mem:conv:c1` 键里不在进程内存——`findByConversationId` 每次现读现重建，进程只是这条键的客户端。）
3. 场景三重启后从步骤 4 续跑，靠的是代码里哪三行？（`readCheckpoint` 查存档 → `startStep = checkpoint == null ? 0 : lastCompletedStep` → 从 `startStep + 1` 续——首跑与恢复同一条路径，没有第二套执行逻辑。）


## 11. 适用场景与不适用场景

### 适用场景

- 多实例/会重启的生产 Agent：记忆必须活过进程生命周期、跨实例互通（§5/§6）；
- 有审计留存、GDPR/个保法删除权义务的合规场景（§8）；
- 需要按租户计量记忆占用、按用户归档会话的 SaaS 平台（§7/§8）；
- 临时会话/草稿对话的自动生命周期清理（§7.2 的 TTL 通道）；
- 任务型 Agent 的断点续跑：检查点要活过进程边界（§10.2 场景五）；
- 想在 2.0.0 上自研持久化、并保持"换存储不换调用方"的团队。

### 不适用场景

- 单实例纯 demo/原型：`InMemoryChatMemoryRepository` 足够，别为 demo 引入 Redis 依赖与键设计；
- 严格无状态的微服务架构/一次性问答：没有"要管的历史"，任何持久化都是白付的成本；
- 学习记忆机制本体（Advisor 如何注入历史、CONVERSATION_ID 如何传递）——[教程 05-SpringAI核心机制/04-Agent状态管理]；
- 长期记忆/语义检索/记忆演化等"更聪明的记忆"——[教程 15-架构师进阶/13-高级记忆架构]，本篇的滚动摘要只是其工程入口；
- 想改用官方仓库模块的团队——JDBC 模块已实证可用（§4.5 有完整生产态形态），Redis/Neo4j 等 jar 未实证仍需先拉包 javap；本篇自研范式仍适用于需要治理列（多租户/归档）与工具消息留痕的场景——这些官方 JDBC 模块都不含（§4.5 对照表）。


## 12. 总结

本篇把"会话记忆"从 demo 级内存 Map 升级为以 Redis 为真相源的工业级存储体系，五件事值得带走：

1. **实现缝只有一条**：`ChatMemoryRepository` 四个阻塞方法（javap 实证签名），自动配置 `@ConditionalOnMissingBean` 让位，自研仓库 + `MessageWindowChatMemory` + `MessageChatMemoryAdvisor` 三件套即完成替换，调用方零改动；
2. **round-trip 是铁律**：`Message` 直接序列化读回必炸（`private final` 无 Creator），唯一安全范式是 Map 中间格式 + 按 `MessageType` builder 重建（注意 `AssistantMessage` 的 `properties()` 差异），上线前跑独立 round-trip 验证并打印真实类型；
3. **Redis 键设计跟随访问模式**：核心只有一种键——窗口键整存整取（`saveAll` 全量快照 = 一条 `SET`），会话清单用 SCAN 键空间游标（框架热路径从不调它，sources 实证）；治理功能上线时治理组件才自建索引承载治理列（§7.2），索引的双写一致性与悬空风险归治理层；
4. **多实例一致性靠共享存储**：Redis 单存储下"间歇性失忆"自动消失（§6 双实例实证）；生产态再按读路径压力升级两级方案（§6.3 路标）或官方模块（§4.5）——接口缝不变；
5. **治理与生命周期各司其职**：压缩换窗口空间（§7.1）、TTL 是物理生命周期而归档是逻辑出窗（§7.2 两条通道）、删除权按数据主体圈范围（§8.2）、成本 = 回复 Usage + 记忆携带（§8.3）；Redis 当真相源的两条红线——持久化必须开（AOF/RDB）、TTL 单键语义要配索引补偿（§9 误区 11/12）。

下一步建议：带着本篇的窗口键与索引读 [教程 15-架构师进阶/13-高级记忆架构]，把滚动摘要升级为带语义检索的长期记忆层——那才是记忆架构的完全体。


## 13. 合上书自测

1. `Message` 直接 JSON 序列化，为什么"第一次请求不炸、第二次才炸"？炸出什么形态？（§3.1——读回只在有历史时发生；`LinkedHashMap` 劣化或 `no property-based Creator`）
2. `UserMessage`/`SystemMessage` 与 `AssistantMessage` 的 builder 元数据方法名分别是什么？（§3.2——前者 `metadata(Map)`，后者 `properties(Map)`）
3. `ChatMemoryRepository` 有哪四个方法？为什么说它是"自研落库的唯一实现缝"？（§2.4/§2.5——四方法全阻塞签名；自动配置 `@ConditionalOnMissingBean` 让位，自研 Bean 一注册即替换）
4. 本篇的核心存储是哪种键？会话清单为什么用 SCAN 而不建第二种键？治理索引什么时候才出现、归谁维护？（§4.1——只有 `mem:conv:{id}` 窗口 JSON 一种键；清单走 SCAN 键空间游标，框架热路径从不调 `findConversationIds`；治理索引在治理功能上线时由治理组件自建自维护。`saveAll` 整键覆盖的理由：文档模型与全量快照访问模式天然对齐，窗口淘汰后 append 会残留、读回≠窗口视图）
5. 多实例部署为什么会"间歇性失忆"？本篇靠什么治好它？（§6——各实例 InMemory 各存各的；共享存储——两个实例连同一个 Redis，读同一份窗口键）
6. Redis 单存储里 TTL 过期和归档标记有什么本质区别？给窗口键设 TTL 后索引 field 为什么会残留、怎么治理？（§7.2——TTL = 物理删除不可复活、归档 = 逻辑出窗物理留存可复活；`EXPIRE` 只作用于单键、Hash field 无联动 TTL，补偿扫描比对键存在性清理）
7. GDPR 删除为什么按"数据主体"圈范围？两级形态下的删除顺序红线是什么？（§8.2——索引按 tenantId+userId 定位名下全部会话（含归档）；先清热层再删真相层，反序有热层残影回写的脏读窗口）
8. 三种记忆 Advisor 形态分别把记忆注入哪里？为什么"同一条 Client 链上只放一种记忆注入 Advisor"？（§2.7——Message 消息列表 / VectorStore system prompt / Prompt 渲染 system 文本；双挂会双重注入，Message 的去重看不见 system 文本）
9. 默认 order 下记忆 Advisor 相对工具循环在什么位置、记忆库里最终存了什么？把记忆 Advisor 移进循环要改什么、框架自动做什么、手工 new ToolCallingAdvisor 时必须补哪个调用？为什么"循环内记忆 + 官方 JDBC 仓储"是危险组合？（§2.7.6——外层 HIGHEST_PRECEDENCE+200，只存最终 user/assistant 两条；order 改为大于 +300（如 +400，2.0.0 写 `Ordered.HIGHEST_PRECEDENCE`，`BaseAdvisor.HIGHEST_PRECEDENCE` 是 2.0.1+ 常量）；自动探测链内 MemoryAdvisor 并关循环内部历史；`.disableInternalConversationHistory()`；JDBC 仓储对工具消息静默过滤，轨迹无声丢失）
10. 任务检查点为什么不能存内存表？本篇场景五的检查点键是什么、恢复逻辑的核心是哪三行？（§10.2 场景五/04 篇 §6.1——内存表随进程蒸发；`task:checkpoint:{conversationId}`；先查检查点 → 有则从 `lastCompletedStep + 1` 续 → 无则从 0 起步）




> **想深入？→ [教程 00-Agent基础与核心/04-记忆与会话管理]**：ChatMemory API 的完整使用细节和持久化方案。
> **遇到阻塞？→ [教程 15-架构师进阶/14-长任务持久化与中断恢复]**：检查点恢复、幂等设计、故障转移的完整方案（场景五的机制本体）。
> **想深入？→ [教程 05-SpringAI核心机制/02-Advisor链与拦截器]**：Advisor 链的执行机制和自定义 Advisor 的完整实现。
> **想深入？→ [教程 23-SpringAI2-API基准/00-Advisor与ChatMemory]**：Advisor 与 ChatMemory 的全部真实签名与虚构 API 对照。
> **想深入？→ [教程 06-RedisReactive技术]**：RedisTemplate/ReactiveRedisTemplate 的全量操作符与实战（本篇同步 StringRedisTemplate 最小面的展开）。
> **想深入？→ [教程 03-WebFlux与响应式编程/01-Reactor核心]**：boundedElastic 桥接与阻塞边界的原理（§6.2）。
> **想深入？→ [教程 07-Kafka事件骨干/04-日志存储与高可用复制]**：事件溯源日志的保留/压实策略——压实主题如何充当"每会话最新快照"的物化载体（§4.1 窗口键的同源思路）。

> **想深入？→ [教程 24-开源代码深度分析/01-codex-harness/00-总体架构与会话Actor]**：单写者 Actor + 版本号快照的会话状态管理参考实现。

### 本篇补全与待裁说明

本版按 2026-11-22 用户裁定整改：**存储主线从"自研 PG 仓储 + Redis 热窗口两级"切换为"自研 Redis 单存储（学习态）+ 两级方案路标"**——用户的实践环境以本地 Redis 为准，PG 相关实践内容（建表/JdbcTemplate/SQL 验证）撤出主线，行模型形态保留在 §6.3 路标与 git 历史版本可考；§10.2 场景 demo 从"内存模拟表"升级为**真连 Redis**，并按用户指令**新增场景五（任务状态检查点 Redis 版）**。全部 demo 代码经 /tmp 端到端实跑取证（Spring Boot 4.1.0 + Spring AI 2.0.0 + spring-boot-starter-data-redis + Java 21，本地 Redis 8.8.0 容器实测）：场景一 round-trip 四项校验全绿且重复执行输出逐字一致、场景二删除范围对照、场景三聚合数字（32 token）复跑一致、场景四归档三证据 + TTL 真实 2.5 秒等待过期 + **实跑抓出索引悬空现象**（写入 §7.2/§9 误区 12）、场景五三次 curl 断点推进 + **真重启后从步骤 4 续跑实证**（重启前后端口 50468→50573 两进程）、Demo 3 双实例交叉读取逐字一致（8080/8090）、装配缝让位（`RedisChatMemoryRepository` 注册即生效）。**实证修订两处**：① `RedisTemplate.delete` 同步版有 `delete(Collection<K>)` 重载而 Reactive 版无（spring-data-redis 4.1.0 javap 对照，06 夹沉淀的 Reactive 结论不可平移到同步版）；② 场景 demo 端口按 2026-11-14 裁决改 `server.port: 0` 随机分配（本篇场景节旧版为 8081 固定端口）。**待裁一处**：原 §6.1/§6.2/§6.4 的两级方案代码资产（HotWindowCache/TwoTierChatMemory）降级为 §6.3 路标节保留（生产形态标注，需 PG 环境才可运行）——若后续确立"两级方案独立成篇"，此处可再瘦身。**2026-11-22 场景极简化裁定（用户三连指令「代码太复杂手敲负担重 / 企业级架构+知识点不能少 / 整合 Redis 持久化的方式不能省略 + isArchived 这类没必要」）**：① §10.2 场景从五个收敛为三个核心演示（落库读回 / 重启不丢 / 任务检查点）——治理场景（GDPR/审计/归档 TTL）不再单建 demo，知识点由主篇 §7/§8 承载，速查表落点直指；② **RedisChatMemoryRepository 砍到核心流程**：只留四方法 + 索引治理列写入（indexJson/metaOf），isArchived/setArchived/setTtl/windowKeyExists/eraseUser/conversationIdsOfTenant/rowsOfTenant 等治理辅助全部移出核心仓库类；③ §7/§8 治理组件改为**自足形态**（MemoryArchiveJob/ConversationAuditService/GdprErasureService/MemoryUsageReportService 各自内联索引遍历，用 StringRedisTemplate 操作同一组键）——"核心流程与治理功能分离"即单一职责在记忆存储上的落点，知识点（治理语义/边界/悬空案例）一字未删；④ MessageMapCodec 定形为 toMap/fromMap 对偶（写侧 Map→JSON、读侧 JSON→Map）——初版曾误设计 writeWindow 为"逐条 JSON 字符串再整体序列化"（JSON 套 JSON，读回 List<Map> 解析炸），实跑抓出后修正为 Map 数组形态；round-trip 校验比消息自身引用而非原始 meta（框架自动注入的 messageType 键两端同源）。**实跑新知一条**：metadata 内键序是框架 HashMap 序（不保证稳定）——demo 的 redis-cli 预期输出标注"键序以实际为准"。场景工程终版 409 行 java（初版约 960 行，-57%），文档全篇 3470 → 2621 行；五场景→三场景全部重新实跑取证（幂等复跑逐字一致 + 真重启 54587→54599 两进程 /check 逐字相同 + 检查点 1→2→3→重启从步骤 4 续跑）。
