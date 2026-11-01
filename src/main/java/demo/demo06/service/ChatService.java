package demo.demo06.service;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;

@Service
public class ChatService {
    private final ChatClient client;

    public ChatService(ChatClient client) {
        this.client = client;
    }

    public Flux<String> chat(String message, String sessionId, String runId) {
        return client.prompt()
                .user(message)
                .stream()
                .content();
    }
}
