package demo.demo04.advisor;

import demo.demo04.content.RoleContent;
import demo.demo04.service.HistoryService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClientMessageAggregator;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisor;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisorChain;
import org.springframework.core.Ordered;
import reactor.core.publisher.Flux;

@Slf4j
public class HistoryAdvisor implements StreamAdvisor {
    private final HistoryService history;

    public HistoryAdvisor(HistoryService history) {
        this.history = history;
    }

    @Override
    public Flux<ChatClientResponse> adviseStream(ChatClientRequest request, StreamAdvisorChain chain) {
        String sessionId = (String) request.context().get("sessionId");

        Flux<ChatClientResponse> inner = chain.nextStream(request);
        return new ChatClientMessageAggregator().aggregateChatClientResponse(inner, resp -> {
            String result = resp.chatResponse().getResult().getOutput().getText();
            if (!resp.chatResponse().hasToolCalls()) {
                log.info("开始存入数据库，模型的响应结果   {}", result);
                history.addHistory(sessionId, result, RoleContent.assistant.name());
            }
        });
    }

    @Override
    public String getName() {
        return "HistoryAdvisor";
    }

    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE;
    }
}
