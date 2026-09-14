package demo.demo04.event;

import java.util.Map;

public record ToolStart(long id, long ts, String toolCallId, String name, Map<String, Object> args,
                        Integer parallelGroup) implements AgentEvent {
}
