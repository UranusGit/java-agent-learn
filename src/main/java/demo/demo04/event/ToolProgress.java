package demo.demo04.event;

public record ToolProgress(long id, long ts, String toolCallId, String message) implements AgentEvent {
}
