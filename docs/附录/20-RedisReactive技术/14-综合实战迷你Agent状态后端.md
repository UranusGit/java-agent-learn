# 附录 20：Redis Reactive 技术 — 14-综合实战：迷你 Agent 状态后端（十二篇能力的收官合成）

> **定位**：收官合成篇——把前十三篇的能力组装成一个**完整可运行的迷你 Agent 状态后端**：一次对话请求从进入到返回，依次穿过**限流（09）→ 并发锁（06）→ 路由读取（08 韧性）→ 知识缓存（07 三防）→ 访客统计（05 HLL）→ 事件流留底（02/04）**，每一环都是前篇已经 curl 验证过的组件，本篇只做**组装与端到端演练**。学完本篇，附录 20 的知识从"十四个独立技能"收敛成"一个能跑的状态后端"。**前置**：02/04（事件流）、05（HLL）、06（锁）、07（缓存）、08（韧性）、09（限流）——按阅读地图全部就位后再来。
>
> **API 口径**：与前篇一致（spring-data-redis 4.1.0）；本篇不引入新 API，重点在**编排**。
>
> **工程底座**：`test20` 工程，**前篇的全部类原样复用**（本篇只新增两个文件）。

---

## 1. 目标与总图

需求一句话：**为对话接口提供完整的状态后端**——每个请求要被限流保护、同会话并发要互斥、路由与知识要缓存加速且带韧性、访问要进统计、产出要留底可回放。

```mermaid
flowchart TB
    REQ["对话请求<br/>POST /test20/chat/{sessionId}"] --> GATE["①限流闸门<br/>09·固定窗口"]
    GATE -- "deny" --> R429["直接拒绝（不占任何资源）"]
    GATE -- "allow" --> LOCK["②会话互斥<br/>06·setIfAbsent+Lua"]
    LOCK -- "held" --> R409["快速失败：同会话有请求在处理"]
    LOCK -- "acquired" --> ROUTE["③读路由<br/>08·超时重试降级"]
    ROUTE --> DOC["④读知识文档<br/>07·缓存三防"]
    DOC --> STAT["⑤记访客<br/>05·HyperLogLog"]
    STAT --> PRODUCE["⑥产出回复（模拟）<br/>逐帧写事件流<br/>02/04·XADD留底"]
    PRODUCE --> REL["⑦释放锁"]
    REL --> RESP["SSE 响应给调用方"]
    NOTE["旁路：EXPIRE 载体过期时<br/>10·通知终结会话"] -.-> REQ
```

**读图要点**：①②是**闸门**（不过就快速失败，不消耗后续资源）；③④是**读加速**（缓存与降级都在这条线上）；⑤是**旁路统计**（发完即忘）；⑥⑦是**主流程与收尾**。每一步的失败都有明确去向——这就是 08 篇"可丢分级"在链路上的展开。

## 2. 需求 → 能力映射（对照表即回归清单）

| # | 需求 | 用哪篇的哪招 | 在剧本哪一步 |
|---|------|------------|------------|
| 1 | 单会话防刷 | 09·固定窗口限流 | ① |
| 2 | 同会话并发请求互斥 | 06·`setIfAbsent` + Lua 解锁 | ②⑦ |
| 3 | 路由读取容忍 Redis 抖动 | 08·`retryWhen` + 降级出厂默认 | ③ |
| 4 | 知识文档读加速 + 防穿透/击穿 | 07·Cache-Aside 三防 | ④ |
| 5 | 独立访客量级统计 | 05·HyperLogLog `add` | ⑤ |
| 6 | 对话产出留底、断线可回放 | 02/04·XADD + XRANGE 重放 | ⑥ |
| 7 | 会话超时自动终结 | 10·键空间通知 + sweep | 旁路 |
| 8 | 实体化会话档案 | 11·`@RedisHash` 仓储 | （可选扩展，§7） |

## 3. 组件清单（零重写，只做组装）

| 组件类 | 出处 | 本篇使用的入口 |
|--------|------|--------------|
| `RateLimiterService` | 09 篇 | `decide("fixed", caller, limit, window)` |
| `SessionMutexService` | 06 篇 | `acquire` / `release` |
| `ResilientRouteReader` | 08 篇 | `readRoute(bizLine)` |
| `DocumentCacheService` | 07 篇 | `get(docId)` |
| `VisitorStatService` | 05 篇 | `visit(visitorId, day)` |
| `ChatEventStream` | 02 篇 | `append(sessionId, eventRecord)` |

**组装纪律**：门面只做**编排**（顺序、失败去向、资源收尾），不做业务计算——每个环节的语义仍归各自的组件；这样任何一环升级（比如限流换算法）门面零改动。

## 4. 完整示例：门面与端点

```java
// test20/src/main/java/demo/test20/service/AgentBackendService.java
package demo.test20.service;

import demo.test20.entity.UserSessionEntity;
import demo.test20.repository.UserSessionRepository;
import demo.test20.store.*;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.LocalDate;
import java.util.Map;
import java.util.UUID;

/**
 * 迷你 Agent 状态后端门面：一次对话请求的七步编排（§1 总图）。
 * 只做编排不做业务计算：每一步都是前篇已验证的组件入口——
 * 门面的价值在"失败去向与资源收尾"：deny 早退 / held 早退 / 失锁中断 / finally 释放。
 */
@Service
public class AgentBackendService {

    private static final Duration RATE_WINDOW = Duration.ofSeconds(10);
    private static final int RATE_LIMIT = 5;
    private static final String DOC_ID = "d-1";   // 演示固定取一篇知识文档（07 篇已三防武装）

    private final RateLimiterService limiter;
    private final SessionMutexService mutex;
    private final ResilientRouteReader routeReader;
    private final DocumentCacheService docCache;
    private final VisitorStatService visitor;
    private final ChatEventStream eventStream;
    private final UserSessionRepository sessionRepository;

    // 七个依赖七个环节：门面的构造器就是 §1 总图的"依赖注入版"——一图对一参
    public AgentBackendService(RateLimiterService limiter,
                               SessionMutexService mutex,
                               ResilientRouteReader routeReader,
                               DocumentCacheService docCache,
                               VisitorStatService visitor,
                               ChatEventStream eventStream,
                               UserSessionRepository sessionRepository) {
        this.limiter = limiter;
        this.mutex = mutex;
        this.routeReader = routeReader;
        this.docCache = docCache;
        this.visitor = visitor;
        this.eventStream = eventStream;
        this.sessionRepository = sessionRepository;
    }

    /**
     * 处理一轮对话：返回事件流（round_start → reply → round_end），
     * 事件同时经 ChatEventStream 留底——调用方断线可按 02 篇口径 XRANGE 回放。
     */
    public Flux<String> handleTurn(String sessionId, String visitorId, String userMsg) {
        // ① 限流闸门：以会话为调用方——deny 早退，后面六步零消耗（闸门语义）
        return limiter.decide("fixed", sessionId, RATE_LIMIT, RATE_WINDOW)
                .flatMap(allowed -> allowed
                        ? withLock(sessionId, visitorId, userMsg)
                        // 拒绝响应也留底：回放时能看到"这一轮被限流了"——账本完整性优先于干净
                        : reject(sessionId, "rate-limited"));
    }

    /** ②-⑦：拿锁后的主流程——锁的获取失败与释放收尾都在这一层收口 */
    private Flux<String> withLock(String sessionId, String visitorId, String userMsg) {
        return mutex.acquire(sessionId)
                // ② 拿不到锁 = 同会话上一轮还在处理：快速失败（06 篇纪律 3——让锁兼职排队是语义混淆）
                .flatMapMany(token -> doTurn(sessionId, visitorId, userMsg)
                        // ⑦ 主流程结束（正常/异常都算）释放锁：doFinally 语义，finally 释放是锁纪律
                        .doFinally(sig -> mutex.release(sessionId, token).subscribe()))
                .defaultIfEmpty("held: another turn in progress");
    }

    /** ③-⑥：真正的业务链——读加速 → 旁路统计 → 产出留底 */
    private Flux<String> doTurn(String sessionId, String visitorId, String userMsg) {
        // 旁路⑤记访客：发完即忘（08 篇"可丢"分级——统计丢了不影响对话），独立订阅 + 错误记日志
        visitor.visit(visitorId, LocalDate.now())
                .doOnError(e -> log.warn("visit stat lost: {}", e.getMessage()))
                .subscribe();

        // ③④ 读链：路由（韧性三件套）与文档（三防缓存）——两者都要拿到才能产出
        Mono<String> context = Mono.zip(routeReader.readRoute("da"),
                        docCache.get(DOC_ID))
                // zip 结果三件：路由、文档（from 标记保留在文本里，响应里能看到来源）
                .map(t -> "route=[" + t.getT1() + "] knowledge=[" + t.getT2() + "]");

        // ⑥ 产出：教学形态用确定性文本（不调真模型）；真实接入点=ChatClient 流式逐帧替换此处
        return context.flatMapMany(ctx -> {
            String reply = "reply-to(" + userMsg + ") with " + ctx;
            // 留底三帧：round_start / reply / round_end——02 篇的事件协议最小集
            Flux<String> frames = Flux.just(
                    "round_start",
                    reply,
                    "round_end");
            // 逐帧 append 留底：concatMap 保序（02 篇纪律 1）——写成功才推给调用方（"写成功才推"）
            return Flux.fromIterable(frames)
                    .concatMap(frame -> eventStream
                            .append(sessionId, Map.of("frame", frame))
                            .thenReturn(frame));
        });
    }

    /** 被限流的轮次：同样留底（一行帧）——回放账本完整 */
    private Flux<String> reject(String sessionId, String reason) {
        // 与正常轮次共用 append：被拒的轮次在回放里也要有痕迹——"发生过但被拒"也是历史（§2 需求 6 的延伸）
        return eventStream.append(sessionId, Map.of("frame", "rejected:" + reason))
                .thenReturn("rejected: " + reason);
    }

    /** 会话档案（11 篇实体，可选环节）：注册实体化档案——超时终结走 10 篇，档案查询走仓储 */
    public Mono<UserSessionEntity> ensureProfile(String sessionId, String route) {
        // 存在即返回、不存在即创建（首次对话建档）——findById 判空后 save 是仓储形态的 upsert
        // @Version 在这里起作用：两个并发首建档，后 save 的一方拿到乐观锁冲突而不是覆盖
        return sessionRepository.findById(sessionId)
                .switchIfEmpty(Mono.fromSupplier(() -> {
                    UserSessionEntity e = new UserSessionEntity();
                    e.setSessionId(sessionId);
                    e.setRoute(route);
                    return e;
                }))
                .flatMap(sessionRepository::save);
    }

    // 简单日志门面：test20 口径手写 Logger（不用 Lombok，保持依赖透明）
    private static final org.slf4j.Logger log =
            org.slf4j.LoggerFactory.getLogger(AgentBackendService.class);
}
```

```java
// test20/src/main/java/demo/test20/controller/ConversationController.java
package demo.test20.controller;

import demo.test20.service.AgentBackendService;
import demo.test20.store.ChatEventStream;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/** 对话入口 + 回放出口：handleTurn 走七步编排，replay 走 02 篇的断线回放——一进一出闭环。
 *  端点刻意只有两个：写入与回放——限流/锁/缓存全部藏在 backend 里，调用方对内部机制零感知。 */
@RestController
@RequestMapping("/test20/chat")
public class ConversationController {

    private final AgentBackendService backend;
    private final ChatEventStream eventStream;

    // 两个依赖两种方向：backend 管"写入的一轮"，eventStream 管"回放的历史"——读写在端点层分开
    // （回放绕过 backend 直连 eventStream：读历史不需要限流/锁，闸门只守写入侧）
    public ConversationController(AgentBackendService backend, ChatEventStream eventStream) {
        this.backend = backend;
        this.eventStream = eventStream;
    }

    /** 一轮对话：返回逐帧事件（round_start/reply/round_end）；被限流/被互斥时返回单帧原因 */
    @PostMapping("/{sessionId}")
    public Flux<String> turn(@PathVariable String sessionId,
                             @RequestParam(defaultValue = "anon") String visitor,
                             @RequestParam String msg) {
        // visitor 默认 anon：匿名访客也进 HLL 统计——"来过多少人"的口径包括未登录者
        return backend.handleTurn(sessionId, visitor, msg);
    }

    /** 回放：after 传上次最后看到的 Stream ID（02 篇口径）——断线重连的另一头就是它 */
    @GetMapping("/{sessionId}/replay")
    public Flux<String> replay(@PathVariable String sessionId,
                               @RequestParam(required = false) String after) {
        // after 不传 = 全量回放（新设备首次进入），传 = 断点补发——与 02 篇补发端点同一契约
        return eventStream.replayAfter(sessionId, after);
    }
}
```

**验证**（端到端剧本：正常一轮 → 并发互斥 → 限流翻转 → 回放闭环）：

```bash
# ① 正常一轮：三帧依次到达，reply 帧里能看到 route 与 knowledge 的来源标记（③④的现场）
curl -s -X POST "localhost:8081/test20/chat/s-777?visitor=u-1&msg=什么是ChatClient"
# 预期输出（三行，顺序固定）：
#   round_start
#   reply-to(什么是ChatClient) with route=[deepseek-chat-v3, from=redis] knowledge=[Spring AI 2.0 的 ChatClient……, from=cache]
#   round_end

# ② 并发互斥：同一会话立刻再发一轮——上一轮的锁大概率还在（处理毫秒级，手速难抢；
#    演示互斥可临时在 doTurn 里加 Mono.delay(seconds(2)) 拉长临界区）
curl -s -X POST "localhost:8081/test20/chat/s-777?visitor=u-1&msg=second"
# 预期输出（临界区内）：held: another turn in progress

# ③ 限流翻转：连打超过 5 轮（10s 窗口）——第 6 轮起 rejected: rate-limited
for i in $(seq 1 7); do curl -s -X POST "localhost:8081/test20/chat/s-888?visitor=u-2&msg=m$i"; echo; done
# 预期输出：三帧一轮 × 5 → rejected: rate-limited × 2

# ④ 回放闭环：s-888 的全部帧都在流里（含被拒轮次的 rejected 帧）——断线的另一头随时补
curl -s "localhost:8081/test20/chat/s-888/replay"
# 预期输出：15 帧（5 轮 × 3 帧）+ 2 条 rejected 帧，按发生顺序排列

# ⑤ redis-cli 对账：访客统计已进 HLL、事件流长度 = 帧数
docker exec redis-lab redis-cli PFCOUNT test20:hll:visitors:20260923
# 预期输出：≥2（u-1、u-2 两个独立访客）
docker exec redis-lab redis-cli XLEN test20:stream:chat:s-888
# 预期输出：17（15 帧 + 2 条 rejected——与 ④ 的回放行数一致）
```

失败排查：① 的 reply 帧里 `from=fallback` → Redis 在此之前不可达过（08 篇降级已触发——检查 Redis 与 yaml 超时配置）；`held` 出现得过于频繁 → 临界区里加了演示 delay 忘了删；回放帧数与 XLEN 不一致 → 留底用了 fire-and-forget（append 未编进链，02 篇纪律 2）——检查 ⑥ 的 `concatMap` 编链；限流不翻转 → `s-888` 的限流 key 在此前测试中已被 TTL 重置（等 10s 窗口滚过再试）。

## 5. 全链能力回归清单（十四篇一张表）

| 篇 | 能力 | 在本篇剧本的落点 | 验证回合 |
|----|------|----------------|---------|
| 00 | 模板/序列化/逃生口 | 全部组件的地基 | 隐含 |
| 01 | 五种结构 | 限流计数/ZSet/访客 HLL 的原语 | ⑤ PFCOUNT |
| 02 | Stream 留底与回放 | ⑥ 逐帧 append / 回放端点 | ④ |
| 03 | Lua/SCAN/TTL 纪律 | 06 篇锁与 09 篇脚本的底座 | 隐含 |
| 04 | 阻塞消费/组语义/选型 | 事件流的消费侧设计依据 | 设计口径 |
| 05 | Bitmap/HLL/GEO | ⑤ 访客统计 | ⑤ PFCOUNT |
| 06 | 分布式锁 | ②⑦ 互斥与释放 | ② |
| 07 | 缓存三防 | ④ 知识文档读取 | ① 的 from=cache |
| 08 | 超时/重试/降级 | ③ 路由读取 | ① 的 from 标记 |
| 09 | 限流三算法 | ① 固定窗口闸门 | ③ 翻转 |
| 10 | 过期通知+补偿 | 旁路：会话超时终结 | 10 篇自身验证 |
| 11 | 实体仓储 | `ensureProfile` 会话档案 | §7 扩展验证 |
| 12 | 批量/管道 | 首页摘要装配（12 篇场景） | 12 篇自身验证 |
| 13 | 诊断 | 上线前的健康体检 | 13 篇自身验证 |

## 6. 演进方向（从迷你后端到生产后端）

| 演进项 | 迷你形态 | 生产形态 | 对应篇 |
|--------|---------|---------|--------|
| 产出 | 确定性模拟文本 | `ChatClient.stream()` 逐帧替换 ⑥ 的第三帧——流式协议不变 | 项目篇（Spring AI 主线） |
| 事件消费 | 只留底不消费 | 04 篇消费者组把事件分发给旁路（统计/审计/推送）——同一流两个组 | 04 |
| 单实例 | 单进程演示 | 04 篇多实例扇出 + 06 篇锁跨实例生效 + 08 篇韧性兜底——架构三件套平移即得 | 04/06/08 |
| 存储 | 单 Redis | 台账与缓存分实例（13 篇 §4 口径）+ Cluster 分片 | 13 |
| 会话档案 | 实体可选环节 | 11 篇仓储 + 10 篇过期终结联动（档案 TTL 到期自动归档） | 10/11 |

## 7. 回归验证

| # | 核对项 | 判据 |
|---|--------|------|
| 1 | 七步编排的顺序与失败去向说得出口 | 闸门早退（deny/held）→ 读链（缓存/降级）→ 旁路 → 留底 → 收尾（§1 图） |
| 2 | 旁路统计为什么 fire-and-forget | 可丢分级：统计丢了不影响对话（08 篇 §5 表） |
| 3 | 被限流的轮次也留底的原因 | 回放账本完整性——"发生过但被拒"也是历史（§4 reject） |
| 4 | 端到端剧本四回合全过 | 正常三帧 / 并发 held / 限流翻转 / 回放对账 XLEN（§4 验证 ①-④） |
| 5 | 门面的边界 | 只做编排不做业务计算——环节升级门面零改动（§3 纪律） |
| 6 | 十四篇能力清单能逐篇说出落点 | §5 表 |

**收官语**：至此附录 20 完成了从"一条命令"到"一个状态后端"的完整旅程。接下来的深入方向都在**体系主线**里：真实模型接入与流式编排 → 教程 02-SpringAI核心机制；这套状态后端在企业中的完整形态 → 项目 05-企业级Agent中台；响应式底层的原理纵深 → 教程 01-WebFlux与响应式编程。
