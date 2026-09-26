package demo.demo04.config;

import demo.demo01.tool.TimeTool;
import demo.demo04.advisor.HistoryAdvisor;
import demo.demo04.service.HistoryService;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class ChatConfig {
    private final HistoryService history;

    public ChatConfig(HistoryService history) {
        this.history = history;
    }

    @Bean
    public ChatClient chatClient(ChatClient.Builder builder) {
        return builder
                .defaultTools(new TimeTool())
                .defaultAdvisors(new HistoryAdvisor(history))
                .build();
    }
}
