package demo.demo04.event;

import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
@JsonSubTypes({
        @JsonSubTypes.Type(name = "token", value = Token.class),
        @JsonSubTypes.Type(name = "round_end", value = RoundEnd.class),
        @JsonSubTypes.Type(name = "error", value = ErrorEvent.class)
})
public sealed interface AgentEvent permits Token, RoundEnd, ErrorEvent {
    long id();

    long ts();
}

