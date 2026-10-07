package demo.demo05.platform.common.utils;

import demo.demo05.gateway.common.content.req.CreateCredentialReq;
import demo.demo05.platform.common.content.content.TimeContent;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@Component
public class TokenCacheUtils {
    private final RedisUtils redis;
    private final TimeContent timeContent;
    private final WebClient webClient;
    private final Map<String, String> map = new ConcurrentHashMap<>();

    public TokenCacheUtils(RedisUtils redis, TimeContent timeContent, WebClient.Builder builder) {
        this.redis = redis;
        this.timeContent = timeContent;
        this.webClient = builder
                .baseUrl("http://127.0.0.1:8081")
                .build();
    }

    public String getToken(String key) {
        return map.get(key);
    }

    public Mono<Void> ensureToken(String key) {
        return webClient.post()
                .uri("demo05/gateway/credential")
                .bodyValue(new CreateCredentialReq("robotId", "sessionId", 100))
                .retrieve()
                .bodyToMono(String.class)
                .flatMap(token -> Mono.fromRunnable(()->setToken(key,token)));
    }

    public void setToken(String key, String value) {
        map.put(key, value);
        redis.write(key, value, timeContent.getTokenCacheExpireTime());
    }
}
