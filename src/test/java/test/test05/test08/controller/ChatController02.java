package test.test05.test08.controller;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;

/**
 * 流式断连止损——cancel 信号让"生成"当场停
 */
@RestController
@RequestMapping("/test02")
public class ChatController02 {
    private final ChatClient chat;

    public ChatController02(ChatClient.Builder builder) {
        this.chat = builder.build();
    }

    @GetMapping("/chat")
    public Flux<String> chat(String message) {
        return chat.prompt()
                .user(message)
                .stream()
                .content()
                .doOnNext(chunk -> System.out.println("chunk = " + chunk))
                .doOnCancel(() -> System.out.println("被取消了"))
                .doOnComplete(() -> System.out.println("完成了"));
    }
}
