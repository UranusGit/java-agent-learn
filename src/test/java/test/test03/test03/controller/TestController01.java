package test.test03.test03.controller;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 行情/弹幕推流·快生产慢消费——Drop 与 Latest 的差异肉眼可见
 */
@RestController
@RequestMapping("/test01")
public class TestController01 {
    /**
     * DROP 策略——丢掉所有消费不过来的 tick，流水保住已进入处理的
     */
    @GetMapping("/drop")
    public Flux<String> drop() {
        AtomicInteger dropped = new AtomicInteger(0);
        return Flux.interval(Duration.ofSeconds(1))
                .map(i -> "tick # " + i)
                // 消费不过来的新 tick 直接丢，丢弃即计数
                .onBackpressureDrop(d -> dropped.incrementAndGet())
                .flatMap(tick -> Mono.delay(Duration.ofSeconds(10))
                        .map(x -> "已处理 " + tick), 1, 1)
                .take(6)
                .doFinally(sig -> System.out.println("[DROP] 本次丢弃 " + dropped.get() + " 条 tick 消费了"));
    }


    @GetMapping("/latest")
    public Flux<String> latest() {
        return Flux.interval(Duration.ofSeconds(1))
                .map(i -> "tick # " + i)
                .onBackpressureLatest()
                .flatMap(tick -> Mono.delay(Duration.ofSeconds(10))
                        .map(x -> "已处理 " + tick), 1, 1)
                .take(6)
                .doFinally(sig -> System.out.println("[LATEST] 本次实际处理6条，其余 tick 被新价覆盖"));
    }
}
