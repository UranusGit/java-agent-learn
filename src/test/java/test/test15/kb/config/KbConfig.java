package test.test15.kb.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.vectorstore.SimpleVectorStore;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

@Configuration
@Slf4j
public class KbConfig {
    /**
     * 六篇平台级语料:id 固定(跨重启确定,不用随机 UUID),文件名即 id
     */
    private static final List<String> DOCS = List.of(
            "kb-sla", "kb-refund", "kb-billing", "kb-session", "kb-im", "kb-faq");

    @Bean
    public SimpleVectorStore vectorStore(EmbeddingModel model) {
        return SimpleVectorStore.builder(model).build();
    }


    @Bean
    public ApplicationRunner kbImporter(SimpleVectorStore store, ReactiveStringRedisTemplate redis) {
        return args -> {
            for (String id : DOCS) {
                String text = Files.readString(Path.of("学习文档/rag-test-13/" + id + ".txt"));
                Document document = new Document(id, text, Map.of("source", id));
                redis.opsForValue().set("test15:kb:doc:" + id, text).subscribe();
                store.add(List.of(document));
                log.info("【KB导入】{}已入库（留底 {} 字符）", id, text.length());
            }
        };
    }
}
