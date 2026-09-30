package demo.demo04.config;

import demo.demo04.config.advisor.HistoryAdvisor;
import demo.demo04.config.advisor.QuotaAdvisor;
import demo.demo04.config.advisor.ToolCallingHistoryManager;
import demo.demo04.content.tools.TimeTools;
import demo.demo04.service.HistoryService;
import demo.demo04.service.QuotaService;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.ToolCallingAdvisor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class ChatConfig {
    private final HistoryService history;
    private final ToolCallingHistoryManager toolCallingTestManager;
    private final QuotaService quota;

    public ChatConfig(HistoryService history, ToolCallingHistoryManager toolCallingTestManager, QuotaService quota) {
        this.history = history;
        this.toolCallingTestManager = toolCallingTestManager;
        this.quota = quota;
    }

    @Bean
    public ChatClient chatClient(ChatClient.Builder builder) {
        ToolCallingAdvisor toolCallingAdvisor = ToolCallingAdvisor.builder().toolCallingManager(toolCallingTestManager).build();
        return builder
                .defaultTools(new TimeTools())
                .defaultAdvisors(toolCallingAdvisor, new QuotaAdvisor(quota), new HistoryAdvisor(history))
                .build();
    }
}
