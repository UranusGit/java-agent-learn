package test.test03.test03.controller;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * LLM 平台·供应商 RPM 限额——令牌桶挡在模型前面
 */
@RestController
@RequestMapping("/test02")
public class TestController02 {
    /**
     * 一次涌入 20 个请求——桶里只有 5 个许可，看限流的真实杀伤面
     */
    @GetMapping("/burst")
    public Mono<String> burst() {
        AtomicInteger permits = new AtomicInteger(5);
        return Flux.range(1, 20)
                .map(i -> {
                    while (true) {
                        int current = permits.get();
                        if (current <= 0) {
                            return "请求# " + i + " → 限流拒绝（许可耗尽）";
                        }
                        if (permits.compareAndSet(current, current - 1)) {
                            return "请求# " + i + " → 通过";
                        }
                    }
                })
                .collectList()
                .map(list -> String.join("|", list));
    }
}
