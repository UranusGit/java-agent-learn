package demo.demo05.platform.controller;

import demo.demo05.platform.common.content.AgentEvent;
import demo.demo05.platform.common.content.ChatRequest;
import demo.demo05.platform.service.ChatService;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;

@RestController
@RequestMapping("/demo05")
public class ChatController {
    private final ChatService chat;

    public ChatController(ChatService chat) {
        this.chat = chat;
    }

    @PostMapping("/chat")
    public Flux<ServerSentEvent<AgentEvent>> chat(@RequestBody ChatRequest request) {
        return chat.chat(request.assistantLine(), request.message(), request.sessionId(), request.enableTools());
    }
}