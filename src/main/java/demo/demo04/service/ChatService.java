package demo.demo04.service;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Service;

@Service
public class ChatService {
    private final ChatClient client;

    public ChatService(ChatClient client) {
        this.client = client;
    }

    public String chat(String message) {
        return client.prompt()
                .user(message)
                .call()
                .content();
    }
}
