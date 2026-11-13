package test.test03.test01.controller;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

/**
 * 多租户 AI 客服 SaaS——"流式出口 + 阻塞存储"是企业里最常见的混合形态
 */
@RestController
@RequestMapping("/test02")
public class TestController02 {
    public String load(String id) {
        try {
            TimeUnit.SECONDS.sleep(3);
        } catch (InterruptedException e) {
            throw new RuntimeException(e);
        }
        return String.format("【租户 %s 历史记录】", id);
    }

    @GetMapping("/history")
    public Flux<String> histories(String id) {
        return Mono.fromCallable(() -> load(id))
                .subscribeOn(Schedulers.boundedElastic())
                .flatMapMany(history -> Flux.interval(Duration.ofSeconds(1))
                        .take(30)
                        .map(i -> history + "回答第 " + (i + 1) + " 段\n"));
    }
}
