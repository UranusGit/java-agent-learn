# 教程 09-SpringBoot-SDK开发：Spring Boot SDK 开发 — 03-自定义 Starter 实战

> **定位**：把前两篇的全部零件（imports SPI + 条件注解 + 属性绑定）装配成一个**可编译、可运行、可发布**的最小 starter——`greeter-spring-boot`。走七个步骤：能力库 → Properties → 自动配置类 → SPI 文件 → 双模块打包 → 消费者接入与三态验证 → 发布。每步都带 ✅ 验证命令与**实测预期输出原文**（本篇代码已在本地 Boot 4.1.0 环境完整编译并端到端跑通）。
>
> **API 口径**：Spring Boot **4.1.0** + Java 21；本篇所有代码 = 实测样板（compile + 打包 + 运行三重验证）。
> **前置阅读**：[教程 09-SpringBoot-SDK开发/00-总览与SDK形态 §3]（双模块结构）、[教程 09-SpringBoot-SDK开发/01-自动配置机制 §2]（SPI 文件）、[教程 09-SpringBoot-SDK开发/02-ConfigurationProperties与配置元数据 §3]（两种 Properties 形态）。


## 项目总览

做的是一个"问候 SDK"：消费者引一个依赖、写两行 yaml，就能注入 `Greeter` 并调用 `greet(name)`。

```text
greeter-spring-boot/                                # 仓库根（学习态单模块即可起步）
├── src/main/java/demo/sdk/
│   ├── Greeter.java                                # 步骤1 能力库：纯 Java，零 Spring 依赖
│   ├── GreeterProperties.java                      # 步骤2 配置契约：@ConfigurationProperties
│   └── GreeterAutoConfiguration.java               # 步骤3 装配入口：@AutoConfiguration + 条件
└── src/main/resources/META-INF/spring/
    └── org.springframework.boot.autoconfigure.AutoConfiguration.imports   # 步骤4 SPI 文件：一行类名
```

**为什么要这个顺序**：依赖方向单向——AutoConfiguration 依赖前两者，前两者互不认识；SPI 文件最后写，因为它只是"报名表"。每个文件一个 `public` 顶层类（Java 单文件单 public 类型硬规则，跨包消费的类必须各占一个文件）。

## 步骤 1：能力库 Greeter——纯 Java，零 Spring 依赖

> **三问**：①它是干什么的？——SDK 的核心能力，问候语拼装。②为什么此刻需要？——它是被装配的对象，没有它 starter 无物可装。③为什么这么写？——**不 import 任何 Spring 类**：能力层可脱离 Spring 复用（普通 main、Quarkus 项目都能用），也让装配层与能力层的演进互不牵连。

```java
// greeter-spring-boot/src/main/java/demo/sdk/Greeter.java
package demo.sdk;

/**
 * 问候能力本体——纯 Java 类，零框架依赖。
 * 这是"能力库"：可以被任何 Java 程序直接 new 出来用；
 * Spring 装配（步骤3）只是它的其中一种获得方式。
 */
public class Greeter {

    private final GreeterProperties props;   // 只依赖配置契约，不依赖 Spring 的实现

    public Greeter(GreeterProperties props) {
        this.props = props;
    }

    /** 拼问候语；uppercase=true 时整体转大写（演示属性对行为的影响） */
    public String greet(String name) {
        String s = props.getPrefix() + ", " + name;
        return props.isUppercase() ? s.toUpperCase() : s;
    }
}
```

✅ **立即验证**（不启容器，直接跑能力层）：

```java
// /tmp/sdklab/src/main/java/demo/sdk/Main.java —— 临时 main（验证完即删，不进工程）
package demo.sdk;

public class Main {
    public static void main(String[] args) {
        Greeter greeter = new Greeter(new GreeterProperties());   // 默认属性
        System.out.println(greeter.greet("flex"));
    }
}
```

```bash
javac -d out $(find src -name "*.java") && java -cp out demo.sdk.Main
# 预期输出：hello, flex        ← 默认属性（prefix=hello, uppercase=false）
```

失败排查：编译报找不到 `GreeterProperties` → 步骤 2 的文件还没建；包名对不上 → 三处 `package demo.sdk;` 必须逐字一致。

## 步骤 2：GreeterProperties——配置契约

> **三问**：①干什么的？——把 `demo.greeter.*` 配置键物化为强类型对象。②为什么此刻？——Greeter 构造需要参数，参数必须可由消费者在 yaml 里控制。③为什么这么写？——setter 形态 + 字段初始化默认值（`@DefaultValue` 只能标构造参数，见 [教程 09-SpringBoot-SDK开发/02-ConfigurationProperties与配置元数据 §2] 实测警告）。

```java
// greeter-spring-boot/src/main/java/demo/sdk/GreeterProperties.java
package demo.sdk;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 配置契约：demo.greeter 前缀下的全部键。
 * 字段初始化 = 默认值（yaml 没配时的回落值）。
 * 加 spring-boot-configuration-processor 后这些 javadoc 会进 IDE 提示（[教程 09-SpringBoot-SDK开发/02-ConfigurationProperties与配置元数据 §4]）。
 */
@ConfigurationProperties(prefix = "demo.greeter")
public class GreeterProperties {

    /** 问候语前缀（默认 hello） */
    private String prefix = "hello";

    /** 是否转大写输出（默认 false） */
    private boolean uppercase = false;

    /** 失败重试次数示例字段（默认 3） */
    private int retries = 3;

    public String getPrefix() { return prefix; }
    public void setPrefix(String prefix) { this.prefix = prefix; }       // 绑定器靠 setter 注入
    public boolean isUppercase() { return uppercase; }
    public void setUppercase(boolean uppercase) { this.uppercase = uppercase; }
    public int getRetries() { return retries; }
    public void setRetries(int retries) { this.retries = retries; }
}
```

这个 starter 对消费者的**完整配置键契约**（`enabled` 为步骤 3 引入的总开关键，一并列入便于查阅全貌）：

| 配置键 | 类型 | 默认值 | 作用 |
|--------|------|--------|------|
| `demo.greeter.prefix` | `String` | `hello`（字段初始化） | 问候语前缀 |
| `demo.greeter.uppercase` | `boolean` | `false`（字段初始化） | 输出整体转大写 |
| `demo.greeter.retries` | `int` | `3`（字段初始化） | 重试次数（示例字段） |
| `demo.greeter.enabled` | `boolean` | 缺省 = 开启（`matchIfMissing = true`） | starter 总开关，设 `false` 整体不装 |

✅ **立即验证**：`javap -classpath out demo.sdk.GreeterProperties` 能看到 `getPrefix/setPrefix` 等访问器——绑定器全靠它们工作，缺一个 setter 对应键就绑不上。

## 步骤 3：GreeterAutoConfiguration——装配入口

> **三问**：①干什么的？——回答"怎么装"：什么条件下、用什么参数、注册哪个 Bean。②为什么此刻？——能力与契约就绪，只差把它们接进消费者容器。③为什么这么写？——四个注解各司其职（见代码内注释），全部签名已在 [教程 09-SpringBoot-SDK开发/01-自动配置机制 §3-4] javap 实证。

```java
// greeter-spring-boot/src/main/java/demo/sdk/GreeterAutoConfiguration.java
package demo.sdk;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

/**
 * 自动配置入口：被 SPI 文件（步骤4）点名，由 AutoConfigurationImportSelector 加载。
 */
@AutoConfiguration                                    // 4.1.0 写法；排序需求用 before/after 属性
@ConditionalOnClass(Greeter.class)                    // 能力库在 classpath 才装（防裸依赖残缺）
@EnableConfigurationProperties(GreeterProperties.class)  // 激活 demo.greeter.* → GreeterProperties 绑定
@ConditionalOnProperty(prefix = "demo.greeter", name = "enabled",
        havingValue = "true", matchIfMissing = true)  // 总开关：demo.greeter.enabled=false 可整体关闭；
                                                      // matchIfMissing=true ⇒ 不配置 = 开启
public class GreeterAutoConfiguration {

    /**
     * 注册 Greeter Bean。
     * @ConditionalOnMissingBean：消费者自己定义了 Greeter Bean 时让路——
     *   starter 的每个 @Bean 默认都要加，这是"可覆盖"的契约（DeferredImportSelector 延迟机制保证判定时消费者 Bean 已就位）。
     */
    @Bean
    @ConditionalOnMissingBean
    public Greeter greeter(GreeterProperties props) {   // 参数注入的是已绑定好的 Properties
        return new Greeter(props);
    }
}
```

✅ **立即验证**：`javap -classpath out demo.sdk.GreeterAutoConfiguration` 确认编译通过（注解本身 javap 不显示，编译过即签名合法）。

## 步骤 4：SPI 文件——把配置类"报名"

> **三问**：①干什么的？——告诉 Boot"容器里有一个叫 GreeterAutoConfiguration 的自动配置候选"。②为什么此刻？——配置类写好了，但没报名就永远没人加载（**文件名错一个字 = 静默失效**）。③为什么这么写？——路径与文件名是逐字固定的 SPI 约定（[教程 09-SpringBoot-SDK开发/01-自动配置机制 §2]）。

```text
# greeter-spring-boot/src/main/resources/META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports
# 一行一个全限定类名；# 开头是注释
demo.sdk.GreeterAutoConfiguration
```

✅ **立即验证**（打包后）：

```bash
jar tf greeter-spring-boot-autoconfigure.jar | grep imports
# 预期输出（实测原文）：
# META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports

unzip -p greeter-spring-boot-autoconfigure.jar META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports
# 预期输出：demo.sdk.GreeterAutoConfiguration
```

## 步骤 5：双模块打包（学习态单模块起步）

pom 要点（**需在你的模块 pom.xml 落地**；Boot 4.1 BOM 管理版本，无需写版本号）：

```xml
<!-- greeter-spring-boot-autoconfigure/pom.xml 关键片段 -->
<dependencies>
    <dependency>
        <groupId>org.springframework.boot</groupId>
        <artifactId>spring-boot-autoconfigure</artifactId>   <!-- 注解与 Selector 都在这 -->
    </dependency>
    <dependency>
        <groupId>org.springframework.boot</groupId>
        <artifactId>spring-boot-configuration-processor</artifactId>
        <optional>true</optional>                            <!-- 只影响编译期，生成配置元数据 -->
    </dependency>
</dependencies>
```

打包验证（实测命令与产物清单）：

```bash
jar cf greeter-spring-boot-autoconfigure.jar -C out . && jar uf greeter-spring-boot-autoconfigure.jar -C resources META-INF
jar tf greeter-spring-boot-autoconfigure.jar | grep -E 'class$|imports'
# 预期输出（实测原文）：
# demo/sdk/Greeter.class
# demo/sdk/GreeterAutoConfiguration.class
# demo/sdk/GreeterProperties.class
# META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports
```

> **生产化拆分蓝本**（学习态单模块 → 生产双模块，要拆时照抄）：

```text
greeter-parent/                                # 聚合 pom（packaging=pom，管两个子模块）
├── pom.xml                                    # <modules>: autoconfigure + starter
├── greeter-spring-boot-autoconfigure/         # 自动配置模块（上面步骤 1-5 的全部内容搬来）
│   └── pom.xml                                # 依赖：spring-boot-autoconfigure + configuration-processor(optional)
└── greeter-spring-boot-starter/               # starter 模块：零代码，纯依赖聚合
    └── pom.xml                                # 依赖：本家 autoconfigure + greeter 能力库；无任何源码
```

starter 的 pom 全部内容就这一个依赖区（**starter 永远零源码**——它只是「一组坐标的快捷方式」）：

```xml
<!-- greeter-spring-boot-starter/pom.xml 关键片段 -->
<dependencies>
    <dependency>
        <groupId>demo.sdk</groupId>
        <artifactId>greeter-spring-boot-autoconfigure</artifactId>
        <version>${project.version}</version>
    </dependency>
    <dependency>
        <groupId>demo.sdk</groupId>
        <artifactId>greeter</artifactId>          <!-- 能力库：纯 Java，可被非 Spring 项目单独用 -->
    </dependency>
</dependencies>
```

消费者坐标从 autoconfigure 换成 starter 即完成切换（[教程 09-SpringBoot-SDK开发/00-总览与SDK形态 §3] 的双模块分工）。

## 步骤 6：消费者接入与三态验证

消费者侧**零 Java 代码**，只加依赖、写 yaml、注入：

```java
// 消费者工程的任意服务类（示意）
// private final Greeter greeter;                          // 构造器注入
// public String hello(String name) { return greeter.greet(name); }
```

三态验证矩阵（**全部本地实测，输出为原文**）：

| 态 | 消费者操作 | 实测输出 | 证明的机制 |
|----|-----------|---------|-----------|
| ① 默认 | 只引依赖，不写任何配置 | `BEAN=hello, flex`（未配 uppercase 时） | imports SPI 加载 + `matchIfMissing=true` 缺省即开 + 字段默认值 |
| ② 属性覆盖 | `demo.greeter.uppercase=true` | `BEAN=HELLO, FLEX` | `@ConfigurationProperties` 绑定先于 Bean 创建 |
| ③ 整体关闭 | `demo.greeter.enabled=false` | `NoSuchBeanDefinitionException: Greeter`（预期失败） | `@ConditionalOnProperty` 拦下整个配置类 |

态②③可加一条属性读取验证：`ctx.getBean(GreeterProperties.class).getRetries()` → 实测 `PROPS=3`（未配置时回落字段默认值，[教程 09-SpringBoot-SDK开发/02-ConfigurationProperties与配置元数据 §5]）。

排障指引（Bean 没出来时按序查）：① `jar tf` 看 SPI 文件在不在、`unzip -p` 看类名拼写；② `ConditionEvaluationReport` 看条件评估明细（[教程 09-SpringBoot-SDK开发/01-自动配置机制 §6]）；③ 确认没有 `spring.boot.enableautoconfiguration=false` 的全局开关残留。

## 步骤 7：发布与版本纪律

```bash
mvn clean install        # 装进本地仓库，消费者即可用坐标引入
```

- **命名规范**：非官方 SDK 不要叫 `spring-boot-starter-xxx`（官方保留名），用 `<产品>-spring-boot-starter` / `<产品>-spring-boot-autoconfigure`；
- **发版纪律**：能力库 API 变更 = 主版本号；新增配置键 = 次版本号（元数据自动带上，IDE 可见）；装配逻辑修复 = 补丁号；
- **兼容性验证**：升级 Boot 版本后重跑本篇步骤 6 的三态验证——SPI 约定与条件注解是公共契约，跨版本最稳，但依赖的官方内部类（若有）必须重新 `jar tf` 实证。

## 新手坑 ×3：starter 出厂前最容易踩的三个坑

> 三问之外的反面教材区：三个坑全部是 starter 翻车现场的高频动作，坑②配 /tmp 实跑对照。类比先行——starter 是你递给消费者的**插线板**：坑①是插头形状不合国标（对方插不进，还以为自家墙坏了）；坑②是你从侧门私接电线（绕开对方家的断路器）；坑③是插线板没贴功率标签（用户对着孔猜能插什么）。

### 坑① 命名错位：自定义 starter 抢戴官方帽子

官方对命名有**保留前缀**约定（官方 how-to「Custom Starter Creation」的 Naming 一节：第三方 starter 不应以 `spring-boot-starter` 开头——该前缀官方保留，推荐 `<产品名>-spring-boot-starter` 形态，[来源](https://docs.spring.io/spring-boot/how-to/custom-starter.html)）。本机 Maven 仓库两路实证：

```bash
# 官方一侧：org.springframework.boot 下的 starter 全部 spring-boot-starter-* 开头
ls /Volumes/data/software/maven/repository/org/springframework/boot/ | grep starter
# 预期输出（节选）：spring-boot-starter / spring-boot-starter-webflux / spring-boot-starter-actuator / …

# 第三方一侧：产品名在前、starter 收尾——同一仓库里就有两个现成样板
find /Volumes/data/software/maven/repository -maxdepth 5 -type d -name "*-spring-boot-starter" | grep -v springframework
# 预期输出（原文）：
# dev/langchain4j/langchain4j-spring-boot-starter
# com/mybatis-flex/mybatis-flex-spring-boot-starter
```

错戴帽子的三笔账：① **冒充官方出品**——用户看到 `spring-boot-starter-` 前缀会默认"这是 Spring 官方功能"，出问题找错门；② **撞名风险**——官方 starter 家族一直扩编，未来收录同名能力时坐标语义冲突；③ **检索污染**——全网按 `spring-boot-starter-` 前缀检索官方 starter，你的私货混进搜索结果。方向口诀：**官方"starter 固定打头"，第三方"产品名打头、starter 收尾"**；配套的自动配置模块同样照 `<产品名>-spring-boot-autoconfigure` 起名（本篇步骤 5 的双模块命名）。

> **一问自查**：你公司要发布一个"短信发送"starter，两个 artifactId 该怎么起？（→ `acme-sms-spring-boot-starter` + `acme-sms-spring-boot-autoconfigure`，不碰 `spring-boot-starter-` 前缀）

### 坑② 自动配置类上 @ComponentScan：从侧门搬家具，绕开让路契约

有人嫌"自动配置只能写 `@Bean` 方法"，在自动配置类上加 `@ComponentScan`（让 Spring 按包批量扫描注册组件的注解）想把 starter 里的 `@Component` 们扫进来——**这是对装配契约的击穿**：组件扫描注册不经过 imports 候选名单，也不遵守 `@ConditionalOnMissingBean` 的让路语义。/tmp 实跑对照（Boot 4.1.0，starter 包 `sdk.starter` 内有 `@Component` 的 `StarterGreeter`/`ToolRunner` 和**没在 imports 报名**的 `ManualAutoConfig`；消费者自己定义了 `userGreeter`）：

```text
反面（自动配置类上 @ComponentScan(basePackages = "sdk.starter")）：
=== Greeter beans: [starterGreeter, userGreeter, manualGreeter]   ← starter 组件与消费者 Bean 硬碰硬共存
=== ToolRunner beans: [toolRunner]                                ← 连没承诺过的组件也被整体搬入
=== getBean(Greeter) FAILED: NoUniqueBeanDefinitionException
    | expected single matching bean but found 3: starterGreeter,userGreeter,manualGreeter

正道（@Bean + @ConditionalOnMissingBean，imports 报名）：
=== Greeter beans: [userGreeter]                                  ← starter 正确让位
=== ToolRunner beans: []
[REPORT] ProperAutoConfig#properGreeter | OnBeanCondition | match=false
         | found beans of type 'sdk.Greeter' userGreeter
```

反面输出里最吓人的是 `manualGreeter`：它来自 `ManualAutoConfig`——**压根没写进 imports 文件**，是被 `@ComponentScan` 按包整锅端进来的。starter 包里所有 `@Configuration`/`@Component` 绕过候选名单、绕过让路契约直接进容器；扫描方向反过来更危险——`basePackages` 若覆盖使用方的包或其父包，等于**由 SDK 决定消费者扫什么**。工程纪律一条：**自动配置类的 Bean 一律 `@Bean` 方法 + `@ConditionalOnMissingBean`，类上禁止 `@ComponentScan`**（自动配置与用户配置类的让路时机差异，见 [教程 09-SpringBoot-SDK开发/01-自动配置机制 §4.1]）。

> **一问自查**：为什么 `@ComponentScan` 扫进来的 starter Bean 不会给消费者的自定义 Bean 让路？（→ 扫描注册不走 `@ConditionalOnMissingBean` 语义，实跑三个 Bean 直接 `NoUniqueBeanDefinitionException`）

### 坑③ 属性元数据缺失：IDE 对你的配置键一无所知

这个坑分两半，都砸在消费者体验上：

1. **Properties Bean 忘了激活**。只写 `@ConfigurationProperties` 类不等于 Bean 存在——starter 侧必须在自动配置类上 `@EnableConfigurationProperties(GreeterProperties.class)` 自行激活（步骤 3 的写法即正解）。别指望消费者的 `@ConfigurationPropertiesScan` 兜底：它默认只扫**使用方自己的包**，够不着你 jar 里的类。
2. **元数据没生成，IDE 零提示**。消费者在 yaml 里敲 `demo.greeter.` 没有任何补全，只能开盲写——而 `@ConfigurationProperties` 的 `ignoreUnknownFields` 默认 **true**（javap -v AnnotationDefault 实证），键拼错（`retries` 写成 `retry`）不报错、静默回落字段默认值。元数据就是给 IDE 的**菜单**：菜做出来了没上菜单，客人永远点不到。补齐两件事：
   - 依赖 `spring-boot-configuration-processor`（`optional=true`，步骤 5）——javadoc 变 IDE 提示，产物验证法见 [教程 09-SpringBoot-SDK开发/02-ConfigurationProperties与配置元数据 §4]；
   - processor 从代码推导不出的条目（候选值提示、无对应字段的纯文档键等），手写 `src/main/resources/META-INF/additional-spring-configuration-metadata.json` 补充——**这文件是官方自用机制**：Boot 自家 autoconfigure jar 里就躺着一份（unzip 实证，8915 字节，条目带 `type`/`description`/`defaultValue` 字段），与 processor 产出的合成版 `spring-configuration-metadata.json` 同在 `META-INF` 下。诚实声明：configuration-processor jar 本机未下载，"additional 文件与 processor 产物合并"这半句是官方机制口径 + Boot 自家 jar 内两份文件并存的实证，未做第三方端到端合并实测。

> **一问自查**：消费者抱怨"你的 starter 在 yaml 里没有任何提示"，两个可能原因按什么顺序查？（→ 先查 starter 是否自行 `@EnableConfigurationProperties` 激活了 Properties，再查 processor 依赖与产物 json）

## 深水：starter 的分层解剖与版本策略

### 双层拆分的依赖传递链（官方 starter 拆两层的原因）

[教程 09-SpringBoot-SDK开发/00-总览与SDK形态 §3] 说过"starter 拆 autoconfigure + starter 两个 jar"；这里把**依赖怎么流**画穿。官方 starter 的本体是**空壳 jar**——`spring-boot-starter-4.1.0.jar` 实测内容 = MANIFEST + LICENSE + NOTICE，零 class（`jar tf` 可复验）。它像**全家桶套餐的封面页**：本身不是菜，只负责"点一个名，端上来一桌"：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    A["使用方工程<br/>（Spring 应用）"] -->|"只引一行 starter 坐标"| B["xxx-spring-boot-starter<br/>空壳 jar：零代码，纯依赖聚合"]
    F["非 Spring 项目"] -->|"直接引能力库坐标<br/>手动 new，零装配"| D
    B -->|"传递依赖①"| C["xxx-spring-boot-autoconfigure<br/>条件注解 + Properties + SPI 报名"]
    B -->|"传递依赖②"| D["能力库（纯 Java，零 Spring 依赖）"]
    E["Boot BOM<br/>spring-boot-dependencies"] -.->|"托管版本覆盖一切<br/>spring-boot-* 传递版本（/tmp 实测）"| C
```

拆两层换回三样自由：① **能力库可单独卖**——非 Spring 项目只引能力库（图左支路），装配层对它是零负担；② **装配可被绕开**——高级消费者只引 autoconfigure 自己手动装配（步骤 1 的 `new Greeter(props)` 就是这条路）；③ **升级不牵连**——starter 空壳零代码，换能力库版本不动 starter。webflux starter 的 pom 实测就是一张传递依赖清单：`spring-boot-starter`/`spring-boot-starter-jackson`/`spring-boot-starter-reactor-netty`/`spring-boot-reactor`/`spring-boot-webflux` 五项，无一行代码。

### 版本策略：谁管版本、谁会漂移（/tmp 实测）

三层账各归各管，判据只有一条——**Maven 的托管版本（dependencyManagement，版本账本）优先级高于一切传递版本，也高于直接依赖上手写的版本**。/tmp 实测一锤定音（单模块 pom：`dependencyManagement` import `spring-framework-bom:6.2.17`，同时给 `spring-context` **手写**版本 `7.0.8`）：

```text
[ERROR] Failed to execute goal … Could not resolve dependencies for project demo.vtest:vtest:jar:1.0.0
[ERROR] dependency: org.springframework:spring-aop:jar:6.2.17 (compile)   ← Maven 拿去解析的是 BOM 托管的 6.2.17
        （6.2.17 jar 本机不存在才报错——报错本身证明手写的 7.0.8 被静默忽略）
```

推论三连：

1. **starter 内部不写 spring-boot-* 版本**（步骤 5 的写法），构建期版本由 starter 工程自己的 parent/BOM 供给；
2. **消费者带 Boot BOM 时，你在 starter 里写不写 spring-boot-* 版本都会被消费者的 BOM 覆盖**——那行 `<version>` 写了也白写（上表实测机制），不写是为清晰；官方 starter 的 pom 里其实写死了 `4.1.0`（同 reactor 构建内部供给），消费者侧照样被自家 BOM 接管；
3. **真正会漂移的是 BOM 不管辖的坐标**。现成反面教材就在本机仓库：`langchain4j-spring-boot-starter` 的 pom 把 spring-boot 依赖钉死在 `3.5.13`（`<artifactId>spring-boot-starter</artifactId><version>3.5.13</version>`，实测原文）——Boot 4.1 消费者靠自家 BOM 拉回 4.1.0；**没有 Boot BOM 的裸消费者拿到的就是钉死的旧版**。自家 starter 的能力库版本同理：发布自家 BOM（[教程 09-SpringBoot-SDK开发/00-总览与SDK形态 §2.1] 的"第二把锁"姿势）或在文档明确"须与 Boot BOM 同用"，二选一写进 README。

> **一问自查**：消费者工程没引任何 BOM，引你的 starter 时拿到的是哪个版本的 spring-boot-autoconfigure？（→ starter pom 里写的那个——没有托管版本覆盖时，写死的版本就是拿到的版本）

## 收官：starter 工程纪律清单

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    A["能力库<br/>零Spring依赖"] -->|"能力就绪"| B["Properties<br/>纯数据契约"]
    B -->|"契约定义"| C["AutoConfiguration<br/>条件+绑定+@Bean(MissingBean)"]
    C -->|"装配注册"| D["SPI文件<br/>一行类名报名"]
    D -->|"报名聚合"| E["starter聚合<br/>消费者唯一坐标"]
```

1. 能力层不 import Spring；装配层不写业务；
2. 每个 `@Bean` 配 `@ConditionalOnMissingBean`，每个配置类配 `@ConditionalOnProperty` 总开关（`matchIfMissing=true`）；
3. 每个配置字段有默认值 + javadoc（进 IDE 提示），processor 加 `optional=true`；
4. SPI 文件名逐字校验，打包后 `unzip -p` 复验；
5. 一切类名/签名/配置键在切换 Boot 版本时重新对本地 jar `jar tf` + `javap` 实证——这是本体系铁律，也是本 starter 从零到跑通唯一依赖的方法。

## 总结

七个步骤走完了一条完整的 SDK 生产线：能力库（纯 Java）→ 配置契约（强类型绑定）→ 装配入口（条件化注册）→ SPI 报名 → 打包 → 消费者三态验证 → 发布。本篇全部代码在 Boot 4.1.0 上编译、打包、运行三重实证通过，三态输出原文即验收基准。**下一步建议**：把 00-03 四篇合起来重走一遍"不抄代码只看注释"的精读，然后给自己业务里某个手动装配的工具做一次 starter 化改造。

### 合上书自测

1. Greeter 能力类为什么一个 Spring 的 import 都不能有？这为消费者换环境/换框架买到了什么？（→ 步骤 1）
2. `@ConditionalOnMissingBean` 靠什么机制保证"消费者自定义 Bean 时 starter 让路"？判定时机发生在哪个阶段？（→ 步骤 3）
3. 三态验证矩阵里，态③ `demo.greeter.enabled=false` 抛出的异常证明了哪个注解在哪个阶段拦下了配置类？（→ 步骤 6）
4. 打包后怎么用两条命令验证 SPI 文件真的在 jar 里且内容逐字正确？（→ 步骤 4-5）
5. 非官方 starter 命名为什么不能叫 `spring-boot-starter-xxx`？版本号三段各自变化的发布纪律是什么？（→ 步骤 7）
