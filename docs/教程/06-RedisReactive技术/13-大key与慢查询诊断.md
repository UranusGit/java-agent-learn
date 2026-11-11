# 教程 06-RedisReactive技术：Redis Reactive 技术 — 13-大key与慢查询诊断

> **定位**：前面各篇讲"怎么用对"，本篇讲"用错了怎么查"——Redis 的三类常见病灶： **大 key**（一个 key 装了太多数据，删除/迁移/读取全卡）、 **慢命令**（`KEYS` 全库扫、超大集合的范围读）、 **内存压力**（逼近 maxmemory 后开始淘汰你以为是台账的数据）。诊断走统一的三出口： **redis-cli 命令、应用日志、应用诊断端点**——本篇还用 `ReactiveServerCommands`（javap 实证）把服务端状态拉进自己的诊断代码，让"Redis 健康度"成为可编程读取的接口。 **前置**：[00-总览与环境搭建]、[03-Bitmap与HyperLogLog与GEO] §2.2（execute 逃生口）、[05-PubSub与键空间管理] §5（SCAN 与 KEYS 的禁令出处）。
>
> **API 口径**：spring-data-redis 4.1.0，javap 实证逐条标注；诊断命令为 redis-cli 侧（SLOWLOG/MEMORY/--bigkeys），引官方文档口径。
> **demo**：新建 `test`（test01-test09——test03-test09 为 §9 企业级场景增补）。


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
// Mono<Properties> getConfig(String pattern) // CONFIG GET（运行时读服务端配置；4.1.0 返回 Properties：键=参数名、值=当前值——按 javap 修正，旧口径 Mono<String> 编译不过）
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

import java.util.Properties;   // ★ 本步新增：getConfig/info 返回 Mono<Properties>（§5 javap 口径），test02 与 §9 场景共用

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
        // getConfig 4.1.0 返回 Mono<Properties>（键=参数名、值=当前值）——按 javap 修正，旧口径 Mono<String> 编译不过
        Properties policy = redis.execute((ReactiveRedisConnection conn) ->
                conn.serverCommands().getConfig("maxmemory-policy")).next().block();
        Properties slowlog = redis.execute((ReactiveRedisConnection conn) ->
                conn.serverCommands().getConfig("slowlog-log-slower-than")).next().block();
        System.out.println("maxmemory-policy = " + policy.getProperty("maxmemory-policy"));            // 预期 noeviction
        System.out.println("slowlog 阈值(µs) = " + slowlog.getProperty("slowlog-log-slower-than"));      // 预期 10000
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

## 9. 企业级应用场景（test03 - test09 增补）

> **读法导览**：§1-§6 回答"Redis 病了怎么查"（诊断判断题），本节回答"真实行业现场里三类病灶长什么样、诊断出口怎么落进自己的代码"（行业现场题）。七个重点场景的方法（`test03`-`test09`）接在本篇 test02 之后追加进 `Test13` 类，**可整段复制进类体**；需要的新 import 在各场景代码块前文字列出（`Properties` 已由 §6 类骨架引入，不再重复列）。IDE 绿三角或 `mvn test -Dtest='test.test20.test.Test13#test03'` 单跑一个方法，控制台对预期输出。所有 key 统一走 `demo.redis:scn:bk13:` 前缀（bk13 = 本篇 13 号的巡检分域，00 篇 §4 前缀分域的现场执行），每个方法起手一行清场、收尾摘除演示 key——重复跑输出与文档逐字一致。确需本篇未展开的支撑 API/知识点（SCAN、STRLEN、TYPE、SCARD/HLEN、getConfig 单 pattern 的实测坑、SLOWLOG 无响应式封装的边界）都在首次出现处按 javap/实测给了一行规格。

### 9.1 场景速查总表（按行业）

| 行业 | 现场 | 卡点 | 落点 |
|------|------|------|------|
| 电商 | 大促页面上线前，给页面片段/活动规则缓存做"大 value 体检" | 没人量过 value 字节，膨胀到延迟抖动才被发现 | §2 参考线 + SCAN 前缀巡检（§5）→ 场景一 |
| 内容平台/网盘 | 秒传指纹、分享文案等超长字符串悄悄膨胀 | `--bigkeys` 只报每类型 Top 几个，域内膨胀抓不全 | §6.5 工具盲区表 + 前缀扫描 → 场景一 |
| 社交/IM | 用户标签集、会话属性 Hash 长到几千字段 | 只看"内容长不长"漏掉元素个数维度的危险 | §2.6 双维度判定 → 场景二 |
| 游戏 | 全服排行 ZSet 单榜数十万成员，全量 RANGE 卡库 | 元素数没人盯，HGETALL/DEL 都是 O(N) | §2.6 元素数 O(1) 核查 → 场景二 |
| AI/Agent 平台 | 对话接口 P99 飙涨，SLOWLOG 只见命令指纹不见"谁发的" | 偶发慢命令被环形缓冲冲掉，归因缺命令画像 | §3 指纹反查 + `info("commandstats")`（§5）→ 场景三 |
| SaaS 多租户 | 租户会话堆积，实例内存周环比 +40% | §4 的关键字段散在 INFO 各行，读数不可编程 | §4 INFO memory 字段 + §5 出口 → 场景四 |
| 直播 | 礼物榜单 key 单分片 QPS 打满，加机器无效 | `--hotkeys` 要 LFU 策略才可信，命令维度到不了 key | §2.5 应用侧观测行 → 场景五 |
| 出行/本地生活 | 司机位置、热区 key 访问高度集中 | 头部集中度没人量，扩容分片也救不了 | §2.5 判据 + 计数采样 → 场景五 |
| 金融/支付 | 授信幂等台账与商品缓存混在同一实例 | 台账配了 `allkeys-lru` = 配额重置类资损（§4） | §4 淘汰策略口径 → 场景六 |
| 广告营销 | 防刷计数器被静默淘汰，风控悄悄失效 | 策略漂移没人核对，CONFIG 状态不可编程读 | §4 + getConfig 逐参数（§5）→ 场景六 |
| 云服务/运维 | 夜间延迟抖动，白天没人盯渐变水位 | 巡检靠人肉敲命令，夜里无人执行 | §6.5 闭环"发现"环节 → 场景七 |
| IoT/智能制造 | 设备遥测批量写入，单 key 队列越积越长 | 写入方不量自己写出的 key 有多大 | §2 参考线 + UNLINK 判据（§2.7）→ 场景一/二 |
| 政务/医疗 | 挂号高峰期慢命令拖垮全库 | 值班把 `KEYS *` 当诊断命令用（§3.5 的坑） | §3.5 正确姿势表 + 场景三 |
| 电商秒杀 | 库存 key 又大又热——§2.8 的 P0 象限 | 单次成本 × 频次双高，先挡读还是先拆分排不对 | §2.8 影响面判据 + 场景五 |
| 音视频 | 转码任务 List 积压后体积失控 | 只看任务条数不看元素体积 | §2.6 双维度 → 场景二 |

### 9.2 场景一：电商大促页面上线前体检——SCAN 前缀巡检圈大 value（test03）

**业务现场**：电商大促前一周，运营要把商品详情页片段、活动规则文案这类 String 大 value 灌进"页面缓存"域（前缀 `page:`）。上线评审要求给这个域出一份"大 key 体检报告"——手上只有前缀，没有嫌疑名单。

**痛点**：上线前没人量过 value 的字节数，膨胀往往到延迟抖动才被发现；`redis-cli --bigkeys` 只报**每类型 Top 几个**（§6.5 盲区表），前缀域内的中等膨胀抓不全；值班想"看看这个域里都有什么"时敲 `KEYS page:*`，诊断动作自己变成事故（§3.5）。

**落点**：§2 的"多大算大"参考线（**String 超 10KB**）+ §5 的应用侧出口。本场景补三个支撑 API（spring-data-redis 4.1.0 javap 实证）：`Flux<K> scan(ScanOptions)`（`ReactiveRedisTemplate`，SCAN 游标增量遍历——服务端一桶一桶放行匹配 key、随时可停，正是 §3.5 表里"某前缀有哪些 key"的安全形态；参数用 `ScanOptions.scanOptions().match("前缀*").count(每批个数).build()` 构造）；`Mono<Long> opsForValue().size(K)`（STRLEN：String value 的**字节长度**，不拉回内容）；`Mono<DataType> type(K)`（`ReactiveRedisOperations`，TYPE：key 的结构类型；`DataType.code()` 返回小写码 `string`/`list`/`set`/`hash`/`zset`/`stream`）。

**设计要点**：

- **巡检用 SCAN 不用 KEYS**（§3.5）——`match` 只省网络传输、不省服务端遍历（05 篇 §5），所以 `count` 给中等值并接受"遍历全库"的成本，巡检保持**低频**
- **量字节用 STRLEN 不拉回 value**——把 20KB 内容取回客户端再 `length()`，等于把"量身高"变成"把人扛回来量"
- **参考线写死在代码里**（10240 字节）——巡检报告的判据要可执行，"看起来挺大"不是判据
- **测完的大 key 用 `UNLINK` 摘除**（§2.7）——大 value 的 `DEL` 也是 O(值长)，摘除走 O(1)+后台回收

```java
// src/test/java/test/test20/test/Test13.java —— 类体内新增（场景追加；本方法需要新 import：org.springframework.data.redis.core.ScanOptions）
    // ★ 场景追加：大 key 巡检——SCAN 圈前缀 + STRLEN 逐 key 量字节，超 10KB 参考线即标记
    @Test
    void test03() {
        String bigKey = "demo.redis:scn:bk13:page:detail-9001";      // 巡检域：页面缓存（bk13 分域，只属本篇）
        String midKey = "demo.redis:scn:bk13:page:activity-1111";
        String tinyKey = "demo.redis:scn:bk13:page:rule-text";
        redis.unlink(bigKey, midKey, tinyKey).block();               // 起手清场：重复跑输出与本节预期逐字一致
        redis.opsForValue().set(bigKey, "x".repeat(20 * 1024)).block();      // 20480 字节的页面片段（大 value 嫌疑体）
        redis.opsForValue().set(midKey, "y".repeat(4096)).block();           // 4096 字节的活动规则
        redis.opsForValue().set(tinyKey, "hello").block();                   // 5 字节的兜底文案
        System.out.println("== 巡检报告（参考线：String 超 10240 字节，§2） ==");
        redis.scan(ScanOptions.scanOptions().match("demo.redis:scn:bk13:page:*").count(500L).build())
                .collectList().block().stream().sorted()     // SCAN 返回序不保证——排序只为报告可逐字核对
                .forEach(key -> {
                    String type = redis.type(key).block().code();        // TYPE：结构类型小写码
                    Long bytes = redis.opsForValue().size(key).block();  // STRLEN：字节长度（不拉回内容）
                    String verdict = bytes > 10240 ? "  <-- 超参考线：按拆分口径处理（大内容外置、key 里放引用）" : "";
                    System.out.println(key + "  type=" + type + "  bytes=" + bytes + verdict);
                });
        // §2.7：大 value 摘除走 UNLINK——主线程 O(1) 摘除，内存回收挪到后台线程
        Long unlinked = redis.unlink(bigKey).block();
        System.out.println("UNLINK 受理个数 = " + unlinked);
        redis.unlink(midKey, tinyKey).block();                       // 收尾清场
    }
```

**验证**：跑 `test03`，预期控制台输出（逐字）：

```
== 巡检报告（参考线：String 超 10240 字节，§2） ==
demo.redis:scn:bk13:page:activity-1111  type=string  bytes=4096
demo.redis:scn:bk13:page:detail-9001  type=string  bytes=20480  <-- 超参考线：按拆分口径处理（大内容外置、key 里放引用）
demo.redis:scn:bk13:page:rule-text  type=string  bytes=5
UNLINK 受理个数 = 1
```

失败排查：巡检少 key → `match` 前缀拼错（逐字对 `demo.redis:scn:bk13:page:*`）；bytes 为 null → `type` 不是 string 时 STRLEN 返回空 Mono（本域 key 全是 string——混入其他类型时先按 `type` 分支）；重复跑多出 UNLINK 受理 0 → 起手清场漏了。

### 9.3 场景二：社交/游戏集合类大 key——元素数 × 单元素大小双维度确诊（test04）

**业务现场**：社交平台的"用户标签集"（Set）与游戏的"会话属性"（Hash）——运营反馈下午三点起某接口变慢，`--bigkeys` 采样圈到一个 Set 和一个 Hash，但报告只给"Biggest Set found ... with 6000 members"一行，要确诊它们危险在哪、是拆是删。

**痛点**：§2.6 的坑——只看"内容长不长"对集合类不成立。集合类的危险度由**元素个数**决定：`HGETALL`/`SMEMBERS`/`DEL` 都是 O(N)，N = 元素个数；而**单元素大小**决定拆分方案——两者要一起量，漏一个维度结论就是错的。

**落点**：§2.6 双维度判定表的应用侧落地（字节维度的 `MEMORY USAGE` 无响应式封装、且默认采样是估计值——元素数维度走 O(1) 命令做主判据）+ §2.7 的 UNLINK 判据收尾。支撑 API（javap 实证）：`Mono<Long> opsForSet().size(K)`（SCARD：Set 元素个数，O(1) 计数器）；`Mono<Long> opsForHash().size(H)`（HLEN：Hash 字段个数，O(1)）；`Mono<HV> opsForHash().get(H, Object)`（HGET：取单字段）；`Mono<Long> opsForSet().add(K, V...)`（SADD 批量登记，返回新增个数）；`Mono<Boolean> opsForHash().putAll(H, Map)`（HSET 批量写）——四种结构的读写本体在 [教程 06-RedisReactive技术/02-五种数据类型操作]，本场景只作诊断测量用。

**设计要点**：

- **元素数是危险度主判据**：超 §2 参考线（集合类超 5000 元素）就该拆；O(1) 的 SCARD/HLEN 可以高频量，全量遍历（HGETALL/SMEMBERS）才是 O(N)——确诊后**别顺手全量拉**
- **单元素大小决定拆分方案**：单元素小、个数大（标签集）→ 按 N 维度拆分桶；单元素都大（整段 JSON）→ 拆字段/大内容外置（04/12 篇）
- **HGETALL 的往返账也算进来**：2000 字段的 Hash 即使未超参考线，一次 `entries` 也是 2000 字段的网络+反序列化（12 篇纪律）
- **摘除用 UNLINK**（§2.7）：删完 `used_memory` 不立刻降是后台回收延迟，不是失败

```java
// src/test/java/test/test20/test/Test13.java —— 类体内新增（场景追加；本方法需要新 import：
// java.util.HashMap、java.util.Map、java.util.stream.IntStream）
    // ★ 场景追加：集合类大 key 双维度确诊——SCARD/HLEN 量元素数 + 单元素读回测长
    @Test
    void test04() {
        String setKey = "demo.redis:scn:bk13:tag-set";       // 用户标签集（模拟超线体）
        String hashKey = "demo.redis:scn:bk13:attr-hash";    // 会话属性 Hash（模拟接近线体）
        redis.unlink(setKey, hashKey).block();               // 起手清场
        String[] tags = IntStream.rangeClosed(0, 5999).mapToObj(i -> "tag-" + i).toArray(String[]::new);
        redis.opsForSet().add(setKey, tags).block();         // SADD 一次登记 6000 个成员
        Map<String, String> attrs = new HashMap<>();
        IntStream.rangeClosed(0, 1999).forEach(i -> attrs.put("f" + i, "v-" + i + "-payload"));
        redis.opsForHash().putAll(hashKey, attrs).block();   // HSET 批量写 2000 个字段
        System.out.println("== 集合类大 key 双维度确诊（§2.6） ==");
        Long setCount = redis.opsForSet().size(setKey).block();          // SCARD：O(1) 计数器，不遍历
        System.out.println(setKey + "  元素数(SCARD) = " + setCount + "  -> 超 5000 参考线 = " + (setCount > 5000));
        System.out.println("  单成员样本 \"" + tags[0] + "\"（" + tags[0].length() + " 字节）——成员小、个数大：按 N 维度拆分桶");
        Long hashCount = redis.opsForHash().size(hashKey).block();       // HLEN：O(1) 计数器
        System.out.println(hashKey + "  字段数(HLEN) = " + hashCount + "  -> 未超参考线，但 entries 一次 2000 字段往返要算账（12 篇）");
        String sample = (String) redis.opsForHash().get(hashKey, "f0").block();   // HGET 取单字段测长，不全量拉
        System.out.println("  单字段样本 f0 = \"" + sample + "\"（" + sample.length() + " 字节）");
        System.out.println("UNLINK 摘除个数 = " + redis.unlink(setKey, hashKey).block());   // §2.7：集合类摘除走 UNLINK
    }
```

**验证**：跑 `test04`，预期控制台输出（逐字）：

```
== 集合类大 key 双维度确诊（§2.6） ==
demo.redis:scn:bk13:tag-set  元素数(SCARD) = 6000  -> 超 5000 参考线 = true
  单成员样本 "tag-0"（5 字节）——成员小、个数大：按 N 维度拆分桶
demo.redis:scn:bk13:attr-hash  字段数(HLEN) = 2000  -> 未超参考线，但 entries 一次 2000 字段往返要算账（12 篇）
  单字段样本 f0 = "v-0-payload"（11 字节）
UNLINK 摘除个数 = 2
```

失败排查：SCARD/HLEN 对不上 → 起手清场漏了，前次残留成员还在（SADD 只增不减）；想看字节口径 → `MEMORY USAGE` 归 redis-cli 出口（§2.6，无响应式封装且默认是采样估计值）。

### 9.4 场景三：AI/Agent 平台慢命令画像——commandstats 拉进诊断代码（test05）

**业务现场**：AI Agent 平台值班群报"上午十点起对话接口 P99 从 200ms 涨到 900ms"。SLOWLOG（§3）里翻到几条慢命令指纹，但要回答"**哪类命令**在烧服务端 CPU"并把这个归因做进值班工具——诊断出口得能被自己的代码拉取。

**痛点**：SLOWLOG 只记**超阈值**命令、不含客户端信息（§3），偶发慢命令还可能被环形缓冲冲掉旧证据（§6.5 盲区表）；应用侧要的是"**所有命令**的调用次数与累计耗时画像"——这个维度在 `INFO commandstats`（§2.5 抓手表"实时访问统计"行的命令维度）。

**落点**：§5 应用侧出口的 `info(section)`——section 取 `"commandstats"`；`getConfig` 确认慢日志阈值口径。两个支撑知识点（javap + 实测）：① `info("commandstats")` 返回的 Properties 键形如 `cmdstat_mget`、值为 `calls=调用次数,usec=累计耗时微秒,usec_per_call=单次均值,...`——**全部命令**的实例累计画像，不限慢命令；② **SLOWLOG 无响应式 API 封装**——`ReactiveServerCommands` 全量 javap 零 slowlog 命中，`SLOWLOG GET` 只能留在 redis-cli 出口（§3），应用侧的命令维度画像由 commandstats 承担——"三出口"的分工在这里显形。

**设计要点**：

- **commandstats 记所有命令不限慢命令**——定位"哪类命令在烧 CPU"比 SLOWLOG 的"单条慢指纹"更适合巡检画像
- **calls/usec 是实例启动（或 `CONFIG RESETSTAT`）以来的累计值**——复跑会累加，绝对值以实测为准，看的是**相对占比**与增量
- **归因仍走 §3 的前缀反查**——commandstats 告诉你"哪类命令"，"谁发的"要拿指纹回代码 grep（00 篇前缀分域救场）
- **getConfig 一调一参**——`getConfig(pattern)` 的 pattern 是**单个**参数名/通配式（实测坑：把 redis-cli 的"CONFIG GET 参数 参数"多参数习惯带进来，整串会被当成一个不存在的参数名，回**空 Properties → null**）；多开关核对就是多次调用，每次一个 CONFIG GET 往返

```java
// src/test/java/test/test20/test/Test13.java —— 类体内新增（场景追加；本方法需要新 import：java.util.List）
    // ★ 场景追加：慢命令画像——info("commandstats") 全命令画像 + getConfig 阈值口径确认
    @Test
    void test05() {
        String hashKey = "demo.redis:scn:bk13:watch-hash";
        redis.unlink(hashKey).block();                       // 起手清场
        redis.opsForHash().putAll(hashKey, Map.of("h1", "a", "h2", "b")).block();
        redis.opsForHash().entries(hashKey).collectList().block();    // 故意跑一条 HGETALL——等下在画像里找到它
        redis.opsForValue().multiGet(List.of(hashKey)).block();       // 一条 MGET（multiGet(Collection) 单参 javap 实证）
        Properties stats = redis.execute((ReactiveRedisConnection conn) ->
                conn.serverCommands().info("commandstats")).next().block();
        System.out.println("== 命令画像（实例累计，calls/usec 以实测为准） ==");
        stats.stringPropertyNames().stream()
                .filter(k -> k.equals("cmdstat_hgetall") || k.equals("cmdstat_mget"))
                .sorted()
                .forEach(k -> System.out.println(k + " = " + stats.getProperty(k)));
        // getConfig 一调一参（实测坑：空格分隔整串 = 一个不存在的参数名，回空 Properties）——两个开关两次调用
        Properties threshold = redis.execute((ReactiveRedisConnection conn) ->
                conn.serverCommands().getConfig("slowlog-log-slower-than")).next().block();
        Properties maxLen = redis.execute((ReactiveRedisConnection conn) ->
                conn.serverCommands().getConfig("slowlog-max-len")).next().block();
        System.out.println("慢日志阈值(µs) = " + threshold.getProperty("slowlog-log-slower-than")
                + "，容量 = " + maxLen.getProperty("slowlog-max-len") + "（SLOWLOG GET 归 redis-cli 出口，§3）");
        redis.unlink(hashKey).block();                       // 收尾清场
    }
```

**验证**：跑 `test05`，预期控制台输出（画像行的 calls/usec 随实例历史累加，**以实测为准**；键名与格式逐字固定）：

```
== 命令画像（实例累计，calls/usec 以实测为准） ==
cmdstat_hgetall = calls=3,usec=152,usec_per_call=50.67,rejected_calls=0,failed_calls=0
cmdstat_mget = calls=2,usec=12,usec_per_call=6.00,rejected_calls=0,failed_calls=0
慢日志阈值(µs) = 10000，容量 = 128（SLOWLOG GET 归 redis-cli 出口，§3）
```

失败排查：画像里找不到 `cmdstat_hgetall` → 该命令在实例上从未跑过（commandstats 只列跑过的命令——先跑一次再画像，正是本方法先 `entries` 后画像的原因）；阈值读到 null → CONFIG GET 参数名拼错，**或把 redis-cli 的"空格分隔多参数"习惯带了进来**（整串当一个参数名 → 空 Properties → null——getConfig 一调一参，多开关分开调）。

### 9.5 场景四：SaaS 租户堆积内存压力核查——INFO memory 四字段读数（test06）

**业务现场**：SaaS 多租户平台把全部租户的会话状态堆在一个 Redis 实例里，运维贴来告警"实例内存周环比 +40%"。容量评审会前，值班要出一份"内存四字段读数"——而且读数出口要进诊断代码，不能靠人肉 redis-cli 贴截图。

**痛点**：§4 的四个关键字段（当前用量/上限/碎片率/淘汰策略）散在 `INFO memory` 的几十行里，人工 grep 慢且不可编程；最大的坑是 **maxmemory=0 未设上限**——学习态与灰度实例没人设上限，OOM 前没有任何告警，容量评审根本不知道要看这个数。

**落点**：§4 的 INFO memory 关键字段清单 + §5 的 `info("memory")` 应用侧出口（test01 已实证的 API，本场景把"打两行读数"升级成"带判读的核查报告"）——判读口径全部来自 §4：水位对照 maxmemory、碎片率 >1.5 是参考线、淘汰策略核对交给场景六。

**设计要点**：

- **四个字段一次 `info("memory")` 全拿到**——别分四次调（§7 纪律③：诊断命令也要算成本）
- **maxmemory=0 的判读写进代码**——"未设上限"是最危险的静默状态，监控体系容易漏配这条
- **碎片率 >1.5 只是参考线**：容器/宿主机差异大，§4 口径是"持续超线才考虑 activedefrag/重启"，单次读数超线先持续观察
- **本方法只读不写**——§5 红线：诊断代码全部只读

```java
// src/test/java/test/test20/test/Test13.java —— 类体内新增（场景追加；无新 import——Properties §6 已引入）
    // ★ 场景追加：内存压力核查——INFO memory 四字段一次拉取 + §4 口径判读
    @Test
    void test06() {
        Properties mem = redis.execute((ReactiveRedisConnection conn) ->
                conn.serverCommands().info("memory")).next().block();
        String used = mem.getProperty("used_memory_human");              // 当前用量
        String max = mem.getProperty("maxmemory_human");                 // 上限（0B = 未设上限）
        String frag = mem.getProperty("mem_fragmentation_ratio");        // 碎片率
        System.out.println("== 内存压力核查（§4 四字段；数值以实测为准） ==");
        System.out.println("当前用量 used_memory = " + used);
        System.out.println("上限 maxmemory = " + max
                + ("0B".equals(max) ? "  <-- 未设上限：OOM 前零告警，生产必须设（§4）" : ""));
        System.out.println("碎片率 mem_fragmentation_ratio = " + frag
                + (Double.parseDouble(frag) > 1.5 ? "  <-- 超 1.5 参考线：持续超线再处置（§4 口径）" : "（≤1.5，健康）"));
        System.out.println("淘汰策略 maxmemory_policy = " + mem.getProperty("maxmemory_policy")
                + "（口径核对 → 场景六）");
    }
```

**验证**：跑 `test06`，预期控制台输出（数值随实例状态浮动，**以实测为准**；判读分支的触发条件固定）：

```
== 内存压力核查（§4 四字段；数值以实测为准） ==
当前用量 used_memory = 2.90M
上限 maxmemory = 0B  <-- 未设上限：OOM 前零告警，生产必须设（§4）
碎片率 mem_fragmentation_ratio = 10.22  <-- 超 1.5 参考线：持续超线再处置（§4 口径）
淘汰策略 maxmemory_policy = noeviction（口径核对 → 场景六）
```

失败排查：`getProperty` 拿到 null → INFO 字段名逐字对（`used_memory_human`/`maxmemory_human`/`mem_fragmentation_ratio`/`maxmemory_policy`，§6 失败排查同款）；碎片率解析报错 → 个别部署版本该字段带异常值，先打印原文再判读。

### 9.6 场景五：直播/出行热 key 定位——应用侧计数采样（test07）

**业务现场**：直播平台的礼物榜单 key、出行平台的司机热区 key——网关侧报"某 Redis 分片 QPS 打满，其他分片闲置"。§2.5 讲过：key 落在哪个槽是固定的，**扩容加机器救不了**；要找出"哪个 key 被打爆"，而且答案要对齐业务语义（哪个活动/哪个主播）。

**痛点**：`redis-cli --hotkeys` 需要 LFU 淘汰策略才可信（§2.5 表，LRU 下结果不可信）；commandstats 只到"哪类命令"不到"哪个 key"；最准的抓手是 §2.5 表的**应用侧观测**行——在数据访问层按 key 打点计数，直接对齐业务。

**落点**：§2.5 的应用侧观测行——在读路径上包一层 `ConcurrentHashMap<String, LongAdder>` 按 key 计数（纯 Java，**零新 Redis API**），对计数榜排序输出头部集中度；处置方向按 §2.5 判据（读热 → 本地缓存挡读）与 §2.8 影响面（单次成本 × 频次）。

**设计要点**：

- **用 `LongAdder` 不用 `AtomicLong`**——计数是高频写单点竞争场景，LongAdder 分段累加把竞争摊开，打点本身不成为新热路径
- **计数是采样不是全量**——生产按概率采样 1% 也够排榜；全量打点等于给每个读多加一段内存操作，先量自己的成本
- **榜单看头部集中度**——top-1 占比比绝对值更能说明"挤"（§2.5：读热挡读、写热拆片）
- **榜单输出接动作**——打印行带处置方向，值班拿到的不是数字是决策（§2.5 三板斧其一）

```java
// src/test/java/test/test20/test/Test13.java —— 类体内新增（场景追加；本方法需要新 import：
// java.util.concurrent.ConcurrentHashMap、java.util.concurrent.atomic.LongAdder）
    // ★ 场景追加：热 key 定位——读路径包一层计数，按 key 排榜看头部集中度
    @Test
    void test07() {
        List<String> keys = List.of(
                "demo.redis:scn:bk13:hot:gift-rank",     // 礼物榜单（模拟被打爆的头部 key）
                "demo.redis:scn:bk13:hot:room-88",
                "demo.redis:scn:bk13:hot:room-66",
                "demo.redis:scn:bk13:hot:room-11");
        keys.forEach(k -> redis.opsForValue().set(k, "v").block());   // 起手建 key（写即覆盖，重复跑输出一致）
        ConcurrentHashMap<String, LongAdder> counter = new ConcurrentHashMap<>();   // 数据访问层打点：key -> 读取次数
        Map<String, Integer> sim = Map.of(               // 模拟 40 次访问的集中分布（真实系统里这是自然流量）
                keys.get(0), 25, keys.get(1), 8, keys.get(2), 5, keys.get(3), 2);
        sim.forEach((key, times) -> {
            for (int i = 0; i < times; i++) {
                redis.opsForValue().get(key).block();    // 真实读一次（值不打印——打点才是本场景的主角）
                counter.computeIfAbsent(key, k -> new LongAdder()).increment();
            }
        });
        System.out.println("== 热 key 计数榜（应用侧采样，共 40 次访问） ==");
        counter.entrySet().stream()
                .sorted((a, b) -> Long.compare(b.getValue().sum(), a.getValue().sum()))   // 次数降序排榜
                .forEach(e -> System.out.println(e.getKey() + "  被读 " + e.getValue().sum() + " 次"));
        long top1 = counter.get(keys.get(0)).sum();
        System.out.println("top-1 占比 = " + (top1 * 100 / 40) + "% -> 读热：本地缓存挡读（§2.5 板斧一），扩容加机器救不了");
        redis.unlink(keys.toArray(new String[0])).block();            // 收尾清场
    }
```

**验证**：跑 `test07`，预期控制台输出（逐字）：

```
== 热 key 计数榜（应用侧采样，共 40 次访问） ==
demo.redis:scn:bk13:hot:gift-rank  被读 25 次
demo.redis:scn:bk13:hot:room-88  被读 8 次
demo.redis:scn:bk13:hot:room-66  被读 5 次
demo.redis:scn:bk13:hot:room-11  被读 2 次
top-1 占比 = 62% -> 读热：本地缓存挡读（§2.5 板斧一），扩容加机器救不了
```

失败排查：榜单次序不对 → 排序比较器写反（降序是 `b` 减 `a`）；重复跑计数翻倍 → 打点计数器在方法内新建（每轮巡检从零起榜——生产放定时任务里同理，每轮新建）。

### 9.7 场景六：金融台账实例淘汰策略核查——getConfig 逐参数核对（test08）

**业务现场**：金融/广告平台的"防刷计数器 + 授信幂等台账"和"商品详情缓存"原本混在同一个 Redis 实例。容量评审定下拆分方案：缓存类拆出去，台账实例定策略。拆之前，要先把当前实例的策略**读回来核对**——§4 的口径（台账绝不能配 `allkeys-lru`，被 LRU 淘汰的配额计数器等于配额重置）要变成可编程的核查。

**痛点**：淘汰策略是 CONFIG 层面的运行时配置，没人知道上一次变更后它处于什么状态——策略漂移是低频但致命的配置回归；而且逐个参数取一回就是一次往返，核查工具要一次拿全。

**落点**：§4 淘汰策略口径 + §5 的 `getConfig` 应用侧出口。支撑知识点（javap + 实测）：`getConfig(pattern)` 的 pattern 是**单个**参数名（CONFIG GET 的多参数写法是 redis-cli 侧形态——响应式面一调一参，实测带空格整串会被当成一个不存在的参数名、回空 Properties）；返回形态 = §6 已修正的 `Mono<Properties>`（键 = 参数名、值 = 当前值）——两个开关就是两次调用。

**设计要点**：

- **判读写成分支**：`noeviction` → 台账口径安全（写满拒绝、OOM 报错可见）；`allkeys-*` → 缓存口径，台账数据混在本实例就是资损（§4）；`volatile-*` → 只淘汰带 TTL 的 key，无 TTL 台账仍会顶爆内存
- **`maxmemory=0` + `noeviction` = "不淘汰也不设限"**——台账语义安全但容量裸奔，评审结论要同时给两条
- **CONFIG SET 永远不进应用代码**（§5 红线）——核查出口只读，改配置归运维变更单
- **核对可复跑、可入值守**（场景七）——策略漂移就该由定时巡检抓，不该等资损事故抓

```java
// src/test/java/test/test20/test/Test13.java —— 类体内新增（场景追加；无新 import——Properties §6 已引入）
    // ★ 场景追加：淘汰策略核查——getConfig 逐参数核对 + §4 口径分支判读
    @Test
    void test08() {
        // getConfig 一调一参（实测坑：空格分隔整串 = 一个不存在的参数名，回空 Properties）——两个开关分两次调用
        Properties memCfg = redis.execute((ReactiveRedisConnection conn) ->
                conn.serverCommands().getConfig("maxmemory")).next().block();             // 字节形态（0 = 未设上限）
        Properties policyCfg = redis.execute((ReactiveRedisConnection conn) ->
                conn.serverCommands().getConfig("maxmemory-policy")).next().block();
        String max = memCfg.getProperty("maxmemory");
        String policy = policyCfg.getProperty("maxmemory-policy");
        System.out.println("== 淘汰策略核查（§4 口径） ==");
        System.out.println("maxmemory = " + max + " 字节" + ("0".equals(max) ? "（未设上限）" : ""));
        String verdict;
        if ("noeviction".equals(policy)) {
            verdict = "台账口径安全：内存到顶写报错（OOM 报错可见），不会静默淘汰配额/幂等数据";
        } else if (policy.startsWith("allkeys")) {
            verdict = "缓存口径：冷数据可丢——台账/配额/锁混在本实例 = 资损（被 LRU 淘汰的计数器等于配额重置，§4）";
        } else {
            verdict = "volatile 系：只淘汰带 TTL 的 key——无 TTL 台账仍会顶爆内存，先补 TTL 分域再评估（§4）";
        }
        System.out.println("maxmemory-policy = " + policy + " -> 判读：" + verdict);
    }
```

**验证**：跑 `test08`，预期控制台输出（本机实例实测形态；其他实例按实际配置走对应分支）：

```
== 淘汰策略核查（§4 口径） ==
maxmemory = 0 字节（未设上限）
maxmemory-policy = noeviction -> 判读：台账口径安全：内存到顶写报错（OOM 报错可见），不会静默淘汰配额/幂等数据
```

失败排查：读到 null → CONFIG GET 参数名拼错，**或把"空格分隔多参数"的 redis-cli 习惯带了进来**（整串当一个参数名 → 空 Properties → null——一调一参，分开调）；判读分支不进预期分支 → 对照 §4 口径表核对 policy 原文。

### 9.8 场景七：云值守夜巡——三轮巡检 + 超阈值告警输出（test09）

**业务现场**：云平台/中台团队的 Redis 值守夜巡——延迟抖动多发生在夜里没人盯的时候，水位是**渐变**的（租户堆积一天涨一点）。值守程序低频轮巡，每轮做三件事：key 总数水位、内存四字段、上限核对，超阈值就打告警行接监控（§6.5 五环节的"发现"环节场景化）。

**痛点**：巡检靠人肉敲 §2-§4 命令，夜里没人执行；接监控体系前，阈值判据先用"控制台告警行"跑通——判据写死在代码里才可执行、可评审，"感觉慢了"不是告警；巡检命令本身的成本也要规划（§7 纪律③）。

**落点**：§6.5 闭环"发现"环节 + §5 的 `dbSize()`/`info("memory")`/`getConfig` 三出口组合——全部是本篇已实证 API，本场景把它们组装成"一轮巡检"的固定形态；告警行带 §4/§7 的处置方向。

**设计要点**：

- **阈值常量写死在代码顶部**——告警判据可执行、可评审，改阈值就是改常量（diff 可审计）
- **每轮只发两条命令**（INFO memory + DBSIZE，都便宜）——值守命令本身也要算成本，轮询保持分钟级（§7 纪律③；本 demo 用 200ms 只为演示三轮）
- **告警行带"该做什么"**——"告警：maxmemory 未设上限"后面跟动作（容量评审设上限），值班拿到的不是数字是清单
- **巡检全程只读**（§5 红线）——处置动作（UNLINK/拆分）不混进巡检循环，发现与处置分离（§6.5 各环节出口判据）

```java
// src/test/java/test/test20/test/Test13.java —— 类体内新增（场景追加；无新 import——Properties §6 已引入）
    // ★ 场景追加：诊断值守——低频轮巡三轮，超阈值打告警行（发现与处置分离）
    @Test
    void test09() throws InterruptedException {
        long dbSizeCap = 1_000_000L;                 // 值守阈值①：key 总数水位（查无 TTL 堆积，00 篇纪律②）
        double fragLine = 1.5;                       // 值守阈值②：碎片率参考线（§4）
        for (int round = 1; round <= 3; round++) {
            Properties mem = redis.execute((ReactiveRedisConnection conn) ->
                    conn.serverCommands().info("memory")).next().block();
            Long dbSize = redis.execute((ReactiveRedisConnection conn) ->
                    conn.serverCommands().dbSize()).next().block();   // DBSIZE：O(1) 计数器（§5）
            double frag = Double.parseDouble(mem.getProperty("mem_fragmentation_ratio"));
            String used = mem.getProperty("used_memory_human");
            String max = mem.getProperty("maxmemory_human");
            System.out.println("-- 第 " + round + " 轮：dbSize=" + dbSize + ", used=" + used
                    + ", max=" + max + ", frag=" + frag);
            if ("0B".equals(max)) {
                System.out.println("   [告警] maxmemory 未设上限 -> 容量评审设上限（§4：生产必须设）");
            }
            if (frag > fragLine) {
                System.out.println("   [告警] 碎片率 " + frag + " > " + fragLine
                        + " -> 持续超线再处置 activedefrag/重启（§4 口径）");
            }
            if (dbSize > dbSizeCap) {
                System.out.println("   [告警] key 总数 " + dbSize + " 超 " + dbSizeCap
                        + " -> 查无 TTL 堆积（00 篇纪律②）");
            }
            Thread.sleep(200);   // 演示轮询间隔 200ms；生产定时任务分钟级——巡检命令本身也要算成本（§7 纪律③）
        }
        System.out.println("值守结论：告警行即动作清单——巡检只读且低频（§5 红线 + §7 纪律③）");
    }
```

**验证**：跑 `test09`，预期控制台输出（读数随实例状态浮动，**以实测为准**；告警行按本机状态触发——本机 maxmemory 未设上限、碎片率超线，两条告警都在）：

```
-- 第 1 轮：dbSize=42, used=2.94M, max=0B, frag=10.22
   [告警] maxmemory 未设上限 -> 容量评审设上限（§4：生产必须设）
   [告警] 碎片率 10.22 > 1.5 -> 持续超线再处置 activedefrag/重启（§4 口径）
-- 第 2 轮：dbSize=42, used=2.94M, max=0B, frag=10.22
   [告警] maxmemory 未设上限 -> 容量评审设上限（§4：生产必须设）
   [告警] 碎片率 10.22 > 1.5 -> 持续超线再处置 activedefrag/重启（§4 口径）
-- 第 3 轮：dbSize=42, used=2.94M, max=0B, frag=10.22
   [告警] maxmemory 未设上限 -> 容量评审设上限（§4：生产必须设）
   [告警] 碎片率 10.22 > 1.5 -> 持续超线再处置 activedefrag/重启（§4 口径）
值守结论：告警行即动作清单——巡检只读且低频（§5 红线 + §7 纪律③）
```

失败排查：`Thread.sleep` 报未处理异常 → 方法签名补 `throws InterruptedException`（测试线程内 sleep 合法——EventLoop 里禁止，WebFlux 铁律）；三轮读数全相同 → 本机无写入方，属正常（值守看的是**跨轮趋势**，接入真实流量后渐变才显现）。

**一问自查**：电商上线前体检（前缀巡检）、社交标签集确诊（元素数）、Agent 平台慢命令归因（命令画像）、SaaS 内存评审（四字段读数）、直播热 key 排榜（应用侧计数）、金融台账策略核对（CONFIG 口径）、云值守夜巡（轮巡告警）——七个现场各用哪个出口（redis-cli / 应用侧 / 两者分工），"决定性判据"各一句话？（判据：SCAN+STRLEN 对 10KB 参考线 / SCARD·HLEN 对 5000 元素线 / commandstats 画像 + 前缀反查归因 / INFO memory 四字段 + maxmemory=0 红线 / LongAdder 排榜看头部集中度 / noeviction-vs-allkeys 分支 / 阈值常量 + 告警行即动作——其中"SLOWLOG 无响应式封装、归 redis-cli 出口"与"诊断全程只读"两处边界是本节新钉的两颗钉子。）

## 10. 回归验证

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
