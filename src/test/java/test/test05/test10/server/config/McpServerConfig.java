package test.test05.test10.server.config;

import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import test.test05.test10.server.tools.TimeTools;

@Configuration
public class McpServerConfig {
    @Bean
    public ToolCallbackProvider provider() {
        return MethodToolCallbackProvider.builder()
                .toolObjects(new TimeTools())
                .build();
    }
}
