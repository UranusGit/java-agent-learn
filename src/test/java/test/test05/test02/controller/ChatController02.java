package test.test05.test02.controller;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import test.test05.test02.advisors.EchoStubAdvisor;
import test.test05.test02.advisors.PiiMaskAdvisor;

/**
 * 互联网医院预问诊 PII 脱敏——模型只见占位符，不见真号
 */
@RestController
@RequestMapping("/test02")
public class ChatController02 {
    private final ChatClient chat;

    public ChatController02(ChatClient.Builder builder) {
        this.chat = builder.build();
    }

    @GetMapping("/chat")
    public String chat(@RequestParam String message) {
        return chat.prompt()
                .user(message)
                .advisors(new PiiMaskAdvisor(10),
                        new EchoStubAdvisor())
                .call()
                .content();
    }
}
