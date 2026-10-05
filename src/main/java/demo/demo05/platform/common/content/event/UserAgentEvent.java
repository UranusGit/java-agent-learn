package demo.demo05.platform.common.content.event;

import org.springframework.ai.chat.messages.Message;

public record UserAgentEvent(String id, String type, String data) implements AgentEvent {
    @Override
    public Message getMessage() {
        return null;
    }
}
