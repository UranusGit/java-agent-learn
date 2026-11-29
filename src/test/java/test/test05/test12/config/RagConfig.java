package test.test05.test12.config;

import org.springframework.ai.rag.advisor.RetrievalAugmentationAdvisor;
import org.springframework.ai.rag.retrieval.search.VectorStoreDocumentRetriever;
import org.springframework.ai.vectorstore.SimpleVectorStore;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class RagConfig {
    @Bean
    public RetrievalAugmentationAdvisor retrievalAugmentationAdvisor(SimpleVectorStore store) {
        return RetrievalAugmentationAdvisor.builder()
                .documentRetriever(VectorStoreDocumentRetriever.builder()
                        .vectorStore(store)
                        // 经验档：宽松，同时让不相关查询落空触发空上下文
                        .similarityThreshold(0.45)
                        .topK(4)
                        .build())
                .build();
    }
}
