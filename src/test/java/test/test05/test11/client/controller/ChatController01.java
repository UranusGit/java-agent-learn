package test.test05.test11.client.controller;

import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.spec.McpSchema;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.model.tool.DefaultToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

@RestController
@RequestMapping("/test01")
public class ChatController01 {
    private final ChatClient chat;
    private final ToolCallbackProvider provider;
    private final List<McpSyncClient> clients;

    public ChatController01(ChatClient.Builder builder, ToolCallbackProvider provider, List<McpSyncClient> clients) {
        this.chat = builder
                .build();
        this.provider = provider;
        this.clients = clients;
    }

    @GetMapping("/chat")
    public Flux<String> chat(String message) {
        return Mono.fromCallable(provider::getToolCallbacks)
                .subscribeOn(Schedulers.boundedElastic())
                .flatMapMany(callbacks -> chat.prompt()
                        .user(message)
                        .options(DefaultToolCallingChatOptions.builder().
                                toolCallbacks(callbacks))
                        .stream()
                        .content());
    }

    @GetMapping("/chat01")
    public Flux<String> chatPrompt(String message) {
        return Mono.fromCallable(() -> clients.getFirst().getPrompt(
                                McpSchema.GetPromptRequest.builder("tone-prompt")
                                        .arguments(Map.of("role", "通用", "tone", "小猫"))
                                        .build()
                        ).messages().stream()
                        .filter(p -> p.content() instanceof McpSchema.TextContent)
                        .map(p -> ((McpSchema.TextContent) p.content()).text())
                        .collect(Collectors.joining("\n")))
                .subscribeOn(Schedulers.boundedElastic())
                .doOnNext(System.out::println)
                .flatMapMany(prompt -> chat.prompt()
                        .system(prompt)
                        .user(message)
                        .stream().content());
    }

    @GetMapping("/chat02")
    public Flux<String> chatResource(String message) {
        return Mono.fromCallable(() -> clients.getFirst().
                        readResource(McpSchema.ReadResourceRequest.builder("test-001").build())
                        .contents().stream()
                        .filter(content -> content instanceof McpSchema.TextResourceContents)
                        .map(content -> ((McpSchema.TextResourceContents) content).text())
                        .collect(Collectors.joining("\n")))
                .subscribeOn(Schedulers.boundedElastic())
                .flatMapMany(content -> chat.prompt()
                        .system("结合 %s 回答下面的问题。".formatted(content))
                        .user(message)
                        .stream()
                        .content());
    }

    @GetMapping("/complations")
    public Mono<List<String>> complete(String prefix) {
        return Mono.fromCallable(() -> clients.getFirst().completeCompletion(
                                McpSchema.CompleteRequest.builder(
                                        new McpSchema.PromptReference("tone-prompt"),
                                        new McpSchema.CompleteRequest.CompleteArgument("prefix", prefix)
                                ).build()
                        ).completion()
                        .values())
                .subscribeOn(Schedulers.boundedElastic());
    }
}
