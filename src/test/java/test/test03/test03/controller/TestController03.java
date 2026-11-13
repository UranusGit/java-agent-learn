package test.test03.test03.controller;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.List;

/**
 * IoT/向量库·批量写入下游防积压——分批、限并发、兜底三段式
 */
@RestController
@RequestMapping("/test03")
public class TestController03 {
    private Mono<String> writeNatch(List<Integer> batch) {
        return Mono.delay(Duration.ofMillis(300))
                .map(i -> batch.size() + "条/批");
    }

    /**
     * 1000 条文档入库：10 批、最多 3 批在途——耗时
     */
    @GetMapping("/write")
    public Mono<String> write() {
        return Flux.range(1, 1000)
                .buffer(100)
                .flatMap(this::writeNatch, 3)
                .collectList()
                .map(list -> "入库完成" + list.size() + " 批 x " + list.getFirst());
    }
}
