package test.test03.test05.controller;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * AI 客服·断连止损——用户关页面，注册表立刻摘除
 */
@RestController
@RequestMapping("/test03")
public class TestController03 {
    private final Map<String, Boolean> registry = new ConcurrentHashMap<>();

    @GetMapping("/chat")
    public Flux<String> chat(@RequestParam String id) {
        registry.put(id, true);
        System.out.println("[注册]" + id + ",当前在线" + registry.size());
        return Flux.interval(Duration.ofSeconds(3))
                .take(20)
                .map(i -> id + " 回答片段：" + (i + 1))
                .doOnCancel(() -> {
                    registry.remove(id);
                    System.out.println("[止损] " + id + " 断开：注册条目已摘除，剩余在线 "
                            + registry.size());
                })
                .doFinally(sig -> System.out.println("[审计] 流结束" + sig));
    }
}
