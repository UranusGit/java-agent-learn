package test.test15.platform.controller;

import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

import java.time.Duration;

/**
 * 状态后端探针
 */
@RestController
@RequestMapping("/test15/status")
@Slf4j
public class StatusController {
    private final ReactiveStringRedisTemplate redis;

    public StatusController(ReactiveStringRedisTemplate redis) {
        this.redis = redis;
    }

    @GetMapping("/ping")
    public Mono<String> ping() {
        return redis.opsForValue()
                .set("test15:platform:ping", "PONG", Duration.ofSeconds(60))
                .then(redis.opsForValue().get("test15:platform:ping"))
                .flatMap(v -> redis.getExpire("test15:platform:ping")
                        .map(ttl -> v + "(TTL= " + ttl.getSeconds() + " s)"))
                .doOnNext(log::info);
    }
}
