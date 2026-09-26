package demo.demo04.utils;

import demo.demo04.content.KeyContent;
import demo.demo04.content.RoleContent;
import demo.demo04.dto.AgentEvent;
import org.springframework.data.redis.connection.ReactiveRedisConnectionFactory;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.stream.StreamReceiver;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.util.Map;

@Component
public class RedisUtils {
    private final ReactiveStringRedisTemplate redis;
    private final ReactiveRedisConnectionFactory factory;

    public RedisUtils(ReactiveStringRedisTemplate redis, ReactiveRedisConnectionFactory factory) {
        this.redis = redis;
        this.factory = factory;
    }

    public void write(String chunk, String role, String sessionId, String runId) {
        String key = getChunkKey(sessionId, runId);
        redis.opsForStream()
                .add(key, Map.of("role", role, "chunk", chunk))
                .subscribe();
    }

    public void writeEnd(String sessionId, String runId) {
        String key = getChunkKey(sessionId, runId);
        redis.opsForStream()
                .add(key, Map.of("role", RoleContent.assistant.name(), "chunk", KeyContent.END_KEY))
                .subscribe();
        // redis中删除stream
        redis.expire(key, Duration.ofMinutes(10)).subscribe();
    }

    public Flux<AgentEvent> subscribe(String sessionId, String runId) {
        String key = getChunkKey(sessionId, runId);
        return StreamReceiver.create(factory)
                .receive(StreamOffset.fromStart(key))
                .map(chunk -> AgentEvent.builder()
                        .type(chunk.getValue().get("role"))
                        .content(chunk.getValue().get("chunk"))
                        .build())
                .takeUntil(event -> KeyContent.END_KEY.equals(event.content()))
                .filter(event -> !KeyContent.END_KEY.equals(event.content()))
                .doOnComplete(() -> redis.delete(key).subscribe())
                .timeout(Duration.ofSeconds(30), Flux.error(new Exception("30s 内没有接口响应")));
    }

    private String getChunkKey(String sessionId, String runId) {
        return String.format(KeyContent.CHUNK_KEY, sessionId, runId);
    }
}
