package test.test06.client.config;

import io.modelcontextprotocol.client.McpSyncClient;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.List;

@Configuration
@Slf4j
public class ChatConfig {
    @Bean
    public ChatClient chatClient(ChatClient.Builder builder, @Qualifier("mcpToolCallbacks") ToolCallbackProvider mcpToolProvider) {
        return builder
                .defaultTools(mcpToolProvider)
                .build();
    }

    @Bean
    public ApplicationRunner test01(List<McpSyncClient> clients) {
        return args -> {
            for (McpSyncClient client : clients) {
                try {
                    client.initialize();
                } catch (Exception e) {
                    log.error("{} MCP服务器连接失败！", client.getClientInfo().name());
                }
            }
        };
    }
}
