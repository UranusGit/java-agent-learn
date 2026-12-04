package test.test15.chat.controller;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;
import test.test15.chat.service.ChatService;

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

    @GetMapping
    public Flux<String> chat(String message) {
        return service.chat(message);
    }
}
