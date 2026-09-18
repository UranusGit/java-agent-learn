package demo.demo04.service;

import demo.demo04.utils.IdUtils;
import demo.demo04.utils.RedisUtils;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;

@Service
public class ChatService {
    private final ChatClient client;
    private final RedisUtils redis;

    public ChatService(ChatClient client, RedisUtils redis) {
        this.client = client;
        this.redis = redis;
    }

    public String chat(String message, String sessionId) {
        String runId = IdUtils.createId();
        client.prompt()
                .user(message)
                .stream()
                .content()
                .doOnNext(chunk -> redis.write(chunk, sessionId, runId))
                .doOnComplete(() -> redis.writeEnd(sessionId, runId))
                .subscribe();
        return runId;
    }

    public Flux<String> stream(String sessionId, String runId) {
        return redis.subscribe(sessionId, runId);
    }
}
