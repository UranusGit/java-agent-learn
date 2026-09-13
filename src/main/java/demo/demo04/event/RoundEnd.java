package demo.demo04.event;

public record RoundEnd(long id, long ts, String roundId, TokenUsage usage, String finishReason) implements AgentEvent {

}
