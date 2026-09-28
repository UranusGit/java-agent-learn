package demo.demo04.config;

import demo.demo04.config.advisor.HistoryAdvisor;
import demo.demo04.config.advisor.ToolCallingHistoryManager;
import demo.demo04.content.tools.TimeTools;
import demo.demo04.service.HistoryService;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.ToolCallingAdvisor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class ChatConfig {
    private final HistoryService history;
    private final ToolCallingHistoryManager toolCallingTestManager;

    public ChatConfig(HistoryService history, ToolCallingHistoryManager toolCallingTestManager) {
        this.history = history;
        this.toolCallingTestManager = toolCallingTestManager;
    }

    @Bean
    public ChatClient chatClient(ChatClient.Builder builder) {
        ToolCallingAdvisor toolCallingAdvisor = ToolCallingAdvisor.builder().toolCallingManager(toolCallingTestManager).build();
        return builder
                .defaultTools(new TimeTools())
                .defaultAdvisors(toolCallingAdvisor, new HistoryAdvisor(history))
                .build();
    }
}
