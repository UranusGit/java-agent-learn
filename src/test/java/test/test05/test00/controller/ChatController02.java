package test.test05.test00.controller;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 模型路由网关——一个 Client 服务所有意图，参数映射独立成表
 * 一个 Client 服务所有意图——路由不靠换 Client，靠请求级 options
 * 决策类任务低温求稳、创作类任务高温求活，参数映射独立成表：调优只改这张映射
 */
@RestController
@RequestMapping("/test02")
public class ChatController02 {
    private final ChatClient chat;

    public ChatController02(ChatClient chat) {
        this.chat = chat;
    }

    @GetMapping("/complete")
    public String complete(@RequestParam String intent, @RequestParam String message) {
        ChatOptions.Builder<?> options = switch (intent) {
            case "EXTRACT" -> ChatOptions.builder().temperature(0.1).maxTokens(300);
            case "CREATE" -> ChatOptions.builder().temperature(0.9).maxTokens(500);
            default -> ChatOptions.builder().temperature(0.7).maxTokens(300);
        };

        return chat.prompt()
                .user(message)
                .options(options)
                .call().content();
    }
}
