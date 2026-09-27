package demo.demo04.utils;

import demo.demo04.content.KeyContent;
import demo.demo04.content.RoleContent;
import demo.demo04.dto.AgentEvent;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.springframework.data.redis.connection.ReactiveRedisConnectionFactory;
import org.springframework.data.redis.connection.ReactiveSubscription;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.stream.StreamReceiver;
import org.springframework.stereotype.Component;
import org.springframework.util.ObjectUtils;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.util.retry.Retry;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@Component
public class RedisUtils {
    private final ReactiveStringRedisTemplate redis;
    private final ReactiveRedisConnectionFactory factory;
    private final Map<String, Disposable> runners = new ConcurrentHashMap<>();

    public RedisUtils(ReactiveStringRedisTemplate redis, ReactiveRedisConnectionFactory factory) {
        this.redis = redis;
        this.factory = factory;
    }

    @PostConstruct
    public void listenStop() {
        // 开始监听停止信号
        redis.listenToChannel(KeyContent.STOP_SEMAPHORE)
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

    /**
     * 添加到本地队列中
     */
    public void addRunner(String sessionId, String runId, Disposable disposable) {
        runners.put(getRunnerKey(sessionId, runId), disposable);
    }

    /**
     * 发送停止信号
     */
    public void stopRunner(String sessionId, String runId) {
        redis.convertAndSend(KeyContent.STOP_SEMAPHORE, getRunnerKey(sessionId, runId)).subscribe();
    }

    public void removeRunner(String key) {
        Disposable disposable = runners.remove(key);
        if (ObjectUtils.isEmpty(disposable) || disposable.isDisposed()) {
            return;
        }
        disposable.dispose();
    }

    public void removeRunner(String sessionId, String runId) {
        Disposable disposable = runners.remove(getRunnerKey(sessionId, runId));
        if (ObjectUtils.isEmpty(disposable) || disposable.isDisposed()) {
            return;
        }
        disposable.dispose();
    }

    private String getRunnerKey(String sessionId, String runId) {
        return String.format(KeyContent.RUNNER_KEY, sessionId, runId);
    }

    private String getChunkKey(String sessionId, String runId) {
        return String.format(KeyContent.CHUNK_KEY, sessionId, runId);
    }
}
