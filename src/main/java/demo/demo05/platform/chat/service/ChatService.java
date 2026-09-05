package demo.demo05.platform.chat.service;

import demo.demo05.platform.chat.event.AgentEvent;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;

@Service
public class ChatService {
    private final ChatClient client;

    public ChatService(ChatClient client) {
        this.client = client;
    }

    public Flux<ServerSentEvent<AgentEvent>> chat(String businessLine, String sessionId, String userId, String message) {
        return client
                .prompt()
                .system(resolveSystemPrompt(businessLine))
                .user(message)
                .stream()
                .content()
                .<AgentEvent>map(AgentEvent.TokenDelta::new)
                .concatWithValues(new AgentEvent.Done())
                .map(ev -> ServerSentEvent.builder(ev).build());
    }

    private String resolveSystemPrompt(String businessLine) {
        return switch (businessLine) {
            case "da" -> "你是数据分析助手，只执行只读 SQL 查询并解释结果。";
            default -> "你是通用助手";
        };
    }
}
