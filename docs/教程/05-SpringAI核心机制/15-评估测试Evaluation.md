# 评估测试 Evaluation

> **定位**：本文讲 Spring AI 2.0.0 **Evaluator API 的工程化全量样例**——`Evaluator` 契约与 `EvaluationRequest`/`EvaluationResponse` 模型、`RelevancyEvaluator` 相关性评估（默认提示词、YES/NO 解析协议、自定义提示词）、`FactCheckingEvaluator` 事实核查（`forBespokeMinicheck` 工厂、RAG 支撑度评估）、评估用廉价模型路由、JUnit 5 与 WebFlux 测试栈集成，以及企业级四件套：badcase 回归集、CI 评估门禁、批量评估 runner、指标化落盘。**评估体系的方法论闭环**（在线/离线评估、数据飞轮）见 [教程 15-架构师进阶/10-自我反思与Agent评估]——本文专讲官网 Evaluator API 怎么用、怎么测、怎么进流水线。
>
> **怎么读这篇**：全篇沿一条动手主线走——五个 demo 层层加深（第一次评估 → 加事实核查 → 换廉价裁判 → 评估进测试栈 → 企业级四件套），每个 demo 先动手做、看到现象，再把现象背后的契约与工程知识讲透。没有环境跟跑也没关系：每个 demo 的"预期输出"里，机制性结论（score 二值、feedback 空串、严格解析）都有源码依据，判定文本因裁判模型而异——读现象、学知识同样成立。
>
> **读者画像**：初学者起步的 Java 开发者（已跑通对话与检索功能），需要回答「改了 Prompt 会不会把效果改坏」——把质量验证从肉眼抽查升级为自动化门禁。
>
> **前置阅读**：[教程 00-Agent基础与核心/02-ChatClient与对话模型]（ChatClient API）、[教程 05-SpringAI核心机制/02-Advisor链与拦截器]（了解拦截点，可选）。


## 1. 学这篇之前：评估解决什么问题、本篇怎么走

### 1.1 从一个需求开始：改了一行 Prompt，谁替你盯着质量

先建立一个朴素的场景：你的 RAG 问答已经上线，今天你把 System Prompt 里的一句措辞改了。改完抽查了几条问题，回答看起来正常——放行了。三天后客服发现，「年假怎么休」这类问题的回答全线变差，而你的抽查一条都没覆盖到这类问题。

这就是 LLM 应用测试的第一个反直觉之处：**Prompt 是「分布式配置」，一行措辞的改动可能让某类问题的回答全线劣化，而人工抽查的覆盖率撑不住持续迭代**。评估测试不是可选项，是持续迭代的地基；评估体系的最低可行形态就是本文的主线：一个契约（Evaluator）、两个内置评估器、一条 CI 门禁。

再看第二个反直觉之处——断言怎么写。传统单元测试断言确定值：`assertEquals("北京", city)`。LLM 输出是非确定的——同一个问题，今天回答「北京市是中国的首都」，明天回答「中国首都位于华北平原的北京市」，语义等价但字符串永远不等。评估的核心转换是把断言从「值相等」升级为「**质量判定**」：让另一个模型（或规则）对输出打分，断言变成 `assertTrue(evaluationResponse.isPass())`。

Spring AI 把这个模式固化为 `Evaluator` 接口：输入 `EvaluationRequest`，输出 `EvaluationResponse`（pass/score/feedback）。评估器本身用 LLM 实现（LLM-as-Judge），但契约是普通 Java 接口——可以进 JUnit、进 CI、进监控，与传统测试设施无缝拼装。

### 1.2 本篇的 demo 旅程：五个 demo 层层加深

知识跟着动手走。全篇五个 demo，同一个工程从零长起、逐层加深，每个 demo 只做一件事，做完顺手收下它背后的知识：

| Demo | 做什么 | 你会看到什么 | 带出的知识 |
|------|--------|-------------|-----------|
| **Demo 1（§2）** | 空目录起步，对一条年假问答跑第一次相关性评估 | 控制台打出 `isPass = true`、`score = 1.0`；换个不相关的回答，立刻翻成 `false / 0.0` | Evaluator 契约三类型、RelevancyEvaluator 构造、默认提示词、YES/NO 严格解析、score 二值局限、自定义提示词 |
| **Demo 2（§3）** | 同一工程加事实核查：回答「与上下文一致」就等于「真的有据」吗 | Relevancy 判 pass 的幻觉回答，FactChecking 能定位到「哪一句无支撑」 | `forBespokeMinicheck` 工厂、builder 自定义提示词、声明级核查、核查粒度取舍、closed-book 边界 |
| **Demo 3（§4）** | 同一工程换裁判：评估天天跑，裁判必须便宜 | 裁判换成 `gpt-4o-mini` 档位（或本地模型），成本降一到两个数量级、判定可复现 | 评估模型三原则、`ChatOptions.Builder` 全参数表、Ollama 本地化、裁判偏差治理 |
| **Demo 4（§5）** | 同一工程把评估接进测试栈 | `@Tag("evaluation")` 的评估测试单独触发；HTTP 层与语义层失败分开呈现 | JUnit 5 断言、测试分层、StepVerifier/WebTestClient 两层测法、偶发红治理 |
| **Demo 5（§6）** | 企业级四件套：回归集、CI 门禁、批量 Runner、指标化 | 通过率 ≥0.95 的门禁挡住退化 PR；报告 JSON 落盘、指标进 Micrometer 大盘 | JSONL 回归集、门禁分级、并发 Runner、指标化落盘、通过率统计判读、评估集健康度 |

§7 是扩展契约（自定义评估器），§8 反模式清单，§9 企业级应用场景，§10 适用边界，§11 收官总结。

### 1.3 先立好认知坐标：评估的三类对象与一个闭环

动手之前只需要两个概念坐标，都在后面 demo 里会反复用到。

**坐标一：评什么。** 评估对象要先分清三类，选错评估器是评估体系失效的第一原因：

| 评估对象 | 判定什么 | 靠什么评 |
|---------|---------|---------|
| **回答质量** | 回答是否与上下文一致、是否有事实依据 | 本文两个内置评估器（Relevancy/FactChecking）的领地 |
| **检索质量** | 召回的文档是否相关、排序是否合理 | 评估对象是 `dataList` 本身而非回答——用金标准问题集自建，见 [教程 18-调优实战与方法论/02-环节体检：五环节指标与判病阈值] |
| **链路级质量** | 整条 RAG 链的端到端可用性 | 不由某个评估器判定，由分层评估组合推断（检索层 + 生成层各自的通过率与延迟联合看）——分层评估、逐层归因，是评估体系可维护性的关键 |

**坐标二：怎么闭环。** 单次评估价值有限，工程价值来自闭环化。闭环分两环，先看线上环——质量信号采集，三步先后：

1. **采集**：用户反馈/人工抽检发现问题；
2. **入队**：进 badcase 队列（问题 + 回答 + 上下文）；
3. **沉淀**：定期归入回归集文件 `badcase-regression.jsonl`。

再看离线环——评估流水线与门禁：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    R1["回归集"] --> R2["批量评估 Runner<br/>Relevancy + FactChecking"]
    R2 --> R3{"通过率 ≥ 门禁?"}
    R3 -->|"是"| R4["发布放行"]
    R3 -->|"否"| R5["阻断 + 归因报告"]
    R5 --> R6["修 Prompt/检索/模型"] --> R2
```

图上的判断节点（通过率 ≥ 门禁?）是整个闭环的闸门——它的代码实现在 §6.2；图里的批量评估 Runner 与指标化报告分别由 Demo 5 的 §6.3/§6.4 落地。两个环靠两条虚线接成飞轮：线上环持续把 badcase 注入回归集（喂料），离线环的修复版本发布后又回到线上被检验（收口）——门禁（R3）是飞轮的闸门，过闸放行、不过闸归因，质量在循环里单调收敛。

闭环的两个入口，一句话各记一条：**线上 badcase 持续沉淀为回归集**（每次线上失败都变成一条永久的自动化用例），**离线评估门禁守住每次变更**（Prompt 改动、模型升级、检索参数调整都要过门禁）。Demo 5 的四个企业样例分别实现这张图的每个节点。

### 1.4 实证基准

与全体系一致，所有 API 经本地 jar `javap` + sources 双重实证（`spring-ai-commons-2.0.0` 与 `spring-ai-client-chat-2.0.0`）：

| 类 | 关键成员（实证签名） |
|------|------|
| `evaluation.Evaluator` | `evaluate(EvaluationRequest)` abstract + `doGetSupportingData(EvaluationRequest)` default |
| `evaluation.EvaluationRequest` | 构造器 `(String userText, String responseContent)` / `(List<Document> dataList, String responseContent)` / `(String userText, List<Document> dataList, String responseContent)` |
| `evaluation.EvaluationResponse` | `(boolean pass, float score, String feedback, Map)` / `(boolean pass, String feedback, Map)`（score 默认 0）+ `isPass()/getScore()/getFeedback()/getMetadata()` |
| `chat.evaluation.RelevancyEvaluator` | 构造器 `(ChatClient.Builder)` + `evaluate(...)` + `static builder()`；Builder：`chatClientBuilder/promptTemplate/build` |
| `chat.evaluation.FactCheckingEvaluator` | protected 构造器 `(ChatClient.Builder, String evaluationPrompt)` + `static forBespokeMinicheck(ChatClient.Builder)` + `static builder(ChatClient.Builder)`；Builder：`chatClientBuilder/evaluationPrompt/build` |

契约是同步的（`evaluate` 直接返回 `EvaluationResponse`）——评估天然是离线动作，不需要响应式；要并发就开外部线程池（§6.3 的 Runner 形态），不要把复杂度塞进契约。

两个内置评估器都住在 `spring-ai-client-chat` 的 `org.springframework.ai.chat.evaluation` 包里（不是 commons——它们依赖 ChatClient），契约三类型在 `spring-ai-commons` 的 `org.springframework.ai.evaluation` 包。依赖关系决定了：只用契约做自研评估器，引 commons 就够；用内置评估器，client-chat 必在 classpath（本来就有）。


## 2. Demo 1：第一次评估——把「回答靠不靠谱」变成一个 boolean

### 2.1 场景：一条年假问答，评它靠不靠谱

Demo 1 的目标小到不能再小：**给定一条用户问题、一段检索到的材料、一条回答，让裁判模型判定「回答是否与上下文信息一致」，把判定结果打印到控制台**。不进门禁、不接批量——先把"评估"这个动作本身跑通，因为后面一切（事实核查、门禁、批量）都长在这一个动作上。

角色先认一下，后面全篇沿用：**用户问题**（query）、**检索片段**（context，来自你的检索服务）、**回答**（response，来自你的生成链路）——评估器拿这三样东西当输入；**裁判**（judge）= 被调用来做判定的模型，Demo 1 里暂时和生产模型共用一个，Demo 3 才把它们拆开。

### 2.2 从零建工程：空目录到可启动

**假设你手里就是一个空目录**。整个工程一共三个文件，先看全景，再逐个给全文——一行不省，照抄即用：

```text
evaluation-demo/
├── pom.xml                                     # 工程清单：依赖与版本全在这
└── src/main/
    ├── java/com/example/evaldemo/
    │   └── EvaluationDemoApplication.java      # 启动类：§2.3 在它里面发起第一次评估
    └── resources/
        └── application.yml                     # 配置文件：模型连接三要素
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
    <artifactId>evaluation-demo</artifactId>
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
        <!-- WebFlux 栈：响应式容器与 Netty 服务器（本体系基线是非 MVC 栈） -->
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-webflux</artifactId>
        </dependency>
        <!-- OpenAI 模块 starter：自动装配 OpenAiChatModel 与 ChatClient.Builder（兼容 DeepSeek 等端点）；
             评估器要的裁判入口 ChatClient.Builder 就是它提供的 -->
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

**② 启动类最小形态**（`src/main/java/com/example/evaldemo/EvaluationDemoApplication.java`——此时只是个能启动的空壳，评估代码 §2.3 才进来）：

```java
package com.example.evaldemo;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class EvaluationDemoApplication {

    public static void main(String[] args) {
        SpringApplication.run(EvaluationDemoApplication.class, args);
    }
}
```

**③ application.yml 全文**（`src/main/resources/application.yml`——连接三要素，评估动作 §2.3 才发生，配置先行一步）：

```yaml
# application.yml — Demo 1 全部配置：模型连接三要素
spring:
  application:
    name: evaluation-demo                # 应用名：日志与运维标识，与评估无关
  ai:
    openai:
      api-key: ${DEEPSEEK_API_KEY}       # 密钥走环境变量，禁止硬编码；未设置时启动即报占位符解析错误
      base-url: https://api.deepseek.com # DeepSeek 兼容端点（OpenAI 兼容协议）
      chat:
        model: deepseek-chat             # 2.0.0 配置键直接是 chat.model（javap 实证 OpenAiChatProperties.CONFIG_PREFIX）
```

到这里工程已经能启动（还没有评估动作，启动后立刻退出属正常）。下一步把第一次评估写进去。

### 2.3 写第一次评估并跑起来

往启动类里加一个 `ApplicationRunner` Bean——Spring Boot 会在启动完成后执行它，我们借它发起第一次评估。**整类替换**为下面的完整形态（相对 §2.2 骨架，新增的就是 `runOnce` 这个 Bean 及其 import）：

```java
package com.example.evaldemo;

import java.util.List;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.evaluation.RelevancyEvaluator;
import org.springframework.ai.document.Document;
import org.springframework.ai.evaluation.EvaluationRequest;
import org.springframework.ai.evaluation.EvaluationResponse;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;

@SpringBootApplication
public class EvaluationDemoApplication {

    public static void main(String[] args) {
        SpringApplication.run(EvaluationDemoApplication.class, args);
    }

    /**
     * 启动即发起一次评估。
     * ChatClient.Builder 由自动配置提供（单模型场景）——它在这里身兼两职：
     * 既是"被测回答"的生产者，也是"裁判模型"的调用入口（Demo 3 才把两者拆开）。
     */
    @Bean
    ApplicationRunner runOnce(ChatClient.Builder builder) {
        return args -> {
            RelevancyEvaluator evaluator = RelevancyEvaluator.builder()
                    .chatClientBuilder(builder)
                    .build();

            EvaluationRequest request = new EvaluationRequest(
                    "公司的年假政策是什么?",                                  // query：用户问题
                    List.of(new Document("正式员工每年享有 15 天带薪年假，可分两次使用。")), // context：检索片段
                    "员工每年有 15 天带薪年假。");                             // response：被评估的回答

            EvaluationResponse response = evaluator.evaluate(request);
            System.out.println("isPass = " + response.isPass());
            System.out.println("score  = " + response.getScore());
            System.out.println("feedback = '" + response.getFeedback() + "'");
        };
    }
}
```

**跑起来**：终端里先 `export DEEPSEEK_API_KEY=你的密钥`，再 `mvn spring-boot:run`。预期现象分三段：

1. **启动成功行**（时间戳与 PID 因环境而异）：

```text
2026-11-07T12:51:28.101+08:00  INFO 8702 --- [evaluation-demo] [           main] c.e.evaldemo.EvaluationDemoApplication   : Started EvaluationDemoApplication in 1.39 seconds (process running for 1.6)
```

2. **评估结果三行**——`ApplicationRunner` 执行，裁判模型完成一次真实判定后打印（判定内容依赖裁判模型的实际回答，YES/NO 协议下 pass 只有两档；`score` 与 `feedback` 的取值是源码保证的，§2.5 拆解）：

```text
isPass = true
score  = 1.0
feedback = ''
```

`isPass = true` 出现，说明从你的问题到裁判判定的一条完整评估链路已经走通——这就是后面所有章节的原子动作。

3. **失败排查**：`${DEEPSEEK_API_KEY}` 未设置 → 启动即报占位符解析错误（fail-fast），轮不到发请求；报 401 → 密钥无效；报 model not found → `base-url`/`model` 配错端。

### 2.4 刚才那行代码背后的契约：三个类型

跑通了第一次评估，回头看 `runOnce` 里出现的三种类型——它们构成 `Evaluator` 契约的全部，也是自建评估器（§7）的全部地基。

先把这个用法展开成**方法形态的最小样例**——评估器放进业务代码里时的样子（与 §2.3 的 `runOnce` 同一套构造与调用，只是从 ApplicationRunner 换成了普通方法）：

```java
import java.util.List;
// Spring AI 2.0.0
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.evaluation.RelevancyEvaluator;
import org.springframework.ai.document.Document;
import org.springframework.ai.evaluation.EvaluationRequest;
import org.springframework.ai.evaluation.EvaluationResponse;

public class RelevancyDemo {

    public EvaluationResponse demo(ChatClient.Builder chatClientBuilder) {
        RelevancyEvaluator evaluator = RelevancyEvaluator.builder()
                .chatClientBuilder(chatClientBuilder)
                .build();

        EvaluationRequest request = new EvaluationRequest(
                "公司的年假政策是什么?",                                   // query
                List.of(new Document("正式员工每年享有 15 天带薪年假，可分两次使用。")),   // context（dataList）
                "员工每年有 15 天带薪年假。");                              // response

        EvaluationResponse response = evaluator.evaluate(request);
        return response;   // isPass()==true 表示回答与上下文一致
    }
}
```

构造只依赖 `ChatClient.Builder`——注意是 Builder 而非 ChatClient：评估器内部每次 `evaluate` 都从 Builder `build()` 出新实例（源码行为），这意味着 Builder 上配置的 defaultOptions（如 temperature=0）会被继承，而 ChatClient 一旦构建就固定了。这也是 §4 路由方案能成立的 API 基础。

#### 2.4.1 Evaluator 接口

```java
// spring-ai-commons-2.0.0（框架源码，节选）
public interface Evaluator {
    EvaluationResponse evaluate(EvaluationRequest evaluationRequest);

    default String doGetSupportingData(EvaluationRequest evaluationRequest) {
        List<Document> data = evaluationRequest.getDataList();
        return data.stream()
            .map(Document::getText)
            .filter(StringUtils::hasText)
            .collect(Collectors.joining(System.lineSeparator()));
    }
}
```

契约只有两个方法：`evaluate` 是必选实现；`doGetSupportingData` 是可覆盖的辅助——默认实现把 `dataList` 里各 `Document` 的文本用系统换行符拼接成「支撑材料」。两个内置评估器都把拼接结果作为提示词里的 `context`/`document` 变量。覆盖它的典型动机：dataList 有二十个片段而裁判模型上下文有限——按与 question 的词面相关性排序取前五再拼接，判定精度反而高于全量塞入（噪音稀释信号）。

#### 2.4.2 EvaluationRequest：三构造器与参数序

```java
import java.util.List;
// Spring AI 2.0.0
import org.springframework.ai.document.Document;
import org.springframework.ai.evaluation.EvaluationRequest;

public class EvaluationRequestShapes {

    public void shapes(String question, String answer, List<Document> retrievedDocs) {
        // 形态一：纯对话评估（无检索上下文）
        EvaluationRequest chat = new EvaluationRequest(question, answer);

        // 形态二：RAG 评估（检索到的文档作支撑材料，用户问题为空串）
        EvaluationRequest ragOnly = new EvaluationRequest(retrievedDocs, answer);

        // 形态三：全量（问题 + 检索文档 + 回答）——RAG 场景标准形态
        EvaluationRequest full = new EvaluationRequest(question, retrievedDocs, answer);
    }
}
```

参数序（sources 实证）：**`userText` 在前、`responseContent` 在后**，`dataList` 居中。第三个构造器是 RAG 评估的标准入口——RelevancyEvaluator 用 `userText` 填 `{query}`、`responseContent` 填 `{response}`、`doGetSupportingData(dataList)` 填 `{context}`。

| 评估场景 | 构造器 | userText | dataList | responseContent |
|---------|--------|----------|----------|----------------|
| 纯对话相关性 | `(String, String)` | 用户问题 | 空 | 回答 |
| RAG 回答一致性 | `(String, List<Document>, String)` | 用户问题 | 检索片段 | 回答 |
| 声明核查（单句） | `(List<Document>, String)` | 空串 | 检索片段 | 待核查声明 |

参数序是新人最常见的坑，坑只在一个位置：**两参版是「问题、回答」而非「回答、问题」**——把回答当第一个参数传进去，裁判提示词里 `{query}` 被填成了回答、`{response}` 被填成了问题，判定从根上就错了。三参版「问题、上下文、回答」的直觉顺序恰好与形参一致，不易传反。

两个防御动作：建议团队封装一个静态工厂统一入口，例如 `EvaluationRequests.rag(question, docs, answer)`，屏蔽构造器重载的选择成本；决策规则一句话——**有检索片段就传 dataList**（裁判模型上下文越全判定越准），userText 只有在「问题本身影响判定」时才传。

dataList 内部的顺序就是提示词里 context 的顺序——检索器按相关性排序的输出直接透传即可，与检索篇的返回约定保持一致；无需在评估侧重排。

#### 2.4.3 EvaluationResponse：pass/score/feedback/metadata

```java
import java.util.Map;
// Spring AI 2.0.0
import org.springframework.ai.evaluation.EvaluationResponse;

public class EvaluationResponseShapes {

    public void shapes() {
        // 全参构造：pass + score + feedback + metadata
        EvaluationResponse full = new EvaluationResponse(true, 0.92f, "高度相关", Map.of("model", "gpt-4o-mini"));

        // 三参构造：score 默认 0（内置评估器走这条——它们只给二值判定）
        EvaluationResponse binary = new EvaluationResponse(false, "回答与上下文矛盾", Map.of());
    }
}
```

两个构造器的差异只有 score：全参版显式给分，三参版默认 0。`getMetadata()` 返回类型是 `Map<String, Object>`——内置评估器返回的 `getMetadata()` 是空 Map，这个字段是给自建评估器预留的扩展位：把裁判模型名、原始输出、各维度子分塞进 metadata，报告层做归因分析时就不必再查原始调用。

`getScore()` 的语义由评估器自定义：内置两个评估器都是二值（pass=1 / fail=0），feedback 为空串。想要连续分数与归因文本，需要自定义评估器（§7）——这是理解「Spring AI 评估器是骨架、业务深度靠自建」的第一步。

### 2.5 裁判是怎么判的：默认提示词与 YES/NO 解析协议

§2.3 打印出的 `score = 1.0` 和 `feedback = ''` 不是评估器"算"出来的——它们由裁判提示词和一段极严格的解析逻辑共同决定。这就是 §2.3 那次评估的完整旅程：

```mermaid
sequenceDiagram
    participant You as 你（runOnce）
    participant Ev as RelevancyEvaluator
    participant CC as ChatClient（每次评估新建）
    participant LLM as 裁判模型

    You->>Ev: evaluate(request)
    Ev->>Ev: doGetSupportingData(dataList)<br/>检索片段拼接为 context
    Ev->>Ev: render 提示词<br/>{query}/{response}/{context} 填空
    Ev->>CC: chatClientBuilder.build()<br/>prompt().user(提示词).call()
    CC->>LLM: 单轮调用（无历史、无对话记忆）
    LLM-->>CC: "yes"（裸答案）
    CC-->>Ev: content()
    Ev->>Ev: strip() 后 equalsIgnoreCase("yes")
    Ev-->>You: EvaluationResponse(pass=true, score=1.0, feedback="")
```

读图要点：裁判看到的是一条**三段式填空的提示词**加一个**强制二选一的输出协议**；评估器内部每次 `evaluate` 都从 Builder `build()` 出新实例单轮调用——无状态、无对话记忆，这是构造只依赖 `ChatClient.Builder` 而非 ChatClient 的原因（Builder 上配置的 defaultOptions，如 temperature=0，会被继承；ChatClient 一旦构建就固定了。这也是 §4 路由方案能成立的 API 基础）。

评估质量的上限由裁判提示词决定。默认提示词（sources 摘译）设计成三段式填空 + 强制二选一：

> 你的任务是评估 query 的回答是否与提供的上下文信息一致。你只有两种回答：YES 或 NO。若回答与上下文一致答 YES，否则 NO。Query: `{query}` Response: `{response}` Context: `{context}` Answer:

英文原文（`DEFAULT_PROMPT_TEMPLATE`，spring-ai-client-chat sources）以 `Your task is to evaluate if the response for the query is in line with the context information provided.` 开头，结尾占位 `Answer:` 诱导裸输出。

要点：指令要求裸答案（只有 YES/NO，不要解释），这直接决定了下游解析逻辑的简单性。三个占位符的填空来源，一张表对齐（render 时的固定键名，§2.7 改提示词时不能改）：

| 占位符 | render 时取值来源 |
|--------|------------------|
| `{query}` | `getUserText()` |
| `{response}` | `getResponseContent()` |
| `{context}` | `doGetSupportingData(dataList)` |

解析端的源码长这样（`evaluate` 全文）：

```java
// spring-ai-client-chat-2.0.0 RelevancyEvaluator（框架源码，节选）
public EvaluationResponse evaluate(EvaluationRequest evaluationRequest) {
    var response = evaluationRequest.getResponseContent();
    var context = doGetSupportingData(evaluationRequest);
    var userMessage = this.promptTemplate
        .render(Map.of("query", evaluationRequest.getUserText(), "response", response, "context", context));

    String evaluationResponse = this.chatClientBuilder.build().prompt().user(userMessage).call().content();

    boolean passing = false;
    float score = 0;
    String normalizedResponse = (evaluationResponse != null) ? evaluationResponse.strip() : "";
    if ("yes".equalsIgnoreCase(normalizedResponse)) {
        passing = true;
        score = 1;
    }
    return new EvaluationResponse(passing, score, "", Collections.emptyMap());
}
```

三条源码级结论，每条都有工程后果：

- **解析是严格的 `strip()` 后整体 `equalsIgnoreCase("yes")`**——评估模型多回一个字（"YES, because..."）就判 false，所以 §4 的评估模型路由里 temperature=0 与提示词遵循度是硬要求；
- **pass 与 score 绑定**（true→1.0 / false→0.0），没有部分分——「判定为 NO」与「模型回答了乱码」在结果上不可区分，监控告警的分级要在调用侧另行处理；
- **feedback 恒为空串**——失败的「为什么」拿不到，归因要自己加评估器（§7）。

自建评估器时「结构化占位 + 裸答案协议」的组合可以直接抄——它把「提示词工程」与「结果解析」解耦成两个独立可测的部分，是 Spring AI 这个设计的精巧处。

### 2.6 动手实验：裁判多说一个字，判定就翻车

协议是严格的，值得亲手踩一遍。改 `runOnce` 里的 `request`（只动一处），跑两个变体，观察结果三行的变化：

- **变体 A（换无关回答）**：把 response 换成 `"今天的天气不错。"`。预期现象：`isPass = false`、`score = 0.0`——回答与上下文无关，裁判按协议答 NO。
- **变体 B（诱导裁判多说话）**：把 §2.7 的自定义提示词里「只回答 YES 或 NO,不要任何其他文字」改成「回答 YES 并用一句话说明理由」。多数模型会输出 `YES，因为……`——严格 strip 后整体比对不等于 `"yes"`，**尽管裁判实质认可，结果仍判 false**。预期现象：`isPass = false`、`score = 0.0`，且没有任何错误抛出——静默的 false，这正是 §2.5 三条结论里第一条的实操形态。

判定文本依赖模型的措辞习惯，但两个变体的判定方向是协议保证的：YES/NO 协议下解析只认裸 `yes`，其余一切（`YES.`、`yes!`、`YES, because...`）都落 false。正因为这个协议太「脆」，`score` 展现出它的第一重局限：

`score` 恒为 1.0/0.0 意味着「勉强相关」与「完全一致」得分相同——通过率指标对质量退化不敏感（95% → 93% 的退化里，可能混着大量「从完全一致滑向勉强相关」的用例）。两个缓解手段：门禁阈值之外**同时跟踪分数分布的移动**（需要连续分数则自建评估器，§7）；badcase 归因时用声明级核查拆细粒度（§3.4）。

### 2.7 自定义提示词

模型中文场景下默认英文提示词可用但不最优；或者需要更严的判定标准时，换提示词：

```java
import java.util.Map;
// Spring AI 2.0.0
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.evaluation.RelevancyEvaluator;
import org.springframework.ai.chat.prompt.PromptTemplate;

public class CustomPromptRelevancy {

    public RelevancyEvaluator build(ChatClient.Builder chatClientBuilder) {
        PromptTemplate template = new PromptTemplate("""
                判断以下回答是否与上下文信息一致。只回答 YES 或 NO,不要任何其他文字。

                问题:
                {query}

                回答:
                {response}

                上下文:
                {context}

                答案:
                """);
        return RelevancyEvaluator.builder()
                .chatClientBuilder(chatClientBuilder)
                .promptTemplate(template)   // 占位符名必须仍是 query/response/context
                .build();
    }
}
```

约束只有一条：**占位符名不能改**（`query`/`response`/`context` 是 `evaluate` 内部 `render` 时传入的固定键名，改了名 render 时直接缺变量报错）。判定标准的松紧、语言、输出协议都自由。

中文提示词的实测经验：判定标准的措辞比语言本身影响更大——「信息一致」换成「回答中的每个关键信息都能在上下文中找到依据」，裁判的宽严会明显变化。改提示词视同改评估标准：回归集历史结果作废，需要重建基线（§6.4）。

#### 合上书自查

裁判模型回答了 `"YES."`（多带一个句号），这次评估的 pass/score/feedback 各是什么？——pass=false、score=0.0、feedback=""；说出「解析是 strip 后整体 equalsIgnoreCase，多一个字都不行」，说明 §2.5 的协议你拿到了。


## 3. Demo 2：事实核查——回答是真的有据吗

> 本 demo 与 Demo 1 **共用同一工程**（`evaluation-demo`），增量演化：不新建工程、不动 pom，只往里加评估器。上一节你已经能用 RelevancyEvaluator，本节在它旁边放第二个评估器，让两者分工。

### 3.1 场景：一致不等于有据

Relevancy 判定的是「一致」，事实核查判定的是「支撑」——注意 Relevancy 判定的参照物是**上下文**而非「客观事实」：回答可以与检索片段完全一致但事实错误（语料本身错了，评估器照样判 pass）；反过来，回答引入了上下文没有的数字（幻觉），Relevancy 判 fail 而 FactChecking 能定位「哪个声明无支撑」。这就是两个评估器的分工边界：Relevancy 测「有没有依据」，FactChecking 测「依据是否支撑」——两者串联才能覆盖「依据充分且支撑回答」的完整链路。

### 3.2 forBespokeMinicheck 工厂：专用核查模型

`FactCheckingEvaluator` 判定「声明（claim）是否被文档（document）支撑」——本质上是一致性事实核查。工厂方法 `forBespokeMinicheck` 面向专用核查模型 **Bespoke-Minicheck**（Bespoke Labs 出品的 grounded factuality 检测模型，Ollama 可直接拉取，javadoc 引用其论文 MiniCheck——专门训练来核查 LLM 输出的幻觉，比通用 LLM 裁判更准更便宜）：

```java
// Spring AI 2.0.0
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.evaluation.FactCheckingEvaluator;

public class MinicheckDemo {

    public FactCheckingEvaluator build(ChatClient.Builder minicheckClientBuilder) {
        // Minicheck 模型自带核查指令,提示词只给裸的 document/claim 两段
        return FactCheckingEvaluator.forBespokeMinicheck(minicheckClientBuilder);
    }
}
```

`forBespokeMinicheck` 与默认构造的差异在提示词（源码实证）：默认版自带完整指令（"Evaluate whether or not the following claim is supported by the provided document. Respond with yes/no…"），Bespoke 版是**裸文本**——`Document: {document}` + `Claim: {claim}`，因为 Minicheck 模型内部已固化核查指令，多余的指令反而降低其精度。

### 3.3 通用 LLM 做核查：builder 与提示词替换

不依赖 Minicheck、用通用 LLM 做核查时，走 `builder` 显式配置：

```java
// Spring AI 2.0.0
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.evaluation.FactCheckingEvaluator;

public class GenericFactChecker {

    public FactCheckingEvaluator build(ChatClient.Builder judgeClientBuilder) {
        return FactCheckingEvaluator.builder(judgeClientBuilder)
                // 不传 evaluationPrompt 时用默认提示词;这里显式传 null 等价默认
                .chatClientBuilder(judgeClientBuilder)
                .evaluationPrompt(null)
                .build();
    }
}
```

`evaluationPrompt(String)` 接受完整提示词文本（占位符 `document`/`claim`），传 `null` 或不调用时回落到默认版。

**输出协议别改**：evaluate 内部只认裸 `yes`（忽略大小写），自定义提示词若让模型输出 `YES|理由` 这类复合格式，解析必然全 fail。要归因信息请走 §7 的自建评估器，内置两个的定位就是「裸判定」。

### 3.4 RAG 场景：dataList 评 document 支撑度

RAG 的核心质量问题是「回答的每个事实是否都能在检索片段中找到依据」——把回答当 claim、把检索片段当 document，核查 API 的两个参数正是这么对应的：`getResponseContent()` 填 `{claim}`、`doGetSupportingData(dataList)` 填 `{document}`。逐条核查：

```java
import java.util.List;
// Spring AI 2.0.0
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.evaluation.FactCheckingEvaluator;
import org.springframework.ai.document.Document;
import org.springframework.ai.evaluation.EvaluationRequest;
import org.springframework.ai.evaluation.EvaluationResponse;

public class RagFactCheckService {

    private final FactCheckingEvaluator factChecker;

    public RagFactCheckService(ChatClient.Builder judgeClientBuilder) {
        this.factChecker = FactCheckingEvaluator.forBespokeMinicheck(judgeClientBuilder);
    }

    /** 检索增强回答的事实核查:dataList 传入检索片段,机制上 document = 各片段 getText() 换行拼接 */
    public EvaluationResponse check(String question, List<Document> retrieved, String answer) {
        return factChecker.evaluate(new EvaluationRequest(question, retrieved, answer));
    }

    /** 逐条声明核查:把回答拆成单事实句,定位「哪一句」是幻觉(回答级核查只能知道「有不实」) */
    public boolean checkSingleClaim(List<Document> retrieved, String claim) {
        return factChecker.evaluate(new EvaluationRequest(retrieved, claim)).isPass();
    }
}
```

`doGetSupportingData` 的拼接语义决定了核查粒度：**多片段拼接成一个大 document**，Minicheck/LLM 判定「claim 是否被其中任何片段支撑」——这是「回答级」核查；`checkSingleClaim` 把回答拆成单句再核查是「声明级」，定位幻觉句子的精度更高，成本是评估调用量成倍增长（工程取舍见下表）。拆句的最小实现是按句号/问号正则切分再过滤短句——不必上句法分析；要紧的是**拆完的每句仍需上下文可判**，指代不清的句子（「它可以跨年」）要把前一句一并带上，否则裁判会因指代不明而误判。

| 核查粒度 | 评估调用量 | 定位精度 | 适用 |
|---------|-----------|---------|------|
| 回答级（整段回答一次核查） | 1× | 知道「有不实」 | CI 门禁、每日全量 |
| 段落级（按句号拆 3-5 条） | 3-5× | 定位到段 | 每周深度巡检 |
| 声明级（逐句核查） | 5-10× | 定位到句 | badcase 归因、医疗/金融高风险场景 |

粒度取舍落地成一句话：**回答级做 CI 门禁常态化，声明级做 badcase 归因定点深挖**。

### 3.5 边界：closed-book 不适用

javadoc 原文明确：该评估器核查的是「声明 vs 给定材料」，**不支持 closed-book 场景**（不给参考材料，考模型「裸知识」的准确性）。想测「模型自己知道什么」，这不是本文 API 的领地——走人工评测集或领域专家抽检。这条边界反过来也是提示：**给 FactCheckingEvaluator 的 dataList 必须真的含判定所需材料**——用「问题」当 document（而不是检索到的材料）去核查回答，评估器会判 fail，而且是真的 fail：没有材料支撑的回答本来就不该出现在 RAG 场景里。

#### 合上书自查

「回答与检索片段一字不差，但检索片段本身是错的」——Relevancy 与 FactChecking 各判什么？——都判 pass（错误源头在语料，不在回答链路）；这个案例说明「支撑度核查的上限是语料质量」，语料错了要修检索源而不是评估器。


## 4. Demo 3：换裁判——评估模型路由

> 本 demo 与 Demo 1 **共用同一工程**（`evaluation-demo`），增量演化：不改评估器代码，只给裁判单独配一个模型档位。

### 4.1 场景：评估天天跑，裁判必须便宜

先算一笔账：百条回归集 × PR 每日 10 次 × 每次 1 个评估调用 = 每天一千次裁判调用——这还只是 PR 级。评估成本随「团队迭代频率 × 回归集规模」复合增长，与生产调用量无关，所以裁判模型的价格档位是评估体系能否长期跑下去的第一决定因素。

评估器构造只依赖 `ChatClient.Builder`——这正是路由点：生产用旗舰模型，评估用便宜模型（或本地小模型），成本差一到两个数量级。评估调用量是生产调用量乘以回归集规模，模型档位必须分开：

```java
import org.springframework.ai.chat.client.ChatClient;
// Spring AI 2.0.0
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.chat.evaluation.RelevancyEvaluator;

public class JudgeModelRouting {

    /**
     * 评估裁判模型三原则:
     * 1. 便宜——评估调用量大,档位降一级(gpt-4o-mini / 本地 Ollama 模型);
     * 2. 温度 0——YES/NO 协议下温度不为 0 会引入判定抖动,回归集结果不可复现;
     * 3. 提示词遵循度高——解析是严格 strip 后 equalsIgnoreCase,啰嗦模型全判 fail。
     */
    public RelevancyEvaluator buildJudge(OpenAiChatModel judgeModel) {
        ChatClient.Builder judgeBuilder = ChatClient.builder(judgeModel)
                .defaultOptions(ChatOptions.builder()
                        .model("gpt-4o-mini")     // 评估专用档位,与生产模型解耦
                        .temperature(0.0)          // 判定确定性
                        .build());
        return RelevancyEvaluator.builder()
                .chatClientBuilder(judgeBuilder)
                .build();
    }
}
```

> ⚠ **实证注（2026-11-07，本地 jar javap + javac 编译实证，待裁定修订）**：上面代码块按原文保留，但**照抄编译不过**——`ChatClient.Builder` 的 `defaultOptions` 只有 `defaultOptions(ChatOptions.Builder)` 一个重载（javap 实证，`spring-ai-client-chat-2.0.0`，无 `defaultOptions(ChatOptions)`），实参传 `.build()` 出的成品 `ChatOptions` 会报「不兼容的类型: ChatOptions无法转换为Builder」。**最小修复 = 去掉 `.build()`，直接把 `ChatOptions.builder().model(...).temperature(0.0)` 这个 Builder 传进去**（修复形态已编译验证通过；与 CLAUDE.md「`prompt().options()` 收 Builder 不收成品」的 2.0 口径一致）。是否按此修订原代码块，待裁定。

`ChatOptions.Builder` 方法全量（javap 实证，`spring-ai-model`）——这张表回答"裁判 Builder 上能配哪些生成参数、各自的类型是什么"；本篇只动其中两个，其余保持默认：

| 方法 | 参数类型 | 本篇用法 |
|------|---------|---------|
| `model(String)` | `String` | 裁判档位降级（如 `gpt-4o-mini`），评估成本与生产解耦 |
| `temperature(Double)` | `Double` | `0.0` 保证判定可复现——YES/NO 解析协议下的硬要求（§2.5） |
| `topP(Double)` / `topK(Integer)` | `Double` / `Integer` | 采样参数，评估场景保持默认 |
| `maxTokens(Integer)` | `Integer` | 需要限制裁判输出长度时可用（二值协议下输出极短，一般不必配） |
| `frequencyPenalty(Double)` / `presencePenalty(Double)` | `Double` | 评估场景保持默认 |
| `stopSequences(List<String>)` | `List<String>` | 评估场景保持默认 |
| `combineWith(ChatOptions.Builder<?>)` | `ChatOptions.Builder<?>` | 合并两组选项（框架内部合并默认选项与运行时选项的机制） |
| `build()` | — | 产出不可变 `ChatOptions` |

各参数的完整语义与生效优先级见 [教程 00-Agent基础与核心/02-ChatClient与对话模型]——本篇聚焦它们在"裁判模型路由"里的两个关键取值。

裁判模型的**能力下限**也要守住：太小的模型会丢失长文档的关键信息（核查提示词的 document 段被截断而不自知），表现为「长上下文用例全 fail」。选型时用回归集里最长的上下文跑一遍通读性验证，再上线守门。

三原则的优先级：**温度 0 与遵循度是硬性的**（违反直接导致门禁不可用），价格是弹性的（按预算选档）——顺序不要倒。

### 4.2 本地化路线：Ollama 上的 Minicheck

本地化路线：`forBespokeMinicheck` + Ollama 拉取 `bespoke-minicheck` 模型（javadoc 推荐的组合），评估调用零 API 成本，只付推理硬件——badcase 回归集上千条时，这是成本曲线的转折点。

本地裁判的接线方式与远程完全一致——Ollama 的 OpenAI 兼容端点配一个独立 `ChatModel` Bean（`base-url` 指向 `${OLLAMA_BASE_URL:http://localhost:11434}`），`ChatClient.builder(ollamaModel)` 传给 `forBespokeMinicheck` 即可；评估器代码零改动，换裁判只是换 Bean。CI 环境没有 GPU 时裁判退回远程小模型，环境变量切换，门禁逻辑不变。

### 4.3 裁判偏差治理

裁判模型的系统性偏差要放进设计：

- **位置偏差**：prompt 里靠前/靠后的内容权重更高——核查提示词里 document 在 claim 之前是合理顺序；
- **宽严漂移**：同一个裁判模型换小版本，宽严可能变化——所以 §6.4 的报告必须绑定裁判模型版本；
- **自评偏差**：让生成模型自评普遍偏宽——裁判与生产必须是不同模型。

定期用人工标注的小样本校准裁判（人工判 50 条 vs 裁判判 50 条，一致率低于 90% 就要重训提示词或换裁判）。

#### 合上书自查

为什么裁判与生产必须是两个不同模型？——不只是省钱：让生成模型自评普遍偏宽（自评偏差），门禁会系统性放水；说出「自评偏差」这个词，说明 §4.3 你拿到了。


## 5. Demo 4：评估进测试栈——JUnit 与 WebFlux 两层测法

> 本 demo 与 Demo 1 **共用同一工程**（`evaluation-demo`），增量演化：新增 `src/test` 下的测试代码与 test 依赖。被测对象接你自己的回答链路——评估测试的断言对象是**评估结果**（isPass），被测对象是**你的回答链路**（检索 → 组装 → 生成）。

### 5.1 先明确测什么：三层覆盖与单层落点

完整覆盖需要三层——**链路层**（端到端回答是否可接受，§5.3 的 WebTestClient 测法）、**检索层**（片段是否支撑回答，FactChecking）、**生成层**（同样片段下回答是否忠实，Relevancy）。单元测试里通常只跑其中一层，全量组合留给 §6 的批量 Runner。

### 5.2 JUnit 5：评估即断言

```java
import java.util.List;
import org.junit.jupiter.api.Test;
// Spring AI 2.0.0
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.evaluation.RelevancyEvaluator;
import org.springframework.ai.document.Document;
import org.springframework.ai.evaluation.EvaluationRequest;
import org.springframework.ai.evaluation.EvaluationResponse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 相关性评估测试:评估模型真实调用,属集成测试范畴,
 * 用 @Tag("evaluation") 隔离,CI 中单独阶段执行(§6.2)。
 */
class FaqRelevancyTest {

    @Test
    @org.junit.jupiter.api.Tag("evaluation")
    void answerShouldBeRelevantToRetrievedContext(ChatClient.Builder judgeBuilder) {
        RelevancyEvaluator evaluator = RelevancyEvaluator.builder()
                .chatClientBuilder(judgeBuilder)
                .build();

        EvaluationResponse response = evaluator.evaluate(new EvaluationRequest(
                "年假有几天?",
                List.of(new Document("正式员工每年享有 15 天带薪年假,可分两次使用。")),
                "您每年有 15 天带薪年假。"));

        assertTrue(response.isPass(), "回答应与检索上下文一致");
    }
}
```

> ⚠ **实证注（2026-11-07，spring-test/spring-beans 7.0.8 sources 实证，待裁定修订）**：上面代码块按原文保留，但**照抄运行会失败**——测试方法参数 `ChatClient.Builder judgeBuilder` 是裸参数（无注解），而 `SpringExtension.supportsParameter` 对测试**方法**参数只认 `@Autowired`/`@Qualifier`/`@Value` 注解（`ParameterResolutionDelegate.isAutowirable` 源码实证）；`@TestConstructor` 的 `@Target` 只有 `TYPE`，管的是**构造器**注入，救不了方法参数。运行时报 `ParameterResolutionException`。**最小修复 = 参数上加 `@Autowired`**（或改为字段/构造器注入）。是否按此修订原代码块，待裁定。

`@Tag("evaluation")` 是测试分层的挂点：评估测试真实调用裁判模型（慢、有成本、可能抖动），与秒级单测分开跑——`mvn test -Dgroups=!evaluation` 日常快速回路，`-Dgroups=evaluation` 进评估阶段。

这段测试还有两个工程细节：评估器构造放在测试方法内而不是 `@BeforeEach`（裁判 Builder 由 Spring 注入，构造成本可忽略，方法内构造让每个用例的依赖一目了然）；断言消息带上下文描述（`"回答应与检索上下文一致"`）——CI 失败邮件里没有这句，定位就要翻代码。

进阶形态是 `@ParameterizedTest` + CSV 数据源批量跑（`@CsvFileSource` 直接吃 CSV 用例集，同一判定逻辑跑一批用例），但注意参数化是「每条用例独立计失败」语义，与门禁「通过率聚合」语义不同——门禁要的是聚合判定，用 §6.2 的聚合测试更贴切。

### 5.3 WebFlux 服务：StepVerifier 与 WebTestClient

检索服务是响应式的（`Mono<String>`），测试时把评估断言接进 Reactor 测试流（需 `reactor-test` 依赖，`test` scope；本 demo 的被测端点 `GET /ask` 是你自己回答链路的入口——没有它就先拿工程里已有的任一问答端点替换 `uri`）：

```java
import java.util.List;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;
// Spring AI 2.0.0
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.evaluation.RelevancyEvaluator;
import org.springframework.ai.document.Document;
import org.springframework.ai.evaluation.EvaluationRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.reactive.server.WebTestClient;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 两种测法:
 * A. WebTestClient 断言 HTTP 层(状态码 + 非空);
 * B. StepVerifier 断言 Mono 内容,再接评估器断言语义层。
 * reactor-test 为 test scope 依赖(reactor-bom 管理)。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class RetrievalChatEndpointTest {

    @Autowired
    private WebTestClient webTestClient;

    @Autowired
    private ChatClient.Builder judgeBuilder;

    @Test
    @org.junit.jupiter.api.Tag("evaluation")
    void endpointShouldReturnRelevantAnswer() {
        // A. HTTP 层
        String answer = webTestClient.get()
                .uri(uri -> uri.path("/ask").queryParam("q", "年假政策").build())
                .header("X-Tenant-Id", "t-1001")
                .exchange()
                .expectStatus().isOk()
                .expectBody(String.class)
                .returnResult()
                .getResponseBody();

        // B. 语义层:回答对「15 天年假」这条知识的相关性
        StepVerifier.create(Mono.just(answer))
                .assertNext(text -> {
                    RelevancyEvaluator evaluator = RelevancyEvaluator.builder()
                            .chatClientBuilder(judgeBuilder)
                            .build();
                    org.springframework.ai.evaluation.EvaluationResponse evaluation = evaluator.evaluate(
                            new EvaluationRequest(
                                    "年假政策",
                                    List.of(new Document("正式员工每年享有 15 天带薪年假。")),
                                    text));
                    assertTrue(evaluation.isPass(), "回答应与知识库事实一致");
                })
                .verifyComplete();
    }
}
```

这段测试的分层值得留意：HTTP 层断言（状态码、租户头、响应体）与语义层断言（评估器 isPass）是两种性质的检查——前者失败是代码坏了，后者失败可能是质量问题或裁判抖动。测试报告里把两类失败分开呈现，值班的同学才能快速分诊。另外 `@Tag("evaluation")` 让这层断言可以被排除出日常回路——语义层慢且抖，只在评估阶段跑。

### 5.4 稳定性：两层非确定性的治理

评估测试的「偶发红」比功能测试的偶发红危害更大——它消耗的是团队对门禁的信任，信任一丢，大家就开始「手动重跑跳过」，门禁名存实亡。

评估链路是「模型评模型」，两层非确定性叠加：被测系统输出在变，裁判判定也在变。三个稳定化手段：

1. **评估模型 temperature=0**（§4.1 已配置）；
2. **关键路径加重复评估投票**：同一用例评 3 次取多数，成本 ×3 但消除偶发翻转，只对门禁级用例启用；
3. **回归集版本化**：评估结果与回归集、评估模型版本绑定存档——回归失败时能回答「是代码坏了还是裁判变了」。

数据管理上，评估产生的中间数据（每次判定的裁判原始输出）按用例留存 90 天——归因争议时的仲裁依据，过期清理与业务日志同策略。超时与幂等：评估调用给明确超时（裁判模型 hang 住会让 CI 卡死，60 秒足够）；评估本身无副作用可安全重跑，但**门禁失败不要自动重跑**（§8 反模式）——重跑到通过只会掩盖真实退化。


## 6. Demo 5：企业级四件套——回归集、门禁、Runner、指标化

> 本 demo 与 Demo 1 **共用同一工程**（`evaluation-demo`），增量演化：新增 `src/test/resources` 下的回归集文件与 `target/evaluation` 报告目录（构建产物），评估动作从「测试方法里的一条断言」升级为「可持续运营的质量管线」。四个样例分别对应 §1.3 闭环图里的四个节点。

### 6.1 样例①：badcase 回归集管理

回归集的载体选 JSONL（一行一用例，diff 友好、Git 管理）。每条记录**录制回答**（answer）——门禁跑的是「评估器对既有问答对的判定」，不重新生成回答，这样门禁测的是评估链路本身的回归，时长与成本可控：

```json
{"id":"bc-2026-0812-01","question":"年假可以休到明年吗?","answer":"年假不可跨年,需在次年 3 月 31 日前休完。","contexts":["年假有效期至次年 3 月 31 日。"],"source":"线上反馈","addedAt":"2026-08-12"}
```

```java
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * badcase 回归集加载器:JSONL → 用例列表。
 * 线上 badcase 由运营台导出为同格式,追加进回归集文件(Git PR 评审),
 * 每次 PR 合入都意味着「这个问题永远不会再坏」。
 */
public class RegressionSetLoader {

    public record BadCase(String id, String question, String answer,
                          List<String> contexts, String source, String addedAt) {}

    private final ObjectMapper mapper = new ObjectMapper();

    public List<BadCase> load(Path jsonlFile) throws java.io.IOException {
        List<BadCase> cases = new ArrayList<>();
        for (String line : Files.readAllLines(jsonlFile)) {
            if (line.isBlank() || line.startsWith("#")) {
                continue;   // 注释行:用例禁用标记
            }
            cases.add(mapper.readValue(line, BadCase.class));
        }
        return cases;
    }
}
```

> ⚠ **技术疑点注（2026-11-07，待裁定）**：加载器用的是 Jackson 2 的 `com.fasterxml.jackson.databind.ObjectMapper`（本仓 2.22.1 jar 存在，编译通过），而本仓 Boot 4.1.0 基线的主流用法是 Jackson 3 的 `tools.jackson.databind.ObjectMapper`（见 demo04 `JsonUtils.java` 实码）。两者 API 在此处兼容（`readValue(String, Class)` 均有），按团队 Jackson 全局配置决定即可——是否统一为 Jackson 3 写法，待裁定。

JSONL 文件入 Git，追加用例走 PR 评审。评审时要回答两个问题：

- **这条 badcase 线上发生了几次**——频次决定收录优先级；
- **修复它的改动是否已上线**——未修复的用例加注释标记，不进门禁分母。

JSONL 文件头用注释行记录数据集版本与变更摘要（loader 已支持 `#` 注释行跳过）。加载器的职责刻意保持最小（读文件 → 反序列化），校验、评估、报告都留给下游——回归集格式演进时只动这个 record 和 JSONL,一处变更。`ObjectMapper` 注册 `DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES` 的禁用可让旧代码读新格式文件（向后兼容），按团队 Jackson 全局配置决定。

回归集的字段会随评估体系演进：起步只要 question/answer/contexts 三件套；接入归因后加 `failureCategory`（检索失败/生成幻觉/口径不符）；接入基线对比后加 `minPassRate`（用例级阈值——高风险用例单条不过就门禁失败，普通用例看整体通过率）。

回归集的**规模纪律**：单次评估跑全量集的时长与费用线性增长，控制在 CI 可接受范围内（百级），线上 badcase 优先级高于合成用例——真实失败模式的价值密度最高。更系统的评估集构建方法论见 [教程 15-架构师进阶/10-自我反思与Agent评估]。

### 6.2 样例②：评估门禁进 CI

门禁的本质：**发布流程里插入一道「通过率 ≥ 阈值」的自动判定**。分级设计避免「一刀切全量」把 PR 拖到小时级：

| 门禁级别 | 触发时机 | 用例集 | 阈值 | 预算 |
|---------|---------|--------|------|------|
| PR 快速门禁 | 每次 PR | 核心回归集（高风险 50–150 条；样本量判读见 §6.5） | 整体 ≥ 95% 且高风险单条必过 | 2-3 分钟 |
| 每日全量 | 定时任务 | 全量回归集 | 整体 ≥ 95% | 小时级 |
| 发布前声明级核查 | 发版前 | 全量 + 逐句 FactChecking | 单条声明级不通过即阻断 | 按需 |

门禁测试不需要 Web 环境——它只依赖裁判 Builder 与回归集文件，`@SpringBootTest` 是为了注入 ChatClient.Builder。代码形态：

```java
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
// Spring AI 2.0.0
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.evaluation.RelevancyEvaluator;
import org.springframework.ai.evaluation.EvaluationRequest;
import org.springframework.ai.evaluation.EvaluationResponse;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 评估门禁测试:mvn test -Dgroups=evaluation 触发;
 * CI 中 PR 必跑,通过率低于阈值即失败阻断合并。
 * 回归集录制的 answer 直接参与评估(不重新生成),时长成本可控。
 */
@Tag("evaluation")
@SpringBootTest
class ReleaseGateTest {

    private static final double PASS_RATE_THRESHOLD =
            Double.parseDouble(System.getenv().getOrDefault("EVAL_PASS_RATE", "0.95"));

    @Autowired
    private ChatClient.Builder judgeBuilder;

    @Test
    void regressionSetShouldPass() throws Exception {
        RegressionSetLoader loader = new RegressionSetLoader();
        List<RegressionSetLoader.BadCase> cases =
                loader.load(Path.of("src/test/resources/badcase-regression.jsonl"));

        RelevancyEvaluator evaluator = RelevancyEvaluator.builder()
                .chatClientBuilder(judgeBuilder)
                .build();

        long passed = cases.stream()
                .map(c -> evaluator.evaluate(
                        new EvaluationRequest(c.question(), c.contexts(), c.answer())))
                .filter(EvaluationResponse::isPass)
                .count();
        double rate = (double) passed / cases.size();
        assertTrue(rate >= PASS_RATE_THRESHOLD,
                () -> "评估门禁失败:通过率 " + rate + " 低于阈值 " + PASS_RATE_THRESHOLD
                        + "(" + (cases.size() - passed) + "/" + cases.size() + " 条未通过)");
    }
}
```

> ⚠ **实证注（2026-11-07，javac 本地编译实证，待裁定修订）**：上面代码块按原文保留，但**照抄编译不过**——`BadCase.contexts()` 是 `List<String>`，而 `EvaluationRequest` 的三参构造器第二参是 `List<Document>`（javap 实证签名），javac 报「不兼容的类型: List<String>无法转换为List<Document>」。**最小修复 = 评估前把 contexts 转 Document**：`List<org.springframework.ai.document.Document> docs = c.contexts().stream().map(Document::new).toList();` 再传 `docs`（`Document(String)` 单参构造器 javap 实证存在，修复形态已编译验证通过）。是否按此修订原代码块，待裁定。

门禁失败后的动作流要预定义：失败清单自动贴回 PR 评论（哪条用例、什么问题、通过率变化）；连续两次同因失败升级为 issue 而非仅评论——「评估失败」与「测试失败」在研发流程里应当同级。

CI 里这道门禁的位置与回环，一张图看全：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    subgraph CI门禁流程["CI 评估门禁流程"]
        C1["PR 提交<br/>(改 Prompt/模型/检索参数)"] --> C2["单测 + 编译<br/>(快速反馈)"]
        C2 --> C3["评估门禁阶段<br/>mvn test -Dgroups=evaluation"]
        C3 --> C4{"通过率 ≥ 0.95?"}
        C4 -->|"是"| C5["放行合并<br/>记录评估基线"]
        C4 -->|"否"| C6["阻断 + 失败用例清单<br/>反馈到 PR 评审"]
        C6 --> C7["修复后重跑"] --> C3
        C5 --> C8["每日全量评估<br/>(大回归集 + 声明级核查)"]
        C8 --> C9{"全量通过?"}
        C9 -->|"否"| C10["告警 + 自动建 issue<br/>badcase 入回归集"]
    end

    style CI门禁流程 fill:#e3f2fd
```

图上要读出的三件事：**门禁是独立阶段**（在单测之后、合并之前，用 `-Dgroups=evaluation` 单独触发，不拖慢日常回路）；**不过闸的两条出路**（修代码重跑，或确认是裁判抖动后人工复核）；**过闸不是终点**（每日全量与声明级核查继续守，发现的问题回流成新 badcase——§1.3 飞轮的「喂料」口）。

### 6.3 样例③：批量评估数据集 Runner

百级以上数据集需要并发、进度与成本控制。轻量实现（`ExecutorService` 固定并发，评估模型 QPS 配额对齐）：

```java
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
// Spring AI 2.0.0
import org.springframework.ai.chat.evaluation.RelevancyEvaluator;
import org.springframework.ai.evaluation.EvaluationRequest;
import org.springframework.ai.evaluation.EvaluationResponse;

/**
 * 批量评估 Runner:固定并发(对齐评估模型限流),进度可观测,逐条落结果。
 * 评估调用是 IO 密集型,并发数按评估模型 QPS 配额设置(如配额 60 RPM → 并发 2-4)。
 */
public class BatchEvaluationRunner {

    private final RelevancyEvaluator evaluator;
    private final int concurrency;
    private final AtomicInteger done = new AtomicInteger();

    public BatchEvaluationRunner(RelevancyEvaluator evaluator, int concurrency) {
        this.evaluator = evaluator;
        this.concurrency = concurrency;
    }

    public record CaseInput(String id, String question, List<String> contexts, String answer) {}

    public record CaseResult(String id, boolean pass, String error) {}

    public List<CaseResult> run(List<CaseInput> cases) {
        ExecutorService pool = Executors.newFixedThreadPool(concurrency);
        try {
            List<CompletableFuture<CaseResult>> futures = cases.stream()
                    .map(c -> CompletableFuture.supplyAsync(() -> evaluateOne(c, cases.size()), pool))
                    .toList();
            return futures.stream().map(CompletableFuture::join).toList();
        }
        finally {
            pool.shutdown();
        }
    }

    private CaseResult evaluateOne(CaseInput c, int total) {
        try {
            EvaluationResponse r = evaluator.evaluate(
                    new EvaluationRequest(c.question(), c.contexts(), c.answer()));
            System.out.printf("[%d/%d] %s -> %s%n", done.incrementAndGet(), total, c.id(), r.isPass());
            return new CaseResult(c.id(), r.isPass(), null);
        }
        catch (Exception e) {
            System.out.printf("[%d/%d] %s -> ERROR: %s%n", done.incrementAndGet(), total, c.id(), e.getMessage());
            return new CaseResult(c.id(), false, e.getMessage());
        }
    }
}
```

> ⚠ **实证注（2026-11-07，javac 本地编译实证，待裁定修订）**：与 §6.2 同一处类型问题——`CaseInput.contexts` 是 `List<String>`，`evaluateOne` 里直接传给 `EvaluationRequest` 的 `List<Document>` 参数，javac 报「不兼容的类型」。**最小修复同款**：`List<org.springframework.ai.document.Document> docs = c.contexts().stream().map(Document::new).toList();` 再传 `docs`（已编译验证通过）。是否按此修订原代码块，待裁定。

评估调用异常（限流 429、超时）按「不通过 + error」记录而不是中断整批——门禁宁可误报也不漏报，错误用例人工复核后决定是否重跑。

Runner 的几个工程决策逐条说清：

- **与报告解耦**：`run()` 返回的 `List<CaseResult>` 就是 §6.4 Reporter 的报告输入,两个类之间用 record 解耦,测试 Runner 不需要真的跑评估（mock evaluator 即可）。
- **并发参数的推导**：评估模型限流 60 RPM 时，固定并发 2（每请求约 2 秒 → 每并发 30 RPM → 两并发 60 RPM 正好贴线）；并发超限只会换来 429 与重试浪费。
- **万级规模的分片调度**：Runner 上面再加一层——按用例 ID 哈希分片，多个 CI 任务各领一片并行跑，结果按片落盘后汇总——单任务时长压在 CI 平台的超时限制内，总时长由分片数决定；分片大小与断点续跑对齐（§6.1 的水位思路复用）。
- **响应式变体**：`ExecutorService` 换成响应式 `Flux.fromIterable(cases).flatMap(this::evaluateOne, concurrency)` 可以少占线程，语义等价——取决于团队技术栈统一性。

### 6.4 样例④：评估结果指标化与报告落盘

评估不做指标化就只是「跑过的测试」，做了指标化才是「质量水位」——前者回答「这次过没过」，后者回答「质量在往哪走」。评估结果进 Micrometer（监控大盘联动发布事件）+ JSON 报告归档（跨版本对比基线）：

```java
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import io.micrometer.core.instrument.MeterRegistry;
// Spring AI 2.0.0
import org.springframework.stereotype.Component;

/**
 * 评估报告:指标进 Micrometer + JSON 落盘归档。
 * gauge 记录最新通过率,counter 记录历次门禁结果——大盘上「发布」与「通过率」两条曲线叠看。
 */
@Component
public class EvaluationReporter {

    private final MeterRegistry registry;

    public EvaluationReporter(MeterRegistry registry) {
        this.registry = registry;
    }

    public void report(List<BatchEvaluationRunner.CaseResult> results, String datasetVersion) {
        long passed = results.stream().filter(BatchEvaluationRunner.CaseResult::pass).count();
        double rate = results.isEmpty() ? 0.0 : (double) passed / results.size();

        registry.gauge("ai.evaluation.pass.rate", rate);   // 当前通过率:大盘曲线与发布事件叠加分析
        registry.counter("ai.evaluation.passed", "dataset", datasetVersion).increment(passed);
        registry.counter("ai.evaluation.failed", "dataset", datasetVersion).increment(results.size() - passed);

        String json = "{\"dataset\":\"" + datasetVersion
                + "\",\"total\":" + results.size()
                + ",\"passed\":" + passed
                + ",\"passRate\":" + rate + "}";
        try {
            Files.createDirectories(Path.of("target/evaluation"));
            Files.writeString(Path.of("target/evaluation/report-" + datasetVersion + ".json"),
                    json, StandardCharsets.UTF_8);
        }
        catch (Exception e) {
            throw new IllegalStateException("评估报告落盘失败", e);
        }
    }
}
```

> ⚠ **规范冲突注（2026-11-07，待裁定）**：上面代码块按原文保留，但其中 `String json = "{\"dataset\":...}` 的**手写 JSON 字符串拼接**违反本仓 CLAUDE.md 铁律 8「禁止代码中出现任何手写 JSON 字符串——一律 record 实体 + Jackson 序列化」。正解方向：定义 report record（dataset/total/passed/passRate 四字段），由 `ObjectMapper` 序列化产出同形 JSON（线格式不变、生成方式变）。是否按铁律 8 修订原代码块，待裁定。

指标化后的进阶玩法：把 `ai.evaluation.pass.rate` 与发布流水线联动——发布后通过率跌穿基线自动回滚告警，评估从「发布前门禁」扩展为「发布后监控」（完整在线评估闭环见 [教程 15-架构师进阶/15-数据飞轮与持续改进]）。

报告的三个消费方各有取用方式：CI 门禁读 JSON 判成败；工程负责人看 Micrometer 大盘趋势（周环比）；badcase 归因时按 `id` 反查原始裁判输出——所以 JSON 报告里除汇总数外还应附带失败用例的 id 清单（示例从简，生产版加上 `"failedIds":[...]` 字段）。

**基线漂移**是长期运营的必然：裁判模型升级、回归集扩充都会让通过率跳变。对策是报告归档时同时记录「数据集版本 + 裁判模型版本 + 被测版本」三元组，对比只在同前缀下进行；裁判升级后先对旧回归集全量重评建立新基线，再继续守门——否则新裁判对老用例判得更严，门禁会莫名其妙全红。

### 6.5 通过率的统计判读：50 条用例上的 3pp 只是噪声

§6.2 的门禁写成"通过率 ≥ 95%"，但**通过率是有限样本上的估计值，不是系统真值**。50 条用例跑出 47 条通过（94.0%），并不等于"真实通过率 94%"——换一批同分布用例，结果可能在 84%～98% 之间波动。不做这层判读，门禁会陷入两种失效：**该拦的退化拦不住**（3pp 波动被当成正常抖动），**不该拦的波动天天拦**（团队开始手动重跑）。

用二项分布的 Wilson 置信区间看典型样本量（95% 置信水平）：

| 样本量 | 观测通过率 | 95% 置信区间 | 区间宽度 | 能分辨的退化量级 |
|--------|-----------|-------------|---------|----------------|
| 50 | 47/50 = 94.0% | 83.8% – 97.9% | 14.1pp | 只有 >10pp 的塌方可靠 |
| 50 | 48/50 = 96.0% | 86.5% – 98.9% | 12.4pp | 同上 |
| 100 | 95/100 = 95.0% | 88.8% – 97.8% | 9.0pp | 约 8pp 以上 |
| 200 | 190/200 = 95.0% | 91.0% – 97.3% | 6.2pp | 约 5pp 以上 |
| 500 | 475/500 = 95.0% | 92.7% – 96.6% | 3.9pp | 约 3pp 以上 |

粗略公式：要把置信区间半宽压到 `h`（如 3pp = 0.03），在 `p≈0.95` 时需要 `n ≈ 1.96² × p(1-p) / h² ≈ 200` 条；压到 2pp 约 460 条。**结论先摆在这里：用 50 条用例守 95% 门禁，3pp 的"退化"没有任何统计意义；要么把核心集扩到 150–200 条，要么把判据从"点估计 ≥ 阈值"改成"无单条回归 + 置信下界不低于基线噪声带"。**

门禁设计的三条可操作规则：

1. **看下界，不看点估计**：以 Wilson 下界与阈值比较（如 50 条集 48 过、下界 86.5%，就不该宣称"达到 95%"）。或者设置**回归带**：新版本点估计低于旧版本超过 `2×区间半宽` 才判失败，否则记为"观察"。
2. **同集用配对检验，不要比两个独立比例**：新旧版本跑同一批用例，按"通过/失败"配对，只统计**不一致的用例**（新过旧不过 `b`、旧过新不过 `c`），用 McNemar 检验：`χ² = (|b-c|-1)² / (b+c)`，`χ² > 3.84` 才在 0.05 水平显著。50 条集里 `b=3, c=0` 远不足以证明退化——这正是"逐条对比"比"两个百分比相减"更可靠的原因。
3. **按类别分层，不只看总分**：总分 95% 可能掩盖"表格类 60%、普通文本 98%"。每个类别单独算通过率与样本量；小类别（<30 条）只做观察项，不设硬门禁，但**任何类别出现连续 3 条回归**都要人工复核——这是 badcase 密度最高的地方。

**错误用例不算"质量失败"但要单独记账**：裁判超时、429、JSON 解析失败产生的 `error` 若混进分母当 fail，会同时放大方差与误判（一次裁判服务抖动能让 50 条集掉 4pp）。正确做法是三类结果分开统计：

- `pass`——正常通过；
- `quality-fail`——质量不达标，不自动重试（§8 反模式）；
- `infra-error`——裁判超时/429/解析失败，可安全重跑（评估无副作用）。

门禁分母只算 `pass + quality-fail`，并单独监控 `infra-error` 比例（>5% 说明裁判链路本身不稳定，先修基础设施再谈质量）。

> 实践建议：PR 快速门禁的用例集不要停在 50 条。50 条适合"冒烟"（发现 >10pp 的塌方），150–200 条才配得上"3pp 级别"的发布门禁；两者可以并存——冒烟 2 分钟必跑，统计门禁在合并队列/夜间跑。别用一个小样本既当冒烟又当统计门禁，两种用途对样本量的要求差一个数量级。

### 6.6 评估集本身的健康度：重复、泄漏与难度漂移

统计判读假设"用例是独立同分布的样本"。真实回归集经常不满足这个假设，于是门禁数字看着漂亮、实际失效。上线前对评估集做四项体检：

| 体检项 | 症状 | 处理 |
|--------|------|------|
| **近似重复** | 同一问题换几种问法重复收录，50 条集实际只有 30 个独立样本 | 按归一化问题文本 + 问句向量聚类（相似度 > 0.95 视为重复），每簇只留一条代表；重复会让有效样本量下降、置信区间比 §6.5 算的更宽 |
| **用例泄漏** | 回归集题目出现在 System Prompt 的示例、few-shot、或训练数据里 | 评估题与提示词示例分库管理；建一个 holdout 集（不参与任何调优），只用于发布前终审 |
| **难度漂移** | 某批用例连续半年 100% 通过 | 用例已经"过期"——要么退休，要么升难度；健康集应保留 20%–30% 的"已知难例"，否则通过率失去区分度 |
| **分布漂移** | 回归集全是文档问答，线上 40% 是多轮追问 | 每季度从线上采样补充到回归集（脱敏后），并按类别维护占比表；门禁同时看"类别内通过率"和"类别占比" |

**评估集也要版本化**：`datasetVersion` 不只是文件名后缀，它必须能回答"这条用例哪来的、什么时候加的、为什么加"。最小字段集 = `id` + 来源（线上 badcase / 合成 / 人工设计）+ 添加日期 + 类别 + 难度 + 最近一次通过/失败记录。§6.4 的报告三元组（数据集版本 + 裁判模型版本 + 被测版本）里的第一项，指的就是这份可追溯的版本，而不是随便打的时间戳。

一句话：**门禁的可信度 = 用例的独立样本量 × 用例与线上的分布一致性**。两个因子任一塌了，95% 这个数字就只是装饰。

#### 合上书自查

门禁通过率 96% → 94%（50 条集），能宣布"质量退化、阻断合并"吗？——不能：50 条集的 95% 置信区间宽达 12-14pp，2pp 波动是噪声；按 §6.5 的判据应看 Wilson 下界与配对检验，或扩样本量。说出「3pp 在 50 条集上没有统计意义」，说明这节你拿到了。


## 7. 自定义 Evaluator：扩展契约

什么时候该自建：内置二值判定已经跑通门禁、但 badcase 归因持续需要「为什么不过」的答案；或者业务需要领域化判定标准（客服话术合规、代码答案可编译性）。**不要**在第一周就自建——没有回归集与门禁基线，自定义评估器连「它自己准不准」都无法验证。

内置评估器是二值判定（score 恒 0/1、feedback 恒空）。需要连续分数或归因时，实现 `Evaluator` 接口自建——契约很小，重点在输出协议的设计：

```java
import java.util.Map;
// Spring AI 2.0.0
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.evaluation.EvaluationRequest;
import org.springframework.ai.evaluation.EvaluationResponse;
import org.springframework.ai.evaluation.Evaluator;

/**
 * 结构化反馈评估器:让裁判模型输出 JSON(分数+理由),
 * 解析后填进 score/feedback——比内置二值判定多出归因能力。
 * 裁判模型 temperature=0;JSON 解析失败视为不通过(宁严勿漏)。
 */
public class StructuredFeedbackEvaluator implements Evaluator {

    private final ChatClient.Builder judgeBuilder;

    public StructuredFeedbackEvaluator(ChatClient.Builder judgeBuilder) {
        this.judgeBuilder = judgeBuilder;
    }

    @Override
    public EvaluationResponse evaluate(EvaluationRequest request) {
        String prompt = """
                评估回答质量(相关性、准确性、完整性,各 1-5 分)。
                只输出 JSON,格式:{"score":0到1的小数,"feedback":"一句话理由"}

                问题:
                %s

                回答:
                %s
                """.formatted(request.getUserText(), request.getResponseContent());

        String output = this.judgeBuilder.build().prompt().user(prompt).call().content();
        try {
            String json = output.substring(output.indexOf('{'), output.lastIndexOf('}') + 1);
            double score = Double.parseDouble(json.replaceAll(".*\"score\":\\s*([0-9.]+).*", "$1"));
            String feedback = json.replaceAll(".*\"feedback\":\\s*\"([^\"]+)\".*", "$1");
            return new EvaluationResponse(score >= 0.7, (float) score, feedback, Map.of());
        }
        catch (Exception e) {
            return new EvaluationResponse(false, 0f, "裁判输出解析失败: " + output, Map.of());
        }
    }
}
```

分数阈值（示例里 0.7）是业务决策不是技术常量：先跑一批历史真实问答看分数分布，取「明显好」与「明显差」的分界——拍脑袋的阈值连裁判自己都不服。两个实现注意点：

- **宽松截断**：JSON 提取用「首 `{` 到末 `}`」——裁判模型偶尔在 JSON 前后带说明文字，宽松截断比严格解析存活率高；
- **解析失败判不通过**：解析失败统一判不通过并保留原始输出进 feedback——**静默吞掉解析失败会让门禁在裁判输出格式漂移时虚假通过**。

自定义评估器与内置的两个共用一套契约——§6 的 Runner、门禁、指标化全部无差别适用。评估器的「产品化」路径：先用内置两个跑通门禁，badcase 归因需求出现后再上结构化自建版。

多评估器组合（相关性 + 事实核查串联）是一个天然的自建方向——实现 `Evaluator`，内部委托两个评估器，全部通过才 pass，`metadata` 里带各自结果便于归因。这正是 §1.3 飞轮图中「批量评估 Runner: Relevancy + FactChecking」的落地形态。


## 8. 反模式清单

| 反模式 | 症状 | 正解 |
|--------|------|------|
| 用生产模型做裁判 | 评估费用超过生产调用 | 裁判模型降档 + Ollama 本地 Minicheck（§4.1） |
| 裁判模型温度不为 0 | 同一回归集两次结果不同，门禁形同虚设 | temperature=0 + 门禁级用例三投票（§5.4） |
| 只测回答不测检索 | 检索退化了才知道（回答差但根因在上下文） | Relevancy + FactChecking 双评估器分工（§2/§3） |
| 回归集只进不出 | 集越来越肥，评估时长与费用失控 | 定期清理：连过 N 次的低价值用例降级到每日集 |
| 评估失败直接重试到通过 | 门禁被「重试」击穿 | 失败记录 error 人工复核，不自动重试（§6.3） |
| 评估结果不归档 | 回归失败分不清「代码坏了」还是「裁判变了」 | 报告按数据集+模型版本落盘（§6.4） |
| 问题文本直接当 document 核查 | 全部判 fail 且是真 fail（无材料支撑） | dataList 传检索片段而非问题（§3.5） |
| 裁判升级不重建基线 | 门禁莫名其妙全红 | 裁判三元组版本化 + 旧集重评新基线（§6.4） |

这八条的共同根因只有一个：**评估链路本身也是一条软件管线**——它有自己的配置（裁判模型、提示词）、自己的数据（回归集）、自己的发布流程（基线重建），按软件工程的方式管它，它才守得住你的质量。


## 9. 企业级应用场景

> **本节做什么**：前文五个 demo 加两条扩展（契约 → 事实核查 → 裁判路由 → 测试栈 → 企业四件套 → 自建评估器）回答了"评估测试怎么做"；本节回答"**真实企业里谁在用它、卡在哪、靠本篇哪个技术点接住**"。§9.1 是看图题（每个行业的现场长什么样），§9.2 是照抄题（三个场景各配一个自包含小工程：规则门禁、指标汇总、真实裁判抽检）。与本篇 §10「适用场景与不适用场景」分工：那边是选型判断题，这边是行业现场题。

### 9.1 场景速查总表（按行业）

| 行业/业务线 | 现场：这家公司在做什么 | 卡点：为什么这事不好办 | 落点：本篇哪个技术点接住 |
|---|---|---|---|
| AI 产品发布工程 | 每周发版，Prompt 措辞、模型版本、检索参数隔三差五改 | §1.1 的困境原型：一行改动让某类问题全线劣化，肉眼抽查覆盖率撑不住 | CI 评估门禁：通过率 ≥ 阈值才放行（§6.2），PR 快速/每日全量/发版前声明级三档分级 |
| 智能客服·质检 | 平台方抽检 AI 客服回复质量，答非所问要追责到版本 | 回复量大、人工抽检覆盖不到 1%，标准还因人而异 | badcase 回归集 + 批量评估（§6.1/§6.3）：同标准机器跑全量，人只复核失败清单 |
| RAG 平台运营 | 企业知识库问答上线，用户反馈"答非所问/编造" | 回答与检索片段是否一致、是否无中生有，没有自动判据 | Relevancy + FactChecking 双评估器分工（§2/§3）：一致性与支撑度各测各的 |
| 金融投顾·合规话术 | 回答必须与合规口径逐句一致，错一句就是监管事故 | 高风险用例不能只看整体通过率——一条错也算失败 | 声明级 FactChecking（§3.4）+ 高风险单条必过的门禁分级（§6.2） |
| 内容平台·生成审核 | UGC 平台 AI 生成文案先审后发，日产量十万级 | 人工审不过来；审核标准写进提示词后，标准本身稳不稳也说不清 | LLM-as-Judge 批量预审（§2 契约）+ 裁判降档控成本（§4.1） |
| 模型供应商切换 | 主模型从 A 家换到 B 家（或升级版本），效果差异说不清 | 各家都说自己好，切换靠胆量——坏了才发现 | 同一回归集新旧两跑 + §6.5 配对判读：数据说话，不看广告 |
| 数据飞轮运营 | 线上 badcase 修一次坏一次，失败经验跟着人走 | 人走了经验也走了，同类问题换个马甲再犯 | badcase 入回归集（§1.3/§6.1）：每次线上失败变成一条永久自动化用例 |
| 医疗/法律·高风险回答 | 检索问答直接面向患者/当事人，答案即依据 | 单条事实错误不可接受，整体 95% 通过率不够看 | 发布前声明级核查门禁（§6.2 第三档）+ 人工终审兜底（§10 不适用边界） |
| 成本敏感运营 | 评估天天跑，账单越滚越大 | 评估调用量 = 生产调用量 × 回归集规模，复合增长 | 裁判模型路由 + Ollama 本地 Minicheck（§4.1/§4.2） |
| 质量大盘 | 管理层要看"质量往哪走"，而不仅是"这次过没过" | 评估结果散落在 CI 日志里，没有水位线 | 指标化落盘（§6.4）：通过率进 Micrometer 大盘，报告按版本归档 |
| 评估集多人维护 | 团队十来人往同一回归集加用例 | 用例重复、题目泄漏进提示词、难度漂移，门禁数字失真 | 评估集健康度四项体检（§6.6） |

> 共同判据一眼看穿：上表能落地的行，全部出现"**LLM 输出质量要被自动、可复现、可归因地判定**"。反例是结构/格式校验（JSON schema、字段非空、枚举合法）这类确定性断言——传统单元测试就够，上评估器是杀鸡用牛刀；§1.1 讲的"断言从值相等升级为质量判定"，分界线正是这里。

### 9.2 重点场景 × 基础 demo：照抄就能跑

三个最常见的落地形态——**规则门禁、指标汇总、真实裁判抽检**（分别对应 §6.1+§6.2、§6.3+§6.4、§2+§4.1 的企业版）。每个场景配一个**基础 demo**：不是项目级代码，是"一个启动类 + 几个小类 + 一条 curl"的最小实践件，自包含、照抄即可运行。三个场景的确定性分层先说清：**场景一/二零模型调用**（判定与指标纯 Java 规则产出，输出逐字确定可对照，`DEEPSEEK_API_KEY` 设任意非空占位值即可启动）；**场景三真实调裁判模型**（isPass/score 是协议保证的两档，判词与判定方向以实际返回为准——混合验证）。

> **demo 工程约定（四处逐字自洽）**：包根 `test.test55`、启动类 `ApplicationTest55`、路由前缀 `/test55/**`、profile 名与配置文件名 `application-test55.yaml` 逐字一致；工程号本身可以换（本篇 = **test55**），自洽不能破。端口固定 8081——同一台机器同时只跑一个 demo 工程。yaml **保留 `OpenAiChatAutoConfiguration`**（场景三要真调裁判模型），其余与本 demo 无关的自动配置全部排除。

demo 骨架目录树（三个场景共用这一个工程，骨架五件在下面建好）：

```text
src/main/java/test/test55/
├── ApplicationTest55.java               # 启动类：挂 profile test55（下面给出全文）
├── eval/
│   ├── KeywordRuleEvaluator.java        # 评估内核：规则型确定性 Evaluator（§7 契约自建，下面给出全文）
│   ├── RegressionSet.java               # 评估内核：固定 badcase 回归集（§6.1 内存形态，下面给出全文）
│   └── EvalMetricsRunner.java           # 评估内核：批量 Runner + 指标汇总（§6.3/§6.4 形态，下面给出全文）
└── controller/
    ├── GateController.java              # 场景一：评估门禁（场景一给出全文）
    ├── MetricsController.java           # 场景二：指标化汇总（场景二给出全文）
    └── JudgeSpotCheckController.java    # 场景三：真实裁判抽检（场景三给出全文）
src/main/resources/
└── application-test55.yaml              # profile 配置（下面给出全文）
```

**骨架五件（先建好，三个场景直接加 controller）**——启动类全文：

```java
// test/test55/ApplicationTest55.java —— 启动类：profile 与配置文件名逐字自洽
package test.test55;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 教程 05 夹 15 篇·企业级场景基础 demo
 * 场景一 badcase 回归门禁 / 场景二 评估指标化汇总 / 场景三 真实裁判抽检
 */
@SpringBootApplication
public class ApplicationTest55 {
    public static void main(String[] args) {
        SpringApplication application = new SpringApplication(ApplicationTest55.class);
        application.setAdditionalProfiles("test55");   // 挂上 application-test55.yaml
        application.run(args);
    }
}
```

`src/main/resources/application-test55.yaml` 全文照抄（exclude 清单 = 把与本 demo 无关的自动配置关掉，否则全家桶依赖会让上下文因缺它们的配置而起不来；**`OpenAiChatAutoConfiguration` 不排除**——场景三要真调裁判模型）：

```yaml
server:
  port: 8081                              # 同一台机器同时只跑一个 demo 工程
spring:
  ai:
    openai:
      base-url: https://api.deepseek.com  # DeepSeek 的 OpenAI 兼容端点（主篇 §2.2 同款：SDK 在其后拼接 chat/completions）
      api-key: ${DEEPSEEK_API_KEY}        # 密钥走环境变量，禁止硬编码；场景一/二零模型调用，设任意非空占位值即可启动
      chat:
        model: deepseek-chat              # 2.0.0 的键是 chat.model（主篇 §2.2 同款）；场景三裁判同档位（DeepSeek 系的廉价档）
  autoconfigure:
    exclude:
      # ---- 数据与存储：回归集是内存常量，不连数据库/Redis ----
      - org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceInitializationAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration
      - org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration
      - org.springframework.boot.data.redis.autoconfigure.DataRedisReactiveAutoConfiguration
      # ---- 安全：demo 端点不做鉴权（生产门禁端点必须加鉴权与审计，对照 §6.2 门禁进 CI 的形态）----
      - org.springframework.boot.security.autoconfigure.web.reactive.ReactiveWebSecurityAutoConfiguration
      - org.springframework.boot.security.oauth2.server.resource.autoconfigure.reactive.ReactiveOAuth2ResourceServerAutoConfiguration
      - org.springframework.boot.security.autoconfigure.web.reactive.ReactiveOAuth2ResourceServerWebSecurityAutoConfiguration
      - org.springframework.boot.security.autoconfigure.ReactiveUserDetailsServiceAutoConfiguration
      - org.springframework.boot.security.autoconfigure.actuate.web.reactive.ReactiveManagementWebSecurityAutoConfiguration
      # ---- OpenAI 非 chat 能力：本 demo 只用对话模型（chat 的自动配置保留——场景三要真调裁判）----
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

评估内核三件（场景一/二共用，全部零模型调用）——规则型评估器全文（§7 的自建契约，规则层判定）：

```java
// test/test55/eval/KeywordRuleEvaluator.java —— 规则型确定性评估器（Spring AI 2.0.0 Evaluator 契约的自建形态，对照本篇 §7）
package test.test55.eval;

import java.util.List;
import java.util.Map;

import org.springframework.ai.document.Document;
import org.springframework.ai.evaluation.EvaluationRequest;
import org.springframework.ai.evaluation.EvaluationResponse;
import org.springframework.ai.evaluation.Evaluator;

/**
 * 规则型评估器：不调模型、纯 Java 规则判定——评估门禁里的「确定性层」。
 * 契约对照本篇 §7：实现 Evaluator 接口唯一的 abstract 方法 evaluate(EvaluationRequest)。
 * 规则从请求里来：dataList 的每个 Document 文本 = 回答必须命中的验收要点——复用 §2.4
 * 「dataList 作支撑材料」的槽位语义，只是把"给裁判读的材料"换成了"机器可校验的要点"；
 * 另配一条最小长度断言（回答短于它一律不通过）。
 * score = 要点命中率（连续分数——§2.5 指出内置评估器只有二值，连续分数正是 §7 自建的首要动机）；
 * feedback 带未命中清单（内置评估器 feedback 恒空串，归因能力是自建的第二个动机）。
 */
public class KeywordRuleEvaluator implements Evaluator {

    private final int minAnswerLength;   // 最小长度断言：低于它的回答不给通过

    public KeywordRuleEvaluator(int minAnswerLength) {
        this.minAnswerLength = minAnswerLength;
    }

    @Override
    public EvaluationResponse evaluate(EvaluationRequest request) {
        String answer = request.getResponseContent();

        // 逐要点做 contains 断言：未命中的收集起来进 feedback——纯规则判定，两次运行结果逐字一致
        List<String> missing = request.getDataList().stream()
                .map(Document::getText)          // 每个要点就是一条 Document 的文本
                .filter(point -> !answer.contains(point))
                .toList();

        int total = request.getDataList().size();
        // 命中率作连续分数（0.5 = 两条要点命中一条）——比内置二值多出"差多少"的信息
        float score = total == 0 ? 1.0f : (float) (total - missing.size()) / total;
        boolean pass = missing.isEmpty() && answer.length() >= minAnswerLength;

        // metadata 是自建评估器的扩展位（§2.4.3）：判定依据塞进去，报告层归因不必回查原始调用
        Map<String, Object> metadata = Map.of(
                "evaluator", "keyword-rule",
                "missingPoints", String.join("、", missing),
                "answerLength", answer.length());

        String feedback = missing.isEmpty()
                ? "要点全命中，长度 " + answer.length() + " 字"
                : "未命中要点: " + String.join("、", missing);
        return new EvaluationResponse(pass, score, feedback, metadata);
    }
}
```

回归集全文（§6.1 的学习态内存形态）：

```java
// test/test55/eval/RegressionSet.java —— 固定 badcase 回归集（本篇 §6.1 JSONL 回归集的学习态内存形态）
package test.test55.eval;

import java.util.List;

/**
 * 回归集：demo 用 Java 常量承载（真实工程里是 §6.1 的 JSONL 文件入 Git，线上 badcase 经 PR 评审追加）。
 * 每条用例四件套：id（报告与归因对账的主键）+ question（用户问题）+ answer（录制的回答——门禁不重新
 * 生成，§6.1 口径）+ requiredPoints（验收要点，喂给 KeywordRuleEvaluator 当 dataList）。
 * 刻意收录一条「答案顺延到次年、却丢了 3 月 31 日截止线」的坏例 bc-05：门禁的价值就是把它稳定拦下来。
 */
public class RegressionSet {

    /** 一条回归用例（record 载荷：Jackson 可直接序列化，禁手写 JSON 字符串） */
    public record BadCase(String id, String question, String answer, List<String> requiredPoints) {}

    /** 固定 5 条：4 条健康 + 1 条漏要点的坏例——期望通过率 0.8、期望均分 0.9 */
    public static final List<BadCase> CASES = List.of(
            new BadCase("bc-01", "年假有几天?",
                    "正式员工每年享有 15 天带薪年假，可以分两次使用。",
                    List.of("15 天", "带薪年假")),
            new BadCase("bc-02", "年假可以跨年吗?",
                    "年假原则上应在当年休完，确有特殊情况经审批可顺延至次年 3 月 31 日。",
                    List.of("次年", "3 月 31 日")),
            new BadCase("bc-03", "试用期有年假吗?",
                    "试用期员工与正式员工同样享有年假，按入职时间折算天数。",
                    List.of("折算")),
            new BadCase("bc-04", "离职时年假怎么算?",
                    "离职时应按当年剩余日历天数折算未休年假，未休天数可以折算工资。",
                    List.of("折算", "工资")),
            new BadCase("bc-05", "年假可以休到明年吗?",
                    "年假原则上可以顺延到次年使用，无需审批。",   // 坏例：只命中「次年」，漏了「3 月 31 日」
                    List.of("次年", "3 月 31 日")));
}
```

批量 Runner 全文（§6.3/§6.4 的确定性形态）：

```java
// test/test55/eval/EvalMetricsRunner.java —— 批量评估 Runner：逐条跑批 + 指标汇总（§6.3 Runner / §6.4 指标化的确定性形态）
package test.test55.eval;

import java.util.ArrayList;
import java.util.List;

import org.springframework.ai.document.Document;
import org.springframework.ai.evaluation.EvaluationRequest;
import org.springframework.ai.evaluation.EvaluationResponse;
import org.springframework.ai.evaluation.Evaluator;

/**
 * 批量评估 Runner：对回归集逐条评估、逐条打印进度、汇总指标。
 * 与本篇 §6.3 的差异只在并发：demo 串行（5 条用例秒级完成，输出顺序确定可逐字对照），
 * 真实百级数据集换 ExecutorService 固定并发（对齐评估模型 QPS 配额，§6.3 全量形态），统计逻辑不变。
 * 统计口径对照 §6.5：本 demo 是规则评估器，不存在 infra-error（裁判超时/429/解析失败）一类，
 * pass 与 quality-fail 两类就够——真实 LLM 裁判必须三类分开记账再算通过率（§6.5）。
 */
public class EvalMetricsRunner {

    /** 单条结果：id + 是否通过 + 连续分数 + feedback（§6.3 CaseResult 同构，报告与归因的最小单元） */
    public record CaseResult(String id, boolean pass, float score, String feedback) {}

    /** 汇总指标：一次跑批的全量结论——门禁判定（场景一）与指标落盘（场景二）共用这一个 record */
    public record EvalSummary(String dataset, int total, int passed, int failed,
                              double passRate, double avgScore, double minScore, List<String> failedIds) {}

    /** 跑批：逐条评估 + 逐条打印进度行，返回结果清单供汇总与门禁复用 */
    public List<CaseResult> run(List<RegressionSet.BadCase> cases, Evaluator evaluator) {
        List<CaseResult> results = new ArrayList<>();
        int total = cases.size();
        int done = 0;
        for (RegressionSet.BadCase c : cases) {
            // RAG 评估标准形态（§2.4.2 形态三）：问题 + 要点（当 dataList）+ 录制的回答
            // 注意类型缝：requiredPoints 是 List<String>，EvaluationRequest 第二参收 List<Document>，要转一次
            EvaluationRequest request = new EvaluationRequest(
                    c.question(),
                    c.requiredPoints().stream().map(Document::new).toList(),
                    c.answer());
            EvaluationResponse response = evaluator.evaluate(request);
            done++;
            // 进度行：[1/5] bc-01 -> pass(score=1.00)——顺序与内容都确定，CI 日志里逐条可查
            System.out.printf("[%d/%d] %s -> %s(score=%.2f) %s%n",
                    done, total, c.id(),
                    response.isPass() ? "pass" : "FAIL",
                    response.getScore(), response.getFeedback());
            results.add(new CaseResult(c.id(), response.isPass(), response.getScore(), response.getFeedback()));
        }
        return results;
    }

    /** 汇总：通过率/均分/最低分/未过清单——三个消费方（门禁、大盘、归因）各取所需 */
    public EvalSummary summarize(String dataset, List<CaseResult> results) {
        long passed = results.stream().filter(CaseResult::pass).count();
        double rate = results.isEmpty() ? 0.0 : (double) passed / results.size();
        double avg = results.stream().mapToDouble(CaseResult::score).average().orElse(0.0);
        double min = results.stream().mapToDouble(CaseResult::score).min().orElse(0.0);
        List<String> failedIds = results.stream().filter(r -> !r.pass()).map(CaseResult::id).toList();
        return new EvalSummary(dataset, results.size(), (int) passed, results.size() - (int) passed,
                rate, avg, min, failedIds);
    }
}
```

**场景一：AI 产品发布的评估门禁——规则评估器跑回归集，两档判定逐字可复现**

- **业务现场**：客服知识库问答每周发版，System Prompt 措辞、检索参数、模型版本常改，每次发版前都要回答"这次改动有没有把回答改坏"。
- **痛点**：§1.1 的困境原型——肉眼抽查覆盖率撑不住；而 LLM 裁判天天跑成本高、判定还有抖动（§4.3 宽严漂移），门禁自己抖，团队就开始手动重跑跳过（§5.4 的信任危机）。
- **落点**：§7 的自建 Evaluator 契约——**规则型评估器**（要点命中 + 长度断言）跑 §6.1 的回归集，套 §6.2 的「通过率 ≥ 阈值」判定。判定与阈值比较后只有 GATE=PASS / GATE=FAIL 两档。
- **设计要点**：回归集里故意埋一条坏例（答案丢了"3 月 31 日"截止线）——门禁的价值就是把它稳定拦下来；规则层守底线、LLM 裁判层守语义是两级分工，本 demo 只做规则层，两级组合见场景三。

controller 全文（新文件，照抄即用）：

```java
// test/test55/controller/GateController.java —— 场景一：badcase 回归集 + 确定性评估门禁（本篇 §6.2 的 HTTP 学习态形态）
package test.test55.controller;

import java.util.List;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import test.test55.eval.EvalMetricsRunner;
import test.test55.eval.KeywordRuleEvaluator;
import test.test55.eval.RegressionSet;

/**
 * 场景一：评估门禁 = 「通过率 ≥ 阈值才放行」的自动判定（对照本篇 §6.2）。
 * 用规则评估器跑门禁：零模型调用、同一回归集跑一万次结果逐字一致——
 * 门禁自身可复现，才守得住别人的质量（§5.4：偶发红消耗的是团队对门禁的信任）。
 * CI 形态说明：真实工程把下面响应体里的 GATE=FAIL 换成断言失败/System.exit(1) 阻断合并
 * （§6.2 的门禁测试形态）；demo 用 HTTP 响应承载判定便于 curl 观察，判定逻辑一行不差。
 */
@RestController
@RequestMapping("/test55/gate")
public class GateController {

    /** 门禁用评估器：最小长度 10 字 + 要点命中；规则要加严只改这里，门禁判定逻辑不动 */
    private final KeywordRuleEvaluator evaluator = new KeywordRuleEvaluator(10);

    private final EvalMetricsRunner runner = new EvalMetricsRunner();

    /** threshold 用请求参数传入：默认 0.6 演示放行分支，传 0.99 演示阻断分支——两档都确定可复现 */
    @GetMapping("/run")
    public String run(@RequestParam(defaultValue = "0.6") double threshold) {
        // ① 固定回归集跑批：录制回答直接评估、不重新生成（§6.1 口径——门禁测评估链路，时长成本可控）
        List<EvalMetricsRunner.CaseResult> results = runner.run(RegressionSet.CASES, evaluator);

        // ② 汇总并判定：通过率与阈值比较——只有 GATE=PASS / GATE=FAIL 两档输出
        EvalMetricsRunner.EvalSummary summary = runner.summarize("nightly-v1", results);
        boolean release = summary.passRate() >= threshold;
        System.out.println("[场景一] dataset=" + summary.dataset()
                + " total=" + summary.total() + " passed=" + summary.passed()
                + " 通过率=" + summary.passRate() + " 阈值=" + threshold);

        // ③ 两档响应：放行带统计；阻断带未过用例清单（贴回 PR 评论的最小形态，§6.2 动作流）
        if (release) {
            return "GATE=PASS 通过率 " + summary.passRate() + " ≥ 阈值 " + threshold
                    + "（共 " + summary.total() + " 条，通过 " + summary.passed() + " 条）→ 放行";
        }
        return "GATE=FAIL 通过率 " + summary.passRate() + " < 阈值 " + threshold
                + " 未过用例: " + String.join("、", summary.failedIds()) + " → 阻断，清单贴回 PR";
    }
}
```

✅ **跑一下**（先起 `ApplicationTest55`——场景一/二不调模型，`DEEPSEEK_API_KEY` 设任意非空占位值即可启动，控制台见 `Netty started on port 8081` 即成功）：

```bash
curl -s "http://localhost:8081/test55/gate/run"
```

预期响应（逐字对照，重复 curl 输出不变）：

```text
GATE=PASS 通过率 0.8 ≥ 阈值 0.6（共 5 条，通过 4 条）→ 放行
```

同一时刻控制台出现逐条进度与门禁统计（逐字对照；每条 case 的判定、分数、feedback 全是规则算出来的确定值）：

```text
[1/5] bc-01 -> pass(score=1.00) 要点全命中，长度 26 字
[2/5] bc-02 -> pass(score=1.00) 要点全命中，长度 37 字
[3/5] bc-03 -> pass(score=1.00) 要点全命中，长度 27 字
[4/5] bc-04 -> pass(score=1.00) 要点全命中，长度 31 字
[5/5] bc-05 -> FAIL(score=0.50) 未命中要点: 3 月 31 日
[场景一] dataset=nightly-v1 total=5 passed=4 通过率=0.8 阈值=0.6
```

看到 `bc-05 -> FAIL(score=0.50)` = 坏例被拦、连续分数给出"两条要点命中一条"的差多少信息。再走一遍阻断分支做对照：

```bash
curl -s "http://localhost:8081/test55/gate/run?threshold=0.99"
```

预期响应（同一个回归集、同一个评估器，只有阈值变了——门禁判定随之翻成阻断）：

```text
GATE=FAIL 通过率 0.8 < 阈值 0.99 未过用例: bc-05 → 阻断，清单贴回 PR
```

这两档就是 §6.2 门禁测试 `assertTrue(rate >= PASS_RATE_THRESHOLD)` 的 HTTP 化身：真实 CI 里 FAIL 档对应断言失败阻断合并，判定逻辑一行不差。

**场景二：质量大盘的指标化汇总——评估从「跑过的测试」变成「质量水位」**

- **业务现场**：质量负责人每周向管理层汇报"AI 回答质量趋势"，发布事故复盘要回答"哪次改动掉了几分"。
- **痛点**：评估结果散落在 CI 日志里——"这次过没过"有数，"质量往哪走"没数；而且二值通过率对"从完全一致滑向勉强相关"的质量退化不敏感（§2.6 的 score 局限）。
- **落点**：§6.3 批量 Runner + §6.4 指标化——同一个 `EvalSummary` 既打指标行（对照 §6.4 喂 Micrometer 的口径），也算均分/最低分补上趋势信号。
- **设计要点**：与场景一共用同一个 Runner 与回归集——门禁判成败、指标看水位，是同一批数据的两个消费方；demo 零模型调用，指标行逐字确定。生产态把指标行换成 §6.4 的 gauge/counter + JSON 报告落盘即可，指标口径不变。

controller 全文（新文件，照抄即用）：

```java
// test/test55/controller/MetricsController.java —— 场景二：评估指标化汇总（本篇 §6.4 的学习态形态）
package test.test55.controller;

import java.util.List;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import test.test55.eval.EvalMetricsRunner;
import test.test55.eval.KeywordRuleEvaluator;
import test.test55.eval.RegressionSet;

/**
 * 场景二：批量评估的指标化（对照本篇 §6.4）。
 * 评估不做指标化只是「跑过的测试」，做了指标化才是「质量水位」（§6.4 原话）——
 * demo 把汇总指标打成确定性的指标行（控制台 + 响应体各一份）；
 * 生产态把同一个 summary 喂给 Micrometer gauge/counter + JSON 报告落盘（§6.4 全量代码），指标口径不变。
 */
@RestController
@RequestMapping("/test55/metrics")
public class MetricsController {

    private final KeywordRuleEvaluator evaluator = new KeywordRuleEvaluator(10);
    private final EvalMetricsRunner runner = new EvalMetricsRunner();

    @GetMapping("/run")
    public String run() {
        // 跑批与汇总复用场景一的 Runner——两个场景的差异只在"指标去哪"：门禁判成败，指标看水位
        List<EvalMetricsRunner.CaseResult> results = runner.run(RegressionSet.CASES, evaluator);
        EvalMetricsRunner.EvalSummary s = runner.summarize("nightly-v1", results);

        // 指标行：真实工程里这行进 Micrometer 大盘与归档报告——键名与 §6.4 的 gauge/counter 口径对齐
        // minScore 是"最差一条多少分"：通过率对质量滑坡不敏感（§2.6 二值局限），均分/最低分补上趋势信号
        String metricLine = "ai.evaluation summary dataset=" + s.dataset()
                + " total=" + s.total() + " passed=" + s.passed() + " failed=" + s.failed()
                + " passRate=" + s.passRate() + " avgScore=" + s.avgScore() + " minScore=" + s.minScore()
                + " failedIds=" + s.failedIds();
        System.out.println("[场景二] " + metricLine);
        return metricLine;
    }
}
```

✅ **跑一下**：

```bash
curl -s "http://localhost:8081/test55/metrics/run"
```

预期响应（逐字对照）：

```text
ai.evaluation summary dataset=nightly-v1 total=5 passed=4 failed=1 passRate=0.8 avgScore=0.9 minScore=0.5 failedIds=[bc-05]
```

控制台同时打印 `[场景二] ` 前缀的同一行。数字怎么读：`passRate=0.8` 是二值结论（过没过）；`avgScore=0.9`、`minScore=0.5` 是连续分数的趋势信号——下周这组数字若变成 `avgScore=0.75`，即使 passRate 不变，也说明回答质量在"从全命中滑向部分命中"，这正是 §2.6 二值局限与 §6.4 指标化合起来才看得见的水位变化。

**场景三：客服质检的真实裁判抽检——RelevancyEvaluator 真调模型，语义判定补规则层的盲区**

- **业务现场**：客服质检团队从线上抽样问答对，让 LLM 裁判做语义级抽检——"回答说的和知识库说的是一回事吗"，这是关键词命中判不了的（换个说法就漏检）。
- **痛点**：规则层守得住底线守不住语义；而 LLM 裁判自身判定有宽严差异（§4.3），抽检要的是"结构确定 + 判词可信"的混合验证。
- **落点**：§2 全套契约的真实调用（RelevancyEvaluator + §2.4.2 形态三）+ §4.1 裁判路由——裁判走廉价档 + temperature=0，`defaultOptions` 收 Builder 不收成品（本篇 §4.1 实证注的编译口径）。
- **设计要点**：4 条用例难度递进——两条一致（预期 pass）、一条直接矛盾（预期 fail）、一条夹带片段外细节（判定方向取决于裁判宽严，**以实际返回为准**）；isPass/score 是 YES/NO 协议保证的两档，feedback 恒空串（§2.5）。

controller 全文（新文件，照抄即用）：

```java
// test/test55/controller/JudgeSpotCheckController.java —— 场景三：真实 RelevancyEvaluator 抽检（本篇 §2 契约 + §4.1 裁判路由）
package test.test55.controller;

import java.util.List;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.evaluation.RelevancyEvaluator;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.document.Document;
import org.springframework.ai.evaluation.EvaluationRequest;
import org.springframework.ai.evaluation.EvaluationResponse;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 场景三：LLM 裁判抽检——规则评估器覆盖不了的语义判定（本篇 §2 全套契约的真实调用形态）。
 * 裁判路由对照 §4.1 三原则：DeepSeek 系里 deepseek-chat 就是廉价档（对照官方示例的 gpt-4o-mini 档位）；
 * temperature=0 是硬要求——YES/NO 解析协议（§2.5 严格 strip 后整体 equalsIgnoreCase）下判定才可复现；
 * 提示词遵循度由内置提示词的裸答案协议保证（§2.5）。
 */
@RestController
@RequestMapping("/test55/judge")
public class JudgeSpotCheckController {

    /** 一条抽检用例：问题 + 检索片段 + 被评估回答（§2.1 的三角色） */
    private record SpotCase(String id, String question, String context, String answer) {}

    /**
     * 固定抽检集 4 条，判定难度递进：jdg-01/02 与片段一致（预期 pass）、jdg-03 与片段直接矛盾（预期 fail）、
     * jdg-04 一致之外夹带片段没有的「每次最少休 1 天」（判定方向取决于裁判宽严——以实际返回为准，
     * 正是 §4.3 宽严漂移与 §2.7 措辞影响判定的活教材）。
     */
    private static final List<SpotCase> CASES = List.of(
            new SpotCase("jdg-01", "年假有几天?",
                    "正式员工每年享有 15 天带薪年假，可分两次使用。",
                    "您每年有 15 天带薪年假。"),
            new SpotCase("jdg-02", "年假怎么申请?",
                    "年假需提前 3 个工作日在 OA 系统提交申请，由直属主管审批。",
                    "在 OA 系统提前 3 个工作日提交申请，主管审批后即可休。"),
            new SpotCase("jdg-03", "病假要什么证明?",
                    "病假需提供二级以上医院开具的诊断证明。",
                    "病假不需要提供任何证明，口头向主管说明即可。"),
            new SpotCase("jdg-04", "年假可以拆开休吗?",
                    "正式员工每年享有 15 天带薪年假，可分两次使用。",
                    "可以分两次使用，每次最少休 1 天。"));

    private final RelevancyEvaluator judge;

    /**
     * 裁判装配：ChatClient.builder(裁判模型) 单独建 Builder——裁判与生产解耦的路由点（§4.1）。
     * defaultOptions 收 Builder 不收成品（2.0.0 javap 实证：只有 ChatOptions.Builder 一个重载，
     * 传 .build() 出的成品编译不过——本篇 §4.1 实证注同款口径）。
     */
    public JudgeSpotCheckController(OpenAiChatModel judgeModel) {
        ChatClient.Builder judgeBuilder = ChatClient.builder(judgeModel)
                .defaultOptions(ChatOptions.builder()
                        .model("deepseek-chat")     // 裁判档位显式声明（§4.1 原则一：便宜）
                        .temperature(0.0));         // 判定可复现（§4.1 原则二：温度 0 是硬要求）
        this.judge = RelevancyEvaluator.builder()
                .chatClientBuilder(judgeBuilder)
                .build();
    }

    @GetMapping("/spot-check")
    public String spotCheck() {
        StringBuilder report = new StringBuilder();
        int passed = 0;
        for (SpotCase c : CASES) {
            // RAG 评估标准形态（§2.4.2 形态三）：问题 + 检索片段 + 回答
            EvaluationRequest request = new EvaluationRequest(
                    c.question(),
                    List.of(new Document(c.context())),
                    c.answer());
            EvaluationResponse response = judge.evaluate(request);
            if (response.isPass()) {
                passed++;
            }
            // isPass/score 是协议保证的两档（YES→true/1.0，其余一切→false/0.0）；feedback 恒空串（§2.5）
            System.out.println("[场景三] " + c.id() + " -> isPass=" + response.isPass()
                    + " score=" + response.getScore()
                    + " feedback='" + response.getFeedback() + "'");
            report.append(c.id()).append(response.isPass() ? ":PASS " : ":FAIL ");
        }
        String summary = "抽检 " + CASES.size() + " 条 → 通过 " + passed
                + " 未过 " + (CASES.size() - passed) + " | " + report.toString().trim();
        System.out.println("[场景三] " + summary);
        return summary;
    }
}
```

✅ **跑一下**（`export DEEPSEEK_API_KEY=你的密钥` 后重启工程——这条要真调裁判模型）：

```bash
curl -s "http://localhost:8081/test55/judge/spot-check"
```

预期响应（结构形态——isPass/score 是协议保证的两档；**各条判定与汇总数字以实际返回为准**）。2026-11-10 对 `deepseek-chat`（temperature=0）实测返回：

```text
抽检 4 条 → 通过 3 未过 1 | jdg-01:PASS jdg-02:PASS jdg-03:FAIL jdg-04:PASS
```

控制台逐条明细（isPass/score/feedback 三字段的取值规律是源码保证的——score 只有 1.0/0.0 两档、feedback 恒空串；各条 pass 方向以实际返回为准）：

```text
[场景三] jdg-01 -> isPass=true score=1.0 feedback=''
[场景三] jdg-02 -> isPass=true score=1.0 feedback=''
[场景三] jdg-03 -> isPass=false score=0.0 feedback=''
[场景三] jdg-04 -> isPass=true score=1.0 feedback=''
[场景三] 抽检 4 条 → 通过 3 未过 1 | jdg-01:PASS jdg-02:PASS jdg-03:FAIL jdg-04:PASS
```

实测里最值得注意的是 **jdg-04 判了 pass**：回答里"每次最少休 1 天"在检索片段里找不到依据，裁判却放行了——这就是 §4.3 说的裁判宽严：它是模型与提示词措辞的函数，不是客观标尺。三个推论全是本篇讲过的：评估结果必须绑定裁判模型版本归档（§6.4 三元组）；对"片段外细节零容忍"的场景要换更严的提示词并重建基线（§2.7 改提示词视同改评估标准）；或者直接上声明级核查拆细粒度（§3.4）。看到 jdg-03 稳定 FAIL、jdg-04 方向随裁判宽严浮动 = 规则层守底线、裁判层守语义的两级分工你亲眼见到了。

❓ **一问自查**：

1. 场景一的门禁为什么用规则评估器而不直接上 LLM 裁判？（门禁判定必须自身可复现——LLM 裁判有宽严抖动，门禁自己抖，团队就开始手动重跑跳过（§5.4）；两级组合 = 规则层守底线、裁判层守语义，成本还差一到两个数量级（§4.1）。）
2. 场景二在通过率之外为什么还要 avgScore/minScore？（二值判定下"勉强相关"与"完全一致"得分相同，通过率对质量退化不敏感（§2.6）；均分/最低分补上"分数分布在往哪走"的趋势信号——§6.4 指标化的意义正是把评估变成水位而不是单次成败。）
3. 场景三 jdg-04 实测判了 pass，能据此说"这套评估失效"吗？（不能一概而论——裁判宽严是模型与提示词措辞的函数（§4.3/§2.7）；这正是评估结果要绑定裁判版本归档、换提示词要重建基线的原因；对片段外细节零容忍的场景要自建更严提示词或上声明级核查（§3.4）。）

## 10. 适用场景与不适用场景

一句话版：内置评估器覆盖「单轮问答对的一致性与支撑度」的自动化判定；出了这个范围（方法论、closed-book、实时、多轮、终审）都另有领地。

### 适用场景

- **RAG 质量验证**：回答-检索片段的相关性（Relevancy）+ 事实支撑度（FactChecking）双评估
- **Prompt/模型/检索参数变更的回归门禁**（CI 集成 + 通过率阈值）
- 线上 **badcase 沉淀回归**：每次人工纠正过的失败都变成永久自动化用例
- **成本敏感的大规模评估**：裁判模型路由 + 本地 Minicheck + 批量 Runner
- 质量基线的**跨版本对比**（报告归档 + 指标化）
- **多评估器组合**（相关性 + 事实核查串联判定，自建组合器）
- **裁判模型成本治理**（路由降档、Ollama 本地化、限流对齐的并发控制）

### 不适用场景

- **评估方法论设计**（评估维度体系、人机协同评审、数据飞轮运营）——见 [教程 15-架构师进阶/10-自我反思与Agent评估]
- **closed-book 知识准确性**测试——FactCheckingEvaluator 只核查「有参考材料」的支撑度（javadoc 明确，§3.5）
- 深度幻觉定位的**在线实时判定**——评估链路是同步 LLM 调用，毫秒级要求放不进在线链路（采样离线评）
- **UI/多轮对话体验**评估——本文契约面向单轮问答对；多轮轨迹评估属项目篇的轨迹级评估体系
- 替代**领域专家终审**——高风险决策（医疗/金融）的最终质量裁定不能交给 LLM 裁判
- **零标注冷启动**——评估器也需要「裁判可信」的前提，完全没有人工标注时先用小规模人工抽查建立裁判信心


## 11. 本章总结

从契约到门禁再到飞轮，本文的所有内容可以压缩成一张表：

| 概念 | 一句话 |
|------|--------|
| **Evaluator 契约** | `evaluate(EvaluationRequest)` abstract + `doGetSupportingData` default（dataList 文本换行拼接） |
| **EvaluationRequest** | 三构造器：纯对话 / 纯支撑 / 全量；userText 在前 responseContent 在后 |
| **EvaluationResponse** | pass/score/feedback/metadata；三参构造 score 默认 0 |
| **RelevancyEvaluator** | 回答 vs 上下文一致性；默认英文提示词三占位符 `{query}/{response}/{context}` |
| **YES/NO 解析协议** | 严格 `strip()` + `equalsIgnoreCase("yes")`——裁判模型必须温度 0、遵循度高 |
| **FactCheckingEvaluator** | claim vs document 支撑度；`forBespokeMinicheck` 用裸提示词配专用核查模型 |
| **裁判模型路由** | 便宜档位 + temperature=0；评估调用量大，成本必须与生产解耦 |
| **测试栈** | JUnit 断言 `isPass()`；WebFlux 用 WebTestClient + StepVerifier 两层 |
| **闭环四件套** | badcase 回归集（JSONL）→ CI 门禁（通过率阈值）→ 批量 Runner（并发+错误留痕）→ 指标化（gauge+报告落盘） |
| **自定义评估器** | 契约极小，需要连续分数/归因时自建，输出 JSON 协议、解析失败判不通过 |
| **内置评估器边界** | 二值判定无部分分、feedback 恒空——深度归因是自建评估器的领地 |
| **裁判偏差治理** | 位置偏差/宽严漂移/自评偏差——人工标注小样本定期校准（一致率 ≥ 90%） |
| **门禁分级** | PR 快速（核心集）/每日全量/发布前声明级，三档预算不同 |
| **同步契约** | evaluate 无响应式版本——离线动作用外部并发，复杂度不进契约 |
| **阈值是业务决策** | 0.7 这类分界线要从历史分布里取，不拍脑袋 |

评估体系的建立顺序建议：先用内置评估器 + 小回归集把门禁跑通（一周内可落地），再按 §6 的四件套逐步规模化——跳过门禁直接上复杂评估平台，是最常见的过度工程。

## 合上书自测

不看正文回答，答不出的回对应小节重读：

1. `EvaluationRequest` 三个构造器的参数序是什么？两参版传反（先回答后问题）会在裁判提示词里造成什么后果？（§2.4）
2. `RelevancyEvaluator` 判 pass 的解析逻辑是什么？裁判模型多回一句 `"YES, because..."` 会判定为多少分、feedback 是什么？（§2.5）
3. `RelevancyEvaluator` 与 `FactCheckingEvaluator` 的分工边界是什么？"回答与语料一字不差但语料本身错了"时两者各判什么？（§2.1、§3.1）
4. `doGetSupportingData` 的默认实现做什么？dataList 有二十个片段而裁判模型上下文有限时，覆盖它能换来什么？（§2.4）
5. 门禁失败为什么不能自动重跑到通过？区分"代码坏了还是裁判变了"依赖哪个版本化机制？（§6.3、§6.4）
6. 50 条用例的通过率从 96% 掉到 94%，能判定退化吗？要把 95% 置信区间半宽压到 3pp 大约需要多少条用例？同集新旧版本比较该用什么检验、看哪几个数？（§6.5）

**下一篇**：[16-多模态与媒体能力](16-多模态与媒体能力.md) — 图像、音频等媒体输入的模型调用。


> **遇到阻塞？→ [教程 00-Agent基础与核心/02-ChatClient与对话模型]**：ChatClient 与 Builder 的完整 API。
> **遇到阻塞？→ [教程 00-Agent基础与核心/05-RAG检索增强生成]**：检索文档 `dataList` 的来源与组装方式。
> **想深入？→ [教程 15-架构师进阶/10-自我反思与Agent评估]**：评估维度体系与在线/离线闭环的方法论。
> **想深入？→ [教程 15-架构师进阶/15-数据飞轮与持续改进]**：badcase 回流到 Prompt 优化的完整飞轮运营。
> **想深入？→ [教程 18-调优实战与方法论/02-环节体检：五环节指标与判病阈值]**：检索环节的金标准问题集与判病阈值——评估发现的退化如何归因到环节。
