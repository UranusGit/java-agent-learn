package demo.demo06.common.utils;

import demo.demo06.common.content.KeyContent;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.util.Map;

@Component
public class RedisUtils {
    private final ReactiveStringRedisTemplate redis;

    public RedisUtils(ReactiveStringRedisTemplate redis) {
        this.redis = redis;
    }

    public void write(String key, String value) {
        redis.opsForStream()
                .add(key, Map.of("chunk", value))
                .subscribe();
    }

    public void writeEnd(String key) {
        write(key, KeyContent.END);
    }

    public Flux<String> subscribe(String key) {
        return redis.opsForStream()
                .read(StreamOffset.fromStart(key))
                .map(record -> (String) record.getValue().get("chunk"))
                .takeUntil(KeyContent.END::equals)
                .timeout(Duration.ofMinutes(10));
    }
}
