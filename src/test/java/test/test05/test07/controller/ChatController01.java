package test.test05.test07.controller;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import test.test05.test07.tools.TenantOrderTool;

import java.util.Map;

/**
 * 多租户 SaaS 的工具身份——同一个问题、不同租户，工具读到不同身份
 */
@RestController
@RequestMapping("/test01")
public class ChatController01 {
    private final ChatClient chat;

    public ChatController01(ChatClient.Builder builder) {
        this.chat = builder.build();
    }

    @GetMapping("/chat")
    public String chat(String message,String tenantId) {
        return chat.prompt()
                .user(message)
                .tools(new TenantOrderTool())
                .toolContext(Map.of("tenantId",tenantId))
                .call()
                .content();
    }
}
