package demo.demo04.content.dto;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;

import java.util.List;

public record ToolCallAgentEvent(List<AssistantMessage.ToolCall> calls) implements AgentEvent {
    public Message toMessage() {
        return AssistantMessage.builder()
                .toolCalls(calls)
                .build();
    }
}
