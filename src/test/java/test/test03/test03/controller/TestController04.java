package test.test03.test03.controller;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 供需差监控——doOnRequest/doOnNext 把背压行为打成控制台日志
 */
@RestController
@RequestMapping("/test04")
public class TestController04 {
    @GetMapping("/stream")
    public Flux<String> stream() {
        AtomicLong requested = new AtomicLong(0);
        AtomicLong produced = new AtomicLong(0);
        return Flux.interval(Duration.ofMillis(100))
                .map(i -> "事件 #" + i)
                .doOnRequest(n -> {
                    requested.addAndGet(n);
                    System.out.println("[供需] request(" + n + ") → 累计需求 "
                            + requested.get() + "，累计产出 " + produced.get());
                })
                .doOnNext(s -> produced.incrementAndGet())
                // 无论成功/失败/取消必达——CANCEL 意味着客户端断开、供给即停（§6.1 取消传播）
                .doFinally(sig -> System.out.println("[审计] 流结束: " + sig));
    }
}
