package demo.demo04.event;

// 轮次开始时间，议论对话的第一个时间，护栏起点
public record RoundStart(long id, long ts, String roundId) implements AgentEvent {
}
