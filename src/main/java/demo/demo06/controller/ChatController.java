package demo.demo06.controller;

import demo.demo06.common.req.ChatReq;
import demo.demo06.service.ChatService;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;

@RestController
@RequestMapping("/demo06")
public class ChatController {
    public final ChatService service;

    public ChatController(ChatService service) {
        this.service = service;
    }

    @PostMapping
    public Flux<String> chat(@RequestBody ChatReq req) {
        return service.chat(req.message(), req.sessionId(), req.runId());
    }

}
