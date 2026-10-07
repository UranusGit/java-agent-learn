package demo.demo05.platform.common.config;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.openai.credential.BearerTokenCredential;
import demo.demo05.platform.common.utils.TokenCacheUtils;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

@Component
public class ChatConfig {
    private final TokenCacheUtils tokenCache;

    // ChatClient 缓存：key = tokenKey(demo05:robotId:sessionId)，value = 该 key 专属的 ChatClient
    // 按 key 缓存的原因：credential 必须绑在 client 级（SDK 只在 OpenAIClient 构造时读它），
    // 而 credential 的 Supplier 闭包捕获了 key，所以不同 key 天然是不同 client，无法共用。
    // 缓存的价值：同一 session 的后续请求复用同一个 OkHttpClient，命中它的 ConnectionPool，
    // 省掉每次的 TCP + TLS 握手。
    private final Cache<String, ChatClient> cache = Caffeine.newBuilder()
            .expireAfterAccess(30, TimeUnit.MINUTES)   // 30 分钟没用过就淘汰，让不活跃 session 释放
            .maximumSize(200)                          // 容量上限，按 LRU 淘汰，防止 session 无限增长撑爆内存
            .build();

    public ChatConfig(TokenCacheUtils tokenCache) {
        this.tokenCache = tokenCache;
    }

    /**
     * 取 key 对应的 ChatClient，不存在则创建并缓存。
     * Cache.get(key, mappingFunction) 是原子的，等价于 ConcurrentHashMap.computeIfAbsent，
     * 并发下同一个 key 只会创建一个实例。
     */
    public ChatClient chatClient(String key) {
        return cache.get(key, this::createClient);
    }

    private ChatClient createClient(String key) {
        OpenAiChatOptions options = OpenAiChatOptions.builder()
                .baseUrl("http://127.0.0.1:8081/demo05/gateway")
                // credential 必须在 client 级：SDK 在 OpenAIClient 构造时读它做校验，
                // Supplier 每次发请求时求值 —— 所以 ensureToken 必须先完成，否则这里拿到 null 会抛 NPE
                .credential(BearerTokenCredential.create(() -> tokenCache.getToken(key)))
                .timeout(Duration.ofMinutes(10))
                .build();
        OpenAiChatModel model = OpenAiChatModel.builder()
                .options(options)
                .build();
        return ChatClient.builder(model)
                .build();
    }
}
