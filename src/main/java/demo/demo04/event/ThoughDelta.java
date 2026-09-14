package demo.demo04.event;

public record ThoughDelta(long id, long ts, String thoughId, String content) implements AgentEvent {
}
