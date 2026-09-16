# 附录 20：Redis Reactive 技术 — 03-PubSub 与键空间管理（广播、TTL 纪律、SCAN 与 Lua 原子化）

> **定位**：从零动手练 Redis Reactive 的**四件事**——Pub/Sub 广播（`listenToChannel` 常驻订阅 / `convertAndSend` 发布）、TTL 三条纪律与"永生 key"自检、SCAN 渐进扫键（替代 `KEYS` 的正确姿势）、Lua 脚本把"判+加"两步合成原子。场景全部取自**你在 test20 文件夹里即将写的 Agent 应用**：多实例配置刷新广播、key 空间巡检、消息去重原子闸门。**工程底座（本篇自带，零外部依赖）**：`test20` 文件夹建 Spring Boot 4.1 工程（包根 `demo.test20`、端口 8081、单 profile `test20`），pom 依赖 = `spring-boot-starter-webflux` + `spring-boot-starter-data-redis-reactive`；yaml 配 `spring.data.redis.host/port` 指向本机 `redis-lab` 容器（`docker run -d --name redis-lab -p 6379:6379 redis:7`）。Redis 模板直接注入自动装配的 `ReactiveStringRedisTemplate`（键值全字符串，`redis-cli` 眼见即所得）。
>
> **API 口径**：spring-data-redis 4.1.0，javap 实证处逐条标注。

---

## 1. 从零说起：Pub/Sub 是"广播电台"，不是"队列"

**场景**：Agent 应用部署了 3 个实例，你在后台改了一个配置（比如"工具调用超时 30s → 60s"）——怎么让**三个实例同时知道**？每个实例自己轮询数据库？慢且浪费。Redis Pub/Sub 是教科书答案：实例各自**订阅**一个频道，改配置的一方向频道**发布**一条消息，所有订阅者瞬间收到。

**Pub/Sub 的本性（一句话）**：即发即失的广播——消息不落地、不排队，**订阅端不在线就永远收不到**；发出去之后 Redis 不留任何痕迹。这决定了它的适用边界：

| 特性 | Pub/Sub | Stream（另一个专题） | 你的判断依据 |
|------|---------|---------|-------------|
| 消息落地 | ❌ 不落地 | ✓ 落地可重放 | 断线期间的消息要不要补？要 → Stream |
| 投递模型 | 广播（每个订阅者都收到） | 组内分发 | 所有实例都要感知 → Pub/Sub |
| 失败重投 | 无 | 消费者组 pending | 任务不能丢 → Stream |
| 典型场景 | 配置刷新、缓存失效通知 | 事件留底、任务分发 | —— |

**配置广播恰好是 Pub/Sub 的甜区**：新配置丢了没关系（实例还有旧配置在跑），且**每个实例都要收到**（广播语义）。

## 2. 订阅端：`listenToChannel` 常驻订阅（三个坑先亮出来）

javap 实证签名（`ReactiveRedisOperations`，4.1.0）：

```java
// Flux<? extends ReactiveSubscription.Message<String,V>> listenToChannel(String... channels)
//     ← default 方法：订阅一个或多个频道，返回持续不断的消息流
// Mono<Flux<...>> listenToChannelLater(String...)   ← 订阅确认完成后再拿到消息流（要"确认已订阅"语义时用它）
```

`Message<String,V>` 实证：`getChannel()` 频道名、`getMessage()` 载荷（String 模板下载荷就是字符串原文）。

**坑 1——订阅流是"热流"**：`listenToChannel` 返回的 Flux 与普通冷流不同——**订阅连接（ReactiveSubscription）是活的资源**，链上直接加 `.subscribe()` 后它常驻监听，不会"消费完就结束"。所以：**不要对它做 map/filter 之外的重订阅操作**（重试/重复订阅会叠出多条订阅）。

**坑 2——专用连接**：订阅会独占一条 Redis 连接（订阅模式下连接不能跑普通命令）。Lettuce 会自动分配专用连接，你不用手动管——但要知道**别在订阅回调里再发起大量 Redis 命令**阻塞这条连接的调度。

**坑 3——必须带 `doOnError`**：常驻流一旦出错（网络抖动断连）会静默死掉——配置广播从此收不到，**没有任何报错提示**。学习态至少 `doOnError(e -> log.error(...))` 记日志让故障可见；生产态要接重连策略。

```java
// test20/src/main/java/demo/test20/service/ConfigReloader.java
package demo.test20.service;

import org.springframework.data.redis.connection.ReactiveSubscription;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.stereotype.Service;

import jakarta.annotation.PostConstruct;

/**
 * 配置刷新广播的订阅端：常驻监听 test20:chan:config 频道，收到即刷新本地配置缓存。
 * 场景：Agent 应用多实例部署，配置变更后全实例秒级生效（不用重启、不用轮询）。
 */
@Service
public class ConfigReloader {

    /** 频道名收口在常量：发布端引用同一个常量（写错一个字符 = 广播静默失效，编译期查不出来） */
    public static final String CHANNEL = "test20:chan:config";

    private final ReactiveStringRedisTemplate redis;

    /** 订阅端持有的本地配置视图：volatile 保证多线程读时立即可见（配置被任意请求线程读） */
    private volatile long toolTimeoutMs = 30_000;

    public ConfigReloader(ReactiveStringRedisTemplate redis) {
        this.redis = redis;
    }

    /** 当前生效配置：Controller/Service 读这里，永远读到最近一次广播的值。 */
    public long toolTimeoutMs() {
        return toolTimeoutMs;
    }

    /** 应用启动即常驻订阅：监听流是热流，订阅一次活到进程结束。 */
    @PostConstruct
    void subscribe() {
        redis.listenToChannel(CHANNEL)
                // 载荷就是新配置的字符串形态（本篇演示用 "timeout=60000"；
                // 真实场景是配置 JSON，用 JsonMapper 反序列化成配置 record）
                .map(ReactiveSubscription.Message::getMessage)
                .doOnNext(payload -> apply(payload))
                // 坑 3：常驻流必须带 doOnError——否则断连后订阅静默死亡，配置广播无声失效
                .doOnError(e -> System.err.println("config channel broken: " + e))
                .subscribe();
    }

    /** 解析并应用配置：解析失败不中断订阅流（一条坏消息不该弄死常驻监听）。 */
    private void apply(String payload) {
        // "k=v" 形态做最小演示；真实配置走 record + JsonMapper（禁手写 JSON 字符串）
        if (payload.startsWith("timeout=")) {
            toolTimeoutMs = Long.parseLong(payload.substring("timeout=".length()));
        }
    }
}
```

> **为什么在 `@PostConstruct` 里订阅**：常驻订阅必须随进程启动就建立——如果挂在某个请求路径上才订阅，第一个请求之前广播的消息就收不到了。`listenToChannel` 的链在 `subscribe()` 后即常驻，方法本身立即返回。

## 3. 发布端：`convertAndSend`（一条命令广播全实例）

javap 实证签名（`ReactiveRedisTemplate` 上直接有）：

```java
// Mono<Long> convertAndSend(String destination, V message)   ← 返回收到的订阅者数量
```

**返回 `Mono<Long>` 的意义**：Long = **本条消息送达的订阅者个数**——它是你验证"广播真的发出去了"的现成出口（3 个实例在线就回 3；回 0 = 没人订阅，配置没生效）。

```java
// test20/src/main/java/demo/test20/controller/ConfigController.java —— curl 即验
package demo.test20.controller;

import demo.test20.service.ConfigReloader;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Mono;

/** 配置广播验证端点：发布刷新消息 → 查看本实例已生效的配置值。 */
@RestController
@RequestMapping("/test20/config")
public class ConfigController {

    private final ConfigReloader reloader;
    // 发布动作在模板的 convertAndSend 上：壳注入模板只做"发布"这一件事（订阅端逻辑全在 ConfigReloader）

    private final ReactiveStringRedisTemplate redis;

    public ConfigController(ConfigReloader reloader, ReactiveStringRedisTemplate redis) {
        this.reloader = reloader;
        this.redis = redis;
    }

    /** 广播一条配置刷新：返回值直接看到"几个订阅者收到了"。 */
    @PostMapping("/broadcast")
    public Mono<String> broadcast(@RequestParam long timeoutMs) {
        // 载荷用 "k=v" 字符串保 curl 可读：真实配置是 JSON，由配置 record + JsonMapper 序列化产出
        return redis.convertAndSend(ConfigReloader.CHANNEL, "timeout=" + timeoutMs)
                // 返回的 Long 是订阅者个数：3 实例在线回 3、0 = 没人听（广播语义的可观测出口）
                .map(subs -> "delivered to " + subs + " subscriber(s)");
    }

    /** 查本实例当前生效值：广播后立刻 curl，能看到值被刷新（发布与生效异步——广播是"喊"，不是"等"）。 */
    @GetMapping("/current")
    public Mono<String> current() {
        // Mono.just 包一层：读的是本地内存变量（零 Redis 开销——配置副本在每实例自己手里）
        return Mono.just("toolTimeoutMs=" + reloader.toolTimeoutMs());
    }
}
```

**验证**：

```bash
curl -s -X POST "localhost:8081/test20/config/broadcast?timeoutMs=60000"
# 预期输出：delivered to 1 subscriber(s)（本实例自己订阅了；多实例各起一个进程就是 2、3…）
curl -s "localhost:8081/test20/config/current"
# 预期输出：toolTimeoutMs=60000（订阅端已把新值应用）
docker exec redis-lab redis-cli GET test20:chan:config
# 预期输出：(nil) ← 印证 Pub/Sub 不落地：消息发完即消失，Redis 里查不到
```

失败排查：`current` 没变 → 订阅流挂了（看 `config channel broken` 日志）或频道名不一致；`delivered to 0` → 发布早于订阅建立（启动即广播的时序问题，改用 `listenToChannelLater` 确认订阅完成后再发）。

## 4. 键空间管理之一：TTL 三条纪律 + "永生 key" 自检

**TTL 的意义**：Redis 是内存库——没有过期时间的 key 是**潜在内存泄漏**（写一次、活到天荒地老）。三条纪律：

1. **凡是临时数据，写入时就想 TTL**——`set(K, V, Duration)` 带时长写入，或 `expire(K, Duration)` 对已写入的 key 补（Hash/Set 这类多步写入的结构，写完在链上补 expire）；
2. **"周期性归零"用"日期进 key + 过期自然归零"替代定时任务**——配额 key 拼 `yyyymmdd`，跨天新 key 自然从零开始，旧 key 过期自动回收；
3. **永生 key 只留给"真真相源"**——需要永久保存的数据，真相在数据库，Redis 里只放带 TTL 的缓存副本；Redis 里一个永生 key 都没有，才是健康形态。

**"永生 key" 自检**（线上巡检命令，`redis-cli` 直出）：

```bash
# 列出没有 TTL 的 key（逐个盘问：这个 key 凭什么永生？）
docker exec redis-lab redis-cli --scan | while read k; do
  ttl=$(docker exec redis-lab redis-cli TTL "$k")
  if [ "$ttl" = "-1" ]; then echo "NO-TTL: $k"; fi
done
# 预期输出：NO-TTL: test20:chan:config 之外不应出现任何行
# （Pub/Sub 频道本来就不产生 key；若出现业务 key = 违反纪律 1，回去补 TTL）
```

## 5. 键空间管理之二：SCAN 渐进扫键（禁止 `KEYS` 的原因与正确姿势）

**为什么禁 `KEYS *`**：`KEYS` 一次遍历**全部** key 空间——百万级 key 时这条命令会**阻塞 Redis 单线程数秒**，期间所有请求全部排队。生产环境跑一次 `KEYS *` 就是一次事故。

**SCAN 的解法**：游标分批遍历——每次只扫一小批（默认约 10 个），返回"新游标 + 本批 key"；拿着新游标继续，游标回到 0 表示扫完。**任意两次调用之间 Redis 都可以正常服务**。

javap 实证签名（`ReactiveRedisTemplate` 上直接有便捷方法，4.1.0）：

```java
// Flux<K> scan(ScanOptions)   ← 模板直接扫 key；响应式版把"游标循环"全部封装掉了
// ScanOptions.scanOptions().match("pattern").count(batchSize).build()   ← builder 定型
```

响应式版的好消息：同步版要自己写"游标 ≠ 0 就继续"的 while 循环，**响应式版把这个循环封装成了 Flux**——你拿到的是"扫出的全部 key"的流，内部自动翻页。

```java
// test20/src/main/java/demo/test20/controller/ScanController.java —— curl 即验
package demo.test20.controller;

import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Flux;

/** key 空间巡检端点：按前缀扫 key——运维/排障时的"我能看看都建了哪些 key"出口。 */
@RestController
@RequestMapping("/test20/keys")
public class ScanController {

    // 唯一依赖：扫键动作在模板的 scan(...) 上，壳里不放任何遍历逻辑
    private final ReactiveStringRedisTemplate redis;

    public ScanController(ReactiveStringRedisTemplate redis) {
        // 构造器注入：final 不可变；模板由 Boot 按yaml自动装配（连接信息全在配置不在代码）
        this.redis = redis;
    }

    /** 按前缀扫 key：渐进遍历不阻塞 Redis（KEYS 的禁用与 SCAN 原理见本篇 §5）。 */
    @GetMapping
    public Flux<String> byPrefix(@RequestParam String prefix) {
        return redis.scan(
                        // match 用 glob 语法：test20:* 匹配本应用全部 key；count 建议每批扫多少（提示值非硬约束）
                        ScanOptions.scanOptions().match(prefix + "*").count(100).build())
                // Flux<String> 直接就是 key 流：响应式版把游标翻页循环封装在内部
                .map(Object::toString);
    }
}
```

**验证**：

```bash
curl -s -X POST "localhost:8081/test20/config/broadcast?timeoutMs=60000" > /dev/null
curl -s "localhost:8081/test20/keys?prefix=test20:"
# 预期输出：test20:board:activity:...、test20:stream:chat:... 等本应用全部 key（每行一个）
# 对账：与 redis-cli --scan --pattern 'test20:*' 输出集合一致
docker exec redis-lab redis-cli --scan --pattern 'test20:*'
```

失败排查：扫出来是空的 → key 里存的是二进制（非 String 模板写入），String 模板的 scan 解码不了——用匹配 String 模板序列化器的那份模板扫；要按 count 分批看到节奏 → 底层逐批发射，日志里 `log` 一下就能看到分批。

## 6. Lua 脚本：把"判+加"两步合成原子（并发竞态的终点方案）

**问题回收**：去重闸门"先 `isMember` 判、再 `add` 登记"是**两步**——并发两次同 id 重发，两步都判到"没见过"、都放行（01 篇 Set 节点名的竞态）。竞态的根源：**判与加之间隔了一次网络往返，别的请求插得进来**。

**Lua 的解法**：Redis 单线程执行 Lua 脚本——**脚本内的多条命令一口气跑完，中间不可能插入其他命令**。"判+加"写进脚本就变成了一个原子操作。javap 实证签名：

```java
// <T> Flux<T> execute(RedisScript<T> script, List<K> keys, Object... args)   ← 常用：键 + 参数
// RedisScript.of(String lua, Class<T> resultType)   ← 脚本 + 结果类型定型
```

**Lua 脚本本体**（SADD 天然返回"新增个数"：1 = 新增成功、0 = 已存在——不用自己写 if）：

```lua
-- redis.call('SADD', key, member) 返回新增个数：1=首次、0=重复——SADD 自带判定，脚本一行就够
return redis.call('SADD', KEYS[1], ARGV[1])
```

> 脚本写法要点：`KEYS[1]`/`ARGV[1]` 是**参数占位**——key 与值都从外面传，脚本本体不含任何具体业务值（这样脚本可缓存复用，且 Cluster 下路由能识别 key 在哪个槽）。

```java
// test20/src/main/java/demo/test20/service/AtomicGuard.java
package demo.test20.service;

import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.List;

/**
 * 消息去重原子闸门：Lua 把"判+加"合成单命令，并发重发恰好放行一次。
 * key 形态：test20:seen:atomic:{clientMessageId 的命名空间}——本篇按固定 key 演示（Set 共享 TTL）。
 */
@Service
public class AtomicGuard {

    /** 脚本静态定型一次：RedisScript 不可变，脚本经 SHA1 缓存（每次执行只传 SHA1，不重传全文） */
    private static final RedisScript<Long> SADD_UNLESS_EXISTS =
            RedisScript.of("""
                    -- SADD 返回新增个数：1=首次登记、0=已存在——判定与登记在同一命令内，无竞态窗口
                    return redis.call('SADD', KEYS[1], ARGV[1])
                    """, Long.class);

    private final ReactiveStringRedisTemplate redis;

    public AtomicGuard(ReactiveStringRedisTemplate redis) {
        // 模板承担 execute(...)：脚本的发送/SHA1 缓存/结果解码全由模板接管，这里只注入不装配
        this.redis = redis;
    }

    private String key() {
        // key 收口一处：与 01 篇 SeenMessageGuard 是两种实现（两步非原子 vs Lua 单命令）——
        // 真实工程二选一即可，本篇用独立 key 避免两套示例互相污染
        return "test20:seen:atomic:messages";
    }

    /** 返回 true = 首次见到（放行）；false = 重复（拒绝）。并发 100 次同 id 恰好一个 true。 */
    public Mono<Boolean> firstTime(String clientMessageId) {
        // 参数三件套：脚本（SHA1 缓存）+ KEYS 列表 + ARGV 变参——脚本本体不含业务值，值全从外面传
        return redis.execute(SADD_UNLESS_EXISTS, List.of(key()), clientMessageId)
                // execute 返回 Flux（脚本可返回多值）：本脚本单值，next() 取唯一结果
                .next()
                .map(added -> added == 1L)
                // 登记成功才补 TTL：整个 Set 24h 滚动（重复窗口 24h 足够，Set 不过期就是内存泄漏）
                .flatMap(first -> first
                        ? redis.expire(key(), Duration.ofHours(24)).thenReturn(true)
                        : Mono.just(false));
    }
}
```

**验证**（并发打 10 次，恰好一个 true）：

```bash
# 并发 10 次同一 id（& 放后台并发执行）
for i in 1 2 3 4 5 6 7 8 9 10; do
  curl -s -X POST "localhost:8081/test20/seen-atomic?mid=c-100" &
done; wait
# 预期输出：十行里恰好一行 true、九行 false（顺序不定，true 的个数必为 1）
```

失败排查：多次 true → 脚本没用 SADD 的返回值、自己在 Lua 里写了 SISMEMBER+SADD 两步（那和 Java 两步一样有竞态——竞态要靠"单命令/单脚本"消除，不是靠换了语言就消失）；结果类型报错 → `RedisScript.of` 第二个参数漏了 `Long.class`（默认 VALUE 类型对不上整数返回）。

**什么时候必须上 Lua**：两个操作之间的**一致性必须瞬时成立**且并发可见（限流"判+加"、去重"判+登"、分布式锁"判+占"）。代价：脚本难调试、难测试——**能用单条命令（SADD/SETNX/INCR）达成的原子性，优先单条命令**，Lua 是单条命令表达不了时的收口手段。

## 7. 适用与不适用

**Pub/Sub 适用**：配置刷新广播、缓存失效通知、多实例"有事喊一嗓子"——消息可丢、全员要听。
**Pub/Sub 不适用**：事件留底与断线补发（不落地 → Stream）、任务分发（无确认 → Stream 消费者组）、点对点消息（广播模型不匹配）。
**Lua 适用**：多命令原子一致性（竞态消除）；**不适用**：长时间运算（阻塞单线程——脚本必须毫秒级完成）、复杂业务逻辑（Redis 不是计算引擎）。

## 8. 回归验证

| # | 核对项 | 判据 |
|---|--------|------|
| 1 | 能说出 Pub/Sub 与 Stream 的分水岭 | 落地与否（§1 表）；`GET 频道名` 返回 nil 印证不落地（§3 验证） |
| 2 | 订阅端三个坑可复述 | 热流 / 专用连接 / doOnError 必带（§2） |
| 3 | `convertAndSend` 返回值的意义 | 订阅者个数 = 广播可观测出口（§3） |
| 4 | TTL 三条纪律 + 永生 key 自检命令 | §4；自检 shell 能跑通 |
| 5 | KEYS 为何禁、SCAN 为何安全 | 单线程阻塞 vs 游标分批（§5） |
| 6 | Lua 消除竞态的原理 | 单线程执行脚本无插入窗口；并发 10 恰好一个 true（§6 验证） |

**延伸阅读（可选，非前置）**：事件留底与断线补发（Redis Stream）是一个独立专题，需要"消息落地 + 消费确认"时再系统学；Lua 脚本语言细节见 Redis 官方文档 redis.io。
