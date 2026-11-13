package test.test03.test02.controller;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.util.retry.Retry;

import java.time.Duration;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * API 网关·下游抖动治理——弹性链四件套一次配齐
 */
@RestController
@RequestMapping("/test02")
public class TestController02 {
    @GetMapping("/retry")
    public Mono<String> retry() {
        AtomicBoolean flag = new AtomicBoolean(true);
        AtomicInteger i = new AtomicInteger(1);
        return Mono.fromCallable(() -> {
                    i.incrementAndGet();
                    if (flag.compareAndSet(true, false)) {
                        throw new RuntimeException("下游抖动，第一次调用失败");
                    }
                    return "下游数据";
                })
                // 指数退避：首次 200ms，最多重试 2 次
                .retryWhen(Retry.backoff(2, Duration.ofSeconds(2)))
                .doFinally(signal -> System.out.println("[审计] 本次请求结束: " + signal
                        + "，共尝试 " + i.get() + " 次"));
    }

    @GetMapping("/timeout")
    public Mono<String> timeout() {
        return Mono.delay(Duration.ofSeconds(2))
                .map(i -> "漫游数据")
                .timeout(Duration.ofMillis(500))
                .onErrorResume(TimeoutException.class, e -> Mono.just("超时，这个是另一个流的结果！"));
    }
}
