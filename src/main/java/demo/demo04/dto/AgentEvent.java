package demo.demo04.dto;

import lombok.Builder;

@Builder
public record AgentEvent(String content, String type) {
}
