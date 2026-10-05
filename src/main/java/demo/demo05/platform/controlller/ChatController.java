package demo.demo05.platform.controlller;

import demo.demo05.platform.common.content.event.AgentEvent;
import demo.demo05.platform.common.content.req.ChatReq;
import demo.demo05.platform.service.ChatService;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;

@RestController
@RequestMapping("/demo05/platform")
public class ChatController {
    private final ChatService service;

    public ChatController(ChatService service) {
        this.service = service;
    }

    @PostMapping("/chat")
    public Flux<ServerSentEvent<AgentEvent>> chat(@RequestBody ChatReq req) {
        return service.chat(req.robotId(), req.sessionId(), req.message())
                .map(event -> ServerSentEvent.<AgentEvent>builder()
                        .id(event.id())
                        .event(event.type())
                        .data(event)
                        .build());
    }
}
