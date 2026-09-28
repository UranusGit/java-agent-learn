package demo.demo04.content.dto;

import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;

import java.util.List;

public record ToolAgentEvent(List<ToolResponseMessage.ToolResponse> responses) implements AgentEvent {
    public Message toMessage() {
        return ToolResponseMessage.builder()
                .responses(responses)
                .build();
    }
}
