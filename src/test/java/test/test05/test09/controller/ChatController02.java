package test.test05.test09.controller;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.ToolCallingAdvisor;
import org.springframework.ai.model.tool.DefaultToolCallingManager;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;
import test.test05.test09.advisors.ToolTraceToolCallingManager;
import test.test05.test09.tools.TimeTools;

/**
 * 流式记忆产品——订阅完聚合出完整回复，才写入会话
 */
@RestController
@RequestMapping("/test02")
public class ChatController02 {
    private final ChatClient chat;

    public ChatController02(ChatClient.Builder builder) {
        this.chat = builder
                .defaultAdvisors(
                        ToolCallingAdvisor.builder()
                                .toolCallingManager(
                                        new ToolTraceToolCallingManager(DefaultToolCallingManager.builder().build())
                                )
                                .build()
                )
                .build();
    }

    @GetMapping("/chat")
    public Flux<String> chat(String message) {
        return chat.prompt()
                .tools(new TimeTools())
                .user(message)
                .stream().content();
    }

}
