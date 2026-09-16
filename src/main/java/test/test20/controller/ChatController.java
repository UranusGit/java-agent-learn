package test.test20.controller;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.ReactiveSubscription;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;

import java.util.Map;

@RestController
@RequestMapping("/test20")
public class ChatController {
    private final ReactiveStringRedisTemplate redisTemplate;
    private final ChatClient client;

    public ChatController(ReactiveStringRedisTemplate redisTemplate, ChatClient client) {
        this.redisTemplate = redisTemplate;
        this.client = client;
    }

    @GetMapping("/chat")
    public void chat(String message) {
        client.prompt()
                .user(message)
                .stream()
                .content()
                .doOnNext(this::write)
                .doOnComplete(() -> write("done"))
                .subscribe();
    }

    @GetMapping("/stream")
    public Flux<String> stream() {
        return redisTemplate.opsForStream()
                .range("stream", Range.unbounded())
                .map(chunk -> (String) chunk.getValue().get("chunk"))
                .concatWith(redisTemplate.listenToChannel("key")
                        .map(ReactiveSubscription.Message::getMessage)
                ).doOnNext(System.out::println)
                .takeUntil("done"::equals)
                .filter(chunk -> !"done".equals(chunk));
    }

    private void write(String chunk) {
        redisTemplate.opsForStream().add("stream", Map.of("chunk", chunk)).subscribe();
        redisTemplate.convertAndSend("key", chunk).subscribe();
    }
}
