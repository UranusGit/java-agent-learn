package test.test05.service;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;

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
                .content();
    }
}
