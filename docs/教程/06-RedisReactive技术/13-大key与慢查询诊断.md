# 教程 06-RedisReactive技术：Redis Reactive 技术 — 13-大key与慢查询诊断

> **定位**：前面各篇讲"怎么用对"，本篇讲"用错了怎么查"——Redis 的三类常见病灶： **大 key**（一个 key 装了太多数据，删除/迁移/读取全卡）、 **慢命令**（`KEYS` 全库扫、超大集合的范围读）、 **内存压力**（逼近 maxmemory 后开始淘汰你以为是台账的数据）。诊断走统一的三出口： **redis-cli 命令、应用日志、应用诊断端点**——本篇还用 `ReactiveServerCommands`（javap 实证）把服务端状态拉进自己的诊断代码，让"Redis 健康度"成为可编程读取的接口。 **前置**：[00-总览与环境搭建]、[03-Bitmap与HyperLogLog与GEO] §2.2（execute 逃生口）、[05-PubSub与键空间管理] §5（SCAN 与 KEYS 的禁令出处）。
>
> **API 口径**：spring-data-redis 4.1.0，javap 实证逐条标注；诊断命令为 redis-cli 侧（SLOWLOG/MEMORY/--bigkeys），引官方文档口径。
> **demo**：新建 `test`（test01-test02）。


## 1. 从零说起：三类病灶与它们的症状

Redis 单线程执行命令——**一条病命令拖慢的是全库**。三类病灶的症状与成因：

| 病灶 | 典型成因 | 症状（应用侧看得见的） |
|------|---------|----------------------|
| **大 key** | 把百万 member 的集合/超大 JSON 塞进一个 key | 读它慢、删它更慢（DEL 阻塞）、迁移/备份卡壳；"大内容外置、key 里放引用"（04/12 篇）防的就是它 |
| **慢命令** | `KEYS *`、超大 ZSet 的全量 RANGE、复杂 Lua | SLOWLOG 里高频出现；同库其他请求尾延迟一起涨（单线程串行的代价，08 篇 §2 的"服务端在干活"） |
| **内存压力** | 无 TTL 的 key 堆积（00 篇纪律②失守）+ maxmemory 到顶 | 开始淘汰（写进来的 key 悄悄消失）或拒绝写入（noeviction 下 OOM 报错） |

诊断的前提是**先有出口**：三类病灶各有一组 redis-cli 命令能确诊（§2-§4），应用侧再用 `ReactiveServerCommands` 把关键指标拉进自己的诊断代码（§5）。

## 2. 大 key 诊断：单 key 精测 + 全库采样

**单 key 精测**（已知嫌疑 key 时）：

```bash
docker exec redis redis-cli -a root MEMORY USAGE test20:digest:session:a1
# 预期输出：~57（字节级精度——小 key 几十字节；value 是什么大小一目了然）
```

**全库采样扫描**（不知道嫌疑在哪时）——`redis-cli --bigkeys` 以**采样**方式按类型各报最大的若干 key，**生产安全**（不是全量扫，开销可控）：

```bash
docker exec redis redis-cli -a root --bigkeys -i 0.01
# 预期输出（节选）：按 String/List/Set/Hash/ZSet/Stream 各类型给出
#   [Hash] Biggest Hash found 'user-session:s-1' with 6 fields
#   Summary 里还有各类型的平均大小——"该大的不大、不该大的别大"一眼可判
# -i 0.01 = 每次扫描间隔 10ms：给主库留喘息（不配则全速扫，本身就是一条慢命令）
```

**多大算"大"？没有绝对线，只有参考线**：String 超 10KB、集合类超 5000 个元素、总量占 maxmemory 1% 以上的单 key——命中任何一条就按拆分口径处理（大内容外置、key 里放引用）。判断线的本质：这个 key 的**单次操作耗时**是否会影响别的请求。

### 2.5 热 key：诊断与治理

大 key 是"单个值太重"，热 key 是"被访问得太集中"——单分片 QPS 被一个 key 拉满，其他分片闲置，扩容加机器也救不了（key 落在哪个槽是固定的）。三个诊断抓手：

| 抓手 | 命令/口径 | 前提与约束 |
|------|----------|-----------|
| 官方热 key 发现 | `redis-cli --hotkeys` | **需要 `maxmemory-policy` 为 LFU 系**（allkeys-lfu 等）——LFU 计数器是它的数据源，LRU 策略下结果不可信 |
| 实时访问统计 | `--stat` 形态的 keyspace 命中分布 / `INFO commandstats` 看命令维度 | 侧写"哪类命令在烧 CPU"，定位到 key 还要结合业务 |
| 应用侧观测 | 在 [教程 06-RedisReactive技术/09-限流器三算法] 的计数器上按 key 维度打点，或在数据访问层包一层采样日志 | 最准——直接对齐业务语义（哪个会话/哪个租户在打爆） |

治理三板斧（按代价从小到大）：**本地缓存挡读**（Caffeine 放最热的少数 key，TTL 设短防不一致，见 [教程 15-架构师进阶/03-多级缓存架构] 的 L1 层）；**key 加盐拆片**（`user:{id}:profile` 拆成 `user:{id}:profile:{0..n}`，读时随机挑一片聚合——写多读少的计数场景用 INCR 天然可加和）；**读写分离**（读多写少时上从库 `read-from` 分流，见 [教程 06-RedisReactive技术/16-上生产最小集] §3.3）。判据一句话：先确认是"读热"还是"写热"——读热三板斧全适用，写热只能拆片（从库救不了写）。

## 3. 慢查询诊断：SLOWLOG 三件套

Redis 自带慢查询日志：**超过阈值的命令**被记入环形缓冲区（默认记最近 128 条、阈值 10 毫秒）：

```bash
# ① 看阈值与容量（生产上阈值常调严到 1ms，缓冲调大到 1024，多留证据）
docker exec redis redis-cli -a root CONFIG GET slowlog-log-slower-than slowlog-max-len
# 预期输出：slowlog-log-slower-than = 10000（微秒，即 10ms）/ slowlog-max-len = 128

# ② 制造一条慢命令（教学演示：KEYS 全库扫——生产环境这是被禁止的命令，05 篇 §5）
docker exec redis redis-cli -a root KEYS "*"

# ③ 查慢日志：命令指纹、耗时、key 名都在——但【不含客户端信息】
docker exec redis redis-cli -a root SLOWLOG GET 5
# 预期输出（节选）：每条含 序号 / 发生时间戳 / 耗时微秒 / 命令+key（如 KEYS *）/ 客户端地址

# ④ 清零重测：定位完一轮就 RESET，别让旧证据污染下一轮
docker exec redis redis-cli -a root SLOWLOG RESET
```

**"不含客户端信息"是定位的难点也是方法**：SLOWLOG 告诉你"哪条命令慢"，告诉你不了"谁发的"。定位靠**指纹反查**——命令形态 + key 前缀（`test20:digest:*`）回代码里 grep 调用点；这也是 00 篇 key 命名纪律反过来救命的时刻：前缀分域做扎实了，慢命令才能追到人。

## 4. 内存压力：INFO memory 的关键字段 + 淘汰策略口径

```bash
docker exec redis redis-cli -a root INFO memory | grep -E "used_memory_human|maxmemory_human|maxmemory_policy|mem_fragmentation_ratio"
# 预期输出（节选）：
#   used_memory_human:2.5M          ← 当前用量（对照 maxmemory 看水位）
#   maxmemory_human:0B / maxmemory:0 ← 0 = 未设上限（无限吃宿主机内存——生产必须设）
#   mem_fragmentation_ratio:1.4     ← 碎片率：>1.5 说明碎片明显（重启/activedefrag 时机）
docker exec redis redis-cli -a root CONFIG GET maxmemory-policy
# 预期输出：noeviction（默认：内存到顶后写报错——台账类数据的正确策略）
```

**淘汰策略的口径一句话**：缓存类实例用 `allkeys-lru`（冷数据淘汰是缓存的语义——"可丢分级"在实例级的表现）；**台账/配额/锁类数据绝不能和缓存混在同一实例**——被 LRU 淘汰的配额计数器等于配额重置。按"可丢分级"拆实例，是内存策略之前的第一道架构决策。

## 5. 应用侧出口：把服务端状态拉进自己的诊断代码

javap 实证（`ReactiveServerCommands`，经 `execute(ReactiveRedisCallback)` 的 `connection.serverCommands()` 取用——模板层无封装，逃生口是唯一通道）：

```java
// 实证签名（节选）：
// Mono<Properties> info(String section)     // INFO 命令（"memory"/"stats"/"cpu" 分节）
// Mono<String> getConfig(String pattern)    // CONFIG GET（运行时读服务端配置）
// Mono<Long> dbSize()                       // DBSIZE：当前 key 总数（O(1)，比 KEYS/SCAN 都便宜）
```

与 actuator 的分工：actuator 的 health 告诉你"应用到 Redis 通不通"（01 篇 §7），这三个出口告诉你"Redis 状态如何"——互为补充。**红线**：诊断代码全部只读（`CONFIG SET` 归运维，不进应用代码）。

## 6. 动手：诊断测试类

```java
// src/test/java/test/test20/controller/Test13.java
package test.test20.test;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.connection.ReactiveRedisConnection;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestConstructor;

@SpringBootTest
@ActiveProfiles("test20")
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
public class Test13 {
    private final ReactiveStringRedisTemplate redis;

    public Test13(ReactiveStringRedisTemplate redis) {
        this.redis = redis;
    }

    // ★ 内存水位 + key 总数：execute 逃生口 → serverCommands（info 在底座上，模板层无封装）
    @Test
    void test01() {
        String mem = redis.execute((ReactiveRedisConnection conn) ->
                        conn.serverCommands().info("memory"))
                .next()                       // info 单值响应：Flux 取第一个即完整 Properties
                .map(props -> "used=" + props.getProperty("used_memory_human")
                        + ", fragmentation=" + props.getProperty("mem_fragmentation_ratio"))
                .block();
        // key 总数用 dbSize()（O(1) 服务端计数器）：INFO memory 分节里没有 key 数，别找错地方
        Long dbSize = redis.execute((ReactiveRedisConnection conn) ->
                        conn.serverCommands().dbSize())
                .next().block();
        System.out.println(mem);                       // used=2.xM, fragmentation=1.xx
        System.out.println("db-size = " + dbSize);     // 此前各篇造的 key 总数——水位粗测可高频轮询
    }

    // ★ 配置回读：确认关键开关（淘汰策略/慢日志阈值）是否按预期配置——§4 口径核对的应用侧出口
    @Test
    void test02() {
        String policy = redis.execute((ReactiveRedisConnection conn) ->
                conn.serverCommands().getConfig("maxmemory-policy")).next().block();
        String slowlog = redis.execute((ReactiveRedisConnection conn) ->
                conn.serverCommands().getConfig("slowlog-log-slower-than")).next().block();
        System.out.println("maxmemory-policy = " + policy);            // 预期 noeviction
        System.out.println("slowlog 阈值(µs) = " + slowlog);            // 预期 10000
        // 诊断只读红线：CONFIG SET 属运维动作，永远不进应用代码
    }
}
```

**验证**：跑 test01 预期 `used=2.xM, fragmentation=1.xx` + `db-size = 2x`；test02 预期 `noeviction` + `10000`。配合 §2-§4 的 redis-cli 命令走一遍完整确诊流程：`--bigkeys` 采样圈嫌疑 → `MEMORY USAGE` 精测 → `SLOWLOG GET` 看有无慢命令——**病灶不存在也应有"干净的空结果"，空即是健康**。

失败排查：`info("memory")` 报错或空 → section 名拼错（小写；`next()` 前加 `.log()` 看上游）；`getProperty` 拿到 null → INFO 返回的键就是输出里的字段名（`used_memory_human`），逐字对；`--bigkeys` 很慢 → `-i` 间隔没配。

## 7. 纪律与边界

**三条诊断纪律**：① **先采样后精测**——`--bigkeys` 圈嫌疑、`MEMORY USAGE` 确诊，顺序反了等于全库乱枪；② **SLOWLOG 常态化**——阈值调到 1ms、容量调到 1024，慢命令的证据链只有留得足够长才抓得到偶发；③ **诊断命令也要算成本**——`--bigkeys`/`INFO` 本身占服务端资源，监控轮询频率与实例水位一起规划。

**适用**：所有把 Redis 当生产依赖的应用——延迟抖动排查（先看 SLOWLOG）、内存容量规划（水位 + 淘汰策略核对）、大 key 上线前体检（新功能写入的大结构先量一次）。
**不适用**：诊断替代设计（大 key 的正确答案是拆分设计，不是靠 UNLINK 兜底）；用 SLOWLOG 替代应用侧 tracing（SLOWLOG 只见命令不见业务——链路归因回到应用日志与 Trace）；把诊断命令挂进高频轮询（纪律 3）。

**生产态提示（≤3 行）**：确诊大 key 后用 `UNLINK` 异步删（不阻塞主线程）+ 按 04/12 篇拆分；碎片率持续 >1.5 → `activedefrag`（需版本支持）；诊断端点接监控体系时改定时采数上报。

## 8. 在 Spring AI Agent 系统里的落点

Agent 状态后端是 Redis 的重度用户，三类病灶在 Agent 场景的高发形态：大 key = 把整段对话历史塞一个 key（应按 04 篇拆流）；慢命令 = 全库 KEYS 找会话（应 SCAN + 前缀）；内存压力 = 会话状态无 TTL 堆积（00 篇纪律②）。诊断出口接进 Agent 的运维面板，就是"看得见"的第一层。Agent 侧架构 → [教程 05-SpringAI核心机制]、[项目 05-对话机器人平台]。

## 9. 回归验证

| # | 核对项 | 判据 |
|---|--------|------|
| 1 | 三类病灶的症状与成因 | 大 key/慢命令/内存压力各自的"应用侧可见症状"（§1 表） |
| 2 | 大 key 的诊断顺序 | 先 `--bigkeys` 采样圈嫌疑，再 `MEMORY USAGE` 精测确诊（§2/纪律 1） |
| 3 | SLOWLOG 的边界 | 只记命令指纹与 key、不含客户端——定位靠 key 前缀反查（§3） |
| 4 | 淘汰策略的口径 | 缓存 allkeys-lru；台账/锁绝不与缓存混实例（§4） |
| 5 | 应用侧出口怎么建 | `ReactiveServerCommands.info/getConfig/dbSize` + execute 逃生口；key 数归 dbSize（§5/§6） |
| 6 | 两个测试方法 + 确诊流程全过 | 水位 / 配置回读 / 采样-精测-慢日志（§6） |

### 合上书自测

先不看正文口头回答；答不上再回括号内的节核对。

1. SLOWLOG 抓到 `ZRANGE big-key 0 -1` 耗时 200ms——接下来两步动作的先后顺序与理由？（§2/纪律①）
2. `mem_fragmentation_ratio = 1.8` 说明什么？什么时机才处理它？（§4）
3. 台账实例为什么绝不能配 `allkeys-lru`？配了会发生哪类资损事故？（§4）
4. `redis-cli --hotkeys` 的结果什么情况下不可信？读热与写热的治理路径分别是什么？（§2.5）
4. 想在应用代码里看"当前 key 总数"——INFO memory 分节里有吗？该调哪个方法、为什么它便宜？（§5）
5. `--bigkeys` 为什么算"生产安全"的扫描？`-i 0.01` 不配会怎样？（§2）

**延伸阅读**：execute 逃生口的机制 → [教程 06-RedisReactive技术/03-Bitmap与HyperLogLog与GEO] §2.2；KEYS 的禁令与 SCAN → [教程 06-RedisReactive技术/05-PubSub与键空间管理] §5；可丢分级与实例拆分 → [教程 06-RedisReactive技术/07-缓存模式与三防] §8 与 [教程 06-RedisReactive技术/08-线程模型与韧性] §5；Redis 官方慢日志文档 → [SLOWLOG](https://redis.io/docs/latest/commands/slowlog-get/)。
