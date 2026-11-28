package test.test05.test10.client.controller;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.model.tool.DefaultToolCallingChatOptions;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import test.test05.test10.client.content.ToolInfo;
import test.test05.test10.client.content.ToolRegisterReq;
import test.test05.test10.client.registries.DynamicMcpRegistry;

import java.util.List;

@RestController
@RequestMapping("/test02")
public class ChatController02 {
    private final ChatClient chat;
    private final DynamicMcpRegistry registry;

    public ChatController02(ChatClient.Builder builder, DynamicMcpRegistry registry) {
        this.chat = builder.build();
        this.registry = registry;
    }

    @PostMapping("/register")
    public Mono<String> register(@RequestBody ToolRegisterReq req) {
        return Mono.fromCallable(() -> registry.register(req.name(), req.url()))
                .subscribeOn(Schedulers.boundedElastic());
    }

    @GetMapping("/tools")
    public Mono<List<ToolInfo>> tools() {
        return Mono.fromCallable(registry::tools)
                .subscribeOn(Schedulers.boundedElastic());
    }

    @GetMapping("/chat")
    public Flux<String> chat(String message, String tool) {
        return Mono.fromCallable(() -> {
                    System.out.println("tool = " + tool);
                    return registry.getTool(tool);
                }).subscribeOn(Schedulers.boundedElastic())
                .flatMapMany(callbacks -> chat.prompt()
                        .user(message)
                        .options(callbacks.length == 0 ?
                                DefaultToolCallingChatOptions.builder() :
                                DefaultToolCallingChatOptions.builder().toolCallbacks(callbacks))
                        .stream().content())
                .subscribeOn(Schedulers.boundedElastic());
    }
}
