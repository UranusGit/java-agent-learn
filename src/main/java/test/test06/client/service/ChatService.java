package test.test06.client.service;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Schedulers;

@Service
public class ChatService {
    public final ChatClient chat;

    public ChatService(ChatClient chat) {
        this.chat = chat;
    }

    public Flux<String> chat(String message) {
        return Flux.defer(() -> chat.prompt()
                        .user(message)
                        .stream().content())
                .subscribeOn(Schedulers.boundedElastic());
    }
}
