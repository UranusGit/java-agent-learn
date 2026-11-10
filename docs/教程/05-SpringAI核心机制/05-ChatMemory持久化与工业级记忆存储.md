# ChatMemory 持久化与工业级记忆存储

> **定位**：讲透 Spring AI 2.0 会话记忆的**持久化落库与治理**全量工程样例。核心事实先行：本地锁定的 2.0.0 中，spring-ai-model 核心包仅内置 `InMemoryChatMemoryRepository` 一个仓库实现（javap 实证 spring-ai-model-2.0.0.jar 中 chat.memory 包只有四个类型）；官方仓库模块（`spring-ai-model-chat-memory-repository-{jdbc,redis,mongodb,neo4j,cassandra}` + 对应 autoconfigure/starter，BOM pom 逐条实证收录）——其中 **JDBC 模块已于 2026-11-08 拉 jar javap + sources 实证，官方生产态形态对照见 §4.5**；Redis/Cassandra/Mongo/Neo4j 等仍 jar 未下载、类签名未按铁律 0 实证（采用前先 `mvn dependency:get` 拉包 javap 核对再替换）。主线仍保持自研 `ChatMemoryRepository` 落库——自研线 = 学习态零依赖 + 多租户/归档列扩展，这两样与工具消息留痕正是官方 JDBC 模块不提供的三件事（§4.5 对照表）：PG 全量真相表设计、Message→Map 序列化与按 MessageType builder 重建的 round-trip 范式（体系铁律：`Message` 直接 JSON 序列化读回必炸）、Redis 热窗口两级方案（写穿透 + 降级读）、窗口压缩/TTL 归档/多租户隔离、以及会话审计、GDPR 删除权、记忆成本计量三个企业级治理样例。读完这一篇，你能把 demo 级的内存记忆升级为可审计、可合规、可恢复的工业级记忆存储。§2.7 另补齐「记忆 Advisor 三形态」——Message 回灌 / VectorStore 语义召回 / Prompt 渲染的机制、八维判据与混用陷阱，回答"同一份记忆该以什么形态进 prompt"；§2.7.6 再补「记忆进工具循环」——循环外（默认）/循环内的读写时机与仓储兼容红线。
>
> **怎么读这篇**：全篇沿一条动手主线走——四个 demo 层层加深（默认内存记忆聊两轮、重启失忆 → 自研 PG 仓储让记忆活过重启 → Redis 热窗口两级加速 → 治理三件套收官），每个 demo 先动手做、看到现象，再把现象背后的机制讲透；§2.7（Advisor 三形态）与 §7（压缩/归档/多租户）是主线上的深化知识。Demo 1 建起的工程一直用到篇末——一个工程跑完全篇。没有 DeepSeek/PG/Redis 环境跟跑也没关系：每个 demo 都给了预期现象，读现象、学知识同样成立。
>
> **读者画像**：已会挂 `MessageChatMemoryAdvisor` 的中高级 Java 开发者；正在把 Agent 会话记忆从内存搬到 PG/Redis 的工程师；需要满足审计与 GDPR 合规的架构师。
>
> **前置阅读**：[教程 05-SpringAI核心机制/04-Agent状态管理]（状态与 Advisor 记忆机制本体）；[教程 05-SpringAI核心机制/00-ChatClient企业级全量样例 §8]（Advisor 组合与 `CONVERSATION_ID`）；高级记忆架构（三层记忆/语义 vs 情景记忆/记忆演化）见 [教程 15-架构师进阶/13-高级记忆架构]——本篇不重复其概念，专讲**持久化工程**。


## 1. 为什么记忆持久化是工业级分水岭

`InMemoryChatMemoryRepository`（内部就是一个 `Map<String, List<Message>>`，javap 实证其字段）在三个工业级场景面前会直接失守：

1. **进程生命周期**：发布重启、实例漂移、扩缩容——内存记忆随进程消亡，用户会话上下文全丢。多实例部署下不同请求落在不同实例，连"本次对话"都串不起来。
2. **合规审计**：金融/医疗场景要求对话记录留存与可回溯（会话归档、审计查询），内存实现无法提供任何查询接口。
3. **治理与成本**：会话数、消息量、Token 占用无法计量；用户行使删除权（GDPR 第 17 条）时无从删除。

持久化的本质不是"换个存储"，而是给记忆补上**真相源（Source of Truth）**。本篇的两级方案里：PG 是全量真相（可查询、可归档、可删除），Redis 是活跃热窗口（低延迟读），两者以写穿透保持一致。

### 1.1 本篇与体系其他篇的分工

| 主题 | 在哪里 | 本篇边界 |
|------|--------|---------|
| ChatMemory/Advisor 挂载机制、CONVERSATION_ID 传递 | [教程 05-SpringAI核心机制/04-Agent状态管理] | 只引用不展开 |
| 三层记忆（短期→长期→外部 RAG）、语义/情景记忆、记忆演化 | [教程 15-架构师进阶/13-高级记忆架构] | 概念从简 |
| ChatClient/Advisor 组合写法 | [教程 05-SpringAI核心机制/00-ChatClient企业级全量样例 §8] | 只给记忆装配链 |
| **ChatMemoryRepository 落库、round-trip、两级存储、治理** | **本篇** | 全量样例 |

### 1.2 本篇的 demo 旅程：四个 demo 层层加深

知识跟着动手走。四个 demo 共用 Demo 1 建起的同一个工程（§2.1 从空目录建起来），每个只做一件事，做完顺手收下它背后的知识：

| Demo | 在哪节 | 做什么 | 你会看到什么 | 带出的知识 |
|------|--------|--------|-------------|-----------|
| **Demo 1（§2）** | §2.1–§2.7 | 空目录建工程，跟默认记忆聊两轮，重启进程再追问同一句 | 第二轮答得出"上海"；重启后同一会话失忆、记忆窗口清空 | 记忆接口全量签名、自动装配缝、窗口默认 20、Advisor 三形态、记忆×工具循环（§2.7.6） |
| **Demo 2（§3–§5）** | §3–§5.1 | 先过序列化铁律，再自研 PG 仓储替换内存实现 | 重启之后回答仍是"上海"，/memory 照样吐出完整窗口 | 序列化铁律、round-trip、全量快照、换存储不换调用方 |
| **Demo 3（§6）** | §6.1–§6.4 | 加 Redis 热窗口，读路径不再每轮打 PG | redis-cli 里亲眼看窗口 JSON；删掉热层仍答对（miss 回源） | 写穿透、TTL 回源语义、阻塞接口与 WebFlux 边界 |
| **Demo 4（§8）** | §8.1–§8.3 | 治理三件套：审计查询、GDPR 删除权、成本计量 | 管理端点拉出会话流水；删除后查无此人；SQL 聚合出租户记忆占用 | 真相表即审计源、先热层后真相层的删除顺序、成本台账 |

§7（窗口压缩/TTL 归档/多租户隔离）与 §9（误区清单）长在这条主线上：前者是 Demo 2/3 存储之上的治理层，后者是四个 demo 路上每个坑的集合。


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
      api-key: ${DEEPSEEK_API_KEY}         # 密钥走环境变量，禁止硬编码；未设置时启动即报占位符解析错误（fail-fast）
      base-url: https://api.deepseek.com   # DeepSeek 的 OpenAI 兼容端点：SDK 在其后拼接 chat/completions
      chat:
        model: deepseek-chat               # 2.0.0 的键是 chat.model（1.x 的 chat.options.model 中缀已废弃——层级写错键会无声失效）
```

到这里工程已经能启动。此刻**你的应用已经带上了会话记忆**——一行记忆配置都没写，记忆是 starter 自动装配的（谁替你装的、怎么让它让位给自研实现，§2.5 装配链揭晓）。跑一下找找感觉：

```bash
export DEEPSEEK_API_KEY=你的密钥    # 密钥从环境变量注入，不进代码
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
        // Demo 2 换成 PG 仓库后，这个端点必须按 §6.3 的边界规矩桥接 boundedElastic——到时候整方法替换
        return chatMemory.get(conversationId).stream()
                .map(m -> m.getMessageType() + ": " + m.getText())
                .reduce((a, b) -> a + "\n" + b)
                .orElse("(空——这个会话还没有任何记忆)");
    }
}
```

两个值得现在就注意的细节：`/chat` 直接返回 String 的写法与 [教程 05-SpringAI核心机制/04-Agent状态管理 §3.4] 的 controller 同款（demo 主线从简，阻塞调用的完整边界规矩在 §6.3，Demo 2 会真的用到）；`/memory` 打印的格式就是"角色: 正文"一行一条——下一节你会看到它精确对应窗口里的消息序列。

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

失败排查：404 找不到端点 → controller 不在启动类的同级或子包（组件扫描覆盖不到）；每一轮都像失忆 → 两次 curl 的 `conversationId` 不一致，被当成了两个会话；启动即报占位符解析错误 → `DEEPSEEK_API_KEY` 没设；报 401 → 密钥无效。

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

关键推论：`ChatMemory` 门面每轮交互后调用 `saveAll(conversationId, 窗口内全部消息)`——**入参就是当前窗口快照**。这就是 §4.4 仓库实现采用"先删后插全量快照"的契约依据；你的仓库只需要忠实反映入参，窗口逻辑完全不必操心。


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

- **存储完全独立**：它不读 `ChatMemory`、也不经过 `ChatMemoryRepository`——存储是向量库，检索是语义相似度，与 §4/§6 的两级存储是两套独立存储。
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
    M --> R["底层接 ChatMemoryRepository<br/>PG 全量真相（§4）"]
    V --> R
    P --> R
```

这棵决策树的读法：三问依次过滤——先问**保真**（要逐字复述单号/金额/承诺，选 Message 回灌）；不保真再问**规模**（事实跨天且窗口装不下才考虑别的）；最后问**语义相关**（追问与历史语义强相关用向量召回，只是当背景资料就 Prompt 渲染）。注意最下面一层：无论落在哪一档，底层存储都接到 §4 的 `ChatMemoryRepository`/PG 真相层——形态选择器换的是"怎么进 prompt"，不换"存到哪"。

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

Demo 2 动手前必须先过这道铁律——自研 PG 仓储的第一个动作就是"把 Message 存起来"，存法错了后面全部白搭。这一节把炸的机理与正确范式立死，§4.2 的编解码器就是按它写的。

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


## 4. Demo 2：自研 PgChatMemoryRepository——让记忆活过重启

Demo 1 钉死的现象是"重启就失忆"。Demo 2 治它：**自己实现一个 `ChatMemoryRepository`（§2.4 揭示的唯一实现缝），把记忆落进 PostgreSQL**，让同一会话号在重启、换实例之后照样记得你。改造是增量演化——工程还是 Demo 1 那个，只加东西不改老的。

本节代码均为**自研·概念代码**（基于 Spring Boot 4.1 标准能力：`JdbcTemplate` + PG JSONB；需在 pom.xml 添加 `spring-boot-starter-jdbc` 与 `org.postgresql:postgresql` 依赖，Spring AI 侧不引入任何新构件）。序列化用 Jackson 3（`tools.jackson`，随 Boot 4.1 传递，Spring AI 内部亦用它）。

**第一步：给工程加两个依赖**（pom.xml 的 `<dependencies>` 里追加，版本由 Boot parent/BOM 管）：

```xml
<!-- JDBC：JdbcTemplate 与事务管理器——自研仓储的落库通道 -->
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-jdbc</artifactId>
</dependency>
<!-- PostgreSQL 驱动：运行期加载，编译期代码不直接依赖它 -->
<dependency>
    <groupId>org.postgresql</groupId>
    <artifactId>postgresql</artifactId>
    <scope>runtime</scope>
</dependency>
```

**第二步：本地起一个 PostgreSQL**（已有实例可跳过；连接信息与第三步的 yml 对齐）：

```bash
export PG_PASSWORD=memdemo    # 本地演示口令，仅限本机练习；生产一律环境变量/密管注入
docker run --name memory-pg -e POSTGRES_PASSWORD="$PG_PASSWORD" -p 5432:5432 -d postgres:16
```

**第三步：application.yml 追加数据源**（模型三要素原样保留，`datasource` 是新增的下一级）：

```yaml
# application.yml — 追加在模型三要素之后：自研仓储的真相库
spring:
  datasource:                          # JDBC 数据源：驱动由第一步的 postgresql 提供
    url: jdbc:postgresql://localhost:5432/postgres
    username: postgres
    password: ${PG_PASSWORD}           # 与第二步导出的环境变量同名，明文不落盘
```

到这里地基就绪。下面四节按序落地：表设计（§4.1，建表动作一并给出）→ 序列化与重建（§4.2）→ round-trip 验证（§4.3）→ 仓储四方法（§4.4）；装配与"重启不丢"的端到端验收在 §5 收官。

### 4.1 表设计

会话全量真相表，直接预埋审计/GDPR/多租户所需的列：

```sql
-- 自研·概念代码 — 会话记忆全量真相表（PostgreSQL）
CREATE TABLE IF NOT EXISTS agent_chat_message (
    id              BIGSERIAL PRIMARY KEY,
    tenant_id       VARCHAR(64)  NOT NULL,              -- 租户隔离（§7.3）
    user_id         VARCHAR(128) NOT NULL,              -- GDPR 删除权主体（§8.2）
    conversation_id VARCHAR(128) NOT NULL,              -- 会话号（ChatMemory.CONVERSATION_ID 传入值）
    seq_no          INT          NOT NULL,              -- 会话内序号，保证消息顺序
    msg_type        VARCHAR(16)  NOT NULL,              -- USER / ASSISTANT / SYSTEM / TOOL
    content         TEXT         NOT NULL,              -- 消息正文（getContent 取文本）
    metadata        JSONB        NOT NULL DEFAULT '{}'::jsonb,  -- 消息 metadata 全量
    tool_calls      JSONB        NULL,                  -- ASSISTANT 的 toolCalls（可空）
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT now(),
    archived        BOOLEAN      NOT NULL DEFAULT FALSE, -- TTL 归档标记（§7.2）
    CONSTRAINT uk_conversation_seq UNIQUE (conversation_id, seq_no)
);
CREATE INDEX IF NOT EXISTS idx_msg_tenant_user  ON agent_chat_message (tenant_id, user_id);
CREATE INDEX IF NOT EXISTS idx_msg_conversation ON agent_chat_message (conversation_id, seq_no);
CREATE INDEX IF NOT EXISTS idx_msg_archived     ON agent_chat_message (archived, created_at);
```

设计取舍三条：其一，**content 与 metadata 拆列**——正文走 `TEXT` 便于审计检索，元数据走 `JSONB` 保留任意键值，比整体一个大 JSON 可查得多；其二，`(conversation_id, seq_no)` 唯一约束同时解决顺序与幂等（重放写入不会翻倍）；其三，`tenant_id`/`user_id` 冗余到行级，GDPR 按用户删除与租户配额统计都是单表操作，不需要 join。

把上面的 DDL 存为工程根目录下的 `schema.sql`，一次执行 + 一次验证：

```bash
docker exec -i memory-pg psql -U postgres < schema.sql
docker exec -it memory-pg psql -U postgres -c "\d agent_chat_message"
```

✅ 立即验证——第二条命令打印出表结构，`id`/`tenant_id`/`conversation_id`/`seq_no`/`msg_type`/`content`/`metadata`/`tool_calls`/`archived` 一列不少即建表成功。失败排查：`No such container` → 第二步的容器没起或名字不一致；连接被拒 → 5432 端口映射没生效或被占用。

### 4.2 MessageMapCodec：序列化与重建（round-trip 核心）

```java
// Spring AI 2.0.0 + Jackson 3（tools.jackson，随 Boot 4.1 传递）
// 自研·概念代码：本类为体系自研组件，非 Spring AI API
package com.example.agent.memory;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import tools.jackson.databind.ObjectMapper;

/**
 * Message <-> Map 双向编解码。
 * 落库格式：{type, content, metadata, toolCalls?}
 * 铁律：绝不直接序列化 Message 对象（private final 无 Creator，读回必炸）；
 * 读回后按 MessageType 用 builder 重建（注意 AssistantMessage 用 properties() 非 metadata()）。
 */
public final class MessageMapCodec {

    private static final String KEY_TYPE = "type";
    private static final String KEY_CONTENT = "content";
    private static final String KEY_METADATA = "metadata";
    private static final String KEY_TOOL_CALLS = "toolCalls";

    private final ObjectMapper objectMapper;

    public MessageMapCodec(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    /** Message -> Map（纯 Java 结构，Jackson 序列化零风险） */
    public Map<String, Object> toMap(Message message) {
        Map<String, Object> map = new HashMap<>();
        map.put(KEY_TYPE, message.getMessageType().getValue());
        map.put(KEY_CONTENT, message.getText());
        Map<String, Object> metadata = message.getMetadata();
        map.put(KEY_METADATA, metadata == null ? Map.of() : metadata);
        if (message instanceof AssistantMessage assistant
                && assistant.hasToolCalls()) {
            map.put(KEY_TOOL_CALLS, assistant.getToolCalls());
        }
        return map;
    }

    public String toJson(Message message) {
        return objectMapper.writeValueAsString(toMap(message));
    }

    /** 通用 JSON 序列化透传（metadata / toolCalls 落库列使用） */
    public String writeJson(Object value) {
        return objectMapper.writeValueAsString(value);
    }

    /** JSON -> Map 读回（供仓库层与 round-trip 验证使用，避免外漏 ObjectMapper） */
    public Map<String, Object> readMap(String json) {
        return objectMapper.readValue(json,
                new tools.jackson.core.type.TypeReference<Map<String, Object>>() {});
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

    public List<Map<String, Object>> toMaps(List<Message> messages) {
        return messages.stream().map(this::toMap).toList();
    }

    public List<Message> fromMaps(List<Map<String, Object>> maps) {
        return maps.stream().map(this::fromMap).toList();
    }
}
```

`fromMap` 的 builder 差异再强调一次：`USER`/`SYSTEM` 分支用 `metadata(Map)`，`ASSISTANT` 分支用 `properties(Map)` 并额外重建 `toolCalls`（`AssistantMessage.ToolCall` 是 record：`id`/`type`/`name`/`arguments` 四个访问器，直接 `new` 重建）。`TOOL` 消息由工具管线管理、落库低频，按 Assistant 形态保底只保正文，工具结果原文的持久化应走独立的工具执行审计表。

注意本类**不是** `@Component`——它就是一个纯 final 类，Demo 2 装配时在 §5 的配置类里给它注册一个 Bean（缺了这一步，下面 §4.4 的仓库 Bean 注入不到它，启动即报找不到 Bean）。

### 4.3 Round-trip 验证：读写两端都必须过

体系方法论（持久化/序列化 bug 铁律）：**用独立最小程序做 serialize→deserialize round-trip，打印返回的真实类型**。落库上线前必跑：

```java
// 自研·概念代码 — round-trip 独立验证（复制到 /tmp 或 src/test 均可运行）
package com.example.agent.memory;

import java.util.List;
import java.util.Map;
import org.springframework.ai.chat.messages.AssistantMessage;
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

        // 写：Message -> JSON
        String json = codec.toJson(original);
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

### 4.4 PgChatMemoryRepository：四方法全量实现

```java
// Spring AI 2.0.0 — 实现 org.springframework.ai.chat.memory.ChatMemoryRepository
// 自研·学习态实现：官方有 JDBC 仓库模块（2026-11-08 拉 jar 实证，生产态形态对照见 §4.5）；
// 本节自研 = 学习态零依赖 + 多租户/归档列扩展（官方模块无租户列、不支持工具消息——教学价值在此）
package com.example.agent.memory;

import java.util.List;
import java.util.Map;
import org.springframework.ai.chat.memory.ChatMemoryRepository;
import org.springframework.ai.chat.messages.Message;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class PgChatMemoryRepository implements ChatMemoryRepository {

    private final JdbcTemplate jdbc;
    private final MessageMapCodec codec;

    public PgChatMemoryRepository(JdbcTemplate jdbc, MessageMapCodec codec) {
        this.jdbc = jdbc;
        this.codec = codec;
    }

    @Override
    public List<String> findConversationIds() {
        return jdbc.queryForList(
                "SELECT DISTINCT conversation_id FROM agent_chat_message WHERE archived = FALSE",
                String.class);
    }

    @Override
    public List<Message> findByConversationId(String conversationId) {
        // seq_no 保证顺序；每行 JSONB -> Map -> Message 重建
        List<String> jsons = jdbc.queryForList("""
                SELECT jsonb_build_object('type', msg_type, 'content', content,
                                          'metadata', metadata, 'toolCalls', tool_calls)::text
                FROM agent_chat_message
                WHERE conversation_id = ? AND archived = FALSE
                ORDER BY seq_no ASC
                """, String.class, conversationId);
        return jsons.stream()
                .map(json -> codec.fromMap(codec.readMap(json)))
                .toList();
    }

    /** 幂等写：先删后插（窗口语义 = 全量快照），唯一约束兜底防重放 */
    @Override
    @Transactional
    public void saveAll(String conversationId, List<Message> messages) {
        jdbc.update("DELETE FROM agent_chat_message WHERE conversation_id = ?", conversationId);
        int seq = 0;
        for (Message message : messages) {
            jdbc.update("""
                    INSERT INTO agent_chat_message
                        (tenant_id, user_id, conversation_id, seq_no, msg_type, content,
                         metadata, tool_calls)
                    VALUES (?, ?, ?, ?, ?, ?, ?::jsonb, ?::jsonb)
                    """,
                    resolveTenant(message), resolveUser(message),
                    conversationId, seq++,
                    message.getMessageType().getValue(),
                    message.getText(),
                    codec.writeJson(message.getMetadata()),
                    toolCallsJson(message));
        }
    }

    @Override
    @Transactional
    public void deleteByConversationId(String conversationId) {
        jdbc.update("DELETE FROM agent_chat_message WHERE conversation_id = ?", conversationId);
    }

    private String resolveTenant(Message message) {
        Object tenantId = message.getMetadata().get("tenantId");
        return tenantId == null ? "unknown" : String.valueOf(tenantId);
    }

    private String resolveUser(Message message) {
        Object userId = message.getMetadata().get("userId");
        return userId == null ? "unknown" : String.valueOf(userId);
    }

    private String toolCallsJson(Message message) {
        if (message instanceof AssistantMessage assistant && assistant.hasToolCalls()) {
            return codec.writeJson(assistant.getToolCalls());
        }
        return null;
    }
}
```

`codec.writeJson(...)`/`codec.readMap(...)` 是 §4.2 `MessageMapCodec` 上的公开编解码方法（ObjectMapper 不外漏）。**为什么 `saveAll` 是先删后插的全量快照**：`MessageWindowChatMemory` 每轮把窗口内全部消息交回 `saveAll`（这是契约语义），窗口外消息已不在入参里；若改为增量 append，窗口淘汰后库里永远多出已被裁剪的消息，`findByConversationId` 读回就会与门面视图不一致。全量快照的代价是写放大，但换来"读回=窗口视图"的强一致——对审计场景这是必须的。写入性能优化（增量 diff）留到 §7.1 压缩治理一起讲。

`tenant_id`/`user_id` 从 **消息 metadata** 取——`tenantId`/`userId` 这两个键的消息级 metadata 体系正主在 [教程 05-SpringAI核心机制/00-ChatClient企业级全量样例 §4.4]，业务侧组装消息时保证带上，这就是 message metadata 体系在落库场景的落地价值；demo 链路的消息没带 metadata 时，`resolveTenant`/`resolveUser` 兜底为 `unknown`（§8 的审计验证会亲眼看到这一点）。

### 4.5 官方 JdbcChatMemoryRepository：生产态形态对照

§4.4 的自研线有两条存在理由：学习态零依赖（不引官方模块、不建表也能读懂机制），以及官方模块至今不提供的扩展列（`tenant_id`/`user_id`/`archived`）。但**生产态不必从自研起家**——官方 `spring-ai-model-chat-memory-repository-jdbc` 模块在 2.0.0 真实可用（2026-11-08 拉 jar，javap + sources 全量实证；签名基准见 [教程 23-SpringAI2-API基准/00-Advisor与ChatMemory §2.2]）。本节给官方形态全貌，并说清它与自研线的取舍。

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
| 多租户列（tenant_id/user_id） | 有（行级冗余，§4.1 预埋） | 无（只有 conversation_id 维度） |
| 归档过滤（archived） | 有（逻辑出窗，§7.2） | 无（delete 即物理删） |
| 工具消息留痕 | 保留正文（§4.2 codec 保底） | **静默过滤**（⑦ 红线） |
| 编解码控制 | 自己的 Map 契约（升级解耦，§3.3） | 框架内置（升级随官方走） |
| 排序保证 | `(conversation_id, seq_no)` 唯一约束 | `sequence_id` 列 + 双索引 |
| 依赖成本 | 零新构件（Boot JDBC 即可） | 一个 starter + 数据源 |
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
     * PgChatMemoryRepository 是 §4.4 的 @Repository Bean，此处无需再声明。
     */

    /** 缝二：窗口门面——显式 maxMessages(20)，仓库默认已被自动配置包裹为窗口 20，
     *  显式声明让窗口大小成为可审计的配置而非隐式默认值。 */
    @Bean
    @Primary
    ChatMemory chatMemory(ChatMemoryRepository pgRepository) {
        return MessageWindowChatMemory.builder()
                .chatMemoryRepository(pgRepository)
                .maxMessages(20)
                .build();
    }

    /** ★ Demo 2 补全的一个装配行：MessageMapCodec 是纯 final 类、不是 @Component（§4.2），
     *  给它注册 Bean，PgChatMemoryRepository 的构造参数才有落点；
     *  ObjectMapper 是 Boot 自动装配的 Jackson 3 对象（§6.2 的 HotWindowCache 同款注入方式）。 */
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

装配换成 PG 后，还有一处必须跟着改：§2.2 的 `/memory` 端点。此刻 `chatMemory.get()` 背后是阻塞 JDBC，不能再让它直接跑在 EventLoop 上——按 §6.3 的规矩做整方法替换（`/chat` 不用动：挂在 Advisor 链上的记忆读写由 Advisor 的 Scheduler 调度，§6.3 第一条）：

```java
// 文件：src/main/java/com/example/agent/MemoryChatController.java — /memory 方法整方法替换
// ★ Demo 2 修改：仓库换成 PG 后 get() 背后是阻塞 JDBC，按 §6.3 桥接 boundedElastic
@GetMapping("/memory")
public reactor.core.publisher.Mono<String> memory(@RequestParam String conversationId) {
    return reactor.core.publisher.Mono.fromCallable(() -> chatMemory.get(conversationId).stream()
                    .map(m -> m.getMessageType() + ": " + m.getText())
                    .reduce((a, b) -> a + "\n" + b)
                    .orElse("(空——这个会话还没有任何记忆)"))
            .subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic());
}
```

调用侧与 [教程 05-SpringAI核心机制/00-ChatClient企业级全量样例 §8.1] 的标准挂法完全一致（`advisors(a -> a.param(ChatMemory.CONVERSATION_ID, conversationId))`），**换存储不换调用方**——这正是"Repository 是实现缝"的价值：`InMemory` 换 `Pg`，业务代码零改动。

### 5.1 端到端验证：重启不丢历史

最快的验收不需要写任何新代码——**把 §2.3 的四步原样重跑一遍**：两轮对话（`conversationId=c1`）→ Ctrl+C 重启 → 同一会话号追问。这一次的回答仍是"上海"，`/memory` 也照样吐出完整四行窗口——记忆第一次活过了进程边界。看 SQL 侧的对应物更踏实：

```bash
docker exec -it memory-pg psql -U postgres -c "SELECT seq_no, msg_type, content FROM agent_chat_message WHERE conversation_id = 'c1' ORDER BY seq_no"
```

✅ 预期现象——四行、`seq_no` 从 0 递增、`msg_type` 在 user/assistant 之间交替（行数 = 你实际聊过的轮数 ×2，示例按刚重跑的两轮）：

```text
 seq_no | msg_type  |                  content
--------+-----------+---------------------------------------------
      0 | user      | 记住：我的收货地址是上海市浦东新区。
      1 | assistant | 好的，已记住您的收货地址是上海市浦东新区。
      2 | user      | 我的收货地址在哪座城市？只回答城市名。
      3 | assistant | 上海
```

`msg_type` 是小写——`saveAll` 落库存的是 `getMessageType().getValue()`（§2.4 表里的枚举值小写形态），不要和 `/memory` 打印的枚举名大写混淆。

要把验证变成可重复执行的脚本形态，用两轮对话 + "模拟重启"验证持久化语义（体系方法论：持久化验证必须跨进程边界）：

```java
// Spring AI 2.0.0 — 端到端持久化验证（可写成 @SpringBootTest 或独立 main）
// 自研·概念代码
package com.example.agent.memory;

import java.util.List;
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

        // "模拟重启"：清空热层，强制下一轮从 PG 真相层读
        // （生产对应实例漂移/发版重启；测试对应 TwoTierChatMemory 的 miss 回源路径）
        // hotWindowCache.evict(conversationId).subscribe();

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

验证矩阵建议跑满四种形态：热层命中读、热层 miss 回源读（放开上面 `evict` 注释，Demo 3 之后可用）、窗口裁剪后读（灌 25 条消息断言 `get().size() <= 20`）、跨实例读（本地起两个实例指向同一 PG）。任何一种失败都指向 §9 的对应误区。


## 6. Demo 3：Redis 热窗口两级方案——给读路径提速

PG 全量真相解决"不丢、可查、可删"，但每轮对话都 `DELETE+INSERT` 全窗口对延迟敏感的在线链路太重。两级方案：**Redis 存活跃会话的窗口快照（读路径），PG 存全量真相（写穿透 + 兜底源）**。Demo 3 把它落地——仍然是增量演化：加一个依赖、起一个 Redis、切换一个门面 Bean。

> **官方路标（未实证区，铁律 0）**：官方 `RedisChatMemoryRepository`（BOM 2.0.0 收录、jar 本地未拉取）原生提供 TTL 配置键 `spring.ai.chat.memory.repository.redis.time-to-live` 与 `AdvancedRedisChatMemoryRepository` 高级查询（按消息类型/内容/时间范围/元数据检索，依赖 Redis Stack 的 Query Engine + RedisJSON）；本篇自研两级门面按铁律 0 教学（jar 未实证的 API 不进正文）。要采用官方模块，先 `mvn dependency:get` 拉包 javap 复核签名再接入。

**第一步：加依赖**（pom.xml `<dependencies>` 追加）：

```xml
<!-- 响应式 Redis：热窗口读写的客户端是 ReactiveStringRedisTemplate（§6.2） -->
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-data-redis-reactive</artifactId>
</dependency>
```

**第二步：本地起一个 Redis**（已有实例可跳过；Boot 默认连 `localhost:6379`，application.yml 一行都不用加）：

```bash
docker run --name memory-redis -p 6379:6379 -d redis:7
```

**第三步：切换记忆门面**——§6.4 的两级门面 `TwoTierChatMemory` 是一个 `@Component` 级的 `ChatMemory` 实现。为了让它顶替 §5 的窗口 Bean，**把 `PersistedMemoryConfig` 里的 `chatMemory(...)` Bean 注释掉**：容器里唯一的 `ChatMemory` 就变成两级门面，自动配置的 `@ConditionalOnMissingBean` 随之让位；`memoryChatClient` 不用动——它注入的是 `ChatMemory` 接口，门面换了、调用方无感，这是"实现缝"的又一次兑现。

下面四节依次给链路全景（§6.1）、热层组件（§6.2）、阻塞边界（§6.3）、两级门面本体（§6.4）。

### 6.1 读写链路全景

先看调用链上的两个挂载点——Advisor 的 `before` 与 `after`，一次交互按序经过四个动作：

1. **用户请求**进来（带着 `conversationId`）；
2. **`before`**：`MessageChatMemoryAdvisor` 读记忆、注入 prompt；
3. **模型调用与响应**；
4. **`after`**：窗口消息交回——交给谁、怎么落两级，是下面两图的事。

再看两级存储——热层与真相层各自的职责：

| 层 | 存储 | 承载什么 | 关键参数 |
|----|------|---------|---------|
| **热层** | Redis（`ReactiveStringRedisTemplate`） | 活跃会话的窗口快照 | `key = mem:{conversationId}`；`value = 窗口 JSON`；`TTL 2h` |
| **真相层** | PostgreSQL | `agent_chat_message` 全量行 + 审计列 | 表结构见 §4.1；`archived = FALSE` 过滤出归档行 |

最后把读写四步串起来——命中、降级、写穿透各走各的边：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    ADV2["before：读记忆"] -->|"1 命中：直接返回窗口"| RC2["Redis 热层"]
    RC2 -->|"2 未命中（miss）"| PGBRIDGE["降级读：PG 按会话拉全量<br/>回填 Redis 再返回"]
    PGBRIDGE --> PG2["PG 真相层"]
    SAVE2["after：窗口消息交回"] -->|"3 写穿透：窗口快照"| RC2
    SAVE2 -->|"4 同步真相（boundedElastic）"| PG2
```

四步语义：读命中走 Redis（亚毫秒）；miss 则从 PG 拉全量回填热层再返回；每轮结束窗口快照写 Redis（下一轮命中），同时**写穿透**到 PG。两级的关键纪律：**PG 是唯一真相，Redis 永远可以被丢弃重建**——所以热层可以放心设 TTL，过期即回源。

热层调优的两条判据：**热层 miss 率 >10% 说明 TTL 与会话节奏不匹配**——TTL 应 ≥ 会话中位轮间隔 × 会话轮数（如中位轮间隔 2 分钟、典型会话 10 轮，TTL 至少 20 分钟起步）；TTL 过短的症状是**回填风暴**（大量 miss 打到 PG，读量突增），过长的症状是 **Redis 内存白白占住已流失用户的会话**。按「轮间隔 × 轮数」定档后，对照 miss 率与 Redis 内存曲线双向校准。

### 6.2 Redis 窗口缓存组件（全量类）

```java
// Spring AI 2.0.0 + Spring Data Redis 4.1.0
// 自研·概念代码：需在 pom.xml 添加 spring-boot-starter-data-redis-reactive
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

### 6.3 阻塞接口与 WebFlux 的边界：谁来 bridge

体系铁律：**WebFlux EventLoop 上禁止 block 与阻塞 I/O**。而 `ChatMemoryRepository` 四方法全是阻塞签名（JDBC 也是阻塞）——边界处理就在这一点上，方案分三层说清：

1. **`MessageChatMemoryAdvisor` 自带调度**：它的 Builder 有 `scheduler(Scheduler)` 方法（javap 实证），默认已把阻塞的记忆操作调度到专用 Scheduler（jar 内实证 `getScheduler()` 存在）——**挂在 ChatClient 链上的记忆读写不占 EventLoop**，这是框架已处理的层。
2. **自研组件的响应式入口**：如 `HotWindowCache` 这类自己暴露给 WebFlux 链路的组件，必须全链 `Mono/Flux`（上例 `ReactiveStringRedisTemplate` 天然响应式）。
3. **不可避免要调阻塞 Repository 时**：用 `Mono.fromCallable(...).subscribeOn(Schedulers.boundedElastic())` 桥接，绝不裸调：

```java
// 自研·概念代码 — 阻塞仓库的响应式桥接（管理端查询场景）
Mono.fromCallable(() -> pgRepository.findByConversationId(conversationId))
        .subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic())
        .subscribe(messages -> render(messages));
```

反例（禁止）：在 `map()`/`doOnNext()` 里直接 `pgRepository.findByConversationId(...)`——那是把 JDBC 阻塞调用压回 EventLoop，高并发下整个响应式管线卡死。判别口诀：**响应式链上每一跳要么是 Mono/Flux，要么在 boundedElastic 上**。

### 6.4 TwoTierChatMemory：两级门面（全量类）

两级方案不改动 `ChatMemoryRepository` 契约，而是在它之上再包一个**两级门面**（实现 `ChatMemory` 接口，替代 `MessageWindowChatMemory` 的位置）：读路径 Redis 优先 miss 回源，写路径写穿透。这样 Advisor 挂门面，两级细节对调用链完全透明：

```java
// Spring AI 2.0.0 — 实现 org.springframework.ai.chat.memory.ChatMemory
// 自研·概念代码：两级门面（热窗口 + PG 真相），窗口裁剪仍在 MessageWindowChatMemory 语义内
package com.example.agent.memory;

import java.util.List;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.messages.Message;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

@Component
public class TwoTierChatMemory implements ChatMemory {

    private final PgChatMemoryRepository truthRepository;   // §4.4 真相层
    private final HotWindowCache hotWindowCache;            // §6.2 热层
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

**一处 `block()` 的边界说明**——`add` 里的 `block()` 为什么不违反 §6.3 铁律，把条件说全：

- **调用方线程本来就阻塞友好**：框架侧由 `MessageChatMemoryAdvisor` 的 Scheduler 保证，自研管理端走 boundedElastic——`ChatMemory`/`ChatMemoryRepository` 的调用方线程本来就不是 EventLoop。
- **真正要警惕的是挂进响应式链的 map/doOnNext**：`TwoTierChatMemory` 实现的是阻塞门面接口，它的消费者必须已经是阻塞友好线程。
- **它是进阶件不是必需件**：如果直接复用 `MessageWindowChatMemory`（把 `PgChatMemoryRepository` 当仓库传入），本类可以整个去掉——它是"热层加速"的进阶件。

**Demo 3 验收：热层命中与降级回源，两条路径各跑一遍。** 先用 `/chat` 聊两轮**新会话**（`conversationId=c3`，避免和 Demo 2 的 `c1` 数据搅在一起；写穿透已把窗口写进 Redis），到 redis-cli 里亲眼看它：

```bash
docker exec -it memory-redis redis-cli get mem:c3
```

✅ 预期现象——一串窗口 JSON（以 `[{"type":"user","content":"记住：我的收货地址` 开头），这就是热层的 value；`type` 是小写，因为落库格式存的是 `getMessageType().getValue()`（§4.2 的 codec）。然后删掉热层，模拟 TTL 过期/实例漂移后的 miss：

```bash
docker exec -it memory-redis redis-cli del mem:c3
curl -s "http://localhost:8080/memory?conversationId=c3"
```

✅ 预期现象——回答仍是完整四行窗口：`readWindow` miss 后从 PG 回源、顺手回填热层（§6.4 的 miss 分支），调用方毫无感知。两个细节值得回味：删掉的只是缓存副本，真相层毫发无损（"Redis 永远可以被丢弃重建"）；此刻再去 redis-cli `get mem:c1` 一次，key 又回来了——回填发生在你读到它之前。失败排查：连不上 Redis → 6379 未放行或容器没起；`get` 回 `(nil)` → `conversationId` 拼错或这个会话还没聊过。


## 7. 记忆治理：窗口压缩、TTL 归档、多租户隔离

Demo 2/3 的存储能扛住重启与流量了，但窗口会一直涨、会话数据会一直留、多租户会混在一起——治理三件事：压缩、归档、隔离。

### 7.1 窗口与超阈值滚动摘要

`MessageWindowChatMemory.maxMessages(int)` 的裁剪是**硬丢弃**——最老的消息直接出窗，历史事实（用户两周前说的偏好）就此消失。工业级做法：**窗口保近因 + 超阈值时把将出窗内容压缩成一条滚动摘要**（滚动摘要的 Prompt 策略属于 [教程 15-架构师进阶/13-高级记忆架构]，本篇给工程管道）：

```java
// Spring AI 2.0.0
// 自研·概念代码：压缩服务（窗口前拦截），ChatClient 来自注入
package com.example.agent.memory;

import java.util.ArrayList;
import java.util.List;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.stereotype.Service;

@Service
public class RollingSummaryService {

    /** 窗口硬上限（与 maxMessages 对齐）与触发压缩的阈值 */
    private static final int WINDOW_MAX = 20;
    private static final int COMPACT_THRESHOLD = 14;

    private final ChatClient chatClient;
    private final HotWindowCache hotWindowCache;

    public RollingSummaryService(ChatClient chatClient, HotWindowCache hotWindowCache) {
        this.chatClient = chatClient;
        this.hotWindowCache = hotWindowCache;
    }

    /**
     * 每轮写入前调用：窗口超过阈值时，把最老的一半压缩为一条摘要消息，
     * 摘要作为 SYSTEM 角色重新入窗（MessageWindowChatMemory 保证 system 消息不被淘汰）。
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
        hotWindowCache.writeAsync(conversationId, compacted);
        return compacted;
    }
}
```

压缩的写库语义分两层看：**其一**，`compactIfNeeded` 的产出作为新窗口交给 `saveAll`（全量快照），被压缩掉的老消息在 PG 里随快照覆盖——**如果这些消息有审计价值，就不要靠这张表留存**，审计归档应在 `saveAll` 之前由独立管线摘走（§8.1）。**其二**，写入性能优化在此顺势成立：先 diff 新窗口与库内现有行（按 seq_no 比对），只有变化才 `DELETE+INSERT` 变化段；这是纯工程优化，语义与全量快照等价。diff 版写入器：

```java
// 自研·概念代码 — diff 写入优化（替换 §4.4 PgChatMemoryRepository 的 saveAll）
// 语义等价于全量快照：库内内容 = 入参窗口；只重写变化的尾部段
@Override
@Transactional
public void saveAll(String conversationId, List<Message> messages) {
    int existingCount = jdbc.queryForObject(
            "SELECT COUNT(*) FROM agent_chat_message WHERE conversation_id = ?",
            Integer.class, conversationId);
    // 窗口前缀与库内一致的部分不动（seq_no 从 0 对齐），只重写差异尾段
    int commonPrefix = commonPrefixLength(conversationId, messages, existingCount);
    jdbc.update(
            "DELETE FROM agent_chat_message WHERE conversation_id = ? AND seq_no >= ?",
            conversationId, commonPrefix);
    int seq = commonPrefix;
    for (int i = commonPrefix; i < messages.size(); i++) {
        Message message = messages.get(i);
        jdbc.update("""
                INSERT INTO agent_chat_message
                    (tenant_id, user_id, conversation_id, seq_no, msg_type, content,
                     metadata, tool_calls)
                VALUES (?, ?, ?, ?, ?, ?, ?::jsonb, ?::jsonb)
                """,
                resolveTenant(message), resolveUser(message),
                conversationId, seq++,
                message.getMessageType().getValue(),
                message.getText(),
                codec.writeJson(message.getMetadata()),
                toolCallsJson(message));
    }
}

/** 逐行比对库内前缀与新窗口：内容与类型都相同才计入公共前缀 */
private int commonPrefixLength(String conversationId,
                               List<Message> messages,
                               int existingCount) {
    if (existingCount == 0 || messages.isEmpty()) {
        return 0;
    }
    List<String> existing = jdbc.queryForList("""
            SELECT msg_type || '|' || content FROM agent_chat_message
            WHERE conversation_id = ? ORDER BY seq_no ASC
            """, String.class, conversationId);
    int limit = Math.min(existingCount, messages.size());
    int i = 0;
    while (i < limit) {
        Message m = messages.get(i);
        String fingerprint = m.getMessageType().getValue() + "|" + m.getText();
        if (!fingerprint.equals(existing.get(i))) {
            break;
        }
        i++;
    }
    return i;
}
```

诚实的工程权衡：diff 写入把每轮的写放大从 O(窗口) 降到 O(新增)，代价是多一次前缀 SELECT 与比对逻辑。**窗口 ≤20 条的典型场景，全量快照的单轮写开销本就很小，不必过早优化**；当窗口调大（如 50+）或会话并发上来，diff 版才有意义。两条路径的语义完全等价，切换只是配置选择。

### 7.2 TTL 归档

两级 TTL 语义不同，别混用：

- **Redis TTL（2 小时）**：热层缓存的新鲜度，过期=回源，**不是数据删除**；
- **PG 归档（`archived` 标记）**：业务会话结束后停止参与窗口读取，但行保留供审计。归档用定时任务（如 Spring `@Scheduled`）把 30 天未活跃的会话置位：

```java
// 自研·概念代码 — 定时归档（完整组件：JdbcTemplate 直接执行 UPDATE）
package com.example.agent.memory;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class MemoryArchiveJob {

    private final JdbcTemplate jdbc;

    public MemoryArchiveJob(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 每天 03:17 扫一遍：30 天未活跃的会话置位归档（逻辑出窗、物理留存） */
    @Scheduled(cron = "0 17 3 * * *")
    public void archiveIdleConversations() {
        jdbc.update("""
                UPDATE agent_chat_message SET archived = TRUE
                WHERE archived = FALSE
                  AND conversation_id IN (
                      SELECT conversation_id FROM agent_chat_message
                      GROUP BY conversation_id
                      HAVING MAX(created_at) < now() - INTERVAL '30 days')
                """);
    }
}
```

注意 `archived = TRUE` 的行在 `findByConversationId`/`findConversationIds` 中已被过滤（§4.4 的 SQL 均带 `archived = FALSE` 条件）——归档即"逻辑出窗、物理留存"，与硬删区分开。到期物理清理（如 400 天）是独立的合规策略决策，通常走数据仓库导出后另行处理。

`@Scheduled` 生效的前提是应用类上有 `@EnableScheduling`（Boot 不会自动开启）；多实例部署时归档任务必须只跑一份——用 ShedLock/数据库行锁抢占，或干脆挪到独立的运维 Worker 里执行，避免 N 个实例重复扫表。归档批次的批量大小也应设上限（如每次 1000 会话），防止归档风暴挤占在线写入的连接池。

### 7.3 多租户会话隔离

隔离的锚点是**组合键**：`conversation_id` 全局唯一（推荐 `tenantId:userId:uuid` 格式），叠加行级 `tenant_id` 列双保险。三层防线：

| 层 | 机制 | 失效后果 |
|----|------|---------|
| 生成层 | 会话号生成时拼入租户前缀 | 无 |
| 读取层 | `findByConversationId` 按全局唯一会话号查，天然不跨租户 | 组合键保证 |
| 审计层 | `saveAll` 落库时校验 metadata 的 `tenantId` 与会话号前缀一致，不一致拒绝写入 | 防上游伪造 |

第三层的校验代码加在 `PgChatMemoryRepository.saveAll` 开头即可（`resolveTenant` 返回值与会话号前缀比对，不符抛 `AccessDeniedException`）。只做组合键不做行级校验的系统，一旦某个 Advisor 把租户 context 传错（多租户 Advisor 的经典 bug），数据就静默串租户——写入时校验是最后一道闸。


## 8. Demo 4：企业级治理三件套——审计、GDPR 删除权、成本计量

存储能扛住重启与流量（Demo 2/3），最后一站是治理：**谁来查会话流水、用户要删数据时怎么删、每个租户的记忆花了多少钱**。三件事共用同一张真相表——这就是 §4.1 预埋 `tenant_id`/`user_id`/`archived` 列的回报时刻。先给两个治理服务配一个管理端点，让治理动作全部 curl 可验（真实项目此端点必须挂管理端鉴权，demo 从简）：

```java
// 文件：src/main/java/com/example/agent/memory/MemoryAdminController.java
// 自研·概念代码 — 管理端点：审计查询与删除权执行；阻塞 JDBC 一律按 §6.3 桥接 boundedElastic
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

    /** 治理动作一：按租户拉会话流水（分页） */
    @GetMapping("/audit")
    public Mono<List<ConversationAuditService.AuditRow>> audit(
            @RequestParam String tenantId,
            @RequestParam(defaultValue = "2020-01-01T00:00:00") String since,
            @RequestParam(defaultValue = "100") int limit) {
        return Mono.fromCallable(() -> auditService.audit(tenantId, since, limit))
                .subscribeOn(Schedulers.boundedElastic());
    }

    /** 治理动作二：按用户行使删除权（先清热层、再删真相层，顺序规矩见 §8.2） */
    @DeleteMapping("/erase")
    public Mono<Integer> erase(@RequestParam String tenantId, @RequestParam String userId) {
        return Mono.fromCallable(() -> erasureService.eraseUser(tenantId, userId))
                .subscribeOn(Schedulers.boundedElastic());
    }
}
```

### 8.1 会话审计查询

全量真相表本身就是审计数据源。管理端查询（管理接口在 boundedElastic 上调阻塞仓库，§6.3 的边界规则）：

```java
// 自研·概念代码 — 审计查询服务
package com.example.agent.memory;

import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
public class ConversationAuditService {

    private final JdbcTemplate jdbc;

    public ConversationAuditService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public record AuditRow(long id, String conversationId, int seqNo,
                           String msgType, String content, String createdAt) {}

    /** 按租户 + 时间窗拉会话流水（分页），管理端鉴权后调用 */
    public List<AuditRow> audit(String tenantId, String sinceIso, int limit) {
        return jdbc.query("""
                SELECT id, conversation_id, seq_no, msg_type, content,
                       to_char(created_at, 'YYYY-MM-DD"T"HH24:MI:SS') AS created_at
                FROM agent_chat_message
                WHERE tenant_id = ? AND created_at >= ?::timestamptz
                ORDER BY created_at DESC
                LIMIT ?
                """, (rs, i) -> new AuditRow(rs.getLong("id"), rs.getString("conversation_id"),
                        rs.getInt("seq_no"), rs.getString("msg_type"),
                        rs.getString("content"), rs.getString("created_at")),
                tenantId, sinceIso, limit);
    }
}
```

✅ 立即验证（Demo 2/3 聊过 `c1` 之后）：

```bash
curl -s "http://localhost:8080/admin/memory/audit?tenantId=unknown"
```

✅ 预期现象——JSON 数组逐行吐出会话流水（措辞以你实际聊的为准，assistant 行内容会不同；`msgType` 是小写 `getValue()` 值，§4.4 落库口径）：

```json
[{"id":1,"conversationId":"c1","seqNo":0,"msgType":"user","content":"记住：我的收货地址是上海市浦东新区。","createdAt":"2026-11-07T21:15:03"},{"id":2,"conversationId":"c1","seqNo":1,"msgType":"assistant","content":"好的，已记住您的收货地址是上海市浦东新区。","createdAt":"2026-11-07T21:15:05"} ……（共 4 行）]
```

一个细节值得注意：demo 链路的查询条件是 `tenantId=unknown` 而不是真实租户——demo 的消息没带 metadata，`resolveTenant` 兜底成了 `unknown`（§4.4 说过的那条）。生产链路按 00 篇 §4.4 的 metadata 体系在组装消息时带上 `tenantId`/`userId`，这里就能按真实租户拉流水、按真实用户执行删除。

### 8.2 GDPR 删除权：按用户删除

GDPR 第 17 条要求按数据主体（用户）删除。删除对象横跨两级存储 + 滚动摘要：

```java
// 自研·概念代码 — 删除权执行器
package com.example.agent.memory;

import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class GdprErasureService {

    private final JdbcTemplate jdbc;
    private final HotWindowCache hotWindowCache;

    public GdprErasureService(JdbcTemplate jdbc, HotWindowCache hotWindowCache) {
        this.jdbc = jdbc;
        this.hotWindowCache = hotWindowCache;
    }

    /** 按用户物理删除：先查其全部会话号清热层，再删 PG 行。事务保证原子 */
    @Transactional
    public int eraseUser(String tenantId, String userId) {
        List<String> conversationIds = jdbc.queryForList(
                "SELECT DISTINCT conversation_id FROM agent_chat_message WHERE tenant_id = ? AND user_id = ?",
                String.class, tenantId, userId);
        conversationIds.forEach(id -> hotWindowCache.evict(id).subscribe());
        return jdbc.update(
                "DELETE FROM agent_chat_message WHERE tenant_id = ? AND user_id = ?",
                tenantId, userId);
    }
}
```

三个合规要点：① **顺序**——先清热层（Redis）再删真相层，反过来会出现"删完后热层残影回写"的脏读窗口；② **滚动摘要也是用户数据**——摘要含用户历史，随会话行一起被删（同一 `conversation_id`），无需单独处理，但若摘要被复制到长期记忆表（08 篇的三层架构），那张表必须同样接入删除链路；③ **留存义务冲突**——金融场景"对话留存 5 年"与删除权冲突时，按法域做匿名化替代删除（把 `content`/`metadata` 置空只留统计行），这是法务决策不是工程决策，代码要留 `ERASURE_MODE` 开关。

✅ 立即验证——删除，然后确认"查无此人"：

```bash
curl -s -X DELETE "http://localhost:8080/admin/memory/erase?tenantId=unknown&userId=unknown"
```

✅ 预期现象——返回删掉的行数（demo 链路的消息都落在 `unknown`/`unknown` 名下，所以删的是你聊过的全部 demo 消息：只做 Demo 2 是 4 行，Demo 3 的 `c3` 也做了就是 8 行）：

```text
8
```

```bash
curl -s "http://localhost:8080/memory?conversationId=c1"
```

✅ 预期现象——热层已被 `evict`、真相层已被删，读回为空：

```text
(空——这个会话还没有任何记忆)
```

删除走了"先热层后真相层"的顺序，两级同时干净——这正是上面合规要点①的可见版。

### 8.3 记忆成本计量

记忆不是免费的：窗口越长，每轮 prompt token 越多。计量口径从全量真相表直接聚合：

```sql
-- 自研·概念代码 — 租户记忆占用日报（管理/计费侧拉取）
SELECT tenant_id,
       COUNT(DISTINCT conversation_id)                              AS conversations,
       COUNT(*)                                                     AS messages,
       ROUND(AVG(octet_length(content)) / 1024.0, 2)                AS avg_content_kb,
       SUM(CASE WHEN created_at > now() - INTERVAL '1 day'
                THEN 1 ELSE 0 END)                                  AS messages_last_24h
FROM agent_chat_message
WHERE archived = FALSE
GROUP BY tenant_id;
```

工程上把 `messages_last_24h × 每消息平均 token` 折算成"记忆携带成本"，与 00 篇 §3.2 的 Usage 台账并读：**回复成本（Usage）+ 记忆携带成本（窗口 token）= 单轮真实成本**。窗口大小（`maxMessages`）与压缩阈值（`COMPACT_THRESHOLD`）就是这两个成本的调节阀——调优依据来自数据，不来自感觉。

SQL 聚合是管理侧视角；在线链路里更实用的是**逐请求的窗口 token 计量**——在 `add` 写穿透时顺手折算，让每个租户的成本台账实时滚动：

```java
// 自研·概念代码 — 窗口 token 估算与记账（挂接 TwoTierChatMemory.add / saveAll 之后）
package com.example.agent.memory;

import java.util.List;
import org.springframework.ai.chat.messages.Message;
import org.springframework.stereotype.Service;

@Service
public class MemoryCostMeter {

    /**
     * Token 估算：无 tokenizer 依赖的工程近似。
     * 中文约 1 字符 ≈ 0.6~1 token，英文约 4 字符 ≈ 1 token；
     * 混合文本取保守上界按 2 字符/token 计。精确值以模型网关返回的
     * Usage.getPromptTokens() 为准（00 篇 §3.2），此处用于"预算预警"而非计费。
     */
    private static final int CHARS_PER_TOKEN = 2;

    private final TenantCostLedger ledger;   // 00 篇 §3.2 的租户成本台账

    public MemoryCostMeter(TenantCostLedger ledger) {
        this.ledger = ledger;
    }

    public int meterWindow(String tenantId, String conversationId, List<Message> window) {
        int chars = window.stream()
                .mapToInt(m -> m.getText() == null ? 0 : m.getText().length())
                .sum();
        int estimatedTokens = chars / CHARS_PER_TOKEN;
        // 记账：窗口 token 随会话滚动；超阈值触发告警或强制压缩（§7.1 联动）
        // ledger.recordMemoryTokens(tenantId, conversationId, estimatedTokens);
        return estimatedTokens;
    }
}
```

两个口径的分工：**估算值（本类）用于预算闸门**——窗口 token 超过租户配额就触发压缩或拒写；**精确值（Usage）用于计费**——模型网关每轮返回的 `getPromptTokens()` 里天然包含记忆部分。把估算与精确的偏差率定期回算（估算 ÷ 精确），偏差稳定在 ±20% 内即可继续用估算做闸门。

✅ 立即验证——§8.2 刚把 demo 数据删干净了？正好，先聊两轮新会话再跑报表（一次 `/chat` 一轮，`conversationId=c2`），然后把上面的 SQL 存为 `report.sql` 执行：

```bash
docker exec -i memory-pg psql -U postgres < report.sql
```

✅ 预期现象——按租户聚合出一张小报表（数字以你实际聊的轮数为准）：

```text
 tenant_id | conversations | messages | avg_content_kb | messages_last_24h
-----------+---------------+----------+----------------+-------------------
 unknown   |             1 |        4 |             0.04 |                 4
```


## 9. 常见误区清单

1. **直接 JSON 序列化 `Message`**：写入成功、读回炸（`LinkedHashMap` 或 `no property-based Creator`），且首次无历史不炸、第二次才炸——必须 round-trip 验证读写两端。
2. **builder 方法名张冠李戴**：`UserMessage`/`SystemMessage` 用 `metadata(Map)`，`AssistantMessage` 用 `properties(Map)`——复制粘贴重建代码时静默丢失元数据。
3. **在 Repository 里做窗口裁剪**：窗口属于 `MessageWindowChatMemory` 门面；自研仓库越权裁剪会让两级存储视图分裂。
4. **`saveAll` 改成增量 append**：窗口淘汰后库内残留已出窗消息，读回≠窗口视图；要快照语义（或等价 diff）。
5. **EventLoop 上裸调阻塞仓库**：挂在 Advisor 链上的记忆读写框架已调度；自研组件额外调用必须 `boundedElastic` 桥接。
6. **Redis TTL 当成删除**：热层过期只是回源信号；删除权必须显式 `evict` + 删行，顺序是先热层后真相层。
7. **只做会话号唯一、不做行级租户校验**：上游 context 传错即静默串租户，写入时校验是最后一道闸。
8. **窗口大小无显式声明**：依赖隐式默认值（20），调优时无人知道生产窗口多大——显式 `maxMessages(...)` 让它成为可审计配置。
9. **热层大 key 不设防**：长会话窗口整串 JSON 塞一个 Redis key，窗口越大 value 越大，读写延迟随之劣化，Redis 单线程被大 value 拖垮。治理：窗口上限封顶（`maxMessages`）+ 压缩（§7.1）让 value 天然有界，并对 value 字节数加监控告警。
10. **审计与窗口共用一张表还嫌它慢**：真相表按会话序存全量，管理端大范围扫描会与在线写竞争。重审计场景应在 `saveAll` 前由异步管线把消息摘走一份到宽表/数仓，真相表只服务记忆读写，审计查询走副本。


## 10. 企业级应用场景

> **本节做什么**：前文四个 demo 回答了"记忆持久化与治理怎么做"（重启失忆 → 自研落库 → Redis 热窗口 → 治理三件套）；本节回答"**真实企业里谁在用它、卡在哪、靠本篇哪个技术点接住**"。§10.1 是看图题（每个行业的现场长什么样），§10.2 是照抄题（四个场景各配一个**零模型调用、输出完全确定**的自包含小工程）。与本篇 §11「适用场景与不适用场景」分工：那边是选型判断题，这边是行业现场题。

### 10.1 场景速查总表（按行业）

| 行业/业务线 | 现场：这家公司在做什么 | 卡点：为什么这事不好办 | 落点：本篇哪个技术点接住 |
|---|---|---|---|
| 智能客服·跨天续聊 | 用户今天报订单号，明天换设备回来接着问 | 默认记忆活在进程里——§2.3 亲手跑过的重启失忆，发布/实例漂移一次就逼用户重报单号 | 自研仓储落库让记忆活过重启（§4/§5）：PG 全量真相 + 换存储不换调用方 |
| 金融投顾·对话合规留痕 | 监管要求每轮投顾对话逐字可回溯、留存数年 | 窗口淘汰即丢历史（§2.6），内存实现连一个查询接口都没有 | 全量真相表即审计源 + 审计查询端点（§4.1/§8.1） |
| 出海 SaaS·GDPR 删除权 | 欧洲用户行使"被遗忘权"，要求数据全链路删除 | 只删真相层热层还有残影，回写就是脏读；Redis TTL 过期不等于删除（§9 误区六） | 先热层后真相层的删除顺序（§8.2），归档行同样在删除范围内 |
| 多租户 SaaS 平台·会话隔离 | 几百家企业租户共用一套 Agent 平台 | 上游把租户 context 传错就静默串租户，A 租户读到 B 租户的会话 | 组合键 + 写入时行级租户校验（§7.3）：不一致拒绝写入是最后一道闸 |
| 成本敏感产品·记忆计量 | 按租户计费的 AI 产品，窗口越长每轮越贵 | "记忆花了多少钱"答不上来，maxMessages 调优全靠感觉 | 窗口 token 估算做预算闸门 + 回复 Usage 做计费（§8.3），调节阀是窗口与压缩阈值（§7.1） |
| 医疗随访·长期记忆保留 | 患者过敏史/随访计划跨月有效，随访对话跨月续聊 | 窗口硬淘汰把过敏史挤掉是医疗事故，全量硬塞 Token 成本爆炸 | 滚动摘要保语义主线（§7.1）+ 归档保留供回溯（§7.2） |
| 高并发客服·读路径提速 | 峰值每轮对话都打 PG 拉全量窗口，连接池告急 | 全量快照写放大叠加读多写少，在线延迟上不去 | Redis 热窗口两级方案（§6）：命中亚毫秒，miss 回源并可随时丢弃重建 |
| 律所/法务·证据级会话还原 | 会话记录要作为证据逐字逐序还原，跨 SDK 升级可读 | 存储格式与 SDK 类型耦合越深，升级日"存量读不回"风险越大（§3） | Map 自描述契约与 SDK 类型解耦（§3.2/§3.3） |
| 电商大促·工具轨迹审计 | Agent 帮用户改地址要查库存/优惠券，多轮工具调用 | 官方 JDBC 仓储对工具消息静默过滤（§4.5 红线），工具轨迹无声丢失 | 自研仓储留痕（§4.4）+ 循环内外语义（§2.7.6） |
| 企业知识助手·人格热切换 | 管理员切换 system 人格/策略，旧人格不能残留 | 追加新 System 时旧的被全部移除（§2.6），库内视图与窗口不一致就"精分" | 窗口行为规则（§2.6）+ saveAll 全量快照语义（§4.4） |
| 跨国金融·留存义务与删除权冲突 | "对话留存 5 年"的监管义务撞上 GDPR 删除权 | 物理删违反留存义务，不删违反删除权 | 匿名化替代删除（§8.2 要点③）：内容置空只留统计行，ERASURE_MODE 开关 |

> 共同判据一眼看穿：上表能落地的行，全部出现"**记忆要被留存、被查证、被删除或被计量**"——存储只是手段，治理才是目的。反例是一次性问答、翻译摘要这类无状态调用（§11 的不适用场景）：没有"要管的历史"，内存仓库足矣。

### 10.2 重点场景 × 基础 demo：照抄就能跑

四个最高频的落地形态——**落库 round-trip、GDPR 删除权、审计与成本计量、TTL 归档**（分别对应本篇 Demo 2 的存储范式、§8.2、§8.1+§8.3、§7.2）。与 04 篇的场景 demo（场景一要真调模型）不同，本篇四个 demo **全部零模型调用、输出完全确定**——直接操作 ChatMemory/Repository 组件（本篇 Demo 4 正是这个形态）；每个 demo 都是自清理幂等设计，重复 curl 同一端点，输出逐字一致。

> **demo 工程约定（四处逐字自洽）**：包根 `test.test45`、启动类 `ApplicationTest45`、路由前缀 `/test45/**`、profile 名与配置文件名 `application-test45.yaml` 逐字一致；工程号本身可以换（本篇 = **test45**），自洽不能破。端口固定 8081——同一台机器同时只跑一个 demo 工程。本篇 demo 不真调模型：`DEEPSEEK_API_KEY` 设任意非空占位值即可启动。

demo 骨架目录树（四个场景共用这一个工程）：

```text
src/main/java/test/test45/
├── ApplicationTest45.java               # 启动类：挂 profile test45（下面给出全文）
├── config/
│   └── PersistDemoConfig.java           # 窗口门面装配：maxMessages(20) 显式声明（下面给出全文）
├── memory/
│   ├── SimDbChatMemoryRepository.java   # 自研"模拟库"仓库：JSON 落库 + builder 重建（§3.2/§4.4 范式，下面给出全文）
│   ├── MemoryAuditService.java          # 场景三：审计与成本计量（§8.1/§8.3，场景三给出全文）
│   └── MemoryArchiveService.java        # 场景四：TTL 归档（§7.2，场景四给出全文）
└── controller/
    ├── PersistRoundTripController.java  # 场景一：落库与读回 round-trip（场景一给出全文）
    ├── GdprErasureController.java       # 场景二：GDPR 删除权（场景二给出全文）
    ├── AuditCostController.java         # 场景三：审计与成本计量（场景三给出全文）
    └── ArchiveController.java           # 场景四：TTL 归档（场景四给出全文）
src/main/resources/
└── application-test45.yaml              # profile 配置（下面给出全文）
```

**骨架四件（先建好，四个场景直接加类）**——启动类全文：

```java
// test/test45/ApplicationTest45.java —— 启动类：profile 与配置文件名逐字自洽
package test.test45;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 教程 05 夹 05 篇·企业级场景基础 demo
 * 场景一 落库 round-trip / 场景二 GDPR 删除权 / 场景三 审计与成本计量 / 场景四 TTL 归档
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

`src/main/resources/application-test45.yaml` 全文照抄（exclude 清单 = 把与本 demo 无关的自动配置关掉，否则全家桶依赖会让上下文因缺它们的配置而起不起得来全看它们；**`OpenAiChatAutoConfiguration` 不排除**——三要素与主篇 §2.1 工程同构，虽然本篇 demo 零模型调用）：

```yaml
server:
  port: 8081                              # 同一台机器同时只跑一个 demo 工程
spring:
  ai:
    openai:
      base-url: https://api.deepseek.com  # DeepSeek 的 OpenAI 兼容端点（主篇 §2.1 同款：SDK 在其后拼接 chat/completions）
      api-key: ${DEEPSEEK_API_KEY}        # 密钥走环境变量；本篇 demo 零真实模型调用，设任意非空占位值即可启动
      chat:
        model: deepseek-chat              # 2.0.0 的键是 chat.model（主篇 §2.1 同款）
  autoconfigure:
    exclude:
      # ---- 数据与存储：记忆仓库是内存模拟表，不连数据库/Redis ----
      - org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceInitializationAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration
      - org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration
      - org.springframework.boot.data.redis.autoconfigure.DataRedisReactiveAutoConfiguration
      # ---- 安全：demo 端点不做鉴权（生产必须补，§8.1 的管理端鉴权）----
      - org.springframework.boot.security.autoconfigure.web.reactive.ReactiveWebSecurityAutoConfiguration
      - org.springframework.boot.security.oauth2.server.resource.autoconfigure.reactive.ReactiveOAuth2ResourceServerAutoConfiguration
      - org.springframework.boot.security.autoconfigure.web.reactive.ReactiveOAuth2ResourceServerWebSecurityAutoConfiguration
      - org.springframework.boot.security.autoconfigure.ReactiveUserDetailsServiceAutoConfiguration
      - org.springframework.boot.security.autoconfigure.actuate.web.reactive.ReactiveManagementWebSecurityAutoConfiguration
      # ---- OpenAI 非 chat 能力：本 demo 零模型调用，保留 chat 自动装配（三要素同构），其余排除 ----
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

窗口门面装配全文（仓库换装的合法缝 §2.5 + 窗口显式声明 §9 误区八）：

```java
// test/test45/config/PersistDemoConfig.java —— 场景共用的窗口门面装配
package test.test45.config;

import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.ChatMemoryRepository;
import org.springframework.ai.chat.memory.MessageWindowChatMemory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 场景共用的装配只做一件事：显式声明窗口门面。
 * 仓库换装的合法缝在自动配置侧（本篇 §2.5 字节码实证）：SimDbChatMemoryRepository 是 @Repository Bean，
 * 它一注册，ChatMemoryAutoConfiguration 里的 InMemoryChatMemoryRepository 就让位——
 * 自研仓库不需要实现 ChatMemory，只需要实现 ChatMemoryRepository 四个方法（§2.4 唯一实现缝）。
 */
@Configuration
public class PersistDemoConfig {

    /** 显式声明窗口门面：maxMessages(20) 写成可审计配置，不依赖隐式默认值（本篇 §9 误区八） */
    @Bean
    ChatMemory chatMemory(ChatMemoryRepository simDbRepository) {
        return MessageWindowChatMemory.builder()
                .chatMemoryRepository(simDbRepository)
                .maxMessages(20)
                .build();
    }
}
```

自研"模拟库"仓库全文（四个场景共用——§4.4 自研仓储的学习态替身："表"是内存 List、行内消息以 JSON 字符串落库，round-trip 链路一行不少）：

```java
// test/test45/memory/SimDbChatMemoryRepository.java
// Spring AI 2.0.0 — 自研内存模拟库仓库：用 List 模拟"全量真相表"，行内消息以 JSON 字符串落库。
// 范式对照本篇 §3.2/§4.4：Message 直接 JSON 序列化读回必炸（§3 铁律），落库走 Map 中间格式 + 按 MessageType builder 重建。
package test.test45.memory;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.springframework.ai.chat.memory.ChatMemoryRepository;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.stereotype.Repository;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/**
 * 内存模拟库仓库（本篇 §4.4 自研 PgChatMemoryRepository 的学习态替身）：
 * - "表" = List&lt;MemoryRow&gt;，一行 = 一条消息，治理列（租户/用户/序号/时间戳/归档标记）预埋思路同 §4.1 表设计；
 * - 落库态 = JSON 字符串：saveAll 时 Message→Map→JSON，findByConversationId 时 JSON→Map→builder 重建——
 *   这条链就是 §4.3 round-trip 铁律的运行态版本；
 * - 阻塞签名与真实 JDBC 相同，但本实现零 I/O，EventLoop 上直调安全（真换 PG 必须按 §6.3 桥接 boundedElastic）。
 */
@Repository
public class SimDbChatMemoryRepository implements ChatMemoryRepository {

    /** 一行 = 一条消息：msg_type/content 拆列、msg_json 为落库态——列划分对照 §4.1 的真相表设计 */
    public record MemoryRow(String tenantId, String userId, String conversationId,
                            int seqNo, String msgType, String content, String msgJson,
                            Instant createdAt, boolean archived) {}

    private static final String KEY_TYPE = "type";
    private static final String KEY_CONTENT = "content";
    private static final String KEY_METADATA = "metadata";

    private final ObjectMapper objectMapper;
    /** "全量真相表"：demo 用 List 顶替 PG 表，行数与行内容随写入变化 */
    private final List<MemoryRow> table = new ArrayList<>();

    public SimDbChatMemoryRepository(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    // ---------- ChatMemoryRepository 四方法（阻塞签名，§2.4 唯一实现缝） ----------

    @Override
    public List<String> findConversationIds() {
        // DISTINCT + WHERE archived = FALSE：归档会话"逻辑出窗"（§7.2）
        return table.stream()
                .filter(r -> !r.archived())
                .map(MemoryRow::conversationId)
                .distinct()
                .toList();
    }

    @Override
    public List<Message> findByConversationId(String conversationId) {
        // WHERE conversation_id = ? AND archived = FALSE ORDER BY seq_no——每行 JSON→Map→Message 重建
        return table.stream()
                .filter(r -> r.conversationId().equals(conversationId) && !r.archived())
                .sorted(Comparator.comparingInt(MemoryRow::seqNo))
                .map(r -> fromMap(readMap(r.msgJson())))
                .toList();
    }

    @Override
    public void saveAll(String conversationId, List<Message> messages) {
        // 幂等写：先删后插（窗口语义 = 全量快照，§4.4——为什么不能增量 append 见 §9 误区四）；
        // 只删非归档行：归档行物理留存不动——归档 ≠ 删除（§7.2 与 §8.2 的分野）
        table.removeIf(r -> r.conversationId().equals(conversationId) && !r.archived());
        int seq = 0;
        for (Message message : messages) {
            table.add(new MemoryRow(
                    resolveMeta(message, "tenantId", "unknown"),
                    resolveMeta(message, "userId", "unknown"),
                    conversationId,
                    seq++,
                    message.getMessageType().getValue(),        // 小写枚举值，§4.4 落库口径
                    message.getText(),
                    objectMapper.writeValueAsString(toMap(message)),   // ★ 落库态是 JSON 字符串，不是 Message 引用
                    Instant.now(),
                    false));
        }
    }

    @Override
    public void deleteByConversationId(String conversationId) {
        // 物理删除（含归档行）——GDPR 删除权走这里，与归档的"逻辑出窗"形成对照（§8.2 vs §7.2）
        table.removeIf(r -> r.conversationId().equals(conversationId));
    }

    // ---------- 管理侧辅助（模拟 SQL：生产形态见 §7.2/§8.1/§8.2 的对应语句） ----------

    /** 按租户 + 用户查会话号（GDPR 删除前先定位数据主体名下全部会话，§8.2） */
    public List<String> conversationIdsOfUser(String tenantId, String userId) {
        return table.stream()
                .filter(r -> r.tenantId().equals(tenantId) && r.userId().equals(userId))
                .map(MemoryRow::conversationId)
                .distinct()
                .toList();
    }

    /** 按租户 + 用户物理删除（含归档行），返回删除行数——删除行数本身就是审计留痕（§8.2） */
    public int eraseUser(String tenantId, String userId) {
        int before = table.size();
        table.removeIf(r -> r.tenantId().equals(tenantId) && r.userId().equals(userId));
        return before - table.size();
    }

    /** 按租户拉全部行（含归档行），按会话 + 序号排序——真相表即审计源（§8.1） */
    public List<MemoryRow> rowsOfTenant(String tenantId) {
        return table.stream()
                .filter(r -> r.tenantId().equals(tenantId))
                .sorted(Comparator.comparing(MemoryRow::conversationId)
                        .thenComparingInt(MemoryRow::seqNo))
                .toList();
    }

    /** 会话最后活跃时刻 = 行内最大 createdAt（归档任务的判据，§7.2 的 HAVING MAX(created_at)） */
    public Optional<Instant> lastActiveOf(String conversationId) {
        return table.stream()
                .filter(r -> r.conversationId().equals(conversationId))
                .map(MemoryRow::createdAt)
                .max(Instant::compareTo);
    }

    /** 演示辅助：把某会话的写入时刻回拨指定时长，模拟"长期未活跃"（生产里时间自然流逝，无需此方法） */
    public void backdateConversation(String conversationId, Duration age) {
        Instant past = Instant.now().minus(age);
        for (int i = 0; i < table.size(); i++) {
            MemoryRow r = table.get(i);
            if (r.conversationId().equals(conversationId)) {
                table.set(i, new MemoryRow(r.tenantId(), r.userId(), r.conversationId(),
                        r.seqNo(), r.msgType(), r.content(), r.msgJson(), past, r.archived()));
            }
        }
    }

    /** 置位归档标记（逻辑出窗、物理留存），返回置位行数——§7.2 归档 UPDATE 的仓库侧 */
    public int markArchived(String conversationId) {
        int count = 0;
        for (int i = 0; i < table.size(); i++) {
            MemoryRow r = table.get(i);
            if (r.conversationId().equals(conversationId) && !r.archived()) {
                table.set(i, new MemoryRow(r.tenantId(), r.userId(), r.conversationId(),
                        r.seqNo(), r.msgType(), r.content(), r.msgJson(), r.createdAt(), true));
                count++;
            }
        }
        return count;
    }

    /** 某会话在库行数（含归档行）——验证"归档 ≠ 删除"的物理留存证据 */
    public int rowCountOfConversation(String conversationId) {
        return (int) table.stream().filter(r -> r.conversationId().equals(conversationId)).count();
    }

    // ---------- Message ↔ Map ↔ JSON 编解码（§3.2 范式；键序固定，JSON 逐字可对照） ----------

    /** Message → Map：LinkedHashMap 固定 type→content→metadata 键序；metadata 键排序后落库，存储格式逐字稳定 */
    private Map<String, Object> toMap(Message message) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put(KEY_TYPE, message.getMessageType().getValue());
        map.put(KEY_CONTENT, message.getText());
        // metadata 键排序落库：框架的 AbstractMessage 构造器（javap -c 实证）会把传入 metadata
        // 复制进 HashMap 并自动 put("messageType", 类型)——HashMap 键序不稳定，排序后存储 JSON 逐字可对照
        Map<String, Object> sortedMetadata = new LinkedHashMap<>();
        if (message.getMetadata() != null) {
            message.getMetadata().entrySet().stream()
                    .sorted(Map.Entry.comparingByKey())
                    .forEach(e -> sortedMetadata.put(e.getKey(), e.getValue()));
        }
        map.put(KEY_METADATA, sortedMetadata);
        return map;
    }

    /** JSON → Map（Jackson 3 的异常是 unchecked，无需 try/catch，§4.2 同款调用形态） */
    private Map<String, Object> readMap(String json) {
        return objectMapper.readValue(json, new TypeReference<Map<String, Object>>() {});
    }

    /** Map → Message：按 MessageType 分发 builder 重建——ASSISTANT 用 properties() 不是 metadata()（§3.2 陷阱） */
    @SuppressWarnings("unchecked")
    private Message fromMap(Map<String, Object> map) {
        MessageType type = MessageType.valueOf(String.valueOf(map.get(KEY_TYPE)).toUpperCase());
        String content = String.valueOf(map.get(KEY_CONTENT));
        Map<String, Object> metadata = map.get(KEY_METADATA) == null
                ? Map.of()
                : (Map<String, Object>) map.get(KEY_METADATA);
        return switch (type) {
            // USER/SYSTEM 的 builder 元数据方法名是 metadata(Map)（§3.2 规格表）
            case USER -> UserMessage.builder().text(content).metadata(metadata).build();
            case SYSTEM -> SystemMessage.builder().text(content).metadata(metadata).build();
            // ★ 差异点：AssistantMessage 的 builder 是 properties(Map)——复制粘贴最易踩的静默坑（§3.2）
            case ASSISTANT -> AssistantMessage.builder().content(content).properties(metadata).build();
            // TOOL 消息由工具管线管理，demo 场景不产生；按 ASSISTANT 形态保底只保正文（§4.2 同款口径）
            case TOOL -> AssistantMessage.builder().content(content).properties(metadata).build();
        };
    }

    /** 从消息 metadata 取治理列值（缺省兜底落 unknown——§4.4 的 resolveTenant/resolveUser 同款） */
    private String resolveMeta(Message message, String key, String fallback) {
        Map<String, Object> metadata = message.getMetadata();
        Object value = metadata == null ? null : metadata.get(key);
        return value == null ? fallback : String.valueOf(value);
    }
}
```

✅ **跑一下**（先起 `ApplicationTest45`，控制台见 `Netty started on port 8081` 即成功）：四个场景的端点都是 `POST`，各自独立、互不依赖、先后顺序无关。失败排查：启动即报占位符解析错误 → `DEEPSEEK_API_KEY` 没设（任意非空值即可）；启动报找不到 Bean → 类没落在 `test.test45` 的同级或子包（组件扫描覆盖不到）；启动报 exclude 类不合法 → yaml 排除清单抄漏了行。

**场景一：会话落库与读回 round-trip——"写入成功"不算数，读回来还是原样才算数**

- **业务现场**：客服/助理产品把会话记忆搬进数据库——每轮问答落库，跨天、跨设备、跨重启都要读回同一份历史。
- **痛点**：§3 的铁律现场——`Message` 直接序列化"写入成功、读回必炸"，且首次无历史不炸、第二次才炸；round-trip 必须读写两端都过，还要有一眼可验的证据。
- **落点**：§3.2 Map 中间格式 + 按 MessageType builder 重建；§4.4 仓库四方法与 saveAll 全量快照；§2.5 装配缝——自研仓库 Bean 一注册，InMemory 自动让位。
- **设计要点**：demo 的"数据库"是内存 List 模拟表，但**落库态是真 JSON 字符串**（saveAll 序列化、findBy 反序列化重建）——round-trip 链路一行不少；消息带 metadata，正好覆盖 USER 的 `metadata()` 与 ASSISTANT 的 `properties()` 差异。

controller 全文（新文件，照抄即用）：

```java
// test/test45/controller/PersistRoundTripController.java —— 场景一：落库与读回 round-trip（零模型调用）
package test.test45.controller;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import test.test45.memory.SimDbChatMemoryRepository;

/**
 * 场景一：客服/助理产品把会话记忆搬进数据库——每轮问答落库，跨天、跨重启都要读回同一份历史。
 * 看的不是模型回答，是 round-trip 证据：落库态是 JSON 字符串、读回是 builder 重建、两端逐条一致。
 * "数据库"是内存 List 模拟表（SimDbChatMemoryRepository），但序列化/重建链一行不少。
 */
@RestController
@RequestMapping("/test45/persist")
public class PersistRoundTripController {

    private final ChatMemory chatMemory;                  // 窗口门面（装配链包住下面的自研仓库）
    private final SimDbChatMemoryRepository repository;   // 自研"模拟库"——看落库形态的窗口

    public PersistRoundTripController(ChatMemory chatMemory, SimDbChatMemoryRepository repository) {
        this.chatMemory = chatMemory;
        this.repository = repository;
    }

    @PostMapping("/demo")
    public String demo() {
        String conversationId = "persist-rt-1";
        // 自清理：先删本会话旧行再种数据——重复跑本 demo 输出稳定（幂等）
        repository.deleteByConversationId(conversationId);

        // 两条消息：USER 带 metadata、ASSISTANT 带 properties——正好覆盖 §3.2 的 builder 方法名差异。
        // LinkedHashMap 固定键序：让存储行 JSON 的键顺序逐字确定，方便照抄对照。
        Map<String, Object> userMeta = new LinkedHashMap<>();
        userMeta.put("tenantId", "t-01");
        userMeta.put("userId", "u-1001");

        List<Message> turn = List.of(
                UserMessage.builder()
                        .text("记住：我的收货地址是上海市浦东新区。")
                        .metadata(userMeta)
                        .build(),
                AssistantMessage.builder()
                        .content("已记住您的收货地址：上海市浦东新区。")
                        // ★ 差异点：AssistantMessage 的 builder 元数据方法叫 properties()（§3.2 陷阱）
                        .properties(new LinkedHashMap<>(userMeta))
                        .build());

        // 窗口合并后 saveAll——落库发生在这一行：两条消息序列化成 JSON 字符串写入"表"
        chatMemory.add(conversationId, turn);

        // 看落库形态：每行一个 JSON 字符串（存储态）——这就是 §3.2 说的"自描述三元 Map"的序列化结果
        repository.rowsOfTenant("t-01").stream()
                .filter(r -> r.conversationId().equals(conversationId))
                .forEach(r -> System.out.println("[场景一] 存储行 #" + r.seqNo() + " " + r.msgJson()));

        // 读回：get → findByConversationId → JSON→Map→builder 重建——这条链就是 round-trip 本体
        List<Message> restored = chatMemory.get(conversationId);
        System.out.println("[场景一] 读回重建（JSON → Map → builder）：");
        for (int i = 0; i < restored.size(); i++) {
            Message m = restored.get(i);
            System.out.println("  #" + (i + 1) + " " + m.getMessageType() + " " + m.getText()
                    + " metadata键数=" + m.getMetadata().size());
        }

        // round-trip 校验：读写两端逐条对照（条数 / 类型 / 正文 / 元数据）——§4.3 断言的运行态版
        boolean sizeOk = restored.size() == turn.size();
        boolean typeOk = sizeOk, textOk = sizeOk, metaOk = sizeOk;
        for (int i = 0; i < turn.size() && sizeOk; i++) {
            typeOk = typeOk && restored.get(i).getMessageType() == turn.get(i).getMessageType();
            textOk = textOk && restored.get(i).getText().equals(turn.get(i).getText());
            metaOk = metaOk && restored.get(i).getMetadata().equals(turn.get(i).getMetadata());
        }
        System.out.println("[场景一] round-trip 校验：条数一致=" + sizeOk
                + " 类型一致=" + typeOk + " 正文一致=" + textOk + " 元数据一致=" + metaOk);

        return "round-trip：" + restored.size() + " 条消息落库并读回，校验 "
                + (sizeOk && typeOk && textOk && metaOk ? "全部通过" : "失败");
    }
}
```

✅ **跑一下**：

```bash
curl -s -X POST http://localhost:8081/test45/persist/demo
```

预期响应：

```text
round-trip：2 条消息落库并读回，校验 全部通过
```

控制台预期输出（逐字对照；metadata 里多出的 `messageType` 键是框架自动注入的，见下方解读）：

```text
[场景一] 存储行 #0 {"type":"user","content":"记住：我的收货地址是上海市浦东新区。","metadata":{"messageType":"USER","tenantId":"t-01","userId":"u-1001"}}
[场景一] 存储行 #1 {"type":"assistant","content":"已记住您的收货地址：上海市浦东新区。","metadata":{"messageType":"ASSISTANT","tenantId":"t-01","userId":"u-1001"}}
[场景一] 读回重建（JSON → Map → builder）：
  #1 USER 记住：我的收货地址是上海市浦东新区。 metadata键数=3
  #2 ASSISTANT 已记住您的收货地址：上海市浦东新区。 metadata键数=3
[场景一] round-trip 校验：条数一致=true 类型一致=true 正文一致=true 元数据一致=true
```

两个值得盯住的细节：① **metadata 里的 `messageType` 键不是 demo 放的**——框架 `AbstractMessage` 的构造器（javap -c 实证）把传入 metadata 复制进 HashMap 并自动 `put("messageType", 消息类型)`，任何带 metadata 的消息落库都多这一个键；读回时它随 metadata 原样往返，四项校验全绿。② 存储侧把 metadata **按键排序后落库**（`toMap` 里的 sorted）——HashMap 键序不稳定，排序让存储格式逐字可对照；存储格式是自己的契约，键序固定同样是 §3.3 升级解耦原则的一部分。

**场景二：GDPR 删除权——删除按"数据主体"划范围，不按单个会话号**

- **业务现场**：出海 SaaS 收到用户的"被遗忘权"请求：删除该用户名下全部对话数据。
- **痛点**：§9 误区六——把 Redis TTL 当删除、只删真相层留热层残影；删除范围按用户（tenant_id + user_id）横跨全部会话与归档行，不是 clear 一个会话号了事。
- **落点**：§8.2——先定位数据主体名下全部会话，再物理删除（demo 无热层可清；生产必须先 evict 热层再删真相层）；删除行数本身就是审计留痕。
- **设计要点**：两个用户各一个会话，删 u-9001 后对照 u-9002 未受牵连——"删对了范围"比"删了"更重要。

controller 全文（新文件，照抄即用）：

```java
// test/test45/controller/GdprErasureController.java —— 场景二：GDPR 删除权（零模型调用）
package test.test45.controller;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import test.test45.memory.SimDbChatMemoryRepository;

/**
 * 场景二：出海 SaaS 收到用户的"被遗忘权"请求，要删除该用户名下全部对话数据。
 * 删除范围按"数据主体（用户）"而不是单个会话号——这正是真相表预埋 user_id 列的回报（§8.2）。
 */
@RestController
@RequestMapping("/test45/gdpr")
public class GdprErasureController {

    private final ChatMemory chatMemory;
    private final SimDbChatMemoryRepository repository;

    public GdprErasureController(ChatMemory chatMemory, SimDbChatMemoryRepository repository) {
        this.chatMemory = chatMemory;
        this.repository = repository;
    }

    @PostMapping("/demo")
    public String demo() {
        // 自清理：删掉两个演示会话旧行再种数据——重复跑本 demo 输出稳定（幂等）
        repository.deleteByConversationId("gdpr-a");
        repository.deleteByConversationId("gdpr-b");
        seed("gdpr-a", "t-01", "u-9001");
        seed("gdpr-b", "t-01", "u-9002");

        System.out.println("[场景二] 删除前：u-9001 名下会话 = " + repository.conversationIdsOfUser("t-01", "u-9001")
                + "，u-9002 名下会话 = " + repository.conversationIdsOfUser("t-01", "u-9002"));

        // 行使删除权：物理删除（含归档行），返回删除行数——行数本身就是审计留痕
        int erased = repository.eraseUser("t-01", "u-9001");
        System.out.println("[场景二] 行使删除权：DELETE 行 WHERE tenant_id='t-01' AND user_id='u-9001' → 删除 "
                + erased + " 行");

        System.out.println("[场景二] 删除后：u-9001 名下会话 = " + repository.conversationIdsOfUser("t-01", "u-9001")
                + "，u-9002 名下会话 = " + repository.conversationIdsOfUser("t-01", "u-9002") + "（未受牵连）");
        System.out.println("[场景二] 合规要点：demo 无热层可清；生产必须先 evict 热层再删真相层（§8.2 顺序红线）");

        return "已删除 u-9001 的 " + erased + " 行；u-9002 的会话未受影响";
    }

    /** 种一个"用户 + 两轮问答"的会话（消息带租户/用户 metadata——治理列的来源，§4.4） */
    private void seed(String conversationId, String tenantId, String userId) {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("tenantId", tenantId);
        meta.put("userId", userId);
        chatMemory.add(conversationId, List.of(
                UserMessage.builder()
                        .text("帮我查一下保单的现金价值。")
                        .metadata(meta)
                        .build(),
                AssistantMessage.builder()
                        .content("已收到您的查询，保单现金价值为 12,800 元。")
                        .properties(new LinkedHashMap<>(meta))
                        .build()));
    }
}
```

✅ **跑一下**：

```bash
curl -s -X POST http://localhost:8081/test45/gdpr/demo
```

预期响应：

```text
已删除 u-9001 的 2 行；u-9002 的会话未受影响
```

控制台预期输出（逐字对照）：

```text
[场景二] 删除前：u-9001 名下会话 = [gdpr-a]，u-9002 名下会话 = [gdpr-b]
[场景二] 行使删除权：DELETE 行 WHERE tenant_id='t-01' AND user_id='u-9001' → 删除 2 行
[场景二] 删除后：u-9001 名下会话 = []，u-9002 名下会话 = [gdpr-b]（未受牵连）
[场景二] 合规要点：demo 无热层可清；生产必须先 evict 热层再删真相层（§8.2 顺序红线）
```

读法：删除前两个用户各占一个会话；`eraseUser` 只动了 u-9001 的 2 行，u-9002 的会话原样在库——按用户划范围的删除，边界就是行级治理列（§4.1 预埋 `user_id` 列的回报时刻）。

**场景三：会话审计与成本计量——真相表本身就是审计源与计量源**

- **业务现场**：金融/医疗合规要按租户拉会话流水；按租户计费的产品要回答"这个租户的记忆花了多少钱"。
- **痛点**：内存实现没有查询接口（§1 的合规失守）；窗口 token 成本没人计量，调优靠感觉（§8.3）。
- **落点**：§8.1 审计查询（真相表即审计源）+ §8.3 成本计量（2 字符/token 工程估算做预算闸门，精确值以模型网关 Usage 为准）。
- **设计要点**：审计按租户划界——只查 `t-audit` 租户的行，输出与其他场景的状态无关；字符数与估算 token 全部确定，时间列是行写入的真实时刻（每次运行不同，其余逐字对照）。

审计服务全文（新文件，照抄即用）：

```java
// test/test45/memory/MemoryAuditService.java —— 场景三：会话审计与成本计量（零模型调用）
package test.test45.memory;

import java.util.List;

import org.springframework.stereotype.Service;

import test.test45.memory.SimDbChatMemoryRepository.MemoryRow;

/**
 * 审计与成本计量都是"真相表上的查询"——表本身就是审计源（§8.1）与计量源（§8.3）。
 * 服务只做行→视图的映射，不做任何写入：审计与计量的可信度来自"与真相表同源"。
 */
@Service
public class MemoryAuditService {

    /** §8.3 的工程估算口径：混合文本按 2 字符 ≈ 1 token（预算闸门用；精确值以模型网关 Usage 为准） */
    private static final int CHARS_PER_TOKEN = 2;

    private final SimDbChatMemoryRepository repository;

    public MemoryAuditService(SimDbChatMemoryRepository repository) {
        this.repository = repository;
    }

    /** 单条消息的审计行（真相表行 → 审计视图；时间列 = 行写入时刻） */
    public record AuditLine(String conversationId, int seqNo, String msgType, int chars, String createdAtIso) {}

    /** 会话级聚合 = 成本计量口径（§8.3：消息数 / 字符数 / 估算 token） */
    public record ConversationStat(String conversationId, int messages, int chars, int estimatedTokens) {}

    /** 租户级审计报表：逐行流水 + 会话聚合 + 租户成本结论 */
    public record AuditReport(List<AuditLine> lines, List<ConversationStat> stats,
                              int totalChars, int totalTokens) {}

    /** 按租户出审计报表：生产形态 = §8.1 的 SQL 查询（管理端鉴权后调用） */
    public AuditReport audit(String tenantId) {
        List<MemoryRow> rows = repository.rowsOfTenant(tenantId);

        // 逐行流水：msg_type 库里存小写 getValue() 值，展示归一为大写枚举名（§5.1 的两个口径）
        List<AuditLine> lines = rows.stream()
                .map(r -> new AuditLine(r.conversationId(), r.seqNo(), r.msgType().toUpperCase(),
                        r.content().length(), r.createdAt().toString()))
                .toList();

        // 会话级聚合：按会话号分组算字符数，再按 2 字符/token 折算
        List<String> conversationIds = rows.stream().map(MemoryRow::conversationId).distinct().toList();
        List<ConversationStat> stats = conversationIds.stream()
                .map(id -> {
                    List<MemoryRow> conversationRows = rows.stream()
                            .filter(r -> r.conversationId().equals(id))
                            .toList();
                    int chars = conversationRows.stream().mapToInt(r -> r.content().length()).sum();
                    return new ConversationStat(id, conversationRows.size(), chars, chars / CHARS_PER_TOKEN);
                })
                .toList();

        int totalChars = stats.stream().mapToInt(ConversationStat::chars).sum();
        return new AuditReport(lines, stats, totalChars, totalChars / CHARS_PER_TOKEN);
    }
}
```

controller 全文（新文件，照抄即用）：

```java
// test/test45/controller/AuditCostController.java —— 场景三：审计与成本计量（零模型调用）
package test.test45.controller;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import test.test45.memory.MemoryAuditService;
import test.test45.memory.SimDbChatMemoryRepository;
import test.test45.memory.SimDbChatMemoryRepository.MemoryRow;

/**
 * 场景三：金融/医疗合规要按租户拉会话流水；按租户计费的产品要回答"这个租户的记忆花了多少钱"。
 * 两件事共用同一张真相表——审计是逐行流水，计量是会话/租户级聚合（§8.1 + §8.3）。
 */
@RestController
@RequestMapping("/test45/audit")
public class AuditCostController {

    /** 本 demo 专用的演示租户：审计只查这个租户的行，输出与其他场景的状态无关 */
    private static final String TENANT = "t-audit";

    private final ChatMemory chatMemory;
    private final SimDbChatMemoryRepository repository;
    private final MemoryAuditService auditService;

    public AuditCostController(ChatMemory chatMemory,
                               SimDbChatMemoryRepository repository,
                               MemoryAuditService auditService) {
        this.chatMemory = chatMemory;
        this.repository = repository;
        this.auditService = auditService;
    }

    @PostMapping("/demo")
    public String demo() {
        // 自清理：把本租户历史行删掉再种数据——重复跑本 demo 输出稳定（幂等）
        repository.rowsOfTenant(TENANT).stream()
                .map(MemoryRow::conversationId)
                .distinct()
                .forEach(repository::deleteByConversationId);
        seed("audit-1", "我的订单 DEL-2024-7701 到哪了？");
        seed("audit-2", "发票抬头改成星辰贸易有限公司。");

        MemoryAuditService.AuditReport report = auditService.audit(TENANT);

        System.out.println("[场景三] 审计流水（真相表即审计源，§8.1；时间列 = 行写入时刻，每次运行不同）：");
        report.lines().forEach(l -> System.out.println("  会话 " + l.conversationId() + " #" + l.seqNo()
                + " " + l.msgType() + " 字符数=" + l.chars() + " 时间=" + l.createdAtIso()));

        System.out.println("[场景三] 会话级聚合（成本计量口径，§8.3）：");
        report.stats().forEach(s -> System.out.println("  会话 " + s.conversationId() + "：" + s.messages()
                + " 条消息 / " + s.chars() + " 字符 ≈ 估算 " + s.estimatedTokens() + " token（2 字符/token）"));

        System.out.println("[场景三] 租户 " + TENANT + " 记忆携带成本："
                + report.stats().size() + " 个会话 / " + report.lines().size() + " 条消息 / "
                + report.totalChars() + " 字符 ≈ 估算 " + report.totalTokens()
                + " token——闸门用估算、计费用 Usage（§8.3 分工）");

        return "审计 " + report.lines().size() + " 行 / " + report.stats().size() + " 个会话，估算记忆携带 "
                + report.totalTokens() + " token";
    }

    /** 种一个"两轮问答"的会话（消息带租户 metadata——审计与计量的分组键，§4.4） */
    private void seed(String conversationId, String question) {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("tenantId", TENANT);
        meta.put("userId", "u-audit");
        chatMemory.add(conversationId, List.of(
                UserMessage.builder()
                        .text(question)
                        .metadata(meta)
                        .build(),
                AssistantMessage.builder()
                        .content("已记录，将按您的要求跟进。")
                        .properties(new LinkedHashMap<>(meta))
                        .build()));
    }
}
```

✅ **跑一下**：

```bash
curl -s -X POST http://localhost:8081/test45/audit/demo
```

预期响应：

```text
审计 4 行 / 2 个会话，估算记忆携带 32 token
```

控制台预期输出（时间列每次运行不同，其余逐字对照）：

```text
[场景三] 审计流水（真相表即审计源，§8.1；时间列 = 行写入时刻，每次运行不同）：
  会话 audit-1 #0 USER 字符数=23 时间=2026-11-10T14:05:04.783588Z
  会话 audit-1 #1 ASSISTANT 字符数=13 时间=2026-11-10T14:05:04.783625Z
  会话 audit-2 #0 USER 字符数=15 时间=2026-11-10T14:05:04.783683Z
  会话 audit-2 #1 ASSISTANT 字符数=13 时间=2026-11-10T14:05:04.783707Z
[场景三] 会话级聚合（成本计量口径，§8.3）：
  会话 audit-1：2 条消息 / 36 字符 ≈ 估算 18 token（2 字符/token）
  会话 audit-2：2 条消息 / 28 字符 ≈ 估算 14 token（2 字符/token）
[场景三] 租户 t-audit 记忆携带成本：2 个会话 / 4 条消息 / 64 字符 ≈ 估算 32 token——闸门用估算、计费用 Usage（§8.3 分工）
```

数字怎么读：审计行 = 真相表行原样投影（会话号/序号/类型/字符数/时间——`msgType` 展示为大写枚举名，库里存的是小写 `getValue()` 值，§5.1 的两个口径）；聚合行 = §8.3 的"记忆携带成本"——64 字符按 2 字符/token 折算 32 token。估算没有计入消息数之外的框架开销，生产上按 §8.3 口径与 Usage 的偏差率定期回算。

**场景四：TTL 归档——逻辑出窗、物理留存，与 GDPR 物理删形成对照**

- **业务现场**：医疗随访/CRM——会话 30 天不活跃就不该再进窗口，但合规要求记录仍在库里可回溯。
- **痛点**：硬删丢审计证据，不删窗口越涨越大；"归档"必须和"删除"是两条独立通道。
- **落点**：§7.2——archived 标记置位后，`findConversationIds`/`findByConversationId` 过滤归档行（逻辑出窗），行仍在表里（物理留存）；生产形态是 @Scheduled 定时 UPDATE。
- **设计要点**：用"回拨 40 天"的模拟时钟制造"长期未活跃"——免搭定时任务、免等时间流逝，输出完全确定；归档后三证据一次看全（会话清单消失 / 读回为空 / 行数仍在）。

归档服务全文（新文件，照抄即用）：

```java
// test/test45/memory/MemoryArchiveService.java —— 场景四：TTL 归档（零模型调用）
package test.test45.memory;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import org.springframework.stereotype.Service;

import test.test45.memory.SimDbChatMemoryRepository.MemoryRow;

/**
 * TTL 归档服务（§7.2）：生产形态是 @Scheduled 定时任务跑一条 UPDATE，
 * demo 形态是 curl 触发的同步扫描——判定逻辑（最后活跃超过 TTL 即置位 archived）完全一致。
 * 归档的语义是"逻辑出窗、物理留存"：窗口读不到（findConversationIds/findByConversationId 过滤），
 * 行还在表里（审计可回溯）——与 GDPR 的物理删除是两条独立通道。
 */
@Service
public class MemoryArchiveService {

    private final SimDbChatMemoryRepository repository;

    public MemoryArchiveService(SimDbChatMemoryRepository repository) {
        this.repository = repository;
    }

    /** 单会话归档判定结果：idleDays = 距最后活跃的天数，archived = 本次是否置位 */
    public record ArchiveEntry(String conversationId, long idleDays, boolean archived) {}

    /** 归档批次报告：逐会话判定 + 置位行数 */
    public record ArchiveReport(List<ArchiveEntry> entries, int archivedRows) {}

    /** 扫描指定租户的全部未归档会话：最后活跃超过 ttl 的置位 archived，返回逐会话判定 */
    public ArchiveReport archiveIdle(String tenantId, Duration ttl) {
        // 只扫未归档会话：已归档的不重复置位（等价 §7.2 SQL 里的 archived = FALSE 条件）
        List<String> conversationIds = repository.rowsOfTenant(tenantId).stream()
                .map(MemoryRow::conversationId)
                .distinct()
                .toList();

        List<ArchiveEntry> entries = new ArrayList<>();
        int archivedRows = 0;
        for (String conversationId : conversationIds) {
            // 闲置天数 = now - 最后活跃时刻；行被删光的会话兜底为 0（活跃中）
            long idleDays = repository.lastActiveOf(conversationId)
                    .map(last -> Duration.between(last, Instant.now()).toDays())
                    .orElse(0L);
            boolean archived = idleDays >= ttl.toDays();
            if (archived) {
                archivedRows += repository.markArchived(conversationId);
            }
            entries.add(new ArchiveEntry(conversationId, idleDays, archived));
        }
        return new ArchiveReport(entries, archivedRows);
    }
}
```

controller 全文（新文件，照抄即用）：

```java
// test/test45/controller/ArchiveController.java —— 场景四：TTL 归档（零模型调用）
package test.test45.controller;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import test.test45.memory.MemoryArchiveService;
import test.test45.memory.SimDbChatMemoryRepository;
import test.test45.memory.SimDbChatMemoryRepository.MemoryRow;

/**
 * 场景四：医疗随访/CRM——会话 30 天不活跃就不该再进窗口，但合规要求记录仍在库里可回溯。
 * 归档 = archived 标记置位（逻辑出窗、物理留存），与 GDPR 物理删形成对照（§7.2 vs §8.2）。
 */
@RestController
@RequestMapping("/test45/archive")
public class ArchiveController {

    /** 本 demo 专用的演示租户：归档只扫这个租户的会话，输出与其他场景的状态无关 */
    private static final String TENANT = "t-arch";

    private final ChatMemory chatMemory;
    private final SimDbChatMemoryRepository repository;
    private final MemoryArchiveService archiveService;

    public ArchiveController(ChatMemory chatMemory,
                             SimDbChatMemoryRepository repository,
                             MemoryArchiveService archiveService) {
        this.chatMemory = chatMemory;
        this.repository = repository;
        this.archiveService = archiveService;
    }

    @PostMapping("/demo")
    public String demo() {
        // 自清理：删掉本租户旧会话再种数据——重复跑本 demo 输出稳定（幂等）
        repository.rowsOfTenant(TENANT).stream()
                .map(MemoryRow::conversationId)
                .distinct()
                .forEach(repository::deleteByConversationId);
        seed("archive-cold");
        seed("archive-hot");
        // 模拟时钟：把 archive-cold 的写入时刻回拨 40 天，制造"长期未活跃"（生产里时间自然流逝）
        repository.backdateConversation("archive-cold", Duration.ofDays(40));

        System.out.println("[场景四] 归档前：archive-cold 最后活跃 = 40 天前（模拟回拨）；archive-hot 最后活跃 = 0 天前");

        MemoryArchiveService.ArchiveReport report = archiveService.archiveIdle(TENANT, Duration.ofDays(30));
        System.out.println("[场景四] 归档任务执行（TTL = 30 天，生产 = §7.2 的 @Scheduled 定时 UPDATE）：");
        report.entries().forEach(e -> System.out.println("  会话 " + e.conversationId() + "："
                + e.idleDays() + " 天未活跃 " + (e.archived()
                        ? "> 30 天 → 置位 archived（逻辑出窗、物理留存）"
                        : "≤ 30 天 → 不动")));

        // 归档的三个证据：会话清单消失（逻辑出窗）/ 读回为空 / 行数仍在（物理留存）
        System.out.println("[场景四] 归档后三证据：findConversationIds 含 archive-cold = "
                + repository.findConversationIds().contains("archive-cold")
                + "；读回消息数 = " + chatMemory.get("archive-cold").size()
                + "；库内残留行数 = " + repository.rowCountOfConversation("archive-cold")
                + "（archived=true，未删除）");

        return "归档会话 " + report.entries().stream()
                .filter(MemoryArchiveService.ArchiveEntry::archived).count()
                + " 个；archive-cold 已出窗但 " + repository.rowCountOfConversation("archive-cold") + " 行仍在库";
    }

    /** 种一个"两轮问答"的会话（消息带租户 metadata——归档按租户扫描的分组键，§4.4） */
    private void seed(String conversationId) {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("tenantId", TENANT);
        meta.put("userId", "u-arch");
        chatMemory.add(conversationId, List.of(
                UserMessage.builder()
                        .text("上周聊到的随访计划继续。")
                        .metadata(meta)
                        .build(),
                AssistantMessage.builder()
                        .content("好的，随访计划已继续。")
                        .properties(new LinkedHashMap<>(meta))
                        .build()));
    }
}
```

✅ **跑一下**：

```bash
curl -s -X POST http://localhost:8081/test45/archive/demo
```

预期响应：

```text
归档会话 1 个；archive-cold 已出窗但 2 行仍在库
```

控制台预期输出（逐字对照）：

```text
[场景四] 归档前：archive-cold 最后活跃 = 40 天前（模拟回拨）；archive-hot 最后活跃 = 0 天前
[场景四] 归档任务执行（TTL = 30 天，生产 = §7.2 的 @Scheduled 定时 UPDATE）：
  会话 archive-cold：40 天未活跃 > 30 天 → 置位 archived（逻辑出窗、物理留存）
  会话 archive-hot：0 天未活跃 ≤ 30 天 → 不动
[场景四] 归档后三证据：findConversationIds 含 archive-cold = false；读回消息数 = 0；库内残留行数 = 2（archived=true，未删除）
```

三证据分别对应归档的三条语义：会话清单不再列出（逻辑出窗）、窗口读回为空（不再参与记忆）、2 行仍在库（物理留存、审计可回溯）。对照场景二：GDPR 删完后行数归零，归档后行数不变——**两条治理通道在这张表上的可见差别就是 archived 标记**。

❓ **一问自查**：

1. 场景一的 round-trip 为什么要经过 JSON 字符串，直接把 `Message` 对象存进 List 再读回不是更快？（那样没有跨进程边界，验证不到序列化链——§3.1 的炸点恰在读回侧，绕过它就测不到；真实仓库每次读写都过 JSON。）
2. 场景二如果把删除顺序反过来（先删真相层再清热层），生产上会出什么问题？（热层残影在 TTL 内被读回甚至回写真相层——§8.2 要点① 的脏读窗口；demo 无热层所以看不到，生产必踩。）
3. 场景三的"2 字符/token"估算能拿去计费吗？（不能——估算只做预算闸门；计费用模型网关返回的 `Usage.getPromptTokens()`，两者偏差率定期回算、±20% 内闸门可信，§8.3 的分工。）
4. 场景四归档后的会话用户突然回来接着聊，会怎样？（`add` → `saveAll` 全量快照按非归档行先删后插，会话以新窗口"复活"；归档行不动，审计不断档——复活语义是自研仓库要显式决定的行为。）


## 11. 适用场景与不适用场景

### 适用场景

- 多实例/会重启的生产 Agent：记忆必须活过进程生命周期；
- 有审计留存、GDPR/个保法删除权义务的合规场景；
- 需要按租户计量记忆占用、按用户归档会话的 SaaS 平台；
- 在线链路延迟敏感、需要热窗口加速的两级存储需求；
- 想在 2.0.0 上自研持久化、并保持"换存储不换调用方"的团队。

### 不适用场景

- 单实例纯 demo/原型：`InMemoryChatMemoryRepository` 足够，别为 demo 引入两级存储的复杂度；
- 学习记忆机制本体（Advisor 如何注入历史、CONVERSATION_ID 如何传递）——[教程 05-SpringAI核心机制/04-Agent状态管理]；
- 长期记忆/语义检索/记忆演化等"更聪明的记忆"——[教程 15-架构师进阶/13-高级记忆架构]，本篇的滚动摘要只是其工程入口；
- 想改用官方仓库模块的团队——JDBC 模块已实证可用（§4.5 有完整生产态形态），Redis/Neo4j 等 jar 未实证仍需先拉包 javap；本篇自研范式仍适用于需要多租户列、归档过滤与工具消息留痕的场景——这三样官方 JDBC 模块都不含（§4.5 对照表）。


## 12. 总结

本篇把"会话记忆"从 demo 级内存 Map 升级为工业级存储体系，五件事值得带走：

1. **实现缝只有一条**：`ChatMemoryRepository` 四个阻塞方法（javap 实证签名），自动配置 `@ConditionalOnMissingBean` 让位，自研仓库 + `MessageWindowChatMemory` + `MessageChatMemoryAdvisor` 三件套即完成替换，调用方零改动；
2. **round-trip 是铁律**：`Message` 直接序列化读回必炸（`private final` 无 Creator），唯一安全范式是 Map 中间格式 + 按 `MessageType` builder 重建（注意 `AssistantMessage` 的 `properties()` 差异），上线前跑独立 round-trip 验证并打印真实类型；
3. **两级各司其职**：PG 全量真相（快照写穿透、可审计、可删除），Redis 热窗口（TTL 过期即回源、可随时丢弃重建）；阻塞仓库与 WebFlux 的边界靠 Advisor 自带 Scheduler 与 `boundedElastic` 桥接；
4. **治理前置设计**：表结构预埋租户/用户/归档列，写入时校验租户、归档走逻辑标记、删除权先热层后真相层；
5. **成本可计量**：回复成本 + 记忆携带成本 = 单轮真实成本，`maxMessages` 与压缩阈值是调节阀，调优看数据不看感觉。

下一步建议：带着本篇的全量真相表读 [教程 15-架构师进阶/13-高级记忆架构]，把滚动摘要升级为带语义检索的长期记忆层——那才是记忆架构的完全体。


## 13. 合上书自测

1. `Message` 直接 JSON 序列化，为什么"第一次请求不炸、第二次才炸"？炸出什么形态？（§3.1——读回只在有历史时发生；`LinkedHashMap` 劣化或 `no property-based Creator`）
2. `UserMessage`/`SystemMessage` 与 `AssistantMessage` 的 builder 元数据方法名分别是什么？（§3.2——前者 `metadata(Map)`，后者 `properties(Map)`）
3. `ChatMemoryRepository` 有哪四个方法？为什么说它是"自研落库的唯一实现缝"？（§2.4/§2.5——四方法全阻塞签名；自动配置 `@ConditionalOnMissingBean` 让位，自研 Bean 一注册即替换）
4. `saveAll` 为什么必须是"全量快照（或等价 diff）"而不能增量 append？（§2.6/§9——窗口淘汰后入参里已没有出窗消息，append 会残留、读回≠窗口视图）
5. GDPR 删除为什么先清热层再删真相层？Redis 的 TTL 过期为什么不算删除？（§8.2——反序会出"热层残影回写"脏读窗口；TTL 过期只是回源信号，数据还在真相层）
6. 三种记忆 Advisor 形态分别把记忆注入哪里？为什么"同一条 Client 链上只放一种记忆注入 Advisor"？（§2.7——Message 消息列表 / VectorStore system prompt / Prompt 渲染 system 文本；双挂会双重注入，Message 的去重看不见 system 文本）
7. 默认 order 下记忆 Advisor 相对工具循环在什么位置、记忆库里最终存了什么？把记忆 Advisor 移进循环要改什么、框架自动做什么、手工 new ToolCallingAdvisor 时必须补哪个调用？为什么"循环内记忆 + 官方 JDBC 仓储"是危险组合？（§2.7.6——外层 HIGHEST_PRECEDENCE+200，只存最终 user/assistant 两条；order 改为大于 +300（如 +400，2.0.0 写 `Ordered.HIGHEST_PRECEDENCE`，`BaseAdvisor.HIGHEST_PRECEDENCE` 是 2.0.1+ 常量）；自动探测链内 MemoryAdvisor 并关循环内部历史；`.disableInternalConversationHistory()`；JDBC 仓储对工具消息静默过滤，轨迹无声丢失）
