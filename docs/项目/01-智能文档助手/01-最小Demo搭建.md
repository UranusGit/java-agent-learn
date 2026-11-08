# 项目 01：智能文档助手 — 01-最小 Demo：端到端 RAG 管线

> **定位**：迭代零——用 5 个步骤把一条端到端 RAG 管线跑通：Markdown 上传 → 文本分块 → 向量化入库 → 向量检索 → LLM 结构化回答 + SSE 流式。本篇刻意**不引入任何数据库与中间件**（元数据放进程内 Map、向量放官方内存实现、文件落本地目录），只验证"管线成立"。**本篇是全项目「学习态」的锚点：一个包 `demo.demo01`、单应用、端口 8081、单 profile `demo01`**（与 [00-需求分析与架构设计 §3.2] 一致）。
>
> **本篇组织 = 步骤流**：5 个步骤，每步一小段代码 + `✅ 立即验证`（完整 curl + 预期输出原文 + 一行失败排查）。**抄完一步、跑一步、看到效果，再进下一步**。所有类只在被使用的步骤出现，后续步骤对已有类做增量演化（整类替换，显式标注"本步新增"）。
>
> 「遇到阻塞？→ [教程 00-Agent基础与核心/05-RAG检索增强生成 检索增强生成]、[教程 00-Agent基础与核心/06-向量数据库选型]、[教程 05-SpringAI核心机制/06-结构化输出]；API 真实性以 [教程 23-SpringAI2-API基准] 为准」


## 1. 为什么最小 Demo 是"内存管线"而不是直接上数据库

### 1.1 四问（首迭代豁免）

| 问 | 答 |
|----|----|
| **新增了什么需求** | 一个最小可运行的 RAG 文档问答：上传 Markdown → 分块 → 向量化 → 向量检索 → 结构化回答（含来源）→ SSE 流式 |
| **影响了哪些模块** | 全新代码库（这是地基，无历史包袱） |
| **架构如何演进** | 单体单模块：`DocumentController → DocumentService → EtlService → VectorStore`；`QaController → QaService →（检索 + ChatClient）` |
| **上一版痛点是什么** | **首迭代豁免**——驱动力是"RAG 管线是否成立"尚未验证；只支持 Markdown、同步阻塞、固定分块、纯向量这四个短板是**将要暴露的**（§5） |

### 1.2 演进策略：先跑通管线、后换真实组件（落地 [00 篇 ADR-002/003] 的学习态形态）

1. **管线先于存储**：检索质量、分块策略、Prompt 组装这些"RAG 本身的问题"，在内存实现上就能暴露；数据库只会引入额外变量（连接、维度、索引），不解决任何管线问题
2. **换组件 ≠ 改业务**：向量存储收敛在 Spring AI 的 `VectorStore` 接口后面——学习态装配 `SimpleVectorStore`（官方内存实现），生产态换 PgVector starter 自动装配，`QaService`/`EtlService` 一行不改。这本身就是该抽象的架构价值
3. **同步 ETL 是 v0 的刻意简化**：上传请求内完成全部分块向量化再返回（状态直达 READY）；代价是大文件请求超时、吞吐上不去——02 篇迭代一以异步任务队列治理，痛点见 §5

**最小 Demo 五步叠加路线**（每步只叠加一项能力，全部在 8081 单进程内）：

| 步骤 | 本步落地 | 验证 |
|------|---------|------|
| 步骤 1 骨架 | 两段式配置 + 启动类 | 探针 curl 验证 profile 生效 |
| 步骤 2 对话闭环 | ChatClient Bean + 直答 | 同步问答 curl（拒答约束可见） |
| 步骤 3 流式 | SSE 事件协议 | curl -N 打字机效果 |
| 步骤 4 上传 | 内存元数据 + 状态机 | 上传/状态查询 curl |
| 步骤 5 RAG 闭环 | 内存向量库 + ETL | 端到端问答命中文档 |

> **本篇的三条铁律**（与 [00-需求分析与架构设计 §10] 一致）：
>
> ① **三问先行**：每个类首次出现前回答——它是干什么的、为什么此刻需要、为什么这么写。
>
> ② **验证只用接口**：curl 打 HTTP 端点 / grep 应用日志 / 查 `/actuator/metrics`；不建 `src/test/`，不写单元测试。
>
> ③ **零手写 JSON**：请求/响应/事件一律 record + Jackson 序列化；curl 命令里的 JSON 字面量是测试输入，不受此限。


## 2. 动手前：工程基线确认（2 分钟）

你已有单工程仓库（pom 由 spring-boot-starter-parent 4.1.0 管理）。确认 `pom.xml` 的依赖只有四件——**PgVector / PostgreSQL / JPA 本篇全程不出现**（学习态口径，见 [00-需求分析与架构设计 §4.3]）：

```xml
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-webflux</artifactId>
</dependency>
<dependency>
    <groupId>org.springframework.ai</groupId>
    <artifactId>spring-ai-starter-model-openai</artifactId>
</dependency>
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-actuator</artifactId>
</dependency>
<dependency>
    <groupId>org.projectlombok</groupId>
    <artifactId>lombok</artifactId>
    <optional>true</optional>
</dependency>
```

以及 `dependencyManagement` 里的 `spring-ai-bom` 2.0.0（没有就补上）。本篇结束时你会建成的结构总览（**代码按步骤逐步出现，不要提前抄**）：

```
demo.demo01
├── ApplicationDemo01.java        # 步骤 1：启动类，放包根让组件扫描覆盖全部子包
├── controller/                   # 对外 REST/SSE 端点（/demo01/**）：最薄壳，只做参数转换
│   ├── QaController.java           # 步骤 2：同步问答；步骤 3：加 SSE 流式端点
│   └── DocumentController.java     # 步骤 4：上传 + 状态查询
├── service/                      # 业务实现：单实现直接写类，不建 interface+impl
│   ├── QaService.java              # 步骤 2：直答；步骤 5：接入检索升级 RAG
│   ├── DocumentService.java        # 步骤 4：内存元数据表 + 状态机；步骤 5：接 ETL
│   └── EtlService.java             # 步骤 5：分块 → 向量化入库
├── model/                        # 请求/响应/事件 record（随用随建）
│   ├── QaRequest.java / QaResponse.java   # 步骤 2
│   ├── AgentEvent.java             # 步骤 3：SSE 事件协议
│   ├── DocumentStatus.java         # 步骤 4：文档状态机（枚举）
│   └── DocumentMeta.java           # 步骤 4：文档元数据（步骤 5 增量加 3 字段）
└── config/                       # 装配/配置类：只在被用到的那步出现
    ├── ChatClientConfig.java       # 步骤 2：ChatClient Bean（含系统提示词）
    └── VectorStoreConfig.java      # 步骤 5：内存向量库 Bean
src/main/resources/
├── application.yaml              # 引导层：仅 .env 导入 + profile 激活
└── application-demo01.yaml       # 业务层：端口 8081 + Spring AI 配置（步骤 5 加 embedding 段）
```


## 3. 步骤流（抄一步、跑一步）

### 步骤 1：应用骨架跑起来

**为什么**：`application.yaml` 只放全局骨架（`.env` 导入 + profile 激活），业务配置放 `application-demo01.yaml`——**profile 名必须与配置文件名逐字一致**，否则配置整份不生效（单工程多环境最常见翻车点）。启动类放包根 `demo.demo01`，`@SpringBootApplication` 的组件扫描才能覆盖全部子包（放错层级 = 兄弟包 Bean 全失踪）。配置里此刻只有 chat 段没有 embedding 段——**还没有消费者**（Embedding 到步骤 5 才用，铁律五对配置同样生效）。

`src/main/resources/application.yaml`（全局骨架）：

```yaml
spring:
  config:
    import: optional:file:.env[.properties]   # .env 键值注入环境变量占位符，密钥不落仓库
  profiles:
    active: demo01                            # 单 profile：与文件名 application-demo01.yaml 逐字一致
```

`src/main/resources/application-demo01.yaml`（业务配置，新建）：

```yaml
spring:
  application:
    name: demo01
  ai:
    openai:
      api-key: ${OPENAI_API_KEY}                     # 环境变量占位，禁止明文
      base-url: ${OPENAI_BASE_URL:https://api.openai.com/v1}   # 兜底带 /v1：SDK 硬编码相对段 chat/completions，版本前缀全由 base-url 承载
      chat:
        model: gpt-4o          # Spring AI 2.0.0：无 options 中缀，参数直挂
        temperature: 0.3       # 事实性问答用低温度，回答更贴检索内容
server:
  port: 8081
```

`demo/demo01/ApplicationDemo01.java`：

```java
package demo.demo01;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class ApplicationDemo01 {
    static void main(String[] args) {
        SpringApplication.run(ApplicationDemo01.class, args);
    }
}
```

**✅ 立即验证**：

```bash
export OPENAI_API_KEY=sk-xxx
mvn spring-boot:run
```

预期启动日志出现（端口是 8081 而非默认 8080，说明 profile 生效）：

```
Started ApplicationDemo01 in 2.3 seconds
Netty started on port 8081
```

```bash
curl http://localhost:8081/actuator/health
# 预期输出：
# {"status":"UP","groups":["liveness","readiness"]}
```

失败排查：端口还是 8080 → profile 没生效，检查 `active: demo01` 与文件名 `application-demo01.yaml` 是否逐字一致；health 404 → pom 缺 actuator starter。


### 步骤 2：对话闭环（ChatClient Bean + 无检索直答 + 同步端点）

**为什么**：先让"HTTP 请求 → LLM → 结构化响应"最小闭环转起来，此时还没有向量库。三个类各司其职：

- `ChatClientConfig`（**①干什么的**：把 Spring AI 自动装配的 `ChatClient.Builder` 加工成携带系统提示词的 `ChatClient` Bean；**②为什么此刻**：下一步 `QaService` 要注入它；**③为什么这么写**：拒答约束写进 `defaultSystem` 全局生效，而不是散在每个请求里——本步没有文档可检索，问任何问题都应触发拒答，这正好成为提示词的第一次可验证行为）。
- `QaRequest`/`QaResponse` record：请求/响应线格式。**响应此刻就带 `sources`/`confident`**——`entity()` 让 LLM 按这个结构返回，无文档时 `sources` 空数组、`confident=false` 是可验证的语义；步骤 5 会用真实检索结果覆盖 `sources`。注意 `QaRequest` 只有 `question` 一个字段——`topK`/`similarityThreshold` 是检索参数，步骤 5 检索出现时才加（铁律五）。
- `QaService`：`entity(QaResponse.class)` 结构化输出是**阻塞调用**，WebFlux 铁律禁止在 Netty EventLoop 上阻塞，所以包 `Mono.fromCallable + subscribeOn(boundedElastic)`——Controller 拿到的始终是响应式类型。

`demo/demo01/config/ChatClientConfig.java`：

```java
package demo.demo01.config;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * ChatClient 装配：Builder 由 spring-ai-starter-model-openai 自动提供，这里只加全局系统提示词。
 * // Spring AI 2.0.0
 */
@Configuration
public class ChatClientConfig {

    @Bean
    public ChatClient chatClient(ChatClient.Builder builder) {
        return builder
                .defaultSystem("""
                        你是企业文档问答助手。请严格基于提供的参考文档回答用户问题。

                        规则：
                        1. 只使用参考文档中的信息回答，不要编造。
                        2. 如果参考文档中没有相关信息，请明确回答"根据现有文档，我无法回答这个问题"。
                        3. 回答时请标注信息来源（文档标题 + 相关段落）。
                        4. 保持简洁、专业、准确。
                        """)
                .build();
    }
}
```

`demo/demo01/model/QaRequest.java`：

```java
package demo.demo01.model;

/** 问答请求（迭代零最小形态：只有问题本体；topK/similarityThreshold 在步骤 5 接入检索时新增）。 */
public record QaRequest(String question) {}
```

`demo/demo01/model/QaResponse.java`：

```java
package demo.demo01.model;

import java.util.List;

/**
 * 结构化问答响应：entity() 让 LLM 按此结构返回 JSON 并反序列化成对象。
 * sources 在步骤 5 起由真实检索结果覆盖（LLM 生成的来源不可信）。
 */
public record QaResponse(
        String answer,                  // 回答正文
        List<SourceReference> sources,  // 引用来源列表
        boolean confident               // 是否有足够信心回答
) {
    /** 来源引用（不设相似度分数字段：学习态内存向量库不回传分数，生产态 PgVector 才有）。 */
    public record SourceReference(
            String documentTitle,   // 文档标题
            String relevantText     // 被引用的具体段落
    ) {}
}
```

`demo/demo01/service/QaService.java`（单实现直接写类，不建接口）：

```java
package demo.demo01.service;

import demo.demo01.model.QaRequest;
import demo.demo01.model.QaResponse;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/** 问答业务：v0 无检索直答（步骤 5 整类替换为 RAG 版）。 */
@Service
public class QaService {

    private final ChatClient chatClient;

    public QaService(ChatClient chatClient) {
        this.chatClient = chatClient;
    }

    /** entity() 是阻塞调用，收敛到 boundedElastic，不占 Netty EventLoop。 */
    public Mono<QaResponse> answer(QaRequest request) {
        return Mono.fromCallable(() -> chatClient.prompt()
                        .user(request.question())
                        .call()
                        .entity(QaResponse.class))
                .subscribeOn(Schedulers.boundedElastic());
    }
}
```

`demo/demo01/controller/QaController.java`（薄壳：只做参数接收与转发）：

```java
package demo.demo01.controller;

import demo.demo01.model.QaRequest;
import demo.demo01.model.QaResponse;
import demo.demo01.service.QaService;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

@RestController
@RequestMapping("/demo01/qa")
public class QaController {

    private final QaService qaService;

    public QaController(QaService qaService) {
        this.qaService = qaService;
    }

    @PostMapping
    public Mono<QaResponse> ask(@RequestBody QaRequest request) {
        return qaService.answer(request);
    }
}
```

**✅ 立即验证**：

```bash
curl -s -X POST http://localhost:8081/demo01/qa \
  -H "Content-Type: application/json" \
  -d '{"question":"年假超过多少天需要总监审批？"}'
# 预期输出（无文档可依 → 系统提示词约束生效，sources 空、confident=false；措辞因模型而异）：
# {"answer":"根据现有文档，我无法回答这个问题。","sources":[],"confident":false}
```

失败排查：500 且日志有 401 → `OPENAI_API_KEY` 未 export；返回整段文本而非 JSON → `call()` 后漏了 `.entity(QaResponse.class)`。


### 步骤 3：SSE 流式问答（打字机效果）

**为什么**：LLM 整段生成要 3-5 秒，流式让用户看到逐字输出，感知速度大幅提升。`AgentEvent` 是返回给前端的事件协议（sealed interface = 编译期穷尽所有事件形态，新增事件类型时 switch 漏分支直接编译报错）；`QaService` 新增 `answerStream`（`stream().content()` 天然非阻塞，逐 token 推送）；`QaController` 新增 `text/event-stream` 端点。两个已有类都是**整类替换**（本步新增了 import、方法、字段）。

> **编译坑（已实证）**：`stream().content()` 返回 `Flux<String>`，`.map(AgentEvent.TokenDelta::new)` 后要接 `concatWithValues(new AgentEvent.Done())`——`concatWithValues` 的参数是 `AgentEvent`，若写 `.map(TokenDelta::new)` 编译器推断出的仍是 `Flux<TokenDelta>`，会因类型不匹配编译失败。必须写显式类型见证 `.<AgentEvent>map(...)`。

`demo/demo01/model/AgentEvent.java`：

```java
package demo.demo01.model;

/** SSE 事件协议（迭代零最小形态：增量 token / 结束标记）。 */
public sealed interface AgentEvent {

    record TokenDelta(String delta) implements AgentEvent {}

    record Done() implements AgentEvent {}
}
```

`demo/demo01/service/QaService.java` **整类替换为**（新增 `answerStream`；`answer` 与步骤 2 一致）：

```java
package demo.demo01.service;

import demo.demo01.model.AgentEvent;
import demo.demo01.model.QaRequest;
import demo.demo01.model.QaResponse;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/** 问答业务：v0 无检索直答（步骤 5 整类替换为 RAG 版）。 */
@Service
public class QaService {

    private final ChatClient chatClient;

    public QaService(ChatClient chatClient) {
        this.chatClient = chatClient;
    }

    /** entity() 是阻塞调用，收敛到 boundedElastic，不占 Netty EventLoop。 */
    public Mono<QaResponse> answer(QaRequest request) {
        return Mono.fromCallable(() -> chatClient.prompt()
                        .user(request.question())
                        .call()
                        .entity(QaResponse.class))
                .subscribeOn(Schedulers.boundedElastic());
    }

    /** SSE 流式：stream() 天然非阻塞；.<AgentEvent> 显式类型见证（见上方编译坑）。 */
    public Flux<AgentEvent> answerStream(QaRequest request) {
        return chatClient.prompt()
                .user(request.question())
                .stream()
                .content()
                .<AgentEvent>map(AgentEvent.TokenDelta::new)
                .concatWithValues(new AgentEvent.Done());
    }
}
```

`demo/demo01/controller/QaController.java` **整类替换为**（新增 SSE 端点；`ask` 与步骤 2 一致）：

```java
package demo.demo01.controller;

import demo.demo01.model.AgentEvent;
import demo.demo01.model.QaRequest;
import demo.demo01.model.QaResponse;
import demo.demo01.service.QaService;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

@RestController
@RequestMapping("/demo01/qa")
public class QaController {

    private final QaService qaService;

    public QaController(QaService qaService) {
        this.qaService = qaService;
    }

    @PostMapping
    public Mono<QaResponse> ask(@RequestBody QaRequest request) {
        return qaService.answer(request);
    }

    @PostMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<AgentEvent>> askStream(@RequestBody QaRequest request) {
        return qaService.answerStream(request)
                .map(ev -> ServerSentEvent.<AgentEvent>builder(ev).build());
    }
}
```

一条问题的完整流式旅程（多角色交互）：

```mermaid
sequenceDiagram
    participant U as 浏览器
    participant C as QaController
    participant S as QaService
    participant L as LLM

    U->>C: POST /demo01/qa/stream (question)
    C->>S: answerStream(request)
    S->>L: stream()（流式调用）
    loop 逐 token 推送
        L-->>S: token chunk
        S-->>C: AgentEvent.TokenDelta
        C-->>U: SSE data:{"delta":"..."}
    end
    L-->>S: 流结束
    S-->>C: AgentEvent.Done
    C-->>U: SSE data:{} + 连接关闭
```

**✅ 立即验证**：

```bash
curl -N -X POST http://localhost:8081/demo01/qa/stream \
  -H "Content-Type: application/json" \
  -d '{"question":"用一句话介绍你自己"}'
# 预期输出（SSE 流，逐块到达而非一次性整段；delta 内容因模型而异）：
# data:{"delta":"抱歉"}
# data:{"delta":"，当前没有"}
# data:{"delta":"参考文档"}
# data:{}
```

最后的 `data:{}` 是 `Done()` 事件（record 无字段 → 空对象），前端靠它知道流结束了。

失败排查：一次性整段到达 → 链上被聚合（误用 `call().content()` 或在某处 block）；编译报 `map` 类型不匹配 → 漏了 `.<AgentEvent>` 类型见证。


### 步骤 4：文档上传与内存登记（状态停在上传态）

**为什么**：RAG 的输入侧先立起来——接收 Markdown 上传、登记元数据、留档原始文件。学习态三件存储全部进程内/本地：元数据放 `ConcurrentHashMap`（生产态 = PostgreSQL documents 表）、原始文件落 `data/uploads/` 本地目录（生产态 = MinIO，见 [00-需求分析与架构设计 §3.2]）。三个新类型：

- `DocumentStatus`（**①**文档生命周期四态枚举；**②**此刻就需要——上传后必须有可查询的状态；**③**状态机让"处理到哪了"变成接口可观察的出口，这是迭代一异步化的地基）。
- `DocumentMeta`（**①**文档元数据 record 值对象；**②**内存表的行类型；**③**record 不可变 → 状态迁移 = 生成新实例替换旧值，杜绝"半更新"状态。本步只建 6 个字段，`chunkCount`/`errorMessage`/`processedAt` 等 ETL 需要回填的字段步骤 5 才加——字段也遵守零提前）。
- `DocumentService`（**①**文档生命周期管理；**②**上传端点的业务落点；**③**`DataBufferUtils.join` 把响应式文件流收拢成字符串，`publishOn(boundedElastic)` 让存盘这类阻塞 IO 离开 EventLoop）。**本步故意不接 ETL**——上传后状态停在 `UPLOADING`，这就是步骤 5 要解决的真实缺口。

`demo/demo01/model/DocumentStatus.java`：

```java
package demo.demo01.model;

/** 文档生命周期四态（迭代零同步 ETL：UPLOADING 为登记态，READY/FAILED 由步骤 5 推进）。 */
public enum DocumentStatus {
    UPLOADING,   // 已接收、已登记，等待处理
    PROCESSING,  // 正在解析 + 向量化（迭代一异步化后成为可观测的中间态）
    READY,       // 处理完成，可被检索提问
    FAILED       // 处理失败（步骤 5 起记录 errorMessage）
}
```

状态机的完整迁移关系（PROCESSING 与 FAILED 的入边在步骤 5 生效）：

```mermaid
stateDiagram-v2
    [*] --> UPLOADING: 用户上传文件
    UPLOADING --> PROCESSING: 开始 ETL（步骤 5）
    PROCESSING --> READY: 分块 + 向量化成功
    PROCESSING --> FAILED: 分块/Embedding 失败
    READY --> [*]: 提问可命中
    FAILED --> [*]: 查状态端点看 errorMessage
```

`demo/demo01/model/DocumentMeta.java`：

```java
package demo.demo01.model;

import java.time.Instant;
import java.util.UUID;

/**
 * 文档元数据（record 值对象：状态迁移 = 生成新实例）。
 * 生产态映射为 documents 表（见 02 篇生产态升级）；filePath 留档供排查，异步 ETL 时会被重读。
 */
public record DocumentMeta(
        UUID id,
        String title,
        String format,          // MARKDOWN / PDF / WORD / UNKNOWN
        String filePath,        // 原始文件留档路径（data/uploads/）
        DocumentStatus status,
        Instant uploadedAt
) {}
```

`demo/demo01/service/DocumentService.java`：

```java
package demo.demo01.service;

import demo.demo01.model.DocumentMeta;
import demo.demo01.model.DocumentStatus;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.codec.multipart.FilePart;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** 文档生命周期（学习态：元数据在进程内 Map，重启即失——学习态已知边界）。 */
@Service
public class DocumentService {

    private final Map<UUID, DocumentMeta> documents = new ConcurrentHashMap<>();

    public Mono<DocumentMeta> upload(FilePart filePart) {
        return DataBufferUtils.join(filePart.content())
                .map(buffer -> {
                    byte[] bytes = new byte[buffer.readableByteCount()];
                    buffer.read(bytes, 0, bytes.length);
                    DataBufferUtils.release(buffer);
                    return new String(bytes, StandardCharsets.UTF_8);
                })
                .publishOn(Schedulers.boundedElastic())   // 存盘是阻塞 IO，离开 EventLoop
                .map(content -> register(filePart.filename(), content));
    }

    public DocumentMeta getById(UUID id) {
        DocumentMeta doc = documents.get(id);
        if (doc == null) {
            throw new IllegalArgumentException("文档不存在: " + id);
        }
        return doc;
    }

    /** 登记留档（本步不接 ETL：状态停在上传态，步骤 5 推进到 READY/FAILED）。 */
    private DocumentMeta register(String filename, String content) {
        DocumentMeta doc = new DocumentMeta(UUID.randomUUID(), filename,
                detectFormat(filename), saveFile(filename, content),
                DocumentStatus.UPLOADING, Instant.now());
        documents.put(doc.id(), doc);
        return doc;
    }

    private String saveFile(String filename, String content) {
        try {
            Path dir = Path.of("data", "uploads");
            Files.createDirectories(dir);
            Path target = dir.resolve(UUID.randomUUID() + "_" + filename);
            Files.writeString(target, content);
            return target.toString();
        } catch (IOException e) {
            throw new IllegalStateException("原始文件保存失败", e);
        }
    }

    private String detectFormat(String filename) {
        if (filename.endsWith(".md")) return "MARKDOWN";
        return "UNKNOWN";   // 迭代零只支持 Markdown（§5 痛点 1，02 篇引入 Tika）
    }
}
```

`demo/demo01/controller/DocumentController.java`：

```java
package demo.demo01.controller;

import demo.demo01.model.DocumentMeta;
import demo.demo01.service.DocumentService;
import org.springframework.http.codec.multipart.FilePart;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

import java.util.UUID;

@RestController
@RequestMapping("/demo01/documents")
public class DocumentController {

    private final DocumentService documentService;

    public DocumentController(DocumentService documentService) {
        this.documentService = documentService;
    }

    public record UploadResponse(UUID documentId, String title, String status) {}

    public record StatusResponse(UUID documentId, String status) {}

    @PostMapping("/upload")
    public Mono<UploadResponse> upload(@RequestPart("file") FilePart filePart) {
        return documentService.upload(filePart)
                .map(doc -> new UploadResponse(doc.id(), doc.title(), doc.status().name()));
    }

    @GetMapping("/{id}/status")
    public StatusResponse status(@PathVariable UUID id) {
        DocumentMeta doc = documentService.getById(id);
        return new StatusResponse(doc.id(), doc.status().name());
    }
}
```

**✅ 立即验证**：

```bash
# 准备一篇员工手册 Markdown（后面所有验证都用它）
cat > employee-handbook.md <<'EOF'
# 员工手册（节选）

## 请假审批
年假超过 5 天需要总监审批，超过 10 天需要 VP 审批。

## 出差报销
出差结束后 5 个工作日内提交报销单，需附发票与行程单。
EOF

curl -s -X POST http://localhost:8081/demo01/documents/upload -F "file=@employee-handbook.md"
# 预期输出（status=UPLOADING：ETL 还没接上，这正是步骤 5 要补的缺口）：
# {"documentId":"3f2b8a10-6c1d-4a2e-9f01-8b7c2d4e5a6f","title":"employee-handbook.md","status":"UPLOADING"}

curl -s http://localhost:8081/demo01/documents/3f2b8a10-6c1d-4a2e-9f01-8b7c2d4e5a6f/status
# 预期输出：
# {"documentId":"3f2b8a10-6c1d-4a2e-9f01-8b7c2d4e5a6f","status":"UPLOADING"}
```

失败排查：400/415 → multipart 上传要用 `-F` 而非 `-d` + Content-Type；状态查询报"文档不存在" → URL 里的占位 id 没换成上传返回的真实 id；此时若用步骤 2 的问题提问仍会拒答——文档还没进向量库。


### 步骤 5：内存向量库 + ETL + RAG 闭环

**为什么**：补上最后一块——上传的文档要"变成能被语义检索的东西"。四件事按依赖顺序落地：

1. **追加依赖**（**①**提供 `VectorStore` 接口与官方内存实现 `SimpleVectorStore`；**②**步骤 5 起检索/入库都需要它；**③**`spring-ai-starter-model-openai` 只带模型层，向量存储在独立 artifact `spring-ai-vector-store` 里——本地 2.0.0 jar 实证它**不在** starter 传递依赖链上，必须显式声明；版本由 BOM 锁定，不写版本号）。
2. **配置加 embedding 段**（此刻才有消费者：`SimpleVectorStore` 与检索都要把文本变向量）。
3. `VectorStoreConfig` + `EtlService`（向量库装配 + ETL 编排）。
4. `DocumentService` / `QaService` / `QaRequest` / `StatusResponse` 增量演化（接 ETL、接检索）。

**pom.xml 追加依赖**（需在 pom.xml 中添加，位于 `<dependencies>` 内）：

```xml
<!-- Spring AI 向量存储抽象 + 官方内存实现 SimpleVectorStore（版本由 spring-ai-bom 2.0.0 管理） -->
<dependency>
    <groupId>org.springframework.ai</groupId>
    <artifactId>spring-ai-vector-store</artifactId>
</dependency>
```

`src/main/resources/application-demo01.yaml` **整文件替换为**（本步新增 embedding 段，其余与步骤 1 一致）：

```yaml
spring:
  application:
    name: demo01
  ai:
    openai:
      api-key: ${OPENAI_API_KEY}
      base-url: ${OPENAI_BASE_URL:https://api.openai.com/v1}   # 兜底带 /v1：SDK 硬编码相对段 chat/completions，版本前缀全由 base-url 承载
      chat:
        model: gpt-4o
        temperature: 0.3
      embedding:
        model: text-embedding-3-small   # 本步新增：ETL 入库与提问检索都经它向量化
server:
  port: 8081
```

`demo/demo01/config/VectorStoreConfig.java`（**①**装配 `VectorStore` Bean；**②**`EtlService` 与 `QaService` 即将注入；**③**`SimpleVectorStore.builder(embeddingModel)` 把向量化全权委托给 OpenAI Embedding 模型——向量生成、余弦相似度、Top-K 截断都在实现内部。生产态换 PgVector 时**删除本类**、引入 starter 自动装配，业务代码零改动）：

```java
package demo.demo01.config;

import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.vectorstore.SimpleVectorStore;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 向量存储装配：学习态 = 官方内存实现（重启即失）；生产态 = PgVector starter，本类整体删除。 */
@Configuration
public class VectorStoreConfig {

    @Bean
    public VectorStore vectorStore(EmbeddingModel embeddingModel) {
        // // Spring AI 2.0.0：SimpleVectorStore.builder(EmbeddingModel) 静态工厂，vectorStore.add 内部自动调用 Embedding
        return SimpleVectorStore.builder(embeddingModel).build();
    }
}
```

`demo/demo01/service/EtlService.java`（**①**ETL 编排：切块 → 向量化入库；**②**`DocumentService` 的上传流程即将调用它；**③**分块收敛在 `TokenTextSplitter` 一个字段上——02 篇换段落感知分块时只换这个实现。`TokenTextSplitter` 是 `DocumentTransformer`（即 `Function<List<Document>,List<Document>>`），`apply()` 直接产出切块列表）：

```java
package demo.demo01.service;

import demo.demo01.model.DocumentMeta;
import org.springframework.ai.document.Document;
import org.springframework.ai.transformer.splitter.TokenTextSplitter;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;

/** ETL 编排：分块 → 向量化入库（v0 固定 Token 分块；段落感知分块在 02 篇迭代一）。 */
@Service
public class EtlService {

    // Spring AI 2.0.0：withChunkSize 目标块大小（Token）。重叠窗口由 02 篇自研分块器实现
    private final TokenTextSplitter splitter = TokenTextSplitter.builder()
            .withChunkSize(500)
            .build();

    private final VectorStore vectorStore;

    public EtlService(VectorStore vectorStore) {
        this.vectorStore = vectorStore;
    }

    /** 切块并向量化入库，返回块数（失败向上抛，由 DocumentService 置 FAILED）。 */
    public int ingest(DocumentMeta doc, String content) {
        Document fullDoc = Document.builder()
                .text(content)
                .metadata(Map.of(
                        "documentId", doc.id().toString(),
                        "title", doc.title()))
                .build();
        List<Document> chunks = splitter.apply(List.of(fullDoc));
        vectorStore.add(chunks);   // 内部：逐块调 Embedding 模型 → 存入向量库
        return chunks.size();
    }
}
```

`demo/demo01/model/DocumentMeta.java` **整类替换为**（本步新增 `chunkCount`/`errorMessage`/`processedAt` 三字段——ETL 回填需要它们，零提前）：

```java
package demo.demo01.model;

import java.time.Instant;
import java.util.UUID;

/**
 * 文档元数据（record 值对象：状态迁移 = 生成新实例）。
 * 生产态映射为 documents 表（见 02 篇生产态升级）；filePath 留档供排查，异步 ETL 时会被重读。
 */
public record DocumentMeta(
        UUID id,
        String title,
        String format,          // MARKDOWN / PDF / WORD / UNKNOWN
        String filePath,        // 原始文件留档路径（data/uploads/）
        DocumentStatus status,
        Instant uploadedAt,
        Integer chunkCount,     // 本步新增：ETL 回填
        String errorMessage,    // 本步新增：FAILED 原因
        Instant processedAt     // 本步新增：处理完成时间
) {}
```

`demo/demo01/service/DocumentService.java` **整类替换为**（新增 `EtlService` 注入与状态推进；`getById`/`saveFile`/`detectFormat` 与步骤 4 一致）：

```java
package demo.demo01.service;

import demo.demo01.model.DocumentMeta;
import demo.demo01.model.DocumentStatus;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.codec.multipart.FilePart;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** 文档生命周期：登记（UPLOADING）→ 同步 ETL（READY/FAILED）；迭代一升级异步任务队列。 */
@Service
public class DocumentService {

    private final Map<UUID, DocumentMeta> documents = new ConcurrentHashMap<>();
    private final EtlService etlService;

    public DocumentService(EtlService etlService) {
        this.etlService = etlService;
    }

    public Mono<DocumentMeta> upload(FilePart filePart) {
        return DataBufferUtils.join(filePart.content())
                .map(buffer -> {
                    byte[] bytes = new byte[buffer.readableByteCount()];
                    buffer.read(bytes, 0, bytes.length);
                    DataBufferUtils.release(buffer);
                    return new String(bytes, StandardCharsets.UTF_8);
                })
                .publishOn(Schedulers.boundedElastic())   // 存盘 + ETL 是阻塞 IO，离开 EventLoop
                .map(content -> registerAndProcess(filePart.filename(), content));
    }

    public DocumentMeta getById(UUID id) {
        DocumentMeta doc = documents.get(id);
        if (doc == null) {
            throw new IllegalArgumentException("文档不存在: " + id);
        }
        return doc;
    }

    /** 同步 ETL（v0 口径）：登记 → 分块向量化 → READY；任何失败 → FAILED + errorMessage（错误语义走状态机，不 500）。 */
    private DocumentMeta registerAndProcess(String filename, String content) {
        DocumentMeta doc = new DocumentMeta(UUID.randomUUID(), filename,
                detectFormat(filename), saveFile(filename, content),
                DocumentStatus.UPLOADING, Instant.now(), null, null, null);
        documents.put(doc.id(), doc);
        try {
            int chunks = etlService.ingest(doc, content);
            return update(doc, DocumentStatus.READY, null, chunks);
        } catch (Exception e) {
            return update(doc, DocumentStatus.FAILED, e.getMessage(), null);
        }
    }

    /** record 值对象的状态迁移：生成新实例替换旧值，杜绝"半更新"状态。 */
    private DocumentMeta update(DocumentMeta doc, DocumentStatus status, String error, Integer chunkCount) {
        DocumentMeta next = new DocumentMeta(doc.id(), doc.title(), doc.format(), doc.filePath(),
                status, chunkCount, error, doc.uploadedAt(), Instant.now());
        documents.put(doc.id(), next);
        return next;
    }

    private String saveFile(String filename, String content) {
        try {
            Path dir = Path.of("data", "uploads");
            Files.createDirectories(dir);
            Path target = dir.resolve(UUID.randomUUID() + "_" + filename);
            Files.writeString(target, content);
            return target.toString();
        } catch (IOException e) {
            throw new IllegalStateException("原始文件保存失败", e);
        }
    }

    private String detectFormat(String filename) {
        if (filename.endsWith(".md")) return "MARKDOWN";
        return "UNKNOWN";   // 迭代零只支持 Markdown（§5 痛点 1，02 篇引入 Tika）
    }
}
```

> **设计裁定**：ETL 失败不抛 500、而是落 `FAILED` 状态——错误语义通过状态机表达（客户端查状态端点拿到 `FAILED` + `errorMessage`），这正是 [00-需求分析与架构设计 ADR-003] 异步任务队列的语义前置：异步化之后错误本来就无法用 HTTP 状态码表达。

`demo/demo01/model/QaRequest.java` **整类替换为**（本步新增 `topK`/`similarityThreshold` 检索参数；curl 里不传这两个字段时 Jackson 反序列化为 null，走默认值，旧请求体依然可用）：

```java
package demo.demo01.model;

/** 问答请求（步骤 5 新增检索参数；null 走默认值 topK=5、阈值 0.70）。 */
public record QaRequest(String question, Integer topK, Double similarityThreshold) {}
```

`demo/demo01/service/QaService.java` **整类替换为**（新增向量检索接入——RAG 版问答，`answer`/`answerStream` 都先检索再生成）：

```java
package demo.demo01.service;

import demo.demo01.model.AgentEvent;
import demo.demo01.model.QaRequest;
import demo.demo01.model.QaResponse;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.List;
import java.util.stream.Collectors;

/** 问答业务（RAG 版）：检索 → 组装上下文 → LLM；空检索短路拒答，不浪费一次 LLM 调用。 */
@Service
public class QaService {

    private static final String QA_PROMPT_TEMPLATE = """
            参考文档：
            {context}

            用户问题：{question}

            请基于参考文档回答。如果参考文档中没有相关信息，请明确说明。
            """;

    private final ChatClient chatClient;
    private final VectorStore vectorStore;

    public QaService(ChatClient chatClient, VectorStore vectorStore) {
        this.chatClient = chatClient;
        this.vectorStore = vectorStore;
    }

    public Mono<QaResponse> answer(QaRequest request) {
        return Mono.fromCallable(() -> {
            List<Document> hits = retrieve(request);
            if (hits.isEmpty()) {
                return new QaResponse("根据现有文档，我无法回答这个问题。", List.of(), false);
            }
            QaResponse llm = chatClient.prompt()
                    .user(u -> u.text(QA_PROMPT_TEMPLATE)
                            .param("context", buildContext(hits))
                            .param("question", request.question()))
                    .call()
                    .entity(QaResponse.class);
            // sources 不信 LLM 的：用真实检索结果覆盖
            return new QaResponse(llm.answer(), enrich(hits), llm.confident());
        }).subscribeOn(Schedulers.boundedElastic());
    }

    public Flux<AgentEvent> answerStream(QaRequest request) {
        return Mono.fromCallable(() -> retrieve(request))
                .subscribeOn(Schedulers.boundedElastic())   // 检索是阻塞调用
                .flatMapMany(hits -> {
                    if (hits.isEmpty()) {
                        return Flux.just("根据现有文档，我无法回答这个问题。");
                    }
                    return chatClient.prompt()
                            .user(u -> u.text(QA_PROMPT_TEMPLATE)
                                    .param("context", buildContext(hits))
                                    .param("question", request.question()))
                            .stream()
                            .content();
                })
                .<AgentEvent>map(AgentEvent.TokenDelta::new)
                .concatWithValues(new AgentEvent.Done());
    }

    private List<Document> retrieve(QaRequest request) {
        return vectorStore.similaritySearch(SearchRequest.builder()
                .query(request.question())
                .topK(request.topK() != null ? request.topK() : 5)
                .similarityThreshold(request.similarityThreshold() != null
                        ? request.similarityThreshold()
                        : 0.70)
                .build());
    }

    private String buildContext(List<Document> hits) {
        return hits.stream()
                .map(doc -> "---\n" + doc.getText())
                .collect(Collectors.joining("\n\n"));
    }

    /** 真实检索来源覆盖 sources（内存实现不回传相似度分数，生产态 PgVector 才补 score 展示）。 */
    private List<QaResponse.SourceReference> enrich(List<Document> hits) {
        return hits.stream()
                .map(doc -> new QaResponse.SourceReference(
                        (String) doc.getMetadata().get("title"),
                        doc.getText().substring(0, Math.min(200, doc.getText().length()))))
                .toList();
    }
}
```

`demo/demo01/controller/DocumentController.java` 的 `StatusResponse` record **整 record 替换为**（本步新增 `chunkCount` 字段），同时 `status` 方法**整方法替换为**：

```java
    public record StatusResponse(UUID documentId, String status, Integer chunkCount) {}
```

`demo/demo01/controller/DocumentController.java` 的 `status` 方法 **整方法替换为**：

```java
    @GetMapping("/{id}/status")
    public StatusResponse status(@PathVariable UUID id) {
        DocumentMeta doc = documentService.getById(id);
        return new StatusResponse(doc.id(), doc.status().name(), doc.chunkCount());
    }
```

**✅ 立即验证**（重启应用——新依赖与 Bean 生效；进程内存被清空，文档要重新上传）：

```bash
mvn spring-boot:run

curl -s -X POST http://localhost:8081/demo01/documents/upload -F "file=@employee-handbook.md"
# 预期输出（同步 ETL 完成后才返回：状态直达 READY；短文档通常 1 块，长文档多块）：
# {"documentId":"9a4c1e22-7d3f-4b6a-8c05-2e9f1a3b7d40","title":"employee-handbook.md","status":"READY"}

curl -s http://localhost:8081/demo01/documents/9a4c1e22-7d3f-4b6a-8c05-2e9f1a3b7d40/status
# 预期输出：
# {"documentId":"9a4c1e22-7d3f-4b6a-8c05-2e9f1a3b7d40","status":"READY","chunkCount":1}

# 端到端问答：回答基于手册原文，sources 指向真实文档
curl -s -X POST http://localhost:8081/demo01/qa \
  -H "Content-Type: application/json" \
  -d '{"question":"年假超过多少天需要总监审批？","topK":3}'
# 预期输出（answer 引用手册原文，sources 有真实标题与段落）：
# {"answer":"根据《员工手册（节选）》，年假超过 5 天需要总监审批，超过 10 天需要 VP 审批。","sources":[{"documentTitle":"employee-handbook.md","relevantText":"年假超过 5 天需要总监审批，超过 10 天需要 VP 审批。"}],"confident":true}

# SSE 流式（检索 + 打字机）
curl -N -X POST http://localhost:8081/demo01/qa/stream \
  -H "Content-Type: application/json" \
  -d '{"question":"出差报销流程是什么？"}'
# 预期：多个 data:{"delta":"..."} 逐块到达（内容含"5 个工作日"），最后 data:{}

# 拒答链路：无关问题 → 向量检索不命中 → 空检索短路，连 LLM 都不调
curl -s -X POST http://localhost:8081/demo01/qa \
  -H "Content-Type: application/json" \
  -d '{"question":"明天上海天气怎么样？"}'
# 预期输出：
# {"answer":"根据现有文档，我无法回答这个问题。","sources":[],"confident":false}
```

失败排查：上传长时间不返回/状态 FAILED → Embedding API 不通（`OPENAI_API_KEY`/`OPENAI_BASE_URL` 核对，状态端点的 `chunkCount` 为 null 且重启后查不到则是内存表清空）；answer 正常但 sources 空 → `enrich` 的 metadata key `"title"` 与 `EtlService` 写入的不一致；问手册内容却拒答 → 先查文档状态是 READY，再试降低 `similarityThreshold`（如 0.5）。


## 4. 验收标准（v0 收口）

| # | 验收项 | 标准 | 落地/验证 |
|---|--------|------|----------|
| 1 | Markdown 文档上传 | 上传返回 200 且 `status=READY`、`chunkCount > 0` | 步骤 5 |
| 2 | 向量检索 | 提问命中手册内容，answer 基于文档而非编造 | 步骤 5 |
| 3 | 结构化回答 | 返回 `answer` + `sources` + `confident` 三字段，sources 指向真实文档 | 步骤 2（形态）/ 步骤 5（语义） |
| 4 | SSE 流式输出 | `curl -N` 收到多个 `data:` 增量块 + `data:{}` 结束，非一次性整段 | 步骤 3 / 步骤 5 |
| 5 | 拒答链路 | 无关问题返回固定拒答话术、`sources=[]`、`confident=false`，不调 LLM | 步骤 2（提示词）/ 步骤 5（空检索短路） |
| 6 | 学习态形态 | 单 jar 单进程、8081、两段式配置、零数据库依赖 | 步骤 1 |

## 5. v0 的痛点（演进的真实驱动力）

跑通之后真实痛点浮现，每条都能在验证中复现：

| 局限性 | 表现（如何复现） | 改进方向 | 迭代 |
|--------|----------------|---------|------|
| 只支持 Markdown | 上传 `.pdf` 会按 UTF-8 读成乱码文本并入库 | Apache Tika 多格式解析 | 02（迭代一） |
| 固定 Token 分块 | `TokenTextSplitter` 可能截断段落语义 | 段落感知 + 语义分块 | 02（迭代一） |
| 同步 ETL 阻塞上传 | 大文件上传要等全部分块向量化完成才返回 | 异步任务队列 + 状态轮询 | 02（迭代一） |
| 纯向量检索 | 专有名词/编号（"ISO 27001"）召回不稳定 | 混合检索（向量 + 关键词） | 03（迭代二） |
| 无重排 | Top-K 里最相关的块不一定排最前 | Reranker 重排 | 03（迭代二） |
| sources 后补 | 来源由检索层拼装，非 LLM 原生引用 | LLM 原生 citations | 03（迭代二） |
| 全内存态 | 重启即失：文档、向量、注册表全部清空 | PgVector + PostgreSQL + MinIO（各迭代篇「生产态升级」小节） | 02 起 |

→ 前三条全部指向**文档处理层升级**。[02-文档解析与向量化](02-文档解析与向量化.md) 引入 Tika 解析、段落感知分块与异步 ETL。

## 6. 总结

本文用 5 个步骤搭起端到端 RAG 管线，核心完成了：

1. **工程骨架**：`demo.demo01` 单包 + 两段式配置 + 8081，全程零数据库依赖（学习态锚点）。
2. **对话闭环**：`ChatClient` Bean（系统提示词拒答约束）→ `entity()` 结构化输出 → SSE 事件流（sealed 协议 + 类型见证）。
3. **文档摄入**：`FilePart` 响应式上传 → record 元数据 + 内存表 → `SimpleVectorStore` + `TokenTextSplitter` 的 ETL 入库，状态机推进 `UPLOADING → READY/FAILED`。
4. **RAG 闭环**：`similaritySearch` 检索 → 空检索短路拒答 → 检索来源覆盖 `sources`，上传→提问→溯源全链路接口可验证。

下一篇 [02-文档解析与向量化](02-文档解析与向量化.md) 解决 v0 暴露的前三个痛点：多格式解析、智能分块、异步 ETL。
