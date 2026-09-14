package demo.demo04.event;

public record ThoughEnd(long id, long ts, String thoughId) implements AgentEvent {
}
