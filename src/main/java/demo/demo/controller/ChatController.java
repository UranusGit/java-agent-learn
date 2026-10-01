package demo.demo.controller;

import demo.demo.content.Result;
import demo.demo.content.req.ChatReq;
import demo.demo.content.resp.CreateChatResp;
import demo.demo.content.resp.SessionDetailResp;
import demo.demo.service.ChatService;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Flux;

@RestController
@RequestMapping("/demo")
public class ChatController {
    public final ChatService service;

    public ChatController(ChatService service) {
        this.service = service;
    }

    @PostMapping("/chat")
    public Result<CreateChatResp> chat(@RequestBody ChatReq req) {
        return Result.success(service.chat(req.sessionId(), req.message()));
    }

    @GetMapping("/chat/session/{sessionId}")
    public Result<SessionDetailResp> session(@PathVariable("sessionId") String sessionId) {
        return Result.success(service.session(sessionId));
    }

    @GetMapping("/stream")
    public Flux<ServerSentEvent<Result<String>>> stream(String sessionId, String runId, @RequestHeader(value = "Last-Event-ID", required = false) String afterId) {
        return service.stream(sessionId, runId, afterId)
                .map(chunk -> ServerSentEvent.<Result<String>>builder()
                        .event(chunk.type())
                        .data(Result.success(chunk.content()))
                        .build());
    }
}
