package demo.demo05.platform.common.content;

import java.util.List;

public record ChatRequest(String assistantLine, String message, String sessionId, List<String> enableTools) {
}
