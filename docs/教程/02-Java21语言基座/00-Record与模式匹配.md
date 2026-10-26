# Record、Pattern Matching 与 Switch 表达式在 Agent 领域模型中的应用

> 「本文是对 [教程 05-SpringAI核心机制/06-结构化输出 §2-§4] 的深入展开」

> **定位**：系统讲解 Java 21 的 Record、Pattern Matching（模式匹配）、Switch 表达式三大特性，以及它们在 Agent 领域模型设计、结构化输出映射、消息类型建模中的实际应用。
>
> **读者画像**：有 Java 基础，想了解新特性如何让 Agent 代码更简洁、更安全的开发者。


## 1. Record：不可变数据载体的革命

### 1.1 传统 Java 数据类的问题

在 Agent 系统中，到处都是"数据对象"——用户消息、Agent 决策、工具调用结果、LLM 响应。用传统 Java 类写：

```java
// 传统写法：一个不可变数据类要手写这么多样板（真实项目里 equals/hashCode/toString
// 全部展开约 50-70 行；这里给出关键部分，体会体量即可）
public class AgentDecision {
    private final String action;
    private final Map<String, Object> parameters;
    private final String reasoning;
    private final double confidence;

    public AgentDecision(String action, Map<String, Object> parameters,
                         String reasoning, double confidence) {
        this.action = action;
        this.parameters = parameters;
        this.reasoning = reasoning;
        this.confidence = confidence;
    }

    public String getAction() { return action; }
    public Map<String, Object> getParameters() { return parameters; }
    public String getReasoning() { return reasoning; }
    public double getConfidence() { return confidence; }

    // equals：逐字段比较（真实类约 25 行），新增字段还要记得同步进来
    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof AgentDecision)) return false;
        AgentDecision that = (AgentDecision) o;
        return Double.compare(that.confidence, confidence) == 0
            && Objects.equals(action, that.action)
            && Objects.equals(parameters, that.parameters)
            && Objects.equals(reasoning, that.reasoning);
    }

    // hashCode：与 equals 的字段必须一一对应，漏一个就是 bug（约 8 行）
    @Override
    public int hashCode() {
        return Objects.hash(action, parameters, reasoning, confidence);
    }

    // toString：手拼字段（约 8 行）
    @Override
    public String toString() {
        return "AgentDecision{action='" + action + "', parameters=" + parameters
            + ", reasoning='" + reasoning + "', confidence=" + confidence + "}";
    }
}
```

### 1.2 Record 的简洁写法

```java
// Record 写法：1 行
public record AgentDecision(
    String action,
    Map<String, Object> parameters,
    String reasoning,
    double confidence
) {}
```

一行代码，编译器自动生成：构造方法、访问器（`action()` 而非 `getAction()`）、`equals()`、`hashCode()`、`toString()`。

这张表回答：编译器到底替你生成了哪些成员、各自长什么样——写 Record 时这些不许手写、也别重复造（JDK 21 `javap` 实证）。

| 编译器生成的成员 | 形态 | 约束与说明 |
|------------------|------|-----------|
| 全参构造器 | `public AgentDecision(...)` | 参数顺序 = 组件声明顺序；紧凑构造器的验证逻辑就写进它体内 |
| 访问器 | `action()`、`parameters()` … | 命名 = 组件名（**不是** `getAction()`），返回类型 = 组件类型 |
| `equals()` / `hashCode()` | 基于全部组件值 | 任一组件不同即不等 |
| `toString()` | 含类名与全部组件 | 自动拼接所有组件——敏感字段（密钥/令牌）会原样输出 |

类型系统的锚点：所有 Record 隐式继承 `java.lang.Record`（`javap` 实证：`public abstract class java.lang.Record`，仅含抽象的 `equals`/`hashCode`/`toString` 与 `protected` 构造器）——这正是 Record 不能再 `extends` 任何类的原因（Java 单继承）。

### 1.3 Record 在 Agent 结构化输出中的实战

Spring AI 的结构化输出（Structured Output）天然契合 Record。LLM 返回 JSON，Spring AI 直接反序列化为 Record：

```java
// 定义结构化输出的 Record
public record SentimentAnalysis(
    String sentiment,       // POSITIVE / NEGATIVE / NEUTRAL
    double confidence,      // 0.0 - 1.0
    List<String> keywords,  // 关键词列表
    String summary          // 摘要
) {}

// ChatClient 直接映射
@GetMapping("/analyze")
public SentimentAnalysis analyze(@RequestParam String text) {
    return chatClient.prompt()
        .system("分析用户输入文本的情感倾向，以JSON格式返回。")
        .user(text)
        .call()
        .entity(SentimentAnalysis.class);  // 直接得到 Record
}
```

```mermaid
sequenceDiagram
    autonumber
    participant Dev as 你的代码
    participant AI as Spring AI
    participant LLM as LLM

    Dev->>AI: .entity(SentimentAnalysis.class)
    AI->>AI: 按 Record 生成 JSON Schema，随请求发送
    AI->>LLM: 请求（带 Schema 约束）
    LLM-->>AI: 按 Schema 返回 JSON
    AI->>AI: Jackson 反序列化为 Record 实例
    AI-->>Dev: SentimentAnalysis（类型安全对象）
```

读图要点：Record 在链路两端各出场一次——第 2 步它是 Schema 的"图纸"（组件名与类型决定 JSON 结构），第 5 步它是反序列化的"模具"（组件就是字段）。全程没有手写解析代码，也没有 `Map` 中转的类型丢失。

### 1.4 紧凑构造器：参数验证

Agent 系统对数据正确性要求很高。Record 的紧凑构造器（Compact Constructor）可以加入验证逻辑：

```java
public record AgentDecision(
    String action,
    Map<String, Object> parameters,
    String reasoning,
    double confidence
) {
    // 紧凑构造器：验证逻辑
    public AgentDecision {
        Objects.requireNonNull(action, "action 不能为空");
        Objects.requireNonNull(reasoning, "reasoning 不能为空");
        if (confidence < 0.0 || confidence > 1.0) {
            throw new IllegalArgumentException(
                "confidence 必须在 0.0-1.0 之间，实际: " + confidence
            );
        }
        // 防御性拷贝
        parameters = parameters == null
            ? Map.of()
            : Map.copyOf(parameters); // 不可变拷贝
    }
}
```

**新手第一坑①：在紧凑构造器里给参数赋值，不是"改局部变量"，而是在决定组件的最终值。**

直觉预期是：紧凑构造器没有 `this.text = text` 这一行，那我给参数 `text` 赋值只是改了个普通参数变量，字段里存的应该还是调用方传的原值——普通构造器里确实如此（那里不写 `this.x = ...` 字段根本不会被赋值）。紧凑构造器把这条规则整个翻了过来：**方法体结束时，编译器自动把参数变量的取值写进组件**。用一条 Prompt 清洗的例子实测（JDK 21）：

```java
public record UserInput(String text) {
    public UserInput {
        text = text.strip();   // 这行赋值 = 组件 text 的最终取值，不是"临时改改"
    }
}
```

先猜再跑：`new UserInput("  帮我查天气  ").text()` 返回的是带空格的原串，还是剥掉空格的 `"帮我查天气"`？

```text
[帮我查天气]     （new UserInput("  帮我查天气  ").text() 的实际输出）
```

看到剥掉空格的值 = 赋值语义成立。反过来，在紧凑构造器里写普通构造器那套 `this.text = text`，直接编译报错（实测）——组件是 final 字段，只能由编译器在方法体末尾统一赋值，你抢写不了：

```text
错误: 无法为 final 变量 text 分配值
```

给初学者的口诀：**紧凑构造器里没有 `this.`——你赋的值就是组件的值，赋几次以最后一次为准**（实测：连续 `x = x + 1; x = x * 10` 后，`new Twice(4).x()` 得 `50`）。回头看上面那段防御性拷贝也就彻底通了：`parameters = Map.copyOf(parameters)` 赋值之后，组件里存的就是不可变拷贝，外部拿到原 Map 再怎么改也影响不到这个 record。

### 1.5 Record 的关键限制

| 特性 | 支持？ | 说明 |
|------|--------|------|
| 继承其他类 | 不支持 | Record 隐式 final，不能 extends |
| 被其他类继承 | 不支持 | Record 隐式 final |
| 实现接口 | 支持 | `record Point(...) implements Comparable<Point>` |
| 可变字段 | 不支持 | 所有字段隐式 final |
| 添加额外字段 | 不支持（实例字段） | 只能有组件声明的字段 |
| 添加静态字段/方法 | 支持 | 可以添加 static 成员 |
| 添加实例方法 | 支持 | 可以添加自定义方法 |

### 1.6 新手第一坑②：组件是数组时，equals 只认"同一个数组"

§1.2 那张表说 equals「基于全部组件值」——这句话对绝大多数组件成立，唯独**数组组件**要打个大折扣。record 生成的 equals 对引用类型组件用的是 `Objects.equals()`，而数组在这个方法里走的是**引用比较**（相当于 `==`），不是逐元素比较——数组自己的 equals 继承自 `Object`，天生只认"是不是同一个对象"，record 的生成代码不会替你换成 `Arrays.equals`。

实测一眼看穿（JDK 21）：

```java
record Tags(String[] arr, List<String> list) {}   // 数组组件 + List 组件，故意对照

String[] a = {"a", "b"};
String[] b = {"a", "b"};    // 内容与 a 完全一样，但它是另一个数组对象
new Tags(a, List.of("a", "b")).equals(new Tags(b, List.of("a", "b")));
```

先猜再跑：数组内容一样、List 内容也一样，这个 equals 返回 true 还是 false？

```text
Arrays.equals(a, b) -> true    （Arrays 工具类：逐元素比较）
record.equals(...)  -> false   （record 对数组组件：引用比较，两个不同对象即不等）
List 组件的比较      -> true    （List.equals：逐元素比较）
```

同样"内容一样"，List 相等、数组不相等。**实践建议**：record 组件一律用 `List<T>` 别用 `T[]`——尤其结构化输出模型（LLM 返回的 JSON 数组经 Jackson 反序列化本来就是 List，天然逐元素比较；结构化输出正本见 [教程 05-SpringAI核心机制/06-结构化输出 §2]）。实在绕不开数组（如二进制指纹字段），就得自己重写 equals/hashCode 改用 `Arrays.equals`/`Arrays.hashCode`，并在注释里写明为什么重写。

### 1.7 规范构造器：四条编译期硬规则

§1.4 讲了紧凑构造器的赋值语义，这里补齐"自己写构造器"时的四条规则（JDK 21 逐条编译实测）：

| 写法 | 结果 | 实测报错（原文） |
|------|------|-----------------|
| 显式规范构造器漏赋值某个组件 | 编译错 | `可能尚未初始化变量 y` |
| 非规范构造器不委托 `this(...)` | 编译错 | `构造器不是规范的，因此它的第一个语句必须调用类 R2 的另一个构造器` |
| 紧凑构造器与显式规范构造器并存 | 编译错 | `已在记录 R3 中定义了构造器 R3(int)` |
| 规范构造器访问权限比 record 更窄 | 编译错 | `记录 R4 中的规范构造器无效（正在尝试分配更强的访问权限；以前为 package）` |

正确姿势：要么只写紧凑构造器（验证/清洗），要么写显式规范构造器（必须给**每个**组件赋值）；非规范构造器（如 `V(int x)`）必须用 `this(x, "default")` 委托到规范构造器。record 仍然可以有 static 字段/方法、实例方法、嵌套类型——只是不能有额外的**实例字段**（§1.5）。


## 2. Pattern Matching：类型安全的解构

### 2.1 instanceof 模式匹配

Agent 系统中经常需要处理不同类型的消息。传统写法：

```java
// 传统写法：instanceof 判断 + 手动强制转型，类型写两遍
public String handleMessage(Object message) {
    if (message instanceof UserMessage) {
        UserMessage um = (UserMessage) message;      // 显式转型：判完类型还要转一次
        return "用户: " + um.getText();
    } else if (message instanceof SystemMessage) {
        SystemMessage sm = (SystemMessage) message;  // 每个分支都是两行套路
        return "系统: " + sm.getText();
    } else if (message instanceof AssistantMessage) {
        AssistantMessage am = (AssistantMessage) message;
        return "AI: " + am.getText();
    }
    return "未知消息";
}
```

Java 21 的模式匹配写法（类型判断 + 变量绑定一步到位）：

```java
// 模式匹配：instanceof 的同时直接绑定变量，转型那行消失
public String handleMessage(Object message) {
    if (message instanceof UserMessage um) {
        return "用户: " + um.getText();
    } else if (message instanceof SystemMessage sm) {
        return "系统: " + sm.getText();
    } else if (message instanceof AssistantMessage am) {
        return "AI: " + am.getText();
    }
    return "未知消息";
}
```

### 2.2 Record 解构模式

Java 21 引入了 Record 解构模式，可以直接"拆开"Record：

```java
// 假设有如下 Record
public record AgentDecision(String action, Map<String, Object> params, double confidence) {}

// Record 解构模式（Java 21 正式特性，JEP 440，无需 --enable-preview）
public String describe(Object obj) {
    return switch (obj) {
        case AgentDecision(String action, Map<String, Object> params, double conf)
            when conf > 0.8 -> "高置信决策: " + action;
        case AgentDecision(String action, Map<String, Object> params, double conf)
            when conf > 0.5 -> "中置信决策: " + action;
        case AgentDecision(String action, Map<String, Object> params, double conf)
            -> "低置信决策: " + action + "（需人工审核）";
        default -> "非决策对象";
    };
}
```

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    I["case AgentDecision(a, p, c)<br/>类型匹配成功"] --> B["自动解构绑定<br/>action=a, params=p, conf=c"]
    B --> G{"guard：when conf > 0.8？"}
    G -->|"是"| R1["执行本分支"]
    G -->|"否"| NEXT["落到下一个 case<br/>重新解构、重新判断"]
```

读图要点：解构发生在 guard 判断**之前**——所以每个 `when` 里都能直接用绑定变量；guard 不满足时不是报错，而是带着解构结果落到下一个 case 重走一遍。§2.2 代码里三条 `when` 分支就是按置信度从高到低依次"接球"。

### 2.3 嵌套解构：一层 case 拆到底

Record 模式可以嵌套：外层 record 的组件如果是 record，就在同一个模式里继续拆。Agent 消息模型经常是"会话 → 轮次 → 工具调用"这种三层结构，嵌套模式能一次拆到叶子：

```java
record Point(int x, int y) {}
record Line(Point start, Point end) {}
record Session(String id, Line line) {}

static String describe(Object o) {
    return switch (o) {
        case Session(String id, Line(Point(int x1, int y1), Point(int x2, int y2)))
            when x1 == x2 && y1 == y2 -> id + ": 零长度线段";
        case Session(String id, Line(Point(int x1, int y1), Point(int x2, int y2))) ->
            id + ": (" + x1 + "," + y1 + ") -> (" + x2 + "," + y2 + ")";
        default -> "不是 Session";
    };
}
```

实测输出（JDK 21）：

```text
s1: (1,2) -> (3,4)
s2: 零长度线段
not Session
instanceof 嵌套解构: id=s3, 起点=0,0, 终点=Point[x=1, y=1]
```

三条规则：① 嵌套模式里的变量（`x1/y1/x2/y2`）作用域只到 guard 和该分支体；② `var` 可以让编译器推断组件类型（`Point(var x, var y)`），但可读性优先时写显式类型；③ record 模式匹配 **null 不匹配**——selector 为 null 时 switch 直接 NPE，要处理就写 `case null`（详见 [教程 02-Java21语言基座/01-SealedClasses §2.4]）。


## 3. Switch 表达式：更强大的分支控制

### 3.1 传统 switch 的问题

传统 switch 的头号事故是**漏写 break**——分支会贯穿（fall-through）到下一个 case，一次请求悄悄干了几件事：

```mermaid
sequenceDiagram
    autonumber
    participant In as 输入 "SEARCH"
    participant SW as 传统 switch
    participant Biz as 业务方法

    In->>SW: 命中 case "SEARCH"
    SW->>Biz: executeSearch()
    Note over SW: 忘写 break → 贯穿到下一个 case
    SW->>Biz: executeCalc()（不该执行的也执行了！）
    SW->>Biz: generateReply()（一路贯穿到 default）
    Note over Biz: 三件事全干了，编译器一声不吭
```

贯穿不报错、不抛异常，只有业务上的"诡异行为"（查一次数据库附带发了一封邮件）。箭头语法（§3.2）从语言层面消灭这个问题——每个 `->` 分支自带终止，贯穿在语法上不存在。

```java
// 传统 switch：容易忘 break，无法返回值
public String handleAction(String action) {
    String result;
    switch (action) {
        case "SEARCH":
            result = executeSearch();
            break;  // 忘记 break 就会 fall-through！
        case "CALCULATE":
            result = executeCalc();
            break;
        case "REPLY":
            result = generateReply();
            break;
        default:
            result = "未知操作";
            break;
    }
    return result;
}
```

### 3.2 Switch 表达式（Java 14+ 稳定）

```java
// Switch 表达式：箭头语法，无 fall-through，可直接返回值
public String handleAction(String action) {
    return switch (action) {
        case "SEARCH" -> executeSearch();
        case "CALCULATE" -> executeCalc();
        case "REPLY" -> generateReply();
        default -> "未知操作";
    };
}
```

### 3.3 Pattern Switch：Agent 消息路由的终极武器

Java 21 的 switch 支持类型模式（Type Pattern），这是 Agent 消息路由的最佳工具：

```java
public Mono<String> routeMessage(Message message) {   // Message 是 Spring AI 全部消息类型的公共接口
    return switch (message) {
        // 类型 + 条件守卫
        case UserMessage um when um.getText().startsWith("/") -> {
            // 命令消息
            yield handleCommand(um.getText());
        }
        case UserMessage um -> {
            // 普通用户消息（blocking 调用移到 boundedElastic，避免占住 EventLoop）
            yield Mono.fromCallable(() -> chatClient.prompt()
                    .user(um.getText())
                    .call()
                    .content())
                .subscribeOn(Schedulers.boundedElastic());
        }
        case SystemMessage sm -> {
            // 系统消息不转发给 LLM
            yield Mono.just("[系统消息已忽略]");
        }
        case AssistantMessage am -> {
            // AI 之前的回复
            yield Mono.just("[历史回复: " + am.getText() + "]");
        }
        case ToolResponseMessage trm -> {
            // 工具响应消息
            yield handleToolResponse(trm);
        }
        default -> Mono.just("[未处理的消息类型]");
    };
}
```

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    subgraph 消息路由["Agent 消息路由 Pattern Switch"]
        IN["Message（Spring AI 消息接口）"]
        IN --> C1{"instanceof UserMessage<br/>且以 / 开头？"}
        C1 -->|"是"| CMD["处理命令"]
        IN --> C2{"instanceof UserMessage？"}
        C2 -->|"是"| LLM["转发给 LLM"]
        IN --> C3{"instanceof SystemMessage？"}
        C3 -->|"是"| IGNORE["忽略"]
        IN --> C4{"instanceof AssistantMessage？"}
        C4 -->|"是"| HISTORY["存入历史"]
        IN --> C5{"instanceof ToolResponseMessage？"}
        C5 -->|"是"| TOOL["处理工具响应"]
    end

    style 消息路由 fill:#e8f5e9
```

读图要点：从上到下依次判断，第一个命中的分支执行——与 §3.3 代码里 case 的书写顺序严格一致（`when um.getText().startsWith("/")` 排在普通 UserMessage 之前，命令消息才不会被普通分支截胡）。

### 3.4 穷举性检查（Exhaustiveness）

当 switch 的目标类型是密封类或 sealed interface 时，编译器会做穷举性检查——如果你遗漏了某个分支，编译器报错。这为 Agent 系统提供了**编译时安全保障**。

```java
// 假设 AgentState 是密封接口（见下一篇 Sealed Classes）
public String describeState(AgentState state) {
    return switch (state) {
        case Idle idle -> "Agent 空闲中";
        case Thinking thinking -> "Agent 正在推理";
        case ToolExecuting executing -> "Agent 正在执行工具";
        case WaitingApproval waiting -> "Agent 等待人工审批";
        case Completed completed -> "Agent 已完成";
        case Failed failed -> "Agent 执行失败";
        // 如果遗漏了任何一个子类，编译器报错！
    };
}
```

### 3.5 新手第一坑③：sealed 已全覆盖时，加 default 不是"更保险"，而是关掉穷举检查

直觉预期是"加个 `default` 兜底，以后更安全"——传统 switch 的思维确实如此。但在穷举性检查的世界里规则是反的：编译器判断"穷举"的依据恰恰是**你没有写 default、却覆盖了全部子类**。写了 default，编译器就失去"漏了分支"的发言权——当下编译通过，**将来 sealed 契约新增子类型时，使用方静默编译通过、新子类型悄悄落进 default**，问题拖到运行期才暴露成"未知"分支。

两种写法在同一场景下的对照实测：sealed 契约从两个子类扩到三个（新增 `Triangle`）后重编译使用方，JDK 21：

```text
写法 A：case Circle / case Square / default
    -> 编译通过，零警告（Triangle 静默落进 default，无人提醒）

写法 B：case Circle / case Square（无 default，全覆盖）
    -> 编译报错：switch 表达式不包含所有可能的输入值
    -> 编译器把"契约变了、你没接"当场拍在脸上
```

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    subgraph 穷举守护["default 开关决定穷举检查的生死"]
        Q{"sealed 全覆盖的 switch<br/>写了 default 吗？"}
        Q -->|"没写（推荐）"| LIVE["检查活着<br/>新增子类型 → 使用方编译报错"]
        Q -->|"写了"| DEAD["检查失明<br/>新增子类型 → 静默落 default"]
    end

    style 穷举守护 fill:#fff3e0
```

那 `default` 什么时候该写？只有当 switch 的目标类型**不是** sealed/enum、类型集合开放时（比如 §3.3 那个接收 `Message` 接口的路由，任何实现类都可能进来），default 才是必要的兜底。sealed 全覆盖的场景（本节的 Agent 状态机分支）则应该像写法 B 一样省略它，把"契约演进"变成编译错误而不是线上 bug。

想深入 sealed 契约本身的语法（`permits` 子句、密封修饰符、与 Record 组合成消息协议的三位一体形态），见同夹下一篇 [教程 02-Java21语言基座/01-SealedClasses §1-§2]。


## 4. 实战：完整的 Agent 领域模型

让我们把 Record + Pattern Matching + Switch 三者结合，构建一个完整的 Agent 决策领域模型：

```java
// ==== 1. 领域模型：使用 Record 定义不可变数据 ====

// Agent 的结构化决策结果
public record AgentDecision(
    DecisionType type,
    String action,
    Map<String, Object> parameters,
    String reasoning,
    double confidence
) {
    public enum DecisionType {
        TOOL_CALL,      // 调用工具
        FINAL_ANSWER,   // 最终回答
        CLARIFICATION,  // 需要用户澄清
        ERROR           // 错误
    }

    public AgentDecision {
        Objects.requireNonNull(type);
        Objects.requireNonNull(action);
        parameters = parameters == null ? Map.of() : Map.copyOf(parameters);
        if (confidence < 0 || confidence > 1) {
            throw new IllegalArgumentException("confidence 范围错误");
        }
    }

    // 便捷工厂方法
    public static AgentDecision toolCall(String tool, Map<String, Object> params,
                                          String reason, double conf) {
        return new AgentDecision(DecisionType.TOOL_CALL, tool, params, reason, conf);
    }

    public static AgentDecision finalAnswer(String answer, String reason, double conf) {
        return new AgentDecision(DecisionType.FINAL_ANSWER, answer, Map.of(), reason, conf);
    }

    // 实例方法
    public boolean isHighConfidence() {
        return confidence >= 0.8;
    }
}

// ==== 2. 决策处理器：使用 Pattern Switch ====

public class DecisionHandler {

    public Mono<String> handle(AgentDecision decision) {
        return switch (decision.type()) {
            case TOOL_CALL -> handleToolCall(decision);
            case FINAL_ANSWER -> Mono.just(decision.action());
            case CLARIFICATION -> Mono.just("需要澄清: " + decision.action());
            case ERROR -> Mono.error(new AgentException(decision.action()));
        };
    }

    private Mono<String> handleToolCall(AgentDecision decision) {
        // 二级模式匹配：根据 action 进一步路由
        return switch (decision.action()) {
            case "search_web" -> executeWebSearch(decision.parameters());
            case "query_database" -> executeDbQuery(decision.parameters());
            case "send_email" -> executeEmail(decision.parameters());
            default -> Mono.error(new UnknownToolException(decision.action()));
        };
    }
}

// ==== 3. 与 Spring AI 结构化输出结合 ====

@RestController
@RequestMapping("/agent")
public class AgentController {

    private final ChatClient chatClient;
    private final DecisionHandler handler;

    @PostMapping("/decide")
    public Mono<String> decide(@RequestBody String userQuery) {
        // LLM 返回结构化决策
        AgentDecision decision = chatClient.prompt()
            .system("""
                你是一个 Agent 决策器。根据用户输入，决定下一步操作。
                可选动作：search_web, query_database, send_email, 或直接回答。
                """)
            .user(userQuery)
            .call()
            .entity(AgentDecision.class);

        // 使用 pattern switch 处理决策
        return handler.handle(decision);
    }
}
```


## 5. Record 与 JSON 序列化的注意事项

### 5.1 Jackson 对 Record 的支持：不需要 `-parameters`

Jackson 2.12+ 原生支持 Record，且**不依赖编译器的 `-parameters`**：它通过 `RecordComponent` 发现组件名，并复用 record 的**规范构造器**绑定参数（jackson-databind 2.21.4 源码：`JDK14Util.findCanonicalRecordConstructor(...)`、`AccessorNamingStrategy.forRecord(...)`）。`-parameters`（配合 `ParameterNamesModule`）是普通 POJO 构造器绑定的需求，不是 record 的。

JDK 21 + Jackson 2.21.4 实测（编译时**不加** `-parameters`）：

```text
record 反序列化: RecDto[userName=alice, count=7]
record 序列化:   {"userName":"alice","count":7}
别名 record 反序列化: AliasRec[userInput=hi, tokensUsed=3]
POJO 反序列化失败 -> InvalidDefinitionException   （只有全参构造器、无默认构造器）
```

所以 §5.2 的 `@JsonProperty` 别名在 record 组件上照常生效。**版本提示**：Boot 4.1 的 WebFlux 栈默认已切到 Jackson 3（`spring-boot-starter-webflux` → `spring-boot-jackson` → `tools.jackson.core:jackson-databind:3.1.4`），Mapper 类在 `tools.jackson.databind`；注解坐标仍是 `com.fasterxml.jackson.annotation`。Jackson 3.1.4 上同样跑过上述四行，行为一致。

一个容易混淆的对照：record 能直接 JSON 化，**不代表 Spring AI 的 `Message` 体系能**——后者不是 record，字段 `private final` 且没有 property-based Creator，直接持久化会在读回时失败。正确范式见 [教程 23-SpringAI2-API基准/00-Advisor与ChatMemory §2.3]。

### 5.2 Record 与 JSON 别名

```java
// 有时 JSON 字段名与 Java 命名规范不同
public record AgentResponse(
    @JsonProperty("user_input") String userInput,
    @JsonProperty("ai_response") String aiResponse,
    @JsonProperty("tokens_used") int tokensUsed
) {}
```

### 5.3 嵌套 Record

Record 可以嵌套，构建复杂的领域模型：

```java
public record ChatSession(
    String sessionId,
    User user,
    List<Turn> turns,
    Metadata metadata
) {
    public record User(String id, String name, String role) {}
    public record Turn(UserMessage user, AssistantMessage assistant, List<ToolCall> tools) {}
    public record ToolCall(String name, Map<String, Object> arguments, String result) {}
    public record Metadata(Instant createdAt, int totalTokens, double cost) {}
}
```

这种嵌套 record 组合正是 Agent 消息契约的常见形态。真实 Spring AI 项目里它还有一道更深的坑：框架自身的 `Message` 体系（`UserMessage`/`AssistantMessage` 等）字段全是 `private final` 且没有 Jackson 需要的构造器注解，**不能直接 JSON 持久化**——教程 23 的 API 基准篇给出了"逐字段转 Map 存储、读回按类型重建"的完整基准范式，见 [教程 23-SpringAI2-API基准/00-Advisor与ChatMemory §2.3]。

### 5.4 record 与 JPA：实体不能是 record

Jakarta Persistence 3.2 规范写得很直接：实体类必须是顶层类或静态内部类，**"An enum, record, or interface may not be designated as an entity"**，并且必须有 public/protected 无参构造器、类与持久化字段都不能是 final（[Jakarta Persistence 3.2 规范](https://jakarta.ee/specifications/persistence/3.2/jakarta-persistence-spec-3.2.html)）。record 三条全占：隐式 final、组件 final、没有可用的无参构造器（零组件 record 除外，但规范仍明确禁止 record 作实体）。

所以边界是：

| 用途 | 能不能用 record |
|------|----------------|
| `@Entity` 实体 | 不能——JPA 需要无参构造 + 可变字段做脏检查/代理 |
| 查询结果 DTO / 投影 | 可以——JPQL `select new`、Spring Data 投影都能用 record 接收 |
| 请求/响应 DTO | 可以——这正是 record 的主场 |

需要"实体 + 不可变视图"时，实体用普通类，对外暴露 record 视图；不要让 record 承担持久化身份（identity）与延迟加载。


## 6. 与传统 POJO 的对比

| 维度 | Record | 传统 POJO (Lombok) |
|------|--------|-------------------|
| 代码量 | 极少（1-3 行） | 中等（需 @Data 注解） |
| 不可变性 | 默认不可变 | 需要 @Value |
| 可继承性 | 不可继承/被继承 | 正常继承 |
| 序列化 | Jackson 原生支持 | Jackson 原生支持 |
| Spring AI entity() | 完美支持 | 完美支持 |
| 模式匹配解构 | 支持 | 不支持 |
| 灵活性 | 低（不可变） | 高（可变） |

**选型建议**：Agent 系统中的 DTO、VO、领域事件、结构化输出模型——优先用 Record。需要复杂继承体系或 JPA Entity 时，用传统类。

### 6.1 record 的运行时形态与相等性成本（实测）

record 不是"特殊对象"，编译后就是普通 final 类：组件变成 private final 字段，没有额外隐藏字段。用 Java Instrumentation 实测（JDK 21，默认压缩指针）：

```text
Rec(1,2)  大小 = 24 字节      （两个 int 组件）
Norm(1,2) 大小 = 24 字节      （等价的手写 final 类）
Empty()   大小 = 16 字节      （零组件，只有对象头）
Norm.x 偏移 = 12
Rec.x 偏移探测失败 -> UnsupportedOperationException: can't get field offset on a record class
```

两条结论：① 内存布局与等价手写类相同，record 不会因为"语法糖"变重；② **基于 `Unsafe.objectFieldOffset` 的框架必须特判 record**（JDK 直接拒绝），选序列化/ORM/缓存库时要确认它支持 record，而不是默认所有反射库都行。Jackson 走的是 `RecordComponent` 内省，不受这条限制（§5.1）。

相等性：生成的 `equals/hashCode/toString` 通过 `invokedynamic` 调到 `java.lang.runtime.ObjectMethods.bootstrap`（`javap -c` 可见），按组件声明顺序逐个比较，遇到第一处不同就短路；零组件 record 的 `hashCode()` 恒为 0、两个实例恒相等。数组组件的比较仍走引用语义（§1.6），这是生成代码的既定行为，不是 bug。


## 6.5 附：本体系代码常用的另外两个新语法——文本块与 formatted()

Record 之外，教程代码里还有两个 Java 15+/21 的常客，第一次见到容易卡：

**文本块（Text Block，`"""` 三引号）**——多行字符串不用再 `+` 拼接和手敲 `\n`。Spring AI 的 Prompt 示例几乎全用它：

```java
String systemPrompt = """
        你是一个旅行规划助手。
        规则：
        1. 只推荐 3 个地点
        2. 每个地点给一句理由
        """;   // 结束定界符的位置决定每行去掉多少前导空格
```

三条规则够用：① 开头 `"""` 之后必须换行，内容从下一行算起；② **缩进以结束 `"""` 的位置为基准**——结束符越靠左，保留的前导空格越少（上面例子里结束符缩进 8 格，正文相对它的多余空格被去掉）；③ 文本内的 `"` 不用转义，`"""` 才需要。

**`formatted()`**——文本块天生是静态的，变量插值用它的好搭档 `String.format` 的实例版：

```java
String userPrompt = """
        目的地：%s
        天数：%d 天
        预算：人均 %d 元
        """.formatted(destination, days, budgetPerPerson);   // %s/%d 占位符按序填充
```

教程里大量 Prompt 模板就是这个组合：文本块管多行形态，`formatted()` 管变量注入（更复杂的模板变量与渲染，见 [教程 05-SpringAI核心机制/00-ChatClient企业级全量样例 §5] 的 PromptTemplate 正本）。


## 适用场景与不适用场景
**适用场景**：写结构化输出模型、领域事件、消息路由 switch 时把样板代码降到一行并拿到穷举性编译保障；读懂教程代码里无处不在的 record 与模式匹配（全体系语法地基）。
**不适用场景**：需要可变字段或复杂继承体系的 JPA Entity（→ §1.5 限制表与 §6 对比，此时用传统类）；JSR-303 校验为主的入参 DTO（record + 紧凑构造器能做但注解校验在 setter 语义上更常规）。

## 7. 总结

Java 21 的 Record、Pattern Matching 和 Switch 表达式三者协同，为 Agent 领域模型设计带来了质变：

1. **Record** 让数据载体的定义从 50 行降到 1 行，不可变性保证线程安全，完美适配 Spring AI 结构化输出
2. **Pattern Matching** 消除了类型检查后的冗余转型，Record 解构模式让数据提取一步到位
3. **Switch 表达式 + Pattern Switch** 让 Agent 消息路由、决策处理更加清晰安全，穷举性检查提供编译时保障

这三者的组合不是"语法糖"——它们改变了 Agent 领域模型的设计方式。在结构化输出（教程 05-SpringAI核心机制/06-结构化输出）、状态管理（教程 05-SpringAI核心机制/04-Agent状态管理）、多 Agent 协作（教程 00-Agent基础与核心/09-多Agent协作）中，Record + Pattern Matching 都是代码简洁性和类型安全性的基石。


### 合上书自测

1. Record 的访问器命名规则是什么？为什么它天然避免了 `getAction()` 这类样板方法名？
2. `java.lang.Record` 是类还是接口？它对"Record 不能继承其他类"这条限制负什么责任？
3. 紧凑构造器里 `Map.copyOf(parameters)` 这类防御性拷贝解决什么问题？不拷贝会有什么风险？
4. Record 解构模式 `case AgentDecision(String action, ..., double conf) when conf > 0.8` 中的 `when` 子句叫什么？多个 `when` 分支的求值顺序对分支设计有什么约束？
5. 什么场景应该放弃 Record 改用传统类？（提示：可变性与继承两个维度）
6. record 的组件换成 `String[]` 数组后，两个"内容相同"的 record 还相等吗？为什么？该用什么类型替代数组组件？
7. 紧凑构造器里写 `text = text.strip()` 与普通构造器里写 `this.text = text.strip()` 各是什么效果？在紧凑构造器里写 `this.text = ...` 会发生什么？
8. sealed 接口已被 switch 全覆盖时，补一个 `default` 分支能让编译报错吗？它真正的代价是什么？
9. Jackson 反序列化 record 需要 `-parameters` 吗？为什么普通 POJO 需要而 record 不需要？（§5.1）
10. 为什么 `@Entity` 不能是 record？record 在 JPA 里合适的落点是什么？（§5.4）

## 本夹知识地图（3 篇）

三篇是递进关系：00 打通语法（Record/模式匹配/switch），01 用 sealed 把类型层级收口，02 换到运行时并发模型（虚拟线程与配套的 StructuredTaskScope/ScopedValue）。用法：第 2 列判断要不要读；第 3 列给入口节；第 4 列只登记可独立检索的深水与实测坑。

**三篇怎么排**：
1. 00 是地基：教程里所有 record、`case Type x`、`when` 都默认你会。
2. 01 是 00 的上层建筑：sealed + record + pattern switch 三位一体才有编译期穷举。
3. 02 独立成线：前半讲虚拟线程，§10 才进入结构化并发；不读前九节也能单读 §10，但会缺「取消是协作式」的前置。

| 篇 | 一句话学什么 | 卡住先跳 | 深水区（已深化标注） |
|----|-------------|---------|---------------------|
| [00] | Record、解构模式与穷举 switch 三件套 | §2 Pattern Matching | §1.4 紧凑构造器赋值；§1.6 数组 equals；§1.7 规范构造器；§2.3 嵌套解构；§3.5 default 关穷举；§5.1 Jackson 不需 `-parameters`；§5.4 JPA 边界；§6.1 运行时形态；§6.5 文本块 |
| [01] | sealed 受控继承：状态/事件/消息穷举安全 | §4 三位一体 | §1.4 permits 报错；§2.4 `case null` 与总模式；§4.3 包级可见性；§5.3 JSON 联动清单 |
| [02] | 虚拟线程原理、pin 坑与 WebFlux 协作 | §5 什么操作不会 unmount | §10 结构化并发与作用域值（本轮增补；JDK 21 预览、JDK 25 状态分叉） |

**与相邻夹的分工**：本夹讲 JDK 21 语言特性本身；响应式调度器与 EventLoop 纪律在 [教程 04-Reactor响应式实操/08-调度器与线程实操]，WebFlux 线程模型在 [教程 03-WebFlux与响应式编程/06-线程模型与调度器]。

**按需求查**：

| 你要做的事 | 先跳 |
|---|---|
| 写结构化输出/领域事件 DTO | [00] §1、§4 |
| record 能不能当 JPA 实体 | [00] §5.4 |
| switch 路由消息且要编译期穷举 | [00] §3 + [01] §4 |
| 状态机/事件溯源建模 | [01] §2、§3 |
| 多态 JSON 反序列化缺 type 字段 | [01] §5 |
| `@JsonSubTypes` 漏登记子类型 | [01] §5.3 |
| 高并发 I/O 要不要换虚拟线程 | [02] §4、§6、§8 |
| 虚拟线程为什么被 pin 住 | [02] §5 |
| 并发任务要「全成或全取消」 | [02] §10.1-10.2 |
| 请求上下文跨线程传递 | [02] §10.4 |
| 页面渲染前的多行文本拼装 | [00] §6.5 |

**一条版本事实（先记住再抄代码）**：JDK 21 中 `StructuredTaskScope` 与 `ScopedValue` 都是预览 API；截至 JDK 25，**结构化并发仍是预览**（JEP 505），**ScopedValue 已转正**（JEP 506），且 API 形态从 `new ShutdownOnFailure()` 改为 `open()` + `Joiner`——预览代码要隔离在适配层。

**三条硬判据（语言特性落到 Agent 代码）**：
1. 数据载体能不可变、要值语义 → record；需要可变字段/继承 → 传统类（[00] §1.5、§6）。
2. 类型层级要穷举、要编译期拦截新增分支 → sealed + pattern switch；要允许第三方扩展 → 普通接口/non-sealed（[01] §1、§6）。
3. I/O 密集且代码是阻塞风格 → 虚拟线程；全链路响应式 → Reactor；预览 API → 薄适配层隔离（[02] §5、§8、§10）。

**常见编译错速查**：

| 报错/症状 | 原因 | 去哪节 |
|---|---|---|
| record 组件是数组，两个「相同」对象不相等 | 数组 equals 是引用比较 | [00] §1.6 |
| 紧凑构造器里 `this.x = ...` 编译错 | 组件参数已是 final | [00] §1.4 |
| sealed switch 加了 default 后新增子类不报错 | default 关掉了穷举检查 | [00] §3.5 |
| 虚拟线程里 `synchronized` 阻塞不 unmount | 线程被 pin 在载体线程 | [02] §5.1 |
| 照 JDK 21 示例写 `StructuredTaskScope` 编译不过 | 预览 API 未开 `--enable-preview` | [02] §10.3 |

**一问自查**：JDK 25 上能不能不加 `--enable-preview` 直接用 `StructuredTaskScope`？（判据：[02] 深水区 §10.3——不能，JDK 25 仍是第五次预览；同篇的 `ScopedValue` 已转正，两者状态不同步。）
