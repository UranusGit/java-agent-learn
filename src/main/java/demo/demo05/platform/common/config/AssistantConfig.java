package demo.demo05.platform.common.config;

import demo.demo05.platform.common.lines.AssistantLine;
import demo.demo05.platform.common.tools.AttractionTools;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.List;

@Configuration
public class AssistantConfig {
    @Bean
    public AssistantLine assistant() {
        return new AssistantLine("travel",
                "你是一个旅游助手，根据用户提供的信息，给用户提供解答。",
                List.of(MethodToolCallbackProvider.builder()
                        .toolObjects(new AttractionTools())
                        .build()
                        .getToolCallbacks()));
    }
}
