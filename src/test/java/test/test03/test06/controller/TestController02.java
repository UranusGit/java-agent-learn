package test.test03.test06.controller;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;

/**
 * 批量推理平台·并发钳制——一个参数省下 429 风暴**
 */
@RestController
@RequestMapping("/test02")
public class TestController02 {
    private Mono<String> summarize(int ticket) {
        return Mono.delay(Duration.ofMillis(300))
                .map(i -> "摘要#" + ticket);
    }

    @GetMapping("/c8")
    public Mono<String> c8() {
        return Flux.range(1, 12)
                .flatMap(this::summarize, 8)
                .collectList()
                .map(list -> "完成" + list.size() + " 条，并发8");

    }

    @GetMapping("/c2")
    public Mono<String> c2() {
        return Flux.range(1, 12)
                .flatMap(this::summarize, 2)
                .collectList()
                .map(list -> "完成" + list.size() + " 条，并发2");

    }
}
