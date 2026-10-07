package demo.demo05.platform.service;

import demo.demo05.platform.common.config.ChatConfig;
import demo.demo05.platform.common.content.content.KeyContent;
import demo.demo05.platform.common.content.content.TimeContent;
import demo.demo05.platform.common.content.event.AgentEvent;
import demo.demo05.platform.common.content.event.AssistantAgentEvent;
import demo.demo05.platform.common.utils.IdUtils;
import demo.demo05.platform.common.utils.RedisUtils;
import demo.demo05.platform.common.utils.TokenCacheUtils;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;

@Service
public class ChatService {
    private final ChatConfig config;
    private final RedisUtils redis;
    private final TimeContent timeContent;
    private final TokenCacheUtils tokenCache;

    public ChatService(ChatConfig config, RedisUtils redis, TimeContent timeContent, WebClient.Builder webClient, TokenCacheUtils tokenCache) {
        this.config = config;
        this.redis = redis;
        this.timeContent = timeContent;
        this.tokenCache = tokenCache;
    }

    public Mono<String> chat(String robotId, String sessionId, String message) {
        String runId = IdUtils.createId();
        String key = KeyContent.getChunkKey(robotId, sessionId, runId);

        // 监听数据，直接往redis中记录
//        config.prompt()
//                .system(getSystem(robotId))
//                .user(message)
//                .stream()
//                .content()
//                .doOnNext(chunk -> redis.write(key, TypeContent.assistant.name(), chunk))
//                .doFinally(data -> {
//                    redis.writeEnd(key);
//                    redis.expire(key, 10); // 设置十分钟后过期，防止前端重连导致找不到结果
//                })
//                .timeout(Duration.ofMinutes(timeContent.getChatTimeout()))
//                .subscribe();


        return Mono.just(runId);
    }


    /**
     * 直接消费结果
     */
    public Flux<AgentEvent> stream(String robotId, String sessionId, String runId, String afterId) {
        String key = KeyContent.getChunkKey(robotId, sessionId, runId);
        return redis.subscribe(key, afterId)
                .timeout(Duration.ofMinutes(timeContent.getChatTimeout()))
                .map(event -> new AssistantAgentEvent(event.id(), event.type(), event.data()));
    }

    private String getSystem(String robotId) {
        return switch (robotId) {
            case "test" -> "你好，请使用喵喵喵的语气回答用户的问题";
            default -> "你是一个通用助手";
        };
    }

    public Flux<String> chat01(String robotId, String sessionId, String message) {
        // 监听数据，直接往redis中记录
        String tokenKey = KeyContent.getTokenKey(robotId, sessionId);
        ChatClient client = config.chatClient(tokenKey);
        return tokenCache.ensureToken(tokenKey)
                .thenMany(client.prompt()
                        .system(getSystem(robotId))
                        .user(message)
                        .options(OpenAiChatOptions.builder()
                                .model("deepseek"))
                        .stream()
                        .content()
                        .doOnNext(System.out::println)
                        .timeout(Duration.ofMinutes(timeContent.getChatTimeout())));
    }
}
