package test.test06.client.controller;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;
import test.test06.client.service.ChatService;

@RestController
@RequestMapping("/test06/chat")
public class ChatController {
    public final ChatService service;

    public ChatController(ChatService service) {
        this.service = service;
    }

    @GetMapping
    public Flux<String> chat(String message) {
        return service.chat(message);
    }

    @GetMapping("/resource")
    public Flux<String> resource(String message) {
        return service.resource(message);
    }

    @GetMapping("/role")
    public Flux<String> role(String role, String message) {
        return service.role(role, message);
    }
}
