package test.test02.service;

import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.stereotype.Service;
import test.test02.content.ToolHubDefinition;
import test.test02.tools.TimeTools;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Service
@Slf4j
public class ToolsService {
    private final Map<String, ToolCallback> map = new HashMap<>();

    @PostConstruct
    public void init() {
        List.of(new TimeTools())
                .forEach(this::register);
    }

    private void register(Object tool) {
        Arrays.stream(MethodToolCallbackProvider.builder().toolObjects(new TimeTools()).build()
                        .getToolCallbacks())
                .toList()
                .forEach(callback -> map.put(callback.getToolDefinition().name(), callback));
    }

    public List<ToolHubDefinition> tools() {
        log.info("获取工具列表");
        return map.values()
                .stream()
                .map(ToolCallback::getToolDefinition)
                .map(tool -> new ToolHubDefinition(tool.name(), tool.description(), tool.inputSchema()))
                .toList();
    }

    public String execute(String name, String arguments) {
        log.info("正在调用工具 {}", name);
        ToolCallback callback = map.get(name);
        String result = callback.call(arguments);
        log.info("调用工具的结果 {}", result);
        return result;
    }
}
