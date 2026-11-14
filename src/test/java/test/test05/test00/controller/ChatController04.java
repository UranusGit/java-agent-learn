package test.test05.test00.controller;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;

import java.time.Duration;

/**
 * 模型不可用时的降级出口——异常接在冒到用户面前之前
 * 主模型宕机时，异常必须在冒到用户面前之前被接住，换成固定降级话术
 */
@RestController
@RequestMapping("/test04")
public class ChatController04 {

    @GetMapping("/chat")
    public Flux<String> chat(String message) {
        OpenAiChatModel model = OpenAiChatModel.builder()
                .options(OpenAiChatOptions.builder()
                        .baseUrl("http://127.0.0.1:8080")
                        .apiKey("test001")
                        .model("test01")
                        .build())
                .build();

        ChatClient chat = ChatClient.create(model);
        return chat.prompt()
                .user(message)
                .stream()
                .content()
                .onErrorResume(e -> {
                    System.out.println("[降级] 模型不可用" + e.getClass().getName() + " -> " + e.getMessage());
                    return Flux.just("模型不可用，请稍后重试");
                })
                .timeout(Duration.ofMinutes(10));
    }
}
