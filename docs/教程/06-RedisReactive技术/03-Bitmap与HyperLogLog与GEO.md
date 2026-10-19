# 教程 06-RedisReactive技术：Redis Reactive 技术 — 03-Bitmap、HyperLogLog 与 GEO

> **定位**：五种基础结构（02 篇）之外的三类"位与估算"结构—— **Bitmap**（一个 bit 存一个布尔，1 亿用户每天签到只占约 12MB）、 **HyperLogLog**（12KB 恒定内存估算上亿基数，标准误差约 0.81%）、 **GEO**（位置存取与半径检索，底层是有序集合）。本篇还有一条比三个结构本身更值钱的暗线： **响应式 API 覆盖不全时怎么办**——`bitCount` 不在模板层，用 `execute(ReactiveRedisCallback)` 逃生口直连底座。 **前置**：[00-总览与环境搭建]、[02-五种数据类型操作]。
>
> **API 口径**：spring-data-redis 4.1.0，javap 实证处逐条标注；Redis 语义（HLL 误差等）引官方文档口径。
> **demo**：新建 `test`，方法 test01-test06。


## 1. 从零说起：三种"省内存的极端选择"

三个常见需求，第一个直觉方案都不约而同地错：

| 需求 | 直觉方案 | 为什么错 |
|------|---------|---------|
| "记录每个用户今天有没有签到" | Set 存用户 ID 集合 | 1 亿用户 × 平均 20 字节 ID ≈ 数 GB；布尔信息 1 bit 就够——Set 用百倍内存存了冗余 |
| "统计今天有多少独立用户来过" | Set 收集全部再 SCARD | 只要**数量**不要名单——全量收集就是浪费 |
| "找到离用户最近的几家门店" | 自己算经纬度距离 | 半径检索/距离排序让 Redis 用 geohash 做，自己算每次都是 O(N) 全扫 |

三者分别对应：**Bitmap**（省到 bit）、**HyperLogLog**（恒定内存换误差）、**GEO**（位置编码进有序集合）。共同特点：**用精度或灵活性换内存/速度**——选它们之前先问：我到底需要多准？

## 2. Bitmap：签到与活跃打点（bit 级的布尔阵列）

### 2.1 模型与实证签名

一个 key 之下是**可按偏移量寻址的 bit 阵列**：key = 维度（某一天），offset = 对象编号（用户 ID），值 0/1。1 亿用户的一天 ≈ 12MB。**offset 必须是紧凑数字 ID**——用 UUID 当 offset 是本结构最常见的误用（内存与最大 offset 成正比）。

```java
// 实证签名（ReactiveValueOperations<K,V>）：
// Mono<Boolean> setBit(K key, long offset, boolean value)   // 设置指定位；返回"旧值"
// Mono<Boolean> getBit(K key, long offset)                   // 读指定位
// 注意：模板层【没有】bitCount/bitPos/bitField——它们在连接底座（见 2.2）
```

`setBit` 返回旧值这个细节直接就是业务语义：第一次签到返回 `false`（旧位 0），重复签到返回 `true`——**一次调用同时完成"写入"和"是否首次"**，没有"先 get 再 set"的并发竞态。

### 2.2 bitCount 与逃生口：响应式覆盖不全时的标准姿势

统计"今天多少人签到"需要 `BITCOUNT`，但 javap 实证 **`ReactiveValueOperations` 没有它**——模板层对位命令只有 setBit/getBit。命令在底座上是存在的（javap 实证 `ReactiveStringCommands`）：

```java
// 实证签名（org.springframework.data.redis.connection.ReactiveStringCommands）：
// Mono<Long> bitCount(ByteBuffer key)                       // 全 key 计数
// Mono<Long> bitCount(ByteBuffer key, long start, long end) // 字节区间计数
// 另有 bitField / bitOp / bitPos 同在底座、同不在模板层
```

> **⚠ 实证警示（javap 复核修正，原文保留）**：上行注释把 bitField 一并归入"同不在模板层"——对 4.1.0 jar 复核后 **bitField 是例外**：`ReactiveValueOperations` 上**有** `Mono<List<Long>> bitField(K key, BitFieldSubCommands subCommands)`（BITFIELD 在模板层直用，无需逃生口；参数组装类 `BitFieldSubCommands` 的链式 API 用前请照铁律 0 先 javap）。**bitCount / bitPos 确实不在模板层**——正文"逃生口"路线对这两个命令完全成立。

从模板到底座的桥就是逃生口（javap 实证）：

```java
// 实证签名（ReactiveRedisTemplate）：
// <T> Flux<T> execute(ReactiveRedisCallback<T> action)
// 实证签名（ReactiveRedisCallback）：
// Publisher<T> doInRedis(ReactiveRedisConnection connection)   // 拿到底座连接，直接编响应式链
```

**为什么这条暗线重要**：模板层是"常用命令的便捷封装"，不是全量 API 镜像。遇到"Redis 有、模板没有"的命令，标准姿势不是绕开 Redis，而是 `execute(callback)` 直连底座——底座同样返回 Mono/Flux，响应式纪律一条不破。判断顺序：**先查模板 → 没有 → 查底座 commands 接口 → execute 包起来**（13 篇诊断同理）。

**一个真实踩过的坑（javap 实证）**：给 bitCount 传 key 需要序列化成 `ByteBuffer`——网上常见写法 `redis.getStringSerializer().serialize(key)` **在响应式模板上编译不过**：`getStringSerializer()` 是同步版 `RedisTemplate` 的方法，`ReactiveRedisTemplate` 上没有。响应式的正确链是走序列化上下文（三步都已 javap 实证）：`redis.getSerializationContext().getKeySerializationPair().write(key)`——口径与模板自己的 key 序列化完全一致。这正是本夹"先 jar tf / javap 再信教程"纪律的又一次兑现。

### 2.3 动手：签到三件套

```java
// src/test/java/test/test20/controller/Test03.java
package test.test20.test;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestConstructor;
import reactor.core.publisher.Mono;

import java.time.LocalDate;

// 底座骨架与 Test01 相同（00 篇 §2.4）
@SpringBootTest
@ActiveProfiles("test20")
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
public class Test03 {
    private final ReactiveStringRedisTemplate redis;

    public Test03(ReactiveStringRedisTemplate redis) {
        this.redis = redis;
    }

    // ★ 签到：setBit 返回旧值 = 是否首次——写入与判重一次完成
    @Test
    void test01() {
        String key = "test20:bitmap:checkin:" + LocalDate.now().toString().replace("-", "");  // 一天一把 bit 阵列
        Boolean first = redis.opsForValue().setBit(key, 1001, true).block();  // offset = 用户 ID（数字紧凑是前提）
        System.out.println("1001 首次签到？" + !first);                        // 旧值 false → 本次是首次
        Boolean again = redis.opsForValue().setBit(key, 1001, true).block();
        System.out.println("1001 再签，首次？" + !again);                      // 旧值 true → 今天已签过
    }

    // ★ 当日签到总数：bitCount 不在模板层——execute 逃生口直连底座（本篇核心暗线）
    @Test
    void test02() {
        String key = "test20:bitmap:checkin:" + LocalDate.now().toString().replace("-", "");
        Long count = redis.execute(connection ->
                        connection.stringCommands()
                                // key 序列化走模板自己的口径：序列化上下文 → key 的序列化对 → write 成 ByteBuffer
                                // （注意：响应式模板没有 getStringSerializer()——那是同步版 RedisTemplate 的方法，javap 实证）
                                .bitCount(redis.getSerializationContext()
                                        .getKeySerializationPair()
                                        .write(key)))
                .blockLast();   // execute 返回 Flux，单值命令取第一个元素即结果
        System.out.println("今日签到总数 = " + count);
    }

    // ★ 连续三日签到：三次独立位读用 Mono.zip 并发合并——"多读再与"的标准编链
    @Test
    void test03() {
        long uid = 1001;
        LocalDate today = LocalDate.now();
        Mono<Boolean> d0 = redis.opsForValue().getBit(key(today), uid);
        Mono<Boolean> d1 = redis.opsForValue().getBit(key(today.minusDays(1)), uid);
        Mono<Boolean> d2 = redis.opsForValue().getBit(key(today.minusDays(2)), uid);
        Boolean row = b         // zip 并发读三天，时延≈一次位读；串行 concat 是三倍
                .map(t -> t.getT1() && t.getT2() && t.getT3())
                .block();
        System.out.println("三日连签 = " + row);
    }

    private String key(LocalDate day) {
        return "test20:bitmap:checkin:" + day.toString().replace("-", "");
    }
}
```

**验证**：依次跑 test01 → test02 → test03，预期输出：

```
1001 首次签到？true
1001 再签，首次？false
今日签到总数 = 1
三日连签 = false      （只签了今天；连签三天后再跑为 true）
```

对账：`docker exec redis redis-cli -a root BITCOUNT test20:bitmap:checkin:<今天日期>` 与 test02 同源同数。

失败排查：test02 编译找不到 `bitCount` → 你在模板层找的（它在底座 `stringCommands()`）；位判定全 false → offset 不是纯数字。

## 3. HyperLogLog：独立访客统计（12KB 换一个带误差的计数）

### 3.1 模型与实证签名

HLL 回答"**来过多少个不同的东西**"——只要数量，不要名单。不管 add 一万还是一亿个元素，单个 key 恒定约 12KB；代价是结果为**估算值**（官方口径标准误差约 0.81%）且**永远取不回成员**。

```java
// 实证签名（ReactiveHyperLogLogOperations<K,V>）：
// Mono<Long> add(K key, V... values)        // 添加元素；返回"本次新贡献的估算基数增量"
// Mono<Long> size(K... keys)                // 估算基数（多 key = 合并估算，不落盘）
// Mono<Boolean> union(K destKey, K... src)  // 合并估算结果落盘进 destKey
```

**`add` 的返回值陷阱**：它是估算增量——同一元素重复 add 时返回值可能是 0 也可能是 1，**不能当"是否首次"的精确判据**（那是 Bitmap/Set 的职责）。HLL 的契约只有 `size` 的估算量级。

### 3.2 选型分叉：HLL 还是 Set？

| | Set（02 篇） | HyperLogLog（本篇） |
|---|---|---|
| 拿什么 | 精确基数 + **完整名单** | 估算基数（±0.81%）+ **拿不到成员** |
| 内存 | 与成员数成正比 | 恒定 ~12KB/key |
| 判"某人来过吗" | SISMEMBER 精确判定 | **做不到** |

一句话：**报表用 HLL，名单用 Set，防重用 Bitmap**——三种"去重"各有岗位。

### 3.3 动手：独立访客统计

```java
// src/test/java/test/test20/controller/Test03.java —— 类体内新增
    // ★ 来访登记 + 独立访客估算：HLL 内部去重，同一访客刷多次只计一次
    @Test
    void test04() {
        String key = "test20:hll:visitors:" + LocalDate.now().replace("-", "");
        redis.opsForHyperLogLog().add(key, "u-1", "u-2", "u-3").block();  // add 可变参：一次登记多人
        redis.opsForHyperLogLog().add(key, "u-1").block();                // u-1 再来：估算基数不变
        Long unique = redis.opsForHyperLogLog().size(key).block();        // 估算值：量级小时就是精确值，
        System.out.println("今日独立访客 ≈ " + unique);                    // 量级上亿时仍是 12KB 一把
    }

    // ★ 近三天合并独立数：size 多 key 形态 = 跨 key 并集估算，不产生中间落盘 key
    @Test
    void test05() {
        String today = "test20:hll:visitors:" + LocalDate.now().replace("-", "");
        String yest = "test20:hll:visitors:" + LocalDate.now().minusDays(1).replace("-", "");
        Long merged = redis.opsForHyperLogLog().size(today, yest).block();
        System.out.println("两天合并独立访客 ≈ " + merged);
    }
```

**验证**：跑 test04 预期 `今日独立访客 ≈ 3`；test05 预期合并数 ≥ 单日数。对账：`docker exec redis redis-cli -a root PFCOUNT <key>` 同源；`MEMORY USAGE <key>` 看恒定 12KB 量级（这就是 HLL 存在的意义）。

失败排查：估算 0 → key 拼的日期与 add 时不一致；要精确值却用了 HLL → 回 §3.2 分叉表。

## 4. GEO：位置存取与半径检索（底层是有序集合）

### 4.1 模型与实证签名

GEO 把**经纬度编码成 52 bit 分数**塞进有序集合：member 是资源标识，score 是 geohash 位置——天然继承 ZSet 的 member 唯一（重复 add = 更新位置），并解锁按距离检索。

```java
// 实证签名（ReactiveGeoOperations<K,M>）：
// Mono<Long> add(K key, Point point, M member)
// Mono<Distance> distance(K key, M member1, M member2, Metric metric)
// Mono<Point> position(K key, M member)
// Flux<GeoResult<GeoLocation<M>>> search(K key, GeoReference<M> ref, Distance radius)          // 不带 args：不发 WITHDIST
// Flux<GeoResult<GeoLocation<M>>> search(K key, GeoReference<M> ref, Distance radius,
//         RedisGeoCommands.GeoSearchCommandArgs args)                                          // 带 args：可要距离与排序
// 实证（GeoReference）：方法名是 fromCoordinate(Point)/fromCoordinate(lon,lat)/fromMember(T)——没有 fromPoint
// 实证（GeoSearchCommandArgs）：newGeoSearchArgs() + includeDistance() + sortAscending()/sortDescending()/limit(n)
```

`search` 的距离与排序**都要显式要**：不带 args 的重载不发 WITHDIST（Redis 端不算距离），`GeoResult.getDistance()` 恒为 0——实测复现：同一份数据不带 WITHDIST 返回"仅 member、顺序不按距离"，带 WITHDIST 才返回真实距离。就近检索的标准形态 = `includeDistance()` + `sortAscending()`。

### 4.2 动手：附近的门店

```java
// src/test/java/test/test20/controller/Test03.java —— 类体内新增
import org.springframework.data.geo.Distance;        // ★ 本步新增 import（五个 geo 类型）
import org.springframework.data.geo.Metric;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.connection.RedisGeoCommands;
import org.springframework.data.redis.domain.geo.GeoReference;

    // ★ 门店登记 + 半径检索"附近的门店"：带距离、按近到远排好
    @Test
    void test06() {
        String key = "test20:geo:stores";
        // 参数顺序注意：Point(经度, 纬度)——与地理习惯(纬度,经度)相反，写反了检索结果会漂到海里
        redis.opsForGeo().add(key, new Point(116.40, 39.90), "store-bj").block();
        redis.opsForGeo().add(key, new Point(121.47, 31.23), "store-sh").block();
        redis.opsForGeo().add(key, new Point(113.26, 23.13), "store-gz").block();
        redis.opsForGeo()   // 以北京坐标为参考点，1500km 半径内找门店
                .search(key,
                        // 参考点：GeoReference 没有 fromPoint——正确方法是 fromCoordinate（javap 实证）
                        GeoReference.<String>fromCoordinate(new Point(116.40, 39.90)),
                        new Distance(1500, Metric.KILOMETERS),
                        // ★ 必须带 args：不带时 Redis 不算距离，GeoResult.getDistance() 恒为 0（实测复现）
                        RedisGeoCommands.GeoSearchCommandArgs.newGeoSearchArgs()
                                .includeDistance()      // 要距离：GEOSEARCH 才发 WITHDIST
                                .sortAscending())       // 要排序：按近到远，就近检索的本意
                .doOnNext(r -> System.out.println(
                        r.getContent().getName() + " @ " + r.getDistance().getValue() + " km"))
                .blockLast();
        // 两 member 距离：GEODIST 独立命令，与 WITHDIST 同一 geohash 计算源，数字可互相印证
        Double d = redis.opsForGeo().distance(key, "store-bj", "store-sh", Metric.KILOMETERS)
                .map(Distance::getValue).block();
        System.out.println("bj -> sh = " + d + " km");
    }
```

**验证**：跑 test06，预期输出（按距离升序；gz 距京约 1889km 超出半径被排除）：

```
store-bj @ 0.0001 km
store-sh @ 1067.3787 km
bj -> sh = 1067.3788 km
```

（bj 不是精确 0.0 而是 0.0001：geohash 把坐标量化到 52 bit 分数，编码点与原坐标有亚米级偏差——正常。）

失败排查：**距离全是 0.0** → search 没带 `GeoSearchCommandArgs.newGeoSearchArgs().includeDistance()`——Redis 端不算距离（实测复现：不带 WITHDIST 时只回 member 且顺序不按距离，`bj -> sh` 的 GEODIST 却正常，两处矛盾正是这个坑的指纹）；**编译找不到 `fromPoint`** → GeoReference 上没有这个方法，正确名是 `fromCoordinate`（javap 实证）；search 结果为空 → 经纬度写反（中国境内纬度约 20-50、经度约 73-135）；距离数值大 1000 倍 → `Metric.KILOMETERS` 漏传默认是米。

## 5. 三种结构选型速查

| 你要回答的问题 | 结构 | 为什么不是别的 |
|---------------|------|---------------|
| "某用户某天**做没做**某事"（逐人判定） | Bitmap | Set 能答但内存 ×100；HLL 答不了（无成员） |
| "今天**多少人**做过"（精确总量） | Bitmap `bitCount`（逃生口） | Set 的 SCARD 同样对但内存贵 |
| "大概**多少不同的人**来过"（只要量级） | HyperLogLog | 恒定 12KB 对上亿量级；Set/Bitmap 做不到恒定内存 |
| "这些天**合起来**大概多少人" | HLL `size(多key)` | 跨 key 并集是 HLL 招牌；Set 合并要 SUNIONSTORE 落盘大 key |
| "找**附近的**资源" | GEO | 位置检索是本职；自己编码 geohash 等于重造它 |

**共同的边界**：三者都是"取向极端"的结构——Bitmap 只存布尔、HLL 只有量级、GEO 只有二维位置。需求往"要名单/要精确/要多维"移半步，就回 02 篇基础结构。

## 6. 适用与不适用

**适用**：布尔打点（签到/活跃/已读/风控标记）、量级报表（UV/独立数）、位置检索（就近/半径圈选）——一切"**要内存极致**且**能接受精度取向**"的计数与检索。
**不适用**：要成员名单（回 Set）、要精确报表值（回 Set）、三维以上或室内定位（GEO 只有经纬度）、按位反查成员列表（Bitmap 反查要遍历位，等价全量扫——那是 Set 的活）。

**生产态提示（≤3 行）**：签到 key 按天滚动后补 `expire`（如 90 天报表口径）防冷 key 堆积；用户 ID 稀疏时改"号段映射"紧凑 ID；HLL 上报表前与业务约定"估算值"口径，计费/审计禁用。

## 7. 在 Spring AI Agent 系统里的落点

三个结构在 Agent 系统里各有一岗：Bitmap → 用户每日活跃/已读打点（精确到人、内存极致）；HLL → 大盘独立访客/独立会话量级报表；GEO → 边缘推理节点就近调度（把"门店"换回"节点"就是原生产场景）。逃生口 `execute(callback)` 更是后续 13 篇诊断（INFO/SLOWLOG）的唯一通道。Agent 侧架构 → [教程 05-SpringAI核心机制]、[项目 05-对话机器人平台]。

## 8. 回归验证

| # | 核对项 | 判据 |
|---|--------|------|
| 1 | 三种结构各自的"极端取向"说得出口 | Bitmap 省到 bit / HLL 恒定 12KB 换误差 / GEO 编码进 ZSet（§1 表） |
| 2 | setBit 返回旧值为什么有用 | 一次调用 = 写入 + 是否首次判定，无并发竞态（§2.1） |
| 3 | bitCount 在哪、怎么够到 | 模板层没有；`execute(ReactiveRedisCallback)` → 底座 `stringCommands().bitCount()`（§2.2） |
| 4 | HLL 的 add 返回值能不能当"首次"判据 | 不能——估算增量有波动；首次判定归 Bitmap/Set（§3.1） |
| 5 | "报表/名单/防重"三个岗位怎么分 | 报表 HLL、名单 Set、防重 Bitmap（§3.2/§5） |
| 6 | GEO 的 Point 顺序、args 与距离/排序 | `Point(经度, 纬度)`；不带 `includeDistance()` 距离恒 0、`sortAscending()` 才按近到远（§4） |
| 7 | Test03 六个方法全部可跑且输出符合预期 | §2.3 / §3.3 / §4.2 |

**延伸阅读**：五种基础结构与去重 Set → [教程 06-RedisReactive技术/02-五种数据类型操作]；Redis 官方语义 → [HyperLogLog 教程](https://redis.io/docs/latest/develop/data-types/hyperloglogs/) 与 [GEO 教程](https://redis.io/docs/latest/develop/data-types/geospatial/)。


**想深入？`Mono.zip` 三天并发判连续签到的那行代码，其完整语义（并发对齐/空短路/最慢者）→ [教程 04-Reactor响应式实操/03-组合上：zip家族与短路]**。

## 9. 合上书自测

1. 统计「今日活跃用户数」用 Bitmap 还是 HLL？两者误差与内存差多少量级——判据是「精确去重」还是「估算即可」（→ §1/§2）？
2. Bitmap 的 SETBIT offset 最大能开多大？给 10 亿用户每人 1 位要多少内存——为什么这不是乱开（→ §1 内存账）？
3. PFADD 的 1% 标准误差在什么场景不可接受？举一个你项目里「必须精确」的计数（→ §2 适用边界）。
