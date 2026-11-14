package test.test03.test07.controller;

import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.Map;

/**
 * 双消费组独立游标——gateway 组与 audit 组各自消费全量，互不拖累
 */
@RestController
@RequestMapping("/test01")
public class TestController01 {
    private static final String STREAM = "test39:dual:events";
    private final ReactiveStringRedisTemplate redis;

    public TestController01(ReactiveStringRedisTemplate redis) {
        this.redis = redis;
        // 建两个消费组（从流头开始读）；组已存在时 Redis 报 BUSYGROUP——demo 吞掉它保证重启不炸
        redis.opsForStream().createGroup(STREAM, ReadOffset.from("0"), "gateway")
                .onErrorResume(e -> Mono.empty()).subscribe();
        redis.opsForStream().createGroup(STREAM, ReadOffset.from("0"), "audit")
                .onErrorResume(e -> Mono.empty()).subscribe();
    }

    /**
     * 事件产生端：AI 回答的一帧事件（真实场景 = LLM token/业务事件）
     */
    @GetMapping("/emit")
    public Mono<String> emit(@RequestParam String msg) {
        return redis.opsForStream()
                .add(STREAM, Map.of("data", msg))
                .map(id -> "emitted:" + id.getValue());
    }

    /**
     * 消费端：任一消费组各拉各的（lastConsumed = 本组游标），读完即确认
     */
    @GetMapping("/drain/{group}")
    public Flux<String> drain(@PathVariable String group) {
        return redis.opsForStream()
                .read(Consumer.from(group, "worker-1"),
                        StreamReadOptions.empty().count(10),
                        StreamOffset.create(STREAM, ReadOffset.lastConsumed()))
                .concatMap(rec -> redis.opsForStream().acknowledge(STREAM, group, rec.getId())
                        .map(ok -> "[" + group + "]" + rec.getValue().get("data")));
    }
}
