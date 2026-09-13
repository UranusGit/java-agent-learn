package demo.demo04.event;

public record Token(long id, long ts, String content) implements AgentEvent {

}
