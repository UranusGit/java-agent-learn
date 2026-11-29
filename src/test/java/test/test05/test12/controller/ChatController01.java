package test.test05.test12.controller;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.document.Document;
import org.springframework.ai.rag.advisor.RetrievalAugmentationAdvisor;
import org.springframework.ai.rag.retrieval.search.VectorStoreDocumentRetriever;
import org.springframework.ai.vectorstore.filter.Filter;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.List;

@RestController
@RequestMapping("/test01")
public class ChatController01 {
    public final ChatClient chat;
    private final RetrievalAugmentationAdvisor ragAdvisor;
    private final RetrievalAugmentationAdvisor ragAdvisorByPass;

    public ChatController01(ChatClient.Builder builder, RetrievalAugmentationAdvisor ragAdvisor, RetrievalAugmentationAdvisor ragAdvisorByPass) {
        this.chat = builder.build();
        this.ragAdvisor = ragAdvisor;
        this.ragAdvisorByPass = ragAdvisorByPass;
    }

    @GetMapping("/chat01")
    public Flux<String> chat(String message, String tenantId) {
        // tenant 是每块文档 metadata 里的字段名，检索式先按照它筛选再按照相似度取 topK -- 入库没打这个键会被静默插空，不是报错
        Filter.Expression tenantFilter = new FilterExpressionBuilder().eq("tenant", tenantId).build();
        return chat.prompt()
                .user(message)
                .advisors(spec -> spec.advisors(ragAdvisor)
                        .param(VectorStoreDocumentRetriever.FILTER_EXPRESSION, tenantFilter))
                .stream()
                .chatResponse()
                .flatMap(response -> {
                    // 最后一个chunk之前 getFinishReason 都是 null，只有最后一个才走else逻辑
                    if (response.getResult() == null
                            || response.getResult().getMetadata() == null
                            || response.getResult().getMetadata().getFinishReason() == null
                    ) {
                        return response.getResult() == null ? Mono.empty() : Mono.just(response.getResult().getOutput().getText());
                    }

                    // 处理完成之后的逻辑，再最后面拼接引用来源

                    List<Document> hits = response.getMetadata()
                            .get(RetrievalAugmentationAdvisor.DOCUMENT_CONTEXT);

                    List<String> sources = hits == null ? List.of()
                            : hits.stream()
                            .map(d -> String.valueOf(d.getMetadata().getOrDefault("source", d.getId())))
                            .distinct()
                            .toList();

                    String text = response.getResult().getOutput() == null ? null
                            : response.getResult().getOutput().getText();

                    Mono<String> textFrame = (text == null || text.isEmpty()) ? Mono.empty() : Mono.just(text);
                    int hitCount = hits == null ? 0 : hits.size();
                    return textFrame.concatWith(Flux.just(
                            String.format("【引用来源】命中 %s 块，去重来源 %s", hitCount, sources)
                    ));
                });
    }

    @GetMapping("/chat02")
    public Flux<String> chatByPass(String message) {
        return chat.prompt()
                .advisors(ragAdvisorByPass)
                .user(message)
                .stream()
                .content();
    }
}
