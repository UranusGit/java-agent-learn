package test.test05.test10.client.controller;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;

/**
 * 企业多系统工具统一接入——时间服务在另一个进程，模型用起来却像本地 `@Tool
 */
@RestController
@RequestMapping("/test01")
public class ChatController01 {
    private final ChatClient chat;

    public ChatController01(ChatClient.Builder builder, ToolCallbackProvider provider) {
        this.chat = builder
                .defaultTools(provider.getToolCallbacks())
                .build();
    }

    @GetMapping("/chat")
    public Flux<String> chat(String message) {
        return chat.prompt()
                .user(message)
                .stream()
                .content();
    }
}
