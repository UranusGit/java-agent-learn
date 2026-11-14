package test.test03.test07.controller;

import org.springframework.data.redis.connection.RedisStreamCommands;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

import java.util.Map;

/**
 * 订单/任务平台·僵尸消息认领重投——崩溃的消息有人管
 * 僵尸消息认领——粗心工人读了不确认（消息卡 PEL），收尾工人按闲置时长认领重投
 */
@RestController
@RequestMapping("/test02")
public class TestController02 {
    private static final String STREAM = "test39:trim:events";
    private final ReactiveStringRedisTemplate redis;

    public TestController02(ReactiveStringRedisTemplate redis) {
        this.redis = redis;
    }

    /**
     * 遥测上报：每次 XADD 带 MAXLEN——写入与裁剪一条命令完成
     */
    @GetMapping("/report")
    public Mono<String> report(@RequestParam String value) {
        return redis.opsForStream()
                .add(STREAM, Map.of("data", value),
                        RedisStreamCommands.XAddOptions.maxlen(5))
                .map(id -> "已上报：" + id.getValue());
    }

    @GetMapping("/size")
    public Mono<String> size() {
        return redis.opsForStream()
                .size(STREAM)
                .map(n -> "当前流长度：" + n + "(上限" + 5 + ")");
    }
}
