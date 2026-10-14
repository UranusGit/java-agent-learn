# 教程 09-SpringBoot-SDK开发：Spring Boot SDK 开发 — 02-ConfigurationProperties 与配置元数据

> **定位**：解决 starter 的"参数问题"——消费者的 `application.yaml` 里那几行 `xxx.yyy.*` 是怎么变成你 Bean 构造参数里的强类型对象的。讲清：`@ConfigurationProperties` 两种绑定形态（setter 类 vs record 构造绑定）、`@DefaultValue` 只能标在构造参数上的真实坑（本地编译实测踩中）、`@NestedConfigurationProperty` 嵌套属性、以及让 IDE 补全提示出现的 `spring-boot-configuration-processor`。全部签名 javap 实证，绑定行为本地运行实证。
>
> **API 口径**：Spring Boot **4.1.0**（`spring-boot` jar 的 `org.springframework.boot.context.properties` 包，javap 实证；绑定行为实证见 §5）。
> **前置阅读**：[教程 09-SpringBoot-SDK开发/01-自动配置机制 §4]（`@EnableConfigurationProperties` 挂载点）。


## 1. 从零说起：三种传参方式的差距

给 SDK 的 Bean 传配置，三条路对比：

| 方式 | 形态 | 缺陷 |
|------|------|------|
| 构造参数硬编码 | `new Greeter("hello", false)` | 换环境改代码 |
| `@Value("${demo.greeter.prefix}")` 散插 | 一个字段一个注解 | 无类型安全（字符串插值）、无 IDE 提示、无分组概念、N 处重复写 key |
| **`@ConfigurationProperties`** | 一个类收拢一个前缀下的全部键，类型化绑定 | 需要学两个注解 + 一个 APT（本篇讲透） |

**为什么 starter 圈一律用第三种**：它把"配置契约"物化成一个**可阅读、可补全、可校验的类**——消费者在 IDE 里敲 `demo.greeter.` 就能补全出所有键（§4 的元数据在背后支撑），SDK 升级加键时消费者一眼看到新参数。

## 2. 核心注解签名（javap 实证原文，4.1.0）

```java
// org.springframework.boot.context.properties.ConfigurationProperties（spring-boot jar）
public interface ConfigurationProperties {
  String value();              // 前缀（与 prefix 互为别名，一般用 prefix 更可读）
  String prefix();
  boolean ignoreInvalidFields();   // 默认可忽略类型不匹配等非法字段
  boolean ignoreUnknownFields();   // 默认 true：yaml 里多写的未知键不报错
}

// org.springframework.boot.context.properties.EnableConfigurationProperties（同 jar）
public interface EnableConfigurationProperties {
  String VALIDATOR_BEAN_NAME;
  Class<?>[] value();          // 要启用绑定的 Properties 类名单
}

// org.springframework.boot.context.properties.bind.DefaultValue —— 注意！
// @Target 实测 = [PARAMETER]（javap -v 实证 ElementType.PARAMETER）
public interface DefaultValue {
  String[] value();            // 字符串形态的默认值（绑定器负责转换成目标类型）
}

// org.springframework.boot.context.properties.NestedConfigurationProperty
public interface NestedConfigurationProperty { }   // 标记注解：提示 APT"这个字段是嵌套组，为它生成元数据"

// org.springframework.boot.convert.DurationUnit（同在 spring-boot jar）
public interface DurationUnit {
  ChronoUnit value();          // 给 Duration 字段声明缺省单位，如 ChronoUnit.SECONDS
}
```

各注解的**属性默认值与标注位置**规格（javap -v AnnotationDefault 逐属性实证，spring-boot 4.1.0 jar）：

| 注解 | 属性 | 类型 | 默认值 | 说明 |
|------|------|------|--------|------|
| `@ConfigurationProperties` | `value` / `prefix` | `String` | `""` | 前缀，两属性互为别名（推荐 `prefix`） |
| `@ConfigurationProperties` | `ignoreInvalidFields` | `boolean` | `false` | **不**忽略非法字段——类型不匹配等绑定失败会上报 |
| `@ConfigurationProperties` | `ignoreUnknownFields` | `boolean` | `true` | yaml 里多写的未知键不报错 |
| `@EnableConfigurationProperties` | `value` | `Class<?>[]` | `{}` | 要启用绑定的 Properties 类名单 |
| `@DefaultValue` | `value` | `String[]` | `{}` | 空数组 = 取目标类型默认值（`false`/`0`/`null`） |
| `@DurationUnit` | `value` | `ChronoUnit` | 无默认（必填） | 缺省单位声明；`@Target = [FIELD, PARAMETER]` |
| `@NestedConfigurationProperty` | —（标记注解） | — | — | 无属性，仅提示 APT 为嵌套字段生成元数据 |

> **⚠ 实证更正**：上块代码注释"ignoreInvalidFields 默认可忽略类型不匹配等非法字段"与 javap -v AnnotationDefault 实证（默认 `false`）不符——`false` = **不**忽略非法字段（配错类型会绑定失败），`true` 才是忽略。以本表为准；上方代码块按"零回退"纪律保留原文，读者抄代码时以注释为线索、以本表为准绳。`ignoreUnknownFields` 的注释（默认 true，未知键不报错）与本表一致无误。

> **`@DefaultValue` 的坑（本地编译实测踩中，勿踩第二遍）**：它的 `@Target` **只有 `PARAMETER`**——只能标在**构造参数 / record 组件**上。写在 setter 风格的字段上直接编译报错：`批注接口不适用于此类型的声明`。setter 形态的默认值一律用**字段初始化表达式**（§3 对照）。

## 3. 两种绑定形态：setter 类 vs record

同一个 `GreeterProperties`，两种写法（03 篇实战采用 setter 形态；record 形态适合不可变配置）：

```java
// demo/sdk/GreeterProperties.java —— 形态一：setter + 字段初始化（JavaBean 绑定）
package demo.sdk;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Greeter 的全部配置项，前缀 demo.greeter。
 * setter 形态：默认值写在字段初始化里（@DefaultValue 标不了字段——见 §2 警告）。
 * 绑定机制：Boot 按前缀取键 → setter 注入；无参构造必须存在（绑定器要 new 它）。
 */
@ConfigurationProperties(prefix = "demo.greeter")
public class GreeterProperties {

    /** 问候语前缀；yaml 缺省时用这里的 "hello" */
    private String prefix = "hello";

    /** 是否转大写输出；布尔字段用 isXxx 访问器 */
    private boolean uppercase = false;

    /** 失败重试次数（示例字段，演示 int 绑定） */
    private int retries = 3;

    public String getPrefix() { return prefix; }
    public void setPrefix(String prefix) { this.prefix = prefix; }
    public boolean isUppercase() { return uppercase; }
    public void setUppercase(boolean uppercase) { this.uppercase = uppercase; }
    public int getRetries() { return retries; }
    public void setRetries(int retries) { this.retries = retries; }
}
```

```java
// demo/sdk/GreeterProperties.java —— 形态二：record 构造绑定（不可变配置）
package demo.sdk;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * record 形态：构造绑定——Boot 直接调这个规范构造器，逐参数注入。
 * 只有在这里 @DefaultValue 才合法（@Target=PARAMETER）；
 * 键名与组件名同名映射：demo.greeter.prefix → prefix。
 */
@ConfigurationProperties(prefix = "demo.greeter")
public record GreeterProperties(
        String prefix,                                   // 无默认：yaml 必须给，否则绑定失败
        @DefaultValue boolean uppercase,                 // @DefaultValue 无参：取类型默认值(false)
        @DefaultValue("3") int retries) {                // 字符串 "3" 由绑定器转成 int 3
}
```

**选型**：配置需要运行期可变（如热更新场景手动 set）→ setter 形态；配置天然不可变、想 final 语义 → record。两者对消费者 yaml 完全一致，可随时互换。

**挂载方式**（01 篇条件的配套，写法实证于 03 篇实战）：

```java
// 自动配置类上：@EnableConfigurationProperties(GreeterProperties.class) —— 声明式启用
// 或 Properties 类本身打 @Component —— 不推荐： starter 应避免让消费者的组件扫描扫到你的类
```

## 4. 配置元数据：让 IDE 补全出现的那块拼图

消费者敲 `demo.greeter.` 能补全出 `prefix/uppercase/retries`，靠的不是注解本身，而是 jar 里的一份**元数据 JSON**：

```text
你的 jar
└── META-INF/spring-configuration-metadata.json
    # 内容形如：{"properties":[{"name":"demo.greeter.prefix","type":"java.lang.String",
    #   "defaultValue":"hello","description":"问候语前缀"}, ...]}
```

**这份 JSON 不要手写**——由 `spring-boot-configuration-processor`（APT 注解处理器，jar 内实证 `ConfigurationMetadataAnnotationProcessor.class`）在**编译你的 Properties 类时自动生成**。接入方式（pom 片段，**需在 starter 模块 pom.xml 添加**）：

```xml
<!-- starter 模块 pom.xml：注解处理器只影响编译期，不进运行时依赖 -->
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-configuration-processor</artifactId>
    <optional>true</optional>   <!-- optional：消费者的 jar 不被传染 -->
</dependency>
```

（maven-compiler-plugin 的 `annotationProcessorPaths` 配置法同样有效；IDE 首次生成后会在 target 的 `META-INF/spring-configuration-metadata.json` 看到产物。）

**元数据加注解打磨**（全部 spring-boot jar 实证存在）：

| 注解 | 打在哪 | 效果 |
|------|--------|------|
| `@NestedConfigurationProperty` | 字段上 | 嵌套对象字段也生成元数据（`demo.greeter.http.timeout` 这类二级键） |
| `@DurationUnit(ChronoUnit.SECONDS)` | `Duration` 字段/参数上 | `timeout: 30` 不写单位时按秒解释（写了 `30s` 则显式单位优先） |

**验证元数据是否生成**（打完 jar 后一条命令）：

```bash
unzip -p your-sdk-spring-boot-autoconfigure.jar META-INF/spring-configuration-metadata.json | head
# 预期输出：一段 JSON，含 "demo.greeter.prefix" 等条目
# 空输出 = processor 没生效：检查 optional 依赖是否加在正确的模块、是否被IDE禁用了注解处理
```

## 5. 绑定行为：本地运行实证

用 00 篇样板工程（`/tmp/sdklab`，最小 Greeter starter）做端到端验证——系统属性注入两条配置，观察绑定结果：

```bash
java -cp "<autoconfigure.jar + spring-boot + spring-context/beans/core/expression/jcl/aop + micrometer-observation/commons + greeter jar + consumer>" App
# App.main 里：System.setProperty("demo.greeter.uppercase", "true");
```

实测输出原文（BindingResult ground truth）：

```text
BEAN=HELLO, FLEX     ← uppercase=true 被 setter 绑定器生效（默认应输出 "hello, flex"）
PROPS=3              ← retries 未配置，字段初始化默认 3 生效
```

**这张表就是绑定语义的实证结论**：

| yaml/系统属性 | 绑定结果 | 说明了什么 |
|---------------|---------|-----------|
| `demo.greeter.uppercase=true` | `isUppercase()==true` | 布尔键名→isXxx 字段自动映射 |
| （retries 不配置） | `getRetries()==3` | setter 形态字段初始化即默认值 |
| （uppercase 配了 true） | 输出大写 | 绑定发生在 Bean 创建前（构造参数注入的是绑好的对象） |

## 6. 工程纪律清单（starter 属性设计四条）

1. **前缀用 `<产品名>` 单段**（如 `demo.greeter`），不要嵌公司域名倒置——键是给人在 yaml 里写的，短而唯一即可；
2. **每个字段都要有默认值或显式必填说明**：setter 形态用字段初始化；record 形态用 `@DefaultValue`；两者都不给 = 消费者漏配就启动失败（绑定器报错）——只有"缺了必炸"的参数才该这样；
3. **默认值同时写进 javadoc**——javadoc 会被 configuration-processor 提取进元数据的 `description`，IDE 提示里直接可见；
4. **不要在 Properties 类里放行为逻辑**——它是纯数据契约；校验放 `@Bean` 方法或 JSR-303 注解（加 validation 依赖后生效）。

## 7. 总结

- `@ConfigurationProperties(prefix)` 把一段 yaml 前缀物化为强类型契约类，`@EnableConfigurationProperties` 在自动配置类上启用；
- 两种形态：setter 类（默认值 = 字段初始化）与 record 构造绑定（`@DefaultValue` 唯一合法之地——`@Target=PARAMETER`，标字段编译报错，本地实证）；
- IDE 补全来自 `spring-boot-configuration-processor` 生成的 `META-INF/spring-configuration-metadata.json`，`optional` 引入不传染消费者；`@NestedConfigurationProperty`/`@DurationUnit` 打磨元数据；
- 绑定行为已端到端实证：配置在 Bean 创建前生效、缺省回落默认值。下一步：03 篇把 01+02 两篇的全部零件装配成一个可发布的 starter。

### 合上书自测

1. setter 形态与 record 形态各自的默认值写在哪？`@DefaultValue` 标在字段上为什么会直接编译报错？（→ §2-3）
2. `ignoreUnknownFields` 与 `ignoreInvalidFields` 的默认值分别是什么？消费者多写一个键、配错一个类型，两种默认下各发生什么？（→ §2）
3. IDE 补全提示来自 jar 里哪个文件？由什么组件在什么阶段生成？为什么依赖要 `optional=true`？（→ §4）
4. `@DurationUnit(ChronoUnit.SECONDS)` 标注后，yaml 写 `9` 和写 `9s` 分别怎么解释？（→ §4；运行实证见 05 篇 §5）
5. Properties 类里写的 javadoc 最终去了哪里、以什么形式被消费者看见？（→ §4）
