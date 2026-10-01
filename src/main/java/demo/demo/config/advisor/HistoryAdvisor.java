package demo.demo.config.advisor;

import demo.demo.content.TypeContent;
import demo.demo.service.HistoryService;
import org.springframework.ai.chat.client.ChatClientMessageAggregator;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisor;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisorChain;
import org.springframework.core.Ordered;
import org.springframework.util.StringUtils;
import reactor.core.publisher.Flux;

public class HistoryAdvisor implements StreamAdvisor {
    private final HistoryService history;

    public HistoryAdvisor(HistoryService history) {
        this.history = history;
    }

    @Override
    public Flux<ChatClientResponse> adviseStream(ChatClientRequest request, StreamAdvisorChain chain) {
        String sessionId = request.context().get("sessionId").toString();
        String runId = request.context().get("runId").toString();

        StringBuilder buffer = new StringBuilder();

        Flux<ChatClientResponse> inner = chain.nextStream(request)
                .doOnNext(chunk -> {
                    String text = chunk.chatResponse().getResult().getOutput().getText();
                    buffer.append(text);
                })
                .doOnError(error -> {
                    if (StringUtils.hasText(buffer)) {
                        history.addHistory(runId, sessionId, buffer.toString(), TypeContent.error.name());
                    }
                });

        return new ChatClientMessageAggregator().aggregateChatClientResponse(inner, resp -> {
            if (!resp.chatResponse().hasToolCalls()) {
                String content = resp.chatResponse().getResult().getOutput().getText();
                history.addHistory(runId, sessionId, content, TypeContent.assistant.name());
            }
        });
    }

    @Override
    public String getName() {
        return "HistoryAdvisor";
    }

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE + 1500;
    }
}
