package demo.demo04.config.advisor;

import demo.demo04.content.RoleContent;
import demo.demo04.content.dto.AssistantAgentEvent;
import demo.demo04.content.dto.ErrorAgentEvent;
import demo.demo04.content.dto.StopAgentEvent;
import demo.demo04.content.utils.JsonUtils;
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

        // 每次请求调用一次本方法：buffer 是方法局部变量，随请求新建，
        // 单例 bean 也不会串请求
        StringBuilder buffer = new StringBuilder();

        Flux<ChatClientResponse> inner = chain.nextStream(request)
                .doOnNext(resp -> {
                    String chunk = resp.chatResponse().getResult().getOutput().getText();
                    if (chunk != null) {
                        buffer.append(chunk);
                    }
                })
                .doOnCancel(() -> {
                    if (!buffer.isEmpty()) {
                        history.addHistory(sessionId, JsonUtils.json(new StopAgentEvent(buffer.toString())), RoleContent.stop.name());
                    }
                })
                .doOnError(error -> {
                    if (!buffer.isEmpty()) {
                        history.addHistory(sessionId, JsonUtils.json(new ErrorAgentEvent(buffer.toString())), RoleContent.error.name());
                    }
                });

        return new ChatClientMessageAggregator().aggregateChatClientResponse(inner, resp -> {
            String result = resp.chatResponse().getResult().getOutput().getText();
            if (!resp.chatResponse().hasToolCalls()) {
                log.info("开始存入数据库，模型的响应结果   {}", result);
                history.addHistory(sessionId, JsonUtils.json(new AssistantAgentEvent(result)), RoleContent.assistant.name());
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
