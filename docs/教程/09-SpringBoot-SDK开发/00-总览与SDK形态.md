# 教程 09-SpringBoot-SDK开发：Spring Boot SDK 开发 — 00-总览与 SDK 形态

> **定位**：从零讲清"给 Spring Boot 4.1.0 开发一个 SDK"是什么意思——当你写了一个能力库（比如一个 Greeter、一个短信客户端、一个限流器），如何让别人**引入一个依赖就自动装配好**，而不是读你的 README 手动 new。本篇是这个分类夹的总览：SDK 的三种形态、为什么 starter 要拆两个模块、Boot 4.1 的模块重组要注意什么。**本篇完全自洽**；后续各篇（01-自动配置机制 / 02-ConfigurationProperties 与配置元数据 / 03-自定义 Starter 实战 / 04-条件装配进阶与启动加速 / 05-配置校验与绑定进阶 / 06-可观测与自测 / 07-SpringAI 生态 SDK 化收官 / 08-发布与多项目复用工程）按序递进，也可单独取用，全夹完整地图见 [08 §6]。
>
> **API 口径**：Spring Boot **4.1.0**（本地仓库 jar javap/字节码实证，全部签名见表内标注）；Java 21。
> **读者前置**：会用 Spring Boot 写业务（`@Bean`、`@Configuration`、配置文件），不需要任何"框架开发者"经验。


## 1. 从零说起：SDK 的消费者到底痛在哪

**先定义三个词**（本夹统一口径）：

- **能力库**：你写的、不含 Spring 装配逻辑的纯 Java 库——比如 `Greeter` 类、某个厂商 API 的客户端。它只有"怎么用"（方法签名），没有"怎么装"（谁来 new、参数从哪来）。
- **自动配置**（autoconfigure）：一段 Spring `@Configuration` 代码，回答"怎么装"——声明"当条件满足时，从配置文件读参数、创建这些 Bean"。
- **Starter**：一个**几乎不含代码**的 Maven 依赖，作用是"引入我 = 能力库 + 自动配置 + 所需传递依赖一次到位"。

**没有 starter 时消费者的痛**（每接入一个 SDK 都要经历一遍）：

1. 引入能力库 jar → 自己写 `@Configuration` + `@Bean` 手动装配 → 拷贝 README 里的装配代码（版本升级后可能失效）；
2. 参数硬编码在装配类里 → 换环境要改代码；
3. 不知道还缺哪些传递依赖 → 运行期 `ClassNotFoundException`。

**有了 starter 之后**：消费者加一个依赖、在 `application.yaml` 里写几行参数，启动即得现成 Bean——和你们用的 `spring-boot-starter-data-redis-reactive`（[教程 06-RedisReactive技术/01-SpringBoot整合底座 §1]）是同一条路。**SDK 开发的本质 = 把"手动装配的 README"升级为"自动装配的 jar"**。

## 2. 一个 SDK 的三种形态（选型对比）

| 形态 | 内容 | 消费者体验 | 适用 |
|------|------|-----------|------|
| ① 裸库 | 只有 `Greeter` 等纯 Java 类，零 Spring 依赖 | 手动 new、手动传参 | 通用工具（JSON、加解密），给非 Spring 项目也能用 |
| ② 裸库 + 配置类 | 库 jar + 一个 `@Configuration` 让消费者 `@Import` | 少写装配，但要 `@Import` + 仍然手动引齐依赖 | 公司内部小工具，不对外发布 |
| ③ **Starter（本夹主角）** | `xxx-spring-boot-starter` 一个坐标 → 库 + 自动配置 + 依赖全到位 | 加依赖 → 写 yaml → 直接注入使用 | 一切希望"开箱即用"的 SDK |

**判定口诀**：消费者需要"写代码才能装"的，是①②；消费者"只写 yaml"的，才是③。本夹只做③，但③的内核正是①的裸库——**好 starter 的第一纪律：能力层不依赖 Spring**（03 篇实战贯彻）。

### 2.1 新手第一坑 ×3：starter、裸库、BOM 的三个高频误判

三个坑的共性：**把"谁来定版本、谁来装配"想当然**。每个坑都给一条本机可复验的实证。

**坑① 引了 starter 还手动引底层依赖——版本从此漂移**

starter 的承诺是"能力库 + 自动配置 + 传递依赖一次到位"。有人引了 `spring-boot-starter-webflux` 之后，又"保险起见"手动补一个 `spring-webflux`（还顺手写上版本号）——这一写就把 BOM（Bill of Materials，版本账本）锁好的版本撬开了：starter 拉进来的模块与你手写的版本可能不同源，运行期出现 `NoSuchMethodError` 这类典型漂移症状。

打个比方：starter 是餐厅的**全家桶套餐**，每个单品的价格（版本）由套餐统一定价；手动补的裸依赖是去隔壁柜**单点**——价格不归套餐管，两份账单对不上就是漂移。

**BOM 一把锁口径**：整个工程的版本只在**一个地方**定——`spring-boot-dependencies`。starter 不写 `<version>`、裸依赖也不写，谁写了谁就是漂移源。实证（本机 starter pom 原文——列了一串依赖，**一个版本号都没有**，全部由 BOM 供给）：

```bash
grep '<artifactId>' /Volumes/data/software/maven/repository/org/springframework/boot/spring-boot-starter-webflux/4.1.0/spring-boot-starter-webflux-4.1.0.pom
# 预期输出（原文摘录）：spring-boot-starter / spring-boot-starter-jackson /
#   spring-boot-starter-reactor-netty / spring-boot-reactor / spring-boot-webflux —— 全部无 <version>
```

**什么时候才允许手动引裸依赖**：BOM 没收录的第三方库（如某厂商私有 SDK）——版本由项目自己的 `dependencyManagement` 显式声明这第二把锁管，与 Boot 的锁互不相干，不构成漂移。

**坑② 把裸库当框架用——"为什么我的 Bean 没被管理"**

引了一个纯 Java 库（比如某厂商客户端 jar），习惯性 `@Autowired` 它——容器里根本没有这个 Bean。**没有自动配置的库不会自己进容器**，这是"库"与"starter"的分水岭（§2 判定口诀的另一种问法）。

| 症状 | 真相 | 对策 |
|------|------|------|
| `@Autowired` 报 `NoSuchBeanDefinitionException` | jar 里没有自动配置，没人替你 new | 自己写 `@Configuration` + `@Bean`（形态②），或换官方 starter |
| 以为"加了依赖 = 有 Bean" | Bean 只有两个来源：组件扫描（你的包）+ 自动配置（SPI 报名文件） | 装配机制全解见 01 篇 §1/§2 |

**一分钟判定法**——jar 里有没有"报名文件"：

```bash
jar tf 某三方库.jar | grep 'AutoConfiguration.imports'
# 有输出 → 它带自动配置（starter 或含自动配置的库）；无输出 → 裸库，自己装配
```

**坑③ spring-boot-starter-parent 不是唯一的 BOM 入口**

Maven 的 `<parent>` **只能有一个**。公司工程常要挂自家 parent（统一公司级依赖治理），starter-parent 的位置被占了——此时 Boot 的版本管理并不丢：把 `spring-boot-dependencies` 以 `scope=import` 方式引进 `dependencyManagement`：

```xml
<!-- 概念代码：自有 parent 占位时接入 Boot BOM 的标准写法（需按项目实际放置） -->
<dependencyManagement>
  <dependencies>
    <dependency>
      <groupId>org.springframework.boot</groupId>
      <artifactId>spring-boot-dependencies</artifactId>
      <version>4.1.0</version>
      <type>pom</type>
      <scope>import</scope>   <!-- import = 只抄目录不认爹：版本锁进来，parent 链不带进来 -->
    </dependency>
  </dependencies>
</dependencyManagement>
```

打个比方：`<parent>` 是**入赘**（改姓，一生只能入一家门）；`scope=import` 是**抄目录**（把对方全部版本号抄进自己的账本，姓不改）。两种姿势拿到的是同一把锁——本机实证，starter-parent 的 pom 里 `<parent>` 正是 `spring-boot-dependencies`：

```bash
grep -B2 -A3 'spring-boot-dependencies' \
  /Volumes/data/software/maven/repository/org/springframework/boot/spring-boot-starter-parent/4.1.0/spring-boot-starter-parent-4.1.0.pom
# 预期输出（原文）：<parent> … <artifactId>spring-boot-dependencies</artifactId> <version>4.1.0</version>
```

本仓库根的 `pom.xml` 就是双轨活例：`<parent>` 用 starter-parent，`spring-ai-bom` 走 import——两把锁并存互不干扰。**防坑细则**：import 进来的 BOM **不参与**属性继承与插件管理——那是 parent 独有的福利；"自有 parent + import BOM"的工程里，编译插件版本、Java 版本属性等要自己显式声明，不能指望 starter-parent 代管。

> **一问自查**：三个坑的共同判据是什么？（→ 版本只有一个定义处；装配只有两条来源；BOM 入口有两种姿势但锁只有一把）

### 2.2 SDK 形态四象限：接入姿势与心智模型

§2 的三种形态是"你开发 SDK 的视角"；反过来看**消费者的世界**，一切 Java 能力件按"装配的活谁干"分成四类，接入姿势完全不同：

| 象限 | 代表物 | 消费者接入姿势 | 心智模型 | 装配的活谁干 | 典型误用 |
|------|--------|---------------|---------|-------------|---------|
| 框架本体 | spring-context、spring-webflux | 自己写 `@Configuration` 装配核心件 | **零件库**：散件自己组装 | 你自己 | 以为框架会替你 new 业务 Bean |
| Starter | spring-boot-starter-webflux、spring-ai-starter-model-openai | 加依赖 → 写 yaml → 注入即用 | **整机**：插电就用 | SDK 作者（自动配置） | 手动补底层依赖（坑①） |
| 纯库 | Jackson 等工具库 | 直接 `new` / 静态方法 | **工具箱**：拿起来就用 | 没人（无容器概念） | `@Autowired` 它（坑②） |
| CLI 工具 | mvn、jbang、ollama | 命令行、进程外调用 | **隔壁车间**：隔墙喊话 | 工具自身进程 | 想在代码里"注入"它 |

判据一句话：问**"new 这个对象的活最后归谁"**——归你 = 零件库/工具箱；归 SDK 作者（条件评估后自动注册）= 整机；归另一个进程 = 隔壁车间。本夹的目标：把你写的能力从"工具箱/零件库"升级成"整机"（形态③）。

> 消费者最幸福的时刻，是在 [教程 03-WebFlux与响应式编程/00-WebFlux从零入门 §2] 里引一个 `spring-boot-starter-webflux` 就拥有整套响应式 Web——那一刻他消费的正是"整机"象限；背后的装配机制，就是 01 篇的主角。

> **一问自查**：拿到一个陌生依赖，用哪一句话快速定它的象限？（→ new 的活归谁）

## 3. 双模块结构：为什么 starter 要拆两个 jar

业界惯例（Spring 官方自家的 starter 也这么拆）：

```text
mything-spring-boot/                 ← 仓库根
├── mything-spring-boot-autoconfigure/   自动配置模块：@AutoConfiguration 类 + Properties + 条件注解
│   # 依赖 spring-boot-autoconfigure，编译期可见"怎么装"的全部逻辑
└── mything-spring-boot-starter/         starter 模块：几乎只有 pom——聚合能力库 + autoconfigure + 传递依赖
    # 依赖上面那个 autoconfigure 模块，消费者只引这一个坐标
```

**为什么拆，三个理由**：

1. **职责隔离**：autoconfigure 模块是"怎么装"，starter 模块是"引什么"。改装配逻辑发版，starter 的依赖坐标纹丝不动。
2. **依赖方向干净**：能力库（裸库）不依赖 Spring；autoconfigure 依赖 spring-boot-autoconfigure；starter 只做聚合——消费者能 `optional`/`exclusion` 掉任何一块而不炸。
3. **可被别家聚合**：别人的 starter 可以只引你的 autoconfigure 做二次定制，不必连带你的依赖清单。

**最小可行简化**：学习或内部项目里，允许把两类内容合并成一个模块（本夹 03 篇实战为了能跑通就用单模块），但**目录与 jar 内布局仍按双模块的心智组织**，以后拆分零成本。

## 4. Boot 4.1 模块重组：老资料失效的高发区

Spring Boot 4.x 把 3.x 的"巨型 jar"拆成了细粒度模块（本地仓库 `org/springframework/boot/` 实测目录）：`spring-boot-web`、`spring-boot-webmvc`、`spring-boot-reactor`、`spring-boot-restclient`、`spring-boot-sql`、`spring-boot-security`、`spring-boot-tomcat`、`spring-boot-validation`……starter 也随之细化（`spring-boot-starter-webclient`、`spring-boot-starter-tomcat` 等都是 4.x 新面孔）。

**但对 SDK 开发者真正要紧的三个坐标没有变**（jar tf 实证）：

| 你要的 | 4.1.0 里的位置 | 实证 |
|---|---|---|
| 自动配置注解（`@AutoConfiguration`、`@ConditionalOnXXX`、`@EnableAutoConfiguration`、`@SpringBootApplication`） | `spring-boot-autoconfigure` | `jar tf` 见 `org/springframework/boot/autoconfigure/AutoConfiguration.class` 等 |
| 属性绑定（`@ConfigurationProperties`、`@DefaultValue`、`@NestedConfigurationProperty`） | `spring-boot`（核心 jar） | `javap` 逐一验证签名（02 篇表） |
| 配置元数据生成器 | `spring-boot-configuration-processor` | jar 内实证 `ConfigurationMetadataAnnotationProcessor.class`（02 篇） |

> **防坑**：网上 3.x 教程里"spring-boot-autoconfigure 里有几百个 XxxAutoConfiguration"的说法仍成立；但若教程告诉你"某个类在 spring-boot jar 的 `org.springframework.boot.web...` 包下"，4.x 里要先用 `jar tf` 重新定位——本夹所有类名均已对本地 4.1.0 jar 重新定位过。

## 5. 全链路机制一张图（后三篇分别下钻）

启动一个引了 starter 的应用时，从"一个依赖"到"容器里的 Bean"是这样走完的：

```mermaid
sequenceDiagram
    participant C as 消费者应用启动
    participant S as @SpringBootApplication<br/>(含@EnableAutoConfiguration)
    participant Sel as AutoConfigurationImportSelector<br/>(DeferredImportSelector)
    participant SPI as 各 jar 内<br/>META-INF/spring/…AutoConfiguration.imports
    participant Cond as @ConditionalOn* 条件评估
    participant CTX as Spring 容器

    C->>S: SpringApplication.run()
    S->>Sel: 触发自动配置导入（普通@Configuration之后才跑）
    Sel->>SPI: 读所有 jar 的 imports 文件（SPI 约定）
    SPI-->>Sel: 候选自动配置类全名单
    Sel->>Cond: 逐类评估条件（Class 在不在/属性有没有/Bean 缺不缺）
    Cond-->>Sel: 通过者名单（被排除者进 ConditionEvaluationReport）
    Sel-->>CTX: 注册通过的自动配置类
    CTX->>CTX: 执行其中 @Bean 方法<br/>（如 new Greeter(properties)）
    C->>CTX: 消费者 @Autowired 直接拿到 Bean
```

- **SPI 文件与加载**（→ 01 篇 §2）：`META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports`，一行一个全限定类名；
- **条件注解**（→ 01 篇 §4）：`@ConditionalOnClass/OnMissingBean/OnProperty…`，决定"装不装"；
- **属性绑定**（→ 02 篇）：`@ConfigurationProperties` 把 yaml 的 `demo.greeter.*` 绑进 `GreeterProperties`；
- **实战串联**（→ 03 篇）：从零做一个 Greeter starter 并端到端跑通。

## 6. 本夹阅读地图

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    A["00-总览与SDK形态<br/>（本篇：三种形态/双模块/Boot4.1重组）"]
    B["01-自动配置机制<br/>@AutoConfiguration + imports SPI<br/>+ @ConditionalOn* 全家 + 排序排除与调试"]
    C["02-ConfigurationProperties<br/>与配置元数据<br/>setter形态/record绑定/@DefaultValue坑/IDE提示"]
    D["03-自定义Starter实战<br/>Greeter 从零到端到端跑通<br/>（打包/消费/三态验证/发布纪律）"]
    A --> B
    A --> C
    B --> D
    C --> D
```

## 7. 本篇可以立刻做的验证（不写一行 Java）

所有"机制类存在性"的结论，你现在就可以对着本地仓库复验：

```bash
# ① 自动配置注解都在 spring-boot-autoconfigure 里（不在 spring-boot）
ls /Volumes/data/software/maven/repository/org/springframework/boot/spring-boot-autoconfigure/4.1.0/
# 预期输出：spring-boot-autoconfigure-4.1.0.jar

# ② 看 Boot 自家 imports 文件长什么样（前 5 行）
unzip -p /Volumes/data/software/maven/repository/org/springframework/boot/spring-boot-autoconfigure/4.1.0/spring-boot-autoconfigure-4.1.0.jar \
  META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports | head -5
# 预期输出（原文摘录）：
# org.springframework.boot.autoconfigure.admin.SpringApplicationAdminJmxAutoConfiguration
# org.springframework.boot.autoconfigure.aop.AopAutoConfiguration
# org.springframework.boot.autoconfigure.availability.ApplicationAvailabilityAutoConfiguration
# org.springframework.boot.autoconfigure.context.ConfigurationPropertiesAutoConfiguration
# org.springframework.boot.autoconfigure.context.LifecycleAutoConfiguration

# ③ 确认 @AutoConfiguration 的真实签名
javap -classpath /Volumes/data/software/maven/repository/org/springframework/boot/spring-boot-autoconfigure/4.1.0/spring-boot-autoconfigure-4.1.0.jar \
  org.springframework.boot.autoconfigure.AutoConfiguration
```

失败排查：路径里的仓库名以你本机 `settings.xml` 的 `localRepository` 为准（本机是自定义路径，见 01 篇同款命令）；`unzip` 输出为空说明 jar 版本不对——先 `jar tf` 确认版本目录。

## 8. 总结

- SDK 开发 = 能力库（不依赖 Spring）+ 自动配置（怎么装）+ starter（引什么），三者拆开、方向单向；
- starter 的消费者体验是"加依赖 → 写 yaml → 注入即用"，判定一条：**能不能只写 yaml**；
- Boot 4.1 模块细分化，但 SDK 三坐标（autoconfigure / spring-boot / configuration-processor）未变，一切类名以 `jar tf` + `javap` 本地实证为准；
- 全链路 = imports SPI → 条件评估 → Bean 注册，接下来两篇分别拆开这两个环节，03 篇动手串起来。

### 合上书自测

1. 三种 SDK 形态的判定口诀是什么？消费者"只写 yaml"对应哪一种？（→ §2）
2. starter 为什么要拆 autoconfigure 与 starter 两个模块？学习态单模块合并时，靠什么心智保证以后拆分零成本？（→ §3）
3. `@AutoConfiguration`、`@ConfigurationProperties`、配置元数据生成器在 Boot 4.1 里各住在哪个 jar？（→ §4）
4. 自动配置类为什么不走组件扫描？它靠什么文件被找到、文件路径逐字是什么？（→ §5）
5. "做一个 starter"的最小闭环是哪两样东西？（→ §5）
6. 引了 starter 后又手动补写 `spring-webflux` 并带版本号，埋下什么隐患？BOM 一把锁口径是什么？（→ §2.1 坑①）
7. 自有公司 parent 占了 `<parent>` 位置时，Boot 版本管理怎么接进来？`<parent>` 与 `scope=import` 的分工差别是什么？（→ §2.1 坑③）
8. 四象限的判据一句话是什么？"加依赖即用"的 starter 属于哪个象限、装配的活归谁？（→ §2.2）
