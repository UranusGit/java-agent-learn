package demo.demo04.controller;

import demo.demo04.content.dto.ChatReq;
import demo.demo04.content.dto.Result;
import demo.demo04.content.dto.StreamEvent;
import demo.demo04.service.ChatService;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Flux;

@RestController
@RequestMapping("/demo04/chat")
public class ChatController {
    private final ChatService service;

    public ChatController(ChatService service) {
        this.service = service;
    }

    @PostMapping
    public Result<String> chat(@RequestBody ChatReq req) {
        String sessionId = req.sessionId();
        String content = req.content();
        return Result.success(service.chat(sessionId, content));
    }

    @GetMapping("/stream")
    public Flux<ServerSentEvent<StreamEvent>> stream(@RequestParam("sessionId") String sessionId,
                                                     @RequestParam("runId") String runId,
                                                     @RequestParam(value = "afterId", required = false) String afterId) {
        return service.stream(sessionId, runId,afterId)
                .map(event -> ServerSentEvent.<StreamEvent>builder()
                        .id(event.id())
                        .data(event).build());
    }

    @GetMapping("/stop")
    public Result<String> stop(String sessionId, String runId) {
        service.stop(sessionId, runId);
        return Result.success(runId);
    }
}
