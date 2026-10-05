package demo.demo05.platform.common.utils;

import demo.demo05.platform.common.content.content.KeyContent;
import org.springframework.data.redis.connection.stream.ReadOffset;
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

    /**
     * 开始写入信息
     */
    public void write(String key, String data) {
        redis.opsForStream()
                .add(key, Map.of("chunk", data))
                .subscribe();
    }

    /**
     * 写入结束标志
     */
    public void writeEnd(String key) {
        redis.opsForStream()
                .add(key, Map.of("chunk", KeyContent.getEnd()))
                .subscribe();
    }

    /**
     * 开始监听redis中的消息
     */
    public Flux<String> subscribe(String key, String afterId) {
        return redis.opsForStream()
                .read(StreamOffset.create(key, afterId == null ? ReadOffset.from("0") : ReadOffset.from(afterId)))
                .map(chunk -> (String) chunk.getValue().get("chunk"))
                .takeUntil(chunk -> KeyContent.getEnd().equals(chunk))
                .filter(chunk -> !KeyContent.getEnd().equals(chunk));
    }

    /**
     * 给其中一个值设置超时时间
     */
    public void expire(String key, int expiry) {
        redis.expire(key, Duration.ofMinutes(expiry)).subscribe();
    }
}
