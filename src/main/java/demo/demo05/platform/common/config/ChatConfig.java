package demo.demo05.platform.common.config;

import com.openai.credential.BearerTokenCredential;
import demo.demo05.platform.common.utils.TokenCacheUtils;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;

@Configuration
public class ChatConfig {
    private final TokenCacheUtils tokenCache;

    public ChatConfig(TokenCacheUtils tokenCache) {
        this.tokenCache = tokenCache;
    }

    @Bean
    public ChatClient chatClient() {
        OpenAiChatOptions options = OpenAiChatOptions.builder()
                .baseUrl("http://127.0.0.1:8081/demo05/gateway")
                .credential(BearerTokenCredential.create(() -> {
                    return tokenCache.getToken("test");
                }))
                .timeout(Duration.ofMinutes(10))
                .build();
        OpenAiChatModel model = OpenAiChatModel.builder()
                .options(options)
                .build();
        return ChatClient.builder(model)
                .build();
    }


}
