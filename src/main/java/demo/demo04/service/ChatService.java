package demo.demo04.service;

import demo.demo04.content.KeyContent;
import demo.demo04.content.RoleContent;
import demo.demo04.content.SessionStatus;
import demo.demo04.utils.IdUtils;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.data.redis.connection.ReactiveRedisConnectionFactory;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.stream.StreamReceiver;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.util.Map;

@Service
public class ChatService {

    private final SessionService session;
    private final HistoryService history;
    private final ChatClient chat;
    private final ReactiveStringRedisTemplate redis;
    private final ReactiveRedisConnectionFactory factory;

    public ChatService(SessionService session, HistoryService history, ChatClient chat, ReactiveStringRedisTemplate redis, ReactiveRedisConnectionFactory factory) {
        this.session = session;
        this.history = history;
        this.chat = chat;
        this.redis = redis;
        this.factory = factory;
    }

    /**
     * 使用冷流获取最终的信息
     */
    public String chat(String sessionId, String content) {
        String runId = IdUtils.createId();
        String chunkKey = getChunkKey(sessionId, runId);
        // 数据库中增加历史记录
        history.addHistory(sessionId, content, RoleContent.user.name());
        // 修改会话状态
        session.updateStatus(sessionId, SessionStatus.running.name(), runId);

        chat.prompt()
                .advisors(spec -> spec.param("sessionId", sessionId))
                .user(content)
                .stream()
                .content()
                .doOnNext(chunk -> {
                    redis.opsForStream().add(chunkKey, Map.of("chunk", chunk)).subscribe();
                })
                .doOnComplete(() -> {
                    // 写入结束标记
                    redis.opsForStream().add(chunkKey, Map.of("chunk", KeyContent.END_KEY)).subscribe();
                    // redis中删除stream
//                    redis.expire(chunkKey, Duration.ofMinutes(10)).subscribe();
                    redis.delete(chunkKey).subscribe();
                    // 修改会话状态
                    session.updateStatus(sessionId, SessionStatus.compile.name(), "");
                })
                .doOnError(error -> {
                    // 修改会话状态
                    session.updateStatus(sessionId, SessionStatus.error.name(), "");
                })
                .subscribe();

        return runId;
    }

    /**
     * 流式获取正在输出的结果
     */
    public Flux<String> stream(String sessionId, String runId) {
        String chunkKey = getChunkKey(sessionId, runId);
        System.out.println(sessionId);

        Flux<String> chunks = StreamReceiver.create(factory)
                .receive(StreamOffset.fromStart(chunkKey))
                .map(chunk -> {
                    System.out.println(chunk);
                    return chunk.getValue().get("chunk");
                })
                .takeUntil(KeyContent.END_KEY::equals)
                .filter(chunk -> !KeyContent.END_KEY.equals(chunk))
                .timeout(Duration.ofSeconds(30),Flux.error(new Exception("30s 内没有接口响应")));

        return chunks;
    }

    private String getChunkKey(String sessionId, String runId) {
        return String.format(KeyContent.CHUNK_KEY, sessionId, runId);
    }
}
