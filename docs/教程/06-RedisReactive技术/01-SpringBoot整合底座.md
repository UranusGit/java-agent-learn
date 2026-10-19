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
