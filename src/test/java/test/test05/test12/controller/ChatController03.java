package test.test05.test12.controller;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.rag.advisor.RetrievalAugmentationAdvisor;
import org.springframework.ai.rag.retrieval.search.VectorStoreDocumentRetriever;
import org.springframework.ai.vectorstore.SimpleVectorStore;
import org.springframework.ai.vectorstore.filter.Filter;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;
import test.test05.test12.config.RagConfig;

@RestController
@RequestMapping("/test03")
public class ChatController03 {
    private final ChatClient chat;
    private final RagConfig ragConfig;
    private final ChatClient.Builder chatBuilder;
    private final SimpleVectorStore store;


    public ChatController03(ChatClient.Builder builder, RagConfig ragConfig, SimpleVectorStore store) {
        this.chat = builder.build();
        this.ragConfig = ragConfig;
        this.chatBuilder = builder;
        this.store = store;
    }

    @GetMapping("/chat")
    public Flux<String> chat(String message, String tenantId,
                             @RequestParam(defaultValue = "4") int topK, @RequestParam(defaultValue = "0.45") double threshold) {
        Filter.Expression expression = new FilterExpressionBuilder().eq("tenant", tenantId).build();
        RetrievalAugmentationAdvisor advisor = ragConfig.buildRagAdvisor(chatBuilder, store, threshold, topK);
        return chat.prompt()
                .user(message)
                .advisors(spec -> spec.advisors(advisor)
                        .param(VectorStoreDocumentRetriever.FILTER_EXPRESSION, expression))
                .stream()
                .content();
    }
}
