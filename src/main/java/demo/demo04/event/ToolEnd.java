package demo.demo04.event;

public record ToolEnd(long id, long ts, String toolCallId, String status, String resultPreview, long durationMs) implements AgentEvent {
}
