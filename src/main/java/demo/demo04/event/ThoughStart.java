package demo.demo04.event;

public record ThoughStart(long id, long ts, String thoughId) implements AgentEvent {
}
