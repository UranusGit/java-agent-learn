package demo.demo04.event;

import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
@JsonSubTypes({
        @JsonSubTypes.Type(name = "token", value = Token.class),
        @JsonSubTypes.Type(name = "error", value = ErrorEvent.class),
        @JsonSubTypes.Type(name = "round_start", value = RoundStart.class),
        @JsonSubTypes.Type(name = "round_end", value = RoundEnd.class),
        @JsonSubTypes.Type(name = "though_start", value = ThoughStart.class),
        @JsonSubTypes.Type(name = "though_delta", value = ThoughDelta.class),
        @JsonSubTypes.Type(name = "though_end", value = ThoughEnd.class),
        @JsonSubTypes.Type(name = "tool_start", value = ToolStart.class),
        @JsonSubTypes.Type(name = "tool_progress", value = ToolProgress.class),
        @JsonSubTypes.Type(name = "tool_end", value = ToolEnd.class)
})
public sealed interface AgentEvent permits Token, ErrorEvent,
        RoundStart, RoundEnd,
        ThoughStart, ThoughDelta, ThoughEnd,
        ToolStart, ToolProgress, ToolEnd {
    long id();

    long ts();
}

