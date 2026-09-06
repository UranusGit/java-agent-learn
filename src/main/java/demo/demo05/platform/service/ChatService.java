package demo.demo05.platform.service;

import demo.demo05.platform.event.AgentEvent;
import demo.demo05.platform.memory.SessionMemory;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.MessageChatMemoryAdvisor;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;

import java.util.List;

@Service
@Slf4j
public class ChatService {
    private final ChatClient client;
    private final SessionMemory sessionMemory;
    private final ChatMemory chatMemory;
    private final ToolRegistryService toolRegistry;

    public ChatService(ChatClient client, SessionMemory sessionMemory, ChatMemory chatMemory, ToolRegistryService toolRegistry) {
        this.client = client;
        this.sessionMemory = sessionMemory;
        this.chatMemory = chatMemory;
        this.toolRegistry = toolRegistry;
    }

    public Flux<ServerSentEvent<AgentEvent>> chat(String businessLine, String sessionId, String userId, String message, List<String> enabledTools) {
        log.info("给我方法执行 {}",toolRegistry.resolve(businessLine, enabledTools));

        return client
                .prompt()
                .system(resolveSystemPrompt(businessLine))
                .advisors(a -> a
                        // 记忆 Advisor 必须显示挂载。2.0.0 的自动配置只装配 ChatMemory Bean
                        // 不会自动把 MessageChatMemoryAdvisor 挂到 ChatClient （javap 实证）
                        .advisors(MessageChatMemoryAdvisor.builder(chatMemory).build())
                        .param(ChatMemory.CONVERSATION_ID, sessionMemory.conversationId(businessLine, sessionId)))
                .tools(toolRegistry.resolve(businessLine, enabledTools))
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
            case "cs" -> "你是客服助手，处理咨询与工单。";
            case "km" -> "你是知识管理助手，基于内部文档回答。";
            default -> "你是通用助手";
        };
    }
}
