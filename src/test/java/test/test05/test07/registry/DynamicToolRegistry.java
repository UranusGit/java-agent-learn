package test.test05.test07.registry;

import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.resolution.ToolCallbackResolver;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Slf4j
@Component
public class DynamicToolRegistry implements ToolCallbackResolver {
    private final Map<String, ToolCallback> tools = new HashMap<>();

    @Override
    public @Nullable ToolCallback resolve(String name) {
        return tools.get(name);
    }


    public void register(ToolCallback callback) {
        String name = callback.getToolDefinition().name();
        tools.put(name, callback);
        log.info("【动态工具】上线 {}，当前清单 = {}", name, List.copyOf(tools.keySet()));
    }

    public void remove(String name) {
        tools.remove(name);
        log.info("【动态工具】下线 {}，当前清单 = {}", name, List.of(tools.keySet()));
    }

    public List<ToolCallback> listTools() {
        return List.copyOf(tools.values());
    }
}
