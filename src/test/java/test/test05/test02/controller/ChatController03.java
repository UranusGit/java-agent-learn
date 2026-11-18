package test.test05.test02.controller;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import test.test05.test02.advisors.EchoStubAdvisor;
import test.test05.test02.advisors.RateLimitAdvisor;

/**
 * C 端 AI 功能防刷——超限请求零模型成本
 */
@RestController
@RequestMapping("/test03")
public class ChatController03 {
    private final ChatClient chat;

    public ChatController03(ChatClient.Builder builder) {
        this.chat = builder.build();
    }


    @GetMapping("/chat")
    public String chat(@RequestParam String message) {
        return chat.prompt()
                .user(message)
                .advisors(new RateLimitAdvisor(-50, 3),
                        new EchoStubAdvisor())
                .call()
                .content();
    }
}
