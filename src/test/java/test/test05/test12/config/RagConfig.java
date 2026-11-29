package test.test05.test12.config;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.prompt.PromptTemplate;
import org.springframework.ai.rag.advisor.RetrievalAugmentationAdvisor;
import org.springframework.ai.rag.generation.augmentation.ContextualQueryAugmenter;
import org.springframework.ai.rag.generation.augmentation.QueryAugmenter;
import org.springframework.ai.rag.preretrieval.query.expansion.MultiQueryExpander;
import org.springframework.ai.rag.preretrieval.query.transformation.CompressionQueryTransformer;
import org.springframework.ai.rag.preretrieval.query.transformation.RewriteQueryTransformer;
import org.springframework.ai.rag.retrieval.search.VectorStoreDocumentRetriever;
import org.springframework.ai.vectorstore.SimpleVectorStore;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.List;
import java.util.stream.Collectors;

@Configuration
public class RagConfig {

    private QueryAugmenter createQueryAugmenter() {
        return ContextualQueryAugmenter.builder()
                .promptTemplate(new PromptTemplate("""
                        下面是参考上下文。
                        ---------------------
                        {context}
                        ---------------------
                        请仅依据上面的上下文回答问题,不要使用你自己的知识。
                        回答中用方括号标注你引用的来源,如 [globex-travel.txt]。
                        
                        遵守以下规则:
                        
                        1. 如果上下文中没有答案,直接回答"知识库中没有相关信息"。
                        2. 不要说"根据上下文…"或"根据提供的信息…"这类套话。
                        
                        问题: {query}
                        
                        回答:
                        """))
                .documentFormatter(documents -> documents.stream()
                        .map(doc -> String.format("【来源：%s 】\n %s",
                                doc.getMetadata().getOrDefault("source", "unknow"),
                                doc.getText()))
                        .collect(Collectors.joining("\n\n")))
                .build();
    }

    @Bean
    public RetrievalAugmentationAdvisor ragAdvisor(ChatClient.Builder builder, SimpleVectorStore store) {
        return RetrievalAugmentationAdvisor.builder()
                // 变换链 -- 压缩在前，改写在最后
                .queryTransformers(List.of(
                        CompressionQueryTransformer.builder().chatClientBuilder(builder).build(),
                        RewriteQueryTransformer.builder().chatClientBuilder(builder)
                                .targetSearchSystem("vector store").build()
                ))
                // 改写后查询 + 3 个视角辩题并行检索，扩大召回面
                .queryExpander(MultiQueryExpander.builder()
                        .chatClientBuilder(builder)
                        .numberOfQueries(3)
                        .includeOriginal(true)
                        .build())
                .documentRetriever(VectorStoreDocumentRetriever.builder()
                        .vectorStore(store)
                        // 经验档：宽松，同时让不相关查询落空触发空上下文
                        .similarityThreshold(0.45)
                        .topK(4)
                        .build())
                .documentPostProcessors(new TopNDocumentPostProcessor(6)) // 查询 x topK 4 最多 16 篇，截到 6 篇再拼接
                .queryAugmenter(createQueryAugmenter())
                .order(100)
                .build();
    }

    @Bean
    public RetrievalAugmentationAdvisor ragAdvisorByPass(SimpleVectorStore store) {
        return RetrievalAugmentationAdvisor.builder()
                .documentRetriever(VectorStoreDocumentRetriever.builder()
                        .vectorStore(store)
                        .similarityThreshold(0.45)
                        .topK(4)
                        .build())
                .queryAugmenter(ContextualQueryAugmenter.builder().allowEmptyContext(true).build()) // 放行档，原查询直通，模型凭借自身知识回答
                .build();
    }

    public RetrievalAugmentationAdvisor buildRagAdvisor(ChatClient.Builder builder, SimpleVectorStore store,
                                                        double threshold, int topK) {
        return RetrievalAugmentationAdvisor.builder()
                // 变换链 -- 压缩在前，改写在最后
                .queryTransformers(List.of(
                        CompressionQueryTransformer.builder().chatClientBuilder(builder).build(),
                        RewriteQueryTransformer.builder().chatClientBuilder(builder)
                                .targetSearchSystem("vector store").build()
                ))
                // 改写后查询 + 3 个视角辩题并行检索，扩大召回面
                .queryExpander(MultiQueryExpander.builder()
                        .chatClientBuilder(builder)
                        .numberOfQueries(3)
                        .includeOriginal(true)
                        .build())
                .documentRetriever(VectorStoreDocumentRetriever.builder()
                        .vectorStore(store)
                        // 经验档：宽松，同时让不相关查询落空触发空上下文
                        .similarityThreshold(threshold)
                        .topK(topK)
                        .build())
                .documentPostProcessors(new TopNDocumentPostProcessor(6)) // 查询 x topK 4 最多 16 篇，截到 6 篇再拼接
                .queryAugmenter(createQueryAugmenter())
                .order(100)
                .build();
    }
}
