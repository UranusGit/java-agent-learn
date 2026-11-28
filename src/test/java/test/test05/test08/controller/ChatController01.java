package test.test05.test08.controller;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;

/**
 * 打字机客服端点——把"首字时间"做成产品默认
 */
@RestController
@RequestMapping("/test01")
public class ChatController01 {
    private final ChatClient chat;

    public ChatController01(ChatClient.Builder builder) {
        this.chat = builder.build();
    }

    @GetMapping(value = "/chat", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<String> chat(String message) {
        return chat.prompt()
                .user(message)
                .stream().content();
    }
}
