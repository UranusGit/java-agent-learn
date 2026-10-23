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

### 2.6 新手坑②：判大 key 只看 value 长度，不看元素个数

**坑**：拿到嫌疑 key，先取回来看看"内容多长"——**这只对 String 成立**。真大 key 的主体是**集合类**：一百万个 field 的 Hash，每个 field 才几十字节，单取一条毫不起眼——**但它就是全库最危险的 key**：`HGETALL` 是 O(N)、`DEL` 是 O(N)、迁移要拷 N 份，**N = 元素个数，不是字节长度**。类比：判断一辆卡车超不超载，看"车身有多长"没用，要看"装了多少件货"。

**判定要两个维度一起看**（成本口径逐条标注）：

| 维度 | 命令 | 成本口径（官方文档） | 回答什么问题 |
|------|------|--------------------|-------------|
| **字节** | `MEMORY USAGE key` | **估计值**：集合类默认采样 5 个嵌套值取平均折算总量；`SAMPLES 0` 全采样（复杂度 O(采样数)，官方归 `@slow` 类） | 它占多少内存（容量账） |
| **元素个数** | `HLEN`/`LLEN`/`SCARD`/`ZCARD`/`XLEN`（均 O(1)） | 服务端计数器，不遍历 | 单次全量操作（HGETALL/DEL/LRANGE）要付的 N 是多大 |

**`MEMORY USAGE` 的采样口径就是它自己的盲区**（官方口径三点）：① 结果是**估计值**——默认只采样 5 个嵌套值取平均，**不是账单精度**；② `SAMPLES 0` 精确但要付 O(元素个数)——**对百万元素的 key 全采样，本身就是一条慢命令**；③ key 不存在返回 nil 不是 0——"0 字节"和"没有"别混。

```bash
docker exec redis redis-cli -a root MEMORY USAGE test20:digest:session:a1 SAMPLES 0
# 预期输出：~57（String 没有嵌套值，SAMPLES 不影响结果——采样口径只作用于集合类）
```

官方口径 → [MEMORY USAGE](https://redis.io/docs/latest/commands/memory-usage/)。

> **一问自查**：`MEMORY USAGE` 返回的数字为什么不能当精确值用？什么时候用它反而危险？（答不上 → 回看本节：**默认采样 5 个取平均是估计值；`SAMPLES 0` 全采样是 O(元素数) 的 `@slow` 命令**）

### 2.7 新手坑③：删除大 key 直接 `DEL`——阻塞账与 `UNLINK` 的判据

**坑**：确认某 key 是大 key 后顺手 `DEL` 它——**这一下把"诊断"升级成"事故"**。`DEL` 对集合类是 O(N)（N = 元素个数），而 Redis 单线程——**回收内存的那几十毫秒到几秒里，全库所有命令排队**（§1"一条病命令拖慢全库"的删除版）。

**`UNLINK` 与 `DEL` 的分工**（官方口径，Redis 4.0.0+）：`UNLINK` 只做两步里的第一步——**把 key 从键空间摘除（O(1)，与 key 大小无关）**，真正的内存回收（O(N)）**挪到后台线程**做。官方原文的对比：*"it is not blocking, while `DEL` is"*。

| 判据 | 用什么 | 理由 |
|------|--------|------|
| **集合类大 key**（§2 参考线命中） | ✅ `UNLINK` | 主线程只付 O(1) 摘除，O(N) 回收在后台 |
| **小 key**（几十字节的 String） | `DEL` 即可 | 两者体感无差；工程惯例小 key 不为 UNLINK 多付一次线程交接 |
| **Redis < 4.0** | 没有 `UNLINK` | 只能拆分规避：`LRANGE`+`LTRIM` 分批削，或 `RENAME` 到墓碑 key（先改名让它不可达、低峰再慢删） |
| **想连"过期/淘汰"也异步** | 服务端 `lazyfree` 配置族（`lazyfree-lazy-*` 系） | 运维侧开关（`CONFIG GET lazyfree-lazy-user-del` 回读核对，键名以部署版本为准），应用代码不依赖它 |

**两个别忽略的细节**：① **"删除已受理" ≠ "内存已回收"**——UNLINK 后立刻看 `used_memory` 还没降是正常的（回收有延迟）；**紧跟着的读会落空**（key 已不在键空间），业务要容忍这个空窗。② **UNLINK 前先想"删完谁来"**——会话类大 key 删掉后，下一跳请求会重建它；**如果重建逻辑本来就会写出一个大 key，删了等于白删**（根因在 §8 的拆流，不在删除方式）。

**应用侧出口**（javap 实证，spring-data-redis 4.1.0）：

```java
// org.springframework.data.redis.core.ReactiveRedisTemplate（ReactiveStringRedisTemplate 继承同款）
public final Mono<Long> unlink(K... keys);
public Mono<Long> unlink(org.reactivestreams.Publisher<K> keyStream);
// 连接层同款（ReactiveKeyCommands）：unlink(ByteBuffer) → Mono<Long>；mUnlink(List<ByteBuffer>) → Mono<Long>
// ★ 4.1.0 的 unlink 只有"返回个数"形态（Mono<Long> = 成功 unlinked 的 key 个数），
//   没有返回 Boolean 的单 key 变体——用法：redis.unlink("test20:digest:session:a1") 订阅后得 1L
```

官方口径 → [UNLINK](https://redis.io/docs/latest/commands/unlink/)。

> **一问自查**：`UNLINK` 为什么不阻塞？删完后 `used_memory` 立刻不降是 bug 吗？（答不上 → 回看本节：**摘除 O(1) 在主线程、回收 O(N) 在后台线程；不降是回收延迟，不是失败**）

### 2.8 大 key 与热 key 的分辨：字节维度 vs QPS 维度

§2.5 讲了热 key 怎么治；这里补**分辨**——两者维度不同，处方也不同：**大 key 是字节/元素维度**（单次操作重），**热 key 是 QPS 维度**（被访问得太集中）。类比：大 key 是一辆超重卡车过桥——**一次通行就压弯桥**；热 key 是高峰期所有车挤同一座桥——**每辆车很轻，但量太大**。

| | **不热**（低频访问） | **热**（高频访问） |
|---|---------------------|---------------------|
| **大**（字节/元素重） | **P1**：上线前体检口径（§1 适用场景），排期按拆分口径处理 | **P0 最高优先**：单次成本 × 频次双双拉满——先本地缓存挡读止血（§2.5 板斧一），再拆 key 治本 |
| **小**（轻） | **P3 忽略**：把注意力还给前两类 | **P1**：§2.5 三板斧（挡读/拆片/读写分离）——它压不弯桥，但挤爆桥 |

**判据一句话**：**处置优先级 = 单次操作成本 × 访问频次**——单看"哪个最大"或"哪个最热"排出来的顺序都是错的，乘起来才是影响面。**大且热**的交集是全库头号通缉犯：它同时是 §2 的大 key 和 §2.5 的热 key，**两套诊断抓手都要上**。单线程视角下"重"与"挤"各自的代价 → [教程 06-RedisReactive技术/08-线程模型与韧性] §2。

> **一问自查**：一个 50KB 的 String、QPS 3 万，和一个 5MB 的 Hash、QPS 5——先处理哪个？（答不上 → 回看本节判据：**前者影响面 = 重 × 极高频，后者 = 重 × 极低频；热度赢——挡读立刻止血，Hash 拆分排后面**）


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

### 3.5 新手坑①：把 `KEYS *` 当诊断命令用——诊断工具自己变事故

**坑**：生产响应变慢，值班第一反应"我看看库里有什么 key"——敲下 `KEYS *`。**这一敲，诊断动作本身成了事故放大器**，而且会滚成死循环：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    A["实例变慢"] --> B["敲 KEYS *<br/>想找线索"]
    B --> C["O(N) 全库扫描<br/>占死主线程"]
    C --> D["所有请求排队<br/>更慢"]
    D --> E{"换个姿势"}
    E -->|"再敲一次 KEYS"| B
    E -->|"DBSIZE / SCAN / --bigkeys"| F["拿到线索<br/>不伤主线程"]

    style C fill:#ffcdd2
    style F fill:#c8e6c9
```

**机理两层**：① **服务端**——`KEYS` 是 O(N)（N = 库中 key 总数），单线程全库扫一遍，期间所有命令排队（官方明文警告生产环境须极端谨慎、建议 SCAN 替代 → [KEYS](https://redis.io/docs/latest/commands/keys/)）；② **客户端**——它把**全部 key 名一次性回给客户端**，库大时响应体本身就能打爆网络与客户端内存。05 篇 §5 那道禁令管的是"代码里不许写"，**拦不住"出故障时手痒"——所以坑要单独点破**。

**"想看库里有什么"的正确姿势**——先问自己想看什么，再选命令：

| 想知道什么 | 用什么 | 成本 |
|-----------|--------|------|
| 库里一共多少 key | `DBSIZE` | O(1) 计数器（§5 `dbSize()` 同款） |
| 某前缀有哪些 key | `SCAN` + `MATCH test20:digest:*` + `COUNT` | 增量游标，可随时停（05 篇 §5） |
| 最大的 key 是谁 | `--bigkeys` 采样（§2） | 可控（`-i` 限速） |
| 某个 key 多大 | `MEMORY USAGE`（§2.6） | O(采样数) |

> **一问自查**：`KEYS *` 的两层代价分别是什么？出故障时"想看库"的第一反应该是什么？（答不上 → 回看本节：**服务端 O(N) 全库扫占死主线程 + 客户端收全量 key 名；第一反应按"想看什么"换成 DBSIZE/SCAN/--bigkeys**）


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
// src/test/java/test/test20/test/Test13.java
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

### 6.5 深水收口：诊断方法论闭环——五个环节串成流程

test01/test02 只是"会敲命令"；会看病，靠**把工具串成闭环**。类比：命令是听诊器和血检单，闭环是诊疗流程——**没有流程，器械再多也只是乱枪扫**。五环节：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    A["① 发现<br/>水位轮询 dbSize+INFO<br/>--bigkeys 定期巡检"] --> B["② 归因<br/>SLOWLOG 看命令指纹<br/>MEMORY USAGE 精测<br/>key 前缀反查调用点"]
    B --> C{"③ 分级<br/>影响面 = 单次成本 × 频次"}
    C -->|"大且热"| D1["P0：先挡读止血<br/>再拆 key 治本"]
    C -->|"大不热"| D2["P1：上线前体检口径<br/>排期拆分"]
    C -->|"台账/锁混进缓存实例"| D3["P0：拆实例（§4 口径）"]
    D1 --> E["④ 处置<br/>UNLINK 删 / 拆分 / 拆实例 / activedefrag"]
    D2 --> E
    D3 --> E
    E --> F["⑤ 回收<br/>同口径复测归零<br/>常态化巡检接管 + 复盘登记"]

    style A fill:#c8e6c9
    style F fill:#bbdefb
```

**每环节的出口判据**（什么算"这一步做完了"）：

| 环节 | 用什么（本篇哪节） | 出口判据 |
|------|-------------------|---------|
| **发现** | `dbSize`+`INFO memory` 轮询（§5/§6 test01）+ 定期 `--bigkeys`（§2） | 有嫌疑对象（key 名/命令形态） |
| **归因** | SLOWLOG（§3）+ `MEMORY USAGE`（§2.6）+ 前缀反查（§3） | 能说出"哪条命令、哪个 key、哪个调用点" |
| **分级** | §2.8 影响面 + §4 台账/缓存口径 | P0-P3 定级，含"谁先谁后" |
| **处置** | §2.7 UNLINK + 拆分（04/12 篇）+ 拆实例（§4） | 病灶移除**且根因同步修**（拆流/设 TTL/换策略） |
| **回收** | 复测（test01/test02 再跑一遍）+ 巡检接管 | 同口径指标归零 + 复盘有登记 |

**三工具盲区总表**——闭环靠工具，但**每个工具都有看不见的地方**，补位手段要提前知道：

| 工具 | 能看见 | 盲区 | 补位 |
|------|--------|------|------|
| `--bigkeys` | 各类型元素个数的极端值 + 平均（§2） | **字节口径要另测**（集合类的"大"按元素数）；每类型只报极端值，Top-1 以下全看不见；热不热不知道；结果是扫描那一瞬间的时点近似 | `MEMORY USAGE` 精测 + §2.8 热维度 |
| `MEMORY USAGE` | 单 key 字节（估计值，§2.6） | 默认采样 5 是估计不是精测；只答单 key 不答全库；全采样本身是 `@slow` 命令 | 离线精测 `SAMPLES 0`；全库水位走 §5 |
| SLOWLOG | 超阈值命令的指纹/耗时/key（§3） | **不含客户端身份**；阈值以下的慢看不见；环形缓冲会被新记录冲掉旧证据；**fork（RDB 保存）/AOF 重写/换页这类"非命令延迟"根本不进慢日志**；客户端侧序列化与网络耗时不在其中 | 阈值调严留证据（纪律②）+ 应用侧 tracing + `LATENCY HISTORY` 看服务端事件延迟（[LATENCY HISTORY](https://redis.io/docs/latest/commands/latency-history/)） |

**闭环跑通一遍，§2-§5 的命令清单就变成了流程**——下次延迟抖动，你手里不是一堆命令，而是一条从"发现"走到"回收"的固定路径。

> **一问自查**：SLOWLOG 为什么抓不到"RDB 保存期间的延迟尖峰"？该用什么补位？（答不上 → 回看本节总表：**fork/重写不是命令，不进慢日志；用 LATENCY 系列看服务端事件延迟**）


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
