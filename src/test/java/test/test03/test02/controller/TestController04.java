package test.test03.test02.controller;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * LLM 平台·同题短时缓存——cache(ttl) 省的是真金白银
 */
@RestController
@RequestMapping("/test04")
public class TestController04 {
    private final Map<String, Flux<String>> cache = new ConcurrentHashMap<>();

    private Flux<String> askModel(String questions) {
        return Flux.interval(Duration.ofSeconds(1))
                .map(i -> i + " ")
                .take(18);
    }

    @GetMapping("/ask")
    public Flux<String> ask(@RequestParam("question") String question) {
        return cache.computeIfAbsent(question,
                key -> askModel(key).cache(Duration.ofMinutes(10)));
    }
}
