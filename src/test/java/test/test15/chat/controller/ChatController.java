package test.test15.chat.controller;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;
import test.test15.chat.common.client.PlatformClient;
import test.test15.chat.service.ChatService;

/**
 * 问答服务
 */
@RestController
@RequestMapping("/test15/chat")
public class ChatController {
    private final ChatService service;
    private final PlatformClient platform;

    public ChatController(ChatService service, PlatformClient platform) {
        this.service = service;
        this.platform = platform;
    }

    @GetMapping
    public Flux<String> chat(@RequestParam String tenantId, @RequestParam String message) {
        return platform.acquire(tenantId)
                .flatMapMany(d -> d.allowed() ?
                        service.chat(message) :
                        Flux.just("当前租户请求过于频繁，请稍后重试！"));
    }
}
