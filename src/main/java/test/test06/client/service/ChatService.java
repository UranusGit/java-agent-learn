package test.test06.client.service;

import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.spec.McpSchema;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

@Service
public class ChatService {
    public final ChatClient chat;
    private final List<McpSyncClient> clients;

    public ChatService(List<McpSyncClient> clients, ChatClient chat) {
        this.clients = clients;
        this.chat = chat;
    }

    public Flux<String> chat(String message) {
        return chat.prompt()
                .user(message)
                .stream().content()
                .subscribeOn(Schedulers.boundedElastic());
    }

    public Flux<String> resource(String message) {
        McpSyncClient client = clients.getFirst();

        return Mono.fromCallable(() -> client.readResource(new McpSchema.ReadResourceRequest("time://now"))
                        .contents().
                        stream().filter(content -> content instanceof McpSchema.TextResourceContents)
                        .map(content -> ((McpSchema.TextResourceContents) content).text())
                        .collect(Collectors.joining("\n")))
                .subscribeOn(Schedulers.boundedElastic())
                .flatMapMany(res -> chat.prompt()
                        .system("给我结合资源回答以下问题。<resource>" + res + "</resource>")
                        .user(message)
                        .stream().content());
    }

    public Flux<String> role(String role, String message) {
        McpSyncClient client = clients.getFirst();

        return Mono.fromCallable(() -> client.getPrompt(new McpSchema.GetPromptRequest("role_tone", Map.of("role", role)))
                        .messages().stream().map(McpSchema.PromptMessage::content)
                        .map(Object::toString)
                        .collect(Collectors.joining("\n")))
                .subscribeOn(Schedulers.boundedElastic())
                .flatMapMany(systemPrompt -> chat.prompt()
                        .system(systemPrompt)
                        .user(message)
                        .stream().content());
    }
}
