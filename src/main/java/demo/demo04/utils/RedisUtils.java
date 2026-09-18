package demo.demo04.utils;

import demo.demo04.content.KeyContent;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.ReactiveSubscription;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;

import java.util.Map;

@Component
public class RedisUtils {
    private final ReactiveStringRedisTemplate redis;

    public RedisUtils(ReactiveStringRedisTemplate redis) {
        this.redis = redis;
    }

    public void write(String chunk, String sessionId, String runId) {
        // 进入到redis stream中
        redis.opsForStream()
                .add(String.format(KeyContent.CHUNK_KEY, sessionId, runId), Map.of("chunk", chunk))
                .subscribe();
        // 推送到redis中
        redis.convertAndSend(String.format(KeyContent.CHANNEL_KEY, sessionId, runId), chunk).subscribe();
    }

    public void writeEnd(String sessionId, String runId) {
        redis.opsForStream()
                .add(String.format(KeyContent.CHUNK_KEY, sessionId, runId), Map.of("chunk", KeyContent.END_KEY))
                .subscribe();
    }

    public Flux<String> subscribe(String sessionId, String runId) {
        // 获取stream中已经存入的chunk
        Flux<String> startChunks = redis.opsForStream()
                .range(String.format(KeyContent.CHUNK_KEY, sessionId, runId), Range.unbounded())
                .map(chunk -> (String) chunk.getValue().get("chunk"));

        // 开始同步监听
        Flux<String> afterChunks = redis.listenToChannel(String.format(KeyContent.CHANNEL_KEY, sessionId, runId))
                .map(ReactiveSubscription.Message::getMessage);
        return startChunks.concatWith(afterChunks)
                .takeUntil(KeyContent.END_KEY::equals)
                .filter(chunk -> !KeyContent.END_KEY.equals(chunk));
    }
}
