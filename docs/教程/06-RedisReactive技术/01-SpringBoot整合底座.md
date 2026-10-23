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

## 12. 深水区：Lettuce vs Jedis 与连接工厂的定制点

### 12.1 响应式栈没有"选型"：Lettuce 是唯一响应式正本（javap 实证）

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

### 12.2 连接工厂的定制点：三个配置维度与两个官方钩子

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
