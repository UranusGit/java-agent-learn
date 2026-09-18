package learn.learn05.controller;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/learn05")
public class ChatController {
    private final ChatClient client;

    public ChatController(ChatClient client) {
        this.client = client;
    }

    @GetMapping("/chat")
    public String chat(String message) {
        return client.prompt()
                .user(message)
                .call().content();
    }
}
