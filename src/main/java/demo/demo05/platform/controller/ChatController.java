package demo.demo05.platform.controller;

import demo.demo05.platform.event.AgentEvent;
import demo.demo05.platform.service.ChatService;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;

import java.util.List;

@RestController
@RequestMapping("/demo05/chat")
public class ChatController {
    private final ChatService chat;

    public ChatController(ChatService chat) {
        this.chat = chat;
    }

    @PostMapping(produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<AgentEvent>> chat(@RequestBody ChatRequest req) {
        return chat.chat(req.businessLine(), req.sessionId(), req.userId(), req.message(), req.enabledTools());
    }

    public record ChatRequest(String businessLine, String sessionId, String userId, String message,
                              List<String> enabledTools) {

    }
}
