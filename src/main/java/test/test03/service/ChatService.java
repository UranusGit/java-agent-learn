package test.test03.service;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Schedulers;

@Service
public class ChatService {
    private final ChatClient client;

    public ChatService(ChatClient client) {
        this.client = client;
    }

    public Flux<String> chat(String message) {
        return client.prompt()
                .user(message)
                .stream()
                .content()
                .subscribeOn(Schedulers.boundedElastic());
    }
}
