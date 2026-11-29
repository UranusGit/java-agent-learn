package test.test05.test12.controller;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.rag.advisor.RetrievalAugmentationAdvisor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;

@RestController
@RequestMapping("/test01")
public class ChatController01 {
    public final ChatClient chat;
    private final RetrievalAugmentationAdvisor ragAdvisor;

    public ChatController01(ChatClient.Builder builder, RetrievalAugmentationAdvisor ragAdvisor) {
        this.chat = builder.build();
        this.ragAdvisor = ragAdvisor;
    }

    @GetMapping("/chat")
    public Flux<String> chat(String message) {
        return chat.prompt()
                .user(message)
                .advisors(ragAdvisor)
                .stream().content();
    }
}
