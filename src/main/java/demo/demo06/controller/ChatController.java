package demo.demo06.controller;

import demo.demo06.common.req.ChatReq;
import demo.demo06.common.resp.ChatResp;
import demo.demo06.service.ChatService;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

@RestController
@RequestMapping("/demo06")
public class ChatController {
    public final ChatService service;

    public ChatController(ChatService service) {
        this.service = service;
    }

    @PostMapping
    public Mono<ChatResp> chat(@RequestBody ChatReq req) {
        return service.chat(req.message(), req.sessionId());
    }


    @GetMapping
    public Flux<String> stream(@RequestParam String sessionId, @RequestParam String runId) {
        return service.stream(sessionId, runId);
    }
}
