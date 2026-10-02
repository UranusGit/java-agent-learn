package demo.demo05.platform.common.lines;

import org.springframework.ai.tool.ToolCallback;

import java.util.List;

public record AssistantLine(String line, String system, List<ToolCallback> tools) {
}
