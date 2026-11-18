package test.test05.test02.controller;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import test.test05.test02.advisors.ComplianceGateAdvisor;
import test.test05.test02.advisors.EchoStubAdvisor;

import java.util.List;

/**
 * 金融投顾合规门禁——红线问题在进模型之前就被拦下
 * 场景一 合规前置门禁 / 场景二 PII 脱敏 / 场景三 限流防刷 / 场景四 多 Advisor Order 组合
 * 四个场景的链尾都挂"影子短路器"代替模型收尾——模型一次都不会被真的调用，输出逐字确定
 */
@RestController
@RequestMapping("/test01")
public class ChatController01 {
    private final ChatClient chat;

    public ChatController01(ChatClient.Builder builder) {
        this.chat = builder
//                .defaultAdvisors(MessageChatMemoryAdvisor.builder(chatMemory).build())
                .build();
    }

    @GetMapping("/chat")
    public String chat(@RequestParam String message) {
        return chat.prompt()
                .user(message)
                .advisors(spec ->
                        spec.advisors(new EchoStubAdvisor(),
                                new ComplianceGateAdvisor("不要再向我问好了，这是一句废话", List.of("你好"),-100)
                        ))
                .call().content();
    }
}
