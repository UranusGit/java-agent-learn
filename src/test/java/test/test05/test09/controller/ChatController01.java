package test.test05.test09.controller;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * 把一次 stream() 的每一帧 delta 打出来，末尾给聚合统计
 */
@RestController
@RequestMapping("/test01")
public class ChatController01 {
    private final ChatClient chat;

    public ChatController01(ChatClient.Builder builder) {
        this.chat = builder.build();
    }

    @GetMapping("/chat")
    public Flux<String> chat(String message) {
        StringBuilder aggregated = new StringBuilder();
        AtomicInteger count = new AtomicInteger();

        return chat.prompt()
                .user(message)
                .stream().content()
                .map(chunk -> chunk == null ? "" : chunk)
                .doOnNext(chunk -> {
                    System.out.println(chunk);
                    count.addAndGet(chunk.length());
                    aggregated.append(chunk);
                })
                .doFinally(sig -> {
                    System.out.println("sig = " + sig);
                    System.out.println(String.format("总量是 %s，结果是 %s", count, aggregated));
                });
    }
}
