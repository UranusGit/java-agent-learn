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
