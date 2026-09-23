# 附录 20：Redis Reactive 技术 — 05-Bitmap、HyperLogLog 与 GEO（Agent 场景：签到打点、独立统计、位置分组）

> **定位**：五种基础结构（01 篇）之外的三类"位与估算"结构——**Bitmap**（一个 bit 存一个布尔，1 亿用户每天签到只占约 12MB）、**HyperLogLog**（12KB 恒定内存估算上亿基数，误差约 0.81%）、**GEO**（地理位置存取与半径检索，底层是有序集合）。三个场景全部取自 Agent 应用：**每日签到/活跃打点**（精确到人）、**独立访客统计**（只要量级不要名单）、**就近资源调度**（按坐标找节点）。本篇还有一个贯穿的暗线：**响应式 API 覆盖不全时怎么办**——`bitCount` 不在模板层，要用 `execute(ReactiveRedisCallback)` 逃生口直连底座，这个姿势比三个结构本身更值钱。**前置**：[00-总览与环境搭建]（模板与序列化机制）。
>
> **API 口径**：spring-data-redis 4.1.0，javap 实证处逐条标注；Redis 语义（HLL 误差/位偏移等）引官方文档口径不冒充实测。
>
> **工程底座**：与 01-04 篇同一 `test20` 工程（包根 `demo.test20`、端口 8081、单 profile `test20`），依赖零新增。key 一律 `test20:` 前缀。

---

## 1. 从零说起：三种"省内存的极端选择"

产品同学给 Agent 应用提了三个需求，第一个直觉方案都不约而同地错：

| 需求 | 直觉方案 | 为什么错 |
|------|---------|---------|
| "记录每个用户今天有没有签到/活跃" | Set 存用户 ID 集合 | 1 亿用户 × 平均 20 字节 ID ≈ 数 GB；而布尔信息 1 bit 就够——Set 用 100 倍内存存了 8 倍冗余 |
| "统计今天有多少独立用户来过" | Set 收集全部再 SCARD | 同上，而且只要**数量**不要名单——全量收集就是浪费 |
| "找到距离用户最近的三个边缘节点" | 自己算经纬度距离 | 半径检索/距离排序让 Redis 用 geohash 做，自己算每次都是 O(N) 全扫 |

三个需求分别对应三种"极端取向"的结构：**Bitmap**（内存省到 bit）、**HyperLogLog**（内存恒定换误差）、**GEO**（位置编码进有序集合）。它们共同的特点：**用精度或灵活性换内存/速度**——选它们之前先问自己：我到底需要多准？

## 2. Bitmap：签到与活跃打点（bit 级的布尔阵列）

### 2.1 模型与实证签名

一个 key 之下是一条**可按偏移量寻址的 bit 阵列**：key = 维度（如"某一天"），offset = 对象编号（如用户 ID），值为 0/1。1 亿用户的一天 ≈ 12MB——布尔信息的最省存储形态。

javap 实证签名（`ReactiveValueOperations<K,V>`）：

```java
// 实证签名：
// Mono<Boolean> setBit(K key, long offset, boolean value)   ← 设置指定位；返回"旧值"（是否原来就是 1）
// Mono<Boolean> getBit(K key, long offset)                   ← 读指定位
// 注意：模板层【没有】bitCount/bitPos/bitField——它们在连接底座（见 2.2）
```

`setBit` 返回旧值这个细节有用：第一次签到返回 `false`（旧值 0），重复签到返回 `true`——**一次调用同时完成"写入"和"是否首次"的判定**，天然防重复计数。

### 2.2 bitCount 与逃生口：响应式覆盖不全时的标准姿势

统计"今天有多少人签到"需要 `BITCOUNT`，但 javap 实证 **`ReactiveValueOperations` 没有它**——响应式模板对 String 位命令的覆盖只有 setBit/getBit 两个。命令本身 Redis 当然有，缺的是模板封装。底座上它是存在的（javap 实证 `ReactiveStringCommands`）：

```java
// 实证签名（org.springframework.data.redis.connection.ReactiveStringCommands）：
// Mono<Long> bitCount(ByteBuffer key)                       ← 全 key 计数
// Mono<Long> bitCount(ByteBuffer key, long start, long end) ← 字节区间计数
// 另有 bitField / bitOp / bitPos 同在底座、同不在模板层
```

从模板到底座的桥就是 00 篇提过的逃生口（javap 实证）：

```java
// 实证签名（ReactiveRedisTemplate / ReactiveRedisOperations）：
// <T> Flux<T> execute(ReactiveRedisCallback<T> action)
// 实证签名（ReactiveRedisCallback）：
// Publisher<T> doInRedis(ReactiveRedisConnection connection)  ← 拿到底座连接，直接编响应式链
```

**为什么这条暗线重要**：spring-data-redis 的模板层是"常用命令的便捷封装"，不是全量 API 镜像。遇到"Redis 有、模板没有"的命令，标准姿势不是绕开 Redis，而是 `execute(callback)` 直连底座——底座同样返回 Mono/Flux，响应式纪律一条不破。记住这个判断顺序：**先 grep 模板 → 没有 → 查底座 commands 接口 → execute 包起来**。

### 2.3 完整示例：每日签到服务

```java
// test20/src/main/java/demo/test20/store/DailyCheckInService.java
package demo.test20.store;

import org.springframework.data.redis.core.ReactiveRedisTemplate;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;

/**
 * 每日签到服务（Bitmap 形态）：key = 签到:日期，bit 偏移 = 用户 ID 数字部分。
 * 一天的所有用户共用一个 key：内存与"有多少用户"无关、只与"最大用户 ID"有关——
 * 所以 offset 必须是紧凑的数字 ID，用邮箱/UUID 当 offset 是本结构最常见的误用。
 */
@Service
public class DailyCheckInService {

    // 日期格式固定为 ISO 基本格式：key 按天滚动，天然按天 TTL/统计，不需要自己拼维度
    private static final DateTimeFormatter DAY = DateTimeFormatter.BASIC_ISO_DATE;

    private final ReactiveStringRedisTemplate redis;

    public DailyCheckInService(ReactiveStringRedisTemplate redis) {
        this.redis = redis;
    }

    /** 当日签到 key：test20:bitmap:checkin:20260923——一天一把 bit 阵列 */
    private String key(LocalDate day) {
        return "test20:bitmap:checkin:" + DAY.format(day);
    }

    /**
     * 签到：返回 true = 本次首次签到（旧位为 0），false = 今天已经签过。
     * setBit 的旧值返回值在这里就是业务语义——不需要"先 get 再 set"两步（那会引入并发竞态）。
     */
    public Mono<Boolean> checkIn(long userId, LocalDate day) {
        // offset 用用户 ID：数字紧凑是 Bitmap 的前提（见类注释的误用警告）
        return redis.<String, String>opsForValue()
                .setBit(key(day), userId, true);
    }

    /** 查某人某天是否签到：getBit 直读，不存在的 key 位读一律返回 false（位阵列无"空 key"错误） */
    public Mono<Boolean> checkedIn(long userId, LocalDate day) {
        return redis.<String, String>opsForValue()
                .getBit(key(day), userId);
    }

    /** 当日签到总数：bitCount 在模板层不存在（javap 实证），走 execute 逃生口直连底座 */
    public Mono<Long> checkedInCount(LocalDate day) {
        return redis.execute(connection ->
                // 底座同是响应式：返回 Mono 直接编链，序列化已由模板统一约定（key 为字符串字节）
                connection.stringCommands()
                        .bitCount(redis.getStringSerializer().serialize(key(day))));
    } // 注意：execute 返回 Flux，此处 Mono 语义由底座单值命令天然保证（Mono.from(flux) 亦可显式转换）

    /** 三日连续签到判定：三天都 getBit 为 true——连续性业务用与运算组合三次位读 */
    public Mono<Boolean> checkedThreeDaysRow(long userId, LocalDate today) {
        return Mono.zip(checkedIn(userId, today),
                        checkedIn(userId, today.minusDays(1)),
                        checkedIn(userId, today.minusDays(2)))
                // zip 聚合三元组：全部 true 才放行——响应式里"多个独立读再合并"的标准编链
                .map(t -> t.getT1() && t.getT2() && t.getT3());
    }
}
```

**验证**（curl + redis-cli 双向对账）：

```bash
# ① 签到两个用户：首次返回 true（旧位 0）
curl -s -X POST "localhost:8081/test20/checkin/1001"
# 预期输出：first-time: true
curl -s -X POST "localhost:8081/test20/checkin/1002"
# 预期输出：first-time: true
# ② 1001 重复签到：返回 false（旧位已是 1）——防重复计数的语义直接来自 setBit 旧值
curl -s -X POST "localhost:8081/test20/checkin/1001"
# 预期输出：first-time: false
# ③ 当日总数：与 redis-cli BITCOUNT 同源对账
curl -s "localhost:8081/test20/checkin/count"
# 预期输出：2
docker exec redis-lab redis-cli BITCOUNT test20:bitmap:checkin:20260923
# 预期输出：2
# ④ 连续三日判定：只签了一天 → false
curl -s "localhost:8081/test20/checkin/1001/streak"
# 预期输出：three-days-row: false
```

失败排查：`checkedInCount` 编译报错找不到 `bitCount` → 你在模板层找的（它不在 `opsForValue` 上，在底座 `stringCommands()`）；总数对不上 → offset 不是纯数字（用户 ID 里混入了非数字段，位偏移被计算成意外位置）；`first-time` 恒为 false → 复用同一用户 ID 并发签到造成的正常语义，还是 key 拼错日期格式（`BASIC_ISO_DATE` 输出 `20260923` 无连字符）。

## 3. HyperLogLog：独立访客统计（12KB 换一个带误差的计数）

### 3.1 模型与实证签名

HyperLogLog（HLL）回答的问题是：**"来过多少个不同的东西"**——只要数量，不要名单。它的极端取向：不管你 add 一万个还是一亿个元素，单个 key 恒定约 12KB 内存；代价是结果是**估算值**（Redis 官方口径：标准误差约 0.81%），且**永远取不回成员**。

javap 实证签名（`ReactiveHyperLogLogOperations<K,V>`）：

```java
// 实证签名：
// Mono<Long> add(K key, V... values)        ← 添加一个或多个元素；返回"本次新贡献的估算基数增量"
// Mono<Long> size(K... keys)                ← 估算基数（多 key = 合并估算，不落盘）
// Mono<Boolean> union(K destKey, K... src)  ← 把多个 key 合并估算结果存进 destKey（落盘）
// Mono<Boolean> delete(K key)
```

`add` 的返回值值得说一句：它是**本次调用让估算基数增长了多少**——由于估算特性，同一元素重复 add 时返回值可能是 0 也可能是 1，**不能拿它当"是否首次"的精确判据**（那是 Bitmap/Set 的职责）。HLL 的契约只有 `size` 的估算量级。

### 3.2 场景与选型边界：HLL 还是 Set？

Agent 应用里"去重计数"无处不在：每日独立访客、独立调用的用户数、触达的独立会话数。选型只有一个分叉——**要不要名单**：

| | Set（01 篇） | HyperLogLog（本篇） |
|---|---|---|
| 拿什么 | 精确基数 + **完整成员名单** | 估算基数（±0.81%）+ **永远拿不到成员** |
| 内存 | 与成员数成正比 | 恒定 ~12KB/key |
| 判"某人来过吗" | SISMEMBER 精确判定 | **做不到**（成员不可读） |
| 适合 | 去重后还要遍历/判定 | 只上报表的量级数字（日报 UV、大盘独立数） |

一句话：**报表用 HLL，名单用 Set，防重用 Bitmap**——三种"去重"各有各的岗位。

### 3.3 完整示例：独立访客统计服务

```java
// test20/src/main/java/demo/test20/store/VisitorStatService.java
package demo.test20.store;

import org.springframework.data.redis.core.ReactiveHyperLogLogOperations;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;

/**
 * 独立访客统计（HyperLogLog 形态）：key 按天滚动，元素 = 访客标识（用户 ID 或匿名 session）。
 * 报表语义：只回答"多少人"，不回答"谁"——需要名单的那条业务线请回 Set/Bitmap。
 */
@Service
public class VisitorStatService {

    private static final DateTimeFormatter DAY = DateTimeFormatter.BASIC_ISO_DATE;

    private final ReactiveStringRedisTemplate redis;
    // HLL 的 operations 从模板按需取：与 opsForValue 同级，每次取用无需缓存引用（模板内部已优化）
    private final ReactiveHyperLogLogOperations<String, String> hll;

    public VisitorStatService(ReactiveStringRedisTemplate redis) {
        this.redis = redis;
        this.hll = redis.opsForHyperLogLog();
    }

    /** 记一次来访：同一访客同天多次 add 只影响估算基数一次（HLL 内部去重） */
    public Mono<Long> visit(String visitorId, LocalDate day) {
        return hll.add(hllKey(day), visitorId);
    }

    /** 当日独立访客估算值：返回值是 ±0.81% 的估算——上报表可以，做计费不行 */
    public Mono<Long> dailyUnique(LocalDate day) {
        return hll.size(hllKey(day));
    }

    /** 近 N 天合并独立数：size 多 key 形态 = 合并估算，不产生中间落盘 key */
    public Mono<Long> uniqueAcrossDays(LocalDate today, int days) {
        // 按天倒推生成 key 列表：连续多天的"并集去重数"是 HLL union 语义的招牌场景
        java.util.List<String> keys = new java.util.ArrayList<>();
        for (int i = 0; i < days; i++) {
            keys.add(hllKey(today.minusDays(i)));
        }
        return hll.size(keys.toArray(String[]::new));
    }

    private String hllKey(LocalDate day) {
        // 与 Bitmap 的 key 同构：维度（天）在 key、对象在元素——两类统计可以按天对齐做交叉验证
        return "test20:hll:visitors:" + DAY.format(day);
    }
}
```

**验证**：

```bash
# ① 三位访客来访（其中 u-1 来两次）——add 返回的增量是估算值，别用它判断"是否首次"
curl -s -X POST "localhost:8081/test20/visit/u-1"
curl -s -X POST "localhost:8081/test20/visit/u-2"
curl -s -X POST "localhost:8081/test20/visit/u-3"
curl -s -X POST "localhost:8081/test20/visit/u-1"
# ② 独立访客估算：3 个不同访客 → 估算 3（量级小时误差体现不出来，量级上亿时仍是 12KB）
curl -s "localhost:8081/test20/visit/unique"
# 预期输出：daily-unique: 3
# ③ redis-cli 侧对账：PFCOUNT 与 size() 同源
docker exec redis-lab redis-cli PFCOUNT test20:hll:visitors:20260923
# 预期输出：3
docker exec redis-lab redis-cli MEMORY USAGE test20:hll:visitors:20260923
# 预期输出：约 12xxx 字节——与访客量无关的恒定量级，这就是 HLL 存在的意义
```

失败排查：`unique` 返回 0 → 访客标识没传到（端点参数名对不上）；想要精确数字却用了 HLL → 回看 §3.2 分叉（要名单/精确 → Set）；`MEMORY USAGE` 报错 → 键不存在（先跑 ①）。

## 4. GEO：位置存取与半径检索（底层是有序集合）

### 4.1 模型与实证签名

GEO 结构把**经纬度编码成 52 bit 的分数**塞进有序集合：member 是资源标识，score 是 geohash 编码的位置——所以它天然继承 ZSet 的按 member 删改，同时解锁"按距离检索"。三维坐标定位到 Agent 场景：**边缘节点就近调度**（会话路由到最近的推理节点）、**资源位置查询**。

javap 实证签名（`ReactiveGeoOperations<K,M>`，M = member 类型）：

```java
// 实证签名：
// Mono<Long> add(K key, Point point, M member)                       ← 写入位置
// Mono<Distance> distance(K key, M member1, M member2, Metric metric) ← 两 member 距离（可指定单位）
// Mono<Point> position(K key, M member)                              ← 读回坐标
// Flux<GeoResult<GeoLocation<M>>> search(K key, GeoReference<M> ref, Distance radius)  ← 半径检索（新形态）
// （radius(K, Circle) 等旧形态签名仍在，新代码用 search 系列）
```

`search` 的返回 `GeoResult` 自带 **distance 字段**——检索结果的每个成员都附带着与参考点的距离，排序就近天然完成，不需要自己再算。

### 4.2 完整示例：边缘节点就近调度服务

```java
// test20/src/main/java/demo/test20/store/NearbyNodeService.java
package demo.test20.store;

import org.springframework.data.geo.Distance;
import org.springframework.data.geo.Metric;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.connection.RedisGeoCommands;
import org.springframework.data.redis.core.ReactiveGeoOperations;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.domain.geo.GeoReference;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * 边缘节点就近调度（GEO 形态）：member = 节点 ID，位置 = 节点经纬度。
 * 上线时 add 一次，调度时 search 半径检索——检索结果自带距离，就近排序零成本。
 */
@Service
public class NearbyNodeService {

    private final ReactiveGeoOperations<String, String> geo;

    public NearbyNodeService(ReactiveStringRedisTemplate redis) {
        // 同一模板取 GEO operations：member 序列化沿用模板约定（字符串），位置由 Point 承载
        this.geo = redis.opsForGeo();
    }

    /** 节点上线注册位置：重复 add 同一 member = 位置更新（GEO 底层是 ZSet，member 唯一） */
    public Mono<Long> register(String nodeId, double lon, double lat) {
        // 参数顺序注意：Point(经度, 纬度)——与地理习惯(纬度,经度)相反，写反了 search 结果会漂移到海里
        return geo.add("test20:geo:edge-nodes", new Point(lon, lat), nodeId);
    }

    /** 找某坐标半径内的节点：结果按距离升序自带 Distance——就近调度不需要二次排序 */
    public Flux<NodeWithDistance> withinKm(double lon, double lat, double km) {
        return geo.search("test20:geo:edge-nodes",
                        // GeoReference.byPoint：以坐标为参考点（也可 byMember 以某节点为参考）
                        GeoReference.<String>fromPoint(new Point(lon, lat)),
                        new Distance(km, Metric.KILOMETERS))
                .map(r -> new NodeWithDistance(
                        r.getContent().getName(),      // member = 节点 ID
                        r.getDistance().getValue()));  // 检索结果自带距离（单位同检索参数）
    }

    /** 两节点间距离：运维对账/调度决策共用一个出口 */
    public Mono<Double> distanceKm(String fromNode, String toNode) {
        return geo.distance("test20:geo:edge-nodes", fromNode, toNode, Metric.KILOMETERS)
                .map(Distance::getValue);
    }

    /** 检索结果载荷：节点 ID + 距离（record 嵌套在唯一生产者类体内） */
    public record NodeWithDistance(String nodeId, double km) {}
}
```

**验证**：

```bash
# ① 注册三个节点（北京/上海/广州坐标）
curl -s -X POST "localhost:8081/test20/edge/register?node=edge-bj&lon=116.40&lat=39.90"
curl -s -X POST "localhost:8081/test20/edge/register?node=edge-sh&lon=121.47&lat=31.23"
curl -s -X POST "localhost:8081/test20/edge/register?node=edge-gz&lon=113.26&lat=23.13"
# 预期输出各为：registered: 1
# ② 以北京坐标找 500km 内节点：只有 edge-bj 自己（京沪约 1000km+）
curl -s "localhost:8081/test20/edge/search?lon=116.40&lat=39.90&km=500"
# 预期输出：edge-bj @ 0.0 km（仅一条）
# ③ 半径放大到 1500km：京沪都出现，且自带距离、按近到远排序
curl -s "localhost:8081/test20/edge/search?lon=116.40&lat=39.90&km=1500"
# 预期输出：edge-bj @ 0.0 km → edge-sh @ 约1068 km（排序即就近结论）
# ④ 两点距离对账
curl -s "localhost:8081/test20/edge/distance?from=edge-bj&to=edge-sh"
# 预期输出：约 1068.xx km（与 ③ 的自带距离一致——同一 geohash 计算源）
```

失败排查：search 结果为空 → 经纬度写反（`Point(经度, 纬度)`，中国境内纬度约 20-50、经度约 73-135，写反后参考点落在别国海域）；距离单位不对 → `Metric.KILOMETERS` 漏传时默认单位是米（数值大 1000 倍）；重复 register 报错 → 不会报错，member 唯一是更新语义（底层 ZSet），这是特性不是 bug。

### 4.3 三个服务的统一验证端点

三个 Service 对应的全部 curl 端点收进一个 Controller——壳只做参数转换，结构语义全在 store 层（01/02 篇同口径）：

```java
// test20/src/main/java/demo/test20/controller/ExtTypesController.java
package demo.test20.controller;

import demo.test20.store.DailyCheckInService;
import demo.test20.store.NearbyNodeService;
import demo.test20.store.VisitorStatService;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.LocalDate;

/** 三种扩展结构的验证端点：签到(Bitmap) / 访客(HLL) / 边缘节点(GEO)，路径三段互不重叠。
 *  为什么收进一个类：三者都是"扩展结构的验证壳"，单独建三个 Controller 会让 demo 目录碎成三份——
 *  收口边界是"验证用途"，不是数据结构；真实业务的 Controller 按业务域拆，不按数据结构拆。 */
@RestController
@RequestMapping("/test20")
public class ExtTypesController {

    // 三个 Service 各管一类结构：控制器不掺结构语义，只把 HTTP 参数翻译成 Service 调用
    // ——结构选型的"为什么"在 §5 速查表，端点存在的意义只是让每个判据都能 curl 出来
    private final DailyCheckInService checkIn;
    private final VisitorStatService visitor;
    private final NearbyNodeService nearby;

    // 构造器注入三件套：字段 final + 参数同名，新增结构时编译器强制补齐装配（不可变装配的常规形态）
    public ExtTypesController(DailyCheckInService checkIn,
                              VisitorStatService visitor,
                              NearbyNodeService nearby) {
        this.checkIn = checkIn;
        this.visitor = visitor;
        this.nearby = nearby;
    }

    // —— Bitmap：签到三件套 ——（日期取当天：演示口径固定，真实场景由客户端时区决定）
    // 三条路径故意全用名词（checkin/count/streak）：端点名跟资源走，动词藏在 HTTP method 里
    @PostMapping("/checkin/{userId}")
    public Mono<String> checkIn(@PathVariable long userId) {
        // "first-time" 是 setBit 旧值的直接翻译：调用方不改代码就能演示防重复计数语义
        return checkIn.checkIn(userId, LocalDate.now())
                .map(first -> "first-time: " + first);
    }

    @GetMapping("/checkin/count")
    public Mono<String> count() {
        // 这里对接的是逃生口 bitCount：端点只做文本化，让 curl 能与 redis-cli BITCOUNT 逐字对账
        return checkIn.checkedInCount(LocalDate.now())
                .map(n -> String.valueOf(n));
    }

    @GetMapping("/checkin/{userId}/streak")
    public Mono<String> streak(@PathVariable long userId) {
        // 三日连签 = 三次独立位读的与运算：读并发出（Mono.zip）而非串行依赖，时延等于一次位读
        // ——连签这类"多天与"需求是 Bitmap 分桶（按天 key）后唯一的组合成本，换 Set 同样要做
        return checkIn.checkedThreeDaysRow(userId, LocalDate.now())
                .map(b -> "three-days-row: " + b);
    }

    // —— HLL：来访与估算 ——（注意 URL 是 /visit 不是 /hll：端点按业务命名，结构选择留在 store 层）
    @PostMapping("/visit/{visitorId}")
    public Mono<String> visit(@PathVariable String visitorId) {
        // 故意把估算增量暴露出来：多刷几次会看到同访客的 delta 在 0/1 间波动——
        // 这正是 §3.1 "add 返回值不能当首次判据"的活体证据
        return visitor.visit(visitorId, LocalDate.now())
                .map(delta -> "hll-delta: " + delta);
    }

    @GetMapping("/visit/unique")
    public Mono<String> unique() {
        // 大量级下这个数字会有 ±0.81% 的波动：端点直接透传，让读者亲眼观察估算语义
        return visitor.dailyUnique(LocalDate.now())
                .map(n -> "daily-unique: " + n);
    }

    // —— GEO：注册/半径检索/两点距离 ——（经纬度从 query 传入：演示直收坐标，真实场景来自节点注册表）
    @PostMapping("/edge/register")
    public Mono<String> register(@RequestParam String node,
                                 @RequestParam double lon,
                                 @RequestParam double lat) {
        // 返回 1 是"新增"、再次注册返回 0 是"更新"——底层 ZSet member 唯一，无需幂等处理
        return nearby.register(node, lon, lat)
                .map(n -> "registered: " + n);
    }

    @GetMapping("/edge/search")
    public Flux<String> search(@RequestParam double lon,
                               @RequestParam double lat,
                               @RequestParam double km) {
        // GeoResult 自带距离：map 出"节点 @ 距离"文本，就近排序已由检索完成
        // ——Flux 直返：检索结果流式序列化给调用方，WebFlux 的 SSE/JSON 流都吃这一形态
        return nearby.withinKm(lon, lat, km)
                .map(n -> n.nodeId() + " @ " + n.km() + " km");
    }

    @GetMapping("/edge/distance")
    public Mono<String> distance(@RequestParam String from, @RequestParam String to) {
        // 与 search 的自带距离同源（同一 geohash 编码）：两个端点的数字可以互相印证
        // distance 对不存在的 member 返回空 Mono：map 不执行、HTTP 层表现为空体——空态语义由底层透传
        return nearby.distanceKm(from, to)
                .map(d -> from + " -> " + to + ": " + d + " km");
    }
}
```

## 5. 三种结构选型速查

| 你要回答的问题 | 结构 | 为什么不是别的 |
|---------------|------|---------------|
| "某用户某天**做没做**某事"（逐人判定） | Bitmap | Set 能答但内存 ×100；HLL 答不了（无成员） |
| "今天**多少人**做过"（总量） | Bitmap `bitCount`（逃生口） | 精确总量用位计数；Set 的 SCARD 同样对但内存贵 |
| "今天大概**多少不同的人**来过"（只要量级） | HyperLogLog | 恒定 12KB 对上亿量级；Set/Bitmap 都做不到恒定内存 |
| "这些天**合起来**大概多少人" | HLL `size(多key)` | 跨 key 并集是 HLL 的招牌；Set 合并要 SUNIONSTORE 落盘大 key |
| "找**附近的**资源/节点" | GEO | 位置检索是它的本职；用 ZSet 自己编码 geohash 等于重造它 |
| "某资源**离这里多远**" | GEO `distance` | 一条命令；自己算 Haversine 又错又慢 |

**共同的边界**：三者都是"取向极端"的结构——Bitmap 只存布尔、HLL 只有量级没有名单、GEO 只有二维位置。一旦需求往"要名单/要精确/要多维"方向移动半步，就回到 01 篇的基础结构。

## 6. 生产态升级（预埋路径）

| 升级项 | 本篇现状 | 做法 | 触发时机 |
|--------|---------|------|---------|
| 签到 key 生命周期 | 按天滚动、无过期 | 保留期内 `expire`（如 90 天报表口径），防冷 key 堆积 | 上线第一天就该加 |
| 大 ID 稀疏位阵列 | offset = 用户 ID 原值 | 用户 ID 若稀疏（如 10^9 量级散布），改为"号段映射"紧凑 ID 或按号段拆 key | ID 不连续时 |
| HLL 精度口径 | 直接上报表 | 与业务约定"估算值"口径（±0.81%）；计费/审计场景禁用 | 上报表前 |
| GEO 检索分页 | `search` 全量返回半径内结果 | 加 `GeoSearchCommandArgs.limit(n)` 截断；超大半径改分片检索 | 单半径命中上万 member 时 |
| 位统计批量 | 逐 key bitCount | 底座 `bitOp`（AND/OR 多 key 合成）做"任一天活跃"复合统计 | 旬报/月报口径 |

## 7. 适用与不适用

**适用**：布尔打点（签到/活跃/已读/风控标记）、量级报表（UV/独立数/大盘）、位置检索（就近调度/半径圈选）——以及一切"**要内存极致**且**能接受该结构的精度取向**"的计数与检索场景。
**不适用**：要成员名单（回 Set）、要精确报表值（回 Set/独立计数服务）、三维以上位置或室内定位（GEO 只有经纬度）、需要按位范围查询成员列表（Bitmap 反查名单要遍历位，等价于全量扫——那是 Set 的活）。

## 8. 回归验证

| # | 核对项 | 判据 |
|---|--------|------|
| 1 | 三种结构各自的"极端取向"说得出口 | Bitmap 省到 bit / HLL 恒定 12KB 换误差 / GEO 编码进 ZSet（§1 表） |
| 2 | setBit 返回旧值为什么有用 | 一次调用 = 写入 + 是否首次判定，无并发竞态（§2.1） |
| 3 | bitCount 在哪、怎么够到 | 模板层没有；`execute(ReactiveRedisCallback)` → 底座 `stringCommands().bitCount()`（§2.2） |
| 4 | HLL 的 add 返回值能不能当"首次"判据 | 不能——估算增量有波动；首次判定归 Bitmap/Set（§3.1） |
| 5 | "报表/名单/防重"三个岗位怎么分 | 报表 HLL、名单 Set、防重 Bitmap（§3.2 表） |
| 6 | GEO 的 Point 参数顺序 | `Point(经度, 纬度)`——写反结果漂移（§4.2） |
| 7 | 三份 curl 验证全过 + redis-cli 对账 | §2.3 ①-④ / §3.3 ①-③ / §4.2 ①-④ |

**延伸阅读**：五种基础结构与去重 Set → [附录 20/01-五种数据类型操作]；模板与逃生口机制 → [附录 20/00-总览与环境搭建]；Redis 官方语义 → [HyperLogLog 教程](https://redis.io/docs/latest/develop/data-types/hyperloglogs/) 与 [GEO 教程](https://redis.io/docs/latest/develop/data-types/geospatial/)。
