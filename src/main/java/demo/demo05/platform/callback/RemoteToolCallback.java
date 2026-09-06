package demo.demo05.platform.callback;

import demo.demo05.platform.service.ToolRegistryService;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.web.client.RestClient;

import java.util.Map;

public class RemoteToolCallback implements ToolCallback {
    private final String businessLine;
    private final ToolRegistryService.ToolSpec spec;
    private final RestClient http = RestClient.create();

    public RemoteToolCallback(String businessLine, ToolRegistryService.ToolSpec spec) {
        this.businessLine = businessLine;
        this.spec = spec;
    }

    @Override
    public ToolDefinition getToolDefinition() {
        return ToolDefinition.builder()
                .name(spec.name())
                .description(spec.description())
                .inputSchema(spec.inputSchema())
                .build();
    }

    @Override
    public String call(String toolInput) {
        // 学习态：同步 http 调用 8081；生态位 = 独立 tool-service + 超时/重试/熔断等
        String body = http.post()
                .uri("http://localhost:8081/demo05/business/{line}/tools/execute", businessLine)
                .body(Map.of("name", spec.name(), "arguments", toolInput))
                .retrieve()
                .body(String.class);
        System.out.println("返回的结果" + body);
        return body;
    }
}
