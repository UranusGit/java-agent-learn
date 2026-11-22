package test.test05.test03.controller;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Schedulers;

/**
 * 多模型路由——判定可以确定，换模型落在 ChatClient 层
 */
@RestController
@RequestMapping("/test02")
public class ChatController02 {
    public final ChatClient chat;

    @Value("${spring.ai.openai.api-key}")
    private String apiKey;
    @Value("${spring.ai.openai.base-url}")
    private String url;
    @Value("${spring.ai.openai.chat.model}")
    private String model;

    public ChatController02(ChatClient.Builder builder) {
        this.chat = builder
                .build();
    }

    @GetMapping("chat")
    public Flux<String> chat(String message) {
        return chat.prompt()
                .user(message)
                .options(select(message))
                .stream().content()
                .subscribeOn(Schedulers.boundedElastic());
    }

    public OpenAiChatOptions.Builder select(String message) {
        System.out.println(message);
        return OpenAiChatOptions.builder()
                .model(model)
                .baseUrl(url)
                .apiKey(apiKey);
    }
}
