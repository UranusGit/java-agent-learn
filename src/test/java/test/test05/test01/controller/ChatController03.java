package test.test05.test01.controller;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.core.Ordered;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;
import test.test05.test01.advisors.TimingAdvisor;

/**
 * 链上问题定位演练——异常从哪一段抛出，比异常文案本身更像证据
 * 链上问题定位演练——单独建一个指向"不可达端点"的模型实例，挂上同款计时 Advisor，
 * 看进站行打了两条、出站行一条没出，把"请求卡在哪一段"从猜变成肉眼可见。
 */
@RestController
@RequestMapping("/test03")
public class ChatController03 {
    private final ChatClient chat;

    public ChatController03() {
        OpenAiChatModel model = OpenAiChatModel.builder()
                .options(OpenAiChatOptions.builder()
                        .baseUrl("http://127.0.0.1:8080")
                        .apiKey("test03")
                        .model("test03")
                        .build())
                .build();
        this.chat = ChatClient.builder(model)
                .defaultAdvisors(
                        new TimingAdvisor("外圈·整链", Ordered.HIGHEST_PRECEDENCE),
                        new TimingAdvisor("内圈·模型段", Ordered.LOWEST_PRECEDENCE - 10)
                )
                .build();
    }

    @GetMapping("/chat")
    public Flux<String> chat(@RequestParam String message) {
        return chat.prompt()
                .user(message)
                .stream().content()
                .onErrorResume(e -> Flux.just("接口报错了！！！", e.getMessage()));
    }
}
