package test.test02.content;

import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import test.test02.exchange.ToolExecuteRequest;
import test.test02.exchange.ToolsExchange;

@Slf4j
public class RemoteToolCallback implements ToolCallback {
    private final ToolsExchange exchange;
    private final ToolDefinition definition;

    public RemoteToolCallback(ToolHubDefinition definition, ToolsExchange exchange) {
        this.definition = ToolDefinition.builder()
                .name(definition.name())
                .description(definition.description())
                .inputSchema(definition.inputSchema())
                .build();
        this.exchange = exchange;
    }

    @Override
    public ToolDefinition getToolDefinition() {
        return this.definition;
    }

    @Override
    public String call(String toolInput) {
        log.info("开始远程调用工具");
        return exchange.execute(new ToolExecuteRequest(definition.name(), toolInput))
                .getBody();
    }
}
