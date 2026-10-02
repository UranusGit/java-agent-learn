package demo.demo05.platform.common.config;

import demo.demo05.platform.common.lines.AssistantLine;
import demo.demo05.platform.common.tools.AttractionTools;
import demo.demo05.platform.common.tools.BookSearchTools;
import demo.demo05.platform.common.tools.TimeTools;
import demo.demo05.platform.common.tools.TodoTools;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.List;

@Configuration
public class AssistantConfig {
    @Bean
    public AssistantLine travel() {
        return new AssistantLine("travel",
                "你是一个旅游助手，根据用户提供的信息，给用户提供解答。",
                List.of(MethodToolCallbackProvider.builder()
                        .toolObjects(new AttractionTools())
                        .build()
                        .getToolCallbacks()));
    }

    @Bean
    public AssistantLine general() {
        return new AssistantLine("general",
                "你是一个通用助手，回答日常问题。",
                List.of(MethodToolCallbackProvider.builder()
                        .toolObjects(new TimeTools(), new TodoTools())
                        .build().getToolCallbacks()));
    }

    @Bean
    public AssistantLine book() {
        return new AssistantLine("book",
                "你是一个读书助手，基于个人书摘笔记回答。",
                List.of(MethodToolCallbackProvider.builder()
                        .toolObjects(new BookSearchTools())
                        .build().getToolCallbacks()));
    }
}
