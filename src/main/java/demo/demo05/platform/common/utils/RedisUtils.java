package demo.demo05.platform.common.utils;

import demo.demo05.platform.common.content.content.KeyContent;
import demo.demo05.platform.common.content.content.TypeContent;
import demo.demo05.platform.common.content.event.AgentEvent;
import demo.demo05.platform.common.content.event.AssistantAgentEvent;
import demo.demo05.platform.common.content.event.NotifyAgentEvent;
import demo.demo05.platform.common.content.event.UserAgentEvent;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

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
    public void write(String key, String type, String data) {
        redis.opsForStream()
                .add(key, Map.of("type", type, "data", data))
                .subscribe();
    }

    /**
     * 写入结束标志
     */
    public void writeEnd(String key) {
        redis.opsForStream()
                .add(key, Map.of("type", TypeContent.notify.name(), "data", KeyContent.getEnd()))
                .subscribe();
    }

    public void write(String key, String value, int expireTime) {
        redis.opsForValue().set(key, value, Duration.ofMinutes(expireTime))
                .subscribe();
    }

    /**
     * 开始监听redis中的消息
     */
    public Flux<AgentEvent> subscribe(String key, String afterId) {
        return redis.opsForStream()
                .read(StreamOffset.create(key, afterId == null ? ReadOffset.from("0") : ReadOffset.from(afterId)))
                .map(chunk -> getAgentEvent(chunk.getId().getValue(), (String) chunk.getValue().get("type"), (String) chunk.getValue().get("data")))
                .takeUntil(chunk -> KeyContent.getEnd().equals(chunk.data()))
                .filter(chunk -> !KeyContent.getEnd().equals(chunk.data()));
    }

    public Mono<String> get(String key) {
        return redis.opsForValue().get(key);
    }

    public AgentEvent getAgentEvent(String id, String type, String data) {
        return switch (TypeContent.valueOf(type)) {
            case user -> new UserAgentEvent(id, TypeContent.user.name(), data);
            case assistant -> new AssistantAgentEvent(id, TypeContent.assistant.name(), data);
            default -> new NotifyAgentEvent(id, type, data);
        };
    }

    /**
     * 给其中一个值设置超时时间
     */
    public void expire(String key, int expiry) {
        redis.expire(key, Duration.ofMinutes(expiry)).subscribe();
    }
}
