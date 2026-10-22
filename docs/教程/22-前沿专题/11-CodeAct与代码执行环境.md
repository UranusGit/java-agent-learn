# CodeAct 与代码执行环境：让 Agent 写代码，而不是堆工具调用

> **定位**：本文讲 CodeAct 范式的工程落地——Agent 的"行动"不再是一个个 JSON 参数的工具调用，而是**生成一段可执行代码，丢进受控执行环境跑完，拿回结果继续推理**。重点全在工程：什么时候该选它、Java 侧执行环境四选型怎么判、JShell 基础执行器与 Docker 沙箱执行器两套可抄实现、输出治理与错误回灌修复循环、安全红线检查单。读者画像：已掌握工具调用的 Java 工程师与 Agent 架构师。前置阅读：[教程 00-Agent基础与核心/03-工具调用 §3]（`@Tool` 声明）、[教程 05-SpringAI核心机制/07-工具调用进阶与ToolCallingManager §2]（工具装配管线）。

> **为什么它值得单独一篇**：工具调用（Function Calling）解决的是"让模型能调函数"，CodeAct 解决的是"复杂任务的**表达效率**"——当任务需要循环、分支、把三个工具的中间结果组合运算时，逐次工具调用会把所有中间数据灌进 LLM 上下文（token 爆炸 + 每步都有决策延迟），而 CodeAct 让这些逻辑**在沙箱里一段代码跑完**。这是 2025-2026 年 Agent 工程从"工具堆叠"走向"能力表达"的关键范式，OpenAI 的 Code Interpreter、Anthropic 的 code execution tool、Claude Code 的 bash 工具，本质都是它。调研视角的延伸阅读见 [前沿 13-Agent代码生成与SWE基准深挖]。


## 1. CodeAct 是什么：从"递 JSON"到"写代码"

**一句话定义**：CodeAct = 让 LLM 把"下一步动作"写成一段程序（调用已注册的工具 API 与标准库），交由隔离的执行环境运行，程序的标准输出/返回值作为 Observation 回灌给模型，循环直到任务完成。

它与传统 Function Calling 的差异，用一个任务看最清楚——"从 100 条订单里筛出金额超 500 的、按时间排序、取前三条拼成报表"：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    subgraph fc["传统 Function Calling：每步一次模型往返"]
        direction TB
        F1["LLM 决策：调 queryOrders(参数)"]
        F2["工具返回 100 条订单 JSON<br/>全部灌进上下文"]
        F3["LLM 决策：调 filterOrders(...)"]
        F4["工具返回过滤结果 JSON"]
        F5["LLM 决策：调 sortAndTop3(...)"]
        F6["工具返回最终 JSON"]
        F1 --> F2 --> F3 --> F4 --> F5 --> F6
    end
    subgraph ca["CodeAct：一段代码跑完"]
        direction TB
        C1["LLM 生成一段代码<br/>orders = queryOrders()<br/>big = [o for o in orders if o.amount > 500]<br/>print(top3(sorted(big))]"]
        C2["沙箱执行<br/>循环/分支/组合全在代码内"]
        C3["只回灌一行标准输出<br/>（最终报表）"]
        C1 --> C2 --> C3
    end
    style F2 fill:#ffcdd2
    style F4 fill:#ffcdd2
    style C3 fill:#c8e6c9
```

三个工程收益，逐条对应上面的图：

1. **中间结果不过 LLM 上下文**——100 条订单 JSON 在 Function Calling 里要进上下文两三次；CodeAct 里它只存在于沙箱内存，回灌的只有最终一行。数据量越大，节省越陡（万行级数据是"能不能做"的分水岭，不是"快慢"问题）
2. **控制流零模型往返**——循环、分支、异常处理在代码里是纳秒级的，变成工具调用就是每轮一次 LLM 往返（秒级 + 一次 token 计费）
3. **表达力升维**——"把 A 工具的结果喂给 B 工具、失败换 C 工具重试"这类编排逻辑，在 Function Calling 里需要模型"记住"并逐步执行；在代码里就是普通赋值与 try/catch

**易混概念辨析**（三个"不是"）：

- **不是"让模型写代码当答案"**——生成一段示例代码放进回答里，那是代码生成；CodeAct 的代码是**被真实执行的行动**，执行结果参与后续推理
- **不是 Text-to-SQL 的推广**——Text-to-SQL 面向单一固定 DSL（SQL），CodeAct 的"语言"是通用编程语言 + 一组工具 API，表达域宽得多
- **不是替代工具注册**——工具仍然是能力底座（`@Tool` 声明的那些），CodeAct 改变的是**组合方式**：从"每步由模型决定调用哪个"变成"一段代码里随意组合"。没有工具层的 CodeAct 等于让模型裸写程序，能力受限于沙箱预装的东西


## 2. 工程选型：什么时候该上 CodeAct

不是所有任务都值得。选型判据一张表：

| 任务特征 | 推荐范式 | 理由 |
|---------|---------|------|
| 单一工具、参数明确（查天气、发通知） | Function Calling | CodeAct 是杀鸡用牛刀：多一层代码生成与执行延迟 |
| 多工具编排、有中间数据组合 | CodeAct | 中间结果不过 LLM，token 与延迟双降 |
| 需要循环/分支/数值计算 | CodeAct | 控制流进沙箱，避免"模型逐轮决策循环"的不可控 |
| 万行级数据加工/文件批处理 | CodeAct（几乎唯一解） | 数据灌上下文直接超窗 |
| 强低延迟（<1s 响应） | Function Calling | CodeAct 的生成+执行+可能的自修复循环延迟更高 |
| 高危操作（删库、转账） | Function Calling + HITL | 代码的"一步做多事"让审批粒度变粗，危险操作适合离散可审批的调用 |

**生产主流是混合形态**：常规工具照常注册（高频、简单、需要审批粒度的），再加一个 `execute-code` 工具承接复杂编排。模型自己判断何时写代码——这正是 Anthropic 官方 code execution tool 的形态：它不是新模式开关，而是工具箱里多了一个"可以写代码"的工具。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TD
    T["新任务进来"] --> Q1{"任务是否需要<br/>组合/循环/大数据加工？"}
    Q1 -->|"否"| FC["离散工具调用<br/>（审批粒度细，延迟低）"]
    Q1 -->|"是"| Q2{"中间数据量大？<br/>（万行级/大文件）"}
    Q2 -->|"是"| CA["CodeAct（必需）"]
    Q2 -->|"否"| Q3{"操作是否高危<br/>需要逐步审批？"}
    Q3 -->|"是"| FC
    Q3 -->|"否"| CA
    style CA fill:#c8e6c9
    style FC fill:#bbdefb
```


## 3. Java 侧执行环境四选型

CodeAct 的工程质量取决于执行环境。Java 生态四条路线，按隔离强度递增：

| 路线 | 隔离强度 | 启动延迟 | 依赖成本 | 适用阶段 |
|------|---------|---------|---------|---------|
| **JShell**（JDK 自带 `jdk.jshell`） | 弱：独立子进程 JVM，但进程内无沙箱（能读本机文件/出网） | 每会话一次，~1s | 零（JDK 21 自带） | 本地开发、原型、教学 |
| **GraalJS embed**（`org.graalvm.polyglot`） | 中：JVM 内嵌解释执行，可配权限沙箱（限制 IO/线程/反射） | 毫秒级（引擎常驻） | 需加依赖 | 低延迟、轻量任务 |
| **Docker 容器**（`ProcessBuilder` + `docker run`） | 强：进程级隔离 + 资源限额 + 网络禁用 | 每次执行秒级（可用常驻容器摊薄） | 需 Docker 运行时 | **生产主流** |
| **独立代码执行服务**（HTTP 调 E2B 类/自建） | 最强：独立集群 + 独配额与审计 | 网络往返 + 服务内执行 | 需独立部署 | 多租户平台、合规要求高 |

选型判据三问：**代码不可信程度多高？**（自己产品的内部任务 vs 直接执行用户代码）→ 决定隔离下限；**单次任务的数据量与时长？** → 决定资源限额；**是否多租户共享执行能力？** → 决定要不要独立服务。判据的极端情况：执行"用户提供代码"（C端产品）一律 Docker 起步，JShell/GraalJS 不构成安全边界。

本体系内三条已有锚点与本文的关系：[教程 26-AgentScopeJava框架/11-沙箱与技能体系] 是 AgentScope 框架自带的 Docker 沙箱机制（框架替你管沙箱）；[教程 22-前沿专题/01-ComputerUse与浏览器Agent] 的截图-动作循环跑在完整虚拟机沙箱里；本文讲的是**主线 Spring AI 里自己动手搭**这条线。

### 3.1 第五选型：托管沙箱服务（E2B/Daytona）与 Java 接入

上表四条路线都是**自建**——沙箱跑在你控制的机器上，隔离机制与运维都归你。还有第五条路：**托管沙箱服务**——把 microVM（micro 虚拟机：一台极小的虚拟机只跑一个任务，隔离谱系里最硬的一档）级的执行环境**整体外包给厂商**，你的 Agent 只通过 API 创建沙箱、投递代码、取回结果。对本篇主线而言，它是 §5 Docker 路线之外的"买而不是建"选项。

**定位一句话**：托管沙箱 = microVM 档的**外包**，不是第六种隔离技术。E2B/Daytona 的隔离底座正是上表最强的那一档（Firecracker：AWS 开源的轻量虚拟机引擎，Lambda 的隔离底座），五类隔离谱系的机制正本见 [教程 12-Agent安全深度/04-沙箱与隔离机制 §2]，此处锚不重讲——变化的只有一件事：**谁来运维**。

**隔离真相（厂商宣称值，对照自建口径）**：

- **E2B**：官方口径 = Firecracker microVM 底座 + 自研内存快照层，快照恢复冷启动 <200ms、单沙箱最长运行 24h、支持 pause/resume（暂停后把现场存成快照，日后再恢复继续跑）（三项均为**厂商宣称值**）。对照自建口径：Firecracker 项目官方数据为 ~125ms 启动、单 microVM 额外内存开销 ~5MB——两个数字不可直接比大小：托管的 <200ms 是"从内存快照解冻"，自建的 ~125ms 是"从零拉起一台干净 VM"
- **Daytona**：同为 Firecracker 底座，宣称沙箱启动 <90ms（**厂商宣称值**，走的同样是快照恢复路径）
- **Modal**：另一条技术路线——不上 microVM，走**容器 + 内存快照**的 scale-to-zero（无请求时实例缩容到零，来请求再从快照恢复）

读这类数字的方法论提醒：宣称值出自厂商营销页、验证路径不可复现；自建口径（Firecracker 官方 125ms/~5MB）背后有开源仓库与 benchmark 可复核。做容量规划与 SLO 承诺时以后者为准，前者只当体验预期。

两个范式一句话对比：**快照恢复**（E2B/Daytona/Modal）卖的是"环境延续性"——解冻出的是打快照那一刻的环境，装过的依赖还在；**每次冷启干净 VM**（自建 Firecracker 池）卖的是"环境一次性"——每个任务从干净状态开始，绝不继承上一个任务的任何东西。沙箱基线第 7 条"一次性使用"（[教程 12-Agent安全深度/04-沙箱与隔离机制 §5.2]）天然偏向后者；托管路线靠快照归属隔离（快照只在你自己的命名空间内恢复）来补这一层。

**Java 接入面（本节核心工程结论）**：E2B 官方 SDK 只有 Python 与 TypeScript，**没有官方 Java SDK**。Java 侧三条路：

| 接入路径 | 适用谁 | 代价与注意 |
|---------|--------|-----------|
| ① REST API 直调 | 想用托管、又不想为此引入框架 | 自己封装 HTTP 与鉴权；外部 API 迭代快，务必封一层防腐接口（把外部 API 的变化挡在自己接口后面，见下方概念骨架） |
| ② AgentScope Java 的 `E2bFilesystemSpec` 绑定 | 已用 AgentScope 框架的团队 | 框架代管沙箱生命周期，声明类名经 harness jar 实证（出处见 [教程 26-AgentScopeJava框架/11-沙箱与技能体系 §1]） |
| ③ 自建 E2B 开源 infra | 高用量团队（按量账单越过自建运维成本之后） | E2B 的基础设施开源、可自行部署——但这条路走到头就回到了"自建"档，运维成本自己扛 |

REST 直调的概念骨架（**概念代码**：外部 HTTP 服务没有本地 jar 可 javap，端点与字段均为示意——托管沙箱生态迭代快，一切以官网当日文档为准；声明式客户端的装配机制正本见 [教程 28-HttpExchange声明式客户端/01-第一个声明式客户端：手工装配跑通 §3]）：

```java
// 概念代码：E2B REST 声明式客户端骨架——端点/字段为示意，以官网当日为准
// 需在 pom.xml 添加依赖：spring-web（@HttpExchange/@PostExchange 注解与 HttpServiceProxyFactory，Spring 7.0.8 实证存在）
public interface E2bSandboxApi {

    @PostExchange("/sandboxes")                  // 创建一个沙箱实例，返回沙箱 ID
    CreateSandboxResponse create(@RequestBody CreateSandboxRequest request);

    @DeleteExchange("/sandboxes/{sandboxId}")    // 用完即焚：主动销毁，不在厂商侧留驻状态
    void kill(@PathVariable String sandboxId);
}

// 载荷用 record + Jackson 序列化产出线格式（与全体系纪律一致），不手写 JSON 字符串
record CreateSandboxRequest(String templateId, long timeoutSeconds) {}
record CreateSandboxResponse(String sandboxId) {}
```

调用形态照抄 §5 执行器的外壳：把"创建 → 投递代码 → 取结果 → 销毁"包进一个 `@Tool` 方法，超时强杀/输出截断/异常回灌三件套原样保留——**托管只换掉"执行"那一跳，工具边界的治理一条都不变**。

计费按量走（随沙箱存活时长与规格），§4.1 的超时分档在这里多了经济含义：早杀空转沙箱就是省钱，`kill` 的用完即焚同时是安全纪律与成本纪律。

一个常见误区：把托管沙箱当"更安全的 Docker"就以为参数纪律可以豁免——它卖的是 microVM 档隔离 + 零运维，不是替代 §5.2 的安全速查表：断网/限额/只读这些闸门在托管侧由**模板**（template：创建沙箱时选定的预置环境）声明，逐项核对模板配置仍然是你的责任。

**自建 vs 托管决策表**（四个输入逐行对表；给的是"偏向哪边"的判据，不是标准答案）：

| 决策输入 | 偏向托管 | 偏向自建 |
|---------|---------|---------|
| 数据出境 | 代码与数据可出境，数据驻留（数据必须落在指定地域的合规要求）无硬约束 | 有数据驻留/出境评估硬约束——执行环境必须落在自己控制的网络边界内 |
| 客单价 | 低客单价产品：没有人力预算养沙箱 Infra，按量起步最轻 | 高客单价企业产品：一次隔离事故的代价就覆盖一套自建投入 |
| 用量门槛 | 用量小或波动大：按量计费，零闲置成本 | 用量大且平稳：按量账单随用量线性上涨，越过阈值后自建摊薄更省 |
| 合规 | 接受以厂商的合规资质与审计报告为背书 | 审计流水必须自持、行业监管要求私有化部署 |

最后与 §6.2 衔接：托管沙箱就是 §6.2"执行环境独立成服务"的**厂商代运营版**——MCP 化是把执行器独立成自己的服务，托管是把这整个服务外包给厂商；两条路解决同一个问题（沙箱能力平台化），按上表选边即可。实践中三条路常见组合是**按用量阶段演进**：小团队从 ① REST 直调起步验证价值 → 用量与合规要求上来后切 ②（框架代管）或 ③（自建 infra）——三条路不是互斥选型，而是同一个能力的三个用量阶段。


## 4. 基础实现：JShell 执行器（本机可跑）

### 4.1 执行器本体

先立三问。**它是干什么的**：把 LLM 生成的 Java 片段交给 JShell 求值，把每个语句的结果/异常收集成一段文本回灌。**为什么此刻需要它**：CodeAct 必须有"执行环境"这个底座，JShell 让你在零依赖下先跑通整个循环，建立直觉。**为什么这么写**：三个坑必须当场堵住——超时（死循环代码会挂住工具线程）、输出截断（`print` 万行数据会撑爆上下文）、异常回灌（异常文本是模型自修复的输入，不能当工具失败丢掉）。

```java
// demo/agent/tools/JShellCodeExecutor.java
// 模式讲解代码：教程篇可直接抄入任意工程（JDK 21 自带 jdk.jshell 模块，零依赖）
package demo.agent.tools;

import jdk.jshell.JShell;
import jdk.jshell.Snippet;
import jdk.jshell.SnippetEvent;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * CodeAct 基础执行器：JShell 求值 LLM 生成的 Java 片段。
 * 教学基线——隔离强度弱（见 §4.4），生产用 §5 的 Docker 执行器替换。
 */
public class JShellCodeExecutor {

    // 输出截断上限：工具结果超长会直接灌爆 LLM 上下文，必须在工具边界裁剪。
    // 8KB 约两千 token，够模型看清结果结构又不至于失控
    private static final int MAX_OUTPUT_CHARS = 8 * 1024;

    // 死循环防护：LLM 生成的代码可能 while(true)，必须由工具侧强制超时
    private static final long TIMEOUT_SECONDS = 30;

    private final ExecutorService sandboxPool = Executors.newCachedThreadPool();

    @Tool(description = """
            在 JShell 环境中执行一段 Java 代码并返回每个语句的求值结果。
            适合数据加工、组合计算、多工具编排。代码是标准 Java 片段，可声明变量、
            写循环与分支、调用方法。System.out 输出与语句返回值都会回传。
            """)
    public String executeJava(
            @ToolParam(description = "要执行的 Java 代码片段，多行用分号或换行分隔") String code) {

        // JShell.create() 会拉起一个独立的远程 agent 子进程 JVM 来执行代码——
        // 不在本进程内 eval，这也是它比"反射执行"安全一丁点的原因（但不是沙箱，见 §4.4）
        try (JShell js = JShell.create()) {
            // 求值放到独立线程跑 + Future 超时强杀：
            // JShell.eval 没有内建超时，死循环代码会永远挂住调用线程
            Future<String> task = sandboxPool.submit((Callable<String>) () -> {
                List<SnippetEvent> events = js.eval(code);
                StringBuilder out = new StringBuilder();
                for (SnippetEvent ev : events) {
                    // REJECTED = 编译都没过（语法错/类型错）：把源码原样回给模型，
                    // 它能定位到是哪一句错了、下一轮改哪一句
                    if (ev.status() == Snippet.Status.REJECTED) {
                        out.append("✗ 编译拒绝: ")
                                .append(ev.snippet().source()).append('\n');
                    } else {
                        String value = ev.value();
                        // value() 非空 = 表达式有求值结果；语句（如赋值/for）为 null
                        if (value != null && !value.isEmpty()) {
                            out.append("=> ").append(value).append('\n');
                        }
                    }
                    // 异常回灌而不是抛出：模型拿到 "java.lang.ArithmeticException: / by zero"
                    // 这段文本，下一轮就能自己修——这是 CodeAct 自修复循环的燃料。
                    // 在 Spring AI 的工具循环里，抛异常会中断整轮，回文本则循环继续
                    if (ev.exception() != null) {
                        out.append("✗ 执行异常: ").append(ev.exception()).append('\n');
                    }
                }
                return out.toString();
            });

            String result = task.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            return truncate(result);
        } catch (java.util.concurrent.TimeoutException e) {
            return "执行超时（>" + TIMEOUT_SECONDS + "s），已终止。请检查是否有死循环或超大数据量。";
        } catch (Exception e) {
            // 执行器自身的故障（JShell 起不来等）同样回文本，让模型决定降级路径
            return "执行器故障: " + e.getMessage();
        }
    }

    private String truncate(String s) {
        if (s.length() <= MAX_OUTPUT_CHARS) {
            return s;
        }
        // 头尾各留一半：很多任务要"开头几行"（看数据形状）也要"末尾几行"（看聚合结果）
        int half = MAX_OUTPUT_CHARS / 2;
        return s.substring(0, half)
                + "\n...[输出已截断，共 " + s.length() + " 字符]...\n"
                + s.substring(s.length() - half);
    }
}
```

`TIMEOUT_SECONDS = 30` 是教学基线的折中值——真实系统按任务类型分档配置，而不是一个全局常量：

| 任务形态 | 时长量级 | 超时档位 |
|---------|---------|---------|
| 简单表达式/数据过滤 | 秒级 | 10s 足够——还超时的基本是死循环，早杀早省 |
| 数据分析/文件批处理 | 分钟级 | 60-300s——代码真在干活，杀早了是误伤 |

两个方向的失败症状：**档位过短** = 长任务被误杀，且修复循环也救不回——每次重试都死在同一半途，模型永远拿不到完整结果；**档位过长** = 挂死任务占住工具线程不放，拖垮执行器整体并发。拿不准时的取值法：统计正常完成耗时的 P99，超时阈值在其上再留一档余量。

### 4.2 注册与接入

```java
// demo/agent/config/CodeActConfig.java
package demo.agent.config;

import demo.agent.tools.JShellCodeExecutor;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class CodeActConfig {

    @Bean
    public JShellCodeExecutor jShellCodeExecutor() {
        // @Tool 注解的方法经 ChatClient 的 .tools(Object...) 反射扫描注册，
        // 这与普通工具（[教程 00-Agent基础与核心/03-工具调用 §3]）完全同一通道——
        // CodeAct 在 Spring AI 里"只是多了一个工具"，不需要任何新开关
        return new JShellCodeExecutor();
    }

    @Bean
    public ChatClient codeActChatClient(ChatClient.Builder builder, JShellCodeExecutor executor) {
        return builder
                .defaultSystem("""
                        你可以编写 Java 代码片段并调用 executeJava 工具在 JShell 中执行。
                        策略：复杂的数据加工/组合计算优先写一段代码一次完成，
                        而不是分多步调用多个工具；拿到执行异常后根据异常信息修改代码重试。
                        """)
                .defaultTools(executor)
                .build();
    }
}
```

### 4.3 验证

启动应用后打真实接口（本示例假定有一个 `/agent/chat` 端点透传用户输入）：

```bash
curl -X POST localhost:8081/agent/chat \
  -H 'Content-Type: application/json' \
  -d '{"q": "计算 1 到 100 的平方和，再求这些平方中所有质数平方的和"}'
```

预期看到日志里出现**一轮代码生成 + 一次工具执行 + 直接给答案**（而不是多轮工具调用）：模型生成类似 `int sum = 0; for (int i = 1; i <= 100; i++) sum += i*i; sum` 的片段，工具回灌 `=> 338350`。问一个需要循环+分支组合的问题（质数判断），能明显观察到它选择写代码而不是拆成 N 次调用。

### 4.4 JShell 的机制真相：为什么它不是沙箱

必须讲透这个安全口径，否则基础实现会被误用到生产：

- `JShell.create()` 拉起的远程 agent 是**本机的一个独立 JVM 子进程**——代码不跑在你的应用进程里，`eval` 的崩溃不连累主服务，这是它比"当前进程内反射执行"强的地方
- 但该子进程**以相同操作系统用户身份运行，无任何权限收窄**：生成的代码可以读你的文件系统、发起任意网络请求、`Runtime.exec` 起任意进程。JShell 的设计目标是交互式学习，不是安全边界
- **判据一句话：执行"模型生成的代码"且模型可能被 Prompt 注入（见 [教程 12-Agent安全深度/00-Prompt注入分类与案例]）时，JShell 只能用于本机开发验证；生产一律走 §5 的进程级隔离**


## 5. 生产实现：Docker 沙箱执行器

### 5.1 执行器本体

**三问先行**：**它是干什么的**——把生成的代码写进宿主机临时文件，`docker run` 一次性容器执行，取回 stdout/stderr。**为什么此刻需要**——§4.4 的隔离缺口只有进程级隔离补得上，容器是 Java 工程最容易落地的强隔离形态。**为什么这么写**——下面的每个 docker 参数都是一道安全闸，逐项注释了"没有它会怎样"。

```java
// demo/agent/tools/DockerCodeExecutor.java
// 模式讲解代码：生产形态。前置条件：宿主机已装 Docker，镜像 python:3.12-slim 已拉取
package demo.agent.tools;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

public class DockerCodeExecutor {

    private static final long TIMEOUT_SECONDS = 30;
    private static final int MAX_OUTPUT_CHARS = 8 * 1024;

    @Tool(description = """
            在一次性 Docker 沙箱容器（Python 3.12）中执行 Python 代码，返回标准输出。
            适合数据分析、文件加工、组合计算。容器无网络、资源受限、执行完即销毁。
            """)
    public String executePython(
            @ToolParam(description = "要执行的 Python 代码，可多行") String code) {
        Path workFile = null;
        try {
            // 代码落临时文件再挂载执行——不用 -c 内联是因为引号转义会把代码搞坏，
            // 文件挂载还能顺带把"代码"与"参数"的边界钉死
            workFile = Files.createTempFile("codeact-", ".py");
            Files.writeString(workFile, code, StandardCharsets.UTF_8);

            ProcessBuilder pb = new ProcessBuilder(
                    "docker", "run",
                    "--rm",                                  // 执行完容器即删，不留残留状态
                    "--network", "none",                     // 断网：防止生成代码外传数据/下载恶意包/挖矿
                    "--memory", "256m",                      // 内存上限：防 OOM 拖垮宿主机
                    "--cpus", "0.5",                         // CPU 上限：防死循环吃满核
                    "--read-only",                           // 根文件系统只读：容器内改不了执行环境本身
                    "--user", "65534:65534",                 // nobody 用户：容器内无 root 权限
                    "-v", workFile + ":/sandbox/task.py:ro", // 代码以只读挂载：容器内改不了待执行代码
                    "-w", "/sandbox",
                    "python:3.12-slim",                      // 最小镜像：减少攻击面，别用 full 镜像
                    "python", "/sandbox/task.py");

            Process proc = pb.start();

            // 超时强杀 + 输出并发读取（防管道缓冲区塞满导致双向死锁）——
            // readAllToString 在 waitFor 之前读是经典死锁点，这里用单独线程读
            StringBuilder stdout = new StringBuilder();
            Thread reader = new Thread(() -> {
                try (var in = proc.getInputStream()) {
                    stdout.append(new String(in.readAllBytes(), StandardCharsets.UTF_8));
                } catch (Exception ignored) { }
            });
            reader.start();

            boolean finished = proc.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            if (!finished) {
                proc.destroyForcibly();
                reader.join(2000);
                return "执行超时（>" + TIMEOUT_SECONDS + "s），容器已强制销毁。";
            }
            reader.join(2000);

            int exit = proc.exitValue();
            // 非零退出码连同 stderr 一起回灌：Python 的 traceback 正是模型修代码的依据
            String combined = exit == 0
                    ? stdout.toString()
                    : stdout + "\n[exit=" + exit + "] " + new String(
                            proc.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
            return truncate(combined);
        } catch (Exception e) {
            return "沙箱执行故障: " + e.getMessage();
        } finally {
            // 临时文件清理：挂载文件留在宿主机 /tmp 会随任务量无限堆积
            if (workFile != null) {
                try { Files.deleteIfExists(workFile); } catch (Exception ignored) { }
            }
        }
    }

    private String truncate(String s) {
        if (s.length() <= MAX_OUTPUT_CHARS) {
            return s;
        }
        int half = MAX_OUTPUT_CHARS / 2;
        return s.substring(0, half)
                + "\n...[输出已截断，共 " + s.length() + " 字符]...\n"
                + s.substring(s.length() - half);
    }
}
```

这里的 `TIMEOUT_SECONDS = 30` 同样是基线折中：Docker 路线承接的典型任务（pandas 数据分析、文件批处理）常是分钟级，30s 会把真在干活的代码误杀——生产上按任务类型配置化（简单脚本 10s / 数据批处理 60-300s，分档判据与两类失败症状见 §4.1）。另注意超时与资源限额的分工：超时只管"最多等多久"，"最多能吃多少"由 `--memory`/`--cpus` 兜底——拉长超时时两者不能互相替代。

### 5.2 安全配置速查（漏一项就是事故）

| 配置 | 挡住什么 | 漏配后果 |
|------|---------|---------|
| `--network none` | 数据外传、下载恶意包、内网扫描 | 被注入的 Prompt 诱导代码把数据库内容 POST 出去 |
| `--memory 256m` | 内存炸弹 | 一个 `range(10**9)` 把宿主机 OOM |
| `--cpus 0.5` | 死循环吃满核 | 单任务拖垮宿主机全部服务 |
| `--read-only` + `--user nobody` | 容器篡改/提权 | 代码改镜像层、尝试逃逸的落脚点 |
| 代码只读挂载 + 临时文件清理 | 代码被容器内二次篡改、宿主堆积 | 临时目录随任务量涨满磁盘 |
| `waitFor` 超时 + `destroyForcibly` | 挂死 | 工具线程被永久占住 |
| 输出截断 | 上下文爆炸 | `print` 一百万行直接打爆 token 预算 |

再加两条**表格外**的纪律：镜像要固定 digest（`python:3.12-slim@sha256:...`，防标签漂移引入变更）；Docker socket 千万不要挂进容器（`-v /var/run/docker.sock` 等于把宿主机 root 交出去）。

### 5.3 验证

```bash
# 先验证沙箱本身：手动起一个断网容器，确认网络确实不通
docker run --rm --network none python:3.12-slim \
  python -c "import urllib.request; urllib.request.urlopen('https://example.com')"
# 预期输出：URLError（Name or service not known）——断网生效
```

然后走 Agent 接口（同 §4.3 的端点），问"读取这张 CSV 的结构并统计每列缺失值"这类需要 pandas 的任务，预期日志里出现模型生成 Python 代码 → 一次容器执行 → 结果回灌的完整循环。


## 6. 工程化深水区

### 6.1 错误回灌修复循环：CodeAct 的自愈能力从哪来

CodeAct 的实际成功率远高于单次生成，靠的是**修复循环**：执行异常以文本形式回到模型 → 模型分析 traceback → 修正代码重试。这个循环在 Spring AI 里**零额外代码**——工具循环（[教程 05-SpringAI核心机制/07-工具调用进阶与ToolCallingManager §4]）天然承载：工具"返回异常文本"是正常返回值，循环继续；工具"抛异常"才中断。§4.1 里"异常回灌而不是抛出"的注释就是这个道理。工程判据：**凡是想让模型自修复的失败，一律转成文本回灌；只有环境级故障（沙箱起不来）才抛异常走全局降级**。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
sequenceDiagram
    participant U as 用户
    participant CC as ChatClient<br/>（工具循环）
    participant LLM as LLM
    participant EX as executeCode 工具
    participant SB as 沙箱（Docker）

    U->>CC: 任务请求
    CC->>LLM: prompt + 工具清单
    LLM-->>CC: 工具调用 executeJava(code v1)
    CC->>EX: code v1
    EX->>SB: 容器执行
    SB-->>EX: Traceback: KeyError 'user_id'
    EX-->>CC: 异常文本（正常返回值，循环继续）
    CC->>LLM: Observation = 异常文本
    LLM-->>CC: 工具调用 executeJava(code v2 修正版)
    CC->>EX: code v2
    EX->>SB: 容器执行
    SB-->>EX: 输出结果
    EX-->>CC: 结果文本
    CC->>LLM: Observation = 结果
    LLM-->>U: 最终回答
```

### 6.2 与 MCP 的组合：执行环境独立成服务

执行器逻辑长在应用进程里，多 Agent 复用时要重复接一遍。把 §5 的执行器包成 **MCP server**（`@McpTool` 暴露 `execute-python`，机制见 [教程 05-SpringAI核心机制/11-MCP服务端开发与治理]），任何 Agent 平台/框架都能挂同一个沙箱服务——这也是企业里"沙箱能力平台化"的形态：独立部署、独立限额、独立审计，Agent 服务只是它的客户端。

### 6.3 可观测：给执行留证据

CodeAct 的问题排查比普通工具多一维：出了错你要知道"模型当时生成的是什么代码、执行了多久、输出是什么"。三个抓手：① Spring AI 的工具 Observation 自动记录工具名与耗时（`spring.ai.tools.observations.include-content=true` 开启内容记录，见 [教程 05-SpringAI核心机制/07-工具调用进阶与ToolCallingManager]）；② 执行器内部把 code + exit code + 截断后输出打成结构化日志行，供审计检索；③ 高合规场景把每次执行的代码哈希与镜像 digest 落审计表（机制同 [教程 11-企业级架构主干/06-历史记录持久化与合规]）。

### 6.4 GraalJS 路线（低延迟场景，需引依赖）

毫秒级启动需求（高频小任务）下，JVM 内嵌 GraalJS 是 Docker 之外的路线。**本地仓库无该 jar，以下为概念代码——引入依赖后必须先 javap 实证再落文档**，需在 pom.xml 添加：

```xml
<dependency>
    <groupId>org.graalvm.polyglot</groupId>
    <artifactId>polyglot</artifactId>
    <version>24.2.2</version>
</dependency>
<dependency>
    <groupId>org.graalvm.polyglot</groupId>
    <artifactId>js-community</artifactId>
    <type>pom</type>
    <version>24.2.2</version>
</dependency>
```

```java
// 概念代码（未实证）：GraalJS 沙箱要点——Context.Builder 上收权限
// try (Context ctx = Context.newBuilder("js")
//         .allowHostAccess(HostAccess.NONE)      // 禁 Java 互操作：JS 够不到宿主对象
//         .allowIO(IOAccess.NONE)                // 禁文件 IO
//         .allowCreateProcess(false)             // 禁起进程
//         .resourceLimits(ResourceLimits.newBuilder()
//                 .statementLimit(1_000_000, null).build())  // 语句数限额防死循环
//         .build()) {
//     Value result = ctx.eval("js", code);
//     return result.toString();
// }
```

隔离原理：GraalJS 的安全模型靠 Context 权限白名单（默认全关，按需开），配合语句数/内存限额构成"解释器级沙箱"——比 JShell 强得多，但仍弱于进程级隔离（解释器自身漏洞即逃逸点），判据同 §3。


## 7. 常见误区

1. **把 JShell 当沙箱**——§4.4 讲透了的头号误区。判据：只要执行"不可信代码"（模型生成的代码可能被 Prompt 注入污染），就必须进程级隔离
2. **无超时**——JShell/Docker 都没有"执行多久必须停"的默认，死循环代码会永久占住工具线程；`waitFor` + 强杀是标配
3. **无输出截断**——LLM 生成 `print(entire_dataframe)` 是常态不是意外；工具边界截断是 CodeAct 可用的前提
4. **异常当工具失败抛出**——打断修复循环，成功率骤降；异常是回灌的燃料
5. **代码文件不清理**——每个任务一个临时文件，几天后 /tmp 打满，故障表象还是"沙箱突然全挂"
6. **在执行环境里预装过多依赖**——镜像里有什么，模型就会用什么；全量镜像 = 攻击面 + 不可复现。镜像最小化 + 依赖进需求清单按任务声明


## 8. 适用场景与不适用场景

**适用场景**：需要多工具组合/循环/分支的数据加工任务（报表、ETL、批处理）；万行级以上数据或大文件加工（中间结果必须留在沙箱内存）；数学/统计计算密集任务；用一段代码替代十几个细粒度工具以收敛工具清单；本地开发与原型的快速验证（JShell 路线）。

**不适用场景**：单工具简单调用（延迟成本不值）；高危离散操作（删库、转账、发消息——需要逐步审批与 HITL，见 [教程 11-企业级架构主干/09-Human-in-the-Loop与审批流]）；强低延迟链路（CodeAct 的生成+执行+修复循环延迟高于单次调用）；无法提供进程隔离的受限运行时（此时退回纯工具调用，或把执行外包给独立沙箱服务）；执行"从不可信来源拼出的代码"且无沙箱——这直接是远程代码执行漏洞。


## 9. 总结

1. **CodeAct = 行动表达升维**：代码是"被真实执行的行动"，工具仍是能力底座，CodeAct 改变的是组合方式
2. **选型看任务特征**：组合/循环/大数据 → CodeAct；单工具/低延迟/高危 → Function Calling；生产主流是混合形态（`executeJava`/`executePython` 这样的代码执行工具作为工具箱一员）
3. **执行环境按不可信程度选**：JShell 零依赖跑通直觉（本机开发）；Docker 限额断网是生产基线；多租户平台化走独立执行服务/MCP 化
4. **三件套堵住工程漏洞**：超时强杀、输出截断、异常文本回灌——分别防挂死、防上下文爆炸、保住自修复循环
5. **安全红线**：不可信代码必须进程级隔离；镜像固定 digest；永不挂 Docker socket

### 合上书自测

1. Function Calling 与 CodeAct 在"100 条订单筛选聚合"任务上的 token 花费差异来自哪个环节？数据量到什么量级时 CodeAct 从"更优"变成"唯一可行"？
2. `JShell.create()` 执行代码的进程形态是什么？它比进程内反射执行强在哪、又为什么不是安全边界？
3. §5 执行器的七个安全参数各挡住什么？哪两个漏配的后果是"宿主机层面的灾难"而不是"任务失败"？
4. 为什么工具执行抛异常和返回异常文本，在修复循环里有本质区别？Spring AI 的工具循环对这两者分别怎么处理？
5. 什么信号提示你该把执行器从应用进程内迁出、独立成 MCP server？

下一篇进入 [教程 22-前沿专题/02-多模态Agent开发]——把输入输出从文本扩展到图像、音频与视频的工程形态。
