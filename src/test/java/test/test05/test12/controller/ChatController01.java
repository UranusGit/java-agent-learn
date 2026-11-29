package test.test05.test12.controller;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.rag.advisor.RetrievalAugmentationAdvisor;
import org.springframework.ai.rag.retrieval.search.VectorStoreDocumentRetriever;
import org.springframework.ai.vectorstore.filter.Filter;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;

@RestController
@RequestMapping("/test01")
public class ChatController01 {
    public final ChatClient chat;
    private final RetrievalAugmentationAdvisor ragAdvisor;

    public ChatController01(ChatClient.Builder builder, RetrievalAugmentationAdvisor ragAdvisor) {
        this.chat = builder.build();
        this.ragAdvisor = ragAdvisor;
    }

    @GetMapping("/chat")
    public Flux<String> chat(String message, String tenantId) {
        // tenant 是每块文档 metadata 里的字段名，检索式先按照它筛选再按照相似度取 topK -- 入库没打这个键会被静默插空，不是报错
        Filter.Expression tenantFilter = new FilterExpressionBuilder().eq("tenant", tenantId).build();
        return chat.prompt()
                .user(message)
                .advisors(spec -> spec.advisors(ragAdvisor)
                        .param(VectorStoreDocumentRetriever.FILTER_EXPRESSION, tenantFilter))
                .stream().content();
    }
}
