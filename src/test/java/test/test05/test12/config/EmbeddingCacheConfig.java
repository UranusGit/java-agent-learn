package test.test05.test12.config;

import org.springframework.ai.openai.OpenAiEmbeddingModel;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

@Configuration
public class EmbeddingCacheConfig {
    @Bean
    @Primary
    public CachingEmbeddingModel cachingEmbeddingModel(OpenAiEmbeddingModel model) {
        return new CachingEmbeddingModel(model);
    }
}
