package test.test03.test05.controller;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.BufferOverflowStrategy;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 审计/合规·审计流水受保护落库——有界缓冲 + 串行落库
 * 审计流水——有界缓冲(丢最老保最新) + 溢出计数 + concatMap 串行落库
 */
@RestController
@RequestMapping("/test02")
public class TestController02 {
    private final AtomicInteger persisted = new AtomicInteger(0);
    private final AtomicInteger dropped = new AtomicInteger(0);
    private final AtomicInteger rejected = new AtomicInteger(0);
    private final Sinks.Many<String> audit = Sinks.many().multicast()
            .onBackpressureBuffer(256, false);

    public TestController02() {
        audit.asFlux()
                .onBackpressureBuffer(16,
                        d -> dropped.incrementAndGet(),
                        BufferOverflowStrategy.DROP_OLDEST) // 大小为16，超过丢弃最老的
                .concatMap(evt -> Mono.delay(Duration.ofSeconds(1))
                        .map(i -> evt)) // 延迟 1s 再走后面的逻辑
                .subscribe(evt -> {
                    persisted.incrementAndGet();
                    System.out.println("【审计落库】" + evt);
                }); // 消费逻辑
    }

    /**
     * 生成事件单
     */
    @GetMapping("/record/{event}")
    public Mono<String> record(@PathVariable String event) {
        Sinks.EmitResult result = audit.tryEmitNext("event=" + event + "@" + System.currentTimeMillis());
        if (result.isFailure()) {
            rejected.incrementAndGet();
        }
        return Mono.just("已受理");
    }

    /**
     * 查看事件单的处理状态
     */
    @GetMapping("/stats")
    public Mono<String> stats() {
        return Mono.just("已落库 " + persisted.get() + " 条，缓冲溢出丢弃 " + dropped.get() + "条，发射被拒 " + rejected.get() + " 条");
    }


}
