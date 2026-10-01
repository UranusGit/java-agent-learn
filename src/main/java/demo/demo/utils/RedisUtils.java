package demo.demo.utils;

import demo.demo.content.KeyContent;
import demo.demo.content.TypeContent;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Map;

@Component
public class RedisUtils {
    private final ReactiveStringRedisTemplate redis;

    public RedisUtils(ReactiveStringRedisTemplate redis) {
        this.redis = redis;
    }

    public void write(String sessionId, String runId, String chunk, String type) {
        String key = KeyContent.getChunkKey(sessionId, runId);
        write(key, chunk, type);
    }

    public void writeEnd(String sessionId, String runId) {
        String key = KeyContent.getChunkKey(sessionId, runId);
        write(key, KeyContent.END_KEY, TypeContent.notify.name());
    }

    public void expire(String sessionId, String runId) {
        String key = KeyContent.getChunkKey(sessionId, runId);
        expire(key, 10);
    }

    public void expire(String sessionId, String runId, int time) {
        String key = KeyContent.getChunkKey(sessionId, runId);
        expire(key, time);
    }

    private void write(String key, String chunk, String type) {
        redis.opsForStream()
                .add(key, Map.of("chunk", chunk, "type", type))
                .subscribe();
    }

    private void expire(String key, int time) {
        redis.expire(key, Duration.ofMinutes(time)).subscribe();
    }


}
