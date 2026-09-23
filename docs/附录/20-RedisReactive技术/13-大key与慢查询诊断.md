# 附录 20：Redis Reactive 技术 — 13-大 key 与慢查询诊断（让 Redis 的病在应用侧看得见）

> **定位**：前十二篇讲"怎么用对"，本篇讲"用错了怎么查"——Redis 的三类常见病灶：**大 key**（一个 key 装了太多数据，删除/迁移/读取全卡）、**慢命令**（`KEYS` 全库扫、超大集合的范围读），**内存压力**（逼近 maxmemory 后开始淘汰你以为是台账的数据）。诊断走全体系统一的三出口：**redis-cli 命令、应用日志、actuator 端点**——本篇还用 `ReactiveServerCommands`（javap 实证）把服务端状态拉进自己的诊断端点，让"Redis 健康度"成为一个 curl 可见的接口。**前置**：[00-总览与环境搭建]、[03-PubSub与键空间管理] §5（SCAN 与 KEYS 的禁令出处）。
>
> **API 口径**：spring-data-redis 4.1.0，javap 实证逐条标注；诊断命令为 redis-cli 侧（SLOWLOG/MEMORY/--bigkeys），引官方文档口径。
>
> **工程底座**：与 01-12 篇同一 `test20` 工程，依赖零新增。

---

## 1. 从零说起：三类病灶与它们的症状

Redis 单线程执行命令——**一条病命令拖慢的是全库**。三类病灶的症状与成因：

| 病灶 | 典型成因 | 症状（应用侧看得见的） |
|------|---------|----------------------|
| **大 key** | 把百万 member 的集合/超大 JSON 塞进一个 key | 读它慢、删它更慢（DEL 阻塞）、迁移/备份卡壳；02 篇"流里放引用"与 12 篇"大 value 拆页"防的就是它 |
| **慢命令** | `KEYS *`、超大 ZSet 的全量 RANGE、复杂 Lua | SLOWLOG 里高频出现；同库其他请求尾延迟一起涨（单线程串行的代价，08 篇 §2 的"服务端在干活"） |
| **内存压力** | 无 TTL 的 key 堆积（00 篇纪律②失守）+ maxmemory 到顶 | 开始淘汰（写进来的 key 悄悄消失）或拒绝写入（noeviction 下 OOM 报错） |

诊断的前提是**先有出口**：三类病灶各有一组 redis-cli 命令能确诊（§2-§4），应用侧再用 `ReactiveServerCommands` 把关键指标拉进自己的端点（§5）——这正是"内部状态看不到就先给接口可观察出口"的 Redis 版。

## 2. 大 key 诊断：单 key 精测 + 全库采样

**单 key 精测**（已知嫌疑 key 时）：

```bash
docker exec redis-lab redis-cli MEMORY USAGE test20:digest:session:a1
# 预期输出：~57（字节级精度——小 key 几十字节；value 是什么大小一目了然）
docker exec redis-lab redis-cli DEBUG JMAP 2>/dev/null || true   # 某些发行版禁用 DEBUG，生产以 MEMORY USAGE 为准
```

**全库采样扫描**（不知道嫌疑在哪时）——`redis-cli --bigkeys` 以**采样**方式按类型各报最大的若干 key，**生产安全**（不是全量扫，开销可控）：

```bash
docker exec redis-lab redis-cli --bigkeys -i 0.01
# 预期输出（节选）：按 String/List/Set/Hash/ZSet/Stream 各类型给出
#   [Hash] Biggest Hash found 'user-session:s-1' with 6 fields
#   Summary 里还有各类型的平均大小——"该大的不大、不该大的别大"一眼可判
# -i 0.01 = 每次扫描间隔 10ms：给主库留喘息（不配则全速扫，本身就是一条慢命令）
```

**多大算"大"？没有绝对线，只有参考线**：String 超 10KB、集合类超 5000 个元素、总量占 maxmemory 1% 以上的单 key——命中任何一条就该按 02 篇口径拆分（大内容外置、key 里放引用）。判断线的本质：这个 key 的**单次操作耗时**是否会影响别的请求。

## 3. 慢查询诊断：SLOWLOG 三件套

Redis 自带慢查询日志：**超过阈值的命令**被记入环形缓冲区（默认记最近 128 条、阈值 10 毫秒）。三件套：

```bash
# ① 看阈值与容量（生产上阈值常调严到 1ms，缓冲调大到 1024，多留证据）
docker exec redis-lab redis-cli CONFIG GET slowlog-log-slower-than slowlog-max-len
# 预期输出：slowlog-log-slower-than = 10000（微秒，即 10ms）/ slowlog-max-len = 128

# ② 制造一条慢命令（教学演示：KEYS 全库扫——生产环境这是被禁止的命令，03 篇 §5）
docker exec redis-lab redis-cli KEYS "*"

# ③ 查慢日志：命令指纹、耗时、甚至 key 名都在——但【不含客户端信息】
docker exec redis-lab redis-cli SLOWLOG GET 5
# 预期输出（节选）：每条含 1) 序号 2) 发生时间戳 3) 耗时微秒 4) 命令+key（如 KEYS *）5) 客户端地址
# ④ 清零重测：定位完一轮就 RESET，别让旧证据污染下一轮
docker exec redis-lab redis-cli SLOWLOG RESET
```

**"不含客户端信息"是定位的难点也是方法**：SLOWLOG 告诉你"哪条命令慢"，告诉你不了"谁发的"。定位靠**指纹反查**——命令形态 + key 前缀（`test20:digest:*`）回代码里 grep 调用点；这也是 §4 的 key 命名纪律反过来救命的时刻：前缀分域做扎实了，慢命令才能追到人。

## 4. 内存压力：INFO memory 的三个关键字段 + 淘汰策略口径

```bash
docker exec redis-lab redis-cli INFO memory | grep -E "used_memory_human|maxmemory_human|maxmemory_policy|mem_fragmentation_ratio"
# 预期输出（节选）：
#   used_memory_human:2.5M          ← 当前用量（对照 maxmemory 看水位）
#   maxmemory_human:0B / maxmemory:0 ← 0 = 未设上限（无限吃宿主机内存——生产必须设）
#   mem_fragmentation_ratio:1.4     ← 碎片率：>1.5 说明碎片明显（重启/activedefrag 时机）
docker exec redis-lab redis-cli CONFIG GET maxmemory-policy
# 预期输出：noeviction（默认：内存到顶后写报错——台账类数据的正确策略）
```

**淘汰策略的口径一句话**：缓存类实例用 `allkeys-lru`（冷数据淘汰是缓存的语义，07 篇的"可丢分级"在实例级的表现）；**台账/配额/锁类数据绝不能和缓存混在同一实例**——被 LRU 淘汰的配额计数器等于配额重置（01 篇台账的灾难）。按"可丢分级"拆实例，是内存策略之前的第一道架构决策。

## 5. 应用侧出口：把服务端状态拉进自己的端点

javap 实证（`ReactiveServerCommands`，经 `execute(ReactiveRedisCallback)` 的 `connection.serverCommands()` 取用）：

```java
// 实证签名（节选）：
// Mono<Properties> info(String section)     ← INFO 命令（"memory"/"stats"/"cpu" 分节）
// Mono<String> getConfig(String pattern)    ← CONFIG GET（运行时读服务端配置）
// Mono<Long> dbSize()                       ← DBSIZE：当前 key 总数（水位粗测）
```

把这三个出口封装成诊断端点——**Redis 健康度成为 curl 可见的接口**，与 actuator 的健康检查互为补充（actuator 告诉你"应用活着"，这个端点告诉你"Redis 状态如何"）。

## 6. 完整可运行示例：诊断端点

```java
// test20/src/main/java/demo/test20/controller/DiagnosticsController.java
package demo.test20.controller;

import org.springframework.data.redis.connection.ReactiveRedisConnection;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

/**
 * Redis 诊断端点：把服务端状态（INFO/DBSIZE）拉进应用自己的接口——
 * 诊断三出口的第三出口（actuator/自定义端点），redis-cli 不可达的监控台上也能看 Redis 健康。
 * 三个端点全走 execute 逃生口（serverCommands() 在连接底座上，模板层无封装）——
 * 且全部只读：诊断端点的红线是不引入任何可变运维动作（CONFIG SET 归运维，见 §7）。
 */
@RestController
@RequestMapping("/test20/diag")
public class DiagnosticsController {

    private final ReactiveStringRedisTemplate redis;

    // 注入模板即可：execute 的 callback 里拿到底座连接——模板在这里只承担"提供连接与序列化上下文"
    public DiagnosticsController(ReactiveStringRedisTemplate redis) {
        this.redis = redis;
    }

    /** 内存水位：INFO memory 的三个关键字段 + key 总数——容量告警的数据源 */
    @GetMapping("/memory")
    public Mono<String> memory() {
        // execute 逃生口：info 在 serverCommands() 上（javap 实证），模板层无对应封装
        return redis.execute((ReactiveRedisConnection conn) ->
                        conn.serverCommands().info("memory"))
                .next()   // info 返回单值：Flux 取第一个即完整 Properties（section 一次给齐）
                .map(props -> "used=" + props.getProperty("used_memory_human")
                        + ", fragmentation=" + props.getProperty("mem_fragmentation_ratio")
                        + ", keys=" + "?");
    }

    /** key 总数：DBSIZE 是 O(1)（服务端计数器）——比 KEYS/SCAN 都便宜的水位粗测 */
    @GetMapping("/db-size")
    public Mono<String> dbSize() {
        // 高频轮询也安全（O(1)）：水位曲线的数据源；与 KEYS/SCAN 的成本对比见 §7 纪律 3
        return redis.execute((ReactiveRedisConnection conn) ->
                        conn.serverCommands().dbSize())
                .next()
                .map(n -> "db-size: " + n);
    }

    /** 服务端配置回读：确认生产的关键开关（淘汰策略/慢日志阈值）是否按预期配置 */
    @GetMapping("/config/{pattern}")
    public Mono<String> config(@PathVariable String pattern) {
        // CONFIG GET 走同样的逃生口：诊断只读不写——CONFIG SET 属运维动作不放应用端点
        // 空 pattern 会返回全部配置（信息泄漏面大）：端点强制要求显式 pattern，运维口径再收紧白名单
        return redis.execute((ReactiveRedisConnection conn) ->
                        conn.serverCommands().getConfig(pattern))
                .next()
                .map(s -> s == null ? "(empty)" : s);
    }
}
```

**验证**（三步：水位、配置、确诊流程）：

```bash
# ① 水位与 key 总数：两个诊断端点先行
curl -s "localhost:8081/test20/diag/memory"
# 预期输出：used=2.xM, fragmentation=1.xx, keys=?
curl -s "localhost:8081/test20/diag/db-size"
# 预期输出：db-size: 2x（此前各篇造的 key 总数）

# ② 配置回读：淘汰策略与慢日志阈值（§4 的口径核对就靠它）
curl -s "localhost:8081/test20/diag/config/maxmemory-policy"
# 预期输出：noeviction
curl -s "localhost:8081/test20/diag/config/slowlog-log-slower-than"
# 预期输出：10000（微秒）

# ③ 确诊流程走一遍：先 --bigkeys 采样 → 嫌疑 key MEMORY USAGE 精测 → SLOWLOG 看有无慢命令
docker exec redis-lab redis-cli --bigkeys -i 0.01 | tail -8
docker exec redis-lab redis-cli MEMORY USAGE test20:digest:session:a1
docker exec redis-lab redis-cli SLOWLOG GET 3
# 预期输出：三步各自有数——病灶不存在也应有"干净的空结果"，空即是健康
```

失败排查：`/diag/memory` 报错或空 → `info("memory")` 的 section 名拼错（小写；`next()` 前加 `.log()` 看上游）；`getProperty` 拿到 null → INFO 返回的 Properties 键就是输出里的字段名（`used_memory_human`），逐字对；`--bigkeys` 很慢 → `-i` 间隔没配（它本身就是一条会跑一阵的扫描命令，生产必须限速）。

## 7. 纪律与生产态升级

**三条诊断纪律**：① **先采样后精测**——`--bigkeys` 圈嫌疑、`MEMORY USAGE` 确诊，顺序反了等于全库乱枪；② **SLOWLOG 常态化**——阈值调到 1ms、容量调到 1024，慢命令的证据链只有留得足够长才抓得到偶发；③ **诊断命令也要算成本**——`--bigkeys`/`INFO` 本身占服务端资源，监控轮询频率与实例水位一起规划。

| 升级项 | 本篇现状 | 做法 | 触发时机 |
|--------|---------|------|---------|
| 诊断自动化 | 手动 curl 端点 | 诊断端点接 actuator 自定义 HealthIndicator / 定时采数上监控（Prometheus exporter，原理讲解） | 监控体系接入时 |
| 大 key 清理 | 只诊断不处置 | 确诊后按 02/12 篇拆分：大集合拆分片、大 value 外置引用；删除用 `UNLINK`（异步删，不阻塞主线程） | 确诊大 key 后 |
| 碎片治理 | 只观测 fragmentation | `CONFIG SET activedefrag yes` 主动碎片整理（需版本支持，原理讲解） | 碎片率持续 >1.5 时 |

## 8. 适用与不适用

**适用**：所有把 Redis 当生产依赖的应用——尤其延迟抖动排查（先看 SLOWLOG）、内存容量规划（水位 + 淘汰策略核对）、大 key 上线前的体检（新功能写入的大结构先量一次）。
**不适用**：诊断替代设计（大 key 的正确答案是 02/12 篇的拆分设计，不是靠 UNLINK 兜底）；用 SLOWLOG 替代应用侧 tracing（SLOWLOG 只见命令不见业务——链路归因要回到应用日志与 Trace，那是观测系列的主场）；把诊断命令挂进高频轮询（诊断本身也是负载，§7 纪律 3）。

## 9. 回归验证

| # | 核对项 | 判据 |
|---|--------|------|
| 1 | 三类病灶的症状与成因 | 大 key/慢命令/内存压力各自的"应用侧可见症状"（§1 表） |
| 2 | 大 key 的诊断顺序 | 先 `--bigkeys` 采样圈嫌疑，再 `MEMORY USAGE` 精测确诊（§2/纪律 1） |
| 3 | SLOWLOG 的边界 | 只记命令指纹与 key、不含客户端——定位靠 key 前缀反查（§3） |
| 4 | 淘汰策略的口径 | 缓存 allkeys-lru；台账/锁绝不与缓存混实例（§4） |
| 5 | 应用侧出口怎么建 | `ReactiveServerCommands.info/getConfig/dbSize` + execute 逃生口（§5/§6） |
| 6 | 三步验证全过 | 水位 / 配置回读 / 确诊流程（§6 验证 ①-③） |

**延伸阅读**：KEYS 的禁令与 SCAN → [附录 20/03-PubSub与键空间管理] §5；大 value 拆分设计 → [附录 20/02-Stream事件流] §8 与 [附录 20/12-响应式批量与管道] §5；可丢分级与实例拆分 → [附录 20/07-缓存模式与三防] §9 与 [附录 20/08-线程模型与韧性] §5；Redis 官方慢日志文档 → [SLOWLOG](https://redis.io/docs/latest/commands/slowlog-get/)。
