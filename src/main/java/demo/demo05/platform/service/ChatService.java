package demo.demo05.platform.service;

import demo.demo05.platform.common.content.AgentEvent;
import demo.demo05.platform.common.content.TokenDelta;
import demo.demo05.platform.common.utils.MemoryUtils;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.MessageChatMemoryAdvisor;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;

import java.util.List;

@Service
public class ChatService {
    private final ChatClient client;
    private final ChatMemory memory;
    private final ToolRegistryService registry;

    public ChatService(ChatClient client, ChatMemory memory, ToolRegistryService registry) {
        this.client = client;
        this.memory = memory;
        this.registry = registry;
    }

    public Flux<ServerSentEvent<AgentEvent>> chat(String assistantLine, String message, String sessionId, List<String> enableTools) {
        return client.prompt()
                .advisors(advisor -> advisor.advisors(MessageChatMemoryAdvisor.builder(memory).build())
                        .param(ChatMemory.CONVERSATION_ID, MemoryUtils.getSessionKey(assistantLine, sessionId)))
                .tools(registry.resolveTools(assistantLine, enableTools))
                .system(registry.resolvePrompt(assistantLine))
                .user(message)
                .stream()
                .content()
                .<AgentEvent>map(TokenDelta::new)
                .map(event -> ServerSentEvent.<AgentEvent>builder().data(event).build());
    }
}
