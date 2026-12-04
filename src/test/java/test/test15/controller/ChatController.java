package test.test15.controller;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;
import test.test15.services.ChatService;

/**
 * 问答服务
 */
@RestController
@RequestMapping("/test15/chat")
public class ChatController {
    private final ChatService service;

    public ChatController(ChatService service) {
        this.service = service;
    }

    @GetMapping("/chat")
    public Flux<String> chat(String message) {
        return service.chat(message);
    }
}
