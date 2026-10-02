package demo.demo05.platform.service;

import demo.demo05.platform.common.content.AgentEvent;
import demo.demo05.platform.common.content.TokenDelta;
import demo.demo05.platform.common.utils.MemoryUtils;
import learn.learn05.tools.TimeTools;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.MessageChatMemoryAdvisor;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;

@Service
public class ChatService {
    private final ChatClient client;
    private final ChatMemory memory;

    public ChatService(ChatClient client, ChatMemory memory) {
        this.client = client;
        this.memory = memory;
    }

    public Flux<ServerSentEvent<AgentEvent>> chat(String assistantLine, String message, String sessionId) {
        String system = resolveServicePrompt(assistantLine);
        return client.prompt()
                .advisors(advisor -> advisor.advisors(MessageChatMemoryAdvisor.builder(memory).build())
                        .param(ChatMemory.CONVERSATION_ID, MemoryUtils.getSessionKey(assistantLine, sessionId)))
                .tools(new TimeTools())
                .system(system)
                .user(message)
                .stream()
                .content()
                .<AgentEvent>map(TokenDelta::new)
                .map(event -> ServerSentEvent.<AgentEvent>builder().data(event).build());
    }

    private String resolveServicePrompt(String assistantLine) {
        return switch (assistantLine) {
            case "travel" -> "你是一个旅游助手，根据用户提供的信息，给用户提供解答。";
            default -> "你是一个通用助手。";
        };
    }
}
