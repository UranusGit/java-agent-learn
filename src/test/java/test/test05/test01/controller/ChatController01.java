package test.test05.test01.controller;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.core.Ordered;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import test.test05.test01.advisors.TimingAdvisor;

/**
 * 链路分段耗时观测——两个计时 Advisor 一外一内挂上同一条链，
 * 控制台四行打印把"整链耗时 vs 模型段耗时"拆开看，两数相减就是链上其他环节的开销。
 */
@RestController
@RequestMapping("/test01")
public class ChatController01 {
    private final ChatClient chat;

    public ChatController01(ChatClient.Builder builder) {
        this.chat = builder
                .defaultAdvisors(new TimingAdvisor("外圈.整链", Ordered.HIGHEST_PRECEDENCE),
                        new TimingAdvisor("内圈.模型段", Ordered.LOWEST_PRECEDENCE - 10))
                .build();
    }

    @GetMapping("/chat")
    public String chat(@RequestParam String message) {
        return chat.prompt()
                .user(message)
                .call().content();
    }
}
