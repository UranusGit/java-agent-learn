package demo.demo06.service;

import demo.demo06.common.content.KeyContent;
import demo.demo06.common.resp.ChatResp;
import demo.demo06.common.utils.IdUtils;
import demo.demo06.common.utils.RedisUtils;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

@Service
public class ChatService {
    private final ChatClient client;
    private final RedisUtils redisUtils;

    public ChatService(ChatClient client, RedisUtils redisUtils) {
        this.client = client;
        this.redisUtils = redisUtils;
    }

    public Mono<ChatResp> chat(String message, String sessionId) {
        // 如果sessionId为空就创建，有就使用
        if (!StringUtils.hasLength(sessionId)) {
            sessionId = IdUtils.getId();
        }

        String runId = IdUtils.getId();
        String key = KeyContent.getSessionRun(sessionId, runId);
        client.prompt()
                .user(message)
                .stream()
                .content()
                .doOnNext(chunk -> redisUtils.write(key, chunk))
                .doOnComplete(() -> redisUtils.writeEnd(key))
                .subscribe();

        return Mono.just(new ChatResp(sessionId, runId));
    }

    public Flux<String> stream(String sessionId, String runId) {
        String key = KeyContent.getSessionRun(sessionId, runId);
        return redisUtils.subscribe(key);
    }
}
