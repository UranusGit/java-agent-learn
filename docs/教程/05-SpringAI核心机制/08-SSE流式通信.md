# SSE 流式通信
> **定位**：讲透 SSE（Server-Sent Events）在 Agent 应用中的完整实践——SSE 原理、WebFlux Flux 流式响应、Spring AI 2.0 ChatClient.stream() 的使用、前端 EventSource 对接、与 WebSocket 的对比选型。读完这篇，你能实现"打字机效果"的流式 Agent 回复，让用户不再盯着空白页面等待。
>
> **怎么读这篇**：全篇沿一条动手主线走——三个 demo 层层加深（最小 SSE 端点逐帧蹦字 → 换上真模型 → 升级结构化事件协议），每个 demo 先动手做、看到现象，再把现象背后的协议与框架知识讲透。没有环境跟跑也没关系：每个 demo 的「预期现象」都有实测依据，读现象、学知识同样成立。
>
> **读者画像**：已经会用 ChatClient 完成同步对话，需要实现流式响应提升用户体验的开发者。
>
> **前置阅读**：[02-ChatClient 与对话模型](../00-Agent基础与核心/02-ChatClient与对话模型.md)。


## 1. 为什么需要流式响应

流式为什么值得做，先用 demo 看现象，再用图算账。全篇三个 demo 层层加深，每个只做一件事，知识跟着现象走：

| Demo | 在哪 | 做什么 | 你会看到什么 | 带出的知识 |
|------|------|--------|-------------|-----------|
| **Demo 1（本节）** | 空目录建最小 SSE 工程，假流扮演 LLM | `curl -N` 打流式端点 | `data:` 帧每 300 毫秒蹦一个字；去掉 `-N` 则全部憋到最后一刻 | SSE 帧格式与流式体感的来源（§1-§3） |
| **Demo 2（§4 开头）** | 假流换成 `ChatClient.stream()` 真模型 | 同一个端点，只改流的来源 | 帧随模型生成陆续到达，分帧粒度 = token 粒度 | `.call()`/`.stream()` 双路径、端点规格（§4.1-§4.2） |
| **Demo 3（§4.3 前）** | 裸文本流升级为结构化事件流 | 每帧带 id 与 event，追加 done 终态 | 帧长出 `id:`/`event:` 字段行，结尾多一个 done 事件 | `ServerSentEvent` 规格、事件协议（§4.3-§4.5） |

> **工程沿用声明**：三个 demo 全部跑在本节从空目录建起的 **sse-demo** 工程——Demo 1 给起步包全文（pom.xml / 启动类 / application.yml / Controller，一行不省），Demo 2/3 只做增量演化（pom 加依赖、Controller 整类替换，`★` 标注每个改动点）。§5 起的深入知识全部挂在这条主线上；§6/§10.4 的前端 JavaScript 片段与本工程独立，嵌进任何页面即可跑。

### Demo 1：先看见现象——最小流式端点，亲眼看逐帧蹦字

Demo 1 的目标小到不能再小：**建一个最小的 SSE 端点，用 curl 亲眼看到回复一帧一帧地到达**。这一步不接 LLM——流里的内容是程序自己造的（把你的请求拆成单字，每 300 毫秒吐一个），先让「SSE 是怎么流动的」变成看得见的现象；Demo 2 再把假流换成真模型。

**假设你手里就是一个空目录**。整个工程一共四个文件，先看全景，再逐个给全文——一行不省，照抄即用：

```text
sse-demo/
├── pom.xml                                # 工程清单：依赖与版本全在这
└── src/main/
    ├── java/com/example/ssedemo/
    │   ├── SseDemoApplication.java        # 启动类：Spring Boot 应用的入口
    │   └── StreamChatController.java      # 流式端点：SSE 的服务端主角（本 Demo 假流版）
    └── resources/
        └── application.yml                # 配置文件：应用名与端口
```

**① pom.xml 全文**（本体系基线 = Spring Boot 4.1.0 + Java 21；Spring AI 依赖 Demo 2 才登场，用到什么引入什么；每一行的作用见行内注释）：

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
    <artifactId>sse-demo</artifactId>
    <version>1.0.0</version>

    <!-- 编译目标与编码：Java 21 是本体系基线 -->
    <properties>
        <java.version>21</java.version>
        <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
    </properties>

    <dependencies>
        <!-- WebFlux 栈：内嵌 Netty 容器 + 响应式 Web——Controller 返回的 Flux 就是由它逐元素写成 SSE 帧 -->
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-webflux</artifactId>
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

**② 启动类全文**（`src/main/java/com/example/ssedemo/SseDemoApplication.java`）：

```java
package com.example.ssedemo;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class SseDemoApplication {

    public static void main(String[] args) {
        SpringApplication.run(SseDemoApplication.class, args);
    }
}
```

**③ application.yml 全文**（`src/main/resources/application.yml`——此刻没有模型可配，AI 三要素 Demo 2 才往里加）：

```yaml
spring:
  application:
    name: sse-demo               # 应用名：日志与运维标识，与协议无关
server:
  port: 8080                     # 本篇所有 curl 都打 8080；与机器上其他 8080 应用冲突就换端口
```

**④ 流式端点全文**（`src/main/java/com/example/ssedemo/StreamChatController.java`）：

```java
// 文件：src/main/java/com/example/ssedemo/StreamChatController.java（全文——此刻还没接 Spring AI，假流扮演 LLM）
package com.example.ssedemo;

import java.time.Duration;

import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;

/**
 * 最小流式端点：SSE 的服务端主角。
 * produces 声明 text/event-stream 后，返回的 Flux<String> 由 WebFlux 逐元素写成 SSE 帧（§2.2 拆帧）。
 */
@RestController
public class StreamChatController {

    @GetMapping(value = "/chat/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<String> stream(@RequestParam String message) {
        // 把请求拆成单字、每 300 毫秒吐一个——扮演「LLM 正在逐字生成」；
        // delayElements 是限速不是背压（§5.2 有术语澄清），这里只为让帧间隔肉眼可见。
        // Demo 2 整类替换：假流换成 chatClient...stream().content()，SSE 的壳一行不动。
        return Flux.fromArray(message.split(""))
                .delayElements(Duration.ofMillis(300));
    }
}
```

四个文件里真正的新面孔只有一个：`MediaType.TEXT_EVENT_STREAM_VALUE`（值就是字符串 `"text/event-stream"`）——它告诉 WebFlux「这个端点的响应体是 SSE 流」，于是 `Flux<String>` 的每个元素被写成一帧 `data:` 行。其余部分与普通 Controller 无异。

**跑起来**（工程根目录下）：

```bash
mvn spring-boot:run        # 看到 Started SseDemoApplication 即就绪
```

另开一个终端，用 `curl -N -G --data-urlencode` 打这个端点（`-N` = `--no-buffer`，禁用 curl 自身的输出缓冲——下面的对照实验会告诉你为什么它是 SSE 联调的标配；`-G --data-urlencode` 把中文参数安全编进 query，中文原样进 URL 会 400）：

```bash
curl -N -G "http://localhost:8080/chat/stream" --data-urlencode "message=你好呀"
```

**预期现象**（逐字确定——内容是程序造的，不依赖任何模型）：三个字每 300 毫秒一帧地蹦出来，全部到齐后服务端关连接、curl 退出回到提示符：

```text
data:你

data:好

data:呀

```

终端里的**体感**才是重点：不是 0.9 秒后一次性打出三行，而是「你」（实测 0.42 秒）→「好」（0.71 秒）→「呀」（1.02 秒）分三次陆续出现，帧间隔约 300 毫秒——每一帧到达即上屏。§1.1 要讲的「首字时间」，被压到的就是第一帧到达的时刻。

**对照实验：去掉 `-N` 再跑一次**：

```bash
curl -G "http://localhost:8080/chat/stream" --data-urlencode "message=你好呀"
```

现象：终端**安静约 0.9 秒，然后三帧一次性倾泻而出**（实测三帧的到达时刻都停在 0.93 秒——服务端到得再勤，缓冲憋住就一起给）。服务端明明在逐帧推（加回 `-N` 就看得见），是 curl 默认的输出缓冲把节奏吞了——数据在你手里排队，到得再勤也不上屏。记住这个体感：§10.1 里 Nginx 的 `proxy_buffering` 忘关导致「流式变成生成完一次性吐出」，就是同一种病发生在代理那一层。

**失败排查**：

- 端口被占（启动报 `Port 8080 was already in use`）→ 换 `server.port` 或停掉占用进程，curl 里的端口跟着改。
- 中文原样进 query（漏了 `-G --data-urlencode`）→ 实测直接 400——Netty 拒绝 URL 里的非法字符；命令按上面原样抄即可，或换 `message=hello`。
- 看不到逐帧、也没有一次性吐出（一直挂着）→ 大概率漏了 `message` 参数（服务端 400），curl 带上参数重试。

跑通了？你其实已经看见了 SSE 的全部骨架：**HTTP 连接不关、服务端逐帧推 `data:` 行、推完关连接**。接下来把刚看到的现象翻译成协议语言。

### 1.1 同步响应的痛点

LLM 生成回复需要时间——短则 2-3 秒，长则 30 秒以上。用传统的同步 HTTP 请求-响应模式，用户的 8 秒是这样度过的：

```mermaid
sequenceDiagram
    autonumber
    participant U as 用户
    participant S as 服务器

    U->>S: 发送消息
    Note over U: ⏳ 等待 8 秒——页面空白<br/>用户以为卡了
    S-->>U: 一次性收到全部回复
```

再看流式模式——同样的 8 秒，用户从第 0.5 秒就开始看到内容：

```mermaid
sequenceDiagram
    autonumber
    participant U as 用户
    participant S as 服务器

    U->>S: 发送消息
    S-->>U: 0.5 秒：显示第一句话
    S-->>U: 1 秒：显示第二句话
    S-->>U: 1.5 秒：继续显示……
    Note over U: 全程有内容在动，感知"活着"
    S-->>U: 8 秒：完整回复显示完毕
```

两图对照：总耗时一样，但**首字时间**差了 16 倍——体感差距几乎全来自"多久看到第一个字"，这就是 SSE 对 Agent 产品的意义。

**核心区别**：流式响应让用户在 LLM 生成的**同时**就能看到部分结果，而不是等全部生成完才收到。这种"打字机效果"将感知等待时间从"总时长"降低到"首 Token 延迟"（通常 < 1 秒）。

### 1.2 流式响应的技术选项

| 技术 | 方向 | 协议 | 适用场景 |
|------|------|------|---------|
| **SSE** | 服务器→客户端（单向） | HTTP | LLM 流式输出（推荐） |
| **WebSocket** | 双向 | WS | 实时聊天、游戏 |
| **HTTP Chunked** | 服务器→客户端（单向） | HTTP | 文件下载 |
| **gRPC Stream** | 双向 | HTTP/2 | 微服务间通信 |

对于 Agent 应用，**SSE 是最佳选择**——因为 LLM 流式输出是典型的"服务器→客户端单向流"，SSE 就是为这个场景设计的。


## 2. SSE 原理

Demo 1 的 curl 输出你已经见过：一行 `data:你`、一个空行、再一行 `data:好`……这朴素的文本就是 SSE 协议的全部语法。这一节把刚看到的现象翻译成协议语言——SSE 是什么、帧长什么样、它和轮询差在哪。

### 2.1 什么是 SSE

SSE（Server-Sent Events）是 HTML5 标准的一部分，允许服务器通过 HTTP 连接**持续推送数据**到客户端。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    CLIENT["浏览器<br/>EventSource"] -->|"1. HTTP GET 请求<br/>Accept: text/event-stream"| SERVER["服务器<br/>Spring WebFlux"]
    SERVER -->|"2. 保持连接开放<br/>Content-Type: text/event-stream"| CLIENT
    SERVER -->|"3. data: 第一个chunk\n\n"| CLIENT
    SERVER -->|"4. data: 第二个chunk\n\n"| CLIENT
    SERVER -->|"5. data:[DONE]\n\n"| CLIENT
    CLIENT -->|"6. 连接关闭"| SERVER

    style CLIENT fill:#e3f2fd
    style SERVER fill:#fff9c4
```

### 2.2 SSE 的数据格式

SSE 使用极简的文本格式，每个事件由 `data:` 前缀加内容组成，以空行分隔：

```
data: {"content": "你好"}

data: {"content": "，"}

data: {"content": "我是"}

data: {"content": "AI助手"}

data:[DONE]

```

每个 `data:` 行是一个独立的事件。客户端通过 EventSource API 逐个接收这些事件。

一个实证细节现在挑明：**上面示意里 `data:` 与内容之间的空格是可选的**——SSE 规范只要求冒号，解析器会剥掉内容前的至多一个空格。Spring WebFlux 实际写出的帧就没有这个空格（Demo 1 的 `data:你`、Demo 3 的 `data:SSE…`），浏览器原生 EventSource 两种通吃；只有自己手写解析时（§6.2）才需要先搞清服务端发的是哪种形态。

### 2.3 SSE vs HTTP 轮询

轮询在时间线上是这样空转的：

```mermaid
sequenceDiagram
    autonumber
    participant C as 客户端
    participant S as 服务器

    C->>S: 请求
    S-->>C: 无数据
    C->>S: 又请求
    S-->>C: 还是无数据
    C->>S: 再请求
    S-->>C: 有数据了！
    Note over C,S: 三次往返才拿到数据，前两次全白费
```

SSE 把"问三次"变成"挂一次"：

```mermaid
sequenceDiagram
    autonumber
    participant C as 客户端
    participant S as 服务器

    C->>S: 建立连接（一次）
    Note over C,S: 连接保持，谁也不挂
    S-->>C: 有数据时推送
    S-->>C: 有数据时推送
    Note over C,S: 数据到达即推——零空转请求
```

两图对照：轮询的成本随"等待时长 × 询问频率"线性涨，SSE 的成本是**一条常驻连接**——数据到达的延迟也从"最长一个轮询间隔"变成"网络延迟本身"。

SSE 只需建立一次连接，服务器有数据时主动推送，避免了轮询的无效请求。


## 3. SSE 时序图

把 Demo 2 的一次完整请求画成时序图——从浏览器发起到逐帧送达终端，LLM 的每个 chunk 走过的每一跳：

```mermaid
sequenceDiagram
    participant B as 浏览器（EventSource）
    participant S as Spring WebFlux
    participant C as ChatClient
    participant L as LLM（DeepSeek）

    B->>S: GET /chat/stream?message=你好<br/>Accept: text/event-stream

    Note over S,C: 建立连接，返回 Flux<ServerSentEvent>
    S->>C: chatClient.prompt().user("你好").stream()
    C->>L: 发起流式请求

    Note over L: LLM 开始生成，逐 Token 返回
    L-->>C: chunk1: "你"
    C-->>S: ChatResponse（你）
    S-->>B: data: {"content":"你"}\n\n

    L-->>C: chunk2: "好"
    C-->>S: ChatResponse（好）
    S-->>B: data: {"content":"好"}\n\n

    L-->>C: chunk3: "！"
    C-->>S: ChatResponse（！）
    S-->>B: data: {"content":"！"}\n\n

    L-->>C: 流结束
    C-->>S: Flux 完成
    S-->>B: data:[DONE]\n\n
    Note over B: EventSource 关闭连接

    B->>B: 拼接所有 chunk：你好！
```


## 4. Spring AI ChatClient.stream() 的使用

### Demo 2：换上真模型——假流换成 ChatClient.stream()

Demo 2 只做一件事：**把 Demo 1 那个假流换成真 LLM 的 chunk 流**。SSE 的壳一个字节都不动——改的只是「流里的元素从哪来」。这正是流式架构的分工：**SSE 只管传输，不关心流的内容是谁造的**。

**① pom.xml 整文件替换**（`★` 标本步新增——Spring AI 从这一步开始登场）：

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
    <artifactId>sse-demo</artifactId>
    <version>1.0.0</version>

    <properties>
        <java.version>21</java.version>
        <!-- ★ 本步新增：Spring AI 版本单独提属性——下面的 BOM 引用同一个值，升级只改这里 -->
        <spring-ai.version>2.0.0</spring-ai.version>
        <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
    </properties>

    <!-- ★ 本步新增：Spring AI 全家桶版本对齐——所有 spring-ai-* 坐标不写版本号，由 BOM 统一管 -->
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
        <!-- WebFlux 栈：内嵌 Netty 容器 + 响应式 Web——Controller 返回的 Flux 就是由它逐元素写成 SSE 帧 -->
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-webflux</artifactId>
        </dependency>
        <!-- ★ 本步新增：OpenAI 模型 starter——自动装配 ChatClient.Builder 与底层 ChatModel（DeepSeek 走 OpenAI 兼容协议） -->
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

**② application.yml 整文件替换**（模型三要素——密钥、地址、模型名，全部 `★` 本步新增；配置键规格表见 [教程 00-Agent基础与核心/01-Spring-AI框架入门 §2.2]）：

```yaml
spring:
  application:
    name: sse-demo               # 应用名：日志与运维标识，与协议无关
  ai:
    openai:
      api-key: ${DEEPSEEK_API_KEY}          # ★ 本步新增：密钥从环境变量注入——禁止硬编码
      base-url: https://api.deepseek.com    # ★ 本步新增：DeepSeek 兼容端点（OpenAI 兼容协议）
      chat:
        model: deepseek-chat                # ★ 本步新增：模型名（2.0.0 配置键直接是 chat.model）
server:
  port: 8080                     # 本篇所有 curl 都打 8080
```

**③ Controller 整类替换**（`src/main/java/com/example/ssedemo/StreamChatController.java`——壳不动，只换流的来源）：

```java
// 文件：src/main/java/com/example/ssedemo/StreamChatController.java（整类替换——假流换成真模型）
package com.example.ssedemo;

import org.springframework.ai.chat.client.ChatClient;        // ★ 本步新增
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;

/**
 * 流式聊天端点：SSE 壳与 Demo 1 完全一致，只有流的生产者换成了模型。
 */
@RestController
public class StreamChatController {

    private final ChatClient chatClient;                     // ★ 本步新增：流的内容来源

    // ★ 本步新增：注入 starter 自动装配的 Builder，构建本应用的 ChatClient（同步/流式共用这一个实例）
    public StreamChatController(ChatClient.Builder builder) {
        this.chatClient = builder.build();
    }

    // ★ 本步修改：方法体从假流换成模型的真实 chunk 流——SSE 壳（注解、返回 Flux、produces）一行没动
    @GetMapping(value = "/chat/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<String> stream(@RequestParam String message) {
        return chatClient.prompt()
                .user(message)
                .stream()        // 流式调用：模型每生成一段就发出一个元素（与 .call() 的差异见 §4.1）
                .content();      // 只取文本增量，Flux<String> 直接喂 SSE
    }
}
```

**跑起来看现象**（前提：终端里已 `export DEEPSEEK_API_KEY=...`；pom 变了，重启应用）：

```bash
mvn spring-boot:run
curl -N -G "http://localhost:8080/chat/stream" --data-urlencode "message=用一句话介绍SSE"
```

**预期现象**：帧随生成陆续到达——模型每吐一段文本就是一帧，分帧粒度 = 模型的 token 粒度（一词到半句不等），措辞因模型而异；全部生成完后连接关闭、curl 退出。一档可能的实测形态：

```text
data:SSE（Server-Sent Events）是一种

data:基于 HTTP 的服务器推送技术，它让

data:服务器可以沿着一条持久的 HTTP 连接，

data:把数据一段一段地推给浏览器。
```

对照 Demo 1：SSE 的壳一模一样（`data:` 帧、逐帧到达、推完关连接），**换的只是流的生产者**——从假流到模型，端点里一行传输逻辑都没写。§1.1 那张「8 秒空白 vs 逐字蹦出」的对照图，从此就是你的日常。

**失败排查**：

- `${DEEPSEEK_API_KEY}` 解析不到/无效 → 容器启动即 fail-fast，轮不到请求发出去（实测原文见 [教程 00-Agent基础与核心/01-Spring-AI框架入门 §1.1]）。
- 帧还是一字一蹦、间隔均匀 → 改的类没生效/应用没重启——真模型的 chunk 通常一词一组、间隔不均匀，这是与假流最直观的区别。

### 4.1 从 .call() 到 .stream()

Spring AI 2.0 的 ChatClient 提供两种调用模式：

```java
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatResponse;
import reactor.core.publisher.Flux;

// Spring AI 2.0.0

// 同步调用——等待完整回复
String result = chatClient.prompt()
        .user("什么是虚拟线程？")
        .call()
        .content();

// 流式调用——逐 chunk 返回
Flux<ChatResponse> stream = chatClient.prompt()
        .user("什么是虚拟线程？")
        .stream()
        .chatResponse();
```

| 方法 | 返回类型 | 行为 |
|------|---------|------|
| `.call()` | 同步结果 | 阻塞直到 LLM 生成完毕 |
| `.stream()` | `Flux<ChatResponse>` | 每个 chunk 是一个 ChatResponse |

精确到签名：`.stream()` 本身返回的是一个链式中间接口 `ChatClient.StreamResponseSpec`（javap 实证，`spring-ai-client-chat-2.0.0`），**三个出口方法**决定你拿到哪种流——这张表回答「`.stream()` 之后能接什么、各产出什么类型」：

| 出口方法 | 返回类型 | 语义 |
|---------|---------|------|
| `.content()` | `Flux<String>` | 只取文本增量（本文主线，直接喂 SSE） |
| `.chatResponse()` | `Flux<ChatResponse>` | 完整响应对象——token 用量、metadata、每 chunk 的 finishReason 都在 |
| `.chatClientResponse()` | `Flux<ChatClientResponse>` | 最全形态：含 Advisor 链上下文，自定义 StreamAdvisor 处理时用 |

后文 §4.2 用 `.content()`（纯文本打字机）、§4.1 用 `.chatResponse()`（要看完整对象）——选哪个出口，取决于你要不要 metadata。

### 4.2 基本流式 Controller

Demo 2 跑起来的就是这个形态。逐点拆解关键行——每部分各自承担什么、为什么这么写：

```java
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Flux;
import org.springframework.ai.chat.client.ChatClient;

// Spring AI 2.0.0 — 基本流式 Controller
@RestController
public class StreamChatController {

    private final ChatClient chatClient;

    public StreamChatController(ChatClient chatClient) {
        this.chatClient = chatClient;
    }

    @GetMapping(value = "/chat/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<String> stream(@RequestParam String message) {
        return chatClient.prompt()
                .user(message)
                .stream()
                .content();  // 返回 Flux<String>，每个元素是一个文本 chunk
    }
}
```

关键点：`produces = MediaType.TEXT_EVENT_STREAM_VALUE` 告诉 Spring WebFlux 这是一个 SSE 端点。Spring Boot 会自动设置正确的 HTTP Headers（`Content-Type: text/event-stream`）并将 `Flux<String>` 格式化为 SSE 事件。

### 4.3 结构化 SSE 事件

### Demo 3：结构化事件——给每一帧带上名字与编号

Demo 1/2 的帧只有 `data:` 一行——前端只知道「来了一段文本」，不知道「这是第几段」「流结束没有」（只能靠连接关闭来猜）。Demo 3 把帧升级为 `ServerSentEvent`：**每帧带 `id`（编号）与 `event`（名字），再加一个明确的 `done` 终态事件**。跑一次，亲眼看到帧长出新的字段行。

**Controller 整类替换**（`src/main/java/com/example/ssedemo/StreamChatController.java`）：

```java
// 文件：src/main/java/com/example/ssedemo/StreamChatController.java（整类替换——裸文本流升级为结构化事件流）
package com.example.ssedemo;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;       // ★ 本步新增
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;

/**
 * 结构化事件版流式端点：每帧 = id（编号）+ event（名字）+ data（正文），流尾追加一个 done 终态事件。
 */
@RestController
public class StreamChatController {

    private final ChatClient chatClient;

    public StreamChatController(ChatClient.Builder builder) {
        this.chatClient = builder.build();
    }

    // ★ 本步修改：返回类型 String → ServerSentEvent<String>——元素从「一段文本」变成「一个完整事件」
    @GetMapping(value = "/chat/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<String>> stream(@RequestParam String message) {
        return chatClient.prompt()
                .user(message)
                .stream()
                .content()
                .index()                                                     // ★ 本步新增：给 chunk 配上 0,1,2… 序号
                .map(t -> ServerSentEvent.<String>builder()
                        .id(String.valueOf(t.getT1() + 1))                   // ★ 本步新增：id 从 1 起单调递增（§7 断点续传的游标）
                        .event("message")                                    // ★ 本步新增：事件名——前端 addEventListener 按它分发
                        .data(t.getT2())
                        .build())
                .concatWith(Flux.just(                                       // ★ 本步新增：终态事件——「说完了」由协议明说，不等连接关闭
                        ServerSentEvent.<String>builder()
                                .event("done")
                                .data("[DONE]")
                                .build()
                ));
    }
}
```

**跑起来看现象**：

```bash
mvn spring-boot:run
curl -N -G "http://localhost:8080/chat/stream" --data-urlencode "message=用一句话介绍SSE"
```

**预期现象**：每一帧从一行 `data:` 变成了「三行字段 + 空行」（字段行顺序 = `id` → `event` → `data`，spring-web 实证；注意各字段行 `字段名:值` 之间**没有空格**——`ServerSentEvent.format()` 逐字 `append(字段名).append(':')`，冒号后空格只是 SSE 规范允许的手写习惯，spring-web 不这么写），流尾多一个 `done` 事件（措辞因模型而异）：

```text
id:1
event:message
data:SSE（Server-Sent Events）是一种

id:2
event:message
data:基于 HTTP 的服务器推送技术，它让

event:done
data:[DONE]

```

这些新字段各管一件事：`event:` 是**分发**用的——浏览器端 `addEventListener("message", ...)` 收文本、`addEventListener("done", ...)` 收终态，§4.3 的 JavaScript 就是干这个的；`id:` 此刻埋个伏笔——**连接断了重连时，浏览器会自动把最后收到的 id 放进 `Last-Event-ID` 请求头发回服务端**，§7 的断点续传整个建立在这个字段上。字段不设会怎样，下一节的规格表逐字段讲透。

直接返回 `Flux<String>` 虽然简单，但前端拿到的只有纯文本。如果需要携带更多元数据（如 chunk 序号、是否结束），用 `ServerSentEvent` 包装：

```java
import org.springframework.http.codec.ServerSentEvent;

// Spring AI 2.0.0 — 结构化 SSE 事件
// 位置：StreamChatController 的 stream()——与 Demo 3 同型，id 改用时间戳（另一种装配写法）
@GetMapping(value = "/chat/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
public Flux<ServerSentEvent<String>> stream(@RequestParam String message) {
    return chatClient.prompt()
            .user(message)
            .stream()
            .content()
            .map(chunk -> ServerSentEvent.<String>builder()
                    .event("message")              // 事件类型
                    .id(String.valueOf(System.currentTimeMillis()))  // 事件 ID
                    .data(chunk)                    // 事件数据
                    .build())
            .concatWith(Flux.just(
                    ServerSentEvent.<String>builder()
                            .event("done")          // 结束事件
                            .data("[DONE]")
                            .build()
            ));
}
```

`ServerSentEvent` 与其 Builder 的完整规格（javap 实证，`spring-web 7.0.8`）——这张表回答「SSE 事件的每个协议字段对应 Builder 上哪个方法、不设会怎样」：

**`ServerSentEvent.builder()` 返回的 `Builder<T>`（5 个字段方法 + 构建）**：

| 方法 | 参数类型 | 对应 SSE 协议字段 | 不设置时 |
|------|---------|------------------|---------|
| `id(String)` | `String` | `id:` ——断线重连时浏览器自动放进 `Last-Event-ID` 头（§7 续传的锚点） | 事件无 id，重连从头开始 |
| `event(String)` | `String` | `event:` ——前端 `addEventListener` 按它分发 | 走默认通道，前端只能用 `onmessage` 收 |
| `data(T)` | `T`（泛型即载荷类型） | `data:` ——事件正文 | 纯注释/控制事件（配 `comment` 用） |
| `retry(Duration)` | `Duration` | `retry:` ——建议浏览器的重连间隔 | 浏览器用自己默认的退避策略 |
| `comment(String)` | `String` | `:` 开头的注释行——前端不处理，做心跳用（§10.3） | 无注释行 |
| `build()` | —— | —— | 构建 `ServerSentEvent<T>` |

**`ServerSentEvent<T>` 本体**（`final` 类）：访问器 `id()` / `event()` / `retry()` / `comment()` / `data()` 与字段一一对应，另有 `format()` 输出协议文本形态；静态工厂 `builder()` 与 `builder(T)`（带初始 data）两个重载。

> Spring Boot / WebFlux 侧**没有** SSE 专属配置键——`Content-Type: text/event-stream` 只由 `produces = MediaType.TEXT_EVENT_STREAM_VALUE` 声明（§4.2），流的行为治理（心跳、超时、缓冲）全部是代码层与反代层的事（§10）。找不到 `spring.sse.*` 之类的键是正常的，别去找。

前端可以根据 `event` 字段区分不同事件类型：

```javascript
const eventSource = new EventSource("/chat/stream?message=你好");

eventSource.addEventListener("message", (event) => {
    // 收到一个文本 chunk
    appendToUI(event.data);
});

eventSource.addEventListener("done", (event) => {
    // 流结束
    eventSource.close();
    hideLoadingIndicator();
});
```

### 4.4 带错误处理的流式响应

```java
// Spring AI 2.0.0 — 完整的错误处理
// 位置：StreamChatController 的 stream()——在 Demo 3 的事件装配上追加 onErrorResume 错误事件
@GetMapping(value = "/chat/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
public Flux<ServerSentEvent<String>> stream(@RequestParam String message) {
    return chatClient.prompt()
            .user(message)
            .stream()
            .content()
            .map(chunk -> ServerSentEvent.<String>builder()
                    .event("message")
                    .data(chunk)
                    .build())
            .onErrorResume(error -> {
                // 发生错误时发送错误事件，而不是直接断开连接
                return Flux.just(
                        ServerSentEvent.<String>builder()
                                .event("error")
                                .data("生成失败：" + error.getMessage())
                                .build()
                );
            })
            .concatWith(Flux.just(
                    ServerSentEvent.<String>builder()
                            .event("done")
                            .data("[DONE]")
                            .build()
            ));
}
```

```javascript
eventSource.addEventListener("error", (event) => {
    showErrorToUI(event.data);     // 显示错误信息
    eventSource.close();
});
```

### 4.5 工具调用与流式的交织：`stream()` 遇到 tool call 会怎样？

Agent 场景下，流式响应和工具调用会交织出现——用户问"我的订单到哪了"，Agent 要先调 `queryOrder` 工具，拿到结果后才开始流式生成文本。理解 `stream()` 对 tool call 的处理方式，是设计前端事件协议的前提。

**框架默认行为**：Spring AI 的工具调用循环对 `stream()` 同样生效，拆成三点看：

- **循环由谁承担**：2.0.0 起工具调用循环由 `ToolCallingAdvisor` 承担——注册了工具的 `ChatClient` 自动插入该 Advisor（`AdvisorParams.toolCallingAdvisorAutoRegister(false)` 可关闭自动注册、改为手动循环）。
- **循环在哪发生**：框架在流式管道内部完成“收到工具调用 → 执行工具 → 把结果回灌模型 → 继续生成”的循环。
- **对流的体感影响**：**文本 chunk 会出现一段空窗**（工具执行期间没有任何内容下发），随后恢复。从纯文本流的视角看，这段空窗就是“Agent 正在干活但界面没反应”，用户体验的坑正在这里。

完整的事件语义在 [教程 10-React前端与AgenticUI/04-流式工具调用与事件协议] 展开，执行链源码见 [教程 05-SpringAI核心机制/09-流式执行链源码解析]。

```mermaid
sequenceDiagram
    participant B as 浏览器
    participant S as WebFlux
    participant C as ChatClient.stream()
    participant T as 工具（queryOrder）

    B->>S: GET /chat/stream
    S->>C: prompt().stream()
    Note over C: 第 1 轮：模型返回工具调用
    C->>T: 执行 queryOrder（期间无 chunk 下发——空窗）
    T-->>C: 订单数据
    Note over C: 第 2 轮：工具结果回灌，模型开始生成
    C-->>S: chunk: "您的订单"
    S-->>B: event:message
    C-->>S: chunk: "已到杭州转运中心"
    S-->>B: event:message
    C-->>S: 流完成
    S-->>B: event:done
```

**前端如何收到"正在调用工具"状态**：SSE 是单向下行流，状态信息只能与文本 chunk **多路复用**在同一条流上——用 `ServerSentEvent.event()` 的事件类型区分通道（`message` = 文本增量，`tool_status` = 工具状态，`done`/`error` = 终态）：

```java
// Spring AI 2.0.0 — 概念代码：内容流与工具状态流多路复用
// 状态事件的产生方式（自定义 StreamAdvisor / 工具回调侧发信号）见教程 05-SpringAI核心机制/08-SSE流式通信，
// 真实 API 见教程 23-SpringAI2-API基准
Flux<ServerSentEvent<String>> textStream = chatClient.prompt()
        .user(message)
        .stream()
        .content()
        .map(chunk -> ServerSentEvent.<String>builder()
                .event("message")                 // 通道 1：文本增量
                .data(chunk)
                .build());

Flux<ServerSentEvent<String>> toolStatus = toolEventSink.asFlux()   // 工具回调侧推送
        .map(status -> ServerSentEvent.<String>builder()
                .event("tool_status")             // 通道 2：工具执行状态
                .data(status)                     // 如 {"tool":"queryOrder","phase":"running"}
                .build());

return Flux.merge(textStream, toolStatus);        // 两路合流，前端按 event 字段分发
```

```javascript
// 前端按事件类型分发：文本进对话气泡，状态进"正在查询订单…"提示条
eventSource.addEventListener("message", (e) => appendToUI(e.data));
eventSource.addEventListener("tool_status", (e) => showToolIndicator(JSON.parse(e.data)));
```

**另一种取舍**：关闭 `ToolCallingAdvisor` 的自动注册（`AdvisorParams.toolCallingAdvisorAutoRegister(false)`；2.0.0 起 1.x 的 `internalToolExecutionEnabled` 选项已移除），让 tool call 以 chunk 形式出现在流里，由你的代码执行工具、手动发起第二轮 `stream()`。好处是工具执行完全可控（可加审批/审计/超时），代价是要自己管理多轮拼接——这是 HITL 审批与 [教程 11-企业级架构主干/09-Human-in-the-Loop与审批流] 的技术基础。


## 5. WebFlux Flux 流式响应深入

### 5.1 Flux 的流式语义

`Flux<T>` 是 Reactor 中的异步序列，代表 0 到 N 个元素的流。在 WebFlux 中，`Flux` 被直接映射为 SSE 流：

`Flux` 的每个元素到达时，WebFlux 就把它写成一个 SSE 帧——元素与帧一一对应：

| 时刻 | Flux 元素到达 | 写出的 SSE 帧 |
|------|--------------|--------------|
| 0.3s | 元素 1 | `data: 元素1\n\n` |
| 0.6s | 元素 2 | `data: 元素2\n\n` |
| 0.9s | 元素 3 | `data: 元素3\n\n` |
| 1.2s | 元素 4 | `data: 元素4\n\n` |
| 1.5s | 元素 5 | `data: 元素5\n\n` |
| — | 完成信号 | 连接正常关闭 |

关键读法：**帧不是等全部元素到齐才发的**——每行都是"到达即写"，这正是 §1.1 首字时间的来源；`\n\n` 双换行是 SSE 协议的帧分隔符。

每个 Flux 元素在发出的瞬间，就被写入 HTTP 响应体——不需要等所有元素都就绪。

### 5.2 链式操作

Flux 支持丰富的链式操作，可以在流式传输过程中做处理：

```java
// Spring AI 2.0.0 — Flux 链式处理
// 位置：StreamChatController（Demo 2 基线）的 stream()——本步整方法替换为链式版
@GetMapping(value = "/chat/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
public Flux<String> stream(@RequestParam String message) {
    return chatClient.prompt()
            .user(message)
            .stream()
            .content()
            // 过滤空 chunk
            .filter(chunk -> chunk != null && !chunk.isBlank())
            // 缓冲：每 3 个 chunk 合并一次（减少前端渲染次数）
            .buffer(3)
            .map(chunks -> String.join("", chunks))
            // 限流：每 50ms 最多发一个事件（平滑突发，控制下发速率）
            // 注意这是"限流"不是"背压"——背压是消费者向生产者传导需求，
            // delayElements 只是把匀速下发强加给下游，见 §5.5
            .delayElements(Duration.ofMillis(50));
}
```

> **术语澄清**：`delayElements` 常被误称为"背压"。它做的是**限流**——生产端按固定节奏下发，与消费者是否处理得过来无关。真正的**背压**是消费者把自己的处理能力（request(n)）反向传导给生产者，让上游按需生产，见 §5.5 与 [教程 03-WebFlux与响应式编程/02-背压与流量控制]。

### 5.3 合并多个流

在多 Agent 场景中，你可能需要将多个 Agent 的流式输出合并：

```java
// Spring AI 2.0.0 — 合并多个 Agent 的流
// 位置：任一 Controller 方法；researchAgent / analysisAgent 是另外两个装配好的 ChatClient（姿势同 Demo 2 的构造器）
@GetMapping(value = "/chat/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
public Flux<String> multiAgentStream(@RequestParam String message) {
    Flux<String> researchStream = researchAgent.prompt()
            .user("研究：" + message)
            .stream()
            .content()
            .map(chunk -> "[研究] " + chunk);

    Flux<String> analysisStream = analysisAgent.prompt()
            .user("分析：" + message)
            .stream()
            .content()
            .map(chunk -> "[分析] " + chunk);

    // 交替合并两个流
    return researchStream.mergeWith(analysisStream);
}
```

### 5.4 会话记忆 + 流式：真实行为只有一个口径

先给结论（依据 [教程 23-SpringAI2-API基准/00-Advisor与ChatMemory §流式调用与记忆写入]），两条口径一句话记住：**Advisor 在，流式自动写；Advisor 不在，谁都不写**。

- **自动写**：只要 ChatClient 上注册了 `MessageChatMemoryAdvisor`，`call()` 和 `stream()` 都会自动写记忆——记忆 Advisor 同时实现了同步与流式两个接口，在流式路径上于**流完成后聚合并写入完整回复**。
- **唯一例外**：会发生“不写记忆”的只有一种情况——**你没有注册记忆 Advisor，而是自己 `stream().content()` 裸消费流**，框架没有切入点替你写。

```java
// Spring AI 2.0.0 — 流式 + 会话记忆（正确口径）
// 前提：构建 ChatClient 时已 defaultAdvisors(MessageChatMemoryAdvisor...)
@GetMapping(value = "/chat/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
public Flux<String> streamWithMemory(
        @RequestParam String message,
        @RequestParam String sessionId
) {
    return chatClient.prompt()
            .user(message)
            .advisors(spec -> spec.param(ChatMemory.CONVERSATION_ID, sessionId))
            .stream()
            .content();
            // 不需要手动写入：MessageChatMemoryAdvisor 在流完成后自动聚合完整回复并写入 ChatMemory
            // （本例未注册记忆 Advisor 时，下面的日志就是"记忆没写"的第一现场）
}
```

两个必须知道的边界：

- **① 流被取消/中断时，“流完成后写入”不会发生**：客户端断开（§10.4 的 `doOnCancel`）或上游异常中止时，这轮助手回复大概率没进记忆，下一轮对话模型会“失忆”；对断点续传敏感的场景要在 `doOnCancel`/`doOnError` 里把已收到的部分内容手动落盘（§7.3）。
- **② 写入的是聚合后的完整回复**：中间 chunk 不会逐条入库，这对语义正确性是好事，但意味着流式部分结果的可用性完全依赖你自己的落盘逻辑。

> → [教程 00-Agent基础与核心/04-记忆与会话管理]：ChatMemory 的完整机制。
> → [教程 23-SpringAI2-API基准/00-Advisor与ChatMemory]：流式与记忆写入的权威口径。

### 5.5 真正的背压：慢消费者与取消传播

背压在 SSE 场景有个特殊现实：**HTTP 响应体没有应用层的 request(n)**——浏览器 TCP 窗口和容器写缓冲才是真正的"消费者信号"。当客户端消费慢（弱网、标签页后台节流）时，未写出的数据会在服务端积压。Reactor 的 WebFlux 写路径感知到 TCP 背压后会向上游传导（暂停向 LLM 连接读取），但积压与慢消费者需要显式策略：

```java
// Spring AI 2.0.0 — 慢消费者治理：丢弃 + 超时 + 取消传播
// 位置：StreamChatController 的 stream() 返回链——在 Demo 2 的链上追加两个算子
return chatClient.prompt()
        .user(message)
        .stream()
        .content()
        // 慢消费者消化不动就丢帧：UI 会少几个 chunk，
        // 换来 EventLoop 不被慢连接拖垮（打字机场景丢帧几乎无感）
        .onBackpressureDrop(dropped -> log.debug("dropped chunk: {}", dropped))
        // 候选替代：onBackpressureLatest()（只保最新）或 onBackpressureBuffer(n, BufferOverflowStrategy.ERROR)（有界缓冲，满则失败）
        // 注意：1.x 的 onBackpressureBuffer(n, boolean) 双参布尔重载在 reactor-core 3.x 已不存在（javap 3.8.6 实证）
        // 整流兜底：上游停顿超过 2 分钟视为异常，转 onError（§4.4 的 error 事件）
        .timeout(Duration.ofMinutes(2));
```

> **WebFlux 铁律**：这条链路里**禁止**出现 `block()`/`blockLast()`/`Thread.sleep()`——Controller 返回 Flux 后由框架在合适线程上驱动，任何阻塞都会卡死 EventLoop；确需阻塞计算（如重 IO）用 `Mono.fromCallable(...).subscribeOn(Schedulers.boundedElastic())`。慢消费者与算子选择的完整推演见 [教程 03-WebFlux与响应式编程/02-背压与流量控制]。

**取消传播**是背压的孪生机制。客户端断开连接时会发生两件事：

- **信号上行**：WebFlux 会向上游发出 `cancel` 信号——`doOnCancel` 能感知（§10.4）；但**取消传播有一条实证边界：cancel 在 Reactor 订阅链上完整传播，到 ChatModel 桥即止——2.0.0 的 OpenAI 桥没有取消钩子，LLM 侧继续生成、继续计费到本轮自然结束**（实测口径 → [教程 05-SpringAI核心机制/09-流式执行链源码解析 §3.2]）。这意味着“用户点停止”= 前端停止渲染 + 服务端订阅链止损（不再推帧、释放服务端资源），上游 Token 消耗不会立即停止——真正的止损要靠寿命治理（空闲超时 + 每用户并发流上限）。
- **副作用收尾**：要防止取消后遗留副作用（如记忆半写、工具已执行未记录），在 `doOnCancel`/`doFinally` 里收尾，见 [教程 15-架构师进阶/16-响应式错误处理]。


## 6. 前端 EventSource 对接

### 6.1 基本用法

```javascript
// 前端 JavaScript — EventSource 对接 SSE

function streamChat(message) {
    // 显示加载状态
    showLoadingIndicator();

    // 创建 EventSource 连接
    const eventSource = new EventSource(
        `/chat/stream?message=${encodeURIComponent(message)}`
    );

    let fullResponse = "";

    // 接收消息事件
    eventSource.onmessage = function(event) {
        if (event.data === "[DONE]") {
            // 流结束
            eventSource.close();
            hideLoadingIndicator();
            console.log("完整回复：", fullResponse);
            return;
        }
        // 追加内容到 UI
        fullResponse += event.data;
        appendToUI(event.data);
    };

    // 错误处理
    eventSource.onerror = function(event) {
        console.error("SSE 连接错误");
        eventSource.close();
        hideLoadingIndicator();
        showError("连接中断，请重试");
    };
}

// 使用
streamChat("什么是虚拟线程？");
```

### 6.2 使用 POST 请求的 SSE

EventSource 原生只支持 GET 请求。如果需要发送 POST 请求（如携带复杂 JSON Body），使用 `fetch` + ReadableStream：

```javascript
// 前端 JavaScript — 用 fetch 实现 SSE（支持 POST）

async function streamChatPost(message, sessionId) {
    const response = await fetch("/chat/stream", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ message, sessionId })
    });

    const reader = response.body.getReader();
    const decoder = new TextDecoder();

    let fullResponse = "";
    let buffer = "";

    while (true) {
        const { done, value } = await reader.read();
        if (done) break;

        buffer += decoder.decode(value, { stream: true });

        // 按 SSE 格式分割（双换行分隔事件）
        const events = buffer.split("\n\n");
        buffer = events.pop(); // 最后一个可能不完整，留在 buffer

        for (const event of events) {
            const lines = event.split("\n");
            for (const line of lines) {
                if (line.startsWith("data: ")) {
                    const data = line.slice(6);
                    if (data === "[DONE]") {
                        return fullResponse;
                    }
                    fullResponse += data;
                    appendToUI(data);
                }
            }
        }
    }
    return fullResponse;
}
```


一个实证坑现在挑明：上面的解析器按 `data: `（**带空格**）匹配前缀、`slice(6)` 取内容——而 Spring WebFlux 写出的帧是 `data:内容`（**无空格**，Demo 1 见过），这套判断会把每一帧都漏在门外，对接自家 WebFlux 端点要把前缀改成 `"data:"`、切片改成 `slice(5)`。浏览器原生 EventSource 没这个问题——SSE 规范要求解析器剥掉冒号后的至多一个空格，两种形态通吃。手写解析前先 `curl -N` 看一眼你的服务端到底发哪种形态。
Spring 端对应 POST 端点：

```java
// Spring AI 2.0.0 — POST 流式端点
// 位置：streamPost 追加进 StreamChatController；ChatRequest 是跨端点共享的请求体——独立一个顶层 record 文件（一个 public 顶层类型一个 .java）
@PostMapping(value = "/chat/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
public Flux<String> streamPost(@RequestBody ChatRequest request) {
    return chatClient.prompt()
            .user(request.message())
            .advisors(spec -> spec.param(ChatMemory.CONVERSATION_ID, request.sessionId()))
            .stream()
            .content();
}

public record ChatRequest(String message, String sessionId) {}
```

### 6.3 自动重连

SSE 的 EventSource 原生支持自动重连。服务器断连后，浏览器会在几秒后自动重新连接：

```javascript
const eventSource = new EventSource("/chat/stream?message=你好");

eventSource.onopen = function() {
    console.log("SSE 连接已建立");
};

eventSource.onerror = function(event) {
    // EventSource 会自动尝试重连
    // readyState: 0=连接中, 1=已连接, 2=已关闭
    if (eventSource.readyState === EventSource.CLOSED) {
        console.log("连接已关闭，不再重连");
    } else {
        console.log("连接断开，将自动重连...");
    }
};
```

你可以在服务端通过 `retry:` 字段控制重连间隔：

```java
// 在 Flux 的开头发送 retry 指令
// 位置：StreamChatController——对 Demo 2 的流 startWith 一个 retry+comment 配置事件
Flux<ServerSentEvent<String>> stream = chatClient.prompt()
        .user(message)
        .stream()
        .content()
        .map(chunk -> ServerSentEvent.<String>builder().data(chunk).build())
        .startWith(
                ServerSentEvent.<String>builder()
                        .retry(Duration.ofSeconds(3))  // 重连间隔 3 秒
                        .comment("retry-config")
                        .build()
        );
```

### 6.4 React 中的使用

```jsx
// React 组件 — SSE 流式聊天
import { useState, useRef } from 'react';

function ChatComponent() {
    const [messages, setMessages] = useState([]);
    const [streamingText, setStreamingText] = useState("");
    const eventSourceRef = useRef(null);

    const sendMessage = (text) => {
        // 添加用户消息
        setMessages(prev => [...prev, { role: 'user', content: text }]);
        setStreamingText("");

        // 建立 SSE 连接
        const eventSource = new EventSource(
            `/chat/stream?message=${encodeURIComponent(text)}`
        );
        eventSourceRef.current = eventSource;

        let buffer = "";

        eventSource.onmessage = (event) => {
            if (event.data === "[DONE]") {
                eventSource.close();
                setMessages(prev => [...prev, { role: 'assistant', content: buffer }]);
                setStreamingText("");
                return;
            }
            buffer += event.data;
            setStreamingText(buffer);  // 实时更新打字机效果
        };

        eventSource.onerror = () => {
            eventSource.close();
            setStreamingText("");
        };
    };

    const stopStream = () => {
        eventSourceRef.current?.close();
    };

    return (
        <div>
            {messages.map((msg, i) => (
                <div key={i} className={msg.role}>{msg.content}</div>
            ))}
            {streamingText && <div className="assistant streaming">{streamingText}</div>}
            <button onClick={() => sendMessage("你好")}>发送</button>
            <button onClick={stopStream}>停止</button>
        </div>
    );
}
```


## 7. 断点续传：Last-Event-ID 与服务端事件缓冲

### 7.1 自动重连的缺口：重连 ≠ 续传

§6.3 的 EventSource 自动重连解决"连接断了"，但**不解决"内容丢了"**——重连后服务器从哪继续发？如果重连后从头重发，用户会看到回复"重播"；如果直接从当前生成进度发，断开期间的 chunk 就永远丢了。SSE 协议原生给了半个答案：

- 每个事件可带 `id:` 字段（§4.3 里 `ServerSentEvent.id(...)`）；
- EventSource **断线重连时自动携带最后收到的事件 ID**，放在 `Last-Event-ID` 请求头里。

协议只负责"把断点位置告诉服务器"，**从断点恢复的能力要服务端自己建**——这就是事件缓冲回放设计。

### 7.2 服务端事件缓冲 + 按 Last-Event-ID 回放

设计三件套：**单调递增的事件 ID、按会话的事件环形缓冲、重连时的差量回放**。

断线回放（Last-Event-ID 续传）的完整时序——从正常下发到断点续传或降级：

```mermaid
sequenceDiagram
    autonumber
    participant B as 浏览器（连接 1）
    participant BUF as 会话缓冲区（环形，最近 N 条）
    participant B2 as 浏览器（连接 2，重连）

    Note over B,BUF: 正常下发阶段
    B->>BUF: 连接建立
    BUF-->>B: id=1..8 依次下发
    Note over B: 第 5 条后网络断开
    B2->>BUF: 自动重连<br/>Header: Last-Event-ID: 5
    alt 缓冲区能命中 id>5
        BUF-->>B2: 回放 6、7、8（回放期不发增量）
        Note over B2: 对齐进度后转入实时下发
    else 缓冲被覆盖 / 无会话
        BUF-->>B2: 无法续传——告知前端从当前进度继续
    end
```

读图要点：续传的全部魔法在两个位置——服务端留一个环形缓冲（丢得起旧事件），重连请求自带 `Last-Event-ID` 游标（浏览器 EventSource 自动带，服务端按游标找差集）；命中就补差、不命中就降级，两种结局都有明确出路。

服务端实现要点（简化示例）：

```java
// Spring AI 2.0.0 — 概念代码：按 Last-Event-ID 差量回放
// 会话缓冲建议放内存 LRU（热点会话）+ 可选 Redis（跨实例），见教程 10-React前端与AgenticUI/00-React入门与现代前端工程 多实例讨论
@GetMapping(value = "/chat/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
public Flux<ServerSentEvent<String>> streamResume(
        @RequestParam String message,
        @RequestHeader(name = "Last-Event-ID", required = false) Long lastEventId,
        @RequestParam String sessionId) {

    SessionBuffer buffer = sessionBuffers.get(sessionId);   // 每会话的环形缓冲

    Flux<ServerSentEvent<String>> replay = (buffer != null && lastEventId != null)
            ? buffer.replayAfter(lastEventId)               // 回放断线期间的事件
            : Flux.empty();

    Flux<ServerSentEvent<String>> live = chatClient.prompt()
            .user(message)
            .stream()
            .content()
            .index()                                        // 0,1,2... 天然的单调递增 ID
            .map(t -> ServerSentEvent.<String>builder()
                    .id(String.valueOf(t.getT1() + 1))      // 与 Last-Event-ID 对齐
                    .event("message")
                    .data(t.getT2())
                    .build());

    return replay.concatWith(live);                         // 先回放，再续实时
}
```

三个工程约束，逐条钉死：

- **① ID 必须单调**：乱序 ID 会让 EventSource 的去重逻辑失效。
- **② 缓冲有界**：环形缓冲保留最近 N 条，超龄回放请求只能降级，见 §7.3 的部分结果。
- **③ 生成仍在进行时才谈得上“续传”**：如果生成已结束（LLM 调用已取消，见 §5.5 取消传播），重连后能回放的只有缓冲里已有的部分。

多实例部署时缓冲与连接可能不在同一实例，需要粘性路由或把缓冲外置——完整的多页面/多实例会话治理见 [教程 11-企业级架构主干/05-多页面流式响应与会话管理]。

一个常见误读要在此消除：**这里的“断点续传”是事件序号级的，不需要做字节偏移**。两种“续传”各管各的协议，摆在一起看就分清了：

- **文件下载做 Range**：字节偏移续传（HTTP `Range: bytes=...`）的适用面是**文件下载**——那份内容是固定的字节序列，断点天然等于字节偏移。
- **SSE 做 Last-Event-ID**：SSE 语义流是持续生成的事件序列，没有固定总长度，也没有稳定的字节语义——缓冲会随序列化格式、压缩、心跳注入而变化，同一个“字节偏移”在重连前后无法稳定对应到“第几个事件”。所以 SSE 按**事件序号**（`Last-Event-ID`）续传即可——回放从下一个事件开始，天然对齐模型生成的 chunk 粒度。

一句话分工：**文件下载做 Range，SSE 做 Last-Event-ID**，各用各的协议机制，不要混用。

### 7.3 流式中断后的部分结果处理

"断了"之后服务端要回答两个问题：**已生成的部分内容怎么用？未完成的部分怎么交代？**

```java
// Spring AI 2.0.0 — 中断时的部分结果落盘（与 §5.4 的记忆边界互补）
// 位置：StreamChatController 的流上；persistPartial(sessionId, text) 是你自己的落盘方法——文字示意：把已生成字符串写入会话存储即可
StringBuilder partial = new StringBuilder();

return chatClient.prompt()
        .user(message)
        .stream()
        .content()
        .doOnNext(partial::append)                          // 顺手累积已生成内容
        .doOnCancel(() -> {                                 // 客户端断开
            persistPartial(sessionId, partial.toString());  // 部分结果落盘，供重连续传/下一轮兜底
            log.info("stream cancelled at {} chars", partial.length());
        })
        .doOnError(e -> persistPartial(sessionId, partial.toString()));
```

部分结果的三个消费出口，按体验从好到差：

| 出口 | 做法 | 适用 |
|------|------|------|
| **续传** | §7.2 的回放机制，前端无缝接上 | 中断时间短、缓冲还在 |
| **续写** | 下一轮请求把部分结果作为上下文（"接着上文继续，不要重复"） | 部分内容有保留价值 |
| **截断标记** | 在会话历史里给部分回复打 `[已中断]` 标记，模型知道上次没说完 | 部分内容已不可用，但需防止模型"假装说完了" |

注意与 §5.4 的呼应：取消时 `MessageChatMemoryAdvisor` 不会写入这轮回复——**部分结果必须自己落盘**，它同时服务"续传缓冲"和"下一轮上下文"两个用途，一份数据两处价值。


## 8. SSE vs WebSocket：如何选型

### 8.1 技术对比

SSE 与 WebSocket 的特性逐项对照（✓/✗ 就是选型的得分表）：

| 特性 | SSE | WebSocket |
|------|-----|-----------|
| 协议底座 | ✅ 基于 HTTP，无需额外协议 | ❌ 需要独立的 WS 协议 |
| 通信方向 | ❌ 服务器→客户端单向 | ✅ 双向全双工 |
| 消息格式 | 文本流（`data:` 帧） | ✅ 支持任意消息格式 |
| 断线重连 | ✅ 浏览器原生自动重连（带 Last-Event-ID） | ❌ 需要手动处理重连 |
| 穿透代理/防火墙 | ✅ 就是普通 HTTP 响应 | ❌ 可能被拦截 |
| 客户端→服务端 | ❌ 原生 EventSource 只支持 GET，不能复用连接发送 | ✅ 同一连接可发 |

一句话选型：**服务器单向推（LLM token 流、进度、通知）选 SSE**——HTTP 兼容与自动重连是免费送的；真正需要双向（协作白板、聊天室互发）才付 WebSocket 的复杂度。

### 8.2 详细对比表

| 维度 | SSE | WebSocket |
|------|-----|-----------|
| **通信方向** | 单向（服务器→客户端） | 双向 |
| **底层协议** | HTTP | 独立的 WS 协议 |
| **浏览器支持** | EventSource（原生） | WebSocket（原生） |
| **自动重连** | 内置 | 需手动实现 |
| **代理/防火墙** | 友好（走 HTTP） | 可能被拦截 |
| **连接数限制** | 浏览器对同源有 6 连接限制 | 无特殊限制 |
| **消息格式** | 文本（text/event-stream） | 文本和二进制 |
| **实现复杂度** | 低 | 中 |
| **适合场景** | LLM 流式输出、通知推送 | 实时聊天、游戏、协同编辑 |

### 8.3 决策树

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    START["需要实时通信"] --> Q1{"主要是<br/>服务器→客户端？"}
    Q1 -->|"是"| Q2{"需要客户端<br/>通过同一连接发送？"}
    Q2 -->|"否"| SSE["✅ 选 SSE"]
    Q2 -->|"是，频繁发送"| WS["✅ 选 WebSocket"]
    Q1 -->|"否，双向频繁"| WS
    Q2 -->|"偶尔发送"| Q3{"可以用<br/>HTTP POST 补充吗？"}
    Q3 -->|"可以"| SSE
    Q3 -->|"不可以"| WS

    style SSE fill:#c8e6c9
    style WS fill:#fff9c4
```

### 8.4 Agent 场景下的选择

对于 Agent 应用，绝大多数场景**SSE 是正确的选择**：

- **Agent 回复** → SSE（LLM 输出是服务器→客户端的单向流）
- **用户输入** → 普通 HTTP POST（一次性发送，不需要保持连接）
- **会话管理** → REST API（创建/查询/删除会话）

只有以下场景才需要 WebSocket：
- 多人实时协作（需要双向频繁通信）
- Agent 需要主动推送通知（如异步任务完成通知）
- 游戏或实时交互场景


## 9. 完整示例：流式聊天 Controller

```java
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.MessageChatMemoryAdvisor;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.MessageWindowChatMemory;
import org.springframework.ai.chat.memory.InMemoryChatMemoryRepository;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Flux;
import java.time.Duration;

// Spring AI 2.0.0 — 完整的流式聊天 Controller
@RestController
@RequestMapping("/api/chat")
public class StreamChatController {

    private final ChatClient chatClient;

    public StreamChatController(ChatClient.Builder builder) {
        this.chatClient = builder
                .defaultSystem("你是一个智能助手，用中文回答用户问题。")
                .defaultAdvisors(
                        // 真实组合: MessageWindowChatMemory(窗口策略) + InMemoryChatMemoryRepository(存储)
                        // 参考 [教程 23-SpringAI2-API基准/00-Advisor与ChatMemory]
                        MessageChatMemoryAdvisor.builder(
                                MessageWindowChatMemory.builder()
                                        .chatMemoryRepository(new InMemoryChatMemoryRepository())
                                        .maxMessages(20)
                                        .build())
                                .build()
                )
                .build();
    }

    // GET 方式（简单场景）
    @GetMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<String>> streamGet(
            @RequestParam String message,
            @RequestParam(required = false, defaultValue = "default") String sessionId
    ) {
        return buildStream(message, sessionId);
    }

    // POST 方式（推荐——支持复杂请求体）
    @PostMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<String>> streamPost(
            @RequestBody ChatRequest request
    ) {
        return buildStream(request.message(), request.sessionId());
    }

    private Flux<ServerSentEvent<String>> buildStream(String message, String sessionId) {
        return chatClient.prompt()
                .user(message)
                .advisors(spec -> spec.param(ChatMemory.CONVERSATION_ID, sessionId))
                .stream()
                .content()
                .filter(chunk -> chunk != null && !chunk.isEmpty())
                .map(chunk -> ServerSentEvent.<String>builder()
                        .event("message")
                        .data(chunk)
                        .build())
                .onErrorResume(error -> Flux.just(
                        ServerSentEvent.<String>builder()
                                .event("error")
                                .data("服务暂时不可用：" + error.getMessage())
                                .build()
                ))
                .concatWith(Flux.just(
                        ServerSentEvent.<String>builder()
                                .event("done")
                                .data("[DONE]")
                                .build()
                ));
    }

    public record ChatRequest(String message, String sessionId) {}
}
```


## 10. 流式响应的注意事项

### 10.1 代理和超时

很多反向代理（Nginx、API Gateway）有默认的响应超时和缓冲设置。流式响应需要特殊配置——下面的 Nginx 样例就干两件事：禁用缓冲、延长超时：

```nginx
location /chat/stream {
    proxy_pass http://backend;
    proxy_set_header Connection '';
    proxy_http_version 1.1;
    proxy_buffering off;        # 关闭缓冲——关键！
    proxy_cache off;            # 关闭缓存
    chunked_transfer_encoding on;
    proxy_read_timeout 300s;    # 延长读超时到 5 分钟
}
```

如果 `proxy_buffering` 没有关闭，Nginx 会缓存整个响应，等 LLM 生成完才一次性发给客户端——完全失去流式效果。

### 10.2 浏览器连接数限制

HTTP/1.1 下，浏览器对同一域名的并发连接数有限制（通常 6 个）。如果多个标签页同时建立 SSE 连接，可能耗尽连接池。解决方案：

- 使用 HTTP/2（多路复用，无连接数限制）
- 用单个 SSE 连接 + 消息复用（一个连接服务多个会话）

### 10.3 心跳保活

长时间没有数据的 SSE 连接可能被中间代理断开。定期发送心跳保持连接：

```java
// Spring AI 2.0.0 — SSE 心跳保活
// 位置：StreamChatController（§9 完整形态）——buildStream 整方法替换为心跳版
private Flux<ServerSentEvent<String>> buildStream(String message, String sessionId) {
    // 心跳流：每 15 秒发一个注释事件（不影响前端）
    Flux<ServerSentEvent<String>> heartbeat = Flux.interval(Duration.ofSeconds(15))
            .map(i -> ServerSentEvent.<String>builder()
                    .comment("heartbeat")  // 注释事件，前端不处理
                    .build());

    // 数据流
    Flux<ServerSentEvent<String>> data = chatClient.prompt()
            .user(message)
            .stream()
            .content()
            .map(chunk -> ServerSentEvent.<String>builder().data(chunk).build())
            .concatWith(Flux.just(
                    ServerSentEvent.<String>builder().event("done").data("[DONE]").build()
            ));

    // 合并：心跳和数据流交替
    return heartbeat.mergeWith(data)
            .takeUntil(event -> "done".equals(event.event()));
}
```

### 10.4 客户端取消请求

用户点击"停止"按钮时，前端应主动关闭 SSE 连接：

```javascript
let currentEventSource = null;

function startStream(message) {
    currentEventSource = new EventSource(`/chat/stream?message=${message}`);
    // ...
}

function stopStream() {
    if (currentEventSource) {
        currentEventSource.close();  // 主动关闭连接
        currentEventSource = null;
    }
}
```

服务端可以通过 `Flux.doOnCancel()` 感知到客户端断开：

```java
// Spring AI 2.0.0 — 感知客户端取消
// 位置：StreamChatController 的流上——可与 §7.3 的部分结果落盘在两个回调里并用
return chatClient.prompt()
        .user(message)
        .stream()
        .content()
        .doOnCancel(() -> {
            log.info("客户端取消了流式请求，session={}", sessionId);
            // 可以在这里保存已生成的部分内容到记忆中
        });
```

### 10.5 长连接容量治理：每用户并发流上限

SSE 是长连接，每条连接都占着一个服务端资源（响应式堆栈下不占线程，但占内存、文件描述符和到 LLM 的上游并发）。不做上限，一个用户开 20 个标签页重发请求就能吃掉可观的配额。治理分三层：

- **入口层（WebFilter 全局闸门）**：按"用户 + 会话"维度计数，超过上限直接 `429 Too Many Requests`——最廉价的防线，在进入 LLM 之前就拒绝。
- **应用层（同会话串行/排队）**：同一会话的并发流通常没有意义（记忆 Advisor 读取同一历史会产生竞态，见 [教程 05-SpringAI核心机制/04-Agent状态管理 §并发竞态]），"同会话最多 1 条活动流、后来者取消前者或排队"是更贴合业务的规则。
- **上游层（LLM 连接池）**：客户端并发流的总量要和到 LLM 提供商的连接池/限流配额对齐——超卖的结果是全体用户的流一起变慢（连接排队），见 [教程 15-架构师进阶/11-Agent性能优化]。

```java
// Spring AI 2.0.0 — 概念代码：每用户并发流上限（计数器用 ConcurrentHashMap + AtomicInteger）
// 分布式部署时换 Redis 计数（ReactiveRedisTemplate），并设置 TTL 防止计数泄漏
public Flux<ServerSentEvent<String>> guardedStream(String userId, String message) {
    if (!streamLimiter.tryAcquire(userId, 3)) {          // 每用户最多 3 条并发流
        return Flux.error(new ResponseStatusException(
                HttpStatus.TOO_MANY_REQUESTS, "并发流已达上限，请先关闭其他对话"));
    }
    return buildStream(message, userId)
            .doFinally(signal -> streamLimiter.release(userId));   // 正常/异常/取消都要释放
}
```

### 10.6 优雅停机：流的 drain 与连接收尾

滚动发布/重启时，直接 kill 会切断所有进行中的流——用户看到回复写到一半戛然而止，而且这些回复因为"流未完成"连记忆都没写入（§5.4）。优雅停机的正确顺序：

1. **摘流量**：从负载均衡摘除本实例（不再有新连接），keep-alive 时间内存量连接继续服务；
2. **等存量流自然完成**：给活动流一个 drain 窗口（如 60s），大部分生成能在此窗口内完成并正常写记忆、发 `done` 事件；Spring Boot 的 `server.shutdown=graceful` 处理的就是这一步；
3. **窗口到了还没完的流主动收尾**：对仍在跑的流，服务端主动下发 `error`/`done` 事件告知"服务重启，请刷新续传"，并把部分结果落盘（§7.3）——前端配合 §7 的 Last-Event-ID 在新实例上续传；
4. **释放资源**：关闭到 LLM 的连接池，注销限流计数。

把"部分结果落盘 + 续传协议"纳入停机路径，滚动发布对用户的感知就从"回复断了"变成"轻微卡了一下又接上了"——这两节（§7 + §10.6）合起来才是流式通信的可用性闭环。多实例下的会话粘性与缓冲外置见 [教程 11-企业级架构主干/05-多页面流式响应与会话管理]。


## 11. 自建网关层的 SSE 流式转发

§10.1 的 Nginx 解决的是**反代层**的"透传不掐流"——它处理的是字节。但当接入面后面有多个 Agent 服务时，统一鉴权、租户配额、审计、灰度路由、并发流限流（§10.5）都需要在 **Java 可编程层**做——这就是自建 WebFlux 网关（或 Spring Cloud Gateway）。本节讲网关处理 SSE 的正确姿势：**非阻塞中继（relay）**——上游来一个 chunk，下游出一个 chunk，网关内存里不落地任何"完整回复"。

> 遇到阻塞？→ 网关侧的连接池与超时选型见 [教程 15-架构师进阶/11-Agent性能优化]；WebFlux 线程模型约束见 [教程 03-WebFlux与响应式编程/06-线程模型与调度器]。

### 11.1 第一戒律：不落地聚合

普通 JSON 接口的转发习惯是"收完再转"——这个习惯搬到 SSE 上就是事故：

```java
// 反例（勿抄）：网关把上游 SSE 流聚合为完整字符串再返回
Mono<String> aggregated = upstream.get()
        .uri("/chat/stream?message=hi")
        .retrieve()
        .bodyToFlux(String.class)
        .collect(StringBuilder::new, StringBuilder::append)
        .map(StringBuilder::toString);
// 三重恶果：
// ① 内存：每条在途回复的全文都堆在网关堆里（并发数 × 回复全文长度），长回复 + 高并发 = OOM
// ② 延迟：用户收到首字节的时刻 = LLM 全部生成完毕的时刻，流式效果在网关这一跳全部丢失
// ③ 心跳失效：上游心跳/注释同样被聚合吞掉，下游代理等不到数据，聚合期间就把连接掐了（§10.3）
```

正确的语义是**中继**：网关持有的对象自始至终是一个 `Flux`（惰性、逐元素），不是 `String`（贪婪、全文）。

### 11.2 非阻塞中继：WebClient 流式透传

网关侧先准备一个面向上游的 `WebClient`——它决定了到上游这条半连接的超时行为（参数语义在 §11.3 逐个解释）：

```java
// Spring Boot 4.1 / WebFlux — javap 实证（spring-webflux 7.0.8 / reactor-netty-http 1.3.6 / netty-transport）
import io.netty.channel.ChannelOption;
import io.netty.handler.timeout.ReadTimeoutHandler;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.netty.http.client.HttpClient;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

@Configuration
public class GatewayWebClientConfig {

    @Bean
    WebClient upstreamWebClient() {
        HttpClient httpClient = HttpClient.create()
                // 建连超时：与流式读无关，管的是 TCP 握手阶段
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 10_000)
                // TTFB 兜底：从请求发完到收到上游响应头的等待上限——上游进程挂死时在这层发现
                .responseTimeout(Duration.ofSeconds(30))
                // 流中途读空闲检测：每次读到数据自动重置计时，只在"上游真的卡死"时触发；
                // 阈值必须大于已知的合法空窗（如工具执行空窗，§4.5），否则会误杀正常流
                .doOnConnected(conn -> conn.addHandlerLast(
                        new ReadTimeoutHandler(60, TimeUnit.SECONDS)));

        return WebClient.builder()
                .baseUrl("http://agent-service")
                .clientConnector(new ReactorClientHttpConnector(httpClient))
                .build();
    }
}
```

转发端点用 `toEntityFlux` 一次拿到"响应头 + 元素流"——注意它返回的是 `ResponseEntity<Flux<T>>`，body 依然是流，`toEntityFlux` **不会**触发聚合：

```java
// Spring Boot 4.1 / WebFlux — 流式中继端点（javap 实证：toEntityFlux/ServerSentEvent）
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;

@RestController
public class SseRelayController {

    // ParameterizedTypeReference 构造器为 protected，匿名子类是其规定用法
    private static final ParameterizedTypeReference<ServerSentEvent<String>> SSE_TYPE =
            new ParameterizedTypeReference<>() {};

    private final WebClient upstream;

    public SseRelayController(WebClient upstreamWebClient) {
        this.upstream = upstreamWebClient;
    }

    @GetMapping(value = "/gw/chat/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<String>> relay(@RequestParam String message) {
        return upstream.get()
                .uri(uri -> uri.path("/chat/stream").queryParam("message", message).build())
                .accept(MediaType.TEXT_EVENT_STREAM)
                .retrieve()
                .toEntityFlux(SSE_TYPE)                 // headers + Flux 一并拿到，不聚合
                .flatMapMany(entity -> {
                    requireEventStream(entity.getHeaders());  // 上游必须真是 SSE，否则按错误处理
                    return entity.getBody();            // 原样中继：来一个事件发一个事件
                })
                // 上游异常转成 error 事件下发（§4.4 的错误事件协议），而不是让连接裸断
                .onErrorResume(e -> Flux.just(
                        ServerSentEvent.<String>builder()
                                .event("error")
                                .data("upstream failure: " + e.getClass().getSimpleName())
                                .build()));
    }

    private void requireEventStream(HttpHeaders upstreamHeaders) {
        var contentType = upstreamHeaders.getContentType();
        if (contentType == null || !contentType.isCompatibleWith(MediaType.TEXT_EVENT_STREAM)) {
            throw new IllegalStateException("upstream is not an SSE stream: " + contentType);
        }
    }
}
```

四个工程要点：

1. **Content-Type 的两端处理不同**：对上游用 `.accept(MediaType.TEXT_EVENT_STREAM)` 协商、并在响应侧校验 `Content-Type` 确实兼容 `text/event-stream`（防上游把错误页 JSON 按流转发）；对下游由 `produces = TEXT_EVENT_STREAM_VALUE` 统一声明（§4.2），**不要**把上游响应头原样透传给下游——上游头里可能带内部实例地址、框架指纹，网关应重建自己的响应头，只透传业务头（如白名单里的 `X-Request-Id`）。
2. **用 `ServerSentEvent` 接而不是 `String` 接**：上游事件的 `id:`/`event:`/`retry:` 字段都在 `ServerSentEvent` 上（§4.3），按 `String` 解码会把这些结构信息全部压扁，下游的 Last-Event-ID 续传（§7）随之失效。
3. **`exchangeToFlux` 是需要完全控制响应时的替代**：`retrieve()` 对 4xx/5xx 会直接转 `WebClientResponseException`，若网关要把上游错误码映射成自己的错误事件体系，用 `exchangeToFlux(clientResponse -> ...)` 按 `statusCode()` 分支构造流（两者均已 javap 实证）。
4. **网关是审计与限流的天然挂点**：租户配额检查（§10.5 的入口层闸门）、审计日志、灰度路由都在发起上游调用之前完成——这也是"反代层做不了、必须下沉到 Java 层"的原因。

### 11.3 双半连接的心跳与超时重置

网关的一条 SSE 转发其实是**两个半连接**：下游半连接（浏览器 ← Nginx ← 网关）和上游半连接（网关 ← Agent 服务 ← LLM）。两个半连接的超时机制互不相同、缺一不可：

| 半连接 | 威胁 | 机制 | 关键参数 |
|--------|------|------|---------|
| 上游（网关→Agent 服务） | 上游进程卡死、LLM 连接僵死 | `ReadTimeoutHandler` 读空闲超时：**每次到达数据自动重置**，只有持续空闲才触发 | 阈值 > 最大合法空窗（工具执行可长达数十秒，§4.5） |
| 上游（建连阶段） | 上游不回响应头 | `responseTimeout`（TTFB 兜底） | 30s 量级 |
| 下游（浏览器→网关） | 中间代理对空闲连接掐流（§10.3） | 网关自己 merge 心跳注释流 | 15s 量级 comment 事件 |

```mermaid
sequenceDiagram
    participant B as 浏览器
    participant N as Nginx（反代层）
    participant G as 自建网关
    participant U as Agent 服务（上游）

    B->>N: GET /gw/chat/stream（Accept: text/event-stream）
    N->>G: proxy_pass（buffering off，§10.1）
    G->>U: WebClient 请求（responseTimeout=30s，读空闲=60s）
    U-->>G: 200 text/event-stream
    G-->>B: 重建响应头后开始流

    U-->>G: data chunk（读空闲计时被重置）
    G-->>B: data chunk（中继转发）

    Note over U,G: 工具执行空窗：上游 40s 无数据（读空闲计时持续走但未到 60s）
    G-->>B: ": gw-keepalive"（网关心跳每 15s，保住下游半连接）

    Note over G,U: 上游真卡死：60s 无任何数据 → ReadTimeoutException
    G-->>B: event: error（超时按错误事件协议透传）

    B->>N: 用户点停止，连接断开
    N->>G: cancel
    G->>U: 取消上游订阅（中止 LLM 生成，§5.5 取消传播）
```

下游心跳有一个必须写对的细节——**无限心跳流会让 merge 后的整体"永不完成"**：

```java
// Spring Boot 4.1 / WebFlux — 心跳 merge 与终态合成（接在 §11.2 relay() 返回的流上）
import reactor.core.publisher.Mono;

Flux<ServerSentEvent<String>> heartbeat = Flux.interval(Duration.ofSeconds(15))
        .map(i -> ServerSentEvent.<String>builder().comment("gw-keepalive").build());

// 上游自然 complete 时未必发过 done 事件——补一个合成终态：
// 若省略这一步，Flux.interval 的无限心跳流会让 merge 结果永不 complete，下游连接挂死
Flux<ServerSentEvent<String>> withTerminal = relayed
        .concatWith(Mono.just(ServerSentEvent.<String>builder().event("done").data("[DONE]").build()));

return withTerminal.mergeWith(heartbeat)
        // 终态事件（done/error 第一个到达者）发出后，cancel 同时传播给数据流与心跳流——两半连接一起收尾
        .takeUntil(e -> "done".equals(e.event()) || "error".equals(e.event()));
```

`takeUntil` 的语义保证了 done 不会重复下发：上游真发过 `done` 时，`concatWith` 补的合成终态根本轮不到发出（订阅已被取消）。

### 11.4 背压透传：天然传导与需要显式干预的场景

**纯中继下，背压是天然端到端传导的**。下游消费慢（弱网、后台标签页）时：浏览器 TCP 窗口收缩 → Nginx 写不出去 → 网关 Netty 写缓冲积压 → Reactor 停止向上游 `request(n)` → WebClient 停止读上游 TCP 连接 → LLM 端感知背压放慢。整条链路不需要网关写任何"限速代码"——这是响应式中继相对"聚合-再转发"的根本优势：聚合点一旦存在，`request(n)` 链条就在那里断裂。

需要**显式干预**的是三类场景，共性都是"网关在流上放了会积压的东西"：

| 场景 | 背压为何被切断 | 对策 |
|------|---------------|------|
| 网关为审计/重试对事件做 `cache()` 或收集全文 | 聚合缓冲无界增长，背压传导在此断裂 | 审计用 `doOnNext` 旁路写（不改变流）；确需缓冲必须 `onBackpressureBuffer(int)` 显式有界 + 满溢策略 |
| 多下游扇出（§11.5） | 共享热流下，最慢下游会拖累或错乱其他下游 | 策略放在**每个下游分支**上，不放共享上游 |
| 已知下游处理能力低于上游产出 | 传导再快也消化不掉 | `onBackpressureDrop(Consumer)` 丢帧（打字机场景几乎无感，§5.5）或 `onBackpressureLatest()` 只保最新 |

一条铁律：**`onBackpressureDrop` 放在共享上游会全局丢帧**（所有下游一起缺 chunk），放在每个下游分支只影响慢的那一支。扇出场景永远放分支。

### 11.5 多下游扇出：网关层 Fan-out 与应用层的分工

同一份生成结果要同时到达多个端（多标签页、多设备、旁路观察者如质检大屏）时，若每个端都独立打一次 LLM，成本是 N 倍（§10.5 的上游配额立刻见底）。网关层可以用 `share()` 做到"一条上游订阅，复制给 N 个下游"：

```java
// Spring Boot 4.1 / WebFlux — 网关层扇出（javap 实证：Flux.share()，reactor-core 3.8.6）
// share() = publish().refCount()：第一个下游订阅才连上游，最后一个取消才断上游
Flux<ServerSentEvent<String>> shared = relay(message).share();

// 每个分支独立兜底慢消费者——丢帧只影响慢分支，不波及共享流
Flux<ServerSentEvent<String>> downstreamA = shared
        .onBackpressureDrop(d -> log.debug("slow downstream A, dropped: {}", d));
Flux<ServerSentEvent<String>> downstreamB = shared
        .onBackpressureDrop(d -> log.debug("slow downstream B, dropped: {}", d));
```

但网关层扇出有明确的能力边界——它**没有会话状态**。迟到加入的下游拿不到加入之前的 chunk，断线的下游重连后无法回放。这恰好是应用层 Fan-out（[教程 11-企业级架构主干/05-多页面流式响应与会话管理 §5.2]：`Sinks.Many` + 会话连接注册表 + Redis Stream 缓冲）的领域：

| 能力 | 网关层 Fan-out（本节） | 应用层 Fan-out（教程 11-企业级架构主干/05-多页面流式响应与会话管理 §5.2） |
|------|----------------------|--------------------------------|
| 状态 | 无状态（连接生命周期内） | 有状态（会话订阅注册表） |
| 断线回放 | 不支持（迟到者只从当前进度开始） | Redis Stream 缓冲 + Last-Event-ID 差量回放 |
| 多实例广播 | 不覆盖（单实例内） | Redis Pub/Sub 跨实例 Token 广播 |
| 事件语义 | 原样透传上游事件 | 生成事件协议（`tool_status`/`done`/`error`，§4.5） |
| 典型场景 | 旁路观察、质检大屏、纯实时多端镜像 | 会话主通道的多端同步（断线恢复是刚需） |

先看网关层 Fan-out——无状态镜像：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    UP["上游生成流（一次 LLM 调用）"] --> GW["share() 单订阅复制"]
    GW --> D1["下游 A<br/>（onBackpressureDrop）"]
    GW --> D2["下游 B<br/>（onBackpressureDrop）"]
```

这一层适合旁路观察、大屏镜像类下游——`share()` 复制流、慢下游丢帧不拖别人、实例挂了就没了（无状态所以无所谓）。

再看应用层 Fan-out——有状态的会话语义：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    UP2["上游生成流"] --> APP["Sinks.Many + 会话连接注册表<br/>（教程 11-企业级架构主干/05-多页面流式响应与会话管理 §5.2）"]
    APP --> BUF["Redis Stream 缓冲<br/>（断线回放）"]
    APP --> E1["下游连接<br/>（事件 id 与协议）"]
```

这一层承接会话语义刚需——断线回放要缓冲、跨实例要注册表、事件协议要 id。

两层的分叉点只有一个问句：**下游需不需要状态**。不要状态（看一眼实时画面）走网关层；要状态（断线补看、跨实例、事件协议）走应用层，代价是要管会话生命周期。

选型口径一句话：**要历史的去应用层，只要实时的留网关层**。生产系统的会话主通道几乎总是落在应用层（断线恢复是刚需），网关层扇出留给"迟到无损失"的旁路流——两层不是互斥，而是同一份上游流在不同层级的两种服务形态。


## 12. 企业级应用场景

> **本节做什么**：前文 11 节回答了"SSE 流式怎么做"——最小端点逐帧蹦字、`stream()` 换真模型、结构化事件协议、断点续传、选型与网关中继；本节回答"**真实企业里谁在用它、卡在哪、靠本篇哪个技术点接住**"。§12.1 是看图题（每个行业的现场长什么样），§12.2 是照抄题（三个场景各配一个自包含小工程）。读完你应该能对任何"让用户等生成"的场景，脱口说出三件事：**要不要流式、断连怎么止损、中间层怎么透传**。

### 12.1 场景速查总表（按行业）

| 行业/业务线 | 现场：这家公司在做什么 | 卡点：为什么这事不好办 | 落点：本篇哪个技术点接住 |
|---|---|---|---|
| AI 客服/对话助手 | C 端用户逐字看着 AI 回复生成，一次回答 10-60 秒 | 同步接口让用户盯空白页等全程，感知等待 = 总时长 | 打字机端点（§1.1 + §4.2）：感知等待压缩到首字时间 |
| 内容生成平台（AI 文案/研报） | 卖家点"生成"，营销文案、周报逐段出稿，动辄上千字 | 一次性返回既慢又重；长文场景用户流失在"等"上 | `stream().content()` 逐 chunk 下发（§4.1/§4.2）+ 空帧过滤、合帧限速（§5.2） |
| IDE/编码助手 | 开发者在补全框里等代码建议：单次 1-3 秒、一天几百次 | 短回复 × 高频次，任何整段等待都打断心流 | 流式 Controller（§4.2）+ 错误转 `error` 事件不断连（§4.4） |
| 云平台·部署日志实时控制台 | 用户点"部署"，页面逐行刷出构建日志 | 日志随构建进程陆续产生，普通 JSON 只能攒完整再回 | 元素-帧一一对应（§5.1）+ 心跳防代理掐空闲连接（§10.3） |
| 金融·行情/资讯终端 | 交易员终端要秒级收到行情快讯与公告 | 轮询有间隔还空转，终端数量又大 | SSE 单向推送选型（§8.1）+ 断线自动重连（§6.3） |
| 在线教育·AI 逐句讲解 | 学员听 AI 讲题，讲解逐句展开，讲完自动出下一题 | 前端不知道"讲完了没有"，翻页时机靠猜 | 事件协议的 `done` 终态事件（§4.3） |
| 直播场控助手 | AI 给主播生成弹幕回复/摘要，大屏与手机同时看 | 高并发流 + 多端镜像，一次生成要 N 端复用 | 每用户并发流上限（§10.5）+ 网关层扇出 `share()`（§11.5） |
| 多 Agent 协作实时展示 | 运营大屏看 Agent 干活：查订单 → 调工具 → 生成回复 | 工具执行期间无文本 chunk，界面像卡死 | 事件多路复用 `message`/`tool_status`/`done`（§4.5） |
| 移动端弱网长对话 | 手机弱网下长回复经常断在半截 | 重连后从头重播，或断开期间的内容永久丢失 | `Last-Event-ID` 断点续传（§7）+ 部分结果落盘（§7.3） |
| 数据分析平台·解读流式输出 | 用户跑完 SQL，AI 流式解读结果表 | 解读耗时长，用户等不起整段 | `.stream()` 三出口按需选型（§4.1） |
| 企业统一接入面 | 公司十几个 Agent 服务，统一鉴权/审计/限流后对外 | 网关"收完再转"= 内存爆 + 首字时间退化成总时长 | 非阻塞中继（§11.2）+ 双半连接超时（§11.3） |
| 长任务完成通知 | 批量导出、模型训练等任务完成时通知前端 | 连接要挂几分钟只为等一个"完成"信号 | SSE 通知通道 + `done`/`error` 终态事件（§4.3/§4.4） |

> 共同判据一眼看穿：上表能落地的行，全部是同一幅画——**服务器手里有一份"陆续产生"的内容，要单向下发给正在等待的客户端**：LLM 在逐 token 生成（客服/文案/补全/解读）、构建在逐行出日志、任务在推进（通知）。反例是客户端也要高频上行（协同编辑、游戏）——那是 WebSocket 的领地，选型账 §8 已经算过，不重复。

### 12.2 重点场景 × 基础 demo：照抄就能跑

三个最高频的落地形态——**打字机客服、断连止损、网关中继**（分别是 §4.2、§10.4 + §5.5、§11.2 的企业版）。每个场景配一个**基础 demo**：不是项目级代码，是"一个启动类 + 三个小类 + 一条 curl"的最小实践件，自包含、照抄即可运行。

> **demo 工程约定（四处逐字自洽）**：包根 `test.test48`、启动类 `ApplicationTest48`、路由前缀 `/test48/**`、profile 名与配置文件名 `application-test48.yaml` 逐字一致；工程号本身可以换（本篇 = **test48**），自洽不能破。端口固定 8081——同一台机器同时只跑一个 demo 工程；8081 被占就改 yaml 的 `server.port`（场景三从配置读端口，代码零改动）。yaml 保留 `OpenAiChatAutoConfiguration`（场景一要真调模型），其余与本 demo 无关的自动配置全部排除。

demo 骨架目录树（三个场景共用这一个工程，骨架在下面建好）：

```text
src/main/java/test/test48/
├── ApplicationTest48.java            # 启动类：挂 profile test48（下面给出全文）
└── controller/
    ├── TypingChatController.java     # 场景一：打字机客服端点（真实调 1 次模型）
    ├── CancelGuardController.java    # 场景二：流式断连止损（零模型调用，输出全确定）
    └── GatewayRelayController.java   # 场景三：自建网关层中继（零模型调用，输出全确定）
src/main/resources/
└── application-test48.yaml           # profile 配置（下面给出全文）
```

**骨架（先建好，三个场景直接加类）**——启动类全文：

```java
// test/test48/ApplicationTest48.java —— 启动类：profile 与配置文件名逐字自洽
package test.test48;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 教程 05 夹 08 篇·企业级场景基础 demo
 * 场景一 打字机客服端点 / 场景二 流式断连止损 / 场景三 自建网关层中继
 */
@SpringBootApplication
public class ApplicationTest48 {
    public static void main(String[] args) {
        SpringApplication application = new SpringApplication(ApplicationTest48.class);
        application.setAdditionalProfiles("test48");   // 挂上 application-test48.yaml
        application.run(args);
    }
}
```

`src/main/resources/application-test48.yaml` 全文照抄（exclude 清单 = 把与本 demo 无关的自动配置关掉，否则全家桶依赖会让上下文因缺它们的配置而起不来；**chat 的自动配置不在排除之列**——场景一要用对话模型）：

```yaml
server:
  port: 8081                              # 同一台机器同时只跑一个 demo 工程
spring:
  ai:
    openai:
      base-url: https://api.deepseek.com  # DeepSeek 的 OpenAI 兼容端点（本篇 Demo 2 同款）
      api-key: ${DEEPSEEK_API_KEY}        # 密钥走环境变量，禁止硬编码
      chat:
        model: deepseek-chat              # 2.0.0 的键是 chat.model（场景一要用对话模型）
  autoconfigure:
    exclude:
      # ---- 数据与存储：demo 无持久化 ----
      - org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceInitializationAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration
      - org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration
      - org.springframework.boot.data.redis.autoconfigure.DataRedisReactiveAutoConfiguration
      # ---- 安全：demo 端点不做鉴权（生产必须补，见本篇 §10.5 容量治理）----
      - org.springframework.boot.security.autoconfigure.web.reactive.ReactiveWebSecurityAutoConfiguration
      - org.springframework.boot.security.oauth2.server.resource.autoconfigure.reactive.ReactiveOAuth2ResourceServerAutoConfiguration
      - org.springframework.boot.security.autoconfigure.web.reactive.ReactiveOAuth2ResourceServerWebSecurityAutoConfiguration
      - org.springframework.boot.security.autoconfigure.ReactiveUserDetailsServiceAutoConfiguration
      - org.springframework.boot.security.autoconfigure.actuate.web.reactive.ReactiveManagementWebSecurityAutoConfiguration
      # ---- OpenAI 非 chat 能力：本 demo 只用对话模型（chat 的自动配置保留——场景一要真调模型）----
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

**场景一：打字机客服端点——把"首字时间"做成产品默认**

- **业务现场**：电商/AI 客服，用户提问后盯着气泡等回复——一次生成 10-60 秒。
- **痛点**：§1.1 的空白页困境——同步接口下"感知等待 = 总时长"，客服场景里"等"直接变流失。
- **落点**：§4.2 基本流式 Controller——`produces = TEXT_EVENT_STREAM_VALUE` 的壳 + `stream().content()` 的芯；curl `-N` 现场验证逐帧到达。
- **设计要点**：保持 §4.2 最小形态（无记忆、无工具、无结构化事件）；预期输出给**帧结构**（每帧 `data:` 前缀确定），正文因模型而异——「以实际返回为准」。

controller 全文（新文件，照抄即用）：

```java
// 文件：test/test48/controller/TypingChatController.java（场景一：打字机客服端点——真实调 1 次模型）
package test.test48.controller;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;

/**
 * 场景一：打字机客服端点（对照本篇 §4.2 基本流式 Controller——形态一模一样）
 * 用户问一句，回复逐帧到达：每帧 = 模型的一个文本增量，帧随生成陆续下发。
 * 这就是 AI 客服/助手类产品的服务端主干——SSE 壳不变，只换流的生产者（§4 Demo 2 同款）。
 */
@RestController
@RequestMapping("/test48/typing")
public class TypingChatController {

    private final ChatClient chatClient;   // 流的内容来源（starter 自动装配 Builder）

    public TypingChatController(ChatClient.Builder builder) {
        this.chatClient = builder.build();
    }

    @GetMapping(value = "/chat", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<String> chat(@RequestParam String message) {
        return chatClient.prompt()
                .user(message)
                .stream()      // 流式调用：模型每生成一段就发出一个元素（与 .call() 的差异见 §4.1）
                .content();    // 只取文本增量，Flux<String> 直接喂 SSE（§4.2 同款）
    }
}
```

✅ **跑一下**（先起 `ApplicationTest48`，控制台见 `Netty started on port 8081` 即成功）：

```bash
curl -N -G "http://localhost:8081/test48/typing/chat" --data-urlencode "message=用一句话介绍SSE"
```

预期输出（帧结构照此原文；生成内容与分帧粒度每次不同，**以实际返回为准**——一档实测形态）：

```text
data:SS

data:E

data:（

data:Server

data:-S

data:ent

data: Events

data:）

data:是一种

data:基于

data:HTTP

data:的

……（此后 17 帧同一形态，直到「。」生成完、连接关闭——本档实测共 29 帧、全程约 1.4 秒）
```

三件事读出来：① **首字时间**——同步接口要等满 1.4 秒，这里第一帧到达即上屏（§1.1 的账本兑现）；② **分帧粒度 = token 粒度**——`SS`/`E`/`（`/`Server`，不是按词也不是按句（§4 预期现象同款）；③ 一个容易看走眼的细节：第 7 帧 `data: Events` 看着像"冒号后有空格"，其实是**内容自带前导空格**（英文分词的常态）——WebFlux 实写的帧冒号后从不加空格（§2.2 的实证细节）。对照 Demo 2：同一个问题、同一个壳，这里换了个工程照跑不误——**SSE 的骨架一旦立住，业务全在换"流的生产者"**。

**场景二：流式断连止损——cancel 信号让"生成"当场停**

- **业务现场**：用户点了"停止"、直接关页面，或弱网断开——大量在途流失去接收方。
- **痛点**：断开若只是"前端不渲染"，服务端还在白白生成、白白推帧——按量计费的模型下，每一帧无主的 chunk 都是成本（§5.5 的成本视角）。
- **落点**：§10.4 客户端取消——服务端在流上挂 `doOnCancel` 感知断开；cancel 在订阅链上传播止损（停止推帧、释放服务端资源），但到 ChatModel 桥即止——上游 LLM 继续生成到自然完成（→ [教程 05-SpringAI核心机制/09-流式执行链源码解析 §3.2]）。
- **设计要点**：生成源用 `Flux.interval` 模拟（每 500ms 一段、最多 20 段）——**取消止损的机制本体是"cancel 终止流的上游"**，模拟源让控制台输出逐字可预期；curl 用 `--max-time 1.8` 掐断，掐断点落在第 3 帧（1.5s）与第 4 帧（2.0s）的间隔正中，两侧各留 200ms 以上余量——3 帧全数到达、第 4 帧永不出现，不是碰运气。

controller 全文（新文件，照抄即用）：

```java
// 文件：test/test48/controller/CancelGuardController.java（场景二：流式断连止损——零模型调用，全确定性）
package test.test48.controller;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;

/**
 * 场景二：流式断连止损（对照本篇 §10.4 客户端取消 + §5.5 取消传播）
 * 生成源用 Flux.interval 模拟（每 500ms 一段、最多 20 段）——换成真实模型时，
 * 这一行换成 chatClient.prompt().user(...).stream().content()，断连止损的骨架不变。
 * doOnCancel 是本场景的主角：客户端断开 → cancel 信号沿流向上 → 生成源被终止、不再产出。
 */
@RestController
@RequestMapping("/test48/cancel")
public class CancelGuardController {

    @GetMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<String> stream() {
        // 计数器是方法局部变量：每个请求各数各的——禁止提为字段，字段会被并发请求共享
        AtomicInteger sent = new AtomicInteger();

        return Flux.interval(Duration.ofMillis(500))          // 模拟生成：每 500ms 出一段（非阻塞定时器，不占线程干等）
                .take(20)                                     // 有界：无人取消时也最多 20 段，防止无限流挂死连接
                .map(i -> "生成中 第 " + (i + 1) + "/20 段")
                .doOnNext(frame -> System.out.println("[场景二] 下发 " + frame
                        + "（累计 " + sent.incrementAndGet() + " 帧）"))
                // 主角在这里：客户端断开连接，WebFlux 沿流发出 cancel 信号——此回调执行，上游 interval 被终止
                .doOnCancel(() -> System.out.println("[场景二] 客户端断开，停止生成——cancel 信号已终止上游（共下发 "
                        + sent.get() + " 帧）"));
    }
}
```

✅ **跑一下**（`-s` 静音 curl 的进度条，`-S` 保留报错行——那行就是"客户端掐断"的现场证据）：

```bash
curl -sS -N --max-time 1.8 "http://localhost:8081/test48/cancel/stream"
```

预期输出（3 帧逐字确定；末行报错的毫秒数每次略有出入，87 字节 = 3 帧的字节数）：

```text
data:生成中 第 1/20 段

data:生成中 第 2/20 段

data:生成中 第 3/20 段

curl: (28) Operation timed out after 1802 milliseconds with 87 bytes received
```

同一时刻服务端控制台（逐字对照）：

```text
[场景二] 下发 生成中 第 1/20 段（累计 1 帧）
[场景二] 下发 生成中 第 2/20 段（累计 2 帧）
[场景二] 下发 生成中 第 3/20 段（累计 3 帧）
[场景二] 客户端断开，停止生成——cancel 信号已终止上游（共下发 3 帧）
```

证据链对上了：**curl 收满 3 帧被掐 → 控制台同步打出 cancel 行 → 计数停在 3**。机制本体：客户端断开 → WebFlux 沿流发出 cancel → `doOnCancel` 执行 → interval 源终止，本该在 2.0 秒出现的第 4 帧永远不会生成。

**换成真实模型时，取消的传播边界要按 2.0.0 实证口径理解**：cancel 在 Reactor 订阅链上完整传播（`doOnCancel` 照常执行，§7.3 的部分结果落盘正是挂在这里），但 OpenAI 模块的 ChatModel 桥未向上游传停止信号——下游止损后，LLM 侧会继续到本轮自然生成为止。所以生产上的"省"是双保险：**订阅链止损**（本 demo 演示的机制）+ **流式寿命治理兜底**（`timeout`/每用户并发流上限，§5.5/§10.5）——边界推演见 [教程 05-SpringAI核心机制/09-流式执行链源码解析 §3.2]。

**场景三：自建网关层中继——来一帧转一帧，网关不落地全文**

- **业务现场**：公司十几个 Agent 服务，统一接入面做鉴权/审计/限流后再转发给前端（§11 开头的动机）。
- **痛点**：网关若按普通 JSON 的习惯"收完再转"（§11.1 反例），三重恶果：内存堆爆、用户首字时间退化成生成总时长、心跳被聚合吞掉。
- **落点**：§11.2 非阻塞中继——`WebClient` 请求上游拿 `ResponseEntity<Flux<ServerSentEvent<String>>>`，`body` 是流不是全文，逐帧转发。
- **设计要点**：伪上游端点扮演"另一个 Agent 服务"——固定产 4 帧 `message` + 1 帧 `done`，帧序列逐字可预期；对照「上游产的」与「curl 收到的」**一字不差** = 中继没聚合、没改写。`flatMapMany`（javap 实证，reactor-core 3.8.6：`Mono#flatMapMany(Function)` → `Flux`）干的事是"Mono 里包着一股流，把它展开还原成流"。生产形态（头校验、`ReadTimeoutHandler`/`responseTimeout` 超时、错误事件协议）在 §11.2/§11.3，demo 保持最小。

controller 全文（新文件，照抄即用）：

```java
// 文件：test/test48/controller/GatewayRelayController.java（场景三：自建网关层中继——零模型调用，全确定性）
package test.test48.controller;

import java.time.Duration;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Flux;

/**
 * 场景三：自建网关层的 SSE 中继（对照本篇 §11.2 非阻塞中继）
 * upstream()：伪上游——固定产 4 帧 message + 1 帧 done，帧内容逐字确定，扮演"某个 Agent 服务"；
 * relay()：网关转发端点——WebClient 逐帧接上游 SSE、逐帧发下游，全程不落地聚合（§11.1 反例的对立面）。
 * 真实项目里把 relay 请求的 baseUrl 换成别的 Agent 服务地址即可，中继代码一字不改。
 */
@RestController
@RequestMapping("/test48")
public class GatewayRelayController {

    // ParameterizedTypeReference 构造器为 protected，匿名子类是其规定用法（§11.2 同款）
    private static final ParameterizedTypeReference<ServerSentEvent<String>> SSE_TYPE =
            new ParameterizedTypeReference<>() {};

    private final WebClient webClient;

    // baseUrl 从配置取端口——上游地址换端口不用改代码（真实项目里整个 baseUrl 都指向别的服务）
    public GatewayRelayController(WebClient.Builder builder, @Value("${server.port}") int port) {
        this.webClient = builder.baseUrl("http://localhost:" + port).build();
    }

    /** 伪上游：固定 4 帧 + 终态，每 400ms 一帧——帧序列逐字可预期 */
    @GetMapping(value = "/upstream/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<String>> upstream() {
        return Flux.interval(Duration.ofMillis(400))
                .take(4)
                .map(i -> ServerSentEvent.<String>builder()
                        .event("message")
                        .data("上游 chunk #" + (i + 1))
                        .build())
                .concatWith(Flux.just(ServerSentEvent.<String>builder()
                        .event("done")
                        .data("[DONE]")
                        .build()));
    }

    /** 网关转发端点：上游来一帧、下游发一帧——中继（relay），不聚合 */
    @GetMapping(value = "/gateway/relay", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<String>> relay() {
        return webClient.get()
                .uri("/test48/upstream/stream")   // 本工程内的伪上游；真实项目换成目标 Agent 服务路径（鉴权/超时见 §11.2）
                .accept(MediaType.TEXT_EVENT_STREAM)
                .retrieve()
                // toEntityFlux（§11.2 同款）：headers + 事件流一并拿到——body 仍是流，不会触发聚合
                .toEntityFlux(SSE_TYPE)
                // flatMapMany：Mono 里包着一股流，把它展开还原成流
                .flatMapMany(entity -> entity.getBody())
                .doOnNext(e -> System.out.println("[场景三] 中继一帧：event=" + e.event() + " data=" + e.data()));
    }
}
```

✅ **跑一下**：

```bash
curl -N "http://localhost:8081/test48/gateway/relay"
```

预期输出（逐字对照，全确定）：

```text
event:message
data:上游 chunk #1

event:message
data:上游 chunk #2

event:message
data:上游 chunk #3

event:message
data:上游 chunk #4

event:done
data:[DONE]

```

同一时刻服务端控制台（逐字对照）：

```text
[场景三] 中继一帧：event=message data=上游 chunk #1
[场景三] 中继一帧：event=message data=上游 chunk #2
[场景三] 中继一帧：event=message data=上游 chunk #3
[场景三] 中继一帧：event=message data=上游 chunk #4
[场景三] 中继一帧：event=done data=[DONE]
```

对照读法：**上游端点产的 5 帧（4 帧 `message` + 1 帧 `done`）与 curl 收到的 5 帧逐字一致**——中继没有聚合、没有改写，来一帧转一帧；控制台 5 行 `中继一帧` 就是网关视角的流水账，每行对应一帧路过的时刻。

顺带实证一条协议细节：上面帧的字段行是 `event:message`、`data:上游 chunk #1`——**冒号后没有空格**（本档 od 逐字节核对）。§2.2 讲过 `data:` 的空格可选、WebFlux 实写不加；`event:` 字段同样如此。浏览器 EventSource 通吃两种形态，只有自己手写解析时（§6.2）才需要先看清服务端发哪种。

❓ **一问自查**：

1. 场景一的 curl 忘了 `-N` 会看到什么？（帧憋到最后一次性吐出——§1 对照实验的同款现象：流在服务端成立、被客户端缓冲吞掉；Nginx `proxy_buffering` 忘关是同一种病长在代理层，§10.1。）
2. 场景二 cancel 之后，模拟源和真实模型各自停在哪？（模拟源：cancel 沿订阅链终止 interval，当场不再产出——cancel 行是证据。真实模型：订阅链内回调照常执行，但 2.0.0 OpenAI 桥不向上游传停止信号，LLM 侧到本轮自然完成为止——所以止损 = 订阅链止损 + 寿命治理双保险，见 [教程 05-SpringAI核心机制/09-流式执行链源码解析 §3.2]。）
3. 场景三把 `toEntityFlux(SSE_TYPE)` 换成"把上游流聚合成 String 再返回"，砸了哪三件事？（§11.1 三重恶果：网关内存 = 并发数 × 回复全文；用户首字时间 = 生成总时长；上游心跳被聚合吞掉、下游代理掐空闲连接（§10.3）。）

## 13. 适用场景与不适用场景

### 适用场景

- LLM 对话流式输出（打字机效果，减少感知等待时间）
- RAG 检索增强生成（检索完成后流式输出分析结果）
- 长文本生成（报告、邮件、文章——边生成边显示）
- 实时通知推送（任务完成、状态变更通知）
- 多 Agent 协作过程的实时展示（显示每个 Agent 的输出进度）
- 多服务统一接入面：自建网关层对多条 Agent 服务的 SSE 做鉴权/配额/审计/扇出中继（§11）

### 不适用场景

- 需要客户端频繁向服务器发送数据（用 WebSocket 或 HTTP POST）
- 需要二进制数据传输（用 WebSocket）
- 需要精确的事务保证（SSE 是单向流，不适合两阶段提交等场景）
- 极低延迟的实时交互（如游戏——用 WebSocket 或 WebRTC）
- 单次响应非常短（如只需 0.5 秒——同步调用更简单）


## 14. 本章总结

| 概念 | 一句话 |
|------|--------|
| **SSE** | 基于 HTTP 的服务器→客户端单向流式推送，是 LLM 流式输出的最佳选择 |
| **ChatClient.stream()** | Spring AI 2.0 的流式调用，返回 `Flux<ChatResponse>` |
| **TEXT_EVENT_STREAM_VALUE** | SSE 的 Content-Type，Spring Boot 自动将 Flux 格式化为 SSE |
| **ServerSentEvent** | SSE 事件的包装类，支持 event/id/data/retry 字段 |
| **EventSource** | 浏览器原生 SSE 客户端 API（只支持 GET） |
| **fetch + ReadableStream** | 支持 POST 的 SSE 客户端方案 |
| **Flux 链式操作** | filter/buffer/delayElements/onErrorResume 等流处理 |
| **心跳保活** | 定期发送注释事件，防止代理断开空闲连接 |
| **proxy_buffering off** | Nginx 必须关闭缓冲才能正常流式传输 |
| **限流 vs 背压** | delayElements 是限流；背压是消费者向生产者传导 request(n)，慢消费者用 onBackpressureDrop 治理 |
| **取消传播** | 客户端断开后 cancel 在订阅链上传播止损（停止推帧），上游 LLM 继续生成计费到自然完成（09 篇 §3.2 实证）——止损靠寿命治理 |
| **Last-Event-ID** | EventSource 重连自动携带断点 ID，服务端凭事件缓冲做差量回放续传 |
| **部分结果处理** | 取消/异常时自己落盘已生成内容，续传/续写/截断标记三个出口 |
| **容量治理** | 每用户并发流上限入口拦截 + 同会话串行 + 与 LLM 连接池对齐 |
| **优雅停机** | 摘流量 → drain 存量流 → 收尾事件 + 部分结果落盘 → 释放资源 |
| **网关中继** | 自建网关对上游 SSE 用 `toEntityFlux` 流式透传、不落地聚合——聚合反模式 = 内存爆炸 + TTFB 退化为总时长 |
| **双半连接超时** | 上游半连接：`ReadTimeoutHandler` 读空闲（每次到达数据自动重置，阈值 > 工具空窗）+ `responseTimeout` 管 TTFB；下游半连接：网关心跳 comment 保活；心跳 merge 无限流必须 `concatWith` 合成终态否则永不完成 |
| **背压透传** | 纯中继下 `request(n)` 端到端天然传导；`cache()`/聚合/扇出切断传导——`onBackpressureDrop` 放每个下游分支，放共享上游会全局丢帧 |
| **扇出分工** | 网关层 `share()` 无状态复制省上游配额（迟到无损失场景）；断线回放/多实例/事件语义归应用层（要历史的去应用层） |
| **vs WebSocket** | SSE 适合单向推送（LLM 输出），WebSocket 适合双向频繁通信 |

### 合上书自测

不看正文，试着回答（前两问直接出自规格表）：

1. `.stream()` 返回的 `StreamResponseSpec` 有哪三个出口方法？要拿 token 用量该用哪个、要直接喂 SSE 该用哪个？
2. `ServerSentEvent.Builder` 的 5 个字段方法分别对应 SSE 协议的哪个字段？哪个字段在浏览器断线重连时自动进 `Last-Event-ID` 请求头？
3. `delayElements` 为什么不是背压？真正的背压在 SSE 链路上由什么充当"消费者信号"？
4. 客户端点了"停止"之后，服务端这轮回复的记忆写入会发生吗？要保住已生成的部分内容，代码该写在哪两个回调里？
5. Nginx 反代下 SSE 流"卡住直到生成完才一次性吐出"，最可能漏配的是哪一行？网关层中继为什么不能用"收完再转"？

**下一篇**：[10-MCP协议](10-MCP协议.md) — 用标准化协议把工具生态接入 Agent。


> → [教程 00-Agent基础与核心/02-ChatClient与对话模型]：ChatClient 的完整 API、同步/流式调用的基础。
> → [教程 11-企业级架构主干/05-多页面流式响应与会话管理]：多标签页 SSE 连接管理、会话隔离。
> 想深入？→ [教程 05-SpringAI核心机制/09-流式执行链源码解析]：`stream()` 从 Advisor 链到 Reactor Netty 写出端的完整执行链源码。
> 想深入？→ [教程 03-WebFlux与响应式编程/02-背压与流量控制]：request(n)、onBackpressure* 算子族与取消传播的底层机制。
> 想深入？→ [教程 13-Observation可观测/00-最小闭环：Agent各阶段输出打印到控制台]：流式调用的 Span 边界与流耗时/首 Token 延迟指标采集。
> 遇到阻塞？→ [教程 15-架构师进阶/16-响应式错误处理]（背压与流中断）与 [教程 15-架构师进阶/11-Agent性能优化]（连接池与超时）。
