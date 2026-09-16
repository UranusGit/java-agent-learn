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

## 8. 企业级定位：Pub/Sub 是"传令兵"，不是"运输队"（重要收束）

这一节回答一个新手高频误区：**"能不能让对话内容（chunk）从频道里流向前端？"** 判定只需看一眼频道消息的内容：

| 频道里跑什么 | 判定 | 原因 |
|---|---|---|
| **信号**（sessionId、"有新帧了"、"配置变了"）——数据各自回源 | **企业级**（工业界标配） | 信号丢了只损失一点实时性，数据本体在落地通道里毫发无损 |
| **业务载荷**（chunk 原文直接在频道里跑） | **demo 形态** | 不落地的通道承载"必须交付的数据"——丢了就真丢了，正确性没有地基 |

**载荷走 Pub/Sub 的三条结构性硬伤**（全是协议天性，不是写法问题）：① **不落地**——订阅端晚一拍（连接建立中/重连中/实例重启中），消息永久蒸发；② **无确认无背压**——fire-and-forget 广播，给不了业务投递的最低要求（至少一次）；③ **连接模型脆弱**——每条订阅独占连接、断线即静默死亡。核心不变式一句话：**通知可丢，数据不可丢——数据只走落地通道，Pub/Sub 只负责加速感知。**

### 8.1 反面教材：为什么"快照 + 直播拼接"必然漏帧

最常见的错误接法：读端先 `range` 取历史快照，再 `concatWith(listenToChannel)` 听直播——两个来源拼成一条流。**漏帧点在两源交接缝**：

```mermaid
sequenceDiagram
    participant W as 写端
    participant R as Redis
    participant RD as 读端链
    RD->>R: ① XRANGE 快照（定格在第 10 帧）
    RD->>R: ② 快照流完成
    Note over RD: concatWith 此后才发 SUBSCRIBE<br/>（订阅生效 = 一次网络往返）
    W->>R: ③ XADD 第 11 帧
    W->>R: ④ PUBLISH 第 11 帧（此刻尚无订阅者）
    RD->>R: ⑤ 订阅生效，只收得到之后的帧
    Note over RD: 第 11 帧：快照里没有（定格在 10）<br/>直播里也没有（发早了）→ 永久丢失
```

`(快照定格, 订阅生效)` 这个窗口**结构性存在**（一次 SUBSCRIBE 往返），窗口内 PUBLISH 的帧两头接不到、Pub/Sub 无处可补。就算先订后查，窗口内的帧也会被两边**各收一次**（漏变重）——两源拼接的固有缺陷。终止单独走频道还更糟：`done` 丢在缝里 = 前端流不终止 = 会话假死。

### 8.2 企业级的三条主流路线（业务载荷的真实通道）

**路线一：进程内直推 + 落地日志兜底**（中小规模、单实例）——写路径 `concatMap` 帧帧落库，落库成功后**顺手推本进程内的连接**（一个 `Map<sessionId, 连接>` 注册表）；断线重连从落地日志拉。Pub/Sub 压根不出现：单实例时进程内注册表就够。

**路线二：落地日志 + 跨实例信号**（中大规模、多实例，ChatGPT 类产品的形态）：

```mermaid
flowchart TB
    LLM["LLM 流"] --> APP["实例 A：帧帧落事件日志"]
    APP -->|"落库成功后吼一声<br/>（只有 sessionId，零载荷）"| CH["Pub/Sub 频道<br/>chat:events:notify"]
    CH -->|"全实例常驻订阅"| B["实例 B：本地连接表里<br/>有该会话 → 从日志读增量推"]
    CH --> C["实例 C：没有该会话连接<br/>→ 忽略（成本≈0）"]
    APP -.->|"全量落地"| LOG[("事件日志<br/>Redis Stream / 事件表")]
    B --> FE["前端 SSE/WS"]
    FE -.->|"断线重连：从日志拉"| LOG
```

关键分工：**实时帧 = 写路径顺手推 + 信号触发读日志**；**正确性 = 日志落地 + 重连拉取**。信号机制全崩，最多晚几百毫秒（心跳/轮询兜底），帧一帧不少。

**路线三：专业推送基础设施**（超大规模）——业务集群（无状态）与长连接彻底分离：帧进 Kafka，独立的**推送网关集群**（连接层）持有百万长连接、负责按序下发与断连重连；协同文档类再加 OT/CRDT 做多端编辑一致性。业务发版不再牵连百万连接断线。

**三条路线的核心代码骨架**（前两条可直接落到 test20；第三条是超大规模基建，给结构伪代码）：

**路线一核心：进程内连接注册表 + 写路径顺手推**——关键认知是"实时帧不经过任何中间件，就是写线程把帧直接写进本进程的连接"：

```java
// demo/test20/push/LocalConnectionHub.java —— 路线一的进程内注册表（单实例即可用）
package demo.test20.push;

import org.springframework.stereotype.Component;
import reactor.core.publisher.FluxSink;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 本进程的连接注册表：sessionId → 挂在本实例上的推送出口。
 * FluxSink 是 WebFlux SSE 的"写入端句柄"——拿到它就能往那条连接里塞数据。
 * 注意：这张 Map 只在本进程内存里（连接是进程资源），实例重启即空——
 * 这没关系：帧的真相在 Stream，连接断了前端重连拉日志即可（§8.3 状态归宿）。
 */
@Component
public class LocalConnectionHub {

    // CopyOnWriteArrayList：注册/断开高频、遍历推送低频——写时复制避免推送时被并发修改
    private final Map<String, List<FluxSink<String>>> hub = new java.util.concurrent.ConcurrentHashMap<>();

    /** 前端连上（订阅 SSE 端点）时登记：拿到写入句柄挂进注册表。 */
    public void register(String sessionId, FluxSink<String> sink) {
        hub.computeIfAbsent(sessionId, k -> new CopyOnWriteArrayList<>()).add(sink);
        // 连接断开时自动摘除：不摘就是内存泄漏 + 给已死连接推数据
        sink.onDispose(() -> hub.getOrDefault(sessionId, List.of()).remove(sink));
    }

    /** 写路径落流成功后调用：把帧塞给本实例上该会话的所有连接（多端各有一份 sink）。 */
    public void push(String sessionId, String chunk) {
        for (FluxSink<String> sink : hub.getOrDefault(sessionId, List.of())) {
            sink.next(chunk);   // 本进程内直写——零中间件、零网络，这就是路线一"顺手推"的本体
        }
    }
}
```

```java
// demo/test20/controller/ChatWriteController.java —— 路线一的写路径：落流成功才推（推与写同链）
@GetMapping(value = "/test20/chat", produces = org.springframework.http.MediaType.TEXT_EVENT_STREAM_VALUE)
public Flux<String> chat(@RequestParam String sessionId, @RequestParam String message) {
    return client.prompt().user(message).stream().content()
            // concatMap = 上一帧落流成功才处理下一帧：写失败整条流报错，不存在"没出生的帧"
            .concatMap(chunk -> redis.opsForStream()
                    .add("test20:stream:chat:" + sessionId, Map.of("chunk", chunk))
                    // 落流成功（拿到 RecordId 回执）→ 顺手推本进程连接——帧与日志记录一一对应
                    .doOnSuccess(id -> hub.push(sessionId, chunk))
                    .thenReturn(chunk));
}
```

**路线二核心：跨实例信号 + 本地过滤**——写实例和连接不在同一进程，通知过不去，就全实例常驻听频道、各自过滤：

```java
// demo/test20/push/NotifyBridge.java —— 路线二的跨实例信号桥（每个实例启动时常驻一份）
package demo.test20.push;

import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;

/**
 * 跨实例信号桥：① 写端落流成功后 convertAndSend 只发 sessionId（零载荷）；
 * ② 本类常驻订阅频道，收到信号查本地注册表——连接在我这才去日志读增量推。
 * 频道消息丢了的兜底：本类另挂一个慢轮询定时查 Stream 长度（信号只是加速器）。
 */
@Component
public class NotifyBridge {

    public static final String CHANNEL = "test20:chan:chat-notify";
    // private final LocalConnectionHub hub; private final ReactiveStringRedisTemplate redis;（示意收拢）

    @PostConstruct
    void subscribe() {
        redis.listenToChannel(CHANNEL)
                // 消息体就是 sessionId 字符串：没有业务载荷——丢了只是慢，不会丢帧
                .map(msg -> msg.getMessage())
                // 本地过滤 O(1)：该会话的连接不在我这个实例上 → 忽略，广播成本到此为止
                .doOnNext(sid -> { if (hub.hasSession(sid)) hub.pushNewest(sid); })
                .doOnError(e -> System.err.println("notify bridge broken: " + e))
                .subscribe();   // 常驻订阅：启动一次活到进程结束（§2 的正确姿势，不是每请求订一条）
    }

    /** 写端在另一实例上落流成功后调用：只吼一声会话 ID。 */
    public void notify(String sessionId) {
        redis.convertAndSend(CHANNEL, sessionId).subscribe();
    }
}
```

```java
// 写路径的改动只有一行：落流成功后，"顺手推本进程"之外再多吼一声（给别的实例听）
.concatMap(chunk -> redis.opsForStream()
        .add(key, Map.of("chunk", chunk))
        .doOnSuccess(id -> {
            // 本实例的连接直接推（路线一那步不丢）——同一帧先落地、再推送，顺序不可反
            hub.push(sessionId, chunk);
            // ★ 跨实例信号：别的实例上可能挂着该会话的连接——听吼后各自读日志推，载荷不过频道
            bridge.notify(sessionId);
        })
        .thenReturn(chunk));
```

**路线三核心：业务与连接层分离**（超大规模基建，结构伪代码——学习态不落地，看懂分工即可）：

```text
【概念代码：组件级伪代码，真实形态是独立部署的接入层集群】

业务集群（无状态，可随时发版）：
    for chunk in llmStream:                     # 每帧
        eventLog.append(chunk)                  # ① 落地（DB/日志服务）
        kafka.send("chat-events", chunk)        # ② 进消息队列（分区、保留、可重放）

推送网关集群（连接层，独立扩容，百万长连接）：
    kafka.consume("chat-events") -> chunk       # ③ 网关从队列消费帧
    conn = registry.route(chunk.sessionId)      # ④ 查"哪个连接挂在哪个网关节点"
    conn.write(chunk)                           # ⑤ 按序下发；断连由网关负责重连与补拉
```

**三条路线的公共铁律**：① 每帧下行都可溯源到落地存储的一条记录；② 实时性靠"顺手推 + 信号"，正确性靠"存储 + 重连拉取"，两套机制分工明确；③ 通道判定口诀——频道消息里有内容 → 不及格，只有 ID/信号 → 及格。

### 8.3 状态归宿：刷新 / 多实例 / 实例宕机为什么都能恢复

多实例架构里三类状态命运不同，"什么能进内存"有一条铁标准——**实例重启后用户会不会察觉**：

| 状态 | 归宿 | 丢了会怎样 |
|---|---|---|
| 会话事件（每帧内容） | Redis Stream / DB（外部，唯一真相源） | 不允许丢——所以根本不在内存 |
| 设备进度（收到第几帧的坐标） | Redis：`test20:cursor:{sid}:{device}` + TTL | 可丢（重放一遍），放 Redis 连重连补发都省了 |
| 连接注册表（本实例哪些连接在线） | 内存（连接是进程资源，天生只能在这） | 天然随断线消失——**没关系，它被设计为可丢** |

于是三类故障都降维成同一件事——"连接没了，重连即恢复"：**用户刷新** = 前端内存清了，游标在 localStorage/Redis，重连报坐标补发；**实例宕机** = 它上面的连接全断，各端重连落到任意存活实例，坐标在 Redis，补发追平；**多实例通知** = 全实例常驻订阅频道 + 本地连接表过滤（广播 O(实例数)，过滤 O(1)），数据仍从日志读，通知丢失只损实时性。注意订阅是**启动时常驻一次**（§2 的正确姿势），不是每个请求订一条。

## 9. 回归验证

| # | 核对项 | 判据 |
|---|--------|------|
| 1 | 能说出 Pub/Sub 与 Stream 的分水岭 | 落地与否（§1 表）；`GET 频道名` 返回 nil 印证不落地（§3 验证） |
| 2 | 订阅端三个坑可复述 | 热流 / 专用连接 / doOnError 必带（§2） |
| 3 | `convertAndSend` 返回值的意义 | 订阅者个数 = 广播可观测出口（§3） |
| 4 | TTL 三条纪律 + 永生 key 自检命令 | §4；自检 shell 能跑通 |
| 5 | KEYS 为何禁、SCAN 为何安全 | 单线程阻塞 vs 游标分批（§5） |
| 6 | Lua 消除竞态的原理 | 单线程执行脚本无插入窗口；并发 10 恰好一个 true（§6 验证） |
| 7 | "传令兵 vs 运输队"判定 | 频道里有载荷 = demo；只有信号 = 企业级（§8 表） |
| 8 | 快照+直播拼接的漏帧机理 | 交接缝 `(快照定格, 订阅生效)` 内的帧两头接不到（§8.1 时序图） |
| 9 | 三条企业路线与公共铁律 | 进程内直推 / 日志+跨实例信号 / 推送网关；每帧下行可溯源到落地存储（§8.2） |
| 10 | 三类状态归宿与铁标准 | 事件→日志、进度→Redis、连接→内存；"重启后用户是否察觉"（§8.3 表） |

**延伸阅读（可选，非前置）**：事件留底与断线补发（Redis Stream）是一个独立专题，需要"消息落地 + 消费确认"时再系统学；Lua 脚本语言细节见 Redis 官方文档 redis.io。
