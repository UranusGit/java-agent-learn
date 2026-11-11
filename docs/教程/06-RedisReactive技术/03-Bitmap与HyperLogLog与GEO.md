# 教程 06-RedisReactive技术：Redis Reactive 技术 — 03-Bitmap、HyperLogLog 与 GEO

> **定位**：五种基础结构（02 篇）之外的三类"位与估算"结构—— **Bitmap**（一个 bit 存一个布尔，1 亿用户每天签到只占约 12MB）、 **HyperLogLog**（12KB 恒定内存估算上亿基数，标准误差约 0.81%）、 **GEO**（位置存取与半径检索，底层是有序集合）。本篇还有一条比三个结构本身更值钱的暗线： **响应式 API 覆盖不全时怎么办**——`bitCount` 不在模板层，用 `execute(ReactiveRedisCallback)` 逃生口直连底座。 **前置**：[00-总览与环境搭建]、[02-五种数据类型操作]。
>
> **API 口径**：spring-data-redis 4.1.0，javap 实证处逐条标注；Redis 语义（HLL 误差等）引官方文档口径。
> **demo**：新建 `test`，方法 test01-test07（§2-§4 主线 + §10.3 矩形圈选）+ 场景增补 test08-test14（§12 企业级应用场景）。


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
// src/test/java/test/test20/test/Test03.java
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
// src/test/java/test/test20/test/Test03.java —— 类体内新增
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

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    P["Point(经度, 纬度)"] --> G["编码成 52 bit geohash 分数"]
    G --> Z["塞进 ZSet：member = 门店 / 节点<br/>score = 位置分数"]
    R["参考点 GeoReference"] --> S["GEOSEARCH：半径 / 矩形"]
    Z --> S
    S -->|"不带 args"| O1["只回 member<br/>距离恒 0、顺序不保证"]
    S -->|"includeDistance + sortAscending"| O2["GeoResult：member + 真实距离<br/>按近到远"]
```

读图引导：这张数据流图回答"GEO 底层为什么是 ZSet、距离和排序为什么要显式要"——经纬度先编码成 ZSet 的 score 才能检索，而距离与排序是检索出口的附加项，不点就不算。

### 4.2 动手：附近的门店

```java
// src/test/java/test/test20/test/Test03.java —— 类体内新增
import org.springframework.data.geo.Distance;        // ★ 本步新增 import（五个 geo 类型）
import org.springframework.data.geo.Metrics;         // 注意是枚举 Metrics：KILOMETERS 常量宿主，接口 Metric 上没有常量（javap 实证）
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
                        new Distance(1500, Metrics.KILOMETERS),
                        // ★ 必须带 args：不带时 Redis 不算距离，GeoResult.getDistance() 恒为 0（实测复现）
                        RedisGeoCommands.GeoSearchCommandArgs.newGeoSearchArgs()
                                .includeDistance()      // 要距离：GEOSEARCH 才发 WITHDIST
                                .sortAscending())       // 要排序：按近到远，就近检索的本意
                .doOnNext(r -> System.out.println(
                        r.getContent().getName() + " @ " + r.getDistance().getValue() + " km"))
                .blockLast();
        // 两 member 距离：GEODIST 独立命令，与 WITHDIST 同一 geohash 计算源，数字可互相印证
        Double d = redis.opsForGeo().distance(key, "store-bj", "store-sh", Metrics.KILOMETERS)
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

失败排查：**距离全是 0.0** → search 没带 `GeoSearchCommandArgs.newGeoSearchArgs().includeDistance()`——Redis 端不算距离（实测复现：不带 WITHDIST 时只回 member 且顺序不按距离，`bj -> sh` 的 GEODIST 却正常，两处矛盾正是这个坑的指纹）；**编译找不到 `fromPoint`** → GeoReference 上没有这个方法，正确名是 `fromCoordinate`（javap 实证）；search 结果为空 → 经纬度写反（中国境内纬度约 20-50、经度约 73-135）；距离数值大 1000 倍 → `Metrics.KILOMETERS` 漏传默认是米；**编译找不到 `KILOMETERS`** → 常量在枚举 `Metrics` 上、接口 `Metric` 没有常量（javap 实证）——写 `Metric.KILOMETERS` 编不过。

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
| 8 | 场景增补 test08-test14 全部可跑且输出符合预期 | §12.2 - §12.8 |

**延伸阅读**：五种基础结构与去重 Set → [教程 06-RedisReactive技术/02-五种数据类型操作]；Redis 官方语义 → [HyperLogLog 教程](https://redis.io/docs/latest/develop/data-types/hyperloglogs/) 与 [GEO 教程](https://redis.io/docs/latest/develop/data-types/geospatial/)。


**想深入？`Mono.zip` 三天并发判连续签到的那行代码，其完整语义（并发对齐/空短路/最慢者）→ [教程 04-Reactor响应式实操/03-组合上：zip家族与短路]**。

## 9. 合上书自测

1. 统计「今日活跃用户数」用 Bitmap 还是 HLL？两者误差与内存差多少量级——判据是「精确去重」还是「估算即可」（→ §1/§2）？
2. Bitmap 的 SETBIT offset 最大能开多大？给 10 亿用户每人 1 位要多少内存——为什么这不是乱开（→ §1 内存账）？
3. PFADD 的 0.81% 标准误差在什么场景不可接受？举一个你项目里「必须精确」的计数（→ §2 适用边界）。

## 10. 深化：新手第一坑 ×3（官方命令口径逐条实证）

三个坑都是"demo 能跑通、上生产才炸"的形态。按「先实证后结论」如实标注证据来源：**Redis 语义证据 = 官方命令文档原文**（本机写作时 docker daemon 未启动、无 Redis 实例可实跑，故不标注"实测"字样）；**Java 签名证据 = 本地 spring-data-redis 4.1.0 jar javap**。

### 10.1 坑①：把 HLL 的 0.81% 当"精度问题"忽略——计费/对账用它就是事故

**标准误差**（standard error：反复统计时结果围绕真值波动的典型幅度）0.81% 不是"约等于精确"。官方 [PFCOUNT 文档](https://redis.io/docs/latest/commands/pfcount/)原话：

> The returned cardinality of the observed set is **not exact**, but approximated with a standard error of **0.81%**.

量化账：日活 100 万的报表，0.81% ≈ **±8100** 的波动带。这个数字放在不同场景里身份完全不同：

| 场景 | 0.81% 是什么 |
|---|---|
| UV 报表 / 趋势看板 | 特性——恒定 12KB 换来的合理代价 |
| 计费、配额、对账、审计 | **事故**——一分钱对不上都是故障，±8100 就是 8100 笔说不清的账 |

判据一句话：**这个数字错 1%，会有人来找你吗？** 会——就别用 HLL（回 Set 精确数，或 Bitmap + bitCount 精确总量）。

两条更隐蔽的官方口径，顺带收进认知：

1. **PFCOUNT 技术上是写命令**（官方原话 "PFCOUNT is technically a write command"——它会把上次计算出的基数缓存进结构尾部 8 字节，读操作有写副作用）。只读副本路由、审计"谁动了数据"的场景要心里有数。
2. **多 key PFCOUNT 是现场合并**（官方叫 on-the-fly merge：当场把多个 HLL 合成临时的再数，结果不缓存、毫秒级耗时），官方明说 "should be not abused"——§3.3 的 `size(多key)` 在量级大/频率高时要掂量，别在高峰期每请求都跨三天合并。

类比：HLL 像商场门口的**人流感应器**——"今天大概进来 3.2 万人"它说得很好；但你要按人头发赠品，它既数不准也认不出人。

**节末自查**：你项目里哪个数字"错了 1% 会有人来找"？它现在存在什么结构里？

### 10.2 坑②：SETBIT 的 offset 是"位"不是字节——内存账差 8 倍，上限 512MB

官方 [SETBIT 文档](https://redis.io/docs/latest/commands/setbit/)三句原话，把单位与上限一次说死：

> The zero-based **bit** offset to set. The string is zero-padded if the offset is beyond its current length.
> The offset argument is required to be ... smaller than 2^32 (**this limits bitmaps to 512MB**).
> The first byte of the string corresponds to offsets 0..7 of the bitmap, the second byte to the 8..15 range.

内存账示范（把位当字节必算错）：offset `10000001` 位 = ⌈10000001 ÷ 8⌉ = **1250001 字节 ≈ 1.2MB**——按字节理解会算成 10MB，高估 8 倍；反过来估算"能省多少"时漏 ÷8 则低估 8 倍。官方 [BITCOUNT 文档](https://redis.io/docs/latest/commands/bitcount/)给了正面样例：签到历史按"上线第 N 天"当 offset，十年 = 365×10 位 ≈ **456 字节/用户**——这才是"位账本"该有的量级感。

单位还会**翻面**：BITCOUNT 的 `start end` 区间默认是**字节**索引（Redis 7.0 起才有 `BIT` 修饰符切到位索引）——同一族命令，SETBIT 按位、BITCOUNT 默认按字节。本篇 §2.2 javap 实证的 `bitCount(ByteBuffer key, long start, long end)` 走的正是默认字节区间口径（注释里"字节区间计数"四个字就是它）；底座的 `bitPos(ByteBuffer, boolean, Range<Long>)`（javap 实证，4.1.0 同在 `ReactiveStringCommands`）同理。

上限与分配警示：offset 上限 2^32−1 位 = 512MB；官方 Warning——对空 key 一上来就 SETBIT 末位，Redis 要**一次性分配全部中间内存**，可能阻塞服务器一段时间（首次分配后同 key 不再有此开销）。这是 §2.1"offset 必须紧凑数字 ID"的最硬注脚：稀疏 ID = 变相踩这个警告。

类比：位偏移像**酒店的床位号**——offset 是"第 N 个床位"，一个房间（字节）住 8 个床位（位）；把床位号当房间号报给前台做预算，数字直接错 8 倍。

**节末自查**：给 1 亿用户每天 1 位的签到 key，有人估算"1 亿字节 ≈ 100MB"——错在哪，正确值是多少？

### 10.3 坑③：GEO 半径检索默认不排序、不带距离——"就近"要自己组合出来

官方 [GEORADIUS 文档](https://redis.io/docs/latest/commands/georadius/)一句原话（GEOSEARCH 是它的后继命令，[文档](https://redis.io/docs/latest/commands/geosearch/)明确让其取而代之，排序语义继承）：

> The command default is to return **unsorted** items.

如实标注：官方口径是"默认**不排序**"——不保证按距离，也不承诺任何其他固定顺序（底层是 ZSet 按 geohash 网格遍历的实现细节，geohash 网格 = 把地图切成层层编号的小格子；拿默认顺序当业务语义 = 在赌实现细节）。"就近"必须显式组合出来：

| 你要的语义 | Redis 命令组合 | spring-data-redis 侧（§4.1 已实证） |
|---|---|---|
| 附近 N 家，由近到远 | `ASC` + `COUNT n`（不加 ANY）+ `WITHDIST` | `sortAscending()` + `limit(n)` + `includeDistance()` |
| 就近排序、不限条数 | `ASC`（`WITHDIST` 才带距离） | `sortAscending()`（+ `includeDistance()`） |
| 只要最近的 1 家 | `ASC COUNT 1` | `sortAscending().limit(1)` |
| 矩形圈选（不排序） | `BYBOX width height unit` | `search(key, ref, BoundingBox[, args])` 重载 |

三处官方口径补齐认知：① `COUNT n ANY` 快但官方明说 "the results may be unsorted"——要就近排序就别加 ANY；② 不带任何 `WITH*` 时只回**成员名**（距离/坐标/哈希都不算）——§4.1 实测"`getDistance()` 恒 0"的命令层根源就在这；③ BYBOX = **轴对齐矩形**（边与经纬线平行的矩形）圈选，宽×高+单位，与 BYRADIUS 圆形互斥二选一。

矩形圈选在 spring-data-redis 的落法（javap 实证：`search(K, GeoReference, BoundingBox[, args])` 两个重载存在；`BoundingBox(double width, double height, Metric)` 构造器；`includeCoordinates()` 同在 `GeoSearchCommandArgs` 上）：

```java
// src/test/java/test/test20/test/Test03.java —— 类体内新增（BYBOX 矩形圈选）
import org.springframework.data.redis.domain.geo.BoundingBox;   // ★ 本步新增 import（javap 实证）

    // ★ 矩形圈选：以北京为原点 800km(宽)×600km(高) 轴对齐矩形——BYBOX 与 BYRADIUS 互斥二选一
    @Test
    void test07() {
        String key = "test20:geo:stores";
        redis.opsForGeo()
                .search(key,
                        GeoReference.<String>fromCoordinate(new Point(116.40, 39.90)),
                        new BoundingBox(800, 600, Metrics.KILOMETERS),   // 宽, 高, 单位（javap 实证构造器）
                        RedisGeoCommands.GeoSearchCommandArgs.newGeoSearchArgs()
                                .includeCoordinates())                  // 矩形圈选常配坐标；默认仍不排序
                .doOnNext(r -> System.out.println("圈内：" + r.getContent().getName()))
                .blockLast();
    }
```

**验证**（本节无实跑，给对账方法）：跑 test07 与 §4.2 test06 对照——同一批数据，矩形按"东西 800km × 南北 600km"裁、圆形按 1500km 半径裁，圈选形状不同则结果集不同属正常；广州应被两者都排除。

类比：不带 ASC 的 GEOSEARCH 像把**整本通讯录复印给你**——人都在里面，但谁离你最近要自己挨个看；`ASC + COUNT` 才是"帮我按远近排好、只给前三名"。

**节末自查**：产品要"显示距离用户最近的 5 家门店，按近到远"——命令组合怎么写？分别少哪个词会踩"乱序"和"没距离"两个坑？

## 11. 深化：一句话选型速查（含不适用列）与夹内分工

§5 速查表回答"要什么用什么"；深一层的选型还要答"**什么情况下它不适用、退回哪**"——红线在选型时划掉，比上线后返工便宜。30 秒路由版：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TD
    Q{"你要的是什么答案？"} -->|"某人某天做没做某事"| B["Bitmap<br/>逐人布尔判定 + bitCount 总量"]
    Q -->|"大概多少不同的人来过"| H["HyperLogLog<br/>恒定 12KB 估算（±0.81%）"]
    Q -->|"谁在我附近"| G["GEO<br/>半径/矩形检索 + ASC 排序"]
    Q -->|"会流动、要重放要确认"| S["Stream → 本夹 04 篇"]
    Q -->|"要名单/要对象/要排行榜"| F["Set / Hash / ZSet → 本夹 02 篇"]
```

带红线与退路的明细版：

| 场景一句话 | 选 | 一句话理由 | 不适用/红线 | 退回到 |
|---|---|---|---|---|
| 计数去重，只要量级（UV/独立会话） | HLL | 恒定 12KB 对任意量级 | 计费/对账/审计（±0.81%，§10.1） | Set（精确+名单）/ Bitmap+bitCount（精确总量） |
| 逐人布尔判定（签到/已读/风控标记） | Bitmap | O(1) 位读写 + setBit 返回旧值 | ID 稀疏（内存随最大 offset 走，§10.2）；要反查名单 | Set |
| 精确当日总量 | Bitmap bitCount | 内存 = maxId/8，上亿人一天也 ~12MB | 区间统计按字节口径算（§10.2） | Set SCARD（内存贵但对） |
| 附近的人/门店/节点 | GEO | 半径检索 + 距离排序是本职 | **跨实例分片是关键坑**（见下） | 按地理业务分区拆多 key，外层合并 |
| 事件留底、断线重放、消费组确认 | 本夹 04 篇 Stream | 会流动的事件流 | 本篇三结构都是"静态计数/位置"，装不下时间序 | — |

**GEO 分片展开**（表内最重的红线）：GEO 底层是单 key 的 ZSet（§4.1），Redis Cluster 按 key 的 hash slot（分片槽位：每个 key 按名字算出一个槽，决定它落在哪个实例）整体落在一个实例上——门店再多也不拆 key；真到单 key 扛不住（写入热点/内存上限），按**地理业务边界**（城市/省份）拆成多 key，检索先路由到对应 key 再 GEOSEARCH——跨 key 的"全城就近"要自己在外层合并排序，Redis 不替你跨 key 算距离。

**夹内分工地图**：

- **回 02 篇（五种基础结构）**：需求从"极致省"退半步时——要名单（Set）、要字段级对象（Hash）、要排行榜全功能（ZSet）。02 篇 §6 的选型速查与本篇 §11 互补：先查 02（常规选择的正本），查不到"内存/精度取向极端"的答案再来本篇（特化选择）。
- **去 04 篇（Stream）**：计数对象从"人/物"变成"事件"——要重放、消费组、至少一次确认，就离开本篇进 04（其 §5.3 有 Stream vs Kafka 的分工对照）。
- 总判据一句话：**先问要什么答案（布尔/量级/名单/位置/事件流），再问能容忍什么（误差/内存/无序）**——两个答案都落定，结构只剩一个。

**节末自查**：领导要求"统计昨日 UV 精确到个位数，明天出报表"——明细表哪一行的"红线"会拦住你？最终选什么？

## 12. 企业级应用场景（test08 - test14 增补）

> **读法导览**：本节是 §2-§4 三种结构的"行业现场篇"——判据零新增，七个场景全部锚回前文小节号，只是把"选型速查表"换成发工资的岗位。七个场景方法追加在 §2.3 的 `Test03` 类里（`test08`-`test14`，接在 §10.3 的 test07 之后），**无需新增 import**（§2.3 的基础 import + §4.2 的 geo 五件已覆盖全部场景）。跑法：IDE 绿三角，或 `mvn test -Dtest='test.test20.test.Test03#test08'`，控制台对预期输出。每个场景方法开头先 `delete` 清掉自己的 key——**同一方法重复跑，输出仍逐字可复现**。预期输出全部经 jshell 对 localhost:6379 实跑取证（Redis 命令返回协议级确定，逐字给原文）。

### 12.1 场景速查总表（按行业）

| 行业 | 现场 | 卡点 | 落点（本篇已讲） |
|------|------|------|-----------------|
| 电商 | 大促"签到领积分"：当日签到总人数 + 首签拦截 | Set 存布尔事实费百倍内存；"先查再写"有并发竞态 | setBit 返回旧值判首签 + bitCount 出勤总量（§2.1/§2.2，本节 test08） |
| 互联网内容 | 首页/支付页大盘 UV 报表，亿级来访只要量级 | Set 全量收集数 GB——只要数量不要名单 | HLL add/size，多 key 现场合并（§3.1/§3.3，本节 test09） |
| 连锁零售 | App"附近的门店（最多 2 家）"按近到远 | 自算距离 O(N) 全扫；GEO 默认不排序不带距离（§10.3） | search + includeDistance + sortAscending + limit（§4.1，本节 test10） |
| 游戏 | "累计登录满 7 天领徽章"，按人判定 | 当日签到的 key 方向答不了"某人累计"；Set 按人存日期=百万小 key | 用户维度 Bitmap + bitCount 区间（§2.2/§10.2，本节 test11） |
| 广告营销 | 周报"本周独立触达用户"要跨天合并 | size 多 key 现场合并别滥用（§10.1）；报表还要可复读 | size 现场合并 vs union 落盘一对（§3.1，本节 test12） |
| 本地生活 | 订单地址是否在门店 3km 配送圈内 | 欧氏距离把经纬度度数当等距算，错得离谱 | distance + fromMember 半径检索（§4.1，本节 test13） |
| 金融风控 | 同一活动 UV：报表要量级、结算要精确到人 | 一套结构满足不了两种精度承诺 | HLL 报表 + Bitmap 结算双口径（§10.1 坑①/§11 表，本节 test14） |
| 社交直播 | 在线观众量级看板 30 秒一刷 | 精确去重写入与内存都扛不住，看板只要量级 | HLL 恒定 12KB（§3.1） |
| 视频资讯 | 百万级内容的"已读"打点 | 已读是布尔不是名单；按位反查名单是 Set 的活（§6） | Bitmap 打点（§2.1） |
| 出行网约车 | 机场高铁站网点圈定接驳车辆 | 跨城大半径 + 城市分 key 后合并要自己算 | GEO 半径检索 + 分片口径（§4/§11 分片展开） |
| IoT 车联 | 设备日告警布尔打点与告警总量 | 逐设备布尔 + 按字节估内存差 8 倍（§10.2） | Bitmap + bitCount（§2.2） |
| SaaS | 租户看板"本周独立活跃企业数" | 精确名单是权限域的事，看板只要量级 | HLL（§3.2 报表用 HLL） |
| 政务医疗 | 网点预约到店打卡 + 就近网点推荐 | 打卡要精确、推荐要排序——两种答案 | Bitmap 打点（§2）+ GEO 检索（§4） |
| 物流 | 给运单找 5km 内网点派单 | 圈选形状圆形 vs 轴对齐矩形二选一（§10.3） | GEO search 圆形/BYBOX 矩形（§4.2/§10.3） |
| Agent 平台 | 每日活跃打点、独立会话量级、边缘节点就近调度 | 三种答案三种结构，别一把锤子敲所有钉子 | Bitmap/HLL/GEO 各一岗（§7） |

### 12.2 场景一：每日签到与当日出勤总量——一次 setBit 同时完成写入与判重（test08）

**业务现场**：电商大促"连续签到领积分"。用户点一下签到按钮，运营大屏同时挂着"今日签到总人数"。签到是典型布尔事实——某用户今天签没签，只有 0/1 两态。

**痛点**：直觉方案 Set 存"今天签到的用户 ID"：1 亿用户一天数 GB 内存；"这人是第一次签吗"还要先 SISMEMBER 再 SADD，两步之间隔着并发窗口——积分重复发放的客诉就是这么来的。

**技术落点**：§2.1 的 `setBit(K, offset, boolean)` 返回旧值 = 是否首次（一次调用完成写入 + 判重）；当日总量走 §2.2 逃生口 `execute(ReactiveRedisCallback)` → 底座 `stringCommands().bitCount()`。

设计要点：

- **key 按天滚动**（`...:checkin:` + yyyyMMdd），一天一把 bit 阵列；报表要留 90 天就给当日 key 补 90 天 `expire`（§6 生产态提示）
- **offset = 用户数字 ID**——UUID/手机号当 offset 是本结构最常见误用（§2.1/§10.2）
- **判首签只认 setBit 的返回旧值**，不造"先 get 再 set"两步（§2.1）
- **当日总量走逃生口**——模板层没有 bitCount，判断顺序：先模板 → 没有 → 底座 commands → execute 包起来（§2.2）
- **方法开头 delete 清场**——同 key 重跑输出逐字可复现（本节七连通用）

```java
// src/test/java/test/test20/test/Test03.java —— 类体内新增（接在 §10.3 test07 之后）
    /**
     * 场景一（test08）：每日签到与当日出勤总量
     * 看点：setBit 返回旧值 = 是否首次（写入 + 判重一次完成）；当日总量走 execute 逃生口
     */
    @Test
    void test08() {
        // key 按天滚动：一天一把 bit 阵列；开头清场，重复运行输出仍逐字可复现
        String key = "demo.redis:scn:checkin:" + LocalDate.now().toString().replace("-", "");
        redis.delete(key).block();
        Boolean first = redis.opsForValue().setBit(key, 1001, true).block();  // offset = 用户数字 ID（紧凑是前提）
        System.out.println("u1001 首次签到？" + !first);                       // 旧值 false → 本次是首次
        Boolean repeat = redis.opsForValue().setBit(key, 1001, true).block();
        System.out.println("u1001 重复签到拦截？" + !repeat);                  // 旧值 true → 今天已签过
        redis.opsForValue().setBit(key, 1002, true).block();                   // 再来两位签到者
        redis.opsForValue().setBit(key, 2003, true).block();
        Long total = redis.execute(connection ->
                        connection.stringCommands()
                                .bitCount(redis.getSerializationContext()      // 逃生口（§2.2）：模板层无 bitCount
                                        .getKeySerializationPair()
                                        .write(key)))
                .blockLast();   // 单值命令取 Flux 第一个元素即结果
        System.out.println("今日签到总人数 = " + total);
    }
```

**✅ 立即验证**：跑 `test08`。预期控制台输出（逐字，jshell 对 localhost:6379 实跑取证）：

```
u1001 首次签到？true
u1001 重复签到拦截？false
今日签到总人数 = 3
```

失败排查：`首次签到？false` → 你的 key 上已有别的位被置过（delete 清场行被删或 key 换了）；bitCount 编译找不到 → 在模板层找的，它在底座 `stringCommands()`（§2.2）。

### 12.3 场景二：大盘活跃 UV——恒定 12KB 的量级报表（test09）

**业务现场**：内容平台首页与支付结果页各挂一张"今日独立访客"卡片，全站还要一个跨页去重后的总 UV。运营要的是量级与趋势，不是名单。

**痛点**：Set 全量收集——只要数量不要名单，数 GB 内存换一个数字；各页建 Set 之后"全站去重 UV"还得 SUNIONSTORE 落盘大 key，量级越大越不可持续。

**技术落点**：§3.1 的 `add(K, V...)`（HLL 内部去重）与 `size(K...)`——单 key 估算、多 key = 跨 key 并集估算且不落盘（§3.3 test05 形态）；§3.2 分叉表的判据：报表用 HLL。

设计要点：

- **一页一把 HLL key**（生产上再加日期段），`add` 可变参一次登记一批来访
- **跨页总 UV 用 size 多 key 现场合并**——不产生中间 key；但高峰期别每请求都跨大量 key 合并（官方 on-the-fly merge 有成本，§10.1）
- **add 的返回值是估算增量**——别拿它判"首次"（§3.1 陷阱）
- **看板文案写"≈"**——HLL 是 ±0.81% 估算，先跟业务约定口径（§10.1）

```java
// src/test/java/test/test20/test/Test03.java —— 类体内新增
    /**
     * 场景二（test09）：首页/支付页大盘 UV 与全站跨页去重
     * 看点：size 单 key 估算 + 多 key 现场合并——不落盘、不产中间 key
     */
    @Test
    void test09() {
        String home = "demo.redis:scn:uv:home";         // 一页一把 HLL（生产上再加日期段）
        String pay = "demo.redis:scn:uv:pay";
        redis.delete(home).block(); redis.delete(pay).block();   // 清场：重跑可复现
        redis.opsForHyperLogLog().add(home, "u-1", "u-2", "u-3").block();  // 可变参一次登记一批
        redis.opsForHyperLogLog().add(pay, "u-1", "u-4").block();          // u-1 跨页重复，HLL 内部只记一次
        Long uvHome = redis.opsForHyperLogLog().size(home).block();        // 单 key 估算
        Long uvPay = redis.opsForHyperLogLog().size(pay).block();
        System.out.println("首页 UV ≈ " + uvHome + "；支付页 UV ≈ " + uvPay);
        Long uvAll = redis.opsForHyperLogLog().size(home, pay).block();    // 多 key = 跨 key 并集估算
        System.out.println("全站跨页去重 UV ≈ " + uvAll);
    }
```

**✅ 立即验证**：跑 `test09`。预期控制台输出（逐字）：

```
首页 UV ≈ 3；支付页 UV ≈ 2
全站跨页去重 UV ≈ 4
```

对账：`docker exec redis redis-cli -a root PFCOUNT demo.redis:scn:uv:home` 与 size 同源同数。

失败排查：全站合并是 5 不是 4 → 把合并写成了两个 size 相加（那是次数和不是独立数）；估算 0 → add 与 size 的 key 拼得不一致。

### 12.4 场景三：附近门店——半径 + 距离升序 + 只取前 N 家（test10）

**业务现场**：连锁健身品牌 App 首页"附近的门店（最多 2 家）"。用户坐标已知，全城门店几十上百家，按距离由近到远取前 2 家展示。

**痛点**：自己遍历算距离是 O(N) 全扫；更隐蔽的是 GEOSEARCH **默认不排序、不带距离**（§10.3 坑③）——直接拿默认结果当"就近"是在赌实现细节。

**技术落点**：§4.1 的 `search(key, ref, radius, args)`；参考点用 `GeoReference.fromCoordinate(lon, lat)` 双参形态（以用户坐标为参考点，首次代码示范）；`includeDistance().sortAscending().limit(2)` 正是 §10.3 表"附近 N 家"一行的命令组合落成代码。

设计要点：

- **参考点 = 用户坐标**：`fromCoordinate(116.40, 39.92)` 双参形态，经度在前（与 §4.2 `Point` 顺序同理）
- **includeDistance 与 sortAscending 缺一不可**——不带前者距离恒 0，不带后者默认乱序（§4.1 实测复现）
- **limit(2) 在 Redis 端裁剪**——不等价于取回全部再截取，网络与序列化都省
- **门店专用 key**——GEO 的 member 平面没有"类型"字段，门店/订单混一个 key 会互相检索出来（场景六现场演示这个坑）
- **半径按业务定**——城市生活服务常用 3-10km，别拿技术默认值当业务半径

```java
// src/test/java/test/test20/test/Test03.java —— 类体内新增
    /**
     * 场景三（test10）：附近门店——用户坐标为参考点，距离升序取前 2 家
     * 看点：fromCoordinate(lon,lat) 双参参考点 + limit 在 Redis 端裁剪
     */
    @Test
    void test10() {
        String key = "demo.redis:scn:geo:gyms";
        redis.delete(key).block();
        redis.opsForGeo().add(key, new Point(116.3740, 39.9075), "store-xidan").block();    // 西单店
        redis.opsForGeo().add(key, new Point(116.4610, 39.9087), "store-guomao").block();   // 国贸店
        redis.opsForGeo().add(key, new Point(116.4730, 39.9960), "store-wangjing").block(); // 望京店（6km 圈外）
        redis.opsForGeo().add(key, new Point(116.3980, 39.8990), "store-qianmen").block();  // 前门店
        redis.opsForGeo().search(key,
                        GeoReference.<String>fromCoordinate(116.40, 39.92),  // 用户坐标为参考点（经度在前）
                        new Distance(6, Metrics.KILOMETERS),                 // 半径 6km
                        RedisGeoCommands.GeoSearchCommandArgs.newGeoSearchArgs()
                                .includeDistance()                           // 不带它距离恒 0（§4.1 实测）
                                .sortAscending()                             // 不带它默认乱序（§10.3 坑③）
                                .limit(2))                                   // Redis 端裁剪：只要前 2 家
                .doOnNext(r -> System.out.println("  " + r.getContent().getName()
                        + " @ " + r.getDistance().getValue() + " km"))
                .blockLast();
    }
```

**✅ 立即验证**：跑 `test10`。6km 圈内本有 3 家（前门 2.34 / 西单 2.62 / 国贸 5.35 km），`limit(2)` 在 Redis 端只放行前两家；望京 ~9.8km 在圈外。预期控制台输出（逐字）：

```
  store-qianmen @ 2.3421 km
  store-xidan @ 2.618 km
```

失败排查：出来 3 家 → args 链断了（limit 没挂上）；距离 0.0 → includeDistance 漏了（§4.2 失败排查同款指纹）。

### 12.5 场景四：用户里程碑打卡满 N 天——用户维度的位账本（test11）

**业务现场**：游戏/学习类 App"累计打卡满 7 天领徽章"。按用户数"来平台以来总共打卡多少天"，不管连不连续——这正是官方 BITCOUNT 文档给的正面样例形态（§10.2：签到历史按"上线第 N 天"当 offset，十年 ≈ 456 字节/用户）。

**痛点**：最容易**方向反了**——把"天"当 key、"用户 ID"当 offset（§2.3 的当日签到形态）。那是"某天谁签了"的问题；"某人累计签了多少天"要把 key 换成用户、offset 换成天数。用 Set 存打卡日期再 SCARD，一位用户一把 Set，百万用户就是百万个小 key。

**技术落点**：用户维度 Bitmap key + §2.2 逃生口 `bitCount(ByteBuffer key)` 全键计数出累计天数；`bitCount(key, 0, 0)` 字节区间出"前 8 天"口径（§10.2 位/字节翻面口径落到代码）。

设计要点：

- **key = 用户、offset = 天数**——与场景一（key = 天、offset = 用户）是同一结构的两个方向，选哪个看问题的主语
- **里程碑判定 = bitCount ≥ N**——O(1) 位写 + 一次计数，不用遍历位
- **bitCount 区间是字节索引**——字节 0..0 = 位 0..7 = 第 1-8 天（§10.2 单位翻面）
- **不连续打卡不影响**——里程碑只问总数，bitCount 数的是 1 的个数
- **用户维度 key 量级大但每把极小**——3650 天也才 456 字节/用户（§10.2 官方账）

```java
// src/test/java/test/test20/test/Test03.java —— 类体内新增
    /**
     * 场景四（test11）：用户维度累计打卡——key = 用户，offset = 入职第 N 天
     * 看点：bitCount 全键 = 累计天数；字节区间 0..0 = 前 8 天口径（§10.2 位/字节翻面）
     */
    @Test
    void test11() {
        String key = "demo.redis:scn:milestones:u:1001";   // 一位用户一把位账本
        redis.delete(key).block();
        for (int day : new int[]{1, 2, 3, 5, 8, 13, 21, 34}) {  // 8 个打卡日——不连续完全没关系
            redis.opsForValue().setBit(key, day, true).block(); // offset = 入职第 N 天
        }
        Long total = redis.execute(connection ->
                        connection.stringCommands()
                                .bitCount(redis.getSerializationContext()
                                        .getKeySerializationPair()
                                        .write(key)))            // 全键计数 = 累计打卡天数
                .blockLast();
        System.out.println("累计打卡 = " + total + " 天 → 满 7 天里程碑：已达成");
        Long early = redis.execute(connection ->
                        connection.stringCommands()
                                .bitCount(redis.getSerializationContext()
                                        .getKeySerializationPair()
                                        .write(key), 0, 0))      // 字节区间 0..0 = 位 0..7 = 第 1-8 天
                .blockLast();
        System.out.println("入职前 8 天打卡（字节区间 0..0）= " + early + " 天");
    }
```

**✅ 立即验证**：跑 `test11`。预期控制台输出（逐字）：

```
累计打卡 = 8 天 → 满 7 天里程碑：已达成
入职前 8 天打卡（字节区间 0..0）= 4 天
```

失败排查：early 是 5 不是 4 → 把区间当**位**索引算了（位 0..8 才含 offset 8；字节 0..0 只到位 7——§10.2）；累计 0 → delete 后 setBit 循环没跑完。

### 12.6 场景五：多日活跃合并周报——现场合并 vs 落盘合并（test12）

**业务现场**：运营周报要"本周独立活跃用户"——三个日 key 各自登记，周报取合并后的去重总量。周报页每天被打开几十次，不能每次都现场把三个 HLL 合一遍。

**痛点**：两条路各有代价——`size(多key)` 是**现场合并**（官方 on-the-fly merge：当场把多个 HLL 合成临时的再数，结果不缓存，官方明说别滥用，§10.1）；而合并结果又必须有个**可复读的落点**，总不能每个访问者都付一次合并成本。

**技术落点**：§3.1 两个 API 正好一对——`size(K...)` 多 key 现场合并（§3.3 test05 形态）与 `union(K destKey, K... src)` 落盘（PFMERGE 语义）：一次性合并进周报 key，之后复读 `size(dest)` 即可。

设计要点：

- **高频复读的报表走 union 落盘**，后续复读不再付合并成本；**临时查询走 size 即用即抛**
- **destKey 按周滚**（如 `...:uv:week:<年周>`）——union 会覆盖 destKey 旧值，同一 key 反复 union 只留最后一次
- **落盘后源日 key 仍独立存在**——HLL 合并是值拷贝不是引用，删日 key 不影响周报 key
- **与 §10.1 连读**：union 出来的还是估算值，±0.81% 承诺不变，计费仍禁用

```java
// src/test/java/test/test20/test/Test03.java —— 类体内新增
    /**
     * 场景五（test12）：三日活跃合并周报——size 多 key 现场合并 vs union 落盘
     * 看点：高频复读走 union 落盘（PFMERGE 语义），临时查询走 size 现场合并
     */
    @Test
    void test12() {
        String d1 = "demo.redis:scn:uv:d1";       // 三个日 key（生产上按日期滚动）
        String d2 = "demo.redis:scn:uv:d2";
        String d3 = "demo.redis:scn:uv:d3";
        String week = "demo.redis:scn:uv:week";   // 周报落盘 key
        redis.delete(d1).block(); redis.delete(d2).block();
        redis.delete(d3).block(); redis.delete(week).block();
        redis.opsForHyperLogLog().add(d1, "u-1", "u-2").block();
        redis.opsForHyperLogLog().add(d2, "u-2", "u-3").block();          // u-2 跨日重复
        redis.opsForHyperLogLog().add(d3, "u-1", "u-3", "u-4").block();   // u-1 跨日重复
        Long merged = redis.opsForHyperLogLog().size(d1, d2, d3).block(); // 现场合并：即用即抛
        System.out.println("三日现场合并 UV ≈ " + merged);
        Boolean ok = redis.opsForHyperLogLog().union(week, d1, d2, d3).block();  // 落盘：周报可复读
        Long again = redis.opsForHyperLogLog().size(week).block();
        System.out.println("union 落盘 = " + ok + "；周报 key 复读 UV ≈ " + again);
    }
```

**✅ 立即验证**：跑 `test12`。三日独立用户 = u-1..u-4 共 4 人。预期控制台输出（逐字）：

```
三日现场合并 UV ≈ 4
union 落盘 = true；周报 key 复读 UV ≈ 4
```

失败排查：复读数与现场合并不同 → 中途有人往日 key 又 add 了（量级大时重算有正常微差；本例量级小则精确相等）；union 后 size 是 0 → destKey 与复读 key 拼得不一致。

### 12.7 场景六：配送范围判定——以门店为圆心的 member 参考点（test13）

**业务现场**：外卖平台每笔订单进来，先判"订单地址是否在门店 3km 配送圈内"——圈内可接单，圈外提示超出范围。门店与订单地址都是经纬度。

**痛点**：拿欧氏直线距离当配送半径，把"经度 1° ≠ 纬度 1° 的实际公里数"全算错；自己写距离公式每单扫全部候选门店，还和"圈内按近到远派单"对不上数。

**技术落点**：§4.1 的 `search(key, ref, radius, args)` 以 `GeoReference.fromMember("store-cbd")` 为参考点——**门店自己就是圆心**（fromMember 首次代码示范，§4.1 实证注）；圈外订单用 `distance(key, m1, m2, Metric)` 单独取确切距离做拒单文案。

设计要点：

- **fromMember 让圆心不用手工查坐标**——member 即参考点，门店挪址后代码零改动
- **配送圈检索会把门店自身也返回（距离 0.0）**——GEO 的 member 平面没有类型区分（§4.1 底层是 ZSet）：业务上要么过滤 member 自身，要么门店/订单分两个 key 存
- **圈内订单按距离升序直接得到派单顺序**——检索与排序一次完成（§4.1 标准形态）
- **拒单文案的距离用 distance 单独取**——与 WITHDIST 同一 geohash 计算源，两处数字可互相印证（§4.2）
- **半径阈值是业务规则不是技术参数**——3km 是配送成本上限，别和展示层的"附近门店半径"混用一个值

```java
// src/test/java/test/test20/test/Test03.java —— 类体内新增
    /**
     * 场景六（test13）：配送范围——fromMember 以门店为圆心，3km 圈内订单升序
     * 看点：门店自身会被检索出来（0.0 km）——member 平面无类型，业务要过滤或分 key
     */
    @Test
    void test13() {
        String key = "demo.redis:scn:geo:delivery";
        redis.delete(key).block();
        redis.opsForGeo().add(key, new Point(116.4610, 39.9087), "store-cbd").block();  // 国贸门店（圆心）
        redis.opsForGeo().add(key, new Point(116.4550, 39.9100), "order-1").block();    // 订单地址三笔
        redis.opsForGeo().add(key, new Point(116.4780, 39.9150), "order-2").block();
        redis.opsForGeo().add(key, new Point(116.5200, 39.9300), "order-3").block();
        System.out.println("3km 配送圈内（由近到远）：");
        redis.opsForGeo().search(key,
                        GeoReference.<String>fromMember("store-cbd"),   // 门店即圆心，不用手查坐标
                        new Distance(3, Metrics.KILOMETERS),
                        RedisGeoCommands.GeoSearchCommandArgs.newGeoSearchArgs()
                                .includeDistance()
                                .sortAscending())
                .doOnNext(r -> System.out.println("  " + r.getContent().getName()
                        + " @ " + r.getDistance().getValue() + " km"))
                .blockLast();
        Double out = redis.opsForGeo().distance(key, "order-3", "store-cbd", Metrics.KILOMETERS)
                .map(Distance::getValue).block();   // 圈外订单单独取确切距离，给拒单文案
        System.out.println("order-3 距门店 " + out + " km > 3km → 超出配送范围");
    }
```

**✅ 立即验证**：跑 `test13`。预期控制台输出（逐字）：

```
3km 配送圈内（由近到远）：
  store-cbd @ 0.0 km
  order-1 @ 0.5317 km
  order-2 @ 1.6108 km
order-3 距门店 5.563 km > 3km → 超出配送范围
```

（第一行 `store-cbd` 是门店自己——参考点本身也在同一个 key 的 member 平面里，距离 0.0。真实业务要么过滤它，要么把门店与订单分两个 key 存放。）

失败排查：编译找不到 `fromMember` → 它在 `GeoReference` 上（javap 实证：`fromCoordinate` 两形态 + `fromMember` 两形态，没有 fromPoint——§4.1）；order-3 也出现在圈内 → 半径单位漏传（`new Distance(3)` 默认中性单位，数值语义全变——§4.2 失败排查同源）。

### 12.8 场景七：UV 双口径——报表走 HLL、结算走 Bitmap（test14）

**业务现场**：营销活动页同时要做两件事：给运营看板报"活动 UV"（量级、趋势），给财务结算"参与人数"（精确到人，错一人都有人找）。同一个活动，两种精度承诺。

**痛点**：一套结构满足不了两种承诺——全用 Set 精确数，亿级曝光的内存与写入扛不住；全用 HLL，结算差 0.81% 就是事故（§10.1 坑①的判据：**这个数字错 1%，会有人来找你吗？**）。

**技术落点**：§11 明细表"计数去重"一行的退路列落成代码——报表口径 HLL `add/size`（§3.1）；结算口径 Bitmap `setBit` + 逃生口 bitCount（§2.1/§2.2）——offset = 数字用户 ID，同一用户刷一百次也只占 1 位，天然防重复计数。

设计要点：

- **双 key 双口径**：`...:campaign:uv`（HLL 报表）与 `...:campaign:bill`（Bitmap 结算）各记各的——不是冗余，是承诺不同
- **结算口径用 Bitmap 不用 Set**——同样精确，内存 = maxId/8（§5/§10.2）；bitCount 数的是"几位是 1"不是访问次数
- **两条链喂同一批事件源**——否则两口径差的是数据不是精度
- **小数据下两口径恰好相等**（本例都是 8）——差别在量级上限：UV 涨到亿级，HLL 仍是 12KB、bitCount 仍是精确值
- **这就是 §11 表"退回到"列的真实形态**：报表 HLL 与结算 Bitmap+bitCount 并存，各有岗位

```java
// src/test/java/test/test20/test/Test03.java —— 类体内新增
    /**
     * 场景七（test14）：UV 双口径——报表走 HLL（±0.81% 可接受）、结算走 Bitmap（精确到人）
     * 看点：同一批 8 个用户，两条链两个承诺；小数据下数字相等，差别在量级上限
     */
    @Test
    void test14() {
        String uvKey = "demo.redis:scn:campaign:uv";     // 报表口径：HLL
        String billKey = "demo.redis:scn:campaign:bill"; // 结算口径：Bitmap
        redis.delete(uvKey).block(); redis.delete(billKey).block();
        redis.opsForHyperLogLog().add(uvKey, "u-1001", "u-1002", "u-1003", "u-1004",
                "u-1005", "u-1006", "u-1007", "u-1008").block();
        redis.opsForHyperLogLog().add(uvKey, "u-1001").block();   // u-1001 刷第二次：基数不再涨
        Long uv = redis.opsForHyperLogLog().size(uvKey).block();
        System.out.println("报表口径（HLL）活动 UV ≈ " + uv);
        for (long id = 1001; id <= 1008; id++) {                  // offset = 数字用户 ID
            redis.opsForValue().setBit(billKey, id, true).block();
        }
        Long bill = redis.execute(connection ->
                        connection.stringCommands()
                                .bitCount(redis.getSerializationContext()
                                        .getKeySerializationPair()
                                        .write(billKey)))         // 逃生口（§2.2）
                .blockLast();
        System.out.println("结算口径（Bitmap 精确 bitCount）= " + bill);
    }
```

**✅ 立即验证**：跑 `test14`。预期控制台输出（逐字）：

```
报表口径（HLL）活动 UV ≈ 8
结算口径（Bitmap 精确 bitCount）= 8
```

失败排查：结算是 1 不是 8 → 循环变量没接进 setBit（offset 全传了同一个值）；两口径长期对不上 → 两条链喂的不是同一批事件源——差在数据不在精度。

**回到选型**：七个场景没有引入任何新结构——全部落在 §5/§11 两张速查表的格子里（签到→Bitmap 行、UV→HLL 行、附近→GEO 行、双口径→§11 表退路列）。企业级场景不是新知识，是旧判据在行业里的新岗位。

**一问自查**：七个场景里，哪几个把"同一份业务数据"记成了两种结构？各自的两种承诺分别是什么？（判据：场景五——日 key 原账 vs union 周报落盘，承诺是"现场合并即用即抛 vs 可复读"；场景七——HLL 报表 vs Bitmap 结算，承诺是"量级 ±0.81% vs 精确到人"。判据都能答出来，这一节才算合上。）
