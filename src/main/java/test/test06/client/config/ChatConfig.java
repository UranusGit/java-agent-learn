package test.test06.client.config;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class ChatConfig {
    @Bean
    public ChatClient chatClient(ChatClient.Builder builder, @Qualifier("mcpToolCallbacks") ToolCallbackProvider mcpToolProvider) {
        for (ToolCallback toolCallback : mcpToolProvider.getToolCallbacks()) {
            System.out.println(toolCallback.getToolDefinition().name());
        }
        return builder
                .defaultTools(mcpToolProvider)
                .build();
    }
}
