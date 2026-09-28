package demo.demo04.content.dto;

import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;

public record UserAgentEvent(String content) implements AgentEvent {
    public Message toMessage() {
        return UserMessage.builder()
                .text(content)
                .build();
    }
}
