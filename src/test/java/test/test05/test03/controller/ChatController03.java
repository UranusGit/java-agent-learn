package test.test05.test03.controller;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import test.test05.test03.advisors.AuditTrainAdvisor;
import test.test05.test03.advisors.FixedWindowRateLimitAdvisor;

/**
 * 三件套 Order 段位组合——短路剪掉的是谁，一眼看清
 * order 越小越靠外层先执行：限流最外（先算"配不配花钱"），缓存其次（能省则省），审计最内（贴着模型看最终内容）。
 */
@RestController
@RequestMapping("/test03")
public class ChatController03 {
    private final ChatClient chat;

    public ChatController03(ChatClient.Builder builder) {
        this.chat = builder
                .defaultAdvisors(
                        new AuditTrainAdvisor(),
                        new FixedWindowRateLimitAdvisor()
                ).build();
    }

    @GetMapping("/chat")
    public String chat(String message) {
        return chat.prompt()
                .user(message)
                .call()
                .content();
    }
}
