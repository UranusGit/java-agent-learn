package test.test06.client.service;

import io.modelcontextprotocol.client.McpAsyncClient;
import io.modelcontextprotocol.spec.McpSchema;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Schedulers;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

@Service
public class ChatService {
    public final ChatClient chat;
    private final List<McpAsyncClient> clients;

    public ChatService(List<McpAsyncClient> clients, ChatClient chat) {
        this.clients = clients;
        this.chat = chat;
    }

    public Flux<String> chat(String message) {
        return Flux.defer(() -> chat.prompt()
                        .user(message)
                        .stream().content())
                .subscribeOn(Schedulers.boundedElastic());
    }

    public Flux<String> resource(String message) {
        McpAsyncClient client = clients.getFirst();

        return client.readResource(new McpSchema.ReadResourceRequest("time://now"))
                .flatMapMany(res -> Flux.fromIterable(res.contents()))
                .filter(content -> content instanceof McpSchema.TextResourceContents)
                .map(content -> ((McpSchema.TextResourceContents) content).text())
                .collect(Collectors.joining("\n"))
                .subscribeOn(Schedulers.boundedElastic())
                .flatMapMany(res -> chat.prompt()
                        .system("给我结合资源回答以下问题。<resource>" + res + "</resource>")
                        .user(message)
                        .stream().content());
    }

    public Flux<String> role(String role, String message) {
        McpAsyncClient client = clients.getFirst();

        return client.getPrompt(new McpSchema.GetPromptRequest("role_tone", Map.of("role", role)))
                .flatMapMany(res -> Flux.fromIterable(res.messages()))
                .map(McpSchema.PromptMessage::content)
                .map(Object::toString)
                .collect(Collectors.joining("\n"))
                .subscribeOn(Schedulers.boundedElastic())
                .flatMapMany(systemPrompt -> chat.prompt()
                        .system(systemPrompt)
                        .user(message)
                        .stream().content());
    }
}
