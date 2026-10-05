package demo.demo05.platform.common.content.event;

public record AssistantAgentEvent(String id, String type, Object data) implements AgentEvent {
}
