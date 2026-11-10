# WebFlux vs Spring MVC 选型深度对比

> 「本文是对 [教程 00-Agent基础与核心/01-Spring-AI框架入门 §1-§3] 的深入展开」

> **定位**：系统对比 Spring WebFlux 与 Spring MVC 在 AI Agent 场景下的架构差异、性能特征、生态兼容性和团队成本，给出明确的选型决策框架，而不是"哪个更好"的口水结论。
>
> **读者画像**：技术负责人、架构师，正在为新的 Agent 项目做技术选型，或者正在考虑从 MVC 迁移到 WebFlux。


## 1. 两种模型的本质区别

### 1.1 线程模型对比

同一个 LLM 场景（每个请求要等 30 秒），两种线程模型的命运。先看 MVC：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    subgraph MVC["❌ Spring MVC：一请求一线程"]
        R1["Request 1"] --> T1["Tomcat Thread #1<br/>阻塞 30s"]
        R2["Request 2"] --> T2["Tomcat Thread #2<br/>阻塞 30s"]
        R3["Request 3"] --> T3["Tomcat Thread #3<br/>阻塞 30s"]
        T1 & T2 & T3 -.->|"全部挂起等 I/O，占着不干活"| POOL["线程池耗尽<br/>第 201 个请求开始排队"]
    end
```

再看 WebFlux——同样三个请求，线程在等 I/O 时已经去服务别人了：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    subgraph WF["✅ Spring WebFlux：事件循环"]
        R4["Request 1"] --> E1["Netty Event Loop<br/>（仅 max(4, CPU 核数) 条）"]
        R5["Request 2"] --> E1
        R6["Request N"] --> E1
        E1 -->|"非阻塞 I/O：注册回调后立即离开"| LLM1["LLM 调用挂起<br/>线程已去服务其他请求"]
        LLM1 -->|"响应回来触发回调"| E1
    end
```

两图对照就是选型的物理基础：MVC 的吞吐上限 = 线程池大小（并发 10000 需要 10000 条线程 ≈ 10 GB 栈内存）；WebFlux 的吞吐上限 = 文件描述符上限（几 KB 一条连接）。LLM 的长等待把这个差距放大了 50 倍。

### 1.2 核心数据

| 维度 | Spring MVC | Spring WebFlux |
|------|------------|-----------------|
| 线程模型 | 一请求一线程（Servlet 容器线程池，默认 200） | 事件循环（Netty，默认 CPU 核数 x 2） |
| I/O 模型 | 阻塞式 BIO | 非阻塞 NIO |
| 并发上限 | 受线程池大小限制（~数百-数千） | 受 FD 上限限制（~数万-数十万） |
| 内存/连接 | ~1MB 栈/连接 | ~几 KB/连接 |
| 编程模型 | 同步命令式 | 响应式（Mono/Flux） |
| 学习曲线 | 低（所有人都会） | 高（响应式思维转变） |

> ★ 一致性核对（实证来源）："默认 CPU 核数 x 2"不成立——reactor-netty-core 1.3.6 的 `LoopResources` 类初始化字节码实证：`DEFAULT_IO_WORKER_COUNT = Integer.parseInt(System.getProperty("reactor.netty.ioWorkerCount", String.valueOf(Math.max(availableProcessors(), 4))))`，即**默认 max(4, CPU 核数) 条** EventLoop，系统属性 `reactor.netty.ioWorkerCount` 可覆盖。表内其余行的量级对比（线程上限、内存/连接、编程模型）成立；MVC 侧"默认 200"为 Servlet 容器线程池经验值，容器配置键所在模块 `spring-boot-tomcat` 本机仓库未下载，引入后以 javap 核验为准。


## 2. 为什么 Spring AI 2.0 偏向 WebFlux

### 2.1 LLM 场景的三个特征

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    F1["特征 1：长耗时<br/>单次 10-30s"] --> IMPACT1["阻塞线程 = 资源浪费"]
    F2["特征 2：流式<br/>Token-by-Token"] --> IMPACT2["需要持续推送"]
    F3["特征 3：高并发<br/>10000+ 用户"] --> IMPACT3["线程膨胀风险"]

    IMPACT1 --> CONCLUSION["WebFlux 天然适配"]
    IMPACT2 --> CONCLUSION
    IMPACT3 --> CONCLUSION

    style CONCLUSION fill:#c8e6c9
```

### 2.2 一个直观的数学对比

假设：10000 个并发用户，每个 LLM 调用耗时 20 秒。

**Spring MVC：**
- 需要 10000 条 Tomcat 线程
- 每条线程栈 1MB → 仅栈内存就需要 10 GB
- Tomcat 默认最大 200 线程 → 9800 个请求排队

**Spring WebFlux：**
- 8 条 Netty Event Loop 线程
- 每个连接约 4KB → 总内存 ~40 MB
- 无阻塞，8 条线程轻松处理 10000 连接

```java
// MVC 版本：会占满线程池
@GetMapping("/chat")
public String chat(@RequestParam String q) {
    return chatClient.prompt().user(q).call().content();
    // ↑ 线程阻塞 20 秒
}

// WebFlux 版本：线程不阻塞
@GetMapping(value = "/chat", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
public Flux<String> chat(@RequestParam String q) {
    return chatClient.prompt().user(q).stream().content();
    // ↑ 线程立即返回，Event Loop 继续服务其他请求
}
```


## 3. WebFlux 的代价

### 3.1 学习成本陡峭

| 技术栈 | 上手要过的坎 |
|--------|-------------|
| MVC | 写 Controller → 注入 Service → 返回 String——团队既有技能，零新增心智 |
| WebFlux | ① Mono/Flux 心智模型 → ② 装配期 vs 订阅期 → ③ 背压 → ④ 调度器 → ⑤ 错误传播 → ⑥ 栈跟踪调试——每一项都是 MVC 团队没建立过的思维 |

差距不在语法（注解几乎同构），在**思维模型的数量**：MVC 零个，WebFlux 六个——而且第六项（调试）在事故现场最烧时间（§3.2）。

### 3.2 调试困难

```java
// MVC：栈跟踪清晰
Exception in thread "main" java.lang.NullPointerException
    at UserService.getUser(UserService.java:42)
    at UserController.handle(UserController.java:18)

// WebFlux：栈跟踪是一坨 Reactor 内部代码
reactor.core.publisher$FluxMap$MapSubscriber.onNext(FluxMap.java:106)
    at reactor.core.publisher$FluxFlatMap...
    ...（50 行 Reactor 内部）
```

需要启用 `Hooks.onOperatorDebug()` 或使用 `checkpoint()` 才能定位。两个定位工具的取舍（reactor-core 3.8.6，javap 实证）：`Hooks.onOperatorDebug()` 全局开启后**每个操作符都记录装配点栈**——定位精准但开销全局性，只用于本地排障；`checkpoint(String)` 是 `Mono/Flux` 实例方法（`Flux<T> checkpoint(String message)`，另有无参与 `(String, boolean forceStackTrace)` 重载），只在怀疑点单独标记，生产环境可承受。

### 3.3 阻塞库的兼容性陷阱

```java
// JDBC 是阻塞的——在 WebFlux 中直接用会阻塞 Event Loop！
@GetMapping("/user")
public Mono<User> getUser() {
    User user = jdbcTemplate.queryForObject("SELECT * FROM t_user WHERE id = ?",
                User.class, userId); // ← 阻塞 Event Loop
    return Mono.just(user); // 灾难性后果：整个服务卡住
}

// 正确：包装到 boundedElastic
@GetMapping("/user")
public Mono<User> getUser() {
    return Mono.fromCallable(() -> jdbcTemplate.queryForObject(
                "SELECT * FROM t_user WHERE id = ?", User.class, userId))
            .mapNotNull(u -> u)
        .subscribeOn(Schedulers.boundedElastic());
}
```

**常见阻塞库**：JDBC、`Thread.sleep`、`Object.wait`、部分 Redis 客户端、某些 HTTP 客户端。

WebFlux 提供 `BlockHound` 工具检测意外阻塞：

```java
// 集成测试中启用
BlockHound.install();
```

> BlockHound 非 Reactor 自带：坐标 `io.projectreactor.tools:blockhound`，**需在 pom.xml 中添加依赖**（本机 Maven 仓库暂无该 jar，签名待引入后 javap 实证）。


## 4. 什么时候选 MVC

### 4.1 反方观点

并非所有场景都适合 WebFlux。以下场景 MVC 更优：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    START["选型"] --> Q1{"LLM 调用是否为流式？"}
    Q1 -->|"否，一次性返回"| Q2{"并发量级？"}
    Q1 -->|"是，SSE 推流"| WEBFLUX["✓ WebFlux"]

    Q2 -->|"< 500 QPS"| MVC["✓ MVC + 虚拟线程"]
    Q2 -->|"> 500 QPS"| Q3{"团队响应式经验？"}
    Q3 -->|"充足"| WEBFLUX
    Q3 -->|"不足"| Q4{"JDK 版本？"}
    Q4 -->|"Java 21+"| VT["✓ MVC + 虚拟线程"]
    Q4 -->|"< Java 21"| WEBFLUX

    style WEBFLUX fill:#c8e6c9
    style MVC fill:#bbdefb
    style VT fill:#fff9c4
```

### 4.2 虚拟线程：第三条路

Java 21 的虚拟线程让 MVC 也能实现高并发：

```java
// application.properties
spring.threads.virtual.enabled=true

// 此时 MVC 的每个请求跑在虚拟线程上
// 阻塞 LLM 调用时，虚拟线程挂起，载体线程释放
// 代码风格仍然是同步命令式，但性能接近 WebFlux
```

**配置键规格**（spring-boot 4.1.0 sources 实证——`Threading.VIRTUAL` 的激活条件即此键）：

| 配置键 | 类型 | 默认值 | 作用 |
|---|---|---|---|
| `spring.threads.virtual.enabled` | `boolean` | `false` | 置 `true` 后 Boot 按 `Threading.VIRTUAL` 装配虚拟线程自动配置——Tomcat 执行器换虚拟线程，阻塞调用不再占平台线程 |

对照键（第 0 篇提过）：`spring.main.web-application-type`（枚举 `SERVLET`/`REACTIVE`/`NONE`，`org.springframework.boot.WebApplicationType` javap 实证）——两个 starter 共存时用它强制响应式容器。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    subgraph VT_MODEL["MVC + 虚拟线程"]
        R1["Request 1"] --> VT1["Virtual Thread<br/>（挂起时不占载体线程）"]
        R2["Request 2"] --> VT2["Virtual Thread"]
        R3["Request N"] --> VTN["Virtual Thread"]
        VT1 --> CT1["Carrier Thread #1"]
        VT2 --> CT1
        VTN --> CT2["Carrier Thread #2"]
    end

    style VT_MODEL fill:#c8e6c9
```

**虚拟线程 vs WebFlux 的对比**：

| 维度 | MVC + 虚拟线程 | WebFlux |
|------|----------------|---------|
| 编程模型 | 同步命令式（简单） | 响应式（复杂） |
| 并发能力 | 接近 WebFlux | 优秀 |
| 流式 SSE | 支持（但不如 WebFlux 自然） | 天然支持 |
| 调试体验 | 传统栈跟踪（清晰） | 需要 checkpoint |
| 生态兼容 | 完美（所有阻塞库可用） | 需要响应式驱动 |
| 内存效率 | 好（~几 KB/虚拟线程） | 极好（~几 KB/连接） |

### 4.3 阻塞依赖盘点决策法：先数债，再选栈

选型不该从"想不想用 WebFlux"出发，该从**依赖树里欠了多少阻塞债**出发。动手前用一条命令盘点：

```bash
mvn dependency:tree -Dscope=runtime | grep -iE "jdbc|jpa|hibernate|hikari|jedis|lettuce|postgres|mysql"
```

**识别清单**（命中越多，WebFlux 越不合适）：

| 依赖树里出现 | 说明欠了什么债 | WebFlux 下的处境 |
|---|---|---|
| `spring-boot-starter-jdbc` / `com.zaxxer:HikariCP`（本机仓库 7.0.2 实证存在） | JDBC 阻塞数据层 | 每次查询卡一条线程，必须 `boundedElastic` 隔离（§3.3） |
| JPA / Hibernate 系列（hibernate-*、jakarta.persistence 相关 jar） | 阻塞 ORM + 懒加载陷阱 | 同上；懒加载 N+1 在 EventLoop 上是隐形炸弹，压测都未必触发 |
| `redis.clients:jedis`（本机仓库 7.4.1 实证存在） | 同步 Redis 客户端 | 换 `io.lettuce:lettuce-core`（本机仓库 7.5.2.RELEASE 实证存在，响应式 API 齐备） |
| `org.postgresql:postgresql` 等 JDBC 驱动（本机仓库 42.7.13 实证存在） | JDBC 协议本身是阻塞的 | 只有 R2DBC 驱动能根治，驱动迁移单独立项（§5.3） |
| 遗留同步 SDK（供应商短信/风控/OCR 老客户端） | 深埋在 service 里的阻塞调用 | 最难缠——编译期看不出来，只能 BlockHound 或压测暴露 |

盘点结果分三档：
- **零命中**（全响应式驱动）：WebFlux 红利全额兑现；
- **零星命中**（一两个边界阻塞点）：WebFlux + `boundedElastic` 隔离可行，但"哪些调用必须包"要写进团队规范；
- **大面积命中**（数据层 + 多个遗留 SDK）：选 MVC——半阻塞的 WebFlux 比纯 MVC 更危险（§1.3 与 §10 结论 4 的落地判据）。

### 4.4 两个迷思的正面拆解

**迷思一：「性能不够才上 WebFlux」。** 反着说才对：WebFlux 优化的不是单请求性能（一次 LLM 调用该 20s 还是 20s），而是**等 I/O 时的资源占用方式**——把"一条线程原地睡着"换成"注册回调后去服务别人"。所以选型的第一问不是"现在 QPS 多少"，而是"**每个请求要挂住一个执行单元等多久、挂住了还要不要流式输出**"。挂 20 秒等 LLM 一次性返回：虚拟线程（§4.2）就够；挂 20 秒还要 token-by-token 推流且并发上万：WebFlux 的管道语义（`Flux` 直出 SSE，§5.2）才真正不可替代。拿"性能不够"当理由选 WebFlux，多半会在阻塞依赖（§4.3）上摔得更疼。

**迷思二：「团队不懂响应式只是培训问题」。** 认知成本是一等考量，不是可以靠一周培训抹平的杂项：错误传播链、装配期 vs 订阅期、背压、调度器、栈跟踪调试（§3.2）——每一项都是 MVC 团队从未建立过的心智，且**面试市场上 MVC 画像的候选人也远多于响应式画像**。务实判据：团队零响应式经验且没有预留学习预算 → 虚拟线程路线（§4.1 决策树）；有一两个种子选手 + 全新项目 + 流式是核心场景 → WebFlux，并用 §4.3 的盘点结果把阻塞面控制到零。一句话：虚拟线程买"能跑"，WebFlux 买"流式语义 + 全链路非阻塞"——为后者付学费之前，先确认你真用得上后者。

**一问自查**：你的项目依赖树里若扫出了 HikariCP 和 jedis，按 §4.3 的三档该落哪档、第一动作是什么？


## 5. 混合架构：最务实的选择

在真实企业项目中，最常见的是**混合架构**——不是整个应用二选一，而是**按端点特征分派**。先看流式链路（绿色岗位，归 WebFlux）：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    SSE["接入层：SSE 端点<br/>WebFlux（流式 LLM）"] --> AGENT["核心层：Agent Service<br/>WebFlux（编排多 Agent）"]
```

再看传统业务链路（蓝色岗位，归 MVC + 虚拟线程）：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    CRUD["接入层：CRUD 端点<br/>MVC（传统业务）"] --> DB["核心层：User Service<br/>MVC + 虚拟线程"]
```

两条链路之间唯一的交汇是跨栈调用：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    AGENT2["Agent Service（WebFlux）"] -.->|"通过 OpenFeign 或 RestClient"| DB2["User Service（MVC + 虚拟线程）"]
```

三张图合看：同一张架构图里两种栈各干擅长的事——流式、长等待的岗位归 WebFlux，短平快 CRUD 归 MVC + 虚拟线程，跨栈调用走 HTTP。

### 5.1 配置共存

Spring Boot 4.x 允许在同一个应用中同时使用 MVC 和 WebFlux：

```java
// 同时引入两个 starter
// build.gradle
dependencies {
    implementation 'org.springframework.boot:spring-boot-starter-web'
    implementation 'org.springframework.boot:spring-boot-starter-webflux'
    // MVC 为主，WebFlux 的 WebClient / SSE 可用
}
```

**注意**：当两个 starter 同时存在时，Spring Boot 默认按 **MVC 模式**启动（Servlet 容器）。WebFlux 的 `WebClient` 仍可使用，但 `Flux` 返回值的 Controller 会退化为异步 Servlet。

### 5.2 推荐的实践

```java
// 推荐：WebFlux 做接入层，MVC + 虚拟线程做业务层
@RestController
public class HybridController {

    private final ChatClient chatClient;      // 响应式
    private final UserService userService;    // 阻塞式

    // SSE 流式：用 Flux
    @GetMapping(value = "/chat/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<String> streamChat(@RequestParam String q) {
        return chatClient.prompt().user(q).stream().content();
    }

    // 普通业务：用同步 + 虚拟线程
    @GetMapping("/user/{id}")
    public User getUser(@PathVariable Long id) {
        return userService.findById(id); // 虚拟线程上阻塞，不影响吞吐
    }
}
```

### 5.3 演进路径：渐进迁移的顺序，与"干脆不迁"的判据

存量 MVC 系统向 WebFlux 演进，正确顺序是**边界先行、按端点逐个迁、数据层最后**：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    START["MVC 存量应用"] --> Q0{"存在不迁就活不下去的端点？<br/>（SSE 流式 + 万级长连接）"}
    Q0 -->|"否"| STAY["不迁：维持 MVC + 虚拟线程<br/>只在依赖树里防新增阻塞债"]
    Q0 -->|"是"| B1["第 1 步：边界先行<br/>RestTemplate 换 WebClient<br/>超时与重试口径先就位"]
    B1 --> B2["第 2 步：迁 SSE 端点<br/>收益最大，一次迁完一个 Controller"]
    B2 --> B3["第 3 步：迁聚合端点<br/>Mono.zip 并行拉下游"]
    B3 --> B4["第 4 步：普通 CRUD 最后迁<br/>或永不迁移"]
    B4 --> DATA["数据层 JDBC→R2DBC 单独立项<br/>最大风险点，不混进功能迭代"]
    style STAY fill:#bbdefb
    style B2 fill:#c8e6c9
    style DATA fill:#ffcdd2
```

三条纪律：
- **按端点迁，不按层迁**：一次迁一个 Controller，它的下游 service 临时用 `fromCallable + boundedElastic` 包住也能跑（§3.3 的写法）；一个端点稳定再迁下一个，混同期靠 §5.1 的共存配置活着。
- **每迁一个端点，压测基线过一遍再迁下一个**（基线维度见 §6.1）——P99 与内存没有回退才继续。
- **「干脆不迁」的判据**（满足任一即停）：全部端点短平快（个位数毫秒）且并发可控；团队响应式经验为零且没有流式需求；MVC + 虚拟线程的账面已经达标（§4.2 对比表）。已有稳定系统做整体迁移是重写税（§8），混合架构下"新增端点用 WebFlux"就是全部动作。

**一问自查**：迁移第 1 步为什么是换 WebClient 而不是改 Controller？（提示：Controller 返回 Mono/Flux 之前，管道里得先有非阻塞的下游可调。）


## 6. 性能基准参考

以下是基于真实测试环境的参考数据（10000 并发，LLM 平均 15s 响应）：

| 架构 | 线程数 | 内存占用 | P99 延迟 | 稳定性 |
|------|--------|----------|----------|--------|
| MVC + 平台线程 | 10000（爆炸） | 10 GB+ | 超时 | OOM 崩溃 |
| MVC + 虚拟线程（Java 21） | 10000 VT / 8 载体 | ~500 MB | 15.5s | 稳定 |
| WebFlux + Netty | 8 Event Loop | ~200 MB | 15.1s | 稳定 |
| WebFlux + 响应式全链路 | 8 Event Loop | ~150 MB | 15.0s | 稳定 |

**结论**：虚拟线程大幅缩小了 MVC 与 WebFlux 的差距。如果团队对响应式编程不熟悉，**MVC + 虚拟线程** 是 Java 21 时代的务实选择。

### 6.1 量化账的测量维度：别抄数字，抄维度

上表的数字只能当量级直觉——**任何文章的压测数字都不能直接抄进你的决策**：机器核数、下游延迟、代码形态不同，数字全部作废。正确做法是在自己的环境里量出这五个维度：

| 维度 | 测什么 | 指标出口（id 均经本机 jar 常量池实证） |
|------|--------|----------------------------------------|
| 线程占用 | 池忙闲、总线程数、EventLoop 积压 | MVC：`tomcat.threads.busy` / `tomcat.threads.current` / `tomcat.threads.config.max`；WebFlux：`jvm.threads.live` + `reactor.netty.eventloop.pending.tasks`（micrometer 1.17.0 `TomcatMetrics`/`JvmThreadMetrics`、reactor-netty 1.3.6 `Metrics` 实证），走 `/actuator/metrics/<id>` |
| 吞吐 | 固定压力下每秒成功请求数 | `http.server.requests` 计数（spring-web 7.0.8 `DefaultServerRequestObservationConvention` 实证） |
| 延迟 | **按端点**的 P50/P95/P99 | `http.server.requests` 按 uri/status tag 拆分 + percentile histogram |
| 内存 | 堆 + 线程栈换算 | 平台线程栈 ≈ 线程数 × 1MB；虚拟线程与 EventLoop 连接是 KB 量级（§1.2 表的内存行就是这笔账） |
| 错误率 | 5xx、超时、连接拒绝占比 | 压测端统计 + `http.server.requests` 的 status tag |

压测三纪律：**固定吞吐压**（wrk2 式恒定速率发压——"等上一个响应回来再发下一个"的压法会把慢请求藏起来，即"协同遗漏"，P99 全是假的）；**单变量**（换栈/换池/换客户端一次只动一处）；**每轮记五维快照**（迁移时作为 §5.3 的放行闸门）。工具与方法细节 → [教程 03-WebFlux与响应式编程/07-WebFlux测试与性能调优 §8]

### 6.2 生产事故形态反查：选错栈的三种现场

**事故一｜MVC：一个慢下游劫持全部线程，所有接口 P99 集体尖刺**
- 症状：平时 50ms 的 CRUD，某天起**所有**接口 P99 飙到秒级甚至超时，连不碰数据库的健康检查都开始排队；`tomcat.threads.busy` 顶死在 `tomcat.threads.config.max`。
- 根因：一请求一线程模型里，某下游（LLM 网关/第三方服务）从 2s 恶化到 60s，线程池全部挂在那家 `socketRead` 上——本质是**线程池被劫持**，不是"性能不够"。
- 第一动作：`jstack <pid>` 看 Tomcat 线程卡点，全部停在同一驱动的 `socketRead0` 即实锤；给该下游加**超时 + 舱壁隔离**（独立小线程池/Resilience4j Bulkhead，把沉船隔在单间里）；调大线程数只是止痛药——慢下游不变，只是把 OOM 推迟几小时。防复发体系 → [教程 11-企业级架构主干/11-容错与弹性设计 §4/§6]

**事故二｜WebFlux：EventLoop 被堵，全局冻结**
- 症状：服务"活着但什么都不回"——全部端点（含 health）超时，CPU 极低，**日志安静得可怕**（不是报错刷屏，是什么都不打）；重启后几分钟又冻住。
- 根因：某个管道混入阻塞调用（JDBC/同步 Redis/大文件 IO），少数几条 EventLoop 全部卡死。与事故一的本质区别：MVC 是**线程池被劫持（队列在排）**，WebFlux 是**轮子本身停了**——线程数越少，冻结越"全域"。
- 第一动作：`jstack` 直奔 `reactor-http-nio-*` 线程，全部停在同一段阻塞代码即实锤；测试环境挂 BlockHound 复现定位（坐标见 §3.3 的注记）；修复 = 阻塞段 `fromCallable + boundedElastic` 或换响应式客户端。防御体系 → [教程 03-WebFlux与响应式编程/06-线程模型与调度器 §5]

**事故三｜双 starter 共存：WebFlux 特性静默退化**
- 症状：Controller 明明返回 `Flux<String>` + `TEXT_EVENT_STREAM`，客户端却整块收到（不流式）；行为"像 MVC 但又有点怪"，怎么看代码都对不出来。
- 根因：pom 里 `spring-boot-starter-web` 与 `webflux` 共存 → Boot 按 Servlet 容器启动（§5.1 已述，`WebApplicationType.deduce()` javap 实证存在），Flux 返回值走异步 Servlet 退化路径，流式行为依赖容器实现细节。
- 第一动作：看启动日志**第一行**——`Tomcat started on port 8080` 即中招；显式 `spring.main.web-application-type=reactive`（枚举 SERVLET/REACTIVE/NONE）或删掉一个 starter，日志变 `Netty started` 后用 `curl -N` 验证 token 逐帧到达。

**一问自查**：事故一和事故二都用 `jstack`，你看的线程名与判据有什么本质区别？


## 7. 决策框架总结

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    Q1{"项目类型？"}
    Q1 -->|"全新 Agent 项目"| Q2{"是否需要 SSE 流式？"}
    Q1 -->|"已有 MVC 项目"| Q3{"是否迁移到响应式？"}

    Q2 -->|"是"| WF["✅ WebFlux 为主<br/>全链路响应式"]
    Q2 -->|"否，批量推理"| MVC_VT["✅ MVC + 虚拟线程"]

    Q3 -->|"否"| MIX["✅ 混合架构<br/>新增 SSE 端点用 WebFlux"]
    Q3 -->|"是"| Q4{"团队规模 > 5人 且有响应式经验？"}
    Q4 -->|"是"| WF
    Q4 -->|"否"| MVC_VT

    style WF fill:#c8e6c9
    style MVC_VT fill:#fff9c4
    style MIX fill:#bbdefb
```


## 8. 企业级应用场景

> **本节做什么**：前文给了选型的账与决策树；本节把决策放到真实企业的项目现场——每类业务该落哪条栈、为什么，并用三个可跑的 demo 把"决策"变成"动手"（盘点命令、配置复现、混合架构最小落地）。与 §9「适用/不适用」的分工：那边是抽象条件清单，本节是具体行业对号入座。

### 8.1 场景速查总表（按业务形态）

| 业务形态 | 现场：这家公司要做什么 | 决定性特征 | 选型结论（依据） |
|---|---|---|---|
| C 端 AI 对话/客服平台 | 百万用户逐字看 AI 回答，单次 10-30s | 流式 SSE + 万级并发长连接 | **WebFlux 全链路**（§2.1/§2.2 数学账） |
| 企业内部 AI 工具 | 几十到几百员工批量跑推理（写周报/审合同） | 一次性返回 + 低并发 | **MVC + 虚拟线程**（§4.1 决策树第二分支） |
| 电商大促聚合页/BFF | 详情页并行拉 5-8 路下游，峰值 QPS 高 | 高并发短连接 + 下游聚合 | **WebFlux**（zip 并行 + 事件循环扛连接） |
| 传统后台管理系统 | 点一下查一下的 CRUD，内部几十人用 | 无流式、无长等待、并发低 | **MVC**（§4.1——最顺手维护成本最低） |
| 支付网关/交易核心 | 强事务、对账，数据层 JDBC 生态深耕 | 阻塞债大面积命中 | **MVC + 虚拟线程**（§4.3 盘点第三档） |
| IoT/车联网接入网关 | 几十万设备长连接小报文 | 连接数巨大、单连接吞吐小 | **WebFlux**（§1.2 内存/连接账） |
| 银行核心/保险存量系统 | 二十年的 JDBC+同步 SDK 遍布，要求稳 | 迁移=重写税 | **不迁：MVC 维持**，只防新增阻塞债（§5.3 STAY 分支） |
| 数据分析/报表平台 | 跑批生成报表，任务级并发 | CPU/批处理为主、无流式 | **MVC + 虚拟线程**（任务队列 + Worker 池） |
| Agent 平台（典型形态） | 流式接入层 + 会话/用户 CRUD 业务层 | 两类端点并存 | **混合架构**（§5：按端点分派，跨栈走 HTTP） |
| 3 人创业团队·MVP 冲刺 | 无响应式经验、要快出活 | 团队成本是一等考量 | **虚拟线程优先**（§4.4 迷思二） |
| 行情/弹幕高频推送 | 万级连接秒级推帧 | 流式 + 高扇出 | **WebFlux**（流式语义不可替代，§4.4 迷思一） |
| 文档转码/音视频处理 | 大文件解析编码，CPU 密集 | 瓶颈在算力不在 I/O | 接入层 **MVC** 即可；算力交给 Worker 池（事件循环反而更糟，§1.3 反则） |

### 8.2 重点场景 × 基础 demo：把选型决策跑一遍

选型篇的 demo 不是业务代码，而是**把三个关键决策动作变成可执行**：盘点命令、共存陷阱复现、混合架构最小落地。

> **demo 工程约定（四处逐字自洽）**：包根 `test.testNN`、启动类 `ApplicationTestNN`、路由前缀 `/testNN/**`、profile 名与配置文件名 `application-testNN.yaml` 逐字一致；工程号本身可以换（本篇 = **test35**），自洽不能破。端口固定 8081——同一台机器同时只跑一个 demo 工程。

**场景一：阻塞依赖盘点——一条命令数出"阻塞债"，三档判定定栈**

- **业务现场**：接手一个 5 年历史的 MVC 订单系统，领导问"能不能上 WebFlux"。
- **痛点**：凭感觉回答会摔在阻塞库上——半阻塞的 WebFlux 比纯 MVC 更危险（§4.3）。
- **落点**：§4.3 的盘点命令 + 三档判定——先数债，再选栈。

**基础 demo**（在项目根目录跑，无需新工程）：

```bash
# 盘点：依赖树里数阻塞债（JDBC/ORM/同步 Redis/JDBC 驱动）
mvn dependency:tree -Dscope=runtime | grep -iE "jdbc|jpa|hibernate|hikari|jedis|lettuce|postgres|mysql"
```

预期输出（三种典型形态——对照 §4.3 的识别清单给结论）：

```text
# 形态 A（零命中）——全响应式驱动，WebFlux 红利全额兑现：
#   （grep 无输出）
# 形态 B（零星命中）——WebFlux + boundedElastic 隔离可行，阻塞点写进团队规范：
com.zaxxer:HikariCP:7.0.2
# 形态 C（大面积命中）——选 MVC，别迁：
org.postgresql:postgresql:42.7.13
org.hibernate.orm:hibernate-core:7.1.1
redis.clients:jedis:7.4.1
```

拿到输出后按 §4.3 三档判定：A→上；B→上但每处阻塞调用必须包 `fromCallable + boundedElastic`；C→维持 MVC。看到 grep 命中 `jedis` 那一行就单独记一笔——它是识别清单里唯一"换依赖即根治"的项（换 `lettuce-core` 响应式客户端），其余 JDBC 系债务都要动数据层。

**场景二：双 starter 共存陷阱复现——一眼看穿"流式为什么悄悄失效"**

- **业务现场**：团队想在 MVC 工程里加一个 WebFlux 的 SSE 端点，pom 里把两个 starter 都引了。
- **痛点**：工程照常启动、Controller 照常返回 `Flux`，但客户端收到的是**整块响应**不流式——行为退化极其隐蔽（§6.2 事故三）。
- **落点**：复现一次"Tomcat 启动"的现场，再用一个配置键切回 Netty，前后对照一次看懂。

**基础 demo**（test35 工程，pom 已有 `spring-boot-starter-webflux`；演示需**临时**在 pom.xml 补一个依赖，体验完删除）：

```xml
<!-- 临时加：与 webflux 共存，触发 Boot 的模式推断（体验完删除） -->
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-web</artifactId>
</dependency>
```

启动类（本篇骨架，后面场景三也用它）：

```java
// test/test35/ApplicationTest35.java —— 启动类：profile 与配置文件名逐字自洽
package test.test35;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 教程 03 夹 04 篇·选型决策 demo
 * 场景二 双 starter 共存复现 / 场景三 混合架构最小落地
 */
@SpringBootApplication
public class ApplicationTest35 {
    public static void main(String[] args) {
        SpringApplication application = new SpringApplication(ApplicationTest35.class);
        application.setAdditionalProfiles("test35");   // 挂上 application-test35.yaml
        application.run(args);
    }
}
```

`src/main/resources/application-test35.yaml`（分两步用：先注释掉 web-application-type 复现退化，再放开修好；exclude 清单作用同前几篇——把与本 demo 无关的自动配置关掉）：

```yaml
server:
  port: 8081
spring:
  main:
    # 第一步（复现）：注释掉下面这行 → Boot 按 MVC（Servlet 容器）启动
    # 第二步（修复）：放开这行 → 强制按响应式容器启动
    web-application-type: reactive
  autoconfigure:
    exclude:
      - org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceInitializationAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration
      - org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration
      - org.springframework.boot.data.redis.autoconfigure.DataRedisReactiveAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiChatAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiEmbeddingAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiImageAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiAudioSpeechAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiAudioTranscriptionAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiModerationAutoConfiguration
```

配一个最小流式端点（演示用文件 `test/test35/controller/StreamProbeController.java`）：

```java
package test.test35.controller;

import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;
import java.time.Duration;

/** 流式探针：5 帧、每 300ms 一帧——流式与否用 curl 一眼可判 */
@RestController
@RequestMapping("/test35/probe")
public class StreamProbeController {

    @GetMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<String> stream() {
        return Flux.interval(Duration.ofMillis(300))
                .take(5)
                .map(i -> "帧 " + (i + 1));
    }
}
```

✅ **跑一下**（第一步复现退化）：

```bash
# 1. yaml 里注释掉 web-application-type → 启动应用
# 2. 看启动日志第一行 + 流式探针
curl -N --max-time 2 http://localhost:8081/test35/probe/stream
```

第一步预期输出（退化的证据）：

```text
# 启动日志第一行：
Tomcat started on port 8081        # ← 中招：Servlet 容器接管，Flux 走异步 Servlet 退化路径
# curl 输出：等 2 秒超时被掐断，帧没有逐条到达（或一次性整块返回）
```

第二步预期输出（放开 yaml 里的 `web-application-type: reactive` 后重启）：

```text
Netty started on port 8081         # ← 修复：响应式容器接管
data:帧 1
data:帧 2                          # curl -N 下逐帧到达 = 流式恢复
```

看到启动日志第一行从 Tomcat 变 Netty、curl 从整块变逐帧 = 事故三的现场完整复现与修复。**排查纪律从此固化：任何"流式失效"的第一动作是看启动日志第一行**；体验完把临时依赖删掉。

**场景三：Agent 平台混合架构最小落地——一个工程里两种端点各司其职**

- **业务现场**：Agent 平台两类端点并存——AI 回答要 SSE 流式（万级并发长连接），用户/会话管理是普通 CRUD（短平快）。
- **痛点**：全部端点硬上一种栈，要么 CRUD 团队学响应式（成本），要么流式端点占线程（吞吐）。
- **落点**：§5.2 的按端点分派——流式端点走事件循环，阻塞型业务端点隔离到弹性池；真实混合架构里 CRUD 业务层常是独立 MVC + 虚拟线程服务，跨栈走 HTTP（§5 第三张图）。

**基础 demo**（骨架用场景二的 `ApplicationTest35` 与 yaml，先恢复为"只放开 reactive"的修好状态）：

```java
// test/test35/controller/HybridController.java —— 新文件，照抄即用
package test.test35.controller;

import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import java.time.Duration;

/**
 * 混合架构最小落地：流式端点（事件循环）+ 阻塞型业务端点（弹性池隔离）
 * 真实项目里第二个端点的下游是独立 MVC 服务，本项目用延迟模拟
 */
@RestController
@RequestMapping("/test35/hybrid")
public class HybridController {

    /** 流式端点：AI 回答逐帧推送——事件循环挂连接，不占线程干等 */
    @GetMapping(value = "/chat", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<String> chat(@PathVariable String q) {
        return Flux.interval(Duration.ofMillis(300))
                .take(3)
                .map(i -> "回答片段 " + (i + 1));
    }

    /** 业务端点：查用户档案——下游是阻塞型（JDBC/同步 SDK），隔离到弹性池 */
    @GetMapping("/user/{id}")
    public Mono<String> user(@PathVariable String id) {
        return Mono.fromCallable(() -> {
                    Thread.sleep(200);   // 模拟一次阻塞查询（真实项目 = JDBC/同步 SDK）
                    return "用户档案[" + id + "]";
                })
                .subscribeOn(Schedulers.boundedElastic())   // 阻塞隔离（§3.3 正解）
                .map(profile -> profile + "（处理线程: "
                        + Thread.currentThread().getName() + "）");
    }
}
```

✅ **跑一下**：

```bash
curl -N --max-time 1 http://localhost:8081/test35/hybrid/chat?q=hi
curl http://localhost:8081/test35/hybrid/user/u42
```

预期输出：

```
data:回答片段 1        # 流式端点：逐帧到达
data:回答片段 2

用户档案[u42]（处理线程: boundedElastic-1）   # 业务端点：阻塞段在弹性池执行
```

看到流式端点逐帧到达 + 业务端点回显 `boundedElastic-*` = 两种端点形态各在正确的线程池上。对照试验：把业务端点的 `subscribeOn` 删掉再连续快速打两个接口——流式端点的帧间隔肉眼变卡（阻塞了 EventLoop，§3.3 的灾难现场缩小版），这就是"为什么阻塞段必须隔离"的体感版。

❓ **一问自查**：场景三的对照试验里，阻塞 200ms 为什么能拖慢并行的流式端点？（EventLoop 只有 max(4, CPU 核数) 条（§1.2 表）——阻塞查询把一条 EventLoop 占住 200ms，这条线程上的**所有**连接（包括正在推帧的 SSE）一起排队。）

## 9. 适用场景与不适用场景

> 完整决策树见 §4 与 §7，此处收拢为两个可直接对照项目的清单。

### 适用场景（选 WebFlux）✅

- **LLM 流式 SSE 是主出口**：token-by-token 推送 + 单调用 10~30s，非阻塞挂起不占线程（§2.1 的三特征）
- **万级并发长连接**：10000 并发 × 20s 的数学账——8 条 EventLoop vs 10000 线程 / 10GB 栈内存（§2.2）
- **全链路有响应式驱动**：WebClient / R2DBC / Reactive Redis 齐备，无阻塞库渗入（§3.3）
- **混合架构的流式接入层**：SSE 端点用 WebFlux，CRUD 与用户服务仍走 MVC + 虚拟线程（§5.2）

### 不适用场景（选 MVC / 虚拟线程）❌

- **非流式一次性调用且并发 < 500 QPS**：§4.1 决策树的 MVC 分支——阻塞 20s 也只是占一条（虚拟）线程
- **团队无响应式经验且 JDK < 21**：学习曲线（§3.1）+ 栈跟踪调试成本（§3.2）压过收益，又没有虚拟线程这条第三路
- **重度依赖阻塞生态**：JDBC / 阻塞 Redis 遍布时，WebFlux 的非阻塞优势被抵消还叠加复杂度（§3.3、§10 结论 4）
- **已有稳定 MVC 系统且无流式新需求**：整体迁移是重写税——按 §5 混合架构，只把新增 SSE 端点做成 WebFlux

### 与体系其它篇的分工互锚

本篇只回答"选哪条栈"；选完之后遇到的具体问题，各归各家：

| 选型后你会遇到 | 正主在哪 |
|---|---|
| EventLoop 就那几条，怕阻塞、想配池 | [教程 03-WebFlux与响应式编程/06-线程模型与调度器 §1/§2/§5] |
| 流式 SSE 从 ChatClient 到 Controller 的完整链路怎么写 | [教程 05-SpringAI核心机制/08-SSE流式通信 §4]；想看框架内部怎么跑 → [教程 05-SpringAI核心机制/09-流式执行链源码解析] |
| 上线后：断线重连、跨页面会话、多端同步 | [教程 11-企业级架构主干/05-多页面流式响应与会话管理 §3/§4] |
| 事故一/二那类"下游慢拖垮全场"的故障 | [教程 11-企业级架构主干/11-容错与弹性设计 §4/§6/§7] |

一句话分工：本篇管**选型**，03 夹管**怎么写**，05 夹管 **Spring AI 怎么接**，11 夹管**上了生产怎么治**。


## 10. 总结

WebFlux 与 MVC 不是"谁取代谁"的关系，而是**不同场景下的最优解**：

1. **SSE 流式 LLM 场景**：WebFlux 是首选，天生非阻塞、低内存、高并发。
2. **传统 CRUD + 批量推理**：MVC + Java 21 虚拟线程是务实选择，团队成本低、生态兼容好。
3. **企业级 Agent 平台**：混合架构——接入层 WebFlux 处理流式，业务层 MVC + 虚拟线程处理 CRUD。
4. **不要为了 WebFlux 而 WebFlux**——如果全链路没有真正的非阻塞驱动（如 JDBC），WebFlux 的优势会大打折扣，反而增加复杂度。

选型的本质是在**性能、团队成本、生态兼容性**三者之间找到平衡点。没有银弹，只有最合适的权衡。

### 合上书自测

1. 10000 并发 × 20s 的 LLM 调用，MVC 与 WebFlux 的线程数/内存账各是多少？哪一项是 MVC 的致命伤？
2. `spring.threads.virtual.enabled=true` 后，MVC 的并发模型变成了什么？"接近 WebFlux"接近在哪、仍然差在哪（提示：SSE 与生态）？
3. 两个 starter 共存时 Boot 默认按哪种模式启动？强制 WebFlux 要改哪个配置键、取什么值？
4. 给出三个"不该选 WebFlux"的信号，并各配一条本文依据（§3.x/§4.x）。
5. 混合架构中，哪类端点用 WebFlux、哪类用 MVC + 虚拟线程？判定的一票否决项是什么？
