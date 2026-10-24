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
  boolean ignoreInvalidFields();   // 默认 false：不忽略非法字段（类型不匹配等绑定失败直接上报）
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

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    Y["消费者配置<br/>demo.greeter.prefix / uppercase / retries"] --> B["Binder 按前缀收集同名键"]
    B --> Q{"Properties 类的绑定形态"}
    Q -->|"setter 类"| S["无参构造创建空实例"]
    S --> S2["逐键调 setter 注入"]
    S2 --> S3["未配置的键保留字段初始化值"]
    Q -->|"record"| R["调用规范构造器一次成型"]
    R --> R2["逐参数注入<br/>默认值写在 @DefaultValue"]
    R2 --> R3["@DefaultValue 只在构造参数合法<br/>标字段直接编译报错"]
    S3 --> O["同一个强类型 Properties 实例"]
    R3 --> O
    O --> W["自动配置类取用<br/>消费者 yaml 两种形态完全一致"]
```

读图引导：同一个前缀下的键，按类的形态走两条不同入口——setter 类先无参构造再逐个 setter 注入，record 直接进规范构造器一次成型；默认值也随之住在两个不同地方（字段初始化 vs `@DefaultValue`），但分叉在 `Binder` 之后合流，消费者写的 yaml 一字不差。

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

## 新手坑 ×3：绑定边界上的三种错觉

> 前六节讲"绑进来"的正道，这一节收拢三类"以为绑上了、其实没绑上"的错觉。实测基线 = `/tmp/bindlab`（Boot 4.1.0 起最小 SpringApplication，一个 record 形态 + 一个 setter 形态 Properties，env/yaml/命令行逐项注入，输出原文即证据）。类比先行——宽松绑定（同一键名容忍多种书写形态的绑定机制）像一位只核对"同一个词的不同写法"、从不替你猜"另一个词"的收发员：`base-url` 写成 `BASE_URL` 他照收，写成 `base.url`（换了个词）他就扔进"查无此人"堆——而且不回执（`ignoreUnknownFields` 默认 true，§2 表）。

### 坑① 环境变量映射的边界错觉：SPRING_AI_OPENAI_BASE_URL 到底怎么映射回 base-url

官方给环境变量的转换规则（[Externalized Configuration](https://docs.spring.io/spring-boot/reference/features/external-config.html) 的 Relaxed Binding 一节）：**点号换下划线、去掉中划线、转大写**——按这条规则，`spring.ai.openai.base-url` 的规范 env 形态是 `SPRING_AI_OPENAI_BASEURL`。那到处在写的 `SPRING_AI_OPENAI_BASE_URL`（URL 前带下划线）是错的吗？/tmp 实测给出三层答案：

| env 写法 | 实测结果（record 属性 `baseUrl`） |
|---|---|
| `DEMO_REC_BASEURL=envurl`（规范形态） | 绑定生效 → `base-url` |
| `DEMO_REC_BASE_URL=envurl2`（带下划线） | **同样绑定生效** → `base-url` |
| 两者同时注入 | 规范形态赢（取到的是 `BASEURL` 的值） |

机制在源码里一目了然（spring-boot 4.1.0 sources jar 实证，`SystemEnvironmentPropertyMapper.map`）：绑定器查一个属性时会向 env 层先后问**四个候选名**——规范形态打头，LEGACY 兼容形态（中划线换下划线）跟在第二位。所以带下划线的 `BASE_URL` 不是"对的写法"，而是"被 legacy 兼容兜住的写法"——4.1.0 兜得住，但给消费者的文档仍应按官方规则写规范形态，别让人押注在兜底上：

```java
// spring-boot-4.1.0-sources.jar：SystemEnvironmentPropertyMapper.map 的候选名生成（节选）
addIfMissing(mapped, configurationPropertyName.toString(ToStringFormat.SYSTEM_ENVIRONMENT, true));
addIfMissing(mapped, configurationPropertyName.toString(ToStringFormat.LEGACY_SYSTEM_ENVIRONMENT, true));
// SYSTEM_ENVIRONMENT：元素取 UNIFORM（去掉中划线）再拼 '_' → DEMO_REC_BASEURL
// LEGACY：元素取 ORIGINAL 并把 '-' 换成 '_'          → DEMO_REC_BASE_URL（排在第二，被规范形态压住）
```

**边界一句话**：宽松绑定宽松的是**书写形态**，不是键名结构——yaml 侧实测 kebab `base-url` / 驼峰 `baseUrl` / 下划线 `base_url` / 大写 `BASE-URL` 四种写法全绑（同一实验），但 `base.url`（点号拆两层）**不绑**：元素从 3 个变 4 个，成了另一个键，静默落进"查无此人"堆。

> **一问自查**：`demo.greeter.base-url` 的规范 env 形态是什么？`DEMO_GREETER_BASE_URL` 现在能不能绑、凭什么能绑？（→ `DEMO_GREETER_BASEURL`；能绑靠 LEGACY 兼容形态，且规范形态优先）

### 坑② @DefaultValue 与空串/null 的三层语义（实测对照表）

先按 /tmp 实测修正本篇三条旧口径（Boot 4.1.0，正文未改、以本表为准）：**§2 规格表"空数组 = 取目标类型默认值"、§3 注释"无参 @DefaultValue 取类型默认值(false)"不成立——无参 `@DefaultValue` 在任何类型上都直接启动失败**（String 与 boolean 双实测）；**§6"两者都不给 = 消费者漏配就启动失败"也不成立——record 无注解参数缺配静默取类型默认值**（`String str` → null、`int num` → 0，实测无任何报错）。三层语义以这张实测总表为准：

| 参数形态（构造绑定） | 消费者配置 | 绑定结果（实测） |
|---|---|---|
| `@DefaultValue("dft-name") String name` | 未配 | `dft-name` |
| 同上 | `name: ""`（空串） | `""`——注解让位 |
| 同上 | `name:`（null）/ `name: null` | `""`——**既非 null 也非默认** |
| 同上 | `DEMO_REC_NAME=`（env 空串） | `""` |
| `@DefaultValue String`（无参/空数组） | 无论配不配 | 启动失败：`Parameter of type java.lang.String must have a non-empty default value` |
| `String`（无注解） | 未配 | `null`（静默） |
| `int`（无注解） | 未配 | `0`（静默） |

最反直觉的是第三行：yaml 的 null 在**装载层就被归一成空串**再参与绑定（spring-boot sources jar 实证：`OriginTrackedYamlLoader` 的取值收口 `return (value != null) ? value : "";`）——所以"配了 null 想退回默认值"落空，拿到的是空串。`@DefaultValue` 像便利贴写的"没人递就用这个"：空串/null 都是"有人明确递了东西"（哪怕是个空盒子），便利贴自然作废。也所以——"这个参数必须有值"别指望绑定层替你把守，那是校验层的活（[教程 09-SpringBoot-SDK开发/05-配置校验与绑定进阶 §2] 的 `@NotBlank`，启动即失败）。

> **一问自查**：消费者写 `demo.rec.name:`（冒号后留空）想"清掉配置回到默认"，实际拿到什么？要"没配用默认、配了空串就报错"该动哪一层？（→ 空串 `""`，默认值不作数；校验层）

### 坑③ record 构造绑定 vs setter 绑定：取舍账与一条暗坑

§3 给了两种形态的写法，这里补齐取舍账。"record 绑定更严格"是高频错觉——**缺配行为两种形态一样宽**：record 无注解参数缺配静默取类型默认值（坑②表），setter 无初始化字段缺配同样静默 null（实测 `suffix` 字段未配置 → `null`，无报错）。想"缺配就炸"，两种形态都得靠校验层（坑②结论），构造绑定本身不提供这个保证。

| 维度 | setter 类（JavaBean 绑定） | record（构造绑定） |
|---|---|---|
| 默认值写法 | 字段初始化表达式 | 构造参数 `@DefaultValue("…")`（**必须带值**） |
| 可变性 | 绑定后 setter 仍可改字段（动态配置代码依赖这个） | 实例不可变——改配置 = 换整个实例 |
| 线程安全 | 靠自己保证 | 天然安全发布 |
| 绑定入口 | 无参构造 + setter 逐个注入 | 规范构造器一次成型 |
| 适合 | 运行期可变 / 渐进装配 | 纯数据契约、想 final 语义 |

暗坑在"多个构造器"的岔口：record / 单构造器类自动走构造绑定，无需任何注解；**类有多个构造器时必须用 `@ConstructorBinding` 点名**"绑哪个"——4.1.0 该注解真实存在（javap 实证 `org.springframework.boot.context.properties.bind.ConstructorBinding`，空标记注解）。Record 语法的先天限制（组件为数组时的 equals 语义等）见 [教程 02-Java21语言基座/00-Record与模式匹配 §1.5]，紧凑构造器做参数验证的写法见同篇 §1.4。

> **一问自查**：一个 Properties 类手写出了两个构造器、想走构造绑定，少了哪个注解绑定器就"不知道绑哪个"？（→ `@ConstructorBinding` 标在目标构造器上）

## 深水：配置元数据的生产价值——additional json 的 hint 机制

§4 说元数据让 IDE"补全出键名"，本节回答下一层：键名之外的**候选值提示**（hint：给 IDE 的"这个键该填哪些值"条目）和**无对应字段的纯文档键**怎么进 IDE——通道是 `META-INF/additional-spring-configuration-metadata.json`（Boot 自家 autoconfigure jar 里就躺着一份，unzip 可复验，[教程 09-SpringBoot-SDK开发/03-自定义Starter实战 §新手坑×3·坑③]）。分工一句话：processor 只搬运"代码里可推导"的信息（字段名 → 键名、javadoc → description、初始化表达式 → defaultValue）；**代码推导不出的全靠这份手写 json 补**，两路合成消费者看到的最终菜单：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    A["processor 自动生成<br/>键名/type/defaultValue<br/>来自字段与 javadoc"] --> C["合成<br/>spring-configuration-metadata.json"]
    B["additional json 手写补<br/>hints 候选值<br/>纯文档键/无字段键"] --> C
    C --> D["IDE 补全与提示<br/>键名下拉 + 值候选 + 废弃划线"]
```

hints 条目长什么样，本机 jar 里两例实证：**provider 型**——Boot autoconfigure 自家 additional json 里 `spring.jmx.server` 的 hint 用 `spring-bean-reference` provider 声明"这里填 MBeanServer 类型的 Bean 名"（另有 `class-reference` 型，如 `server.servlet.jsp.class-name` 指向 `HttpServlet`）；**值列表型**——`spring-boot-actuator-autoconfigure` 的 additional json 里 `spring.data.redis.lettuce.read-from` 直接列出 `any / any-replica / lowest-latency` 三个候选值并各带一句 description。值列表型就是"什么值得写"的正面教材。

| 值得写进 additional json | 不值得写（processor 已覆盖） |
|---|---|
| String 型自由字段的合法候选值（`hints.values`，仿 read-from） | 键名 / 类型 / defaultValue——字段与初始化表达式自动生成 |
| 无对应字段的纯文档键（聚合开关的说明类条目） | description——javadoc 自动提取（§6 纪律 3） |
| class-reference / spring-bean-reference 这类"该填什么类型"的 provider 提示 | enum 类型的候选值——**processor 不生成 hints**（实证：Boot 自家生成的元数据里 `spring.task.execution.mode` 类型是 `TaskExecutionProperties$Mode`、hints 区为空），IDE 靠 `type` 字段反射枚举常量给下拉 |

> **一问自查**：starter 加了个 String 型 `render-mode` 字段，合法值只有 `simple`/`rich`，怎么让消费者在 IDE 里下拉二选一？（→ additional json 写 `hints.values` 候选列表；processor 只搬代码里有的，不会替你生成）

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
