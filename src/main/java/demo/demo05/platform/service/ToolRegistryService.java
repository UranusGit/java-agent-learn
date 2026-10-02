package demo.demo05.platform.service;

import demo.demo05.platform.common.lines.AssistantLine;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

@Service
public class ToolRegistryService {
    private final Map<String, AssistantLine> lines;

    public ToolRegistryService(List<AssistantLine> lines) {
        this.lines = lines.stream()
                .collect(Collectors.toMap(AssistantLine::line, assistantLine -> assistantLine));
    }

    public String resolvePrompt(String line) {
        AssistantLine assistant = lines.get(line);
        return assistant == null ? "你是一个通用助手。" : assistant.system();
    }

    public List<ToolCallback> resolveTools(String line, List<String> enableNames) {
        AssistantLine assistant = lines.get(line);
        if (assistant == null) {
            return List.of();
        }
        return assistant.tools()
                .stream().filter(tool -> enableNames.contains(tool.getToolDefinition().name()))
                .toList();
    }

    /**
     * 获取全部的线路的全部工具
     */
    public Map<String, List<String>> getLineToolsNames() {
        return lines.values().stream()
                .collect(Collectors.toMap(AssistantLine::line,
                        assistant -> assistant.tools().stream()
                                .map(a -> a.getToolDefinition().name())
                                .toList()));
    }
}
