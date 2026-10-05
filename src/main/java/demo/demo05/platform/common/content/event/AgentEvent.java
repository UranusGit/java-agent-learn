package demo.demo05.platform.common.content.event;

import org.springframework.ai.chat.messages.Message;

public interface AgentEvent {
    String id();

    String type();

    String data();

    Message getMessage();
}
