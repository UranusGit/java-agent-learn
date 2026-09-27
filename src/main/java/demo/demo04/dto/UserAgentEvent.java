package demo.demo04.dto;

import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;

public record UserAgentEvent(String content) implements AgentEvent {
    public Message toMessage() {
        return UserMessage.builder()
                .text(content)
                .build();
    }
}
