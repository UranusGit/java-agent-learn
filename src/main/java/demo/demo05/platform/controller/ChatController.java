package demo.demo05.platform.controller;

import demo.demo05.platform.common.content.event.AgentEvent;
import demo.demo05.platform.common.content.req.ChatReq;
import demo.demo05.platform.service.ChatService;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

@RestController
@RequestMapping("/demo05/platform")
public class ChatController {
    private final ChatService service;

    public ChatController(ChatService service) {
        this.service = service;
    }

    @PostMapping("/chat")
    public Mono<String> chat(@RequestBody ChatReq req) {
        return service.chat(req.robotId(), req.sessionId(), req.message());
    }

    @PostMapping("/chat01")
    public Flux<String> chat01(@RequestBody ChatReq req) {
        return service.chat01(req.robotId(), req.sessionId(), req.message());
    }

    /**
     * 开始进行监听
     */
    @GetMapping("/stream")
    public Flux<ServerSentEvent<AgentEvent>> stream(@RequestParam("robotId") String robotId,
                                                    @RequestParam("sessionId") String sessionId,
                                                    @RequestParam("runId") String runId,
                                                    @RequestParam("afterId") String afterId) {
        return service.stream(robotId, sessionId, runId, afterId)
                .map(event -> ServerSentEvent.<AgentEvent>builder()
                        .id(event.id())
                        .event(event.type())
                        .data(event)
                        .build());
    }
}
