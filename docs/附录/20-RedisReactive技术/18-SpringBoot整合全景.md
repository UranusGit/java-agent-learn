# 附录 20：Redis Reactive 技术 — 18-Spring Boot 整合全景（自动装配、配置项全集、多实例与监控）

> **定位**：本夹 01-17 篇的每一段代码都以"注入 `ReactiveStringRedisTemplate` + yaml 配 host/port"开局——**starter 背后 Boot 到底装配了什么、`spring.data.redis.*` 的配置项全集、连接形态从单机换到哨兵/集群、一个应用接多个 Redis、健康监控怎么接**——这些"整合层"问题集中在本篇回答。全部内容基于本地 jar 实证（spring-boot-data-redis 4.1.0），并且有一个重要发现：**Boot 4.x 把 Redis 自动配置从 spring-boot-autoconfigure 拆成了独立模块 `spring-boot-data-redis`，配置类也从 `RedisProperties` 改名 `DataRedisProperties`**——旧教程的类名引用全部失效。**前置**：[00-总览与环境搭建]。
>
> **API 口径**：spring-boot-data-redis 4.1.0 / spring-data-redis 4.1.0，javap / jar tf 实证逐条标注。

---

## 1. 从零说起：starter 引入后，Boot 替你做了三层事

往 pom 里加一行 `spring-boot-starter-data-redis-reactive`，应用里就能注入 `ReactiveStringRedisTemplate`——这背后是三层接力：

```mermaid
flowchart LR
    S["starter 依赖<br/>spring-boot-starter-data-redis-reactive"] --> M["①模块层：spring-boot-data-redis<br/>（Boot 4.x 独立模块，自动配置全在这）"]
    M --> A["②自动配置：条件化装配<br/>DataRedisReactiveAutoConfiguration<br/>→ 产出 ReactiveRedisTemplate 等四个 Bean"]
    M --> P["③属性绑定：DataRedisProperties<br/>→ 前缀 spring.data.redis.* 全部配置项"]
    A --> APP["你的应用：构造器注入即用"]
    P --> A
```

**4.x 版本变更实证**（jar tf 逐个确认，写代码/查教程前先对照）：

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
// 实证签名（DataRedisReactiveAutoConfiguration——响应式侧，本夹的主角）：
// ReactiveRedisTemplate<Object,Object> reactiveRedisTemplate(
//         ReactiveRedisConnectionFactory factory, ResourceLoader loader)   ← 默认 JDK 序列化
// ReactiveStringRedisTemplate reactiveStringRedisTemplate(
//         ReactiveRedisConnectionFactory factory)                          ← String 序列化（00 篇首选）
// 实证签名（DataRedisAutoConfiguration——阻塞侧，与响应式并存）：
// RedisTemplate<Object,Object> redisTemplate(RedisConnectionFactory)
// StringRedisTemplate stringRedisTemplate(RedisConnectionFactory)
```

四个 Bean 全部按 **`@ConditionalOnMissingBean` 语义装配**（Boot 核心契约）：容器里没有同类型 Bean 才装配——**你自定义一个 `ReactiveRedisTemplate` Bean，默认的就自动让位**。这条契约是整个"整合自定义"的基础：15 篇的独立消费工厂、11 篇的仓储、未来任何定制，都是在这个契约上覆盖默认装配，而不是对抗它。

**连接工厂只配一个**：`LettuceConnectionConfiguration`（classpath 有 Lettuce 时生效，优先于 Jedis）按 `DataRedisProperties` 装配出 `ReactiveRedisConnectionFactory`——四个模板 Bean 都注入它。**换连接形态（哨兵/集群）只改 yaml，不改任何 Java 代码**——这就是 §4 的内容。

## 3. 配置项全集：DataRedisProperties 字段全景（javap 实证）

配置类 `DataRedisProperties`（前缀 `spring.data.redis`）的字段即配置项全集——getter 逐项实证：

| 配置项（spring.data.redis.*） | 类型/默认 | 说明 |
|------|------|------|
| `host` / `port` | localhost / 6379 | 单机直连地址（与 `url` 二选一） |
| `url` | — | 一条 URL 带全连接信息（redis://user:pass@host:port/db），与 host 互斥 |
| `username` / `password` | — | ACL 用户名（6.0+）/ 密码 |
| `database` | 0 | 逻辑库编号 |
| `timeout` / `connect-timeout` | — / — | 命令超时 / 建连超时（08 篇 §3 的 yaml 出处） |
| `client-name` | — | 连接名（CLIENT LIST 里可见——15 篇验证 ① 靠它区分连接） |
| `client-type` | 自动 | lettuce / jedis（按 classpath 已定，一般不配） |
| `ssl.*` | — | TLS 开关与证书配置（跨网络边界部署） |
| `sentinel.*` | — | 哨兵拓扑：master 名 + nodes 列表（§4 形态二） |
| `cluster.*` | — | 集群拓扑：nodes 列表 + max-redirects（§4 形态三） |
| `lettuce.*` | — | Lettuce 专属：`pool.*`（连接池，15 篇）、`shutdown-timeout`、`cluster.refresh.*`（集群拓扑动态刷新） |

字段级实据：`getDatabase/getUrl/getHost/getUsername/getPassword/getPort/getSsl/getTimeout/getConnectTimeout/getClientName/getClientType/getSentinel/getCluster`（javap 全量在列）。**这份表就是配置项的权威口径**——网上教程罗列的键名，对不上这张表的都是别的版本的东西。

## 4. 连接形态三变体：只改 yaml，不改代码

连接工厂按 Properties 里**哪一组字段有值**自动选形态（`DataRedisConnectionDetails` 实证含 Standalone/Sentinel/Cluster/MasterReplica 四形态）：

```yaml
# 形态一：单机（本夹 01-17 篇全部默认）
spring:
  data:
    redis:
      host: localhost
      port: 6379
---
# 形态二：哨兵（高可用主从——自动识别主节点切换）
spring:
  data:
    redis:
      sentinel:
        master: mymaster                    # 哨兵配置里的 master 名
        nodes: sentinel-1:26379,sentinel-2:26379   # 哨兵节点列表（不是 Redis 节点）
      password: <env:REDIS_PASSWORD>        # 数据节点密码（占位符口径，见体系硬规则 9）
---
# 形态三：集群（分片——key 按 slot 分布，多 key 命令需 hash tag）
spring:
  data:
    redis:
      cluster:
        nodes: node1:6379,node2:6379,node3:6379
        max-redirects: 2                    # MOVED 重定向跟随上限
      lettuce:
        cluster:
          refresh:
            adaptive: true                  # 拓扑动态刷新：分片迁移自动跟随（15 篇 §5 的呼应）
```

**切形态不动代码的收益**在响应式侧有个对价要记：集群/哨兵下 09 篇"多 key 命令需同槽（hash tag）"、16 篇"脚本 KEYS 定槽"两条纪律从"建议"变"硬约束"——代码里key 设计做对了（00 篇 §4 前缀分域 + hash tag），换形态就是纯配置动作。

## 5. 多 Redis 实例整合：Boot 不管，手动 Bean 的标准姿势

`spring.data.redis` 只有一套——**一个应用接两个 Redis（如缓存实例与台账实例分部署），Boot 的自动配置覆盖不了**，标准做法是手动定义两套工厂与模板（15 篇两工厂的扩展形态）：

```java
// config/MultiRedisConfig.java（整合样板，yaml 自定义前缀绑定省略为字面量示意）
// 缓存实例（可淘汰）：沿用默认自动装配即可（spring.data.redis.* 指向它）
// 台账实例（绝不淘汰）：手动定义第二套——Bean 名区分，模板注入时用 @Qualifier 指名
// 为什么手动：spring.data.redis 只有一套——自动装配管主实例，第二实例起全部走标准 Bean 定义
@Bean
public LettuceConnectionFactory ledgerConnectionFactory() {
    RedisStandaloneConfiguration config =
            new RedisStandaloneConfiguration("ledger-redis.internal", 6379);
    config.setDatabase(1);
    // 编程式超时：台账实例与缓存实例的故障隔离——各自独立超时，一个抖动不拖垮另一个
    LettuceClientConfiguration client = LettuceClientConfiguration.builder()
            .commandTimeout(Duration.ofSeconds(2))
            .build();
    LettuceConnectionFactory factory = new LettuceConnectionFactory(config, client);
    return factory;
}

@Bean
public ReactiveStringRedisTemplate ledgerRedisTemplate(
        LettuceConnectionFactory ledgerConnectionFactory) {
    // 模板绑定指定工厂：台账模板的 key 空间与缓存实例物理隔离（13 篇 §4 的淘汰策略口径）
    // 调用方注入时 @Qualifier("ledgerRedisTemplate")——语义名让两个 Redis 的使用处一眼可辨
    return new ReactiveStringRedisTemplate(ledgerConnectionFactory);
}
```

**判断口径**：默认自动装配服务"主实例"；每加一个实例 = 一对手动 Bean（工厂 + 模板）+ 一个 `@Qualifier` 语义名。实例多了之后按 13 篇口径分实例部署（缓存可淘汰、台账 noeviction），不要靠 database 编号硬挤一个实例。

## 6. 健康监控：health 端点里的 redis

实证（spring-boot-data-redis 的 `health` 包）：`DataRedisReactiveHealthIndicator` + 对应自动配置类**已在 starter 内**——引入 actuator 后 health 端点自动多一个 `redis` 分项：

```bash
# 加 spring-boot-starter-actuator 后（需在 pom.xml 添加）：
curl -s "localhost:8081/actuator/health" | grep -o '"redis":"[A-Z]*"'
# 预期输出："redis":"UP"（Redis 不可达时变 DOWN——13 篇 §6 诊断端点的前置健康位）
```

它做的事情就是定期执行一条探活命令——与 08 篇降级演练的关系：health DOWN 是"外部探针可见的故障态"，降级是"故障期间的业务行为"，两者配合（DOWN 触发告警，降级保住可用性）。

## 7. 新项目接入清单（本夹全部篇目的收束）

一个新 Spring Boot 项目接入 Redis 的完整动作，按顺序：

1. **加依赖**：`spring-boot-starter-data-redis-reactive`（§1；监控再加 actuator，§6）；
2. **配 yaml**：按部署形态选 §4 三变体之一；配 `timeout`/`connect-timeout`（08 篇）；
3. **注模板**：默认注入 `ReactiveStringRedisTemplate`（00 篇）；键值非 String 才自定义序列化 Bean（§2 覆盖契约）；
4. **按需自定义**：BLOCK 消费/多实例 → 独立工厂与模板（15 篇/§5）；原子组合 → Lua + 16 篇治理；
5. **接监控**：actuator health 的 redis 分项（§6）+ 13 篇诊断端点；上生产再按 21 篇补指标与告警（`lettuce`/`lettuce.active` 自动产生、命令级四个需手装）；
6. **配生产基线**：拓扑/参数/安全/部署四基线按 19 篇模板逐行落实；实例拆分与容量按 20 篇 §4 估算；
7. **对照纪律**：00 篇 §5 响应式判断清单 + 各篇生产纪律过一遍。

## 8. 回归验证

| # | 核对项 | 判据 |
|---|--------|------|
| 1 | starter 背后的三层 | starter → spring-boot-data-redis 自动配置 → 属性绑定（§1 图） |
| 2 | 4.x 的类名与模块变更 | RedisProperties→DataRedisProperties；autoconfigure 拆出 spring-boot-data-redis（§1 表） |
| 3 | 四个现成 Bean 说得出 | reactiveRedisTemplate/reactiveStringRedisTemplate + 阻塞侧一对（§2） |
| 4 | 自定义 Bean 如何接管默认 | @ConditionalOnMissingBean 契约——覆盖而非对抗（§2） |
| 5 | 配置项全集与三形态 | §3 表；单机/哨兵/集群只改 yaml（§4） |
| 6 | 多实例的标准姿势 | 一实例一对手动 Bean（工厂+模板）+ @Qualifier（§5） |
| 7 | 健康监控 | actuator health 的 redis 分项自动出现（§6） |

**延伸阅读**：模板与序列化定制 → [附录 20/00-总览与环境搭建]；超时与韧性的消费端 → [附录 20/08-线程模型与韧性]；连接池与独立工厂的机制细节 → [附录 20/15-连接工程]；诊断端点与健康检查的分工 → [附录 20/13-大key与慢查询诊断] §6；上生产三部曲 → [附录 20/19-企业级生产化基线]（配得对）· [附录 20/20-企业级场景架构与容量规划]（拆得清）· [附录 20/21-生产监控与故障处置手册]（看得见、止得住）。
