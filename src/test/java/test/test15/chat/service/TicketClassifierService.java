package test.test15.chat.service;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import test.test15.chat.common.dto.TicketClassification;

@Service
public class TicketClassifierService {
    private final ChatClient chat;

    public TicketClassifierService(ChatClient chat) {
        this.chat = chat;
    }

    public Mono<TicketClassification> classify(String userText) {
        return Mono.fromCallable(() -> chat.prompt()
                        .system("你是客服平台的工单分类器，从用户文本呢中提取分类，优先级与摘要。")
                        .user(userText)
                        .call()
                        .entity(TicketClassification.class))
                .subscribeOn(Schedulers.boundedElastic());
    }
}
