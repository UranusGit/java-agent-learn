package test.test15.services;

import lombok.Setter;
import org.springframework.ai.chat.client.ChatClient;
import reactor.core.publisher.Flux;

@Setter
public class ChatService {
    public final ChatClient chat;

    public ChatService(ChatClient.Builder builder) {
        this.chat = builder.build();
    }

    public Flux<String> chat(String message) {
        return chat.prompt()
                .user(message)
                .stream()
                .content();
    }
}
