package demo.demo05.platform.common.content.event;

public record UserAgentEvent(String id, String type, Object data) implements AgentEvent {
}
