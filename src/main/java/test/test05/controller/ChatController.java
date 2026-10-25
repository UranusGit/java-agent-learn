package test.test05.controller;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;
import test.test05.service.ChatService;

@RestController
@RequestMapping("/test05/chat")
public class ChatController {
    private final ChatService service;

    public ChatController(ChatService service) {
        this.service = service;
    }

    @GetMapping
    public Flux<String> chat(String message) {
        return service.chat(message);
    }

    @GetMapping("/embedding")
    public void embedding() {
        service.embeddingDocument();
    }
}
