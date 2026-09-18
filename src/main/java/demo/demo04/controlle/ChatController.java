package demo.demo04.controlle;

import demo.demo04.service.ChatService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;

@RestController
@RequestMapping("/demo04")
public class ChatController {
    private final ChatService service;

    public ChatController(ChatService service) {
        this.service = service;
    }

    @GetMapping("/chat")
    public String chat(String message, String sessionId) {
        return service.chat(message, sessionId);
    }

    @GetMapping("/stream")
    public Flux<String> stream(String sessionId, String runId) {
        return service.stream(sessionId, runId);
    }
}
