package test.test05.test10.client.registries;

import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.spec.McpSchema;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.mcp.SyncMcpToolCallback;
import org.springframework.ai.mcp.client.webflux.transport.WebClientStreamableHttpTransport;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import test.test05.test10.client.content.ToolInfo;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Component
@Slf4j
public class DynamicMcpRegistry {
    private final Map<String, McpSyncClient> map = new HashMap<>();

    public String register(String name, String url) {
        WebClientStreamableHttpTransport transport = WebClientStreamableHttpTransport.builder(WebClient.builder())
                .endpoint(url)
                .build();

        McpSyncClient client = McpClient.sync(transport)
                .requestTimeout(Duration.ofMinutes(5))
                .build();

        try {
            client.initialize();
        } catch (Exception e) {
            try {
                client.close();
            } catch (Exception ignore) {

            }
            log.error(e.getMessage());
            return name + "连接失败！";
        }
        map.put(name, client);
        return "注册成功 " + name;
    }

    public List<ToolInfo> tools() {
        List<ToolInfo> tools = new ArrayList<>();
        map.forEach((name, client) -> {
            try {
                client.ping();
                for (McpSchema.Tool tool : client.listTools().tools()) {
                    tools.add(new ToolInfo(name, tool.name(), tool.description()));
                }
            } catch (Exception ignore) {
            }
        });
        return tools;
    }

    public ToolCallback[] getTool(String... toolName) {
        System.out.println("toolName = " + Arrays.toString(toolName));
        if (toolName.length == 0 || toolName[0] == null) {
            return new ToolCallback[0];
        }
        List<ToolCallback> tools = new ArrayList<>();
        Set<String> set = Set.of(toolName);
        map.forEach((name, client) -> {
            try {
                for (McpSchema.Tool tool : client.listTools().tools()) {
                    System.out.println("tool.name() = " + tool.name());
                    if (set.contains(tool.name())) {
                        tools.add(new SyncMcpToolCallback(client, tool));
                    }
                }
            } catch (Exception e) {
                log.error(e.getMessage());
            }
        });
        return tools.toArray(new ToolCallback[0]);
    }
}
