package demo.demo04.content.utils;

import demo.demo04.content.KeyContent;
import demo.demo04.content.RoleContent;
import demo.demo04.content.dto.StreamEvent;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.springframework.data.redis.connection.ReactiveRedisConnectionFactory;
import org.springframework.data.redis.connection.ReactiveSubscription;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.stream.StreamReceiver;
import org.springframework.stereotype.Component;
import org.springframework.util.ObjectUtils;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.util.retry.Retry;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@Component
public class RedisUtils {
    private final ReactiveStringRedisTemplate redis;
    private final ReactiveRedisConnectionFactory factory;
    private final Map<String, Disposable> runners = new ConcurrentHashMap<>();
    private static final long DAILY_LIMIT = 1_200_000L;


    public RedisUtils(ReactiveStringRedisTemplate redis, ReactiveRedisConnectionFactory factory) {
        this.redis = redis;
        this.factory = factory;
    }

    @PostConstruct
    public void listenStop() {
        // 开始监听停止信号
        redis.listenToChannel(KeyContent.getStopSemaphore())
                .map(ReactiveSubscription.Message::getMessage)
                // 断连后指数退避无限重试重订阅（Retry.indefinitely() 也真实存在）
                .retryWhen(Retry.backoff(Long.MAX_VALUE, Duration.ofSeconds(3)))
                .subscribe(this::removeRunner);
    }

    /**
     * 优雅关机收尾：进程退出前，对本实例所有运行中的生成流做与"用户停止"等价的收尾。
     *
     * @PreDestroy 跑在容器关闭线程上（不是 EventLoop），这里 block() 合法且必要——
     * 必须确保 END 帧落盘后进程才退出；日常请求路径仍然禁止 block
     */
    @PreDestroy
    public void onShutdown() {
        runners.values().forEach(Disposable::dispose);
    }

    public void write(String chunk, String role, String sessionId, String runId) {
        String key = KeyContent.getChunkKey(sessionId, runId);
        redis.opsForStream()
                .add(key, Map.of("role", role, "chunk", chunk))
                .subscribe();
    }

    public void writeEnd(String sessionId, String runId) {
        String key = KeyContent.getChunkKey(sessionId, runId);
        redis.opsForStream()
                .add(key, Map.of("role", RoleContent.assistant.name(), "chunk", KeyContent.getEndKey()))
                .subscribe();
        // redis中删除stream
        expire(sessionId, runId);
    }

    public void expire(String sessionId, String runId) {
        expire(sessionId, runId, 10);
    }

    public void expire(String sessionId, String runId, int time) {
        String pattern = KeyContent.getChunkKey(sessionId, "*");
        String key = KeyContent.getChunkKey(sessionId, runId);
        redis.keys(pattern)
                .filter(oldKey -> !key.equals(oldKey))
                .doOnNext(redis::delete).subscribe();
        redis.expire(key, Duration.ofMinutes(time)).subscribe();
    }

    public Flux<StreamEvent> subscribe(String sessionId, String runId, String afterId) {
        String key = KeyContent.getChunkKey(sessionId, runId);

        StreamOffset<String> offset = (afterId == null || afterId.isEmpty())
                ?
                StreamOffset.fromStart(key)
                : StreamOffset.create(key, ReadOffset.from(afterId));

        return StreamReceiver.create(factory)
                .receive(offset)
                .map(chunk -> new StreamEvent(chunk.getId().getValue(), chunk.getValue().get("chunk"), chunk.getValue().get("role")))
                .takeUntil(event -> KeyContent.getEndKey().equals(event.content()))
                .filter(event -> !KeyContent.getEndKey().equals(event.content()))
                .doOnComplete(() -> redis.delete(key).subscribe())
                .timeout(Duration.ofSeconds(30), Flux.error(new Exception("30s 内没有接口响应")));
    }

    /**
     * 添加到本地队列中
     */
    public void addRunner(String sessionId, String runId, Disposable disposable) {
        sessionRunning(sessionId, runId);
        runners.put(KeyContent.getRunnerKey(sessionId, runId), disposable);
    }

    public Mono<String> sessionRunning(String sessionId, String runId) {
        redis.opsForValue().set(KeyContent.getSessionRunKey(sessionId), runId).subscribe();
        return Mono.just(runId);
    }

    /**
     * 发送停止信号
     */
    public void stopRunner(String sessionId, String runId) {
        redis.convertAndSend(KeyContent.getStopSemaphore(), KeyContent.getRunnerKey(sessionId, runId)).subscribe();
    }

    public void removeRunner(String key) {
        Disposable disposable = runners.remove(key);
        if (ObjectUtils.isEmpty(disposable) || disposable.isDisposed()) {
            return;
        }
        disposable.dispose();
    }

    public void removeRunner(String sessionId, String runId) {
        Disposable disposable = runners.remove(KeyContent.getRunnerKey(sessionId, runId));
        if (ObjectUtils.isEmpty(disposable) || disposable.isDisposed()) {
            return;
        }
        disposable.dispose();
    }

    public Mono<Boolean> checkQuota(String key) {
        return redis.opsForValue()
                .get(key)
                .map(v -> v == null ? 0L : Long.parseLong(v))
                .defaultIfEmpty(0L)
                .map(used -> used < DAILY_LIMIT);
    }

    public void increment(String key, long value) {
        redis.opsForValue().increment(key, value).subscribe();
    }

    public Mono<Map<String, Long>> getQuota(String key) {
        return redis.opsForValue().get(key)
                .map(v -> v == null ? 0L : Long.parseLong(v))
                .defaultIfEmpty(0L)
                .map(used -> Map.of("limit", DAILY_LIMIT, "used", used));
    }

    public Mono<String> getRunId(String sessionId) {
        return redis.opsForValue().get(KeyContent.getSessionRunKey(sessionId));
    }
}
