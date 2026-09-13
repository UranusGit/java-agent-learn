package demo.demo04.event;

public record ErrorEvent(long id, long ts, String code, String message, boolean recoverable) implements AgentEvent {

}
