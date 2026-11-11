# 教程 06-RedisReactive技术：Redis Reactive 技术 — 01-SpringBoot整合底座

> **定位**：学任何 Redis API 之前，先回答"整合层"的问题——往 pom 加一行 starter 之后，**Boot 到底替你装配了什么**、`spring.data.redis.*` 能配什么、连接形态从单机换到哨兵/集群要不要改代码、一个应用接两个 Redis 怎么接、健康监控从哪来——以及**底座的边界**（模板层不提供什么，这决定了后面好几篇的技术选型）。全部内容基于本地 jar 实证（spring-boot-data-redis 4.1.0），含一个重要发现：**Boot 4.x 把 Redis 自动配置拆成了独立模块 `spring-boot-data-redis`，配置类从 `RedisProperties` 改名 `DataRedisProperties`**——旧教程的类名引用全部失效。**前置**：[00-总览与环境搭建]。
>
> **API 口径**：spring-boot-data-redis 4.1.0 / spring-data-redis 4.1.0，javap / jar tf 实证逐条标注。


## 1. starter 背后的三层接力

往 pom 里加一行 `spring-boot-starter-data-redis-reactive`，应用里就能注入 `ReactiveStringRedisTemplate`——这背后是三层接力：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    S["starter 依赖<br/>spring-boot-starter-data-redis-reactive"] --> M["①模块层：spring-boot-data-redis<br/>（Boot 4.x 独立模块，自动配置全在这）"]
    M --> A["②自动配置：条件化装配<br/>DataRedisReactiveAutoConfiguration<br/>→ 产出 ReactiveRedisTemplate 等四个 Bean"]
    M --> P["③属性绑定：DataRedisProperties<br/>→ 前缀 spring.data.redis.* 全部配置项"]
    A --> APP["你的应用：构造器注入即用"]
    P --> A
```

**4.x 版本变更实证**（jar tf 逐个确认，写代码/查旧教程前先对照）：

| | Boot 3.x（旧教程写的） | Boot 4.1（本仓实证） |
|---|---|---|
| 自动配置所在模块 | spring-boot-autoconfigure | **spring-boot-data-redis**（独立模块） |
| 配置属性类 | `RedisProperties` | **`DataRedisProperties`**（包 `org.springframework.boot.data.redis.autoconfigure`） |
| 自动配置类 | `RedisAutoConfiguration` / `RedisReactiveAutoConfiguration` | **`DataRedisAutoConfiguration` / `DataRedisReactiveAutoConfiguration`** |
| 连接工厂配置 | `LettuceConnectionConfiguration` | 同名保留（`DataRedisConnectionConfiguration` 之下） |

旧教程里 `RedisProperties` 的引用在 4.1.0 的 jar 里找不到类——定位思路与 11 篇 `@Indexed` 案例一致：**先 jar tf 本地仓库，再信文档**。

## 2. 自动装配产出的四个 Bean（javap 实证）

两个自动配置类的方法签名，就是 Boot 给你的全部"现成 Bean"：

```java
// 实证签名（DataRedisReactiveAutoConfiguration——响应式侧，本系列的主角）：
// ReactiveRedisTemplate<Object,Object> reactiveRedisTemplate(
//         ReactiveRedisConnectionFactory factory, ResourceLoader loader)   // 默认 JDK 序列化
// ReactiveStringRedisTemplate reactiveStringRedisTemplate(
//         ReactiveRedisConnectionFactory factory)                          // String 序列化（00 篇首选）
// 实证签名（DataRedisAutoConfiguration——阻塞侧，与响应式并存）：
// RedisTemplate<Object,Object> redisTemplate(RedisConnectionFactory)
// StringRedisTemplate stringRedisTemplate(RedisConnectionFactory)
```

四个 Bean 全部按 **`@ConditionalOnMissingBean` 语义装配**（Boot 核心契约）：容器里没有同类型 Bean 才装配——**你自定义一个 `ReactiveRedisTemplate` Bean，默认的就自动让位**。这条契约是整个"整合自定义"的基础：§6 的第二实例工厂、11 篇的仓储、任何序列化定制，都是在这个契约上**覆盖**默认装配，而不是对抗它。

**连接工厂只配一个**：classpath 有 Lettuce 时，`LettuceConnectionConfiguration` 按 `DataRedisProperties` 装配出 `ReactiveRedisConnectionFactory`——四个模板 Bean 都注入它。**换连接形态（哨兵/集群）只改 yaml，不改任何 Java 代码**（§5）。

## 3. 底座的边界：响应式模板层没有事务

这是选型级的重要实证（javap 逐个确认）：**响应式栈的模板层（`ReactiveRedisTemplate`）与连接底座（`ReactiveRedisConnection`）都没有 MULTI/EXEC/WATCH 的对应方法**——Redis 事务编组在响应式 API 里没有落点。

后果：需要"**原子地组合多条命令**"（判+写、判+删、多命令同生共死）时，唯一正路是 **Lua 脚本**——`redis.execute(RedisScript, keys, args)` 把脚本整体发到服务端单线程执行，天然原子。这条边界决定了：

- 06 篇分布式锁的"加锁+设过期""校验+删除"全用 Lua；
- 09 篇令牌桶限流的一次扣减是 Lua；
- 05 篇给出 Lua 在响应式栈的完整写法（脚本加载、序列化、返回值映射）。

知道底座"不提供什么"和知道它"提供什么"同样重要——不会再去找不存在的 `reactiveTemplate.multi()`。

## 4. 配置项：常用八项 + 查表口径

配置类 `DataRedisProperties`（前缀 `spring.data.redis`）的字段即配置项。日常真正会动的就八项：

| 配置项 | 默认 | 说明 |
|------|------|------|
| `host` / `port` | localhost / 6379 | 单机直连地址（与 `url` 二选一） |
| `password` | — | 密码（生产走 `${ENV_VAR}` 占位符，不落明文） |
| `database` | 0 | 逻辑库编号（注意：不是隔离手段，见 16 篇） |
| `timeout` | — | **命令超时**——不配则无限等，08 篇韧性三件套之一，建议显式配 |
| `connect-timeout` | — | 建连超时 |
| `url` | — | 一条 URL 带全连接信息（redis://:pass@host:port/db） |
| `sentinel.*` / `cluster.*` | — | 哨兵/集群拓扑（§5），平时留空 |
| `lettuce.pool.*` | — | 连接池参数（默认**共享连接不池化**，15 篇深化专题展开） |

上表的**键名与字段类型**（javap + sources 实证 `DataRedisProperties`；yaml 键名 = 字段名的中划线形式，`Duration` 型字段 yaml 直接写 `2s`/`500ms` 字面量）：

| 配置项（`spring.data.redis.*`） | 类型 | 默认 |
|---|---|---|
| `host` / `port` | `String` / `int` | `"localhost"` / `6379`（sources 字段初始化值实证） |
| `database` | `int` | `0` |
| `username` / `password` / `client-name` | `String` | — |
| `url` | `String` | — |
| `timeout` / `connect-timeout` | `java.time.Duration` | —（`timeout` 未配时命令超时落 Lettuce 默认 60s，08 篇 §3 展开） |
| `sentinel.*` / `cluster.*` / `masterreplica.*` / `ssl.*` | 嵌套配置类（`Sentinel` / `Cluster` / `Masterreplica` / `Ssl`） | — |
| `lettuce.shutdown-timeout` / `lettuce.pool.*` | `java.time.Duration` / `Pool` 嵌套类 | 15 篇展开 |

其余字段（`ssl`/`client-name`/`cluster.refresh` 等）以本地实证为准：`javap -classpath spring-boot-data-redis-4.1.0.jar org.springframework.boot.data.redis.autoconfigure.DataRedisProperties`——网上教程罗列的键名，对不上的都是别的版本的东西。

**对照你盘上的真实配置**（[00 篇 §2.3] 的 application-test20.yaml）：

```yaml
# src/test/resources/application-test20.yaml —— redis 段
spring:
  data:
    redis:
      host: ${REDIS_HOST}
      password: root
      port: 6379
```

学习环境三项够用；建议从 08 篇开始补 `timeout`。

## 5. 连接形态：单机 / 哨兵 / 集群，只改 yaml

连接工厂按 Properties 里**哪一组字段有值**自动选形态（`DataRedisConnectionDetails` 实证含 Standalone/Sentinel/Cluster/MasterReplica 四形态）。单机就是 §4 的 host/port；另两种形态的存在价值在于**代码零改动**：

```yaml
# 形态二：哨兵（高可用主从——主节点挂了自动跟随新主）
spring:
  data:
    redis:
      sentinel:
        master: mymaster                          # 哨兵配置里的 master 名
        nodes: sentinel-1:26379,sentinel-2:26379  # 哨兵节点列表（不是 Redis 数据节点）
      password: ${REDIS_PASSWORD}                 # 数据节点密码
# 形态三：集群（分片——key 按 slot 分布到不同节点）
spring:
  data:
    redis:
      cluster:
        nodes: node1:6379,node2:6379,node3:6379
        max-redirects: 2                          # MOVED 重定向跟随上限
```

**切形态不动代码的对价**：集群/哨兵下"多 key 命令需同槽（hash tag）"从建议变硬约束——key 设计做对了（00 篇 §4 前缀分域），换形态就是纯配置动作。拓扑怎么选、容量怎么算 → 16 篇上生产最小集。

## 6. 一个应用接两个 Redis：手动 Bean 的标准姿势

`spring.data.redis` 只有一套——**自动配置管不了第二个实例**（比如缓存实例与台账实例分部署、淘汰策略不同）。标准做法：每加一个实例 = **一对手动 Bean（工厂 + 模板）+ 一个语义名**：

```java
// src/test/java/test/test20/config/LedgerRedisConfig.java（装配示意：学习环境没有第二实例，
// 不要求跑通；核心是看"第二实例的全部零件都是手动给的"这件事）
package test.test20.config;

import java.time.Duration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;

@Configuration
public class LedgerRedisConfig {

    // 第二实例的连接工厂：spring.data.redis.* 只指向主实例，第二实例只能编程式定义
    @Bean
    public LettuceConnectionFactory ledgerConnectionFactory() {
        RedisStandaloneConfiguration config =
                new RedisStandaloneConfiguration("ledger-redis.internal", 6379);
        config.setDatabase(1);
        // 独立 commandTimeout：两个实例故障隔离——台账实例抖 2 秒，不拖垮主实例的调用方
        LettuceClientConfiguration client = LettuceClientConfiguration.builder()
                .commandTimeout(Duration.ofSeconds(2))
                .build();
        return new LettuceConnectionFactory(config, client);
    }

    // 模板绑定指定工厂：调用方注入时 @Qualifier("ledgerRedisTemplate") 指名，两个 Redis 的使用处一眼可辨
    @Bean
    public ReactiveStringRedisTemplate ledgerRedisTemplate(
            LettuceConnectionFactory ledgerConnectionFactory) {
        return new ReactiveStringRedisTemplate(ledgerConnectionFactory);
    }
}
```

**判断口径**：默认自动装配服务"主实例"；第二实例起全部走标准 Bean 定义。实例多了按 16 篇口径分实例部署（缓存可淘汰、台账 noeviction），不要靠 database 编号硬挤一个实例。

## 7. 健康监控：health 端点里的 redis 分项

实证（spring-boot-data-redis 的 `health` 包）：`DataRedisReactiveHealthIndicator` 及其自动配置**已在 starter 内**——你的 pom 已有 actuator，health 端点自动多一个 `redis` 分项：

```bash
# 先 IDE 跑起 ApplicationTest20（8081 端口），再：
curl -s "localhost:8081/actuator/health" | grep -o '"redis":"[A-Z]*"'
# 预期输出："redis":"UP"（Redis 不可达时变 DOWN）
```

它做的事就是定期执行一条探活命令。**DOWN 与降级的分工**：health DOWN 是"外部探针可见的故障态"（触发告警），降级是"故障期间的业务行为"（保住可用性）——08 篇韧性三件套的观测出口。

## 8. 在 Spring AI Agent 系统里的落点

Agent 系统的状态后端（会话、配额、事件留底、缓存）几乎都压在 Redis 上，而这一切的第一层就是本篇：**starter 进来、模板注入、yaml 指向、health 兜底**。后续 02-14 篇的每个能力组件，都长在这层底座上。Agent 完整架构视角 → [教程 05-SpringAI核心机制]、[项目 05-对话机器人平台]（管控分离下的 Redis 角色分工）。

## 9. 回归验证

| # | 核对项 | 判据 |
|---|--------|------|
| 1 | starter 背后的三层说得全 | starter → spring-boot-data-redis 自动配置 → 属性绑定（§1 图） |
| 2 | 4.x 类名变更说得出 | RedisProperties → DataRedisProperties；autoconfigure 拆出独立模块（§1 表） |
| 3 | 四个现成 Bean 与覆盖契约 | reactive 对 + 阻塞对；@ConditionalOnMissingBean——覆盖而非对抗（§2） |
| 4 | 底座边界 | 响应式无 MULTI/EXEC/WATCH，原子组合只有 Lua（§3） |
| 5 | 换连接形态的动作量 | 只改 yaml；多 key 命令在同槽约束下靠 key 设计（§5） |
| 6 | 第二实例的标准姿势 | 一实例一对手动 Bean（工厂+模板）+ @Qualifier（§6） |

**延伸阅读**：模板与序列化定制 → [教程 06-RedisReactive技术/00-总览与环境搭建] §2；超时与韧性的消费端 → [教程 06-RedisReactive技术/08-线程模型与韧性]；连接池与独立工厂的机制细节 → [教程 06-RedisReactive技术/15-深化专题（选读）：连接·脚本·信号量]；上生产的配置基线与监控 → [教程 06-RedisReactive技术/16-上生产最小集]。

## 10. 合上书自测

1. starter 自动装配给了哪几个核心 Bean？自己再 new 一个 `ReactiveRedisTemplate` 会发生什么（→ §2）？
2. 健康检查的 redis 分项从哪来？连接池配错时它报 up 还是 down——这个判据为什么不可靠（→ §7）？
3. 超时与韧性三件套（connect/read/command timeout）分别拦在哪一段路上？只配一个够吗（→ §5 与 08 篇分工）？

## 11. 深水区：新手坑三则——"以为配好了"的整合层

三坑共性：**应用正常启动、无异常日志**，坑全都藏在第一条命令之后。

### 11.1 坑①：Lettuce 惰性建连——"启动很快"不等于"连得上"

术语白话：**惰性（lazy）= 用到才做**。`LettuceConnectionFactory` 在启动阶段**只造零件、不拨号**——sources jar 逐行实证：`afterPropertiesSet()` 只调 `start()`（LettuceConnectionFactory.java 行 992-997）；`start()` 里只 `createClient()` + `createConnectionProvider()`——创建的是 client 对象和连接提供器两个**零件**，一个 socket 都没碰（行 922-936）。真正的建连在**第一条命令**：共享连接包装类 `SharedConnection.getConnection()` 的核心就三行——`if (this.connection == null) { this.connection = getNativeConnection(); }`（行 1574-1590，锁内惰性创建）。

后果：`REDIS_HOST` 配错、防火墙拦了 6379，**应用照常启动、日志干净**——直到第一条 Redis 命令（或第一次 health 探测）才炸 `RedisConnectionFailureException`。新手在这条报错前的"启动成功"假象里能白耗半小时，因为它长得像"代码写对了但 Redis 端抽风"。

**健康检查就是给惰性补的显式验证口**（§7 的深一层真意）：`DataRedisReactiveHealthIndicator.doHealthCheck` 的 sources 实证——拿 `connectionFactory.getReactiveConnection()`、跑真命令（集群走 `clusterGetClusterInfo()`，单机走 `serverCommands().info("server")`）、完事 `connection.closeLater()`。**它是真网络往返，不是读缓存的状态位**。所以判据一句话：**起服务后第一件事 `curl /actuator/health` 看 redis 分项**（§7 的命令），k8s 存活探针同理——它替你把"惰性"翻译成"启动即验证"。08 篇把超时配上的前提下（Lettuce 拨号前的等待也受 `connect-timeout` 约束），这条探活 1 秒内给结论。

**类比**：启动阶段的连接工厂只印了名片（client 对象），没拨号；第一条命令才拨号——你听到"启动成功"的提示音时，对方号码是空号这事还没人知道。

> **节末自查一问**：为什么"应用启动成功"不能作为"Redis 连通"的证据？哪条命令能在启动后 1 秒内补上这个证据（→ §7 curl）？

### 11.2 坑②：序列化器配错的两面——读写不对称的静默乱码

§2 说过自动装配的 `ReactiveRedisTemplate<Object,Object>` 默认 JDK 序列化。自建模板时坑换了个形态：**写和读用了两把不同的翻译官**。最常见两种配法（都是能编译、能跑通、看起来正常的）：

- **面一（key 级丢数据）**：自建模板时 key/value 给了不同家族的序列化器——`RedisSerializationContext.newSerializationContext().key(RedisSerializer.string()).value(RedisSerializer.java()).build()`（两个静态工厂均 javap 实证）。Redis 的 key 也要过序列化器（00 篇 §2.6 的字节观），key 一旦 JDK 序列化，`redis-cli` 里就是 `\xac\xed` 乱码 key，同一逻辑 key 在读写两侧字节不一致 → 安静 null。
- **面二（value 级炸读）**：写入用 A 模板（String 翻译官），读回用 B 模板（JDK 翻译官）拿 JDK 反序列化器去解字符串字节 → 反序列化异常；反过来 JDK 写入 String 读 → 乱码字符串。00 篇 §2.6 已把字节层讲透——**本坑是它的"配"字面**：不是拿错现成 Bean，是自己拼 `RedisSerializationContext` 时拼散了架。

判据一句话：**读写两端必须同一把模板实例；一把模板里 key 与 value 的序列化器必须同一家族**（要么全 String，要么全 JSON，要么显式知道自己在混搭）。`@ConditionalOnMissingBean` 契约（§2）在这里第二次生效：你自定义了模板 Bean，默认的就让位——调用方一旦有人注入了你没打算给的类型，不对称就发生了。02 篇 §2 坑②（value 用 JDK 序列化的膨胀与改类炸）与 11 篇仓储（注解驱动的另一套序列化体系）是这条坑的另外两个面。

> **节末自查一问**：为什么序列化器配错"第一次写入成功、第二次读回才炸"（→ 写永远成功——翻译官只管把字节发出去；炸在读，因为读要按另一边的字典往回翻）？

### 11.3 坑③：共享原生连接——它同时是"省连接的功臣"和"泄漏现场的主角"

Lettuce 默认**全应用共享一条原生连接**跑所有普通命令（javap 实证 `LettuceConnectionFactory.getShareNativeConnection()/setShareNativeConnection(boolean)`；sources 实证 `getSharedConnection()` 的条件就是 `shareNativeConnection && !isClusterAware()`，响应式侧 `getSharedReactiveConnection()` 同判据）。这正是 00 篇 §1 说的"一条连接多路复用"的落点：连接是共享的，命令各走各的应答。

坑有两侧。**泄漏侧**：把"创建连接工厂"当成普通对象在循环里/每请求里 `new LettuceConnectionFactory()`——每个工厂各持一套 client + 连接，且工厂是 `SmartLifecycle`（javap 实证），不走到 `destroy()` 生命周期就没人回收。判据：**工厂是单例长命对象，模板跟工厂走，整个应用"一个 Redis 一个工厂"**（§6 第二实例的姿势也是一实例一工厂，不是一请求一工厂）。**独占侧**：共享连接只服务普通命令；**订阅（Pub/Sub）必须独占一条专用连接**——这是 Lettuce 协议层的硬约束（订阅态的连接不能跑普通命令），05 篇 §2 坑 2 已实证过订阅的专用连接、§3.1 实证过 `listenTo` 的容器在流终止时销毁专用连接——泄漏变体就是"自己拿到订阅流却不 dispose，专用连接永不归还"。15 篇 §1.1 讲的是同一机制的"什么时候共享不够用"。

**类比**：共享原生连接 = 公司一部总机大家轮流打（接线员能同时应答多路）；订阅 = 开电话会议——会议期间这条线路被锁定，别人再拨占不进来；散会不挂机（不 dispose），这条线就永远占着。

> **节末自查一问**：为什么"每次操作 new 一个模板/工厂"是泄漏而"全应用共享一条原生连接"不是（→ 前者无人调用生命周期回收；后者是单例长命对象的复用，命令级共享不独占）？

## 12. 企业级应用场景

正文讲的是"底座长什么样"，这一节讲"底座在行业现场被怎么用、哪里会卡"。先按行业扫一遍速查表，再展开 7 个重点场景——每个场景配一个自包含的 `@Test` demo，全部只依赖本篇已讲过的整合层能力（自动装配、连接工厂、配置绑定、health 探活），**场景 demo 零新工程**：归属 test20 统一实验工程的本篇场景类 `Test02`，跑法照 00 篇 §2.4 同款（IDE 点方法旁绿三角，或 `mvn test -Dtest=Test02`）；每个方法可独立追加、独立运行，写出的 key 一律 `demo.redis:scn:` 前缀并在方法内清理。

> **类名说明**：夹内惯例是"每篇一个 `TestNN`（篇号对齐）"——01 篇本应是 `Test01`，但 02 篇的动手基线沿用历史类名 `Test01.java`（其 test01-test05 已被五种结构 demo 占用）。17 篇共用同一个 test20 工程，类名撞车会方法号冲突，所以本篇场景类取夹内未占用的 **`Test02`**（方法号 test01-test07 从 01 起算，与 02 篇的 `Test01` 互不干扰）。

| 行业域 | 行业现场 | 底座层卡点 | 本篇落点 |
|--------|---------|-----------|---------|
| 电商 | 大促秒杀：购物车与库存预扣压缓存实例，订单流水压台账实例 | `spring.data.redis` 只有一套——第二个实例自动装配管不了 | §6 手动 Bean；场景 12.3 |
| 支付 | 支付对账流水禁止淘汰，热点商户缓存随时可丢 | 缓存与台账的淘汰策略互斥，必须分实例部署 | §6 判断口径；§4 database 不是隔离手段 |
| 银行 | 渠道网关从单机 Redis 切哨兵高可用 | 换拓扑不允许改业务代码 | §5 只改 yaml；场景 12.2 核对形态 |
| 证券 | 行情快照读多写少，想要读分离 | `read-from` 在单机拓扑配了等于没配 | §13.2 读写分离维度 |
| 社交 Feed | 热点 timeline 缓存抖动，整页报错 | 命令超时没显式配置（默认 60s）拖死调用方 | §4 timeout；场景 12.4 |
| 短视频 | 点赞计数与内容缓存分实例，计数不许丢 | 多实例路由 + 断连期失败语义要明确 | §6；§13.2 disconnectedBehavior；场景 12.6 |
| 直播 | 弹幕洪峰期 Redis 连接数暴涨 | 每请求 new 工厂 = 泄漏；共享连接被误关 = 连接数≈并发数 | §11.3 工厂单例纪律；场景 12.7 |
| 游戏 | 排行榜读回出现乱码/脏数据 | 序列化器读写不对称的静默脏读 | §11.2 坑② |
| IoT | 百万设备心跳写 Redis，跨可用区部署 | 哨兵/集群拓扑切换与多 key 同槽约束 | §5 三形态；00 篇 §4 key 前缀分域 |
| 网约车 | 附近车辆查询与订单状态双实例分部署 | 实例多了之后 @Qualifier 路由写错库 | §6；场景 12.3 |
| 工业质检 | 产线状态不允许因 Redis 重启丢窗口 | 应用启动成功 ≠ 连得上（惰性建连） | §11.1 坑①；场景 12.5 启动预热 |
| SaaS 多租户 | 租户配额与计费计数独立实例 | 配额实例必须故障隔离（独立 commandTimeout） | §6 独立 client 配置 |
| 医疗/保险 | 合规审计要求"实际生效配置"可取证 | yaml 写的 ≠ 运行时绑定的（占位符/profile 覆盖） | §4 配置项表；场景 12.2 |
| 政务 | 集约化平台多系统共用 Redis，巡检要细节 | health 只给 UP/DOWN，版本/模式漂移看不见 | §7 health 分项；场景 12.1 |
| 运维 SaaS | 混沌演练验证"Redis 不可达时应用行为" | 惰性建连让故障藏在首条命令之后 | §11.1；场景 12.6 |

**新增 API 一行规格**（铁律 0：本地 jar javap + 实跑取证；场景里首次出现处不再重复展开）：

- `ReactiveRedisConnection.ping()` → `Mono<String>`（`ReactiveRedisConnection` 直属方法，javap 实证）——PING 命令的响应式封装，应答固定 `"PONG"`。
- `ReactiveServerCommands.info(String section)` → `Mono<Properties>`（**4.1.0 实证返回 `Properties`**，INFO 报文已按行解析成键值对，`getProperty("redis_version")` 直接取字段）。
- `LettuceConnectionFactory.getStandaloneConfiguration()` / `getSentinelConfiguration()` / `getClusterConfiguration()`（javap 实证三口并存）——按当前形态取回连接定位配置；单机形态下 sentinel/cluster 口返回 null。
- `RedisStandaloneConfiguration.setPassword(RedisPassword)` + `RedisPassword.of(String)`（javap 实证：4.1.0 **没有** `setPassword(String)` 直传重载，必须经 `RedisPassword.of` 包装）。
- `LettuceClientConfiguration.getCommandTimeout()` → `Duration`（javap 实证）；同表实证：`LettuceClientConfigurationBuilder` **没有** `connectTimeout` 方法——连接超时落在 Lettuce `ClientOptions`/`SocketOptions` 层，Spring 侧只能从属性面审计（`props.getConnectTimeout()`）。
- `LettuceConnectionFactory.afterPropertiesSet()` / `destroy()`（`InitializingBean`/`DisposableBean` 生命周期对，javap 实证）——手工 new 的工厂必须成对调用；容器托管的 Bean 由容器替你做。

### 12.1 连接健康巡检端点：比 UP/DOWN 深一层的探活

**业务现场**：政务集约化平台几十个系统共用一套 Redis，运维平台的巡检机器人每天定时扫一遍各应用的依赖健康。health 端点（§7）只回答"活着吗"——但巡检报表还需要"活成什么样"：版本是不是漂移了（老版本 Redis 不支持新命令）、模式是不是变了（单机被误切成 standalone 之外的形态）。

**痛点**：health 分项是一个状态位，细节全无；运维想拿到版本/模式就得另开探活通道，而自己写的探活如果走错路（读了缓存的状态位而不是真发命令），报表就是假的。

**技术落点**：复刻 §11.1 实证的 health 探活路径——`factory.getReactiveConnection()` 开口、`ping()`（新增 API，规格见上）验链路、`serverCommands().info("server")` 拿服务端元数据、`closeLater()` 释放。这是**真网络往返**，不是读状态位。

**设计要点**：

- **探活 = 真命令**：与 §7 health 同一条路径——health 分项的 UP/DOWN 判定本身就走这条路，深探活只是把它拿到的细节打出来
- **只读不写**：`ping` 只验链路、`info` 只取元数据——巡检代码零业务数据触碰，才敢挂进定时任务
- **`closeLater()` 不订阅**：fire-and-forget 释放（health 源码同款），巡检线程不等关闭完成
- **health 与深探活的分工**：health 管"活着吗"（触发告警），深探活管"活成什么样"（版本/模式漂移进巡检报表）

```java
// src/test/java/test/test20/test/Test02.java —— 本篇场景类骨架（含场景①方法；后续场景逐个"类体内追加"）
package test.test20.test;

import java.util.Properties;                                                 // 场景① INFO 读回的键值容器
import org.junit.jupiter.api.Test;
import org.springframework.boot.data.redis.autoconfigure.DataRedisProperties;// spring.data.redis.* 绑定面（§4）
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.connection.ReactiveRedisConnection;    // 连接口：探活命令的发起处
import org.springframework.data.redis.connection.ReactiveRedisConnectionFactory; // §2 自动装配的工厂 Bean
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestConstructor;

// 三个注解的分工与 00 篇 Test00 骨架同款：拉起上下文 / 绑 test20 配置 / 构造器自动注入
@SpringBootTest
@ActiveProfiles("test20")
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
public class Test02 {
    private final ReactiveStringRedisTemplate redis;      // 主实例模板（application-test20.yaml 指向的 Redis）
    private final ReactiveRedisConnectionFactory factory; // 连接工厂：场景①⑤⑦ 直接在工厂层做文章
    private final DataRedisProperties props;              // 配置绑定面：场景②④ 读回审计用

    public Test02(ReactiveStringRedisTemplate redis,
                  ReactiveRedisConnectionFactory factory,
                  DataRedisProperties props) {
        this.redis = redis;
        this.factory = factory;
        this.props = props;
    }

    /** 场景①：连接健康巡检——比 health 的 UP/DOWN 深一层，拿到版本与模式细节 */
    @Test
    void test01() {
        // 工厂开口连接：拿到的就是 health 探活用的同款连接（§11.1 实证路径）
        ReactiveRedisConnection conn = factory.getReactiveConnection();
        try {
            // ping：最轻的探活命令，应答固定 PONG——只验证"链路通"，不碰任何业务数据
            System.out.println("探活 ping 应答 = " + conn.ping().block());
            // info("server")：4.1.0 返回 Properties，键值对直接取——版本漂移/模式变更巡检就盯这两个字段
            Properties info = conn.serverCommands().info("server").block();
            System.out.println("redis_version = " + info.getProperty("redis_version"));
            System.out.println("redis_mode = " + info.getProperty("redis_mode"));
        } finally {
            // 异步释放不订阅：不在巡检线程上等关闭完成（health 源码同款）
            conn.closeLater();
        }
    }
}
```

预期控制台输出（`PONG`/`standalone` 协议级固定；`8.8.0` 为本机服务端实测值，版本号以你连的 Redis 为准）：

```
探活 ping 应答 = PONG
redis_version = 8.8.0
redis_mode = standalone
```

### 12.2 配置审计：上线前把"实际生效的连接配置"读回来核对

**业务现场**：医疗/保险行业的变更管理要求：生产 yaml 改动后、发布单签发前，附一份"实际生效配置"的证据——配置中心改了 host、切了 profile、占位符 `${REDIS_HOST}` 展开成了什么值，都要能对账。审计（白话：把配置读回来逐项核对取证）在这个行业不是可选项，是合规动作。

**痛点**：yaml 写的 ≠ 运行时绑定的——占位符展开、profile 覆盖、手滑改错环境文件，任何一环都能让"配置文件看着对"而"运行时连错地方"。更隐蔽的是属性面与工厂面不一致：有人用钩子/手动 Bean 改了装配，yaml 审计就漏了。

**技术落点**：双口径读回——**属性面**注入 `DataRedisProperties`（§4 的配置类，getter 全家已 javap 实证）看绑定结果；**工厂面**经 `getStandaloneConfiguration()`（规格见上）看工厂实际拿到的连接定位。两面对得上，配置才算"真生效"。

**设计要点**：

- **双口径取证**：属性面（yaml 绑定结果）+ 工厂面（§2-§6 装配结果）——只审 yaml 会漏掉"代码里改了装配"的情况
- **密码只核对在不在**：`getPassword() != null` 打布尔，审计日志禁止落明文
- **host 读回的是展开后的值**：`${REDIS_HOST}` 的实际取值——审计的就是"运行时真相"而非 yaml 原文
- **换形态换读回口**：哨兵形态用 `getSentinelConfiguration()`、集群形态用 `getClusterConfiguration()`——单机专用的读法换形态后拿不到值
- **只读审计零副作用**：放进发布前检查单或定时巡检都安全

```java
// src/test/java/test/test20/test/Test02.java —— 类体内追加（场景②：配置审计读回核对）
// 本方法新增 import：org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory
@Test
void test02() {
    // 口径一：属性绑定面——DataRedisProperties 是 spring.data.redis.* 绑定的最终结果
    //（占位符已展开、profile 已覆盖），读它 = 验证"运行时到底拿到的什么"
    System.out.println("[属性面] host = " + props.getHost());
    System.out.println("[属性面] port = " + props.getPort());
    System.out.println("[属性面] database = " + props.getDatabase());
    // 密码只核对在不在：审计日志落明文 = 合规事故，布尔足够
    System.out.println("[属性面] password 已配置 = " + (props.getPassword() != null));
    System.out.println("[属性面] client-name = " + props.getClientName());

    // 口径二：工厂装配面——工厂实际持有的连接定位配置（换哨兵/集群后这里改用
    // getSentinelConfiguration()/getClusterConfiguration() 对应读回）
    if (factory instanceof LettuceConnectionFactory lettuce) {   // §13.1：响应式工厂只有 Lettuce 一个实现
        var standalone = lettuce.getStandaloneConfiguration();
        System.out.println("[工厂面] host/port/database = " + standalone.getHostName()
                + "/" + standalone.getPort() + "/" + standalone.getDatabase());
    }
}
```

预期控制台输出（`host` 行 = 你环境里 `REDIS_HOST` 展开后的实际值；其余是 yaml + 默认值可推算的确定结果）：

```
[属性面] host = localhost
[属性面] port = 6379
[属性面] database = 0
[属性面] password 已配置 = true
[属性面] client-name = null
[工厂面] host/port/database = localhost/6379/0
```

### 12.3 多 Redis 实例路由：缓存与台账分实例的标准落地

**业务现场**：电商平台大促前做实例分拆评审：缓存实例开 `allkeys-lru` 随时可淘汰，订单台账实例 `noeviction` 一条都不能丢——两套淘汰策略互斥，只能分实例部署（§6 的标准动机）。网约车平台的"附近车辆 GEO"与"订单状态"同理分实例。

**痛点**：分实例之后每笔操作必须打对实例——路由（白话：决定这次操作打到哪个 Redis）写错一条，台账写进缓存实例就被 LRU 淘汰了，丢的是钱。而"用 database 编号当隔离"是假隔离（§4 已提醒，16 篇给分实例最小集）——审计要能拿出"路由真的分开了"的证据。

**技术落点**：§6 的"一实例一对手动 Bean"手法，在测试方法里落地成"手工搭第二实例工厂（台账语义，学习态用同机 db 1 演示路由机制）→ 写入 → 双侧读回验证隔离 → `destroy()` 回收"。`setPassword(RedisPassword)`/`RedisPassword.of(String)` 与生命周期对为新增 API（规格见上）。

**设计要点**：

- **工厂决定去哪，模板决定怎么读**：`RedisStandaloneConfiguration` 定位（host/port/database），`ReactiveStringRedisTemplate` 定序列化——§6 的分工在演练里逐件显式给出
- **学习态 db 0/1、生产分实例**：demo 的价值是"主模板读台账 key = null"这条隔离证据；生产把 host 换成台账实例地址即可，代码不动
- **手工工厂生命周期成对**：`afterPropertiesSet()` 装配（惰性，只造零件）+ `destroy()` 回收——容器托管的 Bean 这两步容器替你做，手工 new 就得自己成对（§11.3 纪律）
- **凭证从属性面取**：`props.getPassword()` 同源配置，不在代码里落明文
- **独立 commandTimeout 故障隔离**：台账实例抖 2 秒不拖垮主实例调用方（§6 同款手法）

```java
// src/test/java/test/test20/test/Test02.java —— 类体内追加（场景③：第二实例路由——台账语义）
// 本方法新增 import：java.time.Duration /
//   org.springframework.data.redis.connection.RedisPassword /
//   org.springframework.data.redis.connection.RedisStandaloneConfiguration /
//   org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration /
//   org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory
@Test
void test03() {
    // 第二实例的连接定位：同机同端口但 database=1——真实部署里 host 换成台账实例地址，
    // 学习态用 db 0/1 演示"工厂决定去哪个库"的路由机制（生产分实例而非分库：§4 + 16 篇）
    RedisStandaloneConfiguration ledgerCfg =
            new RedisStandaloneConfiguration(props.getHost(), props.getPort());
    ledgerCfg.setPassword(RedisPassword.of(props.getPassword())); // 凭证从属性面取，不落明文
    ledgerCfg.setDatabase(1);
    // 独立 commandTimeout：台账实例抖动不拖垮主实例调用方（§6 同款手法）
    LettuceClientConfiguration ledgerClient = LettuceClientConfiguration.builder()
            .commandTimeout(Duration.ofSeconds(2))
            .build();
    LettuceConnectionFactory ledgerFactory =
            new LettuceConnectionFactory(ledgerCfg, ledgerClient);
    ledgerFactory.afterPropertiesSet(); // 手工工厂要手工装配：惰性，只造零件不拨号（§11.1）
    try {
        // 第二实例的模板绑定第二实例的工厂——调用方注入哪个模板，就路由到哪个实例
        ReactiveStringRedisTemplate ledger = new ReactiveStringRedisTemplate(ledgerFactory);
        String key = "demo.redis:scn:ledger:tx-9001";
        System.out.println("台账模板写（db 1）= " + ledger.opsForValue().set(key, "9001").block());
        System.out.println("台账模板读回（db 1）= " + ledger.opsForValue().get(key).block());
        // 隔离证据：主实例模板（db 0）读同一逻辑 key——读不到才证明路由真的分开了
        System.out.println("主实例模板读同 key（db 0）= " + redis.opsForValue().get(key).block());
        System.out.println("台账清理 delete = " + ledger.delete(key).block());
    } finally {
        ledgerFactory.destroy(); // 与 afterPropertiesSet 成对：不回收 = §11.3 的泄漏侧
    }
}
```

预期控制台输出（协议级确定，同形态实跑取证）：

```
台账模板写（db 1）= true
台账模板读回（db 1）= 9001
主实例模板读同 key（db 0）= null
台账清理 delete = 1
```

### 12.4 超时与连接参数核查：把"没配"找出来

**业务现场**：内容平台大促前的上线检查单里有一项"命令超时是否显式配置"，架构组按应用逐个扫。社交 Feed 的教训就在眼前：`timeout` 没配 = 命令超时落 Lettuce 默认 60s（§4 表），一条慢命令就能把调用方线程拖 60 秒，洪峰下雪崩式拖垮。

**痛点**："没配"不报错、不告警，应用跑得好好的——直到第一条慢命令出现。核查要能自动回答两件事：yaml 里配没配（属性面）、手工装配的第二实例实际拿到的值是多少（工厂面）。

**技术落点**：属性面 `props.getTimeout()` / `props.getConnectTimeout()` 读回判空（null = 未显式配置，检查单亮黄灯）；工厂面 `LettuceClientConfiguration.getCommandTimeout()`（规格见上）读回 `Duration`——§6 手工 builder 给的值原样可取。

**设计要点**：

- **null 不是故障但要进检查单**：读回 `null` 就是"没显式配置"的证据，审计代码负责把它亮出来
- **工厂面读回 `Duration`**：`getCommandTimeout()` 返回 `PT2S` 形态（`Duration.toString`），与 builder 设置值逐字一致
- **connect-timeout 只能审属性面**：`LettuceClientConfigurationBuilder` 没有 `connectTimeout` 方法（javap 实证，连接超时在 `ClientOptions`/`SocketOptions` 层）——别去找不存在的读回口
- **核查只管发现问题**：阈值怎么定、超时怎么分档，治理在 08 篇韧性三件套——本场景的产出是检查单证据

```java
// src/test/java/test/test20/test/Test02.java —— 类体内追加（场景④：超时与连接参数核查）
// 本方法新增 import：java.time.Duration /
//   org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration
@Test
void test04() {
    // 属性面核查：application-test20.yaml 没写 timeout / connect-timeout——读回应为 null
    //（null = 未显式配置 = 检查单黄灯：命令超时落 Lettuce 默认 60s，§4 表）
    System.out.println("spring.data.redis.timeout = " + props.getTimeout());
    System.out.println("spring.data.redis.connect-timeout = " + props.getConnectTimeout());
    // 工厂面读回：§6 第二实例手工 builder 给的 commandTimeout——给什么读回什么，Duration 原样可取
    LettuceClientConfiguration client = LettuceClientConfiguration.builder()
            .commandTimeout(Duration.ofSeconds(2))
            .build();
    System.out.println("手工 builder commandTimeout 读回 = " + client.getCommandTimeout());
}
```

预期控制台输出（协议级确定：yaml 未配 → `null`；`PT2S` = 2 秒的 `Duration.toString` 形态）：

```
spring.data.redis.timeout = null
spring.data.redis.connect-timeout = null
手工 builder commandTimeout 读回 = PT2S
```

### 12.5 启动预热：就绪探针前把"惰性"翻译成"连通"

**业务现场**：k8s 滚动发布工业质检平台的接入服务：新 Pod 就绪探针通过后立刻接产线流量。而 Lettuce 是惰性建连（§11.1 坑①：启动只造零件不拨号）——"启动成功"与"连得上"之间有一段真空期，第一笔产线请求可能就是替全应用触雷的那条命令。

**痛点**：惰性让故障后移到首条业务命令；预热（白话：应用正式接流量之前，自己先跑一条命令把连接提前建好）要能证明"连接已就绪"，并且让"冷启动 vs 热复用"的差别可观测。

**技术落点**：§11.1 的"第一条命令才拨号"直接当预热手段——`ping()`（新增 API，规格见上）做只读探活，前后两次计时：第 1 次含真实建连，第 2 次复用共享原生连接（§11.3）。

**设计要点**：

- **预热命令选 `ping`**：只读、幂等、零业务数据——预热失败最多不进流量，不会污染数据
- **两次计时是设计好的对照**：第 1 次含建连、第 2 次复用共享连接——差值就是"惰性被预热消掉"的直接证据（耗时是环境样本，以实测为准；要判活用 ping 的成功/失败本身，别拿耗时当 SLA）
- **与 §7 health 的分工**：health 是应用跑起来后的定时/被动观测，预热是发布路径上接流量前的主动验证
- **k8s 落点**：预热逻辑放进就绪探针链路——预热不通过就不 Ready，重试交给探针机制，失败 Pod 不接流量

```java
// src/test/java/test/test20/test/Test02.java —— 类体内追加（场景⑤：就绪前预热探活）
@Test
void test05() {
    ReactiveRedisConnection conn = factory.getReactiveConnection();
    try {
        // 第 1 次 ping：单方法独跑时连接是冷的——这一条含真实建连（§11.1：第一条命令才拨号）
        long t1 = System.nanoTime();
        String pong = conn.ping().block();
        long coldMs = (System.nanoTime() - t1) / 1_000_000;
        // 第 2 次 ping：复用已建好的共享原生连接（§11.3）——纯网络往返，作为对照
        long t2 = System.nanoTime();
        conn.ping().block();
        long warmMs = (System.nanoTime() - t2) / 1_000_000;
        System.out.println("预热探活应答 = " + pong);
        System.out.println("第 1 次 ping（含建连）耗时 = " + coldMs + " ms");
        System.out.println("第 2 次 ping（复用共享连接）耗时 = " + warmMs + " ms");
    } finally {
        conn.closeLater(); // fire-and-forget 释放，同场景①
    }
}
```

预期控制台输出（`PONG` 协议级固定；两个毫秒数是本机样本值，**以实测为准**——第 2 次 ≤ 第 1 次是共享连接复用的直接证据）：

```
预热探活应答 = PONG
第 1 次 ping（含建连）耗时 = 13 ms
第 2 次 ping（复用共享连接）耗时 = 0 ms
```

### 12.6 连接异常韧性观测：把坑①变成故障演练证据

**业务现场**：运维 SaaS 平台每季度做混沌演练（白话：故意制造故障，验证系统的真实反应）：靶标之一是"Redis 不可达时应用的行为"。短视频平台的演练报告要求附证据——启动期到底报不报错？断连期间命令是排队还是立刻失败？不能靠"应该会"回答。

**痛点**：§11.1 坑①说"启动成功不等于连得上"，但演练要的是**可复核的证据**：惰性装配在哪一步沉默、故障在哪一步爆发、异常类型是什么；以及断连窗口里命令的行为决定上游熔断能不能起作用。

**技术落点**：错端口工厂做演练靶子——`afterPropertiesSet()` 静默通过（惰性实证）→ 首条命令抛 `RedisConnectionFailureException`（spring 包装层异常，根因 Lettuce `RedisConnectionException`，实跑取证）。重连语义：Lettuce 自动重连默认开，断连窗口内命令按 `disconnectedBehavior` 处理——`DEFAULT` 缓冲排队 vs `REJECT_COMMANDS` 立即失败，切换钩子是 §13.2 的 `LettuceClientOptionsBuilderCustomizer`。

**设计要点**：

- **两个实证点进演练报表**：装配期静默（惰性）+ 首条命令异常类型——把"应该会失败"变成可复核证据
- **演练命令自己兜底超时**：`block(Duration.ofSeconds(3))`——演练代码不能自己先卡死
- **断连行为是演练的第二段**：自动重连默认开没问题，但 `DEFAULT` 行为下断连期命令排队缓冲，熔断器等不到快速失败——要 `REJECT_COMMANDS` 就走 §13.2 的钩子，别整段自建工厂
- **health 分项跟着翻 DOWN**（§7 真探活）：演练时盯 health 就是盯"探针可见的故障态"
- **靶子端口选没人监听的**（如 6390），跑完 `destroy()` 回收——不污染真实例

```java
// src/test/java/test/test20/test/Test02.java —— 类体内追加（场景⑥：连接异常韧性观测——错端口演练）
// 本方法新增 import 与场景③同一组：java.time.Duration /
//   org.springframework.data.redis.connection.RedisPassword /
//   org.springframework.data.redis.connection.RedisStandaloneConfiguration /
//   org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration /
//   org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory
@Test
void test06() {
    // 演练靶子：指向一个没人监听的端口——真实演练里对应"Redis 容器被停/网络隔离"
    RedisStandaloneConfiguration badCfg = new RedisStandaloneConfiguration("localhost", 6390);
    badCfg.setPassword(RedisPassword.of(props.getPassword()));
    LettuceConnectionFactory brokenFactory = new LettuceConnectionFactory(badCfg,
            LettuceClientConfiguration.builder().commandTimeout(Duration.ofSeconds(1)).build());
    // 实证点一：惰性——装配只造零件不拨号，启动期不报错（§11.1 坑①的可复核证据）
    brokenFactory.afterPropertiesSet();
    System.out.println("工厂 afterPropertiesSet 通过（惰性：未拨号）");
    try {
        new ReactiveStringRedisTemplate(brokenFactory)
                .opsForValue().get("demo.redis:scn:probe").block(Duration.ofSeconds(3));
        System.out.println("不应到达：错端口不该有应答");
    } catch (Exception e) {
        // 实证点二：故障在第一条命令爆发——异常类型是演练报表的关键字段
        System.out.println("首条命令异常 = " + e.getClass().getName());
        System.out.println("根因 = " + (e.getCause() == null ? "无" : e.getCause().getClass().getName()));
    } finally {
        brokenFactory.destroy();
    }
}
```

预期控制台输出（异常类型协议级确定，实跑取证）：

```
工厂 afterPropertiesSet 通过（惰性：未拨号）
首条命令异常 = org.springframework.data.redis.RedisConnectionFailureException
根因 = io.lettuce.core.RedisConnectionException
```

### 12.7 连接复用巡检：连接数暴涨的第一排查点

**业务现场**：直播平台的弹幕服务洪峰期触发告警"Redis 连接数暴涨"。排查的第一站永远是应用侧的工厂形态：是不是有人在请求里 `new LettuceConnectionFactory()`（§11.3 泄漏侧：每个工厂各持一套 client + 连接，且不走到 `destroy()` 没人回收）？共享原生连接是不是被人关了？

**痛点**：共享原生连接（§11.3：默认全应用一条连接多路复用）被 `setShareNativeConnection(false)` 关掉后，连接数≈并发数——配置改一行，洪峰下连接表直接爆。这类"谁改的配置"问题，巡检要能自动化回答。

**技术落点**：注入 `ReactiveRedisConnectionFactory`（§2 自动装配的唯一工厂 Bean），`getShareNativeConnection()`（§11.3 已 javap 实证）读回开关，实现类断言顺带锚 §13.1（响应式口只有 Lettuce 一个实现）。

**设计要点**：

- **巡检三问**：工厂是不是容器单例（每请求 new = 泄漏侧）→ 共享开关是不是默认 `true` → 订阅专用连接有没有不 dispose 的泄漏（05 篇）
- **`getShareNativeConnection() = true` 是"多路复用还开着"的证据**——连接数暴涨排查先看它，再看池化参数（15 篇）
- **实现类断言锚 §13.1**：响应式工厂实现只有 Lettuce——实现类名变了说明装配被人换了，巡检当场报警
- **多实例应用逐工厂巡**：按 §6 有几个实例就巡几遍，别只巡主实例

```java
// src/test/java/test/test20/test/Test02.java —— 类体内追加（场景⑦：连接复用巡检——工厂形态审计）
// 本方法新增 import：org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory
@Test
void test07() {
    // 巡检问题一：工厂实现是谁——响应式口唯一正本 = Lettuce（§13.1），实现类不对说明装配被换了
    System.out.println("工厂实现 = " + factory.getClass().getName());
    System.out.println("是 Lettuce 工厂 = " + (factory instanceof LettuceConnectionFactory));
    // 巡检问题二：共享原生连接开关——默认 true（一条连接多路复用）；
    // 被人关成 false 后连接数 ≈ 并发数，洪峰连接数暴涨先查这里
    if (factory instanceof LettuceConnectionFactory lettuce) {
        System.out.println("共享原生连接 = " + lettuce.getShareNativeConnection());
    }
}
```

预期控制台输出（协议级确定：Lettuce 在 classpath 时实现类固定，共享开关默认 `true`）：

```
工厂实现 = org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory
是 Lettuce 工厂 = true
共享原生连接 = true
```

> **节末自查一问**：这 7 个场景 demo 全在 `Test02` 一个类里追加，为什么每条都要求"自包含 + 用完即清 + 只读优先"？（→ test20 是 17 篇共用的一个工程、连的也是同一个 Redis：巡检/演练代码写了不清或顺手写业务数据，污染的是后面十几篇的练习数据面——审计类场景零副作用是它们能挂进定时任务和检查单的前提。）

## 13. 深水区：Lettuce vs Jedis 与连接工厂的定制点

### 13.1 响应式栈没有"选型"：Lettuce 是唯一响应式正本（javap 实证）

旧教程爱写"Lettuce vs Jedis 怎么选"——在响应式栈这句话本身就是错的，**这不是性能权衡，是通道缺失**：

| 实证点 | 结果（本地 jar 逐条） |
|--------|---------------------|
| `LettuceConnectionFactory` 实现 | `RedisConnectionFactory` **+ `ReactiveRedisConnectionFactory`**（javap 双接口） |
| `JedisConnectionFactory` 实现 | 只有 `RedisConnectionFactory`——**没有响应式接口**（javap） |
| spring-data-redis 4.1.0 里响应式适配类 | `LettuceReactiveRedisConnection`/`LettuceReactiveKeyCommands`/… 全套存在；`JedisReactive*`/`ReactiveJedis*` **零命中**（jar tf 全仓 grep，jedis 的 95 个类全是同步适配器） |
| reactive starter | pom 描述自述 "with Spring Data Redis reactive and **the Lettuce client**"（本地 starter pom） |
| Jedis 死了吗 | 没有——Boot 4.1.0 BOM 仍管理 `jedis.version 7.4.1`，`DataRedisProperties` 仍有 `spring.data.redis.jedis.*` 嵌套段（sources 行 102）——**同步栈的存量选项** |

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    RX["响应式口：ReactiveRedisConnectionFactory"] -->|"实现只有一个"| LT["Lettuce（Netty 异步连接）"]
    SYN["同步口：RedisConnectionFactory"] -->|"实现有两个"| LT
    SYN --> JD["Jedis（同步阻塞连接池）"]
    LT -->|"唯一响应式正本"| NOTE1["ReactiveRedisTemplate 的一切都长在这条通道上"]
    JD -->|"只能配 RedisTemplate"| NOTE2["响应式模板注入它会直接找不到 Bean"]
```

结论一句话：**响应式栈的"客户端选型"是伪命题——写 `ReactiveRedisTemplate` 的那一刻，Lettuce 已经是唯一选项**；Jedis 的存在意义只剩同步栈存量系统。真要二选一的场合（同步老系统加缓存）再回头比连接池模型（15 篇 §1.2）。

> **节末自查一问**：为什么响应式栈不存在"Lettuce vs Jedis"的权衡？判据落在哪个接口的实现清单上（→ `ReactiveRedisConnectionFactory` 只有 Lettuce 实现）？

### 13.2 连接工厂的定制点：三个配置维度与两个官方钩子

yaml 能配的优先 yaml（`DataRedisProperties` 字段即键名，§4 查表口径）。日常要动的定制点集中在三个维度，全部有实证落点：

| 维度 | yaml 键（`spring.data.redis.*`） | 落地机制（sources 实证） | 判据 |
|------|------|------|------|
| **超时** | `timeout` / `connect-timeout` | `LettuceConnectionConfiguration` 读 Properties 建 `LettuceClientConfiguration`，命令超时进 builder 的 `commandTimeout` | 交互路径 P99 略放大的值（08 篇 §3 的 2s 口径）；批处理路径用独立模板/工厂分开配 |
| **池化** | `lettuce.pool.enabled` / `max-active` / `max-idle` / `min-idle` / `max-wait` / `time-between-eviction-runs` | javap 实证 `DataRedisProperties.Pool` 六字段；开了才走 `LettucePoolingClientConfiguration.builder().poolConfig(...)`（sources 行 260-262） | 默认**共享单连接不池化**，多数场景够用；池化需 commons-pool2 依赖，参数语义 → 15 篇 §1.2 |
| **读写分离** | `lettuce.read-from` | sources 实证 `Lettuce` 嵌套类含 `readFrom` 字符串字段（"from which Redis nodes data is read"），`getReadFrom(String)` 映射到 `io.lettuce.core.ReadFrom` 常量（javap：`MASTER`/`MASTER_PREFERRED`/`REPLICA_PREFERRED`/`REPLICA`/`LOWEST_LATENCY`） | **只在主从/哨兵拓扑有意义**——单机没有"从节点"，配了等于没配；读多写少才开，副本延迟要业务能容忍 |

比 yaml 更细一层是 Boot 4.1 给的**两个官方钩子**（javap 签名实证）——不推翻自动装配、只做增量微调，比"整段自建 `LettuceClientConfiguration` Bean"温和：

```java
// src/test/java/test/test20/config/RedisClientTuningConfig.java（装配示意：学习环境无需真调参；
// 核心是看"钩子只改自己关心的那一项，其余交给 Boot"这件事）
package test.test20.config;

import io.lettuce.core.ClientOptions;
import org.springframework.boot.data.redis.autoconfigure.LettuceClientOptionsBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class RedisClientTuningConfig {

    // ClientOptions 级钩子：Boot 装配好默认 ClientOptions 后回调这里，返回的 builder 被 Boot 收走继续 build
    // 典型用途：断连期间命令的行为（disconnectedBehavior）、自动重连开关——这些在 yaml 里没有键
    @Bean
    public LettuceClientOptionsBuilderCustomizer disconnectedBehaviorCustomizer() {
        return (ClientOptions.Builder builder) ->
                builder.disconnectedBehavior(ClientOptions.DisconnectedBehavior.REJECT_COMMANDS);
        // 断连时拒绝而非缓冲：让上游立刻收到失败进入重试/降级（08 篇），而不是排进队列慢慢等
    }
}
```

钩子全家福（javap 实证三个接口，方法都叫 `customize`，入参不同）：`LettuceClientOptionsBuilderCustomizer`（入 `ClientOptions.Builder`，最细粒度）、`LettuceClientConfigurationBuilderCustomizer`（入 Spring 侧 `LettuceClientConfigurationBuilder`——`commandTimeout`/`readFrom`/`clientName` 这个层级，§6 第二实例手工配的正是它）、`ClientResourcesBuilderCustomizer`（Netty 线程/IO 资源，动它的场景最少）。分工判据：**yaml 键够用不写代码；键没有的能力先找钩子；钩子也够不着的才整段自建工厂**（§6，第二实例场景天然属于这档）。

> **节末自查一问**：`lettuce.read-from` 配在单机环境会生效吗？读写分离的正确开启顺序是先配 key 还是先有主从拓扑（→ 先拓扑后配置，配置只是"选从哪读"）？
