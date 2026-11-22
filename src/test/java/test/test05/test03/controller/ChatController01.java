package test.test05.test03.controller;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import test.test05.test03.advisors.SemanticCacheAdvisor;

@RestController
@RequestMapping("/test01")
public class ChatController01 {
    private final ChatClient chat;

    public ChatController01(ChatClient.Builder builder) {
        this.chat = builder.build();
    }

    @GetMapping("/chat")
    public String chat(String message) {
        return chat.prompt()
                .user(message)
                .advisors(new SemanticCacheAdvisor())
                .call()
                .content();
    }
}
