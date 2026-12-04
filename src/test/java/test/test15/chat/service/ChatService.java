package test.test15.chat.service;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;

@Service
public class ChatService {
    public final ChatClient chat;

    public ChatService(ChatClient chat) {
        this.chat = chat;
    }

    public Flux<String> chat(String message) {
        return chat.prompt()
                .user(message)
                .stream()
                .content();
    }
}
