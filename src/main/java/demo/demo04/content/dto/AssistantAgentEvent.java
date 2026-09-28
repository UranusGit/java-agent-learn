package demo.demo04.content.dto;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;

public record AssistantAgentEvent(String content) implements AgentEvent {
    public Message toMessage() {
        return AssistantMessage.builder()
                .content(content)
                .build();
    }
}
