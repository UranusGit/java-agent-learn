package demo.demo05.platform.service;

import demo.demo05.platform.common.content.content.TypeContent;
import demo.demo05.platform.common.content.event.AgentEvent;
import demo.demo05.platform.common.content.event.AssistantAgentEvent;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;

import java.util.UUID;

@Service
public class ChatService {
    private final ChatClient client;

    public ChatService(ChatClient client) {
        this.client = client;
    }

    public Flux<AgentEvent> chat(String robotId, String sessionId, String message) {
        return client.prompt()
                .system(getSystem(robotId))
                .user(message)
                .stream()
                .content()
                .map(chunk -> {
                    System.out.println(chunk);
                    AssistantAgentEvent event = new AssistantAgentEvent(UUID.randomUUID().toString(), TypeContent.assistant.name(), chunk);
                    System.out.println("event = " + event);
                    return event;
                });
    }

    private String getSystem(String robotId) {
        return switch (robotId) {
            case "test" -> "你好，请使用喵喵喵的语气回答用户的问题";
            default -> "你是一个通用助手";
        };
    }
}
